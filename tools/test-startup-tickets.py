#!/usr/bin/env python3
"""Exercise startup cancellation against a disposable host and media worker."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
HOST = ROOT / "linux-server/target/release/omaremote-host"


def wait_for(predicate):
    deadline = time.monotonic() + 8
    while not predicate():
        if time.monotonic() >= deadline:
            raise TimeoutError("Disposable startup fixture did not reach expected state")
        time.sleep(.05)


def test_startup(root):
    state = root / "state"
    state.mkdir(mode=0o700)
    tokens = {"first": "a" * 48, "other": "b" * 48}
    ids = {"first": "c" * 48, "other": "d" * 48}
    registry = state / "devices.json"
    registry.write_text(json.dumps({
        ids[name]: {"name": name, "token_hash": hashlib.sha256(token.encode()).hexdigest()}
        for name, token in tokens.items()
    }))
    registry.chmod(0o600)

    commands = root / "bin"
    commands.mkdir(mode=0o700)
    for tool in ("hyprctl", "loginctl", "omarchy-shell", "wf-recorder", "ydotool"):
        target = commands / tool
        shutil.copyfile(ROOT / "tools/system-fixture.py", target)
        target.chmod(0o700)
    worker = root / "worker.py"
    worker.write_text("""import json, os, pathlib, sys, time
root = pathlib.Path(__file__).parent
config = json.loads(sys.stdin.readline())
with (root / 'workers').open('a') as output:
    print(os.getpid(), file=output)
while (root / 'delay').exists():
    time.sleep(.02)
print(json.dumps({'type': 'ready', 'video_quality_profile': config['video_quality_profile']}), flush=True)
print(json.dumps({'type': 'state', 'state': 'connected'}), flush=True)
for _ in sys.stdin:
    pass
