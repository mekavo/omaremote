#!/usr/bin/env python3
"""Native GTK3 owner console for the Omaremote host.

This window manages owner-only pairing and device metadata through the host's
bounded ``--owner-request`` CLI. It never reads bearer credentials, exports
temporary files, injects desktop input, captures the desktop, locks the
session, or changes services/configuration during status/device operations.
Native-locker setup is read-only in this UI preview until a guarded
snapshot/rollback setup flow is available.
"""

from __future__ import annotations

import argparse
import types
import json
import ipaddress
import os
import stat
import re
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any, Callable


DEFAULT_BINARY = Path("~/.local/lib/omaremote/omaremote-host").expanduser()
COMMAND_TIMEOUT_SECONDS = 5
FINGERPRINT_RE = re.compile(r"^[0-9a-fA-F]{64}$")
CODE_RE = re.compile(r"^[0-9]{6}$")
USERNAME_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
DIAGNOSTIC_STAGE_RE = re.compile(r"^[a-z_]{1,32}$")
DIAGNOSTIC_REASON_RE = re.compile(r"^[a-z_]{1,48}$")


class OwnerError(RuntimeError):
    """A safe, generic owner-console error."""


CODE_PLACEHOLDER = "• • • • • •"

def local_addresses() -> list[str]:
    try:
        result=subprocess.run(['/usr/bin/ip','-j','-4','addr','show','up'],capture_output=True,text=True,timeout=2,check=True)
        if len(result.stdout)>131072:return []
        addresses=[]
        for interface in json.loads(result.stdout):
            name=interface.get('ifname','')
            if name.startswith(('lo','docker','br-','veth','virbr','vnet')):continue
            for entry in interface.get('addr_info',[]):
                if entry.get('scope')=='global':
                    address=str(ipaddress.IPv4Address(entry['local']))
                    addresses.append(('Tailscale' if name.startswith('tailscale') else 'LAN')+': '+address)
        return addresses
    except (OSError,ValueError,KeyError,subprocess.SubprocessError):return []


def connection_address(value: Any) -> str | None:
    """Return a pasteable IPv4 address from a labelled local-interface entry."""
    if not isinstance(value, str):
        return None
    raw = value.partition(": ")[2] if ": " in value else value
    try:
        return str(ipaddress.IPv4Address(raw))
    except ipaddress.AddressValueError:
        return None


def invoke(
    binary: Path,
    action: str,
    device_id: str | None = None,
    generation: int | None = None,
    instance: str | None = None,
) -> dict[str, Any]:
    args = [str(binary), "--owner-request", action]
    if device_id is not None:
        args.extend(["--device-id", device_id])
    if generation is not None:
        args.extend(["--generation", str(generation)])
    if instance is not None:
        args.extend(["--instance", instance])
    run_kwargs: dict[str, Any] = {
        "stdout": subprocess.PIPE,
        "stderr": subprocess.DEVNULL,
        "text": True,
        "timeout": 7 if action == "session-status" else COMMAND_TIMEOUT_SECONDS,
        "check": False,
    }
    run_kwargs["stdin"] = subprocess.DEVNULL
    try:
        result = subprocess.run(args, **run_kwargs)
    except (OSError, subprocess.SubprocessError) as exc:
        raise OwnerError("Host unavailable; refresh checks or inspect the host service") from exc
    if result.returncode != 0:
        raise OwnerError("Host unavailable; refresh checks or inspect the host service")
    try:
        payload = json.loads(result.stdout)
    except (TypeError, ValueError) as exc:
        raise OwnerError("Host returned an unsupported owner response; refresh checks") from exc
    if not isinstance(payload, dict) or payload.get("ok") is not True:
        raise OwnerError("Host returned an unsuccessful owner response; update the host")
    return payload


def fingerprint_value(value: Any) -> str | None:
    if value is None:
        return None
    if not isinstance(value, str) or not FINGERPRINT_RE.fullmatch(value):
        raise OwnerError("Host returned an invalid fingerprint; update the host")
    return value.upper()


def local_service_diagnostics(binary: Path) -> dict[str, Any] | None:
    """Read-only fallback when startup fails before the owner socket exists."""
    if binary != DEFAULT_BINARY or binary.is_symlink():
        return None
    try:
        result = subprocess.run(['/usr/bin/systemctl', '--user', 'show', 'omaremote-host.service',
                                 '--property=ActiveState', '--property=MainPID'],
                                capture_output=True, text=True, timeout=3, check=False)
        properties = dict(line.split('=', 1) for line in result.stdout.splitlines() if '=' in line)
        state = properties.get('ActiveState')
        if result.returncode or state not in ('failed', 'inactive', 'active', 'activating', 'deactivating'):
            return None
        reason = 'host_service_stopped' if state in ('failed', 'inactive') else 'owner_api_unavailable'
        marker = DEFAULT_BINARY.parents[3] / '.config/omaremote/active-session'
        try:
            fd = os.open(marker, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK)
            with os.fdopen(fd, 'rb') as stream:
                info = os.fstat(stream.fileno())
                if not (stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and
                        stat.S_IMODE(info.st_mode) == 0o600 and info.st_nlink == 1 and info.st_size <= 4096):
                    raise ValueError('invalid saved session')
                saved = json.loads(stream.read(4097))
            boot = Path('/proc/sys/kernel/random/boot_id').read_text().strip()
            if isinstance(saved, dict) and isinstance(saved.get('boot'), str) and saved['boot'] != boot:
                # Use the installed corrected reader, without constructing a
                # manager or acquiring a lock/creating state. A stale marker
                # alone is not evidence this repair package is applicable.
                helper = binary.parent / 'desktop/managed_display.py'
                info = helper.lstat()
                if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o022:
                    raise ValueError('untrusted recovery reader')
                module = types.ModuleType('owner_recovery_reader')
                exec(compile(helper.read_bytes(), str(helper), 'exec'), module.__dict__)
                reader = object.__new__(module.ManagedDisplay)
                reader.identity = dict(uid=os.getuid(), boot=saved['boot'], session=saved['session'],
                                       started=saved['timestamp'], compositor='not-selected')
                directory = marker.parent / 'desktop-layout'
                reader.directory_fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
                try:
                    # Identity is untrusted until the strict reader validates it.
                    journal_fd = os.open('display-recovery.json', os.O_RDONLY | os.O_NOFOLLOW,
                                         dir_fd=reader.directory_fd)
                    with os.fdopen(journal_fd, 'rb') as stream:
                        raw = stream.read(65537)
                    record = json.loads(raw)
                    identity = record.get('identity', {})
                    if (identity.get('uid') != os.getuid() or saved.get('uid') != str(os.getuid()) or
                            any(identity.get(key) != reader.identity[key] for key in ('boot', 'session', 'started'))):
                        raise ValueError('saved recovery identities differ')
                    reader.identity = identity
                    record = reader._read()
                    bank = record.get('bank') or {}
                    if record.get('version') == 3 and bank.get('kind') == 'omarchy-bank':
                        reason = 'previous_boot_recovery'
                finally:
                    os.close(reader.directory_fd)
        except (OSError, ValueError, KeyError, AttributeError, RuntimeError, ImportError):
            pass
        return {'stage': 'startup', 'reason_code': reason, 'service_state': state}
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def require_matching_instance(expected: Any, reported: Any) -> None:
    if not isinstance(expected, str) or not re.fullmatch(r"[0-9a-f]{32}", expected) or expected != reported:
        raise OwnerError("Host identity changed or could not be verified. Refresh checks and try again.")


def status_payload(payload: dict[str, Any]) -> tuple[str | None, int, bool]:
    fingerprint = fingerprint_value(payload.get("fingerprint"))
    seconds = payload.get("pairing_seconds")
    available = payload.get("pairing_available")
    if not isinstance(seconds, int) or isinstance(seconds, bool) or seconds < 0 or seconds > 3600:
        raise OwnerError("Host returned an invalid pairing status; update the host")
    if not isinstance(available, bool):
        raise OwnerError("Host returned an invalid pairing status; update the host")
    return fingerprint, seconds, available

