#!/usr/bin/env python3
"""Desktop tool stand-ins for a child host with isolated PATH/state only."""
import base64
import json
import os
import re
from pathlib import Path
import sys
import time

directory = Path(os.environ['OMAREMOTE_TEST_FIXTURE_DIR'])
command = Path(sys.argv[0]).name
args = sys.argv[1:]
status = 0
stdin_text = None
if command == 'wf-recorder':
    # Framing sentinel only, not image quality/decoder acceptance. Never open a
    # Wayland capture connection from the real-input-only scratch test.
    try:
        while True:
            sys.stdout.buffer.write(b'--fixture\r\nContent-Type: image/jpeg\r\nContent-Length: 4\r\n\r\n\xff\xd8\xff\xd9\r\n')
            sys.stdout.buffer.flush()
            time.sleep(1 / 30)
    except BrokenPipeError:
        pass
    sys.exit(0)
elif command == 'grim':
    # Valid one-pixel image: fixture tests protocol/lifecycle, not video quality.
    sys.stdout.buffer.write(base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Y9ZlL8AAAAASUVORK5CYII='))
elif command == 'hyprctl':
    if args == ['cursorpos']:
        print('0, 0')
    elif args == ['-j', 'cursorpos']:
        print((directory/'cursor.json').read_text() if (directory/'cursor.json').exists() else json.dumps({'x':0,'y':0}))
    elif args == ['-j', 'clients']:
        # Browser-action fixture: return only synthetic compositor clients. The
        # native acceptance environment never inherits the real Hyprland socket.
        print((directory/'browser-clients.json').read_text() if (directory/'browser-clients.json').exists() else '[]')
    elif args == ['monitors', '-j']:
        outputs=[dict(name='fixture-output', x=0, y=0, width=1280, height=720, scale=1, transform=0, disabled=False)]
        if (directory/'managed-output.json').exists():outputs.append(json.loads((directory/'managed-output.json').read_text()))
        print(json.dumps(outputs))
    elif len(args) == 2 and args[0] == 'dispatch' and args[1].startswith('hl.dsp.focus({ window = "address:'):
        if (directory / 'legacy-focus-only').exists():
            print('Invalid dispatcher'); status = 1
        else:
            match = re.fullmatch(r'hl\.dsp\.focus\(\{ window = "address:([A-Za-z0-9._:-]+)" \}\)', args[1])
            if match:
                (directory / 'browser-focused').write_text(match[1])
                print('ok')
            else:
                print('Invalid dispatcher'); status = 1
    elif len(args) == 2 and args[0] == 'dispatch' and re.fullmatch(r'hl\.dsp\.cursor\.move\(\{ x = -?\d+, y = -?\d+ \}\)', args[1]):
        if (directory / 'legacy-dispatch-only').exists():
            print('Invalid dispatcher'); status = 1
        else:
            if not (directory/'reject-warp').exists():
                match=re.fullmatch(r'hl\.dsp\.cursor\.move\(\{ x = (-?\d+), y = (-?\d+) \}\)',args[1])
                if match:
                    temporary=directory/'cursor.next';temporary.write_text(json.dumps({'x':int(match[1]),'y':int(match[2])}));temporary.replace(directory/'cursor.json')
            print('Invalid dispatcher' if (directory / 'reject-warp').exists() else 'ok')
    elif args[:2] == ['dispatch', 'movecursor'] and len(args) == 4:
        if not (directory/'reject-warp').exists():
            temporary=directory/'cursor.next';temporary.write_text(json.dumps({'x':int(args[2]),'y':int(args[3])}));temporary.replace(directory/'cursor.json')
        print('Invalid dispatcher' if (directory / 'reject-warp').exists() else 'ok')
    elif args[:2] == ['dispatch', 'focuswindow'] and len(args) == 3 and args[2].startswith('address:'):
        # Record the bounded, fixed-address focus dispatch without touching the
        # real compositor or sending any input.
        address = args[2][len('address:'):]
        if not re.fullmatch(r'[A-Za-z0-9._:-]+', address):
            print('Invalid dispatcher'); status = 1
        else:
            (directory / 'browser-focused').write_text(address)
            print('ok')
    else:
        status = 1
elif command == 'omarchy-cmd-default-browser':
    # Fixed browser-action fixture identity; this is deliberately a desktop
    # id, never a URL or executable supplied by the client.
    print((directory/'default-browser.desktop-id').read_text().strip()
          if (directory/'default-browser.desktop-id').exists()
          else 'fixture-browser.desktop')
elif command == 'omarchy-shell':
    if args == ['lock', 'status']:
        hint = os.environ.get('OMAREMOTE_TEST_LOCK_HINT', 'yes' if (directory / 'locked').exists() else 'no')
        print(json.dumps({'secure': hint == 'yes'}))
    elif args == ['lock', 'lock']:
        attempt = directory / 'lock-attempts'
        count = int(attempt.read_text()) + 1 if attempt.exists() else 1
        attempt.write_text(str(count))
        status = 1 if (directory/'refuse-lock').exists() or count <= int(os.environ.get('OMAREMOTE_TEST_LOCK_FAILURES', '0')) else 0
        if status == 0:
            (directory / 'locked').touch()
            print('ok')
    else:
        status = 1
elif command == 'loginctl':
    if args == ['list-sessions', '--no-legend', '--no-pager']:
        if not (directory/'no-desktop-session').exists():print(f'fixture {os.getuid()} fixture seat0 tty1')
    elif args == ['show-session', 'fixture', '--property=User', '--property=Type', '--property=Class', '--property=Active', '--property=Remote', '--property=TimestampMonotonic']:
        print(f'User={os.getuid()}\nType=wayland\nClass=user\nActive=yes\nRemote=no\nTimestampMonotonic={os.environ.get("OMAREMOTE_TEST_SESSION_TIMESTAMP", "12345")}')
    elif args == ['show-session', 'fixture', '--property=LockedHint', '--value']:
        print(os.environ.get('OMAREMOTE_TEST_LOCK_HINT', 'yes' if (directory / 'locked').exists() else 'no'))
    elif args == ['lock-session', 'fixture']:
        attempt = directory / 'lock-attempts'
        count = int(attempt.read_text()) + 1 if attempt.exists() else 1
        attempt.write_text(str(count))
        status = 1 if (directory/'refuse-lock').exists() or count <= int(os.environ.get('OMAREMOTE_TEST_LOCK_FAILURES', '0')) else 0
        if status == 0:
            (directory / 'locked').touch()
    else:
        status = 1
elif command == 'wl-copy':
    value=sys.stdin.buffer.read()
    stdin_text=value.decode('utf-8')
    (directory / 'clipboard').write_bytes(value)
elif command == 'wl-paste':
    if (directory/'clipboard-failure').exists():status=1
    else:sys.stdout.buffer.write((directory / 'clipboard').read_bytes())
elif command == 'wtype':
    status = 0 if args == ['-'] else 1
    stdin_text = sys.stdin.buffer.read().decode('utf-8')
    (directory / 'typed-text').write_text(stdin_text, encoding='utf-8')
elif command == 'ydotool' and args == ['click', '--next-delay=1', '0x80', '0x81', '0x82']:
    status = 1 if (directory / 'fail-mouse-release').exists() else 0
elif command == 'ydotool' and args and args[0] == 'key' and any(arg.endswith(':1') for arg in args):
    if (directory / 'hold-key').exists():
        (directory / 'key-entered').touch()
        end = time.monotonic() + 4
        while (directory / 'hold-key').exists():
            if time.monotonic() >= end:
                status = 1
                break
            time.sleep(.01)
elif command != 'ydotool':
    status = 1
event = json.dumps(dict(command=command, args=args, status=status, stdin=stdin_text,at=time.monotonic_ns())) + '\n'
fd = os.open(directory / 'events.jsonl', os.O_APPEND | os.O_CREAT | os.O_WRONLY, 0o600)
os.write(fd, event.encode())
os.close(fd)
sys.exit(status)
