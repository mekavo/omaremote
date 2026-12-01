# Omaremote Linux host

Development Rust host for an existing Omarchy/Hyprland desktop. Normal Android
sessions use supervised wf-recorder/H.264 capture and GStreamer WebRTC, with
authenticated low-latency input. A continuous JPEG compatibility path remains.
Input uses Hyprland/ydotool and wtype; clipboard uses wl-clipboard. Locking
verifies the exact login session and native Omarchy secure-lock state, with
logind support on compatible desktops. Physical Fold latency, fault recovery,
sleep/resume and compositor restart remain acceptance gates.

The installed service uses a [desktop startup guard](../docs/SESSION-STARTUP.md)
to acquire and verify the current graphical context before opening its listener.
This avoids boot-time authentication/capture failures when systemd starts before
UWSM imports the desktop environment. A read-only readiness check is available:
`python3 tools/omaremote-session.py --check` from the repository root.

The shared-desktop candidate preserves host resolution and workspaces. Automatic
layout changes are retired; older enable flags cannot turn them back on.
Legacy display recovery remains packaged for cleanup of older sessions. Native
cursor tracking uses bounded read-only Hyprland socket requests outside the
session mutex. Zoom and panning happen in the Android viewer.

## Install the prebuilt host

When a preview supplies the x86-64 installer, download it and its matching
checksum from the same trusted release. From the download directory in your
Hyprland desktop terminal, run:

```sh
sha256sum --strict -c omaremote-host-install-x86_64.sh.sha256 && bash omaremote-host-install-x86_64.sh
```

Run it from an unlocked Hyprland desktop. The installer uses pacman to install
any missing runtime packages, starts and tests the user input service, and
asks before enabling native lock integration or granting your desktop account
access to `/dev/uinput` if needed. That grant is tied to your account's numeric
UID and is reapplied when the input device appears after reboot. To remove it,
delete the installer-created files
`/etc/udev/rules.d/70-omaremote-uinput.rules` and
`/etc/modules-load.d/omaremote-uinput.conf`, then reboot. Pacman may ask for
your sudo password. Cargo is only needed to build from source. Use the installer that
matches your Android preview.

If the installer detects one LAN subnet and finds UFW, it offers to allow
TCP port 47991 from that subnet on the detected interface. Accept only if
you trust that network. The rule is optional and applies only when UFW is
already active.

For manual UFW setup, replace `TRUSTED_SUBNET` with the network your phone
connects from, such as `192.168.1.0/24`:

```sh
sudo ufw allow from TRUSTED_SUBNET to any port 47991 proto tcp
```

If the phone and host are on separate VLANs, the router also needs to allow
that connection. To remove a rule, run `sudo ufw status numbered` and
`sudo ufw delete RULE_NUMBER` with the number shown for the Omaremote rule.

## Optional Tailscale access

To give an Omarchy workstation its own address on your tailnet, run:

```sh
sudo pacman -S --needed tailscale
sudo systemctl enable --now tailscaled
sudo tailscale up
tailscale ip -4
```

