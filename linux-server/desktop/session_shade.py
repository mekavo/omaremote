"""Best-effort physical-output shade for the shared stock desktop.

The shade is deliberately cosmetic.  It never captures a frame, changes
persistent Hyprland configuration, requests focus, or becomes a security boundary.  The
display worker owns the handoff/recovery journal; this helper only owns its
short-lived layer-shell process and a nonce-bound state record so a later
recovery worker can remove an orphaned shade.
"""

from __future__ import annotations

from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import secrets
import stat
import shutil
import subprocess
import sys
import tempfile
import time
import syslog
from typing import Any, Callable, Sequence


MAX_OUTPUTS = 17
MAX_MESSAGE = 4096
GENERATION_MAX = 2**64 - 1
NAME_RE = re.compile(r"^[A-Za-z0-9_.:-]{1,128}$")
INSTANCE_RE = re.compile(r"^omaremote-shade-[0-9a-f]{32}$")
HOST_INSTANCE_RE = re.compile(r"^[0-9a-f]{32}$")


def wallpaper_url() -> str:
    """Read Omarchy's still wallpaper without capturing another workspace."""
    state = Path(os.environ.get("XDG_STATE_HOME") or Path.home() / ".local/state")
    for candidate in (state / "omarchy/current/background",
                      Path.home() / ".config/omarchy/current/background"):
        try:
            resolved = candidate.resolve(strict=True)
            info = resolved.stat()
            if (stat.S_ISREG(info.st_mode) and 0 < info.st_size <= 64 * 1024 * 1024 and
                    resolved.suffix.lower() in {".jpg", ".jpeg", ".png", ".webp", ".bmp"}):
                return resolved.as_uri()
        except (OSError, RuntimeError, ValueError):
            continue
    return ""


class ShadeError(RuntimeError):
    """A cosmetic shade failure; callers must preserve the display path."""


@dataclass(frozen=True)
class PhysicalOutput:
    name: str
    width: int
    height: int


@dataclass(frozen=True)
class OwnerStatus:
    active: bool
    generation: str
    instance: str
    recovering: bool
    device_name: str | None
    managed: bool


def physical_outputs(value: Any) -> tuple[PhysicalOutput, ...]:
    """Validate monitor JSON and exclude all remote/headless outputs."""
    if not isinstance(value, list) or not 1 <= len(value) <= MAX_OUTPUTS:
        raise ShadeError("invalid physical output list")
    result: list[PhysicalOutput] = []
    for item in value:
        if not isinstance(item, dict):
            raise ShadeError("invalid physical output")
        name = item.get("name")
        if (not isinstance(name, str) or not NAME_RE.fullmatch(name) or
                not re.fullmatch(r"(?:eDP|DP|HDMI|DVI|VGA|LVDS|DSI)-[A-Za-z0-9_.:-]+", name)):
            continue
        if item.get("disabled", False) is True or item.get("mirrorOf", "none") != "none":
            continue
        width, height = item.get("width"), item.get("height")
        if (type(width) is not int or type(height) is not int or
                not 1 <= width <= 16384 or not 1 <= height <= 16384):
            raise ShadeError("invalid physical output geometry")
        result.append(PhysicalOutput(name, width, height))
    if not result:
        raise ShadeError("no physical output")
    if len({item.name for item in result}) != len(result):
        raise ShadeError("duplicate physical output")
    return tuple(result)


def _bounded_text(value: Any, limit: int = 256) -> str:
    if not isinstance(value, str) or len(value) > limit or any(ord(c) < 32 for c in value):
        raise ShadeError("invalid owner response")
    return value


def parse_owner_status(value: Any) -> OwnerStatus:
    if not isinstance(value, dict) or value.get("ok") is not True:
        raise ShadeError("owner status unavailable")
    active, recovering, managed = value.get("active"), value.get("recovering"), value.get("managed")
    generation = value.get("generation_text", value.get("generation"))
    if type(generation) is int and not isinstance(generation, bool):
        generation = str(generation)
    instance = value.get("instance")
    if (type(active) is not bool or type(recovering) is not bool or type(managed) is not bool or
            not isinstance(generation, str) or not re.fullmatch(r"0|[1-9][0-9]{0,19}", generation) or
            int(generation) > GENERATION_MAX or not isinstance(instance, str) or
            not HOST_INSTANCE_RE.fullmatch(instance)):
        raise ShadeError("invalid owner status")
    device = value.get("device_name")
    if device is not None:
        device = _bounded_text(device)
    return OwnerStatus(active, generation, instance, recovering, device, managed)


