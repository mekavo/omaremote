#!/usr/bin/env python3
"""Synthetic auth socket for isolated integration tests; never calls PAM."""
import json, os, pathlib, pwd, socket, stat, sys, tempfile
state=pathlib.Path(sys.argv[1]).resolve(strict=True)
temporary_roots = {pathlib.Path('/tmp'), pathlib.Path(tempfile.gettempdir()).resolve()}
assert state.name == 'state' and state.parent.name.startswith('omaremote-')
assert state.parent.parent in temporary_roots
fixture = state.parent.stat()
assert fixture.st_uid == os.getuid() and stat.S_IMODE(fixture.st_mode) == 0o700
assert state.stat().st_uid == os.getuid()
directory=state/'auth';directory.mkdir(mode=0o700)
listener=socket.socket(socket.AF_UNIX)
listener.bind(str(directory/'control.sock'));os.chmod(directory/'control.sock',0o600)
listener.listen(2)
while True:
    stream,_=listener.accept()
    with stream:
        stream.settimeout(2)
        data=b''
        while b'\n' not in data and len(data)<=4096:
            block=stream.recv(4097-len(data))
            if not block:break
            data+=block
        try:
            value=json.loads(data)
            accepted=value=={'username':pwd.getpwuid(os.getuid()).pw_name,'password':'synthetic fixture password'}
        except (ValueError,TypeError):accepted=False
        stream.sendall(json.dumps({'ok':True} if accepted else {'ok':False,'error':'rejected'}).encode()+b'\n')