def diagnostics_payload(payload: dict[str, Any]) -> dict[str, Any]:
    stage = payload.get("stage", "idle")
    reason = payload.get("reason_code", "ready")
    updated = payload.get("updated_at", 0)
    if (not isinstance(stage, str) or not DIAGNOSTIC_STAGE_RE.fullmatch(stage) or
            not isinstance(reason, str) or not DIAGNOSTIC_REASON_RE.fullmatch(reason) or
            not isinstance(updated, int) or isinstance(updated, bool) or not 0 <= updated <= 4102444800):
        raise OwnerError("Host returned invalid recovery diagnostics; update the host")
    instance = payload.get("instance")
    active = payload.get("active")
    recovering = payload.get("recovering")
    if not isinstance(instance, str) or not re.fullmatch(r"[0-9a-f]{32}", instance):
        raise OwnerError("Host returned invalid recovery identity; update the host")
    if not isinstance(active, bool) or not isinstance(recovering, bool):
        raise OwnerError("Host returned invalid recovery state; update the host")
    generation = payload.get("generation_text")
    if (not isinstance(generation, str) or not re.fullmatch(r"[0-9]{1,20}", generation) or
            int(generation) > 18446744073709551615):
        raise OwnerError("Host returned invalid connection generation; refresh checks")
    device_name = payload.get("device_name")
    if device_name is not None and (not isinstance(device_name, str) or len(device_name) > 256 or
                                    any(ord(char) < 32 for char in device_name)):
        raise OwnerError("Host returned invalid connection identity; update the host")
    optional_bool_keys = ("recorder_available", "media_helper_available", "gstreamer_available",
                          "ydotool_available", "secure_reconnect_configured")
    for key in optional_bool_keys:
        if key in payload and not isinstance(payload[key], bool):
            raise OwnerError("Host returned invalid dependency readiness; update the host")
    optional_text_keys = ("host_version", "omarchy_version", "hyprland_version", "capture_constraint")
    for key in optional_text_keys:
        if key in payload and payload[key] is not None and (
                not isinstance(payload[key], str) or len(payload[key]) > 256 or
                any(ord(char) < 32 for char in payload[key])):
            raise OwnerError("Host returned invalid host compatibility data; update the host")
    return {"stage": stage, "reason_code": reason, "updated_at": updated,
            "active": active, "recovering": recovering,
            "generation": generation, "instance": instance,
            "device_name": device_name,
            **{key: payload[key] for key in optional_bool_keys if key in payload},
            **{key: payload[key] for key in optional_text_keys if key in payload}}


def requirements_ready(*values: bool | None) -> bool | None:
    if any(value is False for value in values):
        return False
    return True if all(value is True for value in values) else None


def capture_readiness(data: dict[str, Any]) -> dict[str, bool | None]:
    """Report both paths; helper presence does not select a capture protocol."""
    recorder = data.get("recorder_available")
    return {
        "Realtime video": requirements_ready(recorder, data.get("media_helper_available"),
                                               data.get("gstreamer_available")),
        "JPEG stream": requirements_ready(recorder),
        "Remote input": requirements_ready(data.get("ydotool_available")),
    }


def dependency_readiness(data: dict[str, Any]) -> bool | None:
    # Android starts realtime first. Missing prerequisites do not cause its
    # compatibility fallback (only explicit unsupported-endpoint responses do).
    paths = capture_readiness(data)
    return requirements_ready(paths["Realtime video"], paths["Remote input"])


def capture_readiness_text(data: dict[str, Any]) -> str:
    labels = {True: "ready", False: "unavailable", None: "not verified"}
    return "\n".join(f"{path}: {labels[value]}" for path, value in capture_readiness(data).items())


def pair_payload(payload: dict[str, Any]) -> tuple[str, int, str | None]:
    code = payload.get("code")
    expires = payload.get("expires_in")
    if not isinstance(code, str) or not CODE_RE.fullmatch(code):
        raise OwnerError("Host returned an invalid pairing code; update the host")
    if not isinstance(expires, int) or isinstance(expires, bool) or not 1 <= expires <= 300:
        raise OwnerError("Host returned an invalid pairing expiry; update the host")
    return code, expires, fingerprint_value(payload.get("fingerprint"))


def devices_payload(payload: dict[str, Any]) -> list[tuple[str, str]]:
    devices = payload.get("devices")
    if not isinstance(devices, list) or len(devices) > 1000:
        raise OwnerError("Host returned an invalid device list; update the host")
    result: list[tuple[str, str]] = []
    for device in devices:
        if not isinstance(device, dict):
            raise OwnerError("Host returned an invalid device list; update the host")
        device_id, name = device.get("id"), device.get("name")
        if not isinstance(device_id, str) or not device_id or len(device_id) > 256:
            raise OwnerError("Host returned an invalid device list; update the host")
        if not isinstance(name, str) or len(name) > 256:
            raise OwnerError("Host returned an invalid device list; update the host")
        result.append((device_id, name))
    return result


def validate_username(value: str) -> str:
    if not isinstance(value, str) or not USERNAME_RE.fullmatch(value):
        raise OwnerError("Username must be 1–64 ASCII letters, digits, '.', '_' or '-'")
    return value


def account_status_payload(payload: dict[str, Any]) -> tuple[bool, str | None]:
    configured = payload.get("configured")
    username = payload.get("username")
    if not isinstance(configured, bool):
        raise OwnerError("Host returned an invalid account status; update the host")
    if username is not None:
        try:
            validate_username(username)
        except OwnerError as exc:
            raise OwnerError("Host returned an invalid account status; update the host") from exc
    if configured and username is None:
        raise OwnerError("Host returned an invalid account status; update the host")
    return configured, username


def self_test() -> None:
    assert fingerprint_value("ab" * 32) == ("AB" * 32)
    assert fingerprint_value(None) is None
    assert connection_address("LAN: 192.0.2.10") == "192.0.2.10"
    assert connection_address("not an address") is None
    assert connection_address(None) is None
    assert pair_payload({"ok": True, "code": "123456", "expires_in": 300, "fingerprint": None})[0] == "123456"
    assert devices_payload({"ok": True, "devices": [{"id": "a", "name": "Fold"}]}) == [("a", "Fold")]
    assert account_status_payload({"ok": True, "configured": False, "username": None}) == (False, None)
    assert account_status_payload({"ok": True, "configured": True, "username": "testuser"}) == (True, "testuser")
    common = {"recorder_available": True, "ydotool_available": True}
    assert dependency_readiness({**common, "media_helper_available": False, "gstreamer_available": False}) is False
    for helper in (False, True):
        paths=capture_readiness({**common,"media_helper_available":helper,"gstreamer_available":False})
        assert paths == {"Realtime video":False,"JPEG stream":True,"Remote input":True}
    assert dependency_readiness({**common, "media_helper_available": True, "gstreamer_available": True}) is True
    assert dependency_readiness({**common, "media_helper_available": True, "gstreamer_available": False}) is False
    assert dependency_readiness({**common, "media_helper_available": True}) is None
    assert dependency_readiness({**common, "media_helper_available": False, "ydotool_available": False}) is False
    assert dependency_readiness({**common, "media_helper_available": False, "recorder_available": False}) is False
    assert dependency_readiness({}) is None
    assert diagnostics_payload({"stage": "session_start", "reason_code": "previous_session_recovery",
                                "updated_at": 1, "active": False, "recovering": True,
                                "generation_text": "7", "instance": "cd" * 16,
                                "host_version": "0.4.2", "recorder_available": True,
                                "media_helper_available": True, "gstreamer_available": True,
                                "ydotool_available": True, "secure_reconnect_configured": False,
                                "capture_constraint": "one_unrotated_output"})["reason_code"] == "previous_session_recovery"
    for invalid in ("12345", "abcdef", "1234567"):
        try:
            pair_payload({"ok": True, "code": invalid, "expires_in": 300})
        except OwnerError:
            pass
        else:
            raise AssertionError("invalid pairing code accepted")
    print("owner helper self-test: ok")


