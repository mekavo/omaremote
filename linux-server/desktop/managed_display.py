"""Durable ownership of one temporary Hyprland output.

Internal backend primitive, not an authenticated remote API. The caller must
provide a validated login/compositor identity and fence capture/input while
changing geometry. Optional workspace handoff preserves running applications;
it never unlocks or blanks physical outputs. Private-console protection is a
separate requirement.
"""
import copy
import fcntl
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import time


class DisplayError(RuntimeError):
    pass


class ResizeGuard:
    """Fail-closed local guard for mutations of an adaptive display.

    This is deliberately a host-side safety signal, not a game classifier. A
    running Gamescope or Gaming Mode unit is enough to inhibit resizing; Steam
    game evidence covers background games which do not own the focused client.
    ``resize-inhibited`` is a durable per-session latch, while the explicit
    ``prevent-resizing`` marker is user-controlled. Recovery never consults
    this guard and the worker clears only the automatic latch on a new session
    or successful recovery.
    """
    AUTO_MARKER = 'resize-inhibited'
    MANUAL_MARKER = 'prevent-resizing'

    def __init__(self, state_dir, *, proc_root='/proc', command=None,
                 uid=None, journal_path=None):
        self.state_dir = Path(state_dir)
        self.proc_root = Path(proc_root)
        self.command = command or self._command
        self.uid = os.getuid() if uid is None else uid
        self.journal_path = (Path(journal_path) if journal_path is not None else
                             self.state_dir / 'desktop-layout' / 'display-recovery.json')

    @staticmethod
    def _command(*args):
        return subprocess.run(args, capture_output=True, text=True,
                              timeout=2)

    def _marker(self, name):
        path = self.state_dir / name
        try:
            info = path.lstat()
        except FileNotFoundError:
            return False
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != self.uid or
                stat.S_IMODE(info.st_mode) & 0o022 or info.st_nlink != 1):
            raise DisplayError('resize_detection_unavailable')
        return True

    def _same_user_pids(self):
        try:
            entries = list(self.proc_root.iterdir())
        except OSError as error:
            raise DisplayError('resize_detection_unavailable') from error
        for entry in entries:
            if not entry.name.isdigit():
                continue
            try:
                if entry.stat().st_uid == self.uid:
                    yield entry
            except FileNotFoundError:
                continue
            except OSError as error:
                raise DisplayError('resize_detection_unavailable') from error

    @staticmethod
    def _read(path):
        try:
            with path.open('rb') as stream:
                data = stream.read(65537)
            if len(data) > 65536:
                raise DisplayError('resize_detection_unavailable')
            return data.decode('utf-8')
        except FileNotFoundError:
            return None
        except UnicodeError as error:
            raise DisplayError('resize_detection_unavailable') from error
        except OSError as error:
            raise DisplayError('resize_detection_unavailable') from error

    @staticmethod
    def _environment_game_id(path):
        """Best-effort supplementary Steam evidence from a proc environment."""
        try:
            with path.open('rb') as stream:
                data = stream.read(65537)
            if len(data) > 65536:
                raise DisplayError('resize_detection_unavailable')
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            return False
        except OSError as error:
            raise DisplayError('resize_detection_unavailable') from error
        for field in data.split(b'\0'):
            for key in (b'SteamAppId=', b'SteamGameId='):
                if field.startswith(key):
                    value = field[len(key):]
                    if value.isascii() and value.isdigit() and len(value) <= 12:
                        if int(value) > 0:
                            return True
        return False

    def _gaming_unit(self):
        try:
            result = self.command('systemctl', '--user', 'is-active',
                                  'bigpicture.service')
        except (OSError, subprocess.TimeoutExpired) as error:
            raise DisplayError('resize_detection_unavailable') from error
        state = result.stdout.strip() if isinstance(result.stdout, str) else ''
        if state in {'active', 'activating', 'deactivating', 'reloading'}:
            return True
        if state == 'inactive' and result.returncode in (0, 3, 4):
            return False
        if result.returncode not in (0, 3, 4):
            raise DisplayError('resize_detection_unavailable')
        raise DisplayError('resize_detection_unavailable')

    def status(self):
        """Return a fixed protocol reason, or ``None`` when resizing is safe."""
        if self._marker(self.MANUAL_MARKER):
            return 'resizing_inhibited'
        if self._marker(self.AUTO_MARKER):
            return 'resizing_inhibited'
        if self._gaming_unit():
            return 'gaming_active'
        for pid in self._same_user_pids():
            comm = self._read(pid / 'comm')
            if comm is not None and comm.strip() in {'gamescope', 'gamescope-wl'}:
                return 'gaming_active'
            cmdline = self._read(pid / 'cmdline')
            if cmdline is None:
                continue
            command_line = cmdline.replace('\0', ' ')
            match = re.search(r'\bSteamLaunch AppId=(\d{1,12})\b', command_line)
            if match and int(match.group(1)) > 0:
                return 'gaming_active'
            if self._environment_game_id(pid / 'environ'):
                return 'gaming_active'
        return None

    def latch(self):
        path = self.state_dir / self.AUTO_MARKER
        try:
            self.state_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
            if self._marker(self.MANUAL_MARKER):
                return
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL |
                         os.O_NOFOLLOW, 0o600)
            with os.fdopen(fd, 'w') as marker:
                marker.write('gaming-active\n')
                marker.flush()
                os.fsync(marker.fileno())
        except FileExistsError:
            return
        except OSError as error:
            raise DisplayError('resize_detection_unavailable') from error

    def clear_auto_latch(self):
        # Never remove a marker that failed ownership/type validation.
        if not self._marker(self.AUTO_MARKER):
            return
        try:
            (self.state_dir / self.AUTO_MARKER).unlink()
        except FileNotFoundError:
            pass
        except OSError as error:
            raise DisplayError('resize_detection_unavailable') from error

    def before_mutation(self):
        reason = self.status()
        if reason is not None:
            if reason == 'gaming_active':
                # A rejected new begin has no managed session yet; do not
                # leave an automatic latch that would block future sessions.
                try:
                    self.journal_path.lstat()
                except FileNotFoundError:
                    pass
                else:
                    self.latch()
            raise DisplayError(reason)


