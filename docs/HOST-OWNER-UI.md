# Linux host management

`tools/omaremote-owner.py` is the GTK3 **Omaremote Host** application. It manages
the installed host using the same-user local owner API; it does not capture the
desktop or inject input. The source installer adds its launcher and icon.

## Open

Launch **Omaremote Host** or run:

```bash
python3 tools/omaremote-owner.py
```

The default binary is `~/.local/lib/omaremote/omaremote-host`. For an explicitly
isolated development host, use `--host-binary /absolute/path/to/omaremote-host`.
The window does not start or restart the service automatically.

## Connection and troubleshooting

- Read-only status loads at launch and refreshes every five seconds. Only one
  background operation runs at a time; CLI calls have a five-second timeout.
- Connection status shows idle/active state and the authorized device name.
- **Disconnect and take back control** targets the displayed host instance and
  positive session generation. Stale identities are rejected server-side.
- **Retry recovery** is available only for an inactive recovering session with
  a valid instance/generation. It schedules the existing watchdog, rather than
  deleting journals, moving unknown windows or unlocking the session.
- **Refresh checks** updates status immediately; **Copy diagnostics** exports
  bounded state/reason metadata without passwords, bearer grants or private keys.
- A stopped/unreachable host shows read-only service guidance. A validated saved
  prior-boot journal is reported separately. Machine-specific development repair
  scripts are not a general substitute for supported recovery.

Disconnect/retry controls are disabled for invalid identities, idle zero-generation
state, unsupported responses and incompatible session states. The app retains
recovery evidence on failures. Closing the window does not disconnect the host.
Physical shading is cosmetic; local-input isolation is not provided.

## Access management

The app displays local addresses, the Linux-account status and secure-reconnect
setup state. Normal Android sign-in uses that desktop's existing Linux account;
there is no separate Omaremote account/password database.

Identity details expose a selectable SHA-256 certificate fingerprint. Registered
**device revocation** requires confirmation. Advanced legacy pairing deliberately
requests a one-use five-minute code, clears it from the UI on expiry and offers
an explicit close action. Closing the window clears its in-memory code but does
not immediately invalidate the host's pairing window; use its close action.

Secure-reconnect setup is an explicit installer action; it can change the native
locker adapter. Review its effect and take the required backup/snapshot before
using it on a working system.

## CLI contract

Owner requests return JSON with `ok: true`:

```text
omaremote-host --owner-request status
omaremote-host --owner-request account-status
omaremote-host --owner-request session-status
omaremote-host --owner-request take-control --generation GENERATION --instance INSTANCE
omaremote-host --owner-request retry-recovery --generation GENERATION --instance INSTANCE
omaremote-host --owner-request pair
omaremote-host --owner-request close-pairing
omaremote-host --owner-request devices
omaremote-host --owner-request revoke --device-id ID
```

Instance/generation values must come from current validated session status, not
cached identifiers copied from another process. Invalid schemas, nonzero exits,
missing binaries and timeouts produce bounded UI errors; raw backend stderr is
not displayed. No remote endpoint can invoke these owner-only operations.

## Isolated validation

GTK3/PyGObject, pycairo and Broadway are needed for the fake-host UI fixture:

```bash
python3 tools/omaremote-owner.py --self-test
python3 tools/test-owner-ui.py --output-directory /tmp/omaremote-owner-review
python3 tools/test-owner-api.py --host linux-server/target/release/omaremote-host
python3 tools/test-owner-install.py
```

The UI test uses a private display/D-Bus and fake CLI, renders only synthetic
widgets and checks status, fenced controls, invalid/zero generations, pairing,
single-instance behavior and revocation. The API test uses a real Rust child host
with synthetic authentication. Installer tests use a disposable HOME and stub
service manager. These checks do not certify real PAM, physical input isolation
or every supported desktop/version.