""")
    cert, key = root / "cert.pem", root / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                    "-nodes", "-days", "1", "-subj", "/CN=localhost", "-keyout", key, "-out", cert],
                   check=True, capture_output=True)
    tls = ssl.create_default_context(cafile=str(cert))
    tls.check_hostname = False
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    env = dict(os.environ, PATH=f"{commands}:" + os.environ["PATH"],
               OMAREMOTE_STATE_DIR=str(state), OMAREMOTE_TEST_FIXTURE_DIR=str(root))
    for variable in ("WAYLAND_DISPLAY", "HYPRLAND_INSTANCE_SIGNATURE", "DISPLAY"):
        env.pop(variable, None)

    def connect():
        return http.client.HTTPSConnection("127.0.0.1", port, context=tls, timeout=5)

    def health():
        with connection() as conn:
            try:
                conn.request("GET", "/health")
                return conn.getresponse().status == 200
            except ConnectionRefusedError:
                return False

    @contextmanager
    def connection():
        conn = connect()
        try:
            yield conn
        finally:
            conn.close()

    @contextmanager
    def host():
        with (root / "host.log").open("ab") as log:
            process = subprocess.Popen([HOST, "--bind", f"127.0.0.1:{port}", "--tls-cert", cert,
                                        "--tls-key", key, "--no-notification", "--media-helper", worker],
                                       env=env, stdout=log, stderr=log)
            try:
                wait_for(lambda: process.poll() is not None or health())
                assert process.poll() is None, "Disposable host exited before readiness"
                yield
            finally:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=3)

    def request(path, body, *, device="first", drop_reply=False, lease=None):
        with connection() as conn:
            headers = {"Authorization": "Bearer " + tokens[device], "X-Omaremote-Protocol": "2"}
            if lease is not None:
                headers["X-Omaremote-Session"] = lease
            conn.request("POST", path, json.dumps(body), headers=headers)
            if drop_reply:
                return None
            response = conn.getresponse()
            payload = response.read()
            return response.status, json.loads(payload) if payload else None

    def prepare(**kwargs):
        status, response = request("/media/prepare", {}, **kwargs)
        assert status == 200
        return response["ticket"]

    def start(ticket, **kwargs):
        return request("/media/start", {"startup_ticket": ticket}, **kwargs)

    def cancel(ticket, **kwargs):
        return request("/media/cancel", {"ticket": ticket}, **kwargs)[0]

    def workers():
        log = root / "workers"
        return [int(pid) for pid in log.read_text().splitlines()] if log.exists() else []

    with host():
        request("/media/prepare", {}, drop_reply=True)
        ticket = prepare()
        assert not (state / "active-session").exists()
        assert start(ticket, device="other")[0] == 409
        assert cancel(ticket, device="other") == 409
        assert cancel(ticket) == 204
        assert start(ticket)[0] == 409
        assert not workers()

        waiting = prepare()
        delay = root / "delay"
        delay.touch()
        with ThreadPoolExecutor(max_workers=1) as executor:
            pending = executor.submit(start, waiting)
            wait_for(lambda: workers() or pending.done())
            assert workers(), "Worker did not initialize"
            assert cancel(waiting) == 409
            assert start(waiting)[0] == 409
            delay.unlink()
            assert pending.result(timeout=5)[0] == 409
        wait_for(lambda: cancel(waiting) == 204)
        assert not Path("/proc", str(workers()[0])).exists()

        (root / "locked").unlink(missing_ok=True)
        completed = prepare()
        status, reply = start(completed)
        assert status == 200 and reply["session"] == completed
        assert start(completed) == (status, reply)
        assert len(workers()) == 2
        refusal = root / "refuse-lock"
        attempts = root / "lock-attempts"
        before = attempts.read_text()
        refusal.touch()
        assert cancel(completed) == 409
        wait_for(lambda: attempts.read_text() != before)
        assert cancel(completed) == 409
        refusal.unlink()
        wait_for(lambda: cancel(completed) == 204)
        assert not Path("/proc", str(workers()[-1])).exists()

        (root / "locked").unlink(missing_ok=True)
        lost = prepare()
        start(lost, drop_reply=True)
        wait_for(lambda: len(workers()) == 3)
        wait_for(lambda: cancel(lost) == 204)
        assert not Path("/proc", str(workers()[-1])).exists()
        assert not (state / "active-session").exists()

    with host():
        assert start(lost)[0] == 409
        assert cancel(lost) == 409

        (root / "locked").unlink(missing_ok=True)
        revoked = prepare()
        delay.touch()
        with ThreadPoolExecutor(max_workers=1) as executor:
            pending = executor.submit(start, revoked)
            wait_for(lambda: len(workers()) == 4 or pending.done())
            assert len(workers()) == 4, "Worker did not initialize before revocation"
            response = subprocess.run([HOST, "--owner-request", "revoke", "--device-id", ids["first"]],
                                      env=env, check=True, capture_output=True, timeout=3)
            assert json.loads(response.stdout)["ok"] is True
            delay.unlink()
            assert pending.result(timeout=5)[0] == 409
        wait_for(lambda: not (state / "active-session").exists())
        assert not Path("/proc", str(workers()[-1])).exists()
        assert start(revoked)[0] == 401

        previous = None
        prepare_ms = []
        for _ in range(3):
            (root / "locked").unlink(missing_ok=True)
            started_at = time.perf_counter()
            ticket = prepare(device="other")
            prepare_ms.append((time.perf_counter() - started_at) * 1000)
            assert ticket != previous
            status, reply = start(ticket, device="other")
            assert status == 200 and reply["session"] == ticket
            if previous is not None:
                assert request("/session/heartbeat", {}, device="other", lease=previous)[0] == 409
            assert request("/session/heartbeat", {}, device="other", lease=ticket)[0] == 204
            assert request("/session/close", {}, device="other", lease=ticket)[0] == 204
            assert not Path("/proc", str(workers()[-1])).exists()
            assert not (state / "active-session").exists()
            previous = ticket
        print("Loopback prepare round trips (ms):", ", ".join(f"{value:.1f}" for value in prepare_ms))

        (root / "locked").unlink(missing_ok=True)
        deadline_ticket = prepare(device="other")
        assert request("/media/start", {"startup_ticket": deadline_ticket, "lock_on_disconnect": False},
                       device="other")[0] == 200
        worker_pid = workers()[-1]
        peer = {"device": "other", "lease": deadline_ticket}
        background = {"sequence": 1, "background": True}
        sent_at = time.monotonic()
        assert request("/session/heartbeat", background, **peer)[0] == 204
        acknowledged_at = time.monotonic()
        for offset in (*range(4, 60, 4), 59):
            time.sleep(max(0, sent_at + offset - time.monotonic()))
            assert request("/session/heartbeat", background, **peer)[0] == 204
        time.sleep(max(0, acknowledged_at + 60.3 - time.monotonic()))
        assert request("/session/visibility", {"sequence": 2, "background": False}, **peer)[0] == 409
        assert request("/session/heartbeat", {}, **peer)[0] == 409
        wait_for(lambda: not (state / "active-session").exists())
        assert not Path("/proc", str(worker_pid)).exists()
        assert not (root / "locked").exists(), "Background expiry ignored the negotiated lock preference"
        print("Background deadline rejected late resume despite continued heartbeats.")




if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="omaremote-ticket-") as directory:
        test_startup(Path(directory))
    print("Startup ticket HTTPS regression passed.")