def layout(width, height, scale=100):
    if (any(type(v) is not int for v in (width, height, scale)) or
            not 200 <= width <= 2560 or not 200 <= height <= 2560 or
            width % 2 or height % 2 or width * height > 4_096_000 or
            not 100 <= scale <= 200 or (width * 100) % scale or (height * 100) % scale):
        raise DisplayError('invalid_desktop_layout')
    return {'width': width, 'height': height, 'scale': scale}


def topology(outputs):
    if not isinstance(outputs, list) or not 1 <= len(outputs) <= 17:
        raise DisplayError('unsupported_display_topology')
    result = []
    for item in outputs:
        if not isinstance(item, dict):
            raise DisplayError('invalid_display_snapshot')
        name = item.get('name')
        if not isinstance(name, str) or not 1 <= len(name) <= 128 or any(ord(c) < 32 for c in name):
            raise DisplayError('invalid_display_snapshot')
        fields = {key: item.get(key) for key in ('width', 'height', 'x', 'y', 'scale', 'transform')}
        if (any(type(fields[k]) is not int for k in ('width', 'height', 'x', 'y', 'transform')) or
                not 1 <= fields['width'] <= 16384 or not 1 <= fields['height'] <= 16384 or
                not -65536 <= fields['x'] <= 65536 or not -65536 <= fields['y'] <= 65536 or
                fields['transform'] not in range(8) or type(fields['scale']) not in (int, float) or
                not math.isfinite(fields['scale']) or not .25 <= fields['scale'] <= 8 or
                item.get('disabled', False) is not False or item.get('mirrorOf', 'none') != 'none'):
            raise DisplayError('unsupported_display_topology')
        result.append(dict(name=name, **fields))
    if len({item['name'] for item in result}) != len(result):
        raise DisplayError('duplicate_display_identity')
    return sorted(result, key=lambda item: item['name'])


def adaptive_policy(outputs):
    """Keep all exposed outputs at one DPI; never change the physical scale.

    Scale/layout negotiation is separate from authentication and mutation.
    Heterogeneous or non-percent scales remain unsupported for this adapter.
    """
    values = topology(outputs)
    scales = {item['scale'] for item in values}
    if len(scales) != 1:
        return dict(supported=False, reason='mixed_scale_displays')
    value = next(iter(scales)) * 100
    if not 100 <= value <= 200 or abs(value-round(value)) > .000001:
        return dict(supported=False, reason='display_scale_unsupported')
    return dict(supported=True, scale=round(value))


def require_adaptive_scale(outputs, scale):
    policy = adaptive_policy(outputs)
    if not policy['supported'] or policy['scale'] != scale:
        raise DisplayError('desktop_scale_unavailable')


def valid_identity(value):
    if (not isinstance(value, dict) or set(value) != {'uid', 'boot', 'compositor', 'session', 'started'} or
            type(value['uid']) is not int or value['uid'] != os.getuid()):
        raise DisplayError('invalid_desktop_identity')
    for key in ('boot', 'compositor', 'session', 'started'):
        if not isinstance(value[key], str) or not re.fullmatch(r'[A-Za-z0-9_.-]{1,128}', value[key]):
            raise DisplayError('invalid_desktop_identity')
    return dict(value)


def lease_hash(value):
    if not isinstance(value, str) or not 16 <= len(value) <= 256 or '\0' in value:
        raise DisplayError('invalid_display_lease')
    return hashlib.sha256(value.encode()).hexdigest()


def trusted_directory(directory, private=True):
    directory = Path(directory)
    if not directory.is_absolute() or '..' in directory.parts:
        raise DisplayError('invalid_display_state_directory')
    for path in reversed((directory, *directory.parents)):
        info = path.lstat()
        anchor = path == Path('/')
        # Temporary-directory parents may be owned by the runtime's namespace
        # user (for example nobody in a rootless test sandbox), while the
        # sticky bit still prevents peers from replacing another user's child.
        # The leaf remains required to be owned by this uid and non-writable.
        sticky_root = not anchor and info.st_uid == 0 and info.st_mode & stat.S_ISVTX
        if (not stat.S_ISDIR(info.st_mode) or
                (not anchor and info.st_uid not in (0, os.getuid()) and not sticky_root) or
                (info.st_mode & 0o022 and not sticky_root) or
                (path == directory and (info.st_uid != os.getuid() or (private and stat.S_IMODE(info.st_mode) != 0o700)))):
            raise DisplayError('untrusted_display_state_directory')
    return directory


def workspaces(value):
    if not isinstance(value, list) or len(value) > 128:
        raise DisplayError('unsupported_workspace_topology')
    result = []
    for item in value:
        if (not isinstance(item, dict) or type(item.get('id')) is not int or
                not -2147483648 <= item['id'] <= 2147483647 or item['id'] == 0 or
                not isinstance(item.get('name'), str) or not 1 <= len(item['name']) <= 128 or
                any(ord(c) < 32 for c in item['name']) or
                not isinstance(item.get('monitor'), str) or
                not re.fullmatch(r'[A-Za-z0-9_.:-]{1,128}', item['monitor']) or
                item['monitor'].startswith('-') or type(item.get('windows')) is not int or
                not 0 <= item['windows'] <= 10000):
            raise DisplayError('unsupported_workspace_topology')
        result.append({key: item[key] for key in ('id', 'name', 'monitor', 'windows')})
    if len({item['id'] for item in result}) != len(result):
        raise DisplayError('duplicate_workspace_identity')
    return sorted(result, key=lambda item: item['id'])