Open the sign-in URL printed by `tailscale up` and authorize the workstation
on the same tailnet as the phone. In Omaremote, add the workstation's
Tailscale IPv4 address on port `47991`. If your tailnet has access rules,
allow this connection from the phone to the workstation. For a LAN-only
setup, use the workstation's LAN address. See the
[Tailscale Linux setup guide](https://tailscale.com/docs/install/linux).

## Prerequisites

Building from source requires Rust 1.89+ (validated with 1.96.1), a C linker,
and PAM development headers. The prebuilt x86-64 host uses the system PAM
runtime and does not require Rust or a compiler.

The host runs in an existing Omarchy/Hyprland graphical session with OpenSSL,
coreutils timeout, grim, hyprctl, wtype, ydotool with a reachable daemon and
uinput access, wl-copy/wl-paste, and loginctl. Standard Android WebRTC sessions
also need wf-recorder with libx264, the GStreamer WebRTC and SDP Python
bindings, libnice, and the H.264 parser and RTP payloader plugins.
The desktop owner window additionally uses Python 3, PyGObject and GTK 3.
The user service needs the correct desktop environment and input socket access.
The current installer does not install a privileged input daemon.

From a terminal in the intended desktop session, run the session check and
verify that the media plugin factories are present before installing:

```sh
python3 tools/omaremote-session.py --check
for plugin in webrtcbin nicesrc nicesink h264parse rtph264pay; do
  gst-inspect-1.0 "$plugin" >/dev/null || exit 1
done
```

The session check also works from the extracted prebuilt host bundle.
Actual capture, input permissions, and desktop locking need a live acceptance
session on each supported Omarchy version.

Text uses the Wayland virtual-keyboard protocol through wtype, rather than
ydotool's delayed keyboard-layout emulation. Input is limited to 4096 UTF-8
bytes per text request, with a three-second command timeout; larger transfers
should use explicit clipboard actions. The source now feeds `wtype -` through
stdin, keeping potentially sensitive text out of process command lines. This
does not alter the local clipboard. Verify the deployed host version before
assuming it includes the stdin privacy change; source checks alone do not
establish the installed binary's behavior.
Real Unicode delivery remains an acceptance gate. See
[wtype's upstream documentation](https://github.com/atx/wtype).

## TLS and registration

New source requires a TLS certificate/key. The source installer generates an
owner-only EC identity if no identity exists and refuses incomplete pairs:

```bash
./bin/omaremote-host install
./bin/omaremote-host status
```

Installation builds a release executable, copies it atomically to
`~/.local/lib/omaremote/omaremote-host`, writes the user service, and restarts it.
Spaces in paths are quoted; unsupported special characters in the executable
path are rejected. The matching development migration was tested; the new owner
window/launcher installation is tested separately with a disposable HOME and
stubbed service manager before live deployment. Before upgrading an old host without markers, disconnect its
clients and secure the local desktop. Old shared bearer credentials are not
compatible with the new per-device authorization model.

Standalone source execution with an existing protected identity:

```bash
cargo run --manifest-path linux-server/Cargo.toml -- \
  --bind 127.0.0.1:47991 \
  --tls-cert "$HOME/.config/omaremote/host-cert.pem" \
  --tls-key "$HOME/.config/omaremote/host-key.pem"
```

For intended LAN/VPN access the service binds port 47991. Use the existing Linux
username/password for the UID running the desktop; there is no separate app
account. The installer also starts a private same-user PAM authentication broker.
The network listener keeps NoNewPrivileges enabled; only that private local
broker permits PAM's existing unix_chkpwd helper. Linux account validity and
authentication use the installed system-remote-login policy. See
[Linux sign-in](../docs/USERNAME-PASSWORD.md) for limits and recovery.
First sign-in asks the client to trust the host identity, with fingerprint
details available for independent comparison. Legacy registration remains
compatible but closed by default; no pairing code is needed for Linux sign-in.
An explicitly requested legacy code is valid for five minutes, five submissions,
and one successful registration. After installing the owner-enabled
host, open **Omaremote Host** from the application launcher (or run `omaremote`)
to request a fresh code without restarting the host or desktop session. That
window also shows connection/recovery status, supports fenced disconnect,
closes pairing and manages registered-device revocation. QR enrollment
remains pending. See [owner controls](../docs/HOST-OWNER-UI.md).
The client encrypts each device secret using Android Keystore.

The host stores device-token hashes in `devices.json`. The older root
`credential.token` file is retained for internal helpers but is **not** accepted
as production device authorization.

```bash
~/.local/lib/omaremote/omaremote-host --list-devices
~/.local/lib/omaremote/omaremote-host --revoke-device DEVICE_ID
```

These owner commands do not start a listener. Revocation applies to subsequent
requests and active stream checks. Android revocation management remains open.

The owner window uses a separate local Unix socket, mode `0600`, within an
owner-only `0700` subdirectory of the host state directory. This is an OS-user
administration boundary: programs running as that user can administer the host.
No owner operations are added to the LAN/Tailscale HTTP interface. Local
requests are limited to 4 KiB and a two-second read deadline; responses are
bounded to 1 MiB with a two-second write deadline. The UI adds a five-second
subprocess timeout. Pairing results contain a one-time code and public identity;
device lists contain IDs/names, never bearer credentials or token digests.
The full socket path (`STATE_DIR/owner/control.sock`) must fit Linux's Unix-socket
path limit; unusually long custom state directories are unsupported.

Isolated validation, with no live service or desktop operations:

```bash
python3 tools/test-owner-api.py --host linux-server/target/debug/omaremote-host
python3 tools/test-owner-install.py
```

The installer check requires an existing release build, `desktop-file-validate`
and `systemd-analyze`. It redirects HOME into a temporary directory and stubs
cargo/service calls; it never installs to your actual home or restarts services.

## Session recovery

An active owner sends heartbeats every three seconds. A missing heartbeat expires
after more than 15 seconds, with a two-second watchdog tick. Exact login-session
identity is recorded before desktop exposure. Explicit close, watchdog, startup,
and the service exit hook use that marker; failed/unconfirmed locks retain it.
New streams wait for pending lock recovery. See
[session lifecycle](../docs/SESSION-LIFECYCLE.md) for stale-marker handling and
the limits of logind's LockedHint confirmation.

Default state is `~/.config/omaremote`; `OMAREMOTE_STATE_DIR` overrides it for
isolated testing. `--no-notification` suppresses pairing notifications in tests.
Plain HTTP requires `--insecure-dev-http` and a literal loopback bind; wildcard,
LAN, Tailscale and hostname binds are refused without TLS. It is only for
isolated protocol fixtures; Android does not accept it. Never use that flag
for real credentials or desktop content. Read the [security model](../SECURITY.md).

## Resource limits

The listener admits at most 32 workers before TLS/authentication and closes
excess sockets. TLS handshake plus HTTP headers/body have a total ten-second
deadline beneath rustls. Stream writes keep a five-second idle timeout after
request parsing. Capture has a two-second timeout with one-second kill grace,
16 MiB output limit, and child reaping; it does not hold the session mutex.
To reproduce the isolated TLS saturation/slow-request test without desktop
operations:

```bash
python3 tools/test-host-limits.py --host linux-server/target/debug/omaremote-host
```

Run that command from the repository root after building the debug host.

## Real-time media backend (development)

The WebRTC backend is implemented in `src/media.rs` and the supervised
`media/omaremote-media.py` worker. The installer packages the worker alongside
the host. It requires Python GObject/GStreamer WebRTC, libnice, H.264 parser/RTP
plugins, and wf-recorder with libx264 support. No additional public signaling
listener or external STUN/TURN service is configured. The existing pinned HTTPS
API authorizes session signaling and input; the worker receives grants only
through its private stdin pipe. Keep that pipe/SDP out of logs.

The video and low-latency input channel use peer-to-peer UDP on the reachable
LAN or Tailscale interface. TCP port 47991 serves the pinned TLS API. A network
policy that permits only the API port can allow sign-in while blocking video.

The normal Android session screen uses this backend on a compatible host.
Physical session quality and the supported-system acceptance matrix remain open.


## Legacy adaptive-layout overlay

Normal Android sessions share the existing desktop without resizing displays,
moving windows between workspaces, or showing this overlay. Pinch zoom and
cursor-follow panning are client-side. The options below describe the older
opt-in adaptive-layout path retained for development and recovery; they are not
required for the early-preview shared-desktop setup.

The cosmetic overlay and takeover helper are separate switches. To keep the
host bar accessible without showing the overlay, use
`OMAREMOTE_SHADE_ENABLED=1 OMAREMOTE_SHADE_VISUAL=0` with the installer. The
helper remains alive to maintain Super+Ctrl+Esc across Hyprland config reloads,
but creates no overlay windows and skips surface-presentation/restore-cover waits.
Visuals default to `1` for existing opt-in shade installations. This changes no
native lock policy. The workspace handoff and restoration still occur and may
be visible with visuals off. Do not disable the entire helper to remove visuals.
A private `~/.config/omaremote/host-screen.json` with
`{"show_overlay":false}` overrides the visual environment default for new display
workers, allowing a toggle without restarting the host service. Use a regular
owner-controlled file with mode0600. Invalid preferences fall back to the default;
they never authorize resizing or block recovery. An already running helper keeps
its startup mode until the session ends.
Back up the setup and take a fresh snapshot before changing installed settings.
