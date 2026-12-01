#!/usr/bin/env python3
"""Small, bounded owner-API adapter; never changes services or display settings."""
import argparse
import json
import os
from pathlib import Path
import re
import selectors
import stat
import subprocess
import time
import unicodedata

LIMIT = 16384
TIMEOUT = 2.0
MAX_GENERATION = 18446744073709551615


class BridgeError(Exception):
    pass


def identity(instance, generation):
    return (isinstance(instance, str) and re.fullmatch(r"[0-9a-f]{32}", instance) is not None
            and isinstance(generation, str) and re.fullmatch(r"[1-9][0-9]{0,19}", generation) is not None
            and int(generation) <= MAX_GENERATION)


def trusted_file(path):
    """Only fixed regular files, without symlinks or writable ancestry."""
    try:
        for entry in (path, *path.parents):
            info = entry.lstat()
            if stat.S_ISLNK(info.st_mode) or info.st_uid not in (0, os.getuid()):
                return False
            if info.st_mode & 0o022:
                return False
            if entry == path:
                if not stat.S_ISREG(info.st_mode):
                    return False
            elif not stat.S_ISDIR(info.st_mode):
                return False
        return True
    except OSError:
        return False


def installed(kind):
    candidates = {
        "host": (Path.home() / ".local/lib/omaremote/omaremote-host", Path("/usr/bin/omaremote-host")),
        "gui": (Path.home() / ".local/lib/omaremote/omaremote-owner.py", Path("/usr/lib/omaremote/omaremote-owner.py")),
    }
    for path in candidates[kind]:
        if trusted_file(path) and (kind == "gui" or os.access(path, os.X_OK)):
            return path
    return None


def request(host, action, *args):
    # Read at most LIMIT bytes, discard stderr, and kill/reap on any timeout.
    # subprocess.run(capture_output=True) would buffer unbounded output.
    with subprocess.Popen([str(host), "--owner-request", action, *args],
                          stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, close_fds=True) as proc:
        try:
            output = bytearray()
            deadline = time.monotonic() + TIMEOUT
            with selectors.DefaultSelector() as selector:
                selector.register(proc.stdout, selectors.EVENT_READ)
                while True:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0 or not selector.select(remaining):
                        raise BridgeError("timeout")
                    chunk = os.read(proc.stdout.fileno(), 4096)
                    if not chunk:
                        break
                    output.extend(chunk)
                    if len(output) > LIMIT:
                        raise BridgeError("oversized")
            code = proc.wait(timeout=max(0.001, deadline - time.monotonic()))
            data = json.loads(output)
            if code != 0 or not isinstance(data, dict) or data.get("ok") is not True:
                raise BridgeError("rejected")
            return data
        except (OSError, ValueError, subprocess.TimeoutExpired, BridgeError) as error:
            proc.kill()
            proc.wait()
            raise BridgeError("Host request failed") from error


def view(state, message, can_open=False, **fields):
    return dict(schemaVersion=1, state=state, message=message, device="",
                instance="", generation="", can_disconnect=False, can_open=can_open, **fields)


def session(host, can_open):
    data = request(host, "session-status")
    active, recovering = data.get("active"), data.get("recovering")
    instance, generation = data.get("instance"), data.get("generation_text")
    device = data.get("device_name")
    if device is None or device == "":
        device = "Remote device"
    if (type(active) is not bool or type(recovering) is not bool
            or not isinstance(instance, str) or not re.fullmatch(r"[0-9a-f]{32}", instance)
            or not isinstance(generation, str) or not re.fullmatch(r"0|[1-9][0-9]{0,19}", generation)
            or int(generation) > MAX_GENERATION
            or not isinstance(device, str) or len(device) > 256
            or any(unicodedata.category(char).startswith("C") for char in device)):
        raise BridgeError("Incompatible status")
    reason = data.get("reason_code")
    if not isinstance(reason, str) or not re.fullmatch(r"[a-z0-9_]{1,80}", reason):
        raise BridgeError("Incompatible status")
    if recovering:
        result = view("recovering", "Restoring the desktop. Open the host app if this persists.", can_open)
    elif active:
        if not identity(instance, generation):
            raise BridgeError("Incompatible active session")
        result = view("connected", "Remote session active.", can_open)
        result.update(device=device, instance=instance, generation=generation, can_disconnect=True)
    elif reason not in ("ready", "idle", "none"):
        result = view("attention", "The host needs attention. Open the host app for diagnostics.", can_open)
    else:
        result = view("ready", "Host available. No remote session is active.", can_open)
    return result


def run(action, instance=None, generation=None):
    gui = installed("gui")
    if action == "open":
        if not gui:
            return view("not-installed", "Install or repair the Omaremote host app first.")
        subprocess.Popen(["/usr/bin/python3", "-I", str(gui)], stdin=subprocess.DEVNULL,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         start_new_session=True, close_fds=True)
        return view("action", "Host app launch requested.", True)
    host = installed("host")
    if not host:
        return view("not-installed", "Install or repair the Omaremote host first.", bool(gui))
    if action == "disconnect":
        if not identity(instance, generation):
            raise BridgeError("Invalid session identity")
        current = session(host, bool(gui))
        if (not current["can_disconnect"] or current["instance"] != instance
                or current["generation"] != generation):
            return view("stale", "The session changed. Refresh before disconnecting.", bool(gui))
        request(host, "take-control", "--generation", generation, "--instance", instance)
        return view("action", "Disconnect requested. The host is restoring the desktop.", bool(gui))
    return session(host, bool(gui))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("status", "open", "disconnect"))
    parser.add_argument("--instance")
    parser.add_argument("--generation")
    args = parser.parse_args()
    try:
        result = run(args.action, args.instance, args.generation)
    except (BridgeError, OSError):
        result = view("unavailable", "Cannot reach the host. Open the host app to check status.", bool(installed("gui")))
    print(json.dumps(result, ensure_ascii=True, separators=(",", ":")))


if __name__ == "__main__":
    main()
