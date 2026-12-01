#!/usr/bin/env python3
"""One bounded private-stdio display operation for the host's session owner.

No listener, remote authentication, password, unlock or caller-chosen commands.
The Rust host must authorize the network device/session before invoking this
worker and keep input fenced until it accepts the observed layout response.
"""
import importlib.util
import json
import os
from pathlib import Path
import re
import sys

from managed_display import (DisplayError, Hyprland, ManagedDisplay, ResizeGuard,
                              adaptive_policy, layout, lease_hash, trusted_directory)
try:
    from session_shade import SessionShade
except ImportError:  # Existing staged display-worker bundles remain shade-disabled.
    class SessionShade:
        def __init__(self, *args, **kwargs): pass
        def set_session_environment(self, environment): pass
        def prepare(self, *args, **kwargs): return False
        def prepare_for_restore(self): return False
        def settle(self): return False
        def remove(self): return False


def validate_request(value):
    if not isinstance(value, dict) or value.get('op') not in ('configure', 'recover', 'capabilities'):
        raise DisplayError('invalid_display_request')
    fields = {'op'} if value['op'] != 'configure' else {'op', 'width', 'height', 'scale', 'lease'}
    if set(value) != fields:
        raise DisplayError('invalid_display_request')
    if value['op'] == 'configure':
        layout(value['width'], value['height'], value['scale'])
        lease_hash(value['lease'])
    return value


def resolver():
    directory = Path(__file__).resolve().parent
    path = directory.parent / 'omaremote-session.py'
    if not path.is_file(): path = directory.parent.parent / 'tools/omaremote-session.py'
    spec = importlib.util.spec_from_file_location('desktop_session', path)
    result = importlib.util.module_from_spec(spec); spec.loader.exec_module(result)
    return result


def verified_context(probe, *, with_environment=False):
    environment = probe.resolve_environment(dict(os.environ))
    session = environment['XDG_SESSION_ID']
    started = probe.command('loginctl', 'show-session', session, '--property=TimestampMonotonic', '--value').strip()
    if not re.fullmatch(r'[0-9]{1,20}', started):
        raise DisplayError('invalid_login_session_timestamp')
    identity = dict(uid=os.getuid(), boot=Path('/proc/sys/kernel/random/boot_id').read_text().strip(),
                    compositor=environment['HYPRLAND_INSTANCE_SIGNATURE'], session=session, started=started)
    if with_environment:
        return identity, environment
    return identity


