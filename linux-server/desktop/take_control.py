"""Session-owned local Take-control shortcut.

The shortcut is registered through the compositor's live control channel for
one managed session only.  It is never written to the user's Hyprland config.
The command bound to it re-reads the owner instance and generation at trigger
time, so a stale keybind cannot take over a replacement host.
"""

from __future__ import annotations

import json
import fcntl
import os
from pathlib import Path
import re
import shlex
import secrets
import stat
import subprocess
import sys
from typing import Any


KEYS = "SUPER + CTRL + Escape"
SLOT = "__omaremote_take_control_v1"
DESCRIPTION = "Omaremote runtime takeover"
MODMASK = 68
STATE_NAME = "take-control-bind.json"
INSTANCE_RE = re.compile(r"^[0-9a-f]{32}$")
GENERATION_RE = re.compile(r"^(0|[1-9][0-9]{0,19})$")
MAX = 4096


class TakeControlError(RuntimeError):
    pass


def _generation(value: Any) -> str:
    if type(value) is int:
        value = str(value)
    if not isinstance(value, str) or not GENERATION_RE.fullmatch(value) or not 0 < int(value) <= 2**64 - 1:
        raise TakeControlError("invalid owner generation")
    return value


def _instance(value: Any) -> str:
    if not isinstance(value, str) or not INSTANCE_RE.fullmatch(value):
        raise TakeControlError("invalid owner instance")
    return value


def _state_path(state_dir: Path) -> Path:
    state_dir = Path(state_dir)
    if (not state_dir.is_absolute() or ".." in state_dir.parts or
            state_dir.is_symlink() or not state_dir.is_dir()):
        raise TakeControlError("untrusted state directory")
    info = state_dir.stat()
    if info.st_uid != os.getuid() or info.st_mode & 0o022:
        raise TakeControlError("untrusted state directory")
    directory = state_dir / "desktop-layout"
    directory.mkdir(mode=0o700, exist_ok=True)
    from managed_display import trusted_directory
    trusted_directory(directory)
    path = directory / STATE_NAME
    if len(str(path)) > 4096:
        raise TakeControlError("invalid state path")
    return path


def _target(entry: Any) -> bool:
    if not isinstance(entry, dict):
        return False
    modmask = entry.get("modmask")
    key = str(entry.get("key", "")).lower()
    return type(modmask) is int and modmask == MODMASK and key in {"esc", "escape"} and not entry.get("mouse", False)


def _binds(backend) -> list[dict[str, Any]]:
    try:
        value = json.loads(backend.call("-j", "binds"))
    except (TypeError, ValueError, TakeControlError) as error:
        raise TakeControlError("invalid compositor bindings") from error
    if not isinstance(value, list) or len(value) > 2048 or any(not isinstance(item, dict) for item in value):
        raise TakeControlError("invalid compositor bindings")
    return [item for item in value if _target(item)]


def _write_state(path: Path, value: dict[str, Any]) -> None:
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="ascii") as stream:
            json.dump(value, stream, sort_keys=True, separators=(",", ":"))
            stream.write("\n"); stream.flush(); os.fsync(stream.fileno())
        os.replace(temporary, path)
    except Exception:
        try: os.unlink(temporary)
        except FileNotFoundError: pass
        raise


def _owner_command(owner_binary: Path, expected_instance: str | None = None) -> str:
    path = Path(owner_binary)
    if not path.is_absolute() or not path.is_file() or path.is_symlink():
        raise TakeControlError("untrusted owner executable")
    module = Path(__file__).resolve(strict=True)
    # The values are supplied by this fixed helper, not by a config string.
    # Trigger performs a fresh status read before the fenced owner request.
    args = [sys.executable, "-I", str(module), "--trigger", "--owner-binary", str(path)]
    if expected_instance is not None:
        args += ["--expected-instance", _instance(expected_instance)]
    return " ".join(shlex.quote(item) for item in args)


def _eval(backend, code: str) -> None:
    if backend.call("eval", code).strip() != "ok":
        raise TakeControlError("runtime shortcut unavailable")


def _shade_layer_code():
    # Scope compositor animation suppression to our own layer namespace. QML
    # supplies the fade; a second compositor fade can falsely appear opaque
    # before the cover is actually visible. Reuse one exact owned rule handle.
    return ('if not s.shade_layer or s.shade_layer:is_enabled()==nil then '
            's.shade_layer=hl.layer_rule({match={namespace="^omaremote-session-shade$"},'
            'no_anim=true,animation="none"}) end; s.shade_layer:set_enabled(true); ')


