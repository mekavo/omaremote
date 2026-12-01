# Security status

Omaremote is a development remote-desktop system targeting Omarchy/Hyprland.
It is not yet approved for public production use. A successful connection or
passing automated suite does not establish complete security.

## Current boundaries

- Host identity is pinned; sign-in/control use HTTPS and media/input use
  authenticated WebRTC. Cleartext Android transport is disabled. First-use
  trust still requires confirming the intended host; TOFU does not independently
  authenticate an impersonated first connection. Identity changes fail closed.
- Linux credentials authenticate through the existing local PAM policy. The
  network host remains unprivileged; owner administration and the PAM adapter
  use separate protected Unix sockets. The host stores device-grant hashes,
  not a Linux password database.
- Android credential records use Keystore AES-GCM. Encrypted `.orb` backups
  include credentials inside authenticated ciphertext. Android OS backups are
  disabled. Corrupt records trigger recovery while retaining stored data.
- Every control operation is authorized for its current device/session lease.
  Revocation and crash/network watchdogs terminate control. Locking defaults to
  on; an authenticated shared-session opt-out is acknowledged and persisted for
  failure recovery. Stale leases remain denied regardless of this preference.
  Protected private-console sessions do not permit opt-out.
- Enrolled device grants belong to the configured host owner's shared console;
  they are not separate tenants. Authenticated devices may learn coarse host
  availability/recovery state even without the current control lease, as with
  the existing session readiness check. They cannot close, control or consume
  media from another lease. Revoke devices that should no longer be trusted.
- With a matching host and client, the host starts a 15-second deadline when
  it first receives authenticated background state for the current lease.
  Heartbeats and repeated background reports cannot extend it. An expired
  lease is closed, and recovery follows its negotiated lock policy. The host
  cannot detect a lifecycle event Android has yet to report. Older hosts
  rely on the Android timer and the separate heartbeat-loss backstop.
- **Current access shares the console.** The laptop desktop remains visible
  and locally usable during remote operation. Lock on exit is a separate
  preference. Secure private-console isolation is not implemented; blanking a
  display or creating a virtual display must never be described as a lock.
- Metadata diagnostics contain bounded numeric frame timings/sizes and fixed
  failure categories, in a private owner-only directory/file. No screenshots,
  credentials, input text, raw exception messages, SDP or network addresses are
  included.

Passwords must exist in memory during sign-in. Root, a compromised endpoint or
code running as the app/host OS user is outside these isolation guarantees.
Keystore hardware backing on real devices must be verified before claiming it.

## Optional shell plugin

The [Omarchy plugin](docs/OMARCHY-PLUGIN.md) runs as unsandboxed local shell
code. It uses the same-user owner API with fixed commands and bounded replies;
it reads no credentials. Disconnect is fenced by both host instance and the
displayed session generation, rechecked by the helper and host. Removing or
crashing the plugin does not stop the service or disconnect a remote user.
The plugin adds no console lock or remote isolation guarantee.

## Public release gates

Before distributing to other users:

1. Pass the documented functional and physical-device Definition of Done,
   including LAN/Tailscale, lock/reconnect, failure recovery and migration.
2. Review the threat model and all network/local privileged boundaries; perform
   dependency/advisory and independent security review. Track findings and fixes.
3. Build a non-debuggable APK and sign it with a protected maintainer release
   key. Never distribute a debug-signed build as a production release. Protect
   signing-key backups, publish artifact checksums and verify upgrade identity.
4. Establish a private vulnerability-reporting channel and a supported-version/
   update policy. No private reporting address is configured yet; this is an
   outstanding release requirement, not an invitation to publish exploit details.
5. Validate installation, uninstall and recovery on supported Omarchy versions;
   document required privileges/dependencies and avoid broad privileged daemons.
6. Verify that backup/import, diagnostic sharing and crash reporting cannot
   expose credentials. Keep telemetry local unless the user explicitly exports it.

Automatic display resizing and private-session isolation are outside this
preview's supported behavior. See [session lifecycle](docs/SESSION-LIFECYCLE.md)
for cleanup and recovery behavior.
