#!/usr/bin/env python3
"""Isolated real-host TLS resource tests; no authenticated desktop operations."""
import argparse
import os
from pathlib import Path
import socket
import ssl
import subprocess
import tempfile
import time


def threads(pid):
    for line in Path(f"/proc/{pid}/status").read_text().splitlines():
        if line.startswith("Threads:"):
            return int(line.split()[1])
    raise AssertionError("Missing thread count")


def health(address, context):
    with socket.create_connection(address, timeout=2) as plain:
        with context.wrap_socket(plain, server_hostname="omaremote.local") as channel:
            channel.sendall(b"GET /health HTTP/1.1\r\nHost: omaremote.local\r\n\r\n")
            assert channel.recv(4096).startswith(b"HTTP/1.1 200 OK")


def slow_request(address, context, prefix):
    started = time.monotonic()
    with socket.create_connection(address, timeout=2) as plain:
        with context.wrap_socket(plain, server_hostname="omaremote.local") as channel:
            channel.settimeout(0.05)
            channel.sendall(prefix)
            while time.monotonic() - started < 13:
                try:
                    channel.sendall(b"x")
                    response = channel.recv(4096)
                    # A malformed request can return 400 only after the deadline;
                    # a connection close/reset is also a bounded failure.
                    if response == b"" or response.startswith(b"HTTP/1.1 400"):
                        break
                except (ssl.SSLError, ConnectionError):
                    break
                except TimeoutError:
                    pass
                time.sleep(0.15)
            else:
                raise AssertionError("Slow request exceeded total deadline")
    elapsed = time.monotonic() - started
    assert 8 <= elapsed < 13, f"Wrong request lifetime: {elapsed:.2f}s"
    return round(elapsed, 2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", type=Path, required=True)
    args = parser.parse_args()
    binary = args.host.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="omaremote-limits-") as temporary:
        directory = Path(temporary)
        cert = directory / "cert.pem"
        key = directory / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt",
                        "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj",
                        "/CN=omaremote.local", "-keyout", str(key), "-out", str(cert)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        context = ssl.create_default_context(cafile=str(cert))
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            address = reservation.getsockname()
        environment = os.environ.copy()
        environment["OMAREMOTE_STATE_DIR"] = str(directory / "state")
        with (directory / "host.log").open("wb") as log:
            host = subprocess.Popen([str(binary), "--bind", f"{address[0]}:{address[1]}",
                                     "--tls-cert", str(cert), "--tls-key", str(key),
                                     "--no-notification"], env=environment, stdout=log, stderr=log)
            sockets = []
            try:
                deadline = time.monotonic() + 10
                while True:
                    try:
                        health(address, context)
                        break
                    except (OSError, AssertionError):
                        assert host.poll() is None, "Isolated host exited"
                        assert time.monotonic() < deadline, "Host failed to start"
                        time.sleep(0.05)
                # Fill the pre-auth worker pool with incomplete TLS records.
                time.sleep(0.1)
                baseline = threads(host.pid)
                assert baseline == 3, "Expected main, watchdog and local owner listener"
                started = time.monotonic()
                for _ in range(32):
                    channel = socket.create_connection(address, timeout=2)
                    channel.sendall(b"\x16\x03\x03\x40\x00")
                    sockets.append(channel)
                time.sleep(0.1)
                assert threads(host.pid) == baseline + 32, "Expected baseline and 32 workers"
                with socket.create_connection(address, timeout=2) as rejected:
                    rejected.settimeout(2)
                    assert rejected.recv(1) == b"", "Over-limit socket was admitted"
                assert threads(host.pid) == baseline + 32, "Worker count exceeded limit"
                while time.monotonic() - started < 13 and threads(host.pid) > baseline:
                    for channel in sockets:
                        try:
                            channel.sendall(b"\x00")
                        except OSError:
                            pass
                    time.sleep(0.2)
                assert threads(host.pid) == baseline, "TLS drips retained workers past deadline"
                tls_elapsed = round(time.monotonic() - started, 2)
                assert 8 <= tls_elapsed < 13
                for channel in sockets:
                    channel.close()
                sockets.clear()
                health(address, context)
                headers = slow_request(address, context, b"GET /health HTTP/1.1\r\nX-Slow: ")
                body = slow_request(address, context,
                                    b"POST /register HTTP/1.1\r\nContent-Length: 65536\r\n\r\n")
                health(address, context)
                print({"worker_limit": 32, "tls_drip_seconds": tls_elapsed,
                       "header_drip_seconds": headers, "body_drip_seconds": body,
                       "recovery_health": "PASS", "desktop_operations": "NONE"})
            finally:
                for channel in sockets:
                    channel.close()
                host.terminate()
                try:
                    host.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    host.kill()
                    host.wait(timeout=5)


if __name__ == "__main__":
    main()