def _deactivate(backend, nonce: str) -> None:
    # Mutate only the exact userdata retained by our closure. Hyprland's
    # unbind/remove methods remove every binding with the same key, so neither
    # is safe for ownership cleanup while a user may edit their bindings.
    _eval(backend, '(function() local s=_G.' + SLOT + '; if s and s.nonce==' +
          json.dumps(nonce) + ' then if s.binding.enabled~=nil then s.binding:set_enabled(false) end; '
          'if s.shade_layer and s.shade_layer:is_enabled()~=nil then s.shade_layer:set_enabled(false) end; s.command=nil end end)()')
    # Verify the postcondition before discarding recovery intent. A replaced
    # nonce belongs to a newer registration and must remain untouched.
    _eval(backend, '(function() local s=_G.' + SLOT + '; if s and s.nonce==' +
          json.dumps(nonce) + ' then assert(s.binding.enabled~=true and s.command==nil); '
          'assert(not s.shade_layer or s.shade_layer:is_enabled()~=true) end end)()')


def _owned_entry(backend, entry: dict[str, Any], *, disabled_only: bool = False) -> bool:
    if entry.get("description") != DESCRIPTION or entry.get("dispatcher") != "__lua":
        return False
    try:
        _eval(backend, '(function() local s=_G.' + SLOT +
              '; assert(s and ' + ('s.binding.enabled==false' if disabled_only else 's.binding.enabled~=nil') + ' and s.binding.arg==' +
              json.dumps(str(entry.get("arg"))) + ') end)()')
        return True
    except RuntimeError:
        return False


def _read_receipt(path: Path) -> str:
    """Read the existing intent receipt without following attacker-owned files."""
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
    except FileNotFoundError as error:
        raise TakeControlError("take-control shortcut is not active") from error
    with os.fdopen(fd, "r", encoding="ascii") as stream:
        info = os.fstat(stream.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or
                info.st_mode & 0o777 != 0o600 or info.st_size > MAX):
            raise TakeControlError("untrusted shortcut state")
        value = json.loads(stream.read(MAX + 1))
    if (not isinstance(value, dict) or value.get("version") != 2 or
            not isinstance(value.get("nonce"), str) or not INSTANCE_RE.fullmatch(value["nonce"])):
        raise TakeControlError("invalid shortcut state")
    return value["nonce"]


def _active_owner(owner_binary: Path, expected_instance: str) -> None:
    result = subprocess.run([str(owner_binary), "--owner-request", "session-status"],
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True, timeout=2, check=False)
    if result.returncode or len(result.stdout or "") > MAX:
        raise TakeControlError("owner status unavailable")
    try:
        value = json.loads(result.stdout)
    except (TypeError, ValueError) as error:
        raise TakeControlError("invalid owner status") from error
    if not isinstance(value, dict) or value.get("ok") is not True or value.get("instance") != expected_instance:
        raise TakeControlError("owner session is no longer active")
    active = value.get("active") is True and value.get("managed") is True and value.get("recovering") is False
    recovering = value.get("active") is False and value.get("recovering") is True
    if not (active or recovering):
        raise TakeControlError("owner session is no longer active")


