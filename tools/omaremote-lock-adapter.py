#!/usr/bin/env python3
"""Stage/install a user-owned native-lock clone with authenticated reconnect.

Preserves the selected native/face locker and its PAM configuration. Never
edits system lock files, unlocks a session, or changes an active locked service.
"""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import socket
import struct
import stat
import subprocess
import tempfile
import time

PLUGIN_ID = 'omaremote.lock'
PRIVATE_PLUGIN_ID = 'omaremote.lock.private-lab'
HERE = Path(__file__).resolve().parent
REPO = HERE.parent
ADAPTER = HERE / 'omarchy-lock/RemoteUnlock.qml'
if not ADAPTER.is_file():
    ADAPTER = REPO / 'linux-server/omarchy-lock/RemoteUnlock.qml'
INSERT = '''
  // Omaremote adapter v1: native password PAM remains the unlock authority.
  function omaremoteCancelPassword() {
    if (passwordPam.active) passwordPam.abort()
    root.authenticatingPassword = false
    root.pendingPassword = ""
  }
  RemoteUnlock { locker: root }
'''


def stage(source, destination):
    source = Path(source).resolve(strict=True)
    destination = Path(destination)
    if destination.exists():
        raise ValueError('Refusing to overwrite an existing stage')
    manifest = json.loads((source / 'manifest.json').read_text())
    if manifest.get('id') == PRIVATE_PLUGIN_ID or manifest.get('omarchy', {}).get('omaremote', {}).get('privateAuthLab'):
        raise ValueError('Private-auth review stages cannot be installed or restaged')
    if manifest.get('id') != 'omarchy.lock' and manifest.get('omarchy', {}).get('clonedFrom') != 'omarchy.lock':
        raise ValueError('The selected service is not a native Omarchy lock clone')
    if manifest.get('entryPoints', {}).get('service') != 'Service.qml':
        raise ValueError('Unsupported lock entry point')
    service = (source / 'Service.qml').read_text()
    if ((source / 'RemotePrivateAuth.qml').exists() or
            re.search(r'\bRemotePrivateAuth\s*\{', service) or
            re.search(r'(?m)^[ \t]*import\s+Omaremote\.Native(?:\s|$)', service)):
        raise ValueError('Experimental native-auth sources cannot be selected by the normal installer')
    required = ['id: root', 'id: passwordPam', 'function submitPassword(',
                'function resetAuthenticationState(', 'function startFingerprint(',
                'authenticatingPassword', 'pendingPassword', 'passwordPamConfigured']
    if not all(value in service for value in required) or not service.rstrip().endswith('}'):
        raise ValueError('Native locker API is incompatible; no files changed')
    if 'RemoteUnlock {' in service or 'omaremoteCancelPassword' in service:
        raise ValueError('This source already contains a remote lock adapter')
    if any(path.is_symlink() for path in source.rglob('*')):
        raise ValueError('Refusing symlinked lock plugin files')
    shutil.copytree(source, destination)
    try:
        shutil.copy2(ADAPTER, destination / 'RemoteUnlock.qml')
        end = service.rfind('}')
        (destination / 'Service.qml').write_text(service[:end] + INSERT + service[end:])
        previous = manifest['id']
        manifest.update(id=PLUGIN_ID, name='Omaremote ' + manifest.get('name', 'Lock Screen'))
        metadata = manifest.setdefault('omarchy', {})
        metadata['clonedFrom'] = 'omarchy.lock'
        metadata['omaremote'] = {'adapterVersion': 1, 'previousPlugin': previous,
            'sourceServiceSha256': hashlib.sha256(service.encode()).hexdigest()}
        (destination / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    except BaseException:
        shutil.rmtree(destination)
        raise
    return manifest


def stage_private_auth(source, destination):
    """Experimental hold-only adapter. Never selected or installed by this API."""
    manifest = stage(source, destination)
    destination = Path(destination)
    try:
        shutil.copy2(ADAPTER.with_name('RemotePrivateAuth.qml'), destination / 'RemotePrivateAuth.qml')
        service = (destination / 'Service.qml').read_text()
        if service.count(INSERT) != 1:
            raise ValueError('Shared unlock adapter cannot be isolated from private review stage')
        service = service.replace(INSERT, '', 1)
        (destination / 'RemoteUnlock.qml').unlink()
        end = service.rfind('}')
        addition = '\n  VerifiedNativeChannel { id: omaremoteNativePeer }\n  RemotePrivateAuth { locker: root; passwordContext: passwordPam; experimentalEnabled: Quickshell.env("OMAREMOTE_PRIVATE_LAB") === "1"; verifiedNativeChannel: omaremoteNativePeer; offerToCompositor: true; compositorSocketPath: Quickshell.env("XDG_RUNTIME_DIR") + "/hypr/" + Quickshell.env("HYPRLAND_INSTANCE_SIGNATURE") + "/.omaremote-lock.sock" }\n'
        (destination / 'Service.qml').write_text(service[:end] + addition + service[end:])
        service = (destination / 'Service.qml').read_text()
        imports = re.search(r'(?m)^[ \t]*import\s', service)
        if not imports:
            raise ValueError('Native locker import header is unavailable; private stage refused')
        start = imports.start()
        (destination / 'Service.qml').write_text(service[:start] + 'import Omaremote.Native 1.0\n' + service[start:])
        manifest['omarchy']['omaremote']['privateAuthLab'] = 'hold-only; no unlock or compositor handoff'
        manifest['omarchy']['omaremote']['privateNativePeer'] = 'Omaremote.Native 1.0 required; Qt Wayland kernel peer verified'
        manifest.update(id=PRIVATE_PLUGIN_ID, name='Omaremote private-auth review')
        (destination / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    except BaseException:
        shutil.rmtree(destination)
        raise
    return manifest


def command(*args):
    return subprocess.check_output(args, text=True, timeout=8).strip()


def plugins():
    return json.loads(command('omarchy-shell', 'shell', 'listPlugins'))


def adapter_listening(path):
    try:
        info = path.lstat()
        if (not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid() or
                stat.S_IMODE(info.st_mode) != 0o600):
            return False
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(0.3)
            client.connect(str(path))
            credentials = client.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize('3i'))
            if struct.unpack('3i', credentials)[1] != os.getuid():
                return False
            # A structurally invalid request gets a response before the locker
            # considers authentication. This also works with installed v1 adapters.
            client.sendall(b'{}\n')
            with client.makefile('rb') as response:
                reply = json.loads(response.readline(512))
            return reply == {'protocol': 1, 'nonce': '', 'ok': False, 'error': 'invalid'}
    except (OSError, ValueError):
        return False


def selected_lockers():
    return [plugin['id'] for plugin in plugins() if plugin.get('enabled') and
            (plugin['id'] == 'omarchy.lock' or plugin.get('clonedFrom') == 'omarchy.lock')]


def adapter_selected():
    return selected_lockers() == [PLUGIN_ID]


def confirm_safe_lock_status():
    status = json.loads(command('omarchy-shell', 'lock', 'status'))
    if not isinstance(status, dict) or any(
        status.get(key) is not False for key in ('locked', 'requested', 'pending', 'secure')
    ):
        raise RuntimeError('Native locker did not confirm an unlocked compositor; adapter files retained')


def unlocked():
    value = json.loads(command('omarchy-shell', 'lock', 'status'))
    if value.get('locked') is not False or value.get('secure') is not False:
        raise RuntimeError('Unlock the laptop normally before installing or removing lock integration')


def safe_path(path):
    path = Path(path).absolute()
    for current in reversed([path, *path.parents]):
        info = current.lstat()
        if stat.S_ISLNK(info.st_mode) or (current != Path('/') and info.st_uid not in (0, os.getuid())) or info.st_mode & 0o022:
            raise RuntimeError('Untrusted configuration path')
    return path


def write_config(path, data):
    safe_path(path)
    info = path.stat()
    fd, temporary = tempfile.mkstemp(prefix='.omaremote-lock-', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as output:
            os.fchmod(output.fileno(), stat.S_IMODE(info.st_mode))
            output.write(data); output.flush(); os.fsync(output.fileno())
        os.replace(temporary, path)
        directory_fd = os.open(path.parent, os.O_DIRECTORY)
        try: os.fsync(directory_fd)
        finally: os.close(directory_fd)
    finally:
        if os.path.exists(temporary): os.unlink(temporary)


def replace_selected(config, previous, selected):
    entries = config.setdefault('plugins', [])
    found = [entry for entry in entries if entry.get('id') == previous]
    if previous != 'omarchy.lock' and len(found) != 1:
        raise RuntimeError('The selected lock configuration changed; installation refused')
    if found:
        found[0]['id'] = selected
    else:
        entries.append({'id': selected})
    disabled = config.setdefault('disabledPlugins', [])
    if selected == 'omarchy.lock':
        disabled[:] = [value for value in disabled if value != selected]
    elif 'omarchy.lock' not in disabled:
        disabled.append('omarchy.lock')
    disabled[:] = [value for value in disabled if value != selected]
    restores = config.setdefault('cloneSourceRestores', [])
    if selected == PLUGIN_ID and PLUGIN_ID not in restores:
        restores.append(PLUGIN_ID)  # Native plugin manager disabling this clone must restore a real locker.
    elif previous == PLUGIN_ID:
        restores[:] = [value for value in restores if value != PLUGIN_ID]


def install():
    unlocked()
    selected = [value for value in plugins() if value.get('enabled') and
                (value.get('id') == 'omarchy.lock' or value.get('clonedFrom') == 'omarchy.lock')]
    if len(selected) != 1:
        raise RuntimeError('Exactly one native lock service must be selected')
    previous = selected[0]['id']
    if previous == PRIVATE_PLUGIN_ID:
        raise RuntimeError('Private-auth review clones cannot be selected by the normal installer')
    home = Path.home()
    state = home / '.config/omaremote'
    if (state / 'active-session').exists():
        raise RuntimeError('Disconnect remote sessions and finish recovery before installation')
    binary = home / '.local/lib/omaremote/omaremote-host'
    if command(str(binary), '--prepare-lock-adapter') != 'ready':
        raise RuntimeError('Install a compatible Omaremote host first')
    if previous == PLUGIN_ID:
        raise RuntimeError('Integration is already selected; use its recorded source and review updates explicitly')
    catalog = json.loads(command('omarchy-plugin-catalog'))
    source = next(Path(value['sourceDir']) for value in catalog if value['id'] == previous)
    safe_path(source)
    parent = home / '.config/omarchy/plugins'
    parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    safe_path(parent)
    target = parent / PLUGIN_ID
    if target.exists() or target.is_symlink():
        raise RuntimeError('Refusing to overwrite an existing Omaremote plugin')
    temporary = Path(tempfile.mkdtemp(prefix='.omaremote-lock-stage-', dir=parent))
    temporary.rmdir()
    config_path = safe_path(home / '.config/omarchy/shell.json')
    original = config_path.read_bytes()
    config = json.loads(original)
    backup = Path(tempfile.mkdtemp(prefix='omaremote-lock-setup-', dir=home / '.local/state'))
    (backup / 'shell.json').write_bytes(original)
    (backup / 'shell.json').chmod(0o600)
    installed = False
    applied = None
    try:
        stage(source, temporary)
        command('omarchy-plugin-validate', str(temporary))
        unlocked()
        if config_path.read_bytes() != original:
            raise RuntimeError('Shell configuration changed during staging; no selection changed')
        os.replace(temporary, target)
        installed = True
        command('omarchy-shell', 'shell', 'rescanPlugins')
        deadline = time.monotonic() + 5
        while not any(value['id'] == PLUGIN_ID for value in plugins()):
            if time.monotonic() >= deadline: raise RuntimeError('Staged plugin was not discovered')
            time.sleep(.05)
        replace_selected(config, previous, PLUGIN_ID)
        replacement = (json.dumps(config, indent=2) + '\n').encode()
        unlocked()
        if config_path.read_bytes() != original:
            raise RuntimeError('Shell configuration changed during plugin discovery; retry installation')
        applied = replacement
        write_config(config_path, applied)  # one atomic replacement; never two selected lockers
        path = state / 'desktop/unlock.sock'
        deadline = time.monotonic() + 8
        while not adapter_listening(path):
            if time.monotonic() >= deadline: raise RuntimeError('Lock adapter did not become ready')
            time.sleep(.1)
        if not adapter_selected(): raise RuntimeError('Lock selection did not apply exclusively')
        print('Installed native password reconnect adapter; previous locker preserved: ' + previous)
        print('Configuration backup: ' + str(backup))
    except BaseException:
        current = config_path.read_bytes()
        can_remove = applied is None or current == original
        if applied is not None and current == applied:
            unlocked()  # never destroy or replace a now-secure lock during rollback
            write_config(config_path, original)
            can_remove = True
        if installed and can_remove:
            shutil.rmtree(target)
            command('omarchy-shell', 'shell', 'rescanPlugins')
        raise
    finally:
        if temporary.exists(): shutil.rmtree(temporary)


def remove():
    unlocked()
    home = Path.home()
    target = safe_path(home / '.config/omarchy/plugins' / PLUGIN_ID)
    manifest = json.loads((target / 'manifest.json').read_text())
    metadata = manifest.get('omarchy', {}).get('omaremote', {})
    previous = metadata.get('previousPlugin')
    if metadata.get('adapterVersion') != 1 or not previous:
        raise RuntimeError('This is not a managed Omaremote lock adapter')
    current = selected_lockers()
    if PLUGIN_ID not in current:
        if len(current) != 1:
            raise RuntimeError('Exactly one native locker must be selected; adapter files retained')
        confirm_safe_lock_status()
        shutil.rmtree(target)
        command('omarchy-shell', 'shell', 'rescanPlugins')
        print('Removed inactive Omaremote lock adapter')
        return
    if not any(value['id'] == previous for value in plugins()):
        raise RuntimeError('The previous lock plugin is missing; restore it before removing integration')
    path = safe_path(home / '.config/omarchy/shell.json')
    config = json.loads(path.read_bytes())
    replace_selected(config, PLUGIN_ID, previous)
    unlocked()
    write_config(path, (json.dumps(config, indent=2) + '\n').encode())
    deadline = time.monotonic() + 8
    while selected_lockers() != [previous]:
        if time.monotonic() >= deadline: raise RuntimeError('Previous locker did not become selected; adapter files retained')
        time.sleep(.1)
    confirm_safe_lock_status()
    if selected_lockers() != [previous]:
        raise RuntimeError('Native locker selection changed; adapter files retained')
    shutil.rmtree(target)
    command('omarchy-shell', 'shell', 'rescanPlugins')
    print('Restored previous native locker: ' + previous)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--stage', type=Path)
    group.add_argument('--stage-private-auth', type=Path)
    group.add_argument('--install', action='store_true')
    group.add_argument('--remove', action='store_true')
    group.add_argument('--check-ready', action='store_true')
    parser.add_argument('--source', type=Path)
    args = parser.parse_args()
    if args.stage_private_auth:
        if not args.source: parser.error("--stage-private-auth requires --source")
        stage_private_auth(args.source, args.stage_private_auth)
        print("Prepared experimental hold-only clone without selecting it: " + str(args.stage_private_auth))
    elif args.stage:
        if not args.source: parser.error('--stage requires --source')
        stage(args.source, args.stage)
        print('Prepared native lock adapter without changing the desktop: ' + str(args.stage))
    elif args.install:
        install()
    elif args.check_ready:
        path = Path.home() / '.config/omaremote/desktop/unlock.sock'
        raise SystemExit(0 if adapter_listening(path) and adapter_selected() else 1)
    else:
        remove()


if __name__ == '__main__':
    main()