def run_gui(binary: Path, on_ready: Callable[[Any], None] | None = None) -> int:
    try:
        import gi

        gi.require_version("Gtk", "3.0")
        from gi.repository import Gio, GLib, Gtk, Pango
    except Exception as exc:  # pragma: no cover - depends on desktop packages
        raise OwnerError(f"GTK3 PyGObject unavailable: {exc}") from exc

    application = Gtk.Application(application_id="io.omaremote.Host", flags=Gio.ApplicationFlags.FLAGS_NONE)

    class OwnerWindow(Gtk.ApplicationWindow):
        def __init__(self) -> None:
            super().__init__(application=application, title="Omaremote Host")
            self.set_default_size(960, 720)
            self.set_size_request(740, 560)
            self.set_position(Gtk.WindowPosition.CENTER)
            self.binary = binary
            self.busy = False
            self.modal_open = False
            self.closed = False
            self.pairing_code: str | None = None
            self.pairing_deadline = 0
            self.fingerprint: str | None = None
            self.refresh_source = 0

            self.set_name("omaremote-owner")
            self.connect("destroy", self.on_destroy)
            self.apply_css()
            self.build()
            self.run_background("status", self.load_status, self.apply_status_then_account)
            self.refresh_source = GLib.timeout_add_seconds(5, self.auto_refresh_status)

        def apply_css(self) -> None:
            settings = Gtk.Settings.get_default()
            theme_name = str(settings.get_property("gtk-theme-name") or "").lower() if settings else ""
            prefer_dark = bool(settings.get_property("gtk-application-prefer-dark-theme")) if settings else False
            background_luminance = None
            try:
                found, background = Gtk.StyleContext().lookup_color("theme_bg_color")
                if found:
                    background_luminance = (0.2126 * background.red + 0.7152 * background.green + 0.0722 * background.blue)
            except (AttributeError, RuntimeError, TypeError, ValueError):
                pass
            gtk_theme = str(os.environ.get("GTK_THEME", "")).lower()
            dark = (background_luminance < 0.5 if background_luminance is not None else
                    prefer_dark or gtk_theme.endswith(":dark") or theme_name.endswith("-dark") or "dark" in theme_name)
            palette = {
                "background": "#0d1117", "surface": "#151b23", "surface_low": "#121820",
                "surface_variant": "#242d38", "surface_high": "#202a36", "surface_highest": "#293441", "foreground": "#e7ecf2",
                "muted": "#a7b4c3", "outline": "#82909f", "outline_variant": "#303d4b",
                "primary": "#a3de59", "on_primary": "#17270a", "primary_container": "#25351c",
                "secondary": "#a8c8e2", "secondary_container": "#233342", "on_secondary_container": "#d6e8f8",
                "error": "#ffb4ab", "on_error": "#690005", "warning": "#e7b86b",
            } if dark else {
                "background": "#f3f5f8", "surface": "#ffffff", "surface_low": "#f8fafc",
                "surface_variant": "#e7ecf2", "surface_high": "#dce4ec", "surface_highest": "#dee6ef", "foreground": "#18222e",
                "muted": "#536274", "outline": "#718092", "outline_variant": "#d5dee8",
                "primary": "#386818", "on_primary": "#ffffff", "primary_container": "#e0efcd",
                "secondary": "#3d637f", "secondary_container": "#dceaf5", "on_secondary_container": "#173a54",
                "error": "#ba1a1a", "on_error": "#ffffff", "warning": "#8b5d12",
            }
            css = Gtk.CssProvider()
            css.load_from_data(f"""
                @define-color app-background {palette['background']};
                @define-color app-surface {palette['surface']};
                @define-color app-surface-low {palette['surface_low']};
                @define-color app-surface-variant {palette['surface_variant']};
                @define-color app-surface-high {palette['surface_high']};
                @define-color app-surface-highest {palette['surface_highest']};
                @define-color app-foreground {palette['foreground']};
                @define-color app-muted {palette['muted']};
                @define-color app-outline {palette['outline']};
                @define-color app-outline-variant {palette['outline_variant']};
                @define-color app-primary {palette['primary']};
                @define-color app-on-primary {palette['on_primary']};
                @define-color app-primary-container {palette['primary_container']};
                @define-color app-secondary {palette['secondary']};
                @define-color app-secondary-container {palette['secondary_container']};
                @define-color app-on-secondary-container {palette['on_secondary_container']};
                @define-color app-error {palette['error']};
                @define-color app-on-error {palette['on_error']};
                @define-color app-warning {palette['warning']};
                #omaremote-owner {{ background: @app-background; color: @app-foreground; font-family: "JetBrainsMono Nerd Font", "Noto Sans Mono", monospace; font-size: 10.5pt; }}
                .brand {{ color: @app-primary; font-weight: 700; font-size: 12pt; }}
                .page-title {{ color: @app-foreground; font-size: 16.5pt; font-weight: 600; }}
                .hero-title {{ color: @app-foreground; font-size: 22.5pt; font-weight: 600; }}
                .section-title {{ color: @app-foreground; font-weight: 600; font-size: 12pt; }}
                .muted {{ color: @app-muted; }}
                .small {{ font-size: 9pt; }}
                .panel {{ background: @app-surface; border: 1px solid @app-outline-variant; border-radius: 16px; padding: 18px; }}
                .sidebar {{ background: @app-surface-low; border-right: 1px solid @app-outline-variant; }}
                .navigation {{ background: transparent; }}
                .navigation row {{ padding: 11px 10px; margin: 2px 8px; border-radius: 10px; transition-duration: 0s; color: @app-muted; }}
                .navigation row:hover {{ background: @app-surface-variant; color: @app-foreground; }}
                .navigation row:selected {{ background: @app-primary-container; color: @app-foreground; }}
                .status-pill {{ background: @app-surface-variant; border: 1px solid @app-outline-variant; border-radius: 999px; padding: 6px 14px; font-weight: 600; }}
                .status-pill.ready {{ background: @app-primary-container; color: @app-foreground; border-color: @app-primary; }}
                .status-pill.warning {{ background: alpha(@app-warning, 0.20); color: @app-foreground; border-color: @app-warning; }}
                .status-pill.problem {{ background: alpha(@app-error, 0.20); color: @app-foreground; border-color: @app-error; }}
                .code {{ color: @app-primary; font-family: "JetBrainsMono Nerd Font", "Noto Sans Mono", monospace; font-size: 22.5pt; font-weight: 800; letter-spacing: 3px; }}
                button {{ min-height: 40px; padding: 8px 16px; border-radius: 10px; color: @app-on-secondary-container; background: @app-secondary-container; border: 1px solid @app-secondary-container; }}
                button:hover {{ background: @app-surface-high; color: @app-foreground; }}
                button:active {{ background: @app-primary-container; color: @app-foreground; }}
                button:focus {{ border: 2px solid @app-primary; }}
                button:disabled, button.suggested-action:disabled, button.destructive-action:disabled {{ background: @app-surface-low; color: @app-muted; border-color: @app-outline-variant; }}
                button.suggested-action {{ background-image: none; background: @app-primary; color: @app-on-primary; border-color: @app-primary; }}
                button.suggested-action:hover {{ background: @app-primary-container; color: @app-foreground; }}
                button.destructive-action {{ background-image: none; background: @app-error; color: @app-on-error; border-color: @app-error; }}
                button.destructive-action:hover {{ background: alpha(@app-error, 0.82); }}
                button.suggested-action:disabled, button.destructive-action:disabled {{ background-image: none; }}
                entry {{ color: @app-foreground; background: @app-surface; border: 1px solid @app-outline; border-radius: 12px; padding: 8px 12px; }}
                combobox > box {{ color: @app-foreground; background: transparent; border: 0; border-radius: 0; padding: 0; }}
                entry:focus {{ border: 2px solid @app-primary; }}
                menu, popover, list, treeview.view {{ color: @app-foreground; background: @app-surface; }}
                menuitem:hover, list row:hover, treeview.view:hover {{ background: @app-surface-variant; }}
                menuitem:active, list row:selected, treeview.view:selected {{ color: @app-foreground; background: @app-primary-container; }}
                dialog, messagedialog, headerbar, tooltip {{ color: @app-foreground; background: @app-surface; font-family: "JetBrainsMono Nerd Font", "Noto Sans Mono", monospace; font-size: 10.5pt; }}
                dialog button, messagedialog button {{ min-height: 40px; padding: 8px 16px; border-radius: 10px; }}
                dialog .secondary-text, messagedialog .secondary-text {{ color: @app-muted; }}
            """.encode())
            Gtk.StyleContext.add_provider_for_screen(
                self.get_screen(), css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION
            )

        @staticmethod
        def label(text: str, style: str | None = None) -> Gtk.Label:
            value = Gtk.Label(label=text)
            value.set_xalign(0)
            value.set_line_wrap(True)
            value.set_line_wrap_mode(Pango.WrapMode.WORD_CHAR)
            value.set_max_width_chars(60)
            if style:
                value.get_style_context().add_class(style)
            return value

        def button(self, text: str, callback: Callable[[Gtk.Button], None], style: str | None = None,
                   icon: str | None = None) -> Gtk.Button:
            value = Gtk.Button(label=text)
            value.connect("clicked", callback)
            if style:
                value.get_style_context().add_class(style)
            if icon:
                button_image = Gtk.Image.new_from_icon_name(icon, Gtk.IconSize.BUTTON)
                button_image.set_margin_end(6)
                value.set_image(button_image)
                value.set_always_show_image(True)
            return value

        @staticmethod
        def actions(*buttons: Gtk.Widget) -> Gtk.FlowBox:
            row = Gtk.FlowBox()
            row.set_selection_mode(Gtk.SelectionMode.NONE)
            row.set_column_spacing(4)
            row.set_row_spacing(4)
            row.set_min_children_per_line(1)
            row.set_max_children_per_line(3)
            for button in buttons:
                row.add(button)
            return row

        def panel(self, title: str, description: str | None = None) -> Gtk.Box:
            panel = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
            panel.get_style_context().add_class("panel")
            panel.pack_start(self.label(title, "section-title"), False, False, 0)
            if description:
                panel.pack_start(self.label(description, "muted"), False, False, 0)
            return panel

        def add_page(self, name: str, title: str, description: str) -> Gtk.Box:
            content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18)
            content.set_border_width(24)
            content.set_valign(Gtk.Align.START)
            content.pack_start(self.label(title, "page-title"), False, False, 0)
            content.pack_start(self.label(description, "muted"), False, False, 0)
            scroll = Gtk.ScrolledWindow()
            scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
            scroll.add(content)
            self.pages.add_named(scroll, name)
            return content

        def show_page(self, name: str) -> None:
            if name not in self.navigation_rows:
                return
            self.pages.set_visible_child_name(name)
            row = self.navigation_rows[name]
            if self.navigation.get_selected_row() is not row:
                self.navigation.select_row(row)

        def build(self) -> None:
            self.host_addresses: list[str] = []
            self.login_ready: bool | None = None
            self.diagnostic_data: dict[str, Any] = {}
            shell = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
            self.add(shell)
            header = Gtk.Box(spacing=12)
            header.set_border_width(18)
            icon_theme = Gtk.IconTheme.get_default()
            if icon_theme and icon_theme.has_icon("omaremote-host"):
                emblem = Gtk.Image.new_from_pixbuf(icon_theme.load_icon("omaremote-host", 38, Gtk.IconLookupFlags.FORCE_SIZE))
                header.pack_start(emblem, False, False, 0)
            header.pack_start(self.label("Omaremote Host", "brand"), False, False, 0)
            self.status_pill = self.label("Checking", "status-pill")
            self.status_pill.set_line_wrap(False)
            header.pack_end(self.status_pill, False, False, 0)
            shell.pack_start(header, False, False, 0)
            shell.pack_start(Gtk.Separator(), False, False, 0)
            body = Gtk.Box()
            shell.pack_start(body, True, True, 0)
            sidebar = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
            sidebar.set_size_request(180, -1)
            sidebar.get_style_context().add_class("sidebar")
            self.navigation = Gtk.ListBox()
            self.navigation.set_selection_mode(Gtk.SelectionMode.SINGLE)
            self.navigation.get_style_context().add_class("navigation")
            self.navigation_rows = {}
            items = (("overview", "Overview", "view-grid-symbolic"),
                     ("connections", "Connections", "network-workgroup-symbolic"),
                     ("troubleshooting", "Troubleshooting", "dialog-information-symbolic"),
                     ("settings", "Settings", "preferences-system-symbolic"),
                     ("about", "About", "help-about-symbolic"))
            for name, title, icon in items:
                row = Gtk.ListBoxRow()
                row.page_name = name
                contents = Gtk.Box(spacing=10)
                contents.pack_start(Gtk.Image.new_from_icon_name(icon, Gtk.IconSize.MENU), False, False, 0)
                contents.pack_start(self.label(title), False, False, 0)
                row.add(contents)
                self.navigation.add(row)
                self.navigation_rows[name] = row
            self.navigation.connect("row-selected", lambda _list, row: self.show_page(row.page_name) if row else None)
            sidebar.pack_start(self.navigation, False, False, 12)
            sidebar_note = self.label("Your existing desktop.\nLocal host controls.", "muted")
            sidebar_note.set_margin_start(18)
            sidebar_note.set_margin_end(12)
            sidebar_note.set_margin_bottom(20)
            sidebar.pack_end(sidebar_note, False, False, 0)
            body.pack_start(sidebar, False, False, 0)
            self.pages = Gtk.Stack()
            self.pages.set_transition_type(Gtk.StackTransitionType.NONE)
            self.pages.set_hhomogeneous(False)
            self.pages.set_vhomogeneous(False)
            body.pack_start(self.pages, True, True, 0)

            overview = self.add_page("overview", "Your desktop, connected.",
                                     "Connection status, device access, and help when you need it.")
            hero = self.panel("HOST STATUS")
            self.summary_title = self.label("Checking your host…", "hero-title")
            self.summary_subtitle = self.label("Reading the local service and connection state.", "muted")
            hero.pack_start(self.summary_title, False, False, 0)
            hero.pack_start(self.summary_subtitle, False, False, 0)
            self.overview_connection = self.label("Connection: checking…")
            self.overview_ready = self.label("Desktop recovery: checking…", "muted")
            self.overview_login = self.label("Linux login: checking…", "muted")
            self.overview_prereqs = self.label("Connection prerequisites: checking…", "muted")
            self.overview_prereqs.set_tooltip_text("Checks realtime video, JPEG compatibility stream and remote input separately. Android starts with realtime video.")
            facts = Gtk.FlowBox()
            facts.set_selection_mode(Gtk.SelectionMode.NONE)
            facts.set_min_children_per_line(1)
            facts.set_max_children_per_line(3)
            facts.set_column_spacing(12)
            facts.set_row_spacing(4)
            for widget in (self.overview_connection, self.overview_ready, self.overview_login, self.overview_prereqs):
                facts.add(widget)
            hero.pack_start(facts, False, False, 0)
            hero.pack_start(self.actions(
                self.button("View connection", lambda _button: self.show_page("connections"), icon="network-workgroup-symbolic"),
                self.button("Troubleshoot", lambda _button: self.show_page("troubleshooting"), icon="dialog-information-symbolic")), False, False, 0)
            overview.pack_start(hero, False, False, 0)
            address_panel = self.panel("Connect from Android", "Use a LAN or Tailscale address and your Linux login.")
            self.overview_address = self.label("Checking network addresses…")
            self.overview_address.set_selectable(True)
            address_panel.pack_start(self.overview_address, False, False, 0)
            self.address_choice = Gtk.ComboBoxText()
            self.address_choice.get_accessible().set_name("Connection address")
            for cell in self.address_choice.get_cells():
                cell.set_property("ellipsize", Pango.EllipsizeMode.MIDDLE)
                cell.set_property("max-width-chars", 30)
            self.copy_addresses_button = self.button("Copy address", self.copy_addresses, "suggested-action", "edit-copy-symbolic")
            self.copy_addresses_button.set_sensitive(False)
            self.address_choice.connect("changed", lambda _choice: self.copy_addresses_button.set_sensitive(self.address_choice.get_active() >= 0))
            address_panel.pack_start(self.actions(self.address_choice, self.copy_addresses_button), False, False, 0)
            overview.pack_start(address_panel, False, False, 0)
            overview.pack_start(self.label("Remote access shares this desktop, mouse and keyboard with local users.", "muted"), False, False, 0)

            connections = self.add_page("connections", "Connections & devices",
                                        "See who is connected and manage authorized access.")
            connection_panel = self.panel("Current connection")
            self.connection_value = self.label("Connection: checking…", "section-title")
            connection_panel.pack_start(self.connection_value, False, False, 0)
            connection_panel.pack_start(self.label("Disconnecting ends remote control and follows the session's Lock on exit setting.", "muted"), False, False, 0)
            self.take_control_button = self.button("Disconnect and take back control", self.take_control, "destructive-action", "network-offline-symbolic")
            self.take_control_button.set_sensitive(False)
            connection_panel.pack_start(self.actions(self.take_control_button), False, False, 0)
            connections.pack_start(connection_panel, False, False, 0)
            device_panel = self.panel("Authorized devices", "Revoking access is different from disconnecting. A revoked device must sign in again.")
            self.device_count = self.label("Loading devices…", "muted")
            device_panel.pack_start(self.device_count, False, False, 0)
            self.device_empty = self.label("No authorized devices yet. Sign in from Android to get started.", "muted")
            self.device_empty.set_no_show_all(True)
            device_panel.pack_start(self.device_empty, False, False, 0)
            self.device_store = Gtk.ListStore(str, str)
            self.device_view = Gtk.TreeView(model=self.device_store)
            for index, title in enumerate(("Device", "Authorization ID")):
                cell = Gtk.CellRendererText()
                cell.set_property("ellipsize", Pango.EllipsizeMode.MIDDLE)
                column = Gtk.TreeViewColumn(title, cell, text=index)
                column.set_sizing(Gtk.TreeViewColumnSizing.FIXED)
                column.set_fixed_width(180)
                column.set_expand(True)
                column.set_resizable(True)
                self.device_view.append_column(column)
            self.device_view.get_selection().connect("changed", self.device_selected)
            scroller = Gtk.ScrolledWindow()
            scroller.set_policy(Gtk.PolicyType.AUTOMATIC, Gtk.PolicyType.AUTOMATIC)
            scroller.set_min_content_height(140)
            scroller.add(self.device_view)
            device_panel.pack_start(scroller, True, True, 0)
            self.refresh_button = self.button("Refresh devices", self.refresh_devices, icon="view-refresh-symbolic")
            self.revoke_button = self.button("Revoke selected…", self.confirm_revoke, "destructive-action", "edit-delete-symbolic")
            self.revoke_button.set_sensitive(False)
            device_panel.pack_start(self.actions(self.refresh_button, self.revoke_button), False, False, 0)
            connections.pack_start(device_panel, False, False, 0)

            troubleshooting = self.add_page("troubleshooting", "Troubleshooting",
                                             "Understand a problem and take the next safe step.")
            diagnostics = self.panel("Connection checks")
            self.status_value = self.label("Checking host…", "section-title")
            self.diagnostic_value = self.label("Recovery: checking…", "muted")
            self.diagnostic_action = self.label("Checking recommended action…")
            for widget in (self.status_value, self.diagnostic_value, self.diagnostic_action):
                diagnostics.pack_start(widget, False, False, 0)
            self.refresh_diagnostic_button = self.button("Refresh checks", self.refresh_owner_state, icon="view-refresh-symbolic")
            self.retry_recovery_button = self.button("Retry recovery", self.retry_recovery, icon="view-restore-symbolic")
            self.retry_recovery_button.set_sensitive(False)
            self.copy_diagnostic_button = self.button("Copy diagnostics", self.copy_diagnostics, icon="edit-copy-symbolic")
            diagnostics.pack_start(self.actions(self.refresh_diagnostic_button, self.retry_recovery_button, self.copy_diagnostic_button), False, False, 0)
            troubleshooting.pack_start(diagnostics, False, False, 0)
            network = self.panel("Local addresses", "These addresses describe this computer; they do not prove the phone can reach it.")
            self.address_value = self.label("Checking network addresses…")
            self.address_value.set_selectable(True)
            network.pack_start(self.address_value, False, False, 0)
            troubleshooting.pack_start(network, False, False, 0)
            troubleshooting.pack_start(self.label("Recovery keeps its saved state until restoration is confirmed. Do not delete recovery files to bypass an error.", "muted"), False, False, 0)

            settings = self.add_page("settings", "Settings & access",
                                     "Manage how devices identify and sign in to this host.")
            account = self.panel("Linux account", "Use the existing Linux username and password for this desktop. No separate Omaremote account is needed.")
            self.account_status_value = self.label("Checking login status…")
            account.pack_start(self.account_status_value, False, False, 0)
            self.reconnect_ready = False
            self.reconnect_status = self.label("Checking secure reconnect setup…", "muted")
            account.pack_start(self.reconnect_status, False, False, 0)
            self.setup_unlock_button = self.button("Secure reconnect setup", self.setup_unlock, icon="changes-prevent-symbolic")
            self.setup_unlock_button.set_sensitive(False)
            self.setup_unlock_button.set_tooltip_text("Setup changes are not available in this preview. Existing configuration is unchanged.")
            account.pack_start(self.actions(self.setup_unlock_button), False, False, 0)
            account.pack_start(self.label("Secure reconnect setup is read-only in this preview. Your existing setup remains in effect.", "muted"), False, False, 0)
            settings.pack_start(account, False, False, 0)
            identity = self.panel("Host identity", "Compare this fingerprint when verifying the host for a first connection.")
            self.fingerprint_value = self.label("Fingerprint: unavailable", "muted")
            self.fingerprint_value.set_selectable(True)
            identity.pack_start(self.fingerprint_value, False, False, 0)
            self.copy_button = self.button("Copy fingerprint", self.copy_fingerprint, icon="edit-copy-symbolic")
            self.copy_button.set_sensitive(False)
            identity.pack_start(self.actions(self.copy_button), False, False, 0)
            settings.pack_start(identity, False, False, 0)
            pair_panel = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
            pair_panel.set_border_width(12)
            pair_panel.pack_start(self.label("Normal Android sign-in needs no pairing code. Use this only for legacy device enrollment.", "muted"), False, False, 0)
            self.code_value = self.label(CODE_PLACEHOLDER, "code")
            self.code_value.set_selectable(True)
            pair_panel.pack_start(self.code_value, False, False, 0)
            self.expiry_value = self.label("Codes expire after five minutes.", "muted")
            pair_panel.pack_start(self.expiry_value, False, False, 0)
            self.pair_button = self.button("Request pairing code", self.request_pair, icon="list-add-symbolic")
            self.close_pair_button = self.button("Close pairing window", self.close_pairing)
            pair_panel.pack_start(self.actions(self.pair_button, self.close_pair_button), False, False, 0)
            self.legacy_expander = Gtk.Expander(label="Advanced: legacy device pairing")
            self.legacy_expander.add(pair_panel)
            settings.pack_start(self.legacy_expander, False, False, 0)

            about = self.add_page("about", "About Omaremote", "Remote desktop built for your existing Omarchy workspace.")
            project = self.panel("Omaremote Host", "A native Linux management app for the Omaremote host service and Android client.")
            self.host_version_value = self.label("Host version: unavailable", "muted")
            project.pack_start(self.host_version_value, False, False, 0)
            project.pack_start(self.label("The client and host can have separate versions. Connection features depend on their compatibility.", "muted"), False, False, 0)
            project.pack_start(Gtk.LinkButton.new_with_label("https://github.com/mekavo/omaremote", "Project source & releases"), False, False, 0)
            about.pack_start(project, False, False, 0)
            license_panel = self.panel("Open source", "Omaremote is licensed under AGPL-3.0-or-later. Dependencies retain their own licenses.")
            license_panel.pack_start(Gtk.LinkButton.new_with_label("https://www.gnu.org/licenses/agpl-3.0.html", "Read the AGPL license"), False, False, 0)
            about.pack_start(license_panel, False, False, 0)
            about.pack_start(self.label("This management window is independent of the remote session. Closing it leaves the host running.", "muted"), False, False, 0)

            shell.pack_start(Gtk.Separator(), False, False, 0)
            footer = Gtk.Box(spacing=10)
            footer.set_margin_start(18)
            footer.set_margin_end(18)
            footer.set_margin_top(8)
            footer.set_margin_bottom(8)
            self.spinner = Gtk.Spinner()
            footer.pack_start(self.spinner, False, False, 0)
            self.message = self.label("Checking local host…", "muted")
            self.message.get_style_context().add_class("small")
            footer.pack_start(self.message, True, True, 0)
            self.freshness_value = self.label("Not checked yet", "muted")
            self.freshness_value.get_style_context().add_class("small")
            footer.pack_end(self.freshness_value, False, False, 0)
            shell.pack_end(footer, False, False, 0)
            self.show_page("overview")
            self.show_all()

        def copy_addresses(self, _button: Gtk.Button) -> None:
            address = connection_address(self.address_choice.get_active_text())
            if address:
                Gtk.Clipboard.get_default(self.get_display()).set_text(address, -1)
                self.message.set_text("Address copied. Use it when adding this server in Android.")

        def update_overview(self) -> None:
            data = self.diagnostic_data
            active = data.get("active") is True
            recovering = data.get("recovering") is True
            reason = data.get("reason_code")
            if recovering:
                title, pill, style = "Finishing previous session", "Recovering", "warning"
                detail = "Desktop restoration must finish before another connection. Open Troubleshooting for recovery checks."
            elif reason and reason != "ready":
                title, pill, style = "Your host needs attention", "Needs attention", "problem"
                detail = "Open Troubleshooting for the observed problem and next steps."
            elif active:
                title, pill, style = "You're connected", "Connected", "ready"
                detail = "A remote device is using this desktop. You can manage its session in Connections."
            elif reason == "ready" and data.get("dependency_readiness") is not True:
                title, pill, style = "Connection setup needs attention", "Check setup", "warning"
                detail = "Realtime video or remote input setup is unavailable or unverified. Compatibility video is checked separately below. Open Troubleshooting before connecting."
            elif reason == "ready" and "active" in data and self.login_ready is not True:
                title, pill, style = "Check your sign-in setup", "Checking access", "warning"
                detail = "The host is running. Open Settings to check Linux login and secure reconnect status."
            elif reason == "ready" and "active" in data:
                title, pill, style = "Ready to connect", "Ready", "ready"
                detail = "Open Omaremote on your phone or tablet and choose this computer."
            else:
                title, pill, style = "Your host needs attention", "Needs attention", "problem"
                detail = "Open Troubleshooting for the observed problem and next steps."
            self.summary_title.set_text(title)
            self.summary_subtitle.set_text(detail)
            self.status_pill.set_text(pill)
            context = self.status_pill.get_style_context()
            for old in ("ready", "warning", "problem"):
                context.remove_class(old)
            context.add_class(style)
            self.overview_connection.set_text(self.connection_value.get_text())
            self.overview_ready.set_text("Desktop recovery: pending" if recovering else
                                         "Desktop recovery: clear" if "active" in data else
                                         "Desktop recovery: unknown")
            self.overview_prereqs.set_text(capture_readiness_text(data))
            count = len(self.host_addresses)
            self.overview_address.set_text(f"{count} connection address{'es' if count != 1 else ''} available" if count else "No network address available")
            self.copy_addresses_button.set_sensitive(bool(self.host_addresses))
            self.address_choice.set_sensitive(bool(self.host_addresses))

        def set_busy(self, busy: bool) -> None:
            self.busy = busy
            self.spinner.start() if busy else self.spinner.stop()
            self.update_owner_actions()

        def update_owner_actions(self) -> None:
            available = bool(self.diagnostic_data.get("instance"))
            for button in (self.pair_button, self.close_pair_button, self.refresh_button):
                button.set_sensitive(not self.busy and available)
            self.refresh_diagnostic_button.set_sensitive(not self.busy)
            self.copy_diagnostic_button.set_sensitive(not self.busy and bool(self.diagnostic_data))
            self.copy_button.set_sensitive(not self.busy and self.fingerprint is not None)
            self.revoke_button.set_sensitive(not self.busy and available and self.selected_device() is not None)
            self.setup_unlock_button.set_sensitive(False)
            self.update_connection_actions()

        def update_connection_actions(self) -> None:
            try:
                generation = int(self.diagnostic_data.get("generation", "-1"))
            except (TypeError, ValueError):
                generation = -1
            identity = self.diagnostic_data.get("instance")
            valid_identity = (generation > 0 and isinstance(identity, str) and
                              re.fullmatch(r"[0-9a-f]{32}", identity) is not None)
            active = self.diagnostic_data.get("active") is True
            recovering = self.diagnostic_data.get("recovering") is True
            self.take_control_button.set_sensitive(not self.busy and active and not recovering and valid_identity)
            self.retry_recovery_button.set_sensitive(not self.busy and recovering and not active and valid_identity)

        def run_background(self, description: str, action: Callable[[], Any], done: Callable[[Any, Exception | None], None] | None = None) -> None:
            if self.busy:
                return
            self.set_busy(True)
            self.message.set_text(f"{description.capitalize()}…")

            def work() -> None:
                value: Any = None
                error: Exception | None = None
                try:
                    value = action()
                except Exception as exc:  # all backend errors become generic UI state
                    error = exc
                GLib.idle_add(finish, value, error)

            def finish(value: Any, error: Exception | None) -> bool:
                if self.closed:
                    return GLib.SOURCE_REMOVE
                self.set_busy(False)
                if done:
                    done(value, error)
                elif error:
                    self.message.set_text(str(error) if isinstance(error, OwnerError) else "Host unavailable; refresh checks or inspect the host service")
                return GLib.SOURCE_REMOVE

            threading.Thread(target=work, name="omaremote-owner", daemon=True).start()

        def load_status(self) -> dict[str, Any]:
            try:
                result=invoke(self.binary,"status")
                session = invoke(self.binary, "session-status")
            except OwnerError:
                fallback = local_service_diagnostics(self.binary)
                if fallback is None:
                    raise
                return {'_host_unavailable': True, '_local_addresses': local_addresses(), **fallback}
            require_matching_instance(result.get("instance"), session.get("instance"))
            for key in ("active", "recovering", "generation_text", "instance", "device_name", "stage", "reason_code", "updated_at",
                        "host_version", "omarchy_version", "hyprland_version", "recorder_available",
                        "media_helper_available", "gstreamer_available", "ydotool_available",
                        "secure_reconnect_configured", "capture_constraint"):
                if key in session:
                    result[key] = session[key]
            result['_local_addresses']=local_addresses()
            return result

        def apply_status(self, payload: dict[str, Any], error: Exception | None) -> None:
            payload = payload if isinstance(payload, dict) else {}
            addresses = payload.get('_local_addresses', [])
            available = [value for value in addresses[:32] if isinstance(value, str) and len(value) <= 160 and connection_address(value)] if isinstance(addresses, list) else []
            if available != self.host_addresses:
                selected = self.address_choice.get_active_text()
                self.host_addresses = available
                self.address_choice.remove_all()
                for address in available:
                    self.address_choice.append_text(address)
                self.address_choice.set_active(available.index(selected) if selected in available else 0 if available else -1)
            self.address_value.set_text("\n".join(self.host_addresses) or "No network address available")
            previous_instance = self.diagnostic_data.get('instance')
            self._apply_status(payload, error)
            instance = self.diagnostic_data.get('instance')
            if not instance or instance != previous_instance:
                self.login_ready = None
                self.device_store.clear()
                self.device_count.set_text("Device status unavailable")
                self.device_empty.set_text("Checking authorized devices…")
                self.device_empty.set_visible(True)
                self.overview_login.set_text("Linux login: not verified")
                self.account_status_value.set_text("Login status unavailable; refresh checks")
            if not instance:
                self.fingerprint = None
                self.reconnect_status.set_text("Secure reconnect: not verified")
                self.update_fingerprint()
            self.update_overview()
            self.update_owner_actions()
            self.freshness_value.set_text("Checked " + time.strftime("%H:%M:%S"))

        def _apply_status(self, payload: dict[str, Any], error: Exception | None) -> None:
            if error is None and payload.get('_host_unavailable') is True:
                self.diagnostic_data = {key: payload[key] for key in ('stage', 'reason_code', 'service_state')}
                self.retry_recovery_button.set_sensitive(False)
                self.take_control_button.set_sensitive(False)
                self.connection_value.set_text('Connection: unavailable')
                self.status_value.set_text('Host service: ' + payload['service_state'])
                self.diagnostic_value.set_text('Recovery: ' + payload['reason_code'].replace('_', ' '))
                guidance = {
                    'previous_boot_recovery': 'Saved recovery belongs to a previous boot. Apply the snapshot-backed repair package, then refresh checks. Keep the saved recovery files.',
                    'host_service_stopped': 'Check the host service with systemctl --user status omaremote-host.service. Copy diagnostics for support before changing recovery files.',
                    'owner_api_unavailable': 'The service is running but its local API is unavailable. Refresh checks; copy diagnostics if this persists.',
                }
                self.diagnostic_action.set_text(guidance[payload['reason_code']])
                self.message.set_text('Host startup needs attention')
                self.fingerprint = None
                self.fingerprint_value.set_text('Fingerprint: unavailable')
                self.copy_button.set_sensitive(False)
                return
            if error:
                self.diagnostic_data = {}
                self.retry_recovery_button.set_sensitive(False)
                self.diagnostic_value.set_text("Recovery diagnostics unavailable")
                self.diagnostic_action.set_text("Refresh checks. If the host is unreachable, check its service on the laptop.")
                self.connection_value.set_text("Connection: unavailable")
                self.status_value.set_text("Host unavailable; refresh checks or inspect the host service")
                self.fingerprint = None
                self.fingerprint_value.set_text("Fingerprint: unavailable")
                self.copy_button.set_sensitive(False)
                self.message.set_text("Host unavailable; refresh checks or inspect the host service")
                self.take_control_button.set_sensitive(False)
                return
            try:
                self.fingerprint, seconds, available = status_payload(payload)
            except OwnerError as exc:
                self.status_value.set_text("Host returned an unsupported owner response")
                self.diagnostic_data = {}
                self.connection_value.set_text("Connection: unavailable")
                self.take_control_button.set_sensitive(False)
                self.retry_recovery_button.set_sensitive(False)
                self.message.set_text(str(exc))
                return
            self.status_value.set_text("Running")
            try:
                self.diagnostic_data = diagnostics_payload(payload)
                self.diagnostic_data["dependency_readiness"] = dependency_readiness(self.diagnostic_data)
                host_version = self.diagnostic_data.get("host_version")
                omarchy_version = self.diagnostic_data.get("omarchy_version")
                hyprland_version = self.diagnostic_data.get("hyprland_version")
                if host_version:
                    details = [f"Host version: {host_version}"]
                    if omarchy_version:
                        details.append(f"Omarchy {omarchy_version}")
                    if hyprland_version:
                        details.append(f"Hyprland {hyprland_version}")
                    self.host_version_value.set_text(" · ".join(details))
                device_name = self.diagnostic_data.get("device_name")
                if self.diagnostic_data["active"] and device_name:
                    self.connection_value.set_text(f"Connection: active · {device_name}")
                elif self.diagnostic_data["active"]:
                    self.connection_value.set_text("Connection: active · device name unavailable")
                else:
                    self.connection_value.set_text("Connection: idle")
                reason_labels = {
                    "ready": "ready", "previous_session_recovery": "previous session recovery",
                    "media_start_failed": "media start failed", "display_recovery_required": "display recovery required",
                    "host_unavailable": "host unavailable", "auth_required": "authentication required",
                    "invalid_workspace_recovery": "host update needed", "session_busy": "host busy",
                }
                reason = reason_labels.get(self.diagnostic_data["reason_code"], "unrecognized host report")
                stage = self.diagnostic_data["stage"].replace("_", " ")
                self.diagnostic_value.set_text(f"Recovery: {stage} · {reason}")
                actions = {
                    "ready": "Connected." if self.diagnostic_data["active"] else "Ready to connect from Android.",
                    "previous_session_recovery": "Wait for recovery, then refresh checks. Retry recovery if it stays blocked.",
                    "display_recovery_required": "Retry desktop recovery, then refresh checks. If it fails again, copy diagnostics for support.",
                    "media_start_failed": "Choose Retry on Android. If video still fails, copy diagnostics and check host/client updates.",
                    "auth_required": "Check the Linux username and password selected in Android, then reconnect.",
                    "host_unavailable": "Check that Omaremote Host is running on the laptop and that the phone can reach its address.",
                    "session_busy": "Wait for the current operation to finish, then refresh checks.",
                }
                readiness = self.diagnostic_data.get("dependency_readiness")
                if readiness is False and self.diagnostic_data["reason_code"] == "ready":
                    self.diagnostic_action.set_text("Realtime video or remote input needs attention. Repair the host installation; JPEG compatibility availability alone does not guarantee Android fallback.")
                else:
                    self.diagnostic_action.set_text(actions.get(self.diagnostic_data["reason_code"],
                    "Refresh checks and copy diagnostics for support. Keep the saved recovery state; this app does not recognize the reported reason."))
                self.update_connection_actions()
            except OwnerError as exc:
                self.diagnostic_data = {}
                self.diagnostic_value.set_text("Recovery diagnostics unavailable")
                self.diagnostic_action.set_text("Refresh checks. If the host is unreachable, check its service on the laptop.")
                self.message.set_text(str(exc))
                self.retry_recovery_button.set_sensitive(False)
                self.take_control_button.set_sensitive(False)
                self.connection_value.set_text("Connection: unavailable")
                return
            self.reconnect_ready = payload.get('desktop_unlock_configured') is True
            self.reconnect_status.set_text("Secure reconnect: configured" if self.reconnect_ready else "Secure reconnect: setup required")
            self.setup_unlock_button.set_sensitive(False)
            self.address_value.set_text('\n'.join(self.host_addresses) or 'No network address available')
            self.update_fingerprint()
            if seconds and not self.pairing_code:
                self.expiry_value.set_text(f"An existing pairing window expires in {seconds}s")
            self.message.set_text("Host status updated")

        def apply_periodic_status(self, payload: Any, error: Exception | None) -> None:
            self.apply_status(payload,error)
            if error is None and self.diagnostic_data.get('instance') and self.login_ready is None:
                self.run_background("checking login",self.load_account_status,self.apply_account_status_then_devices)

        def auto_refresh_status(self) -> bool:
            if self.closed:
                return GLib.SOURCE_REMOVE
            if not self.busy and not self.modal_open:
                self.run_background("refreshing connection", self.load_status, self.apply_periodic_status)
            return GLib.SOURCE_CONTINUE

        def load_devices(self) -> list[tuple[str, str]]:
            return devices_payload(invoke(self.binary, "devices"))

        def setup_unlock(self, _button: Gtk.Button) -> None:
            self.message.set_text("Setup changes are not available in this preview. Existing configuration is unchanged.")

        def apply_devices(self, value: Any, error: Exception | None) -> None:
            if error:
                self.message.set_text(str(error) if isinstance(error, OwnerError) else "Device status unavailable; refresh checks")
                self.device_store.clear()
                self.device_count.set_text("Device status unavailable")
                self.device_empty.set_text("Refresh checks to reload authorized devices.")
                self.device_empty.set_visible(True)
                return
            self.device_store.clear()
            self.device_empty.set_text("No authorized devices yet. Sign in from Android to get started.")
            self.device_count.set_text(f"{len(value)} authorized device(s)")
            self.device_empty.set_visible(not value)
            for device_id, name in value:
                self.device_store.append((name, device_id))
            self.message.set_text(f"{len(value)} registered device(s)")

        def update_fingerprint(self) -> None:
            if self.fingerprint:
                self.fingerprint_value.set_text(
                    f"Fingerprint: {self.fingerprint[:32]}\n{self.fingerprint[32:]}"
                )
            else:
                self.fingerprint_value.set_text("Fingerprint: unavailable")
            self.copy_button.set_sensitive(self.fingerprint is not None and not self.busy)

        def selected_device(self) -> tuple[str, str] | None:
            model, iterator = self.device_view.get_selection().get_selected()
            if iterator is None:
                return None
            return model.get_value(iterator, 0), model.get_value(iterator, 1)

        def device_selected(self, _selection: Any) -> None:
            self.revoke_button.set_sensitive(not self.busy and bool(self.diagnostic_data.get("instance")) and self.selected_device() is not None)

        def copy_fingerprint(self, _button: Gtk.Button) -> None:
            if self.fingerprint:
                Gtk.Clipboard.get_default(self.get_display()).set_text(self.fingerprint, -1)
                self.message.set_text("Fingerprint copied")

        def copy_diagnostics(self, _button: Gtk.Button) -> None:
            if self.diagnostic_data:
                Gtk.Clipboard.get_default(self.get_display()).set_text(
                    json.dumps(self.diagnostic_data, sort_keys=True), -1)
                self.message.set_text("Safe diagnostics copied")

        def retry_recovery(self, _button: Gtk.Button) -> None:
            try:
                generation = int(self.diagnostic_data.get("generation", "0"))
                instance = self.diagnostic_data.get("instance")
            except (TypeError, ValueError):
                self.message.set_text("Recovery identity unavailable; refresh checks")
                return
            if generation <= 0 or not self.diagnostic_data.get("recovering") or self.diagnostic_data.get("active") or not isinstance(instance, str):
                self.message.set_text("Recovery retry is unavailable while a session is active")
                return
            self.run_background("scheduling recovery retry",
                                lambda: invoke(self.binary, "retry-recovery", generation=generation, instance=instance),
                                lambda _value, error: self.message.set_text(
                                    "Recovery retry scheduled" if error is None else str(error)))

        def take_control(self, _button: Gtk.Button) -> None:
            try:
                generation = int(self.diagnostic_data.get("generation", "0"))
                instance = self.diagnostic_data.get("instance")
            except (TypeError, ValueError):
                self.message.set_text("Connection identity unavailable; refresh checks")
                return
            if (generation <= 0 or not self.diagnostic_data.get("active") or self.diagnostic_data.get("recovering") or
                    not isinstance(instance, str)):
                self.message.set_text("Taking back control is unavailable while the connection is changing")
                return
            self.run_background(
                "disconnecting device",
                lambda: invoke(self.binary, "take-control", generation=generation, instance=instance),
                lambda _value, error: self.apply_take_control(error),
            )

        def apply_take_control(self, error: Exception | None) -> None:
            if error:
                self.message.set_text(str(error) if isinstance(error, OwnerError) else "Host unavailable; update the host")
                return
            self.message.set_text("Device disconnected; refreshing connection")
            self.refresh_owner_state()

        def clear_pairing(self, text: str = "No active pairing code") -> None:
            self.pairing_code = None
            self.pairing_deadline = 0
            self.code_value.set_text(CODE_PLACEHOLDER)
            self.expiry_value.set_text(text + ". Request a code deliberately; it expires after five minutes.")

        def request_pair(self, _button: Gtk.Button) -> None:
            self.clear_pairing("Requesting a new code…")
            instance = self.diagnostic_data.get("instance")

            def load_pair():
                payload = invoke(self.binary, "pair")
                require_matching_instance(instance, payload.get("instance"))
                return pair_payload(payload)

            self.run_background("requesting pairing", load_pair, self.apply_pair)

        def apply_pair(self, value: Any, error: Exception | None) -> None:
            if error:
                self.clear_pairing()
                self.fingerprint = None
                self.update_fingerprint()
                self.message.set_text(str(error) if isinstance(error, OwnerError) else "Host unavailable; update the host")
                return
            code, expires, fingerprint = value
            self.pairing_code = code
            self.code_value.set_text(" ".join(code))
            self.pairing_deadline = GLib.get_monotonic_time() // 1_000_000 + expires
            if fingerprint:
                self.fingerprint = fingerprint
                self.update_fingerprint()
            self.status_value.set_text("Running; pairing is available")
            self.message.set_text("Pairing code ready; share it only with the intended device")
            self.update_countdown()
            GLib.timeout_add(1000, self.update_countdown)

        def update_countdown(self) -> bool:
            if self.closed or not self.pairing_code:
                return GLib.SOURCE_REMOVE
            remaining = max(0, self.pairing_deadline - GLib.get_monotonic_time() // 1_000_000)
            if remaining == 0:
                self.clear_pairing("Pairing code expired")
                self.status_value.set_text("Running; pairing code expired")
                return GLib.SOURCE_REMOVE
            self.expiry_value.set_text(f"Expires in {remaining}s")
            return GLib.SOURCE_CONTINUE

        def close_pairing(self, _button: Gtk.Button) -> None:
            self.clear_pairing("Closing pairing window…")
            self.run_background("closing pairing", lambda: invoke(self.binary, "close-pairing"), self.apply_close_pairing)

        def apply_close_pairing(self, _value: Any, error: Exception | None) -> None:
            if error:
                self.message.set_text(str(error) if isinstance(error, OwnerError) else "Host unavailable; update the host")
            else:
                self.clear_pairing()
                self.status_value.set_text("Running; pairing is closed")
                self.message.set_text("Pairing window closed")

        def refresh_devices(self, _button: Gtk.Button) -> None:
            self.refresh_owner_state()

        def refresh_owner_state(self, _button: Gtk.Button | None = None) -> None:
            self.run_background("refreshing host", self.load_status, self.apply_status_then_account)

        def apply_status_then_devices(self, value: Any, error: Exception | None) -> None:
            self.apply_status(value, error)
            self.run_background("refreshing devices", self.load_devices, self.apply_devices)

        def load_account_status(self) -> tuple[bool, str | None]:
            return account_status_payload(invoke(self.binary, "account-status"))

        def apply_status_then_account(self, value: Any, error: Exception | None) -> None:
            self.apply_status(value, error)
            self.run_background("checking login", self.load_account_status, self.apply_account_status_then_devices)

        def apply_account_status_then_devices(self, value: Any, error: Exception | None) -> None:
            self.apply_account_status(value, error)
            self.run_background("loading devices", self.load_devices, self.apply_devices)

        def apply_account_status(self, value: Any, error: Exception | None) -> None:
            if error:
                self.account_status_value.set_text("Login status unavailable; refresh checks")
                self.overview_login.set_text("Linux login: not verified")
                self.login_ready = None
                self.update_overview()
                return
            configured, username = value
            self.login_ready = configured
            self.update_overview()
            self.overview_login.set_text("Linux login: configured" if configured else "Linux login: setup needs attention")
            if configured:
                self.account_status_value.set_text(f"Linux login ready: {username}")
            else:
                self.account_status_value.set_text(f"Linux sign-in service unavailable ({username or 'desktop user'})")

        def confirm_revoke(self, _button: Gtk.Button) -> None:
            selected = self.selected_device()
            if selected is None or self.busy or not self.diagnostic_data.get("instance"):
                return
            name, device_id = selected
            dialog = Gtk.MessageDialog(self, Gtk.DialogFlags.MODAL, Gtk.MessageType.WARNING, Gtk.ButtonsType.NONE, "Revoke this device?")
            dialog.format_secondary_text(f"{name or device_id} will lose host access. This cannot be undone from this window.")
            dialog.add_button("Cancel", Gtk.ResponseType.CANCEL)
            dialog.add_button("Revoke device", Gtk.ResponseType.OK)
            self.modal_open = True
            try:
                response = dialog.run()
            finally:
                self.modal_open = False
                dialog.destroy()
            if response == Gtk.ResponseType.OK:
                self.run_background("revoking device", lambda: invoke(self.binary, "revoke", device_id), self.apply_revoke)

        def apply_revoke(self, _value: Any, error: Exception | None) -> None:
            if error:
                self.message.set_text(str(error) if isinstance(error, OwnerError) else "Host unavailable; update the host")
            else:
                self.message.set_text("Device revoked; refreshing devices")
                self.refresh_owner_state()

        def on_destroy(self, _window: Any) -> None:
            self.closed = True
            if self.refresh_source:
                GLib.source_remove(self.refresh_source)
                self.refresh_source = 0
            self.pairing_code = None
            application.quit()

    window = None
    def activate(_application: Any) -> None:
        nonlocal window
        if window is not None and not window.closed:
            window.present()
            return
        window = OwnerWindow()
        window.show_all()
        if on_ready is not None:
            GLib.idle_add(lambda: on_ready(window) or GLib.SOURCE_REMOVE)

    application.connect("activate", activate)
    return application.run([])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host-binary", type=Path, default=DEFAULT_BINARY, help="host executable for owner requests")
    parser.add_argument("--self-test", action="store_true", help="run pure response validation checks without GTK or host commands")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return 0
    if not args.host_binary.is_absolute():
        parser.error("--host-binary must be absolute")
    try:
        return run_gui(args.host_binary)
    except OwnerError as exc:
        print(str(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
