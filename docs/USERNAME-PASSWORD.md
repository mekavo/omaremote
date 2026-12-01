# Linux account sign-in

Version0.4 changes Android to reusable, editable Linux username/password
profiles stored encrypted on the phone. See [getting started](../README.md#getting-started).
The older0.3 workflow below is historical where it differs: no copied
fingerprint/pairing code is required; only an ordinary first-use trust
confirmation. Android passwords are now encrypted at rest rather than discarded.

Version 0.3.1 replaces 0.3.0's separate app account with the existing Linux
desktop account. No password setup or pairing code is required in Omaremote.

On Android, edit the saved laptop connection, enter the Linux username and
password used on the laptop, press **Sign in**, then **Save connection** and
connect. The laptop owner window displays the allowed Linux username and local
authentication service readiness. New profiles require fingerprint comparison
and explicit trust before the password is sent. Existing pinned identities and
saved connections are preserved.

## Authentication boundary

The host permits only the UID running the current desktop, resolved through
the system account database. Signing in as another Linux user cannot grant
access to this desktop. Linux PAM's existing `system-remote-login` policy checks
authentication and account validity, including applicable expiry and lockout
rules. No PAM session is opened, Linux password changed, or display-manager
login performed. Multi-factor PAM conversations are not implemented; unsupported
additional password prompts fail closed.
PAM remote origin and TTY are marked `omaremote`; forwarding actual client IP
for source-IP-specific PAM access rules is not implemented in this prototype.

The network host keeps `NoNewPrivileges=yes`. A separate same-user
`omaremote-auth.service` exposes only an owner-checked private Unix socket under
the host state directory (`auth/` mode 0700, socket mode 0600). That broker allows
PAM's existing privileged `unix_chkpwd` system helper to operate, using
`NoNewPrivileges=no` for this unit only. It never runs the network listener as
root or grants direct shadow-file access. Both services disable core dumps.
No system PAM configuration is changed by the installer.

Passwords travel over pinned TLS and private local IPC, remain in memory, and
are never put in process arguments or stored in an Omaremote password database.
The discarded 0.3.0 app-account file, if present, is ignored and retained for
rollback. Successful sign-in issues the existing independent device credential;
Android stores it using its Keystore-backed library. Revoking that device on
the laptop removes future access. Changing a Linux password does not revoke
previously issued device tokens; revoke them explicitly in the owner window.

Login attempts are bounded to five per minute in memory, in addition to PAM's
system lockout policy. Restarting a service resets its in-memory budget.
Authentication rejection stops immediately; transport/stream setup stops after
three failed attempts. A broker outage returns an actionable service error.

## Verification and recovery

Isolated PAM tests use a temporary policy with permit/deny modules, never the
real account's password or failure tally. TLS integration tests use a disposable
synthetic auth socket for successful and rejected wire requests, token issuance,
revocation and throttling. Verify sign-in, unlocking, and reconnect separately
on a physical Android device and the intended desktop.

The installer installs/restarts both user services. Troubleshooting begins with
`systemctl --user status omaremote-host.service omaremote-auth.service` and
`omaremote-host --owner-request account-status` from the installed binary.
Never put a Linux password into a shell command or send it in chat.

Rollback restores the saved binary, GUI and both unit definitions with services
stopped, preserving the TLS identity and device registry. If rolling back to a
version before the broker existed, remove/disable only the newly added auth
unit after restoring the prior network-host unit. See [security status](../SECURITY.md) for broader acceptance gates.
