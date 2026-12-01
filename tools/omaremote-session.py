#!/usr/bin/env python3
"""Start the host only after its exact local Wayland session is available.

The user manager can start default.target before UWSM imports the desktop
environment. A service's already-running process never receives that later
import. This launcher resolves and verifies it before exposing the listener.
It never imports credentials or guesses the newest compositor/display.
"""
import argparse
import json
import os
from pathlib import Path
import re
import shlex
import socket
import stat
import struct
import subprocess
import sys
import time


class NotReady(RuntimeError):
    pass


def command(*args):
    return subprocess.run(args, check=True, capture_output=True, text=True,
                          timeout=3).stdout


def manager_environment():
    required = {'WAYLAND_DISPLAY', 'HYPRLAND_INSTANCE_SIGNATURE', 'OMARCHY_PATH'}
    wanted = required | {'XDG_SESSION_ID'}
    result = {}
    for line in command('systemctl', '--user', 'show-environment').splitlines():
        if line.partition('=')[0] not in wanted:
            continue
        fields = shlex.split(line)
        if len(fields) != 1 or '=' not in fields[0]:
            raise NotReady('desktop_environment_invalid')
        key, value = fields[0].split('=', 1)
        if not value or len(value) > 4096 or any(ord(c) < 32 for c in value):
            raise NotReady('desktop_environment_invalid')
        result[key] = value
    if not required.issubset(result):
        raise NotReady('desktop_environment_pending')
    return result


def active_session(uid):
    sessions = command('loginctl', 'list-sessions', '--no-legend', '--no-pager')
    ids = [line.split()[0] for line in sessions.splitlines() if line.split()]
    if len(ids) > 32:
        raise NotReady('desktop_session_ambiguous')
    candidates = []
    for session in ids:
        if not re.fullmatch(r'[A-Za-z0-9-]{1,128}', session):
            raise NotReady('desktop_session_invalid')
        properties = dict(line.split('=', 1) for line in command(
            'loginctl', 'show-session', session, '--property=User',
            '--property=Type', '--property=Class', '--property=Active',
            '--property=Remote').splitlines() if '=' in line)
        if all(properties.get(key) == value for key, value in {
            'User': str(uid), 'Type': 'wayland', 'Class': 'user',
            'Active': 'yes', 'Remote': 'no',
        }.items()):
            candidates.append(session)
    if len(candidates) != 1:
        raise NotReady('desktop_session_ambiguous')
    return candidates[0]


def compositor_session(pid, uid):
    process = Path('/proc') / str(pid)
    if process.stat().st_uid != uid:
        raise NotReady('compositor_owner_mismatch')
    # Read only this process's environment, retaining only its session ID.
    for entry in (process / 'environ').read_bytes().split(b'\0'):
        if entry.startswith(b'XDG_SESSION_ID='):
            return entry.partition(b'=')[2].decode('ascii')
    raise NotReady('compositor_session_missing')


def verify_display(path, pid, uid):
    info = path.lstat()
    if not stat.S_ISSOCK(info.st_mode) or info.st_uid != uid:
        raise NotReady('display_owner_mismatch')
    # The display socket must actually be served by the selected compositor,
    # not just have a matching filename. No Wayland request/input is sent.
    with socket.socket(socket.AF_UNIX) as connection:
        connection.settimeout(1)
        connection.connect(str(path))
        peer_pid, peer_uid, _ = struct.unpack('3i', connection.getsockopt(
            socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize('3i')))
        if peer_uid != uid or peer_pid != pid:
            raise NotReady('display_peer_mismatch')


def trusted_path(path, uid):
    # Packaged Omarchy may symlink its command into /usr/bin. Check the
    # canonical target and every ancestor, rather than rejecting valid packages.
    resolved = path.resolve(strict=True)
    for entry in (resolved, *resolved.parents):
        info = entry.lstat()
        if (entry != Path('/') and info.st_uid not in (0, uid)) or info.st_mode & 0o022:
            raise NotReady('omarchy_installation_untrusted')
    return resolved