class OwnerClient:
    """Shell-free, bounded adapter for the host's owner request CLI."""

    def __init__(self, binary: Path, *, runner: Callable[..., Any] | None = None):
        self.binary = binary
        self.runner = runner or subprocess.run

    def request(self, operation: str, *extra: str) -> dict[str, Any]:
        if operation not in {"host-instance", "session-status", "take-control"}:
            raise ShadeError("unsupported owner operation")
        args = [str(self.binary), "--owner-request", operation, *extra]
        result = self.runner(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, text=True, timeout=1.5, check=False)
        stdout = result.stdout if isinstance(result.stdout, str) else ""
        if len(stdout) > MAX_MESSAGE:
            raise ShadeError("owner response too large")
        try:
            value = json.loads(stdout)
        except (TypeError, ValueError) as error:
            raise ShadeError("invalid owner response") from error
        if not isinstance(value, dict):
            raise ShadeError("invalid owner response")
        return value

    def instance(self) -> str:
        value = self.request("host-instance")
        instance = value.get("instance")
        if value.get("ok") is not True or not isinstance(instance, str) or not HOST_INSTANCE_RE.fullmatch(instance):
            raise ShadeError("host identity unavailable")
        return instance

    def status(self) -> OwnerStatus:
        return parse_owner_status(self.request("session-status"))

    def take_control(self, generation: int | str, instance: str) -> bool:
        if type(generation) is int and not isinstance(generation, bool):
            generation = str(generation)
        if (not isinstance(generation, str) or not re.fullmatch(r"0|[1-9][0-9]{0,19}", generation) or
                int(generation) > GENERATION_MAX or not isinstance(instance, str) or
                not HOST_INSTANCE_RE.fullmatch(instance)):
            raise ShadeError("invalid generation")
        value = self.request("take-control", "--generation", str(generation), "--instance", instance)
        return value.get("ok") is True


@dataclass
class _ShadeRecord:
    instance: str
    nonce: str
    pid: int
    outputs: tuple[str, ...]


