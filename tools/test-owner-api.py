#!/usr/bin/env python3
"""Exercise owner CLI and pinned TLS registration with disposable state only."""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import socket
import ssl
import pwd
import sys
import subprocess
import tempfile
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True, type=Path)
    binary = parser.parse_args().host.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="omaremote-owner-api-") as temporary:
        directory = Path(temporary)
        cert, key = directory / "cert.pem", directory / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt",
                        "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj",
                        "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                        "-keyout", str(key), "-out", str(cert)], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
        context = ssl.create_default_context(cafile=str(cert))
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        environment = os.environ.copy()
        environment["OMAREMOTE_STATE_DIR"] = str(directory / "state")
        # Synthetic PAM must never reach the real desktop locker, even if the
        # operator happens to lock the laptop while this fixture is running.
        bin_dir = directory / "bin"
        bin_dir.mkdir()
        shell = bin_dir / "omarchy-shell"
        shell.write_text('#!/bin/sh\nprintf \'{"secure":false,"locked":false}\\n\'\n')
        shell.chmod(0o700)
        environment["PATH"] = str(bin_dir) + os.pathsep + environment["PATH"]
        auth_fixture = None

        def cli(operation, device_id=None, succeeds=True, payload=None):
            command = [str(binary), "--owner-request", operation]
            if device_id is not None:
                command += ["--device-id", device_id]
            result = subprocess.run(command, env=environment, input=None if payload is None else json.dumps(payload).encode(), capture_output=True, timeout=5)
            if not succeeds:
                assert result.returncode != 0
                return None
            assert result.returncode == 0, "Owner CLI failed"
            value = json.loads(result.stdout)
            assert value["ok"] is True
            return value

        def remote(path, body=None, token=None):
            connection = http.client.HTTPSConnection("127.0.0.1", port, context=context, timeout=3)
            headers = {"Content-Type": "application/json"}
            if token is not None:
                headers["Authorization"] = "Bearer " + token
            try:
                connection.request("GET" if body is None else "POST", path,
                                   None if body is None else json.dumps(body), headers)
                response = connection.getresponse()
                data=response.read()
                return response.status, json.loads(data) if data else {}
            finally:
                connection.close()

        with (directory / "host.log").open("wb") as log:
            host = subprocess.Popen([str(binary), "--bind", f"127.0.0.1:{port}", "--tls-cert",
                                     str(cert), "--tls-key", str(key), "--no-notification"],
                                    env=environment, stdout=log, stderr=log)
            try:
                deadline = time.monotonic() + 10
                while True:
                    try:
                        assert remote("/health")[0] == 200
                        break
                    except OSError:
                        assert host.poll() is None, "Disposable host exited"
                        assert time.monotonic() < deadline, "Disposable host did not start"
                        time.sleep(0.05)
                status = cli("status")
                assert status["fingerprint"] == fingerprint and "code" not in status
                first = cli("pair")
                assert first["fingerprint"] == fingerprint
                second = cli("pair")
                assert first["code"] != second["code"]
                assert remote("/register", {"code": first["code"], "device_name": "Expired test"})[0] == 403
                code, registered = remote("/register", {"code": second["code"], "device_name": "Disposable phone"})
                assert code == 200
                assert remote("/register", {"code": second["code"], "device_name": "Replay"})[0] == 403
                assert cli("status")["pairing_available"] is False
                devices = cli("devices")["devices"]
                assert len(devices) == 1 and devices[0]["name"] == "Disposable phone"
                assert set(devices[0]) == {"id", "name"}
                assert registered["token"] not in json.dumps(devices)
                cli("revoke", devices[0]["id"])
                # Rejected before any clipboard/capture/input/session command executes.
                assert remote("/clipboard", token=registered["token"])[0] == 401
                assert cli("devices")["devices"] == []
                closed = cli("pair")
                cli("close-pairing")
                assert remote("/register", {"code": closed["code"], "device_name": "Closed test"})[0] == 403
                cli("revoke", "../state", succeeds=False)
                cli("not-an-operation", succeeds=False)
                assert cli("account-status")["configured"] is False
                username=pwd.getpwuid(os.getuid()).pw_name
                assert remote("/login", {"username":username,"password":"synthetic fixture password","device_name":"Fixture"})[0] == 503
                auth_fixture=subprocess.Popen([sys.executable,str(Path(__file__).with_name('auth-fixture.py')),environment['OMAREMOTE_STATE_DIR']],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
                deadline=time.monotonic()+3
                while not (Path(environment['OMAREMOTE_STATE_DIR'])/'auth/control.sock').exists():
                    assert auth_fixture.poll() is None and time.monotonic()<deadline
                    time.sleep(.02)
                assert cli("account-status")["username"] == username
                assert cli("account-status")["method"] == 'linux-pam'
                assert remote("/login")[0] == 405
                assert remote("/login", {"username":"other-user","password":"synthetic fixture password","device_name":"Fixture"})[0] == 401
                assert remote("/login", {"username":username,"password":"wrong","device_name":"Fixture"})[0] == 401
                code,logged_in=remote("/login", {"username":username,"password":"synthetic fixture password","device_name":"Username login fixture"})
                assert code == 200 and len(logged_in["token"])==48 and len(logged_in["device_id"])==48
                assert len(cli("devices")["devices"])==1
                for _ in range(7):
                    reused_code,reused=remote('/login',{'username':username,'password':'synthetic fixture password','device_name':'Fixture','device_token':logged_in['token']})
                    assert reused_code==200 and reused==logged_in
                assert len(cli('devices')['devices'])==1
                assert remote('/login',{'username':username,'password':'wrong','device_name':'Fixture','device_token':logged_in['token']})[0]==401
                cli("revoke",logged_in["device_id"])
                assert remote("/clipboard",token=logged_in["token"])[0]==401
                cli("set-account",succeeds=False)
                statuses=[remote("/login", {"username":username,"password":"wrong","device_name":"Fixture"})[0] for _ in range(6)]
                assert 429 in statuses and all(status in (401,429) for status in statuses)
                state = Path(environment["OMAREMOTE_STATE_DIR"])
                assert not (state/'account.json').exists()
                assert (state / "owner").stat().st_mode & 0o777 == 0o700
                assert (state / "owner/control.sock").stat().st_mode & 0o777 == 0o600
                assert not (state / "active-session").exists()
                assert host.poll() is None and remote("/health")[0] == 200
                print("PASS: pinned TLS Linux login IPC fixture, wrong user/password, throttle, device revocation and owner controls; no real PAM/desktop operations")
            finally:
                if auth_fixture is not None:
                    auth_fixture.terminate();auth_fixture.wait(timeout=3)
                host.terminate()
                try:
                    host.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    host.kill(); host.wait(timeout=3)


if __name__ == "__main__":
    main()