def _validate_journal(path: Path, signature: str) -> int:
    """Validate the durable display transaction before touching its binding."""
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
    except OSError as error:
        raise TakeControlError("active display journal unavailable") from error
    try:
        info = os.fstat(fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or
                info.st_mode & 0o077 or info.st_size > 65536):
            raise TakeControlError("untrusted display journal")
        stream = os.fdopen(fd, "r", encoding="ascii")
        fd = -1
        with stream:
            try:
                value = json.load(stream)
            except (TypeError, ValueError, UnicodeError) as error:
                raise TakeControlError("invalid display journal") from error
    finally:
        if fd >= 0:
            os.close(fd)
    base_fields = {"version", "identity", "output", "before", "layout", "x", "lease_hash", "workspace"}
    allowed = (base_fields, base_fields | {"parked"}, base_fields | {"bank"},
               base_fields | {"parked", "bank"})
    if (not isinstance(value, dict) or type(value.get("version")) is not int or
            value["version"] not in (2, 3) or set(value) not in allowed):
        raise TakeControlError("invalid display journal")
    identity = value.get("identity")
    if (not isinstance(identity, dict) or set(identity) != {"uid", "boot", "compositor", "session", "started"} or
            type(identity.get("uid")) is not int or identity["uid"] != os.getuid() or
            identity.get("compositor") != signature or
            not all(isinstance(identity.get(key), str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", identity[key])
                    for key in ("boot", "compositor", "session", "started"))):
        raise TakeControlError("display journal identity mismatch")
    if (not isinstance(value.get("output"), str) or
            not re.fullmatch(r"OMAREMOTE-[0-9a-f]{32}", value["output"]) or
            not isinstance(value.get("lease_hash"), str) or
            not re.fullmatch(r"[0-9a-f]{64}", value["lease_hash"]) or
            type(value.get("x")) is not int or not -65536 <= value["x"] <= 65536):
        raise TakeControlError("invalid display journal")
    layout = value.get("layout")
    if (not isinstance(layout, dict) or set(layout) != {"width", "height", "scale"} or
            type(layout["width"]) is not int or type(layout["height"]) is not int or
            type(layout["scale"]) is not int or not 1 <= layout["width"] <= 16384 or
            not 1 <= layout["height"] <= 16384 or not 1 <= layout["scale"] <= 1000):
        raise TakeControlError("invalid display journal")
    if not isinstance(value.get("before"), list) or not value["before"]:
        raise TakeControlError("invalid display journal")
    try:
        from managed_display import topology
        before = topology(value["before"])
    except Exception as error:
        raise TakeControlError("invalid display journal") from error
    if value["output"] in {item["name"] for item in before}:
        raise TakeControlError("display journal ownership conflict")
    return int(identity["started"])


def rearm(backend, state_dir: Path, owner_binary: Path, *, expected_instance: str) -> bool:
    """Recreate the owned runtime binding after a compositor config reload."""
    path = _state_path(state_dir)
    _read_receipt(path)
    instance = _instance(expected_instance)
    binary = Path(owner_binary)
    if not binary.is_absolute() or not binary.is_file() or binary.is_symlink():
        raise TakeControlError("untrusted owner executable")
    signature = os.environ.get("HYPRLAND_INSTANCE_SIGNATURE", "")
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", signature):
        raise TakeControlError("unverified compositor identity")
    try:
        lock_fd = os.open(path.parent / "display.lock", os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC)
    except OSError as error:
        raise TakeControlError("active display lock unavailable") from error
    locked = False
    try:
        info = os.fstat(lock_fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or
                stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
            raise TakeControlError("untrusted display lock")
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            locked = True
        except OSError as error:
            raise TakeControlError("display transaction is busy") from error
        journal = path.parent / "display-recovery.json"
        _validate_journal(journal, signature)
        _active_owner(binary, instance)
        nonce = _read_receipt(path)
        _eval(backend, '(function() local s=_G.' + SLOT + '; if s and s.nonce and s.nonce~=' +
              json.dumps(nonce) + ' then error("shortcut ownership changed") end end)()')
        before = _binds(backend)
        if any(not _owned_entry(backend, entry, disabled_only=True) for entry in before):
            raise TakeControlError("take-control shortcut conflicts with an existing bind")
        command = _owner_command(binary, instance)
        code = ('(function() local s=_G.' + SLOT +
                '; if not s or s.binding.enabled==nil then s={}; s.binding=hl.bind(' +
                json.dumps(KEYS) + ',function() if s.command then hl.exec_cmd(s.command) end end,' +
                '{dont_inhibit=true,submap_universal=true,description=' + json.dumps(DESCRIPTION) +
                '}); _G.' + SLOT + '=s end; s.command=' + json.dumps(command) +
                '; s.nonce=' + json.dumps(nonce) + '; ' + _shade_layer_code() + 's.binding:set_enabled(true) end)()')
        try:
            _eval(backend, code)
            after = _binds(backend)
            if len(after) != 1 or not _owned_entry(backend, after[0]):
                raise TakeControlError("shortcut re-arm was not observed")
        except Exception:
            # IPC can fail after applying the binding. Disable only our exact
            # nonce-owned handle and retain the receipt for normal recovery.
            _deactivate(backend, nonce)
            raise
        return True
    finally:
        if locked:
            try:
                fcntl.flock(lock_fd, fcntl.LOCK_UN)
            except OSError:
                pass
        os.close(lock_fd)


def register(backend, state_dir: Path, owner_binary: Path, *, expected_instance: str | None = None) -> bool:
    """Enable one owned Lua handle, declining conflicts and legacy config."""
    path = _state_path(state_dir)
    if path.exists():
        raise TakeControlError("take-control shortcut already registered")
    _eval(backend, "return true")
    before = _binds(backend)
    if any(not _owned_entry(backend, entry, disabled_only=True) for entry in before):
        raise TakeControlError("take-control shortcut conflicts with an existing bind")
    command = _owner_command(owner_binary, expected_instance)
    nonce = secrets.token_hex(16)
    # Write intent first so an interrupted registration is recoverable. The
    # nonce guards cleanup against a later registration in this compositor.
    _write_state(path, {"version": 2, "nonce": nonce})
    code = ('(function() local s=_G.' + SLOT +
            '; if not s or s.binding.enabled==nil then s={}; s.binding=hl.bind(' +
            json.dumps(KEYS) + ',function() if s.command then hl.exec_cmd(s.command) end end,' +
            '{dont_inhibit=true,submap_universal=true,description=' + json.dumps(DESCRIPTION) + '}); _G.' + SLOT + '=s end; ' +
            's.command=' + json.dumps(command) + '; s.nonce=' + json.dumps(nonce) +
            '; ' + _shade_layer_code() + 's.binding:set_enabled(true) end)()')
    try:
        _eval(backend, code)
        after = _binds(backend)
        if len(after) != 1 or not _owned_entry(backend, after[0]):
            raise TakeControlError("shortcut registration conflicted or was not observed")
    except Exception:
        # If the IPC reply was lost, the compositor may still have registered.
        # A receipt remains if disabling cannot be verified, for later recovery.
        _deactivate(backend, nonce)
        path.unlink()
        raise
    return True


def unregister(backend, state_dir: Path) -> bool:
    """Disable our exact handle; preserve every user binding, including races."""
    path = _state_path(state_dir)
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
    except FileNotFoundError:
        return False
    with os.fdopen(fd, "r", encoding="ascii") as stream:
        info = os.fstat(stream.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or
                info.st_mode & 0o777 != 0o600 or info.st_size > MAX):
            raise TakeControlError("untrusted shortcut state")
        value = json.loads(stream.read(MAX + 1))
    if (not isinstance(value, dict) or value.get("version") != 2 or
            not isinstance(value.get("nonce"), str) or not INSTANCE_RE.fullmatch(value["nonce"])):
        raise TakeControlError("invalid shortcut state")
    _deactivate(backend, value["nonce"])
    path.unlink()
    return True


def trigger(owner_binary: Path, expected_instance: str | None = None) -> bool:
    """Read owner identity, then request fenced takeover or recovery.

    A failed disconnect leaves the owner in durable recovery.  ``take-control``
    is intentionally rejected after recovery starts, but ``retry-recovery``
    is the safe generation-fenced owner API for making progress.  Without
    this branch Super+Ctrl+Esc silently became a no-op while the physical
    session was still covered.
    """
    binary = Path(owner_binary)
    if not binary.is_absolute() or not binary.is_file() or binary.is_symlink():
        raise TakeControlError("untrusted owner executable")
    result = subprocess.run([str(binary), "--owner-request", "session-status"],
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True, timeout=2, check=False)
    if result.returncode or len(result.stdout or "") > MAX:
        raise TakeControlError("owner status unavailable")
    try: value = json.loads(result.stdout)
    except (TypeError, ValueError) as error: raise TakeControlError("invalid owner status") from error
    if (not isinstance(value, dict) or value.get("ok") is not True or
            not isinstance(value.get("active"), bool) or not isinstance(value.get("recovering"), bool)):
        return False
    generation = _generation(value.get("generation_text", value.get("generation")))
    instance = _instance(value.get("instance"))
    if expected_instance is not None and instance != _instance(expected_instance):
        return False
    operation = "retry-recovery" if value.get("recovering") is True else "take-control"
    if operation == "retry-recovery":
        # close() clears display_resource, so real pending-recovery status is
        # managed=false. It still owns a durable journal and retry generation.
        if value["active"]:
            return False
    elif value["active"] is not True or value.get("managed") is not True:
        return False
    result = subprocess.run([str(binary), "--owner-request", operation,
                             "--generation", generation, "--instance", instance],
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, text=True, timeout=3, check=False)
    if result.returncode or len(result.stdout or "") > MAX:
        return False
    try: response = json.loads(result.stdout)
    except (TypeError, ValueError): return False
    return isinstance(response, dict) and response.get("ok") is True


def main() -> int:
    import argparse
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--trigger", action="store_true")
    parser.add_argument("--rearm", action="store_true")
    parser.add_argument("--state-dir", type=Path)
    parser.add_argument("--owner-binary", type=Path)
    parser.add_argument("--expected-instance")
    args = parser.parse_args()
    if (args.trigger == args.rearm or args.owner_binary is None or
            (args.rearm and args.state_dir is None)):
        return 2
    try:
        if args.rearm:
            if args.expected_instance is None:
                return 1
            # -I excludes both PYTHONPATH and the script directory. Restore only
            # this fixed installed helper directory, never the working directory.
            sys.path.insert(0, str(Path(__file__).resolve(strict=True).parent))
            from managed_display import Hyprland
            signature = os.environ.get("HYPRLAND_INSTANCE_SIGNATURE", "")
            return 0 if rearm(Hyprland(signature), args.state_dir, args.owner_binary,
                              expected_instance=args.expected_instance) else 1
        return 0 if trigger(args.owner_binary, args.expected_instance) else 1
    except (OSError, subprocess.SubprocessError, TakeControlError, ValueError):
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
