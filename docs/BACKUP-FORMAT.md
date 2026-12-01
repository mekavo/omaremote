# Encrypted Omaremote backups

New `.orb` exports use version 4. They contain saved servers and credential
profiles, including credential secrets, encrypted under the backup password.
The password cannot be recovered. Android storage remains separately protected
by the Keystore; backup passwords are used only for the archive operation.

Theme, mouse preferences and custom shortcuts stay on the device and need to be
reconfigured after an uninstall/reinstall. The archive covers the server and
credential library.

Local 0.4.10-dev uses credential-storage version 2: names, Linux usernames,
passwords/device grants and the credential kind/ID are authenticated together
inside a Keystore AES-GCM envelope. Readable older preferences are migrated
through the journaled library commit. This does not change `.orb` version 4.
Older installed clients cannot read the new local vault directly; use an
encrypted backup when planning a version rollback. See the
[security model](../SECURITY.md) for credential handling.

The envelope is `OMAREMOTE-BACKUP-4\n`, 16 random salt bytes, 12 random nonce
bytes, and AES-256-GCM ciphertext with a 128-bit authentication tag. The marker
is authenticated as additional data. PBKDF2-HMAC-SHA256 derives the encryption
key using 210,000 iterations. Every export generates a fresh salt and nonce.
These standard primitives are implemented with the platform crypto providers.

The decrypted payload uses big-endian counts and length-prefixed UTF-8 fields,
so embedded tabs/newlines cannot change record boundaries. Credentials precede
servers. Records preserve IDs, names, addresses, credential references,
favorites, groups, and host certificate fingerprints. Import rejects duplicate IDs, missing credential
references, malformed UTF-8, trailing payload, excessive fields/counts, and
authentication failures. Limits: 2 MiB archive, 1,000 servers/credentials each,
64 KiB per UTF-8 field. File input is bounded before decryption.

Version 4 adds the Linux username to each encrypted credential record and a
separate per-host device token. Passwords preserve whitespace and never become
Bearer tokens. Both passwords and device tokens remain inside the authenticated
ciphertext. Older clients reject version-4 archives instead of treating a Linux
password as an old device token. Version-3 archives preserve their existing
device credentials and identity pins; they never invent a saved Linux password.
Hosts may have an empty credential reference after an explicit credential
removal; nonempty dangling references remain invalid.

Version-2 archives remain importable without host pins; users must trust
those hosts again. Version-1 archives remain importable through the legacy reader with record
validation. That older delimiter format cannot recover fields already made
ambiguous by tabs/newlines. New exports always use version 4.

Restore previews the server/credential counts and asks before replacing local
records. Export snapshots the library and password before opening the file
picker. Crypto, storage-provider I/O and confirmed restore persistence run on
a single background worker retained across Activity recreation. Progress and
failure messages remain available in Settings. A cancelled read/export cannot
replace the library or report success; another transfer waits until the original
provider call actually returns. Some providers ignore cancellation, so cancelling
may take time. Failed/cancelled exports can leave a partial document to delete.

Library edits and new sessions are rejected from the start of a restore until
it finishes or is cancelled, preventing a pending restore from overwriting
intervening edits. Confirmation begins a non-cancellable library commit. A successful commit
updates the displayed library; failure keeps the preview available for retry or
cancel. If both persistence and rollback fail, the manager enters its explicit
storage-recovery state; a successful restore/reset can repair it. A non-secret
marker in private app storage is flushed before committing library changes and
removed only after successful commit or rollback. An interrupted write therefore
requires recovery on the next process launch. Android directory syncing and
actual failed preference commits remain part of the device validation gate.
Restore/reset cannot race an in-flight host registration. Passwords and decrypted previews are held only in memory, never Activity
saved state. Process death requires choosing the archive and entering its
password again.

Cancel before confirmation leaves saved records unchanged. File-picker,
provider cancellation and confirmation behavior still require runtime
validation; JVM archive and worker tests cover payload
round-trip, wrong password, modified/truncated ciphertext, randomized exports,
duplicate IDs, dangling references, size limits, cancelled reads, duplicate
operation rejection, late provider results, failure propagation and stale
completion suppression. These tests do not establish Android provider behavior.
