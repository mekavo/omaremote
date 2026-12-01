# Device authorization (local source migration)

Version 0.3.1 authenticates the existing Linux account through `POST /login`.
See [setup and security details](USERNAME-PASSWORD.md). Android uses this flow
instead of codes; legacy `/register` remains available for compatibility.
Both issue the same independent revocable device credentials over pinned TLS.

New registrations receive independent random bearer credentials over pinned TLS.
The host persists only SHA-256 credential digests with a device ID and display
name in `devices.json`, mode 0600. Registry mutations use an exclusive file lock,
temporary owner-only files, fsync, and atomic rename. Corrupt/unreadable registry
data denies authorization. Source requires Rust 1.89 or later for file locking.

Host-owner commands:

```bash
cargo run --manifest-path linux-server/Cargo.toml -- --list-devices
cargo run --manifest-path linux-server/Cargo.toml -- --revoke-device DEVICE_ID
```

These commands read the configured host state directory and do not start a
network listener. `OMAREMOTE_STATE_DIR` overrides the state directory for isolated
tests. Revocation is seen on subsequent requests and before the next captured
stream frame, because authorization reloads the atomic registry snapshot.
It cannot cancel a command already executing. Other devices remain authorized.

Android sends its model as the registration label. The new host owner window
lists device metadata and confirms individual revocation through a private
local socket; see HOST-OWNER-UI.md. Command-line owner administration remains
available. The API returns a device ID alongside the token;
Android currently stores the token in its credential profile.

Legacy shared host tokens no longer authorize production requests in the new
source; existing clients must register again when this migration is deployed.
The old root token file is retained for recovery compatibility but is not an
authorization fallback. Pairing has a one-use five-minute window at startup.
The host controls can rotate that window without restarting the service.

Tests cover independent registration, persistent hashed storage, reload,
individual revocation, corrupt-registry denial, and actual protocol rejection
after revocation. Stream revocation and OS lock behavior still need runtime
integration validation before this is production ready.

## Android pairing failures

The client distinguishes expired/rejected/already-used codes (HTTP 403), host
registration-storage failure (503), incompatible endpoints/protocol (404/405/426),
TLS identity failure and connection timeouts. Failure messages never echo a
server error body or raw exception text. TLS pin verification remains mandatory;
an error does not enable a fallback trust policy. A timeout can happen after
the host processed enrollment, so the client does not retry automatically and
asks for a fresh code. Owner controls can revoke any abandoned registration.

Successful enrollment is bounded to a 4 KiB UTF-8 JSON response and requires
both a 48-character lowercase hexadecimal token and device ID. Missing fields,
invalid types/lengths, malformed UTF-8 and oversized responses fail without
saving a credential. The platform JSON parser replaces substring extraction;
trailing response data is checked before using the fields. Synthetic fixtures
now include the device ID, matching production responses.