class Hyprland:
    def __init__(self, signature):
        if not re.fullmatch(r'[A-Za-z0-9_.-]{1,128}', signature):
            raise DisplayError('invalid_compositor_identity')
        self.signature = signature
        self._lua_config = None

    def call(self, *args):
        result = subprocess.run(['hyprctl', '-i', self.signature, *args],
                                capture_output=True, text=True, timeout=3)
        if result.returncode or len(result.stdout) > 262144:
            raise DisplayError('display_command_failed')
        return result.stdout

    def outputs(self):
        # `monitors` excludes disabled physical outputs. They remain outside
        # the adaptive transaction and are deliberately never reconfigured.
        raw = json.loads(self.call('-j', 'monitors'))
        if isinstance(raw, list):
            raw = [item for item in raw
                   if not (isinstance(item, dict) and
                           item.get('disabled', False) is True)]
        return topology(raw)

    def create(self, name):
        if self.call('output', 'create', 'headless', name).strip() != 'ok':
            raise DisplayError('display_creation_failed')

    def configure(self, name, requested, x):
        if (not isinstance(name, str) or not re.fullmatch(r'OMAREMOTE-[0-9a-f]{32}', name) or
                type(x) is not int or not -65536 <= x <= 65536):
            raise DisplayError('display_configuration_failed')
        # Keep existing physical outputs eligible for their configured
        # auto-placement. Hyprland arranges explicit monitors first, so an
        # explicit position here can move an existing wildcard/auto physical
        # rule to the right of the new output. The expected right-edge x
        # remains journaled and is checked against the observed managed output.
        position = 'auto-right'
        rule = f"{name},{requested['width']}x{requested['height']}@60,{position},{requested['scale']/100:g}"
        response = self.call('keyword', 'monitor', rule).strip()
        if response == 'ok':
            self._lua_config = False
            return
        if not response.startswith("keyword can't work with non-legacy parsers."):
            raise DisplayError('display_configuration_failed')
        # Hyprland's Lua config manager deliberately rejects `keyword`. Use
        # its supported eval IPC with only the already validated output name,
        # integer geometry, and scale from the bounded layout request.
        mode = f"{requested['width']}x{requested['height']}@60"
        code = (f"hl.monitor({{ output = {json.dumps(name)}, "
                f"mode = {json.dumps(mode)}, position = {json.dumps(position)}, "
                f"scale = {requested['scale'] / 100:g} }})")
        if self.call('eval', code).strip() != 'ok':
            raise DisplayError('display_configuration_failed')
        self._lua_config = True

    def _uses_lua(self):
        if self._lua_config is None:
            # Recovery uses a fresh backend and must determine the parser
            # without changing a monitor or assuming a previous process's cache.
            response = self.call('eval', 'return true').strip()
            if response == 'ok':
                self._lua_config = True
            elif response == 'eval is only supported with the lua config manager':
                self._lua_config = False
            else:
                raise DisplayError('display_backend_unavailable')
        return self._lua_config

    def _lua_dispatch(self, code):
        if self.call('eval', f'return hl.dispatch({code})').strip() != 'ok':
            raise DisplayError('display_command_failed')

    def remove(self, name):
        if self.call('output', 'remove', name).strip() != 'ok':
            raise DisplayError('display_removal_failed')

    def workspaces(self):
        return workspaces(json.loads(self.call('-j', 'workspaces')))

    def reattach_empty_originals(self, originals):
        """Restore only proven orphaned empty originals; never edit rules."""
        def snapshot():
            raw = json.loads(self.call('-j', 'workspaces'))
            if not isinstance(raw, list) or len(raw) > 128:
                raise DisplayError('unsupported_workspace_topology')
            return raw

        raw = snapshot()
        for original in originals:
            if original['id'] <= 0:
                continue
            matches = [item for item in raw if isinstance(item, dict) and item.get('id') == original['id']]
            if not matches:
                continue
            if len(matches) != 1:
                raise DisplayError('duplicate_workspace_identity')
            item = matches[0]
            if item.get('monitor') != '?':
                # Ordinary attached workspaces, including a legacy handoff
                # retaining its original ID, belong to normal restoration.
                # This helper owns only unattached empty originals.
                continue
            # A persistent rule naming a disconnected connector can leave an
            # empty workspace with monitor '?' after output removal. Only the
            # exact recorded original may be reattached, with no client on it.
            if (item.get('monitor') != '?' or item.get('monitorID') is not None or
                    item.get('name') != original['name'] or type(item.get('windows')) is not int or
                    item['windows'] != 0 or item.get('ispersistent') is not True or
                    any(client['workspace']['id'] == original['id'] for client in self.clients())):
                raise DisplayError('workspace_moved_locally_recovery_retained')
            if not self._uses_lua():
                raise DisplayError('unsupported_workspace_handoff')
            workspace = json.dumps(str(original['id']))
            name = json.dumps(original['name'])
            monitor = json.dumps(original['monitor'])
            code = ('return (function() local w=hl.get_workspace(' + workspace +
                    '); local m=hl.get_monitor(' + monitor +
                    '); assert(w and m and w.name==' + name +
                    ' and w.windows==0 and (not w.monitor or w.monitor.name=="?")); '
                    'return hl.dispatch(hl.dsp.workspace.move({workspace=' + workspace +
                    ', monitor=' + monitor + '})) end)()')
            if self.call('eval', code).strip() != 'ok':
                raise DisplayError('workspace_handoff_not_confirmed')
            raw = snapshot()
            moved = next((entry for entry in raw if isinstance(entry, dict) and entry.get('id') == original['id']), None)
            if moved is None or (moved.get('name'), moved.get('monitor')) != (original['name'], original['monitor']):
                raise DisplayError('workspace_handoff_not_confirmed')

    def active_workspace(self):
        return workspaces([json.loads(self.call('-j', 'activeworkspace'))])[0]

    def clients(self):
        raw = json.loads(self.call('-j', 'clients'))
        if not isinstance(raw, list) or len(raw) > 512:
            raise DisplayError('unsupported_client_topology')
        result = []
        for item in raw:
            if (not isinstance(item, dict) or type(item.get('pid')) is not int or item['pid'] <= 0 or
                    not isinstance(item.get('address'), str) or not re.fullmatch(r'0x[0-9a-fA-F]{1,32}', item['address']) or
                    not isinstance(item.get('workspace'), dict) or type(item['workspace'].get('id')) is not int):
                raise DisplayError('unsupported_client_topology')
            result.append({'pid': item['pid'], 'address': item['address'],
                           'workspace': {'id': item['workspace']['id']}})
        return result

    def move_workspace(self, workspace, monitor):
        if (type(workspace) is not int or not 1 <= workspace <= 2147483647 or
                not isinstance(monitor, str) or not re.fullmatch(r'[A-Za-z0-9_.:-]{1,128}', monitor) or monitor.startswith('-')):
            raise DisplayError('unsupported_workspace_handoff')
        if self._uses_lua():
            self._lua_dispatch(f'hl.dsp.workspace.move({{ workspace = {json.dumps(str(workspace))}, monitor = {json.dumps(monitor)} }})')
        elif self.call('dispatch', 'moveworkspacetomonitor', f'{workspace} {monitor}').strip() != 'ok':
            raise DisplayError('workspace_handoff_failed')

    def focus_workspace(self, workspace, monitor):
        if (type(workspace) is not int or not 1 <= workspace <= 2147483647 or
                not isinstance(monitor, str) or not re.fullmatch(r'[A-Za-z0-9_.:-]{1,128}', monitor) or monitor.startswith('-')):
            raise DisplayError('unsupported_workspace_handoff')
        # Hyprland's stock batch protocol executes both commands in order and
        # returns one reply per command separated by three newlines. Keep the
        # workspace move outside this optimization: its durable journal and
        # per-step topology checks remain independently recoverable.
        if self._uses_lua():
            monitor_code = f"return hl.dispatch(hl.dsp.focus({{ monitor = {json.dumps(monitor)} }}))"
            workspace_code = f"return hl.dispatch(hl.dsp.focus({{ workspace = {json.dumps(str(workspace))} }}))"
            request = f"eval {monitor_code}; eval {workspace_code}"
        else:
            request = f"dispatch focusmonitor {monitor}; dispatch workspace {workspace}"
        response = self.call('--batch', request)
        replies = response.strip().split('\n\n\n') if isinstance(response, str) else []
        if len(replies) != 2 or any(reply != 'ok' for reply in replies):
            raise DisplayError('workspace_focus_failed')


