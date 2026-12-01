#!/usr/bin/env python3
"""Read-only verified compositor identity for experimental private host IPC.

No listener, password, capture, input or caller-selected path. Not installed by
standard packaging while private-console support remains experimental.
"""
import importlib.util
import json
import os
from pathlib import Path
import socket
import struct


def main():
    if os.environ.get('OMAREMOTE_PRIVATE_LAB')!='1' or os.environ.get('XDG_RUNTIME_DIR')!='/tmp/r' or Path('/dev/input').exists():
        raise RuntimeError('render_only_lab_required')
    here=Path(__file__).resolve().parent
    probe=here.parent/'omaremote-session.py'
    if not probe.is_file():probe=here.parent.parent/'tools/omaremote-session.py'
    spec=importlib.util.spec_from_file_location('session_probe',probe)
    module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    env=module.resolve_environment(dict(os.environ))
    runtime=Path(env['XDG_RUNTIME_DIR'])
    with socket.socket(socket.AF_UNIX) as display:
        display.settimeout(1);display.connect(str(runtime/env['WAYLAND_DISPLAY']))
        pid,uid,_=struct.unpack('3i',display.getsockopt(socket.SOL_SOCKET,socket.SO_PEERCRED,12))
    path=runtime/'hypr'/env['HYPRLAND_INSTANCE_SIGNATURE']/'.omaremote-private.sock'
    print(json.dumps({'pid':pid,'uid':uid,'socket':str(path)}))


if __name__=='__main__':
    try:main()
    except Exception:raise SystemExit('private_context_unavailable') from None