def state_directory(base):
    base = trusted_directory(base, private=False)
    fd = os.open(base, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        try: os.mkdir('desktop-layout', mode=0o700, dir_fd=fd)
        except FileExistsError: pass
        os.fsync(fd)  # persist a newly created directory before any display change
    finally: os.close(fd)
    return trusted_directory(base / 'desktop-layout')


def workspace_capability(backend, environment):
    # Legacy parser detection is a read-only IPC query. A failed query is not
    # evidence that native workspace banking is absent.
    try:
        if not backend._uses_lua():
            return 'legacy', None
        import omarchy_workspaces
        return omarchy_workspaces.capability(backend, environment)
    except (DisplayError, RuntimeError):
        return 'unsupported', 'workspace_compatibility_unavailable'


def execute(request, base, probe=None, backend_factory=Hyprland,
            guard_factory=ResizeGuard, shade_factory=SessionShade):
    validate_request(request)  # reject unknown fields/paths before querying context
    if request['op'] == 'capabilities':
        trusted_directory(base, private=False)
        identity, environment = verified_context(probe if probe is not None else resolver(), with_environment=True)
        guard = guard_factory(base)
        try:
            reason = guard.status()
        except DisplayError as error:
            reason = str(error)
        if reason is not None:
            return dict(ok=True, supported=False, reason=reason)
        try:
            backend = backend_factory(identity['compositor'])
            policy = adaptive_policy(backend.outputs())
        except DisplayError as error:
            if str(error) == 'unsupported_display_topology':
                return dict(ok=True, supported=False, reason=str(error))
            raise
        if policy['supported'] and workspace_capability(backend, environment)[0] == 'unsupported':
            # Existing clients understand this bounded category and can keep
            # the host-sized view without a failed media-start transaction.
            return dict(ok=True, supported=False, reason='unsupported_display_topology')
        return dict(ok=True, **policy)
    directory = state_directory(base)
    guard = guard_factory(base)
    # Cosmetic only: shade errors must never block or alter the guarded
    # display transaction. The managed-display journal remains authoritative.
    shade = shade_factory(base)
    # With no display intent, cosmetic cleanup needs no compositor context.
    # Use the configure worker's lock before deciding that cleanup is complete.
    if request['op'] == 'recover':
        directory_fd, lock_fd = ManagedDisplay.acquire_state_lock(directory)
        try:
            try:
                os.stat(ManagedDisplay.JOURNAL, dir_fd=directory_fd, follow_symlinks=False)
            except FileNotFoundError:
                try: shade.remove()
                except Exception: pass
                if not (directory / 'take-control-bind.json').exists():
                    guard.clear_auto_latch()
                    return {'ok': True}
        finally:
            os.close(lock_fd)
            os.close(directory_fd)
    identity, session_environment = verified_context(probe if probe is not None else resolver(), with_environment=True)
    try:
        shade.set_session_environment(session_environment)
    except Exception:
        # Do not let an optional UI helper alter display authorization.
        pass
    manager = ManagedDisplay(directory, identity, backend_factory(identity['compositor']),
                             guard=guard)
    shade.backend = manager.backend
    shade_started = False
    try:
        if request['op'] == 'recover':
            try: shade.prepare_for_restore()
            except Exception: pass
            try:
                manager.restore()
            except Exception:
                # Cosmetic coverage must not trap the local user while a
                # durable restore remains blocked. Preserve its retry binding
                # and every journal; native security is managed by the host.
                try: shade.remove_visual_only()
                except Exception: pass
                try: manager.focus_restored_workspace()
                except Exception: pass
                raise
            try: shade.remove()
            except Exception: pass
            guard.clear_auto_latch()
            return {'ok': True}
        if manager._read() is None:
            kind, _ = workspace_capability(manager.backend, session_environment)
            if kind not in ('legacy', 'supported'):
                # A mode/config may change after capabilities were read. This
                # refusal precedes shade, intent and compositor mutation, so
                # the existing inhibited-resize fallback is safe to use.
                raise DisplayError('resizing_inhibited')
            guard.clear_auto_latch()
            if getattr(shade, 'enabled', False):
                guard.before_mutation()  # never shade an inhibited gaming desktop
            try: shade_started = bool(shade.prepare(manager.backend.outputs()))
            except Exception: pass
            output = manager.begin(request['width'], request['height'], request['scale'], request['lease'],
                                   handoff=True, same_scale=True, omarchy_bank=kind == 'supported',
                                   workspace_env=session_environment)
            try:
                shade.settle()
            except Exception:
                pass
        else:
            manager.resize(request['width'], request['height'], request['scale'], request['lease'], same_scale=True)
            output = manager._read()['output']
        return dict(ok=True, output=output, width=request['width'], height=request['height'], scale=request['scale'])
    except Exception:
        if shade_started:
            try: shade.remove()
            except Exception: pass
        raise
    finally:
        manager.close()


WORKSPACE_FAILURES = frozenset({
    'omarchy_workspace_eval_failed', 'omarchy_workspace_adopt_unconfirmed',
    'omarchy_workspace_clients_invalid', 'omarchy_workspace_clients_unavailable',
    'omarchy_workspace_target_collision', 'omarchy_workspace_target_bank_full',
    'omarchy_workspace_client_identity', 'omarchy_workspace_restore_client_moved',
    'omarchy_workspace_restore_foreign_placement', 'omarchy_workspace_restore_identity',
    'omarchy_workspace_restore_new_app', 'omarchy_workspace_restore_new_app_collision',
    'omarchy_workspace_restore_new_app_unconfirmed', 'omarchy_workspace_restore_unconfirmed',
    'omarchy_workspace_restore_collision', 'omarchy_workspace_restore_shift_invalid',
    'omarchy_workspace_restore_shift_collision', 'omarchy_workspace_restore_shift_foreign',
})


def backend_failure(error):
    # Never expose arbitrary Lua replies, paths or application titles. Keep a
    # closed category through the worker boundary so restore failures can be
    # diagnosed without another blind physical retry.
    from omarchy_workspaces import WorkspaceCompatibilityError
    category = str(error).split(':', 1)[0]
    if isinstance(error, WorkspaceCompatibilityError) and category in WORKSPACE_FAILURES:
        return {'ok': False, 'error': category}
    return {'ok': False, 'error': 'display_backend_unavailable'}


def main():
    try:
        data = sys.stdin.buffer.read(4097)
        if not data or len(data) > 4096: raise DisplayError('invalid_display_request')
        request = validate_request(json.loads(data))
        base = Path(os.environ.get('OMAREMOTE_STATE_DIR', str(Path.home() / '.config/omaremote')))
        response = execute(request, base)
    except DisplayError as error:
        # Domain errors are fixed categories, never request values/passwords.
        response = {'ok': False, 'error': str(error)}
    except Exception as error:
        response = backend_failure(error)
    print(json.dumps(response), flush=True)
    return 0 if response['ok'] else 1


if __name__ == '__main__': raise SystemExit(main())