class SessionShade:
    """Lifecycle controller used around display-worker handoff/recovery."""

    def __init__(self, state_dir: Path, *, owner_binary: Path | None = None,
                 qml_path: Path | None = None, enabled: bool | None = None,
                 visual: bool | None = None,
                 runner: Callable[..., Any] | None = None,
                 popen: Callable[..., Any] | None = None):
        self.state_dir = Path(state_dir)
        self.owner = OwnerClient(owner_binary or Path(__file__).resolve().parent.parent / "omaremote-host",
                                 runner=runner)
        self.qml_path = qml_path or Path(__file__).with_name("SessionShade.qml")
        self.enabled = (os.environ.get("OMAREMOTE_SHADE_ENABLED") == "1" if enabled is None else enabled)
        self.visual = self._visual_preference() if visual is None else visual
        self.runner = runner or subprocess.run
        self.popen = popen or subprocess.Popen
        self._process: Any = None
        self._record: _ShadeRecord | None = None
        self._session_environment: dict[str, str] = {}
        self.backend: Any = None
        self._shortcut_ready = False

    def _visual_preference(self) -> bool:
        """A cosmetic per-user preference; invalid input never blocks recovery."""
        fallback = os.environ.get("OMAREMOTE_SHADE_VISUAL", "1") != "0"
        try:
            fd = os.open(self.state_dir / "host-screen.json",
                         os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK)
            try:
                info = os.fstat(fd)
                if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                        or info.st_mode & 0o022 or info.st_nlink != 1 or info.st_size > 256):
                    raise ValueError("invalid visual preference")
                with os.fdopen(fd, "r", encoding="ascii", closefd=False) as stream:
                    value = json.loads(stream.read(257))
                if not isinstance(value, dict) or set(value) != {"show_overlay"} or type(value["show_overlay"]) is not bool:
                    raise ValueError("invalid visual preference")
                return value["show_overlay"]
            finally:
                os.close(fd)
        except FileNotFoundError:
            return fallback
        except (OSError, ValueError, UnicodeError):
            syslog.syslog(syslog.LOG_WARNING, "omaremote invalid host-screen preference; using default visuals")
            return fallback

    def set_session_environment(self, environment: dict[str, str]) -> None:
        """Bind QML to the already verified compositor session environment."""
        allowed = ("XDG_RUNTIME_DIR", "WAYLAND_DISPLAY", "HYPRLAND_INSTANCE_SIGNATURE",
                   "DBUS_SESSION_BUS_ADDRESS", "DISPLAY")
        selected = {key: environment[key] for key in allowed
                    if isinstance(environment.get(key), str) and environment[key]}
        if not all(key in selected for key in ("XDG_RUNTIME_DIR", "WAYLAND_DISPLAY",
                                               "HYPRLAND_INSTANCE_SIGNATURE")):
            raise ShadeError("unverified compositor environment")
        self._session_environment = selected

    @property
    def record_path(self) -> Path:
        return self.state_dir / "desktop-layout" / "shade.json"

    def _write_record(self, record: _ShadeRecord) -> None:
        directory = self.record_path.parent
        from managed_display import trusted_directory
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        trusted_directory(directory)
        payload = {"version": 1, "instance": record.instance, "nonce": record.nonce,
                   "pid": record.pid, "outputs": list(record.outputs)}
        fd, temporary = tempfile.mkstemp(prefix=".shade-", suffix=".tmp", dir=directory)
        try:
            with os.fdopen(fd, "w", encoding="ascii") as stream:
                json.dump(payload, stream, separators=(",", ":"))
                stream.write("\n")
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temporary, self.record_path)
        except Exception:
            try:
                os.unlink(temporary)
            except FileNotFoundError:
                pass
            raise

    def _invoke(self, record: _ShadeRecord, method: str) -> bool:
        qs = shutil.which("qs") or "qs"
        result = self.runner([qs, "ipc", "--pid", str(record.pid), "call", "session-shade", method, record.nonce],
                             stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, text=True, timeout=1.5, check=False,
                             env=dict(os.environ, **self._session_environment))
        output = result.stdout if isinstance(result.stdout, str) else ""
        return result.returncode == 0 and output.strip() == "ok"

    def _query(self, record: _ShadeRecord) -> dict[str, Any] | None:
        qs = shutil.which("qs") or "qs"
        result = self.runner([qs, "ipc", "--pid", str(record.pid), "call", "session-shade", "state"],
                             stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, text=True, timeout=1.5, check=False,
                             env=dict(os.environ, **self._session_environment))
        if result.returncode != 0 or not isinstance(result.stdout, str) or len(result.stdout) > MAX_MESSAGE:
            return None
        try:
            value = json.loads(result.stdout.strip())
        except (TypeError, ValueError):
            return None
        if (not isinstance(value, dict) or value.get("ok") is not True or
                value.get("nonce") != record.nonce):
            return None
        return value

    def _spawn(self, outputs: tuple[PhysicalOutput, ...], generation: str | None,
               host_instance: str | None, device_name: str | None) -> _ShadeRecord:
        nonce = secrets.token_hex(16)
        instance = "omaremote-shade-" + nonce
        env = {key: os.environ[key] for key in ("HOME", "USER", "LOGNAME", "PATH") if key in os.environ}
        env.update(self._session_environment)
        env.update({"OMAREMOTE_SHADE_NONCE": nonce,
                    "OMAREMOTE_SHADE_OUTPUTS": json.dumps([item.name for item in outputs]),
                    "OMAREMOTE_SHADE_GENERATION": str(generation if generation is not None else 0),
                    "OMAREMOTE_SHADE_HOST_INSTANCE": host_instance or "",
                    "OMAREMOTE_SHADE_OWNER_BINARY": str(self.owner.binary),
                    "OMAREMOTE_SHADE_TAKE_HELPER": str(Path(__file__).with_name("take_control.py").resolve()),
                    "OMAREMOTE_SHADE_PYTHON": sys.executable,
                    "OMAREMOTE_SHADE_STATE_DIR": str(self.state_dir.resolve()),
                    "OMAREMOTE_SHADE_DEVICE": device_name or "",
                    "OMAREMOTE_SHADE_WALLPAPER": wallpaper_url() if self.visual else "",
                    "OMAREMOTE_SHADE_VISUAL": "1" if self.visual else "0",
                    "OMAREMOTE_SHADE_SHORTCUT": "1" if self._shortcut_ready else "0"})
        # Keep the installed asset beside this helper.  The Android drawable is
        # the approved transparent emblem; the old branding reference contains
        # a baked checkerboard and must never be shown as a watermark.
        emblem = Path(__file__).with_name("omaremote-emblem.png")
        if not emblem.is_file():
            emblem = Path(__file__).resolve().parents[2] / "android-client/app/src/main/res/drawable-nodpi/omaremote_emblem.png"
        if emblem.is_file():
            env["OMAREMOTE_SHADE_EMBLEM"] = str(emblem)
        qs = shutil.which("qs") or "qs"
        process = self.popen([qs, "-p", str(self.qml_path)], env=env,
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                             stderr=subprocess.DEVNULL, close_fds=True)
        record = _ShadeRecord(instance, nonce, int(process.pid), tuple(item.name for item in outputs))
        self._process = process
        self._write_record(record)
        return record

    def prepare(self, outputs: Sequence[dict[str, Any]] | Sequence[PhysicalOutput],
                *, generation: str | None = None, device_name: str | None = None) -> bool:
        """Prepare an opaque shade; failures never reject display setup."""
        if not self.enabled:
            return False
        try:
            old = self._load_record()
            if old is not None:
                self._record = old
                if not self.remove(): return False
            elif self.backend is not None:
                # A stopped compositor can leave a private binding receipt
                # after its cosmetic process is gone. Retire only our exact
                # nonce before registering this new session's shortcut.
                from take_control import unregister
                unregister(self.backend, self.state_dir)
            physical = tuple(outputs) if outputs and isinstance(outputs[0], PhysicalOutput) else physical_outputs(outputs)
            # Full session status can be busy while Rust calls this worker
            # under its session mutex. Identity has an independent read path.
            host_instance = self.owner.instance()
            # Session status is polled asynchronously by QML after the host
            # commits. Do not spawn a CLI request that is known to be busy on
            # the setup path merely to obtain an optional device label.
            if self.backend is not None:
                from take_control import register
                if host_instance is None:
                    raise ShadeError("owner unavailable for local shortcut")
                self._shortcut_ready = register(self.backend, self.state_dir, self.owner.binary,
                                                expected_instance=host_instance)
                if not self._shortcut_ready:
                    raise ShadeError("local shortcut unavailable")
            record = self._spawn(physical, generation, host_instance, device_name)
            self._record = record
            # The process may take a short bounded interval to publish its IPC.
            deadline = time.monotonic() + 1.5
            while time.monotonic() < deadline:
                if self._invoke(record, "prepare"):
                    if not self.visual:
                        return True  # Shortcut watcher is ready; no surface needs presentation.
                    presented_deadline = time.monotonic() + 1.5
                    while time.monotonic() < presented_deadline:
                        state = self._query(record)
                        if state is not None and state.get("presented") is True:
                            return True
                        time.sleep(0.03)
                    break
                if self._process is not None and self._process.poll() is not None:
                    break
                time.sleep(0.03)
        except (OSError, subprocess.SubprocessError, RuntimeError, TypeError, ValueError) as error:
            # Fixed class names only: no device names, paths or CLI payloads.
            syslog.syslog(syslog.LOG_WARNING, "omaremote shade prepare failed: " + type(error).__name__)
        self.abort()
        return False

    def prepare_for_restore(self) -> bool:
        """Re-cover an existing shade before restoring the managed output."""
        from managed_display import DisplayError

        try:
            record = self._record or self._load_record()
        except DisplayError:
            return False
        if record is None:
            return False
        self._record = record
        try:
            state=self._query(record)
            if state is None or state.get("visual") is not True:
                return False  # Respect the running helper, not the next-session preference.
            if not self._invoke(record, "prepare"):
                return False
            deadline = time.monotonic() + 1.5
            while time.monotonic() < deadline:
                state = self._query(record)
                if state is not None and state.get("presented") is True:
                    return True
                time.sleep(0.03)
        except (OSError, subprocess.SubprocessError):
            return False
        return False

    def _load_record(self) -> _ShadeRecord | None:
        try:
            from managed_display import trusted_directory
            trusted_directory(self.record_path.parent)
            fd = os.open(self.record_path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
            with os.fdopen(fd, "r", encoding="ascii") as stream:
                info = os.fstat(stream.fileno())
                if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o777 != 0o600 or info.st_size > MAX_MESSAGE:
                    return None
                value = json.loads(stream.read(MAX_MESSAGE + 1))
            if not isinstance(value, dict): return None
            outputs = value.get("outputs")
            if (value.get("version") != 1 or
                not isinstance(value.get("instance"), str) or not INSTANCE_RE.fullmatch(value["instance"]) or
                not isinstance(value.get("nonce"), str) or not re.fullmatch(r"[0-9a-f]{32}", value["nonce"]) or
                value["instance"] != "omaremote-shade-" + value["nonce"] or
                type(value.get("pid")) is not int or not 1 <= value["pid"] <= 2**31 or
                not isinstance(outputs, list) or not 1 <= len(outputs) <= MAX_OUTPUTS or
                any(not isinstance(x, str) or not NAME_RE.fullmatch(x) for x in outputs)):
                return None
            return _ShadeRecord(value["instance"], value["nonce"], value["pid"], tuple(outputs))
        except (OSError, ValueError, TypeError):
            return None

    def settle(self) -> bool:
        if not self.enabled or self._record is None:
            return False
        return self._invoke(self._record, "settle")

    def remove(self) -> bool:
        if self.backend is not None:
            from take_control import unregister
            try:
                unregister(self.backend, self.state_dir)
            except (OSError, RuntimeError, ValueError):
                # Never remove a replacement user binding. Keep its receipt for
                # diagnosis; visual cleanup must still proceed.
                pass
        self._shortcut_ready = False
        return self.remove_visual_only()

    def remove_visual_only(self) -> bool:
        """Remove cosmetic surfaces while preserving a pending recovery shortcut."""
        from managed_display import DisplayError

        record = self._record
        if record is None:
            try:
                record = self._load_record()
            except DisplayError:
                # An untrusted receipt cannot identify a process. Still clean
                # up any process started by this controller.
                pass
        ok = False
        owned_process = self._process
        if record is not None:
            try:
                ok = self._invoke(record, "remove")
            except (OSError, subprocess.SubprocessError):
                ok = False
        if owned_process is not None and owned_process.poll() is None:
            try:
                if ok:
                    owned_process.wait(timeout=0.9)
                else:
                    owned_process.terminate()
                    owned_process.wait(timeout=0.9)
            except (OSError, subprocess.SubprocessError, TimeoutError):
                try:
                    owned_process.kill()
                except OSError:
                    pass
        if record is not None and ok and owned_process is None:
            deadline = time.monotonic() + 0.9
            while self._pid_alive(record.pid) and time.monotonic() < deadline:
                time.sleep(0.03)
        if owned_process is not None:
            process_gone = owned_process.poll() is not None
        else:
            process_gone = record is not None and not self._pid_alive(record.pid)
        if not process_gone:
            # An IPC acknowledgement only schedules the QML shutdown.
            # Preserve the receipt so another recovery worker can retry.
            return False
        self._process = None
        self._record = None
        if record is not None:
            try:
                self.record_path.unlink()
            except FileNotFoundError:
                pass
            except OSError:
                return False
        return True

    @staticmethod
    def _pid_alive(pid: int) -> bool:
        # A fresh recovery worker cannot reap another parent's child. A zombie
        # has already dropped its surfaces; kill(pid, 0) alone incorrectly
        # keeps the entire 900ms cleanup wait on the connection critical path.
        try:
            state = Path(f"/proc/{pid}/stat").read_text().rsplit(") ", 1)[1].split()[0]
            if state in ("Z", "X"):
                return False
        except (OSError, IndexError):
            pass
        try:
            os.kill(pid, 0)
            return True
        except ProcessLookupError:
            return False
        except PermissionError:
            return True

    def abort(self) -> None:
        # Abort is intentionally just cosmetic cleanup. It never deletes the
        # display recovery journal or calls the owner's takeover operation.
        self.remove()