class ManagedDisplay:
    JOURNAL = 'display-recovery.json'

    def __init__(self, directory, identity, backend, guard=None):
        self.identity = valid_identity(identity)
        if isinstance(backend, Hyprland) and backend.signature != self.identity['compositor']:
            raise DisplayError('display_backend_identity_mismatch')
        self.backend = backend
        self.guard = guard
        self.directory_fd = self.lock_fd = None
        # Same trust model as the Rust state-path validator: only exact root
        # is namespace infrastructure; sticky root-owned ancestors permit /tmp.
        directory = trusted_directory(directory)
        # Omarchy persists a workspace bank per monitor identity. A random
        # output name on every connection allocates banks without bound.
        # Ownership is still established by the private journal, compositor
        # identity and lease; an existing unowned output is never adopted.
        self.output_name = 'OMAREMOTE-' + hashlib.sha256(
            (str(self.identity['uid']) + ':' + str(directory)).encode()).hexdigest()[:32]
        self.directory_fd, self.lock_fd = self.acquire_state_lock(directory)

    @classmethod
    def acquire_state_lock(cls, directory):
        directory_fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        lock_fd = None
        try:
            lock_fd = os.open('display.lock', os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW,
                              0o600, dir_fd=directory_fd)
            cls._private(lock_fd)
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return directory_fd, lock_fd
        except BaseException:
            if lock_fd is not None:
                os.close(lock_fd)
            os.close(directory_fd)
            raise

    @staticmethod
    def _private(fd):
        info = os.fstat(fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or
                stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
            raise DisplayError('untrusted_display_state_file')

    def close(self):
        for name in ('lock_fd', 'directory_fd'):
            fd = getattr(self, name, None)
            if fd is not None:
                os.close(fd)
                setattr(self, name, None)

    def workspace_bank_policy(self, session_env=None):
        """Read-only capability gate for the loaded Omarchy bank adapter.

        This does not import/register Lua modules or perform compositor IPC
        mutations.  Callers must invoke it before beginning a banked handoff;
        the default display transaction remains unchanged.
        """
        try:
            import omarchy_workspaces
        except ImportError as error:
            raise DisplayError('omarchy_workspace_adapter_unavailable') from error
        return omarchy_workspaces.bank_policy(self.backend, session_env)

    def workspace_bank_capability(self, session_env=None):
        """Classify bank support without opening the display journal."""
        try:
            import omarchy_workspaces
        except ImportError:
            return 'legacy', 'omarchy_workspace_adapter_unavailable'
        return omarchy_workspaces.capability(self.backend, session_env)

    def workspace_bank_plan(self, session_env=None):
        """Return a read-only bank plan, or fail closed before any mutation."""
        try:
            import omarchy_workspaces
        except ImportError as error:
            raise DisplayError('omarchy_workspace_adapter_unavailable') from error
        try:
            return omarchy_workspaces.make_plan(self.backend, session_env)
        except omarchy_workspaces.WorkspaceCompatibilityError as error:
            raise DisplayError(str(error)) from error

    def _read(self):
        try:
            fd = os.open(self.JOURNAL, os.O_RDONLY | os.O_NOFOLLOW, dir_fd=self.directory_fd)
        except FileNotFoundError:
            return None
        with os.fdopen(fd, 'rb') as file:
            self._private(file.fileno())
            data = file.read(65537)
        if len(data) > 65536:
            raise DisplayError('display_journal_oversized')
        return self._validate(json.loads(data))

    def _validate(self, value):
        # Old output-only journals remain recoverable after a backend update.
        if isinstance(value, dict) and type(value.get('version')) is int and value['version'] == 1 and 'workspace' not in value:
            value = dict(value, version=2, workspace=None)
        base_fields = {'version', 'identity', 'output', 'before', 'layout', 'x', 'lease_hash', 'workspace'}
        allowed = (base_fields, base_fields | {'parked'}, base_fields | {'bank'},
                   base_fields | {'parked', 'bank'})
        if (not isinstance(value, dict) or set(value) not in allowed or
                type(value['version']) is not int or value['version'] not in (2, 3) or
                valid_identity(value['identity']) != self.identity or
                not isinstance(value['output'], str) or not re.fullmatch(r'OMAREMOTE-[0-9a-f]{32}', value['output']) or
                not isinstance(value['lease_hash'], str) or not re.fullmatch(r'[0-9a-f]{64}', value['lease_hash']) or
                type(value['x']) is not int or not -65536 <= value['x'] <= 65536):
            raise DisplayError('display_recovery_identity_mismatch')
        value['before'] = topology(value['before'])
        requested = value['layout']
        if not isinstance(requested, dict) or set(requested) != {'width', 'height', 'scale'}:
            raise DisplayError('invalid_desktop_layout')
        layout(**requested)
        if value['output'] in {item['name'] for item in value['before']}:
            raise DisplayError('display_recovery_ownership_conflict')
        handoff = value['workspace']
        if handoff is not None:
            if not isinstance(handoff, dict) or set(handoff) != {'selected', 'before'} or type(handoff['selected']) is not int or handoff['selected'] <= 0:
                raise DisplayError('unsupported_workspace_handoff')
            handoff['before'] = workspaces(handoff['before'])
            if (not any(item['id'] == handoff['selected'] for item in handoff['before']) or
                    any(item['monitor'] not in {output['name'] for output in value['before']} for item in handoff['before'])):
                raise DisplayError('invalid_workspace_recovery')
        parked = value.get('parked')
        if parked is not None:
            if (not isinstance(parked, dict) or set(parked) != {'id', 'name', 'monitor', 'windows'} or
                    type(parked['id']) is not int or not 1 <= parked['id'] <= 2147483647 or
                    not isinstance(parked['name'], str) or parked['name'] != str(parked['id']) or
                    not isinstance(parked['monitor'], str) or
                    parked['monitor'] not in {item['name'] for item in value['before']} or
                    type(parked['windows']) is not int or parked['windows'] != 0):
                raise DisplayError('invalid_workspace_recovery')
            if (handoff is None or
                    parked['id'] in {item['id'] for item in handoff['before']} or
                    parked['monitor'] != next(item['monitor'] for item in handoff['before']
                                              if item['id'] == handoff['selected'])):
                raise DisplayError('invalid_workspace_recovery')
        bank = value.get('bank')
        if bank is not None:
            if (value['version'] != 3 or not isinstance(bank, dict) or
                    set(bank) != {'kind', 'monitor', 'block', 'origins', 'before_ids', 'provenance', 'shifts', 'events', 'mappings'} or
                    bank['kind'] != 'omarchy-bank' or not isinstance(bank['monitor'], str) or
                    type(bank['block']) is not int or not 0 <= bank['block'] <= 214748364 or
                    not isinstance(bank['origins'], list) or not isinstance(bank['before_ids'], list) or
                    not isinstance(bank['events'], list) or not isinstance(bank['mappings'], list) or
                    not isinstance(bank['provenance'], dict) or len(json.dumps(bank['provenance'])) > 8192 or
                    not isinstance(bank['shifts'], list) or len(bank['shifts']) > 64 or
                    len(bank['events']) > 128 or len(bank['mappings']) > 64):
                raise DisplayError('invalid_workspace_recovery')
            bank['origins'] = workspaces(bank['origins'])
            # Special workspaces are negative IDs and are part of the
            # topology snapshot. They are never adopted, but dropping them
            # from the journal would make an otherwise valid pre-bank intent
            # unreadable during recovery.
            if any(type(item) is not int or item == 0 or not -2147483648 <= item <= 2147483647
                   for item in bank['before_ids']):
                raise DisplayError('invalid_workspace_recovery')
            for mapping in bank['mappings']:
                if (not isinstance(mapping, dict) or
                        set(mapping) != {'origin', 'target', 'name', 'monitor', 'windows', 'clients'} or
                        type(mapping['origin']) is not int or mapping['origin'] <= 0 or
                        type(mapping['target']) is not int or mapping['target'] <= 0 or
                        not isinstance(mapping['name'], str) or not 1 <= len(mapping['name']) <= 128 or
                        not re.fullmatch(r'[A-Za-z0-9_.:-]{1,128}', mapping['monitor']) or
                        type(mapping['windows']) is not int or not 0 <= mapping['windows'] <= 10000 or
                        not isinstance(mapping['clients'], list) or len(mapping['clients']) > 128):
                    raise DisplayError('invalid_workspace_recovery')
                for client in mapping['clients']:
                    if (not isinstance(client, dict) or set(client) != {'pid', 'address', 'workspace'} or
                            type(client['pid']) is not int or client['pid'] <= 0 or
                            not isinstance(client['address'], str) or
                            not re.fullmatch(r'0x[0-9a-fA-F]{1,32}', client['address']) or
                            not isinstance(client['workspace'], dict) or
                            type(client['workspace'].get('id')) is not int):
                        raise DisplayError('invalid_workspace_recovery')
        return value

    def _write(self, value):
        # Refuse an existing tampered journal rather than overwriting evidence.
        self._read()
        payload = json.dumps(value, allow_nan=False).encode()
        if len(payload) > 65536:
            raise DisplayError('display_journal_oversized')
        # Never persist a record this version cannot recover. Validate a copy
        # so normalization cannot mutate the caller's in-flight transaction.
        self._validate(json.loads(payload))
        temporary = '.display-' + secrets.token_hex(16)
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                     0o600, dir_fd=self.directory_fd)
        try:
            with os.fdopen(fd, 'wb') as file:
                file.write(payload)
                file.flush(); os.fsync(file.fileno())
            os.rename(temporary, self.JOURNAL, src_dir_fd=self.directory_fd, dst_dir_fd=self.directory_fd)
            os.fsync(self.directory_fd)
        finally:
            try: os.unlink(temporary, dir_fd=self.directory_fd)
            except FileNotFoundError: pass

    def _discard_journal(self):
        """Remove an intent written by this transaction before any IPC.

        A guard can observe a game starting between the initial preflight and
        the final pre-IPC check.  In that case no compositor change occurred,
        so leaving a new recovery intent behind would falsely advertise an
        active managed output.  Failure to remove it deliberately leaves the
        durable intent in place for recovery.
        """
        try:
            os.unlink(self.JOURNAL, dir_fd=self.directory_fd)
            os.fsync(self.directory_fd)
        except FileNotFoundError:
            return True
        except OSError:
            return False
        return True

    def _unchanged(self, record, current=None):
        if current is None:
            current = topology(self.backend.outputs())
        physical = [item for item in current if item['name'] != record['output']]
        if physical != record['before']:
            raise DisplayError('display_topology_changed_recovery_retained')
        return next((item for item in current if item['name'] == record['output']), None)

    def begin(self, width, height, scale, lease, handoff=False, same_scale=False,
              physical_blank=False, omarchy_bank=False, workspace_env=None):
        if physical_blank and not handoff:
            raise DisplayError('unsupported_workspace_handoff')
        requested = layout(width, height, scale)
        digest = lease_hash(lease)
        if self._read() is not None:
            raise DisplayError('display_recovery_required')
        before = topology(self.backend.outputs())
        if any(item['name'] == self.output_name for item in before):
            raise DisplayError('display_recovery_ownership_conflict')
        if same_scale:
            require_adaptive_scale(before, scale)
        if len(before) > 16:
            raise DisplayError('unsupported_display_topology')
        # Hyprland's auto-right arranger starts its running right edge at
        # zero. Match that behavior for physical outputs with negative origins.
        right = max(0, max(item['x'] + math.ceil(item['height' if item['transform'] % 2 else 'width'] / item['scale']) for item in before))
        if not -65536 <= right <= 65536:
            raise DisplayError('unsupported_display_position')
        workspace = None
        parked = None
        bank_plan = None
        if handoff:
            snapshot = workspaces(self.backend.workspaces())
            active = workspaces([self.backend.active_workspace()])[0]
            if (active['id'] <= 0 or not any(item['id'] == active['id'] and item['name'] == active['name'] and item['monitor'] == active['monitor'] for item in snapshot) or
                    any(item['monitor'] not in {output['name'] for output in before} for item in snapshot)):
                raise DisplayError('unsupported_workspace_handoff')
            workspace = dict(selected=active['id'], before=snapshot)
            if omarchy_bank:
                try:
                    import omarchy_workspaces
                    reason = omarchy_workspaces.bank_policy(self.backend, workspace_env)
                    if reason is not None:
                        raise DisplayError(reason)
                    bank_plan = omarchy_workspaces.make_plan(self.backend, workspace_env)
                    if bank_plan.monitor != active['monitor'] or not any(
                        origin['id'] == active['id'] and origin['name'] == active['name']
                        for origin in bank_plan.origins
                    ):
                        raise DisplayError('omarchy_workspace_selection_changed')
                except ImportError as error:
                    raise DisplayError('omarchy_workspace_adapter_unavailable') from error
                except omarchy_workspaces.WorkspaceCompatibilityError as error:
                    raise DisplayError(str(error)) from error
            if physical_blank:
                used = {item['id'] for item in snapshot}
                candidate = 2000000000 + secrets.randbelow(147483647)
                while candidate in used:
                    candidate += 1
                    if candidate > 2147483647:
                        candidate = 2000000000
                parked = dict(id=candidate, name=str(candidate), monitor=active['monitor'], windows=0)
        if self.guard is not None:
            self.guard.before_mutation()
        record = dict(version=3 if bank_plan is not None else 2, identity=self.identity, output=self.output_name,
                      before=before, layout=requested, x=right, lease_hash=digest, workspace=workspace)
        if parked is not None:
            record['parked'] = parked
        if bank_plan is not None:
            record['bank'] = bank_plan.journal()
        self._write(record)  # durable intent before the first compositor change
        if self.guard is not None:
            try:
                self.guard.before_mutation()
            except DisplayError:
                if not self._discard_journal():
                    raise DisplayError('display_configuration_failed')
                # The second check may have created the automatic latch;
                # without a compositor mutation there is no session for it
                # to protect.
                try:
                    self.guard.clear_auto_latch()
                except DisplayError as cleanup_error:
                    raise DisplayError('display_configuration_failed') from cleanup_error
                raise
        self.backend.create(record['output'])
        self._apply(record)
        if bank_plan is not None:
            import omarchy_workspaces
            selected = next(item for item in workspace['before'] if item['id'] == workspace['selected'])
            bank = record['bank']
            def journal_bank(event):
                if event.get('kind') == 'bank-plan':
                    planned = event.get('mappings')
                    if not isinstance(planned, list):
                        raise DisplayError('invalid_workspace_recovery')
                    bank['mappings'] = [dict(item) for item in planned]
                    bank['shifts'] = [dict(item) for item in event.get('shifts', [])]
                bank['events'].append(dict(event))
                self._write(record)
            mappings = omarchy_workspaces.adopt_bank(self.backend, bank_plan, record['output'], journal_bank)
            bank['mappings'] = mappings
            self._write(record)
            selected_mapping = next(item for item in mappings if item['origin'] == selected['id'])
            selected_remote = next(item for item in workspaces(self.backend.workspaces())
                                   if item['id'] == selected_mapping['target'] and
                                   item['monitor'] == record['output'])
            self._focus(record, selected_remote, record['output'])
            return record['output']
        if handoff:
            selected = next(item for item in workspace['before'] if item['id'] == workspace['selected'])
            current = next((item for item in workspaces(self.backend.workspaces()) if item['id'] == selected['id']), None)
            if current is None or current['name'] != selected['name'] or current['monitor'] != selected['monitor']:
                raise DisplayError('workspace_changed_during_handoff')
            self.backend.move_workspace(selected['id'], record['output'])
            self._wait_workspace(record, selected, record['output'])
            if parked is not None:
                self.backend.focus_workspace(parked['id'], parked['monitor'])
                parked_now = next((item for item in workspaces(self.backend.workspaces())
                                   if item['id'] == parked['id']), None)
                if (parked_now is None or parked_now['name'] != parked['name'] or
                        parked_now['monitor'] != parked['monitor'] or parked_now['windows'] != 0):
                    raise DisplayError('workspace_blank_not_confirmed')
            self._focus(record, selected, record['output'])
        return record['output']

    def _wait_workspace(self, record, selected, monitor):
        deadline = time.monotonic() + 2
        while True:
            self._unchanged(record)
            actual = next((item for item in workspaces(self.backend.workspaces()) if item['id'] == selected['id']), None)
            if actual is None and selected['windows'] == 0: return
            if actual is not None and actual['name'] == selected['name'] and actual['monitor'] == monitor: return
            if time.monotonic() >= deadline: raise DisplayError('workspace_handoff_not_confirmed')
            time.sleep(.025)

    def _restore_workspaces(self, record):
        if record['workspace'] is None: return
        if record.get('bank') is not None:
            if not record['bank']['mappings']:
                if record['bank']['events'] or record['bank']['shifts']:
                    raise DisplayError('workspace_bank_plan_missing')
                # The output may have been created before the bank planner
                # could durably write its plan. Recover only that narrow
                # pre-mutation state: every original workspace must still be
                # identical, and the owned output may contain only its empty
                # compositor-created workspace. Never infer or relocate apps.
                current = workspaces(self.backend.workspaces())
                original = {item['id']: item for item in record['workspace']['before']}
                for item in record['workspace']['before']:
                    actual = next((entry for entry in current if entry['id'] == item['id']), None)
                    # Creating an output can make a pre-existing empty desktop
                    # disappear before a durable bank plan exists. A complete
                    # client inventory must prove there is no app to restore.
                    clients = getattr(self.backend, 'clients', None)
                    if (actual is None and item['windows'] == 0 and callable(clients) and
                            not any(client.get('workspace', {}).get('id') == item['id']
                                    for client in clients())):
                        continue
                    # Apps may legitimately open or close while the failed
                    # transaction is pending. Identity and physical monitor
                    # placement are the safety boundary; never move or
                    # rewrite these original workspaces during pre-bank
                    # cleanup.
                    if (actual is None or actual['name'] != item['name'] or
                            actual['monitor'] != item['monitor']):
                        raise DisplayError('workspace_bank_plan_missing')
                owned = [item for item in current if item['monitor'] == record['output']]
                # SIGKILL may occur after the output was removed but before
                # the journal unlink. Treat that exact already-restored state
                # as idempotent; never remove or infer an unowned output.
                if any(item['windows'] != 0 or item['id'] in original for item in owned):
                    raise DisplayError('workspace_bank_plan_missing')
                return
            import omarchy_workspaces
            bank = record['bank']
            def journal_bank(event):
                if event.get('kind') in ('restore-new-clients', 'restore-owned-clients'):
                    mapping = next((entry for entry in bank['mappings'] if
                                    (entry['origin'], entry['target']) == (event['origin'], event['target'])), None)
                    if mapping is None or (event['kind'] == 'restore-new-clients' and
                                           not any(entry['id'] == event['origin'] and entry['windows'] == 0
                                                   for entry in bank['origins'])):
                        raise DisplayError('invalid_workspace_recovery')
                    mapping.update(clients=event['clients'], windows=event['windows'])
                # Replaying an interrupted restore must not exhaust the
                # bounded journal with the same pending intent every tick.
                if not bank['events'] or bank['events'][-1] != event:
                    bank['events'].append(dict(event))
                self._write(record)
            omarchy_workspaces.restore_bank(self.backend, bank['mappings'], journal_bank,
                                             record['output'], bank['monitor'], bank['block'],
                                             empty_origins={item['id'] for item in bank['origins'] if item['windows'] == 0},
                                             recovery_events=bank['events'])
            shifts = [{'old': event.get('old'), 'new': event.get('new')}
                      for event in bank['events'] if event.get('kind') == 'placeholder-shift']
            omarchy_workspaces.restore_shifts(self.backend, shifts, journal_bank,
                                               record['output'])
            selected = record['workspace']['selected']
            original = next(item for item in record['workspace']['before'] if item['id'] == selected)
            self.backend.focus_workspace(original['id'], original['monitor'])
            return
        original = {item['id']: item for item in record['workspace']['before']}
        selected = original[record['workspace']['selected']]
        current = workspaces(self.backend.workspaces())
        parked = record.get('parked')
        if parked is not None:
            local = next((item for item in current if item['id'] == parked['id']), None)
            if local is not None and local['monitor'] == record['output'] and local['windows']:
                # Removing the output would implicitly relocate user-added apps.
                # Preserve recovery intent rather than moving them unexpectedly.
                raise DisplayError('workspace_moved_locally_recovery_retained')
        plan = []
        for item in current:
            if parked is not None and item['id'] == parked['id']:
                continue
            previous = original.get(item['id'])
            if previous is not None and previous['name'] != item['name']:
                raise DisplayError('workspace_identity_changed_recovery_retained')
            if item['monitor'] == record['output']:
                if item['id'] <= 0: raise DisplayError('unsupported_workspace_recovery')
                plan.append((item, previous['monitor'] if previous else selected['monitor']))
            elif item['id'] == selected['id'] and item['monitor'] != selected['monitor']:
                raise DisplayError('workspace_moved_locally_recovery_retained')
        # Validate the entire plan before moving anything. Each move is
        # independently recoverable from the original mapping after SIGKILL.
        for item, origin in plan:
            self.backend.move_workspace(item['id'], origin)
            self._wait_workspace(record, item, origin)
        actual = next((item for item in workspaces(self.backend.workspaces()) if item['id'] == selected['id']), None)
        if actual is not None:
            self._focus(record, selected, selected['monitor'])

    def _focus(self, record, selected, monitor):
        self.backend.focus_workspace(selected['id'], monitor)
        deadline = time.monotonic() + 2
        while True:
            self._unchanged(record)
            active = self.backend.active_workspace()
            if (active['id'], active['name'], active['monitor']) == (selected['id'], selected['name'], monitor): return
            if time.monotonic() >= deadline: raise DisplayError('workspace_focus_not_confirmed')
            time.sleep(.025)

    def _apply(self, record):
        self._wait(record, lambda actual: actual is not None, 'managed_display_missing')
        self.backend.configure(record['output'], record['layout'], record['x'])
        expected = dict(name=record['output'], width=record['layout']['width'],
                        height=record['layout']['height'], scale=record['layout']['scale'] / 100,
                        x=record['x'], y=0, transform=0)
        self._wait(record, lambda actual: actual == expected, 'desktop_layout_not_applied')

    def _wait(self, record, accepted, failure):
        # Hyprland acknowledges config parsing before the output's next commit.
        # Poll observed geometry; never resend a potentially applied mutation.
        deadline = time.monotonic() + 2
        while True:
            actual = self._unchanged(record)
            if accepted(actual): return
            if time.monotonic() >= deadline: raise DisplayError(failure)
            time.sleep(.025)

    def resize(self, width, height, scale, lease, same_scale=False):
        requested = layout(width, height, scale)
        current = topology(self.backend.outputs())
        if same_scale:
            require_adaptive_scale(current, scale)
        record = self._read()
        if record is None or not hmac.compare_digest(record['lease_hash'], lease_hash(lease)):
            raise DisplayError('display_lease_mismatch')
        previous = copy.deepcopy(record)
        self._unchanged(record, current)
        if self.guard is not None:
            self.guard.before_mutation()
        record['layout'] = requested
        self._write(record)
        if self.guard is not None:
            try:
                self.guard.before_mutation()
            except DisplayError:
                try:
                    self._write(previous)
                except Exception as rollback_error:
                    raise DisplayError('display_configuration_failed') from rollback_error
                raise
        self._apply(record)

    def focus_restored_workspace(self):
        """Best-effort local focus after failed cleanup; never move any apps."""
        record = self._read()  # Includes exact compositor/login identity.
        if record is None or record['workspace'] is None:
            return False
        self._unchanged(record)
        selected = record['workspace']['selected']
        original = next(item for item in record['workspace']['before'] if item['id'] == selected)
        current = workspaces(self.backend.workspaces())
        actual = next((item for item in current if
                       (item['id'], item['name'], item['monitor']) ==
                       (original['id'], original['name'], original['monitor'])), None)
        if actual is None:
            return False
        self._focus(record, actual, original['monitor'])
        return True

    def restore(self):
        record = self._read()
        if record is None:
            return
        self._unchanged(record)
        repair_empty = getattr(self.backend, 'reattach_empty_originals', None)
        originals = record['workspace']['before'] if record['workspace'] is not None else []
        if callable(repair_empty):
            repair_empty(originals)
            self._unchanged(record)
        self._restore_workspaces(record)
        if self._unchanged(record) is not None:
            self.backend.remove(record['output'])
            self._wait(record, lambda actual: actual is None, 'display_restore_not_confirmed')
        if callable(repair_empty):
            repair_empty(originals)
        if topology(self.backend.outputs()) != record['before']:
            raise DisplayError('display_restore_not_confirmed')
        os.unlink(self.JOURNAL, dir_fd=self.directory_fd)
        os.fsync(self.directory_fd)