def resolve_environment(inherited):
    uid = os.getuid()
    runtime = Path(inherited.get('XDG_RUNTIME_DIR', f'/run/user/{uid}'))
    info = runtime.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != uid or info.st_mode & 0o077:
        raise NotReady('runtime_directory_untrusted')
    manager = manager_environment()
    session = active_session(uid)
    if manager.get('XDG_SESSION_ID', session) != session:
        raise NotReady('desktop_session_mismatch')
    signature = manager['HYPRLAND_INSTANCE_SIGNATURE']
    display = manager['WAYLAND_DISPLAY']
    if not re.fullmatch(r'[A-Za-z0-9_.-]{1,128}', signature):
        raise NotReady('compositor_identity_invalid')
    if not re.fullmatch(r'wayland-[0-9]{1,4}', display):
        raise NotReady('display_identity_invalid')
    instances = json.loads(command('hyprctl', 'instances', '-j'))
    if not isinstance(instances, list) or len(instances) > 16 or any(not isinstance(item, dict) for item in instances):
        raise NotReady('compositor_list_invalid')
    matching = [item for item in instances if item.get('instance') == signature
                and item.get('wl_socket') == display]
    if len(matching) != 1:
        raise NotReady('compositor_not_ready')
    pid = matching[0].get('pid')
    if type(pid) is not int or pid <= 1:
        raise NotReady('compositor_pid_invalid')
    if compositor_session(pid, uid) != session:
        raise NotReady('compositor_session_mismatch')
    verify_display(runtime / display, pid, uid)
    omarchy = Path(manager['OMARCHY_PATH'])
    if not omarchy.is_absolute() or '..' in omarchy.parts:
        raise NotReady('omarchy_path_invalid')
    omarchy = trusted_path(omarchy, uid)
    for path in (omarchy / 'bin', omarchy / 'bin/omarchy-shell', omarchy / 'shell/shell.qml'):
        trusted_path(path, uid)
    if active_session(uid) != session:
        raise NotReady('desktop_session_mismatch')
    result = dict(inherited)
    result.update(manager)
    result['XDG_SESSION_ID'] = session
    result['OMARCHY_PATH'] = str(omarchy)
    result['XDG_RUNTIME_DIR'] = str(runtime)
    # default.target often has a minimal PATH without Omarchy's helpers.
    result['PATH'] = str(omarchy / 'bin') + os.pathsep + inherited.get('PATH', '/usr/local/bin:/usr/bin')
    return result


def wait_for_environment(inherited, seconds=30):
    deadline = time.monotonic() + seconds
    while True:
        try:
            return resolve_environment(inherited)
        except NotReady as error:
            reason = str(error)
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
            reason = 'desktop_session_query_unavailable'
        if time.monotonic() >= deadline:
            raise NotReady(reason)
        time.sleep(.25)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Verify readiness without starting or changing the desktop')
    parser.add_argument('binary', nargs='?')
    parser.add_argument('arguments', nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not args.check and (not args.binary or not Path(args.binary).is_absolute()):
        parser.error('An absolute host executable is required')
    if (not args.check and args.arguments == ['--recover-lock'] and
            os.environ.get('SERVICE_RESULT') == 'exit-code' and
            os.environ.get('EXIT_CODE') == 'exited' and os.environ.get('EXIT_STATUS') == '78'):
        # systemd runs ExecStopPost even after a rejected startup. Rust already
        # attempted recovery and retained its journals; do not request another
        # physical lock or turn the non-restarting failure into a new attempt.
        print('desktop_recovery_attention_required: prior recovery failed; intent retained', file=sys.stderr)
        return 0
    # No marker means there is nothing to recover at session shutdown; avoid
    # waiting for a desktop that has already exited. Rust revalidates the path.
    state = Path(os.environ.get('OMAREMOTE_STATE_DIR', str(Path.home() / '.config/omaremote')))
    if not args.check and args.arguments == ['--recover-lock'] and not (state / 'active-session').exists():
        os.execve(args.binary, [args.binary, *args.arguments], dict(os.environ))
    try:
        environment = wait_for_environment(dict(os.environ), 5 if '--recover-lock' in args.arguments else 30)
    except NotReady as error:
        print('desktop_session_start_pending: ' + str(error), file=sys.stderr)
        return 1
    if args.check:
        print('desktop_session_ready')
        return 0
    os.execve(args.binary, [args.binary, *args.arguments], environment)


if __name__ == '__main__':
    raise SystemExit(main())
