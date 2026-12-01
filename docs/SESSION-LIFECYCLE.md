# Session liveness and locking

Source now permits one active streaming generation. Opening a replacement
stream invalidates the older generation. The device credential owning that
stream must send authenticated POST `/session/heartbeat` messages; Android
queues these every three seconds while its client session generation is live.
Other devices cannot extend that lease. Input, clipboard, and explicit close
require the active owner and return 409 for inactive/stale controllers.

Stream writes and standalone screenshot/input requests do not refresh liveness.
After more than 15 seconds without an accepted heartbeat, the watchdog closes
the generation and requests the desktop's supported screen locker. It checks
every 200 ms.
Explicit disconnect invalidates the stream before applying the exit policy.
Android's **Settings → Lock on exit** is enabled by default. Turning it off
is negotiated as `lock_on_disconnect:false` on an authenticated `/media/start`
when the host advertises `disconnect_lock_policy`. The host acknowledges the
policy and saves it in the exact-session recovery marker before exposing the
lease. It applies to deliberate exit, worker/client failure, heartbeat loss and
host process recovery. The host stops media, releases held input, and validates
the desktop identity even when locking is disabled. Failed cleanup retains
recovery intent and denies new remote control without silently enabling locking.
The machine's own idle/suspend rules remain independent.

An omitted policy defaults to locking; invalid values are rejected. Old markers
without the field retain that default. Malformed policies block recovery and
remain retained. A current owner may explicitly override the close policy with
`{"lock":true|false}`; stale or different-device leases cannot change it.
Private-console control always requires locking and does not advertise opt-out.
Older hosts support only the acknowledged explicit-close preference, so network
failure opt-out requires the compatible host and Android20 candidate together.
An invalidated stream checks its generation before and after capture so it
cannot continue renewing liveness after close.

Lock failures remain pending and retry at watchdog ticks. A new stream is
blocked while lock recovery is pending. Command acceptance alone never clears
the pending flag: compositor-confirmed native Omarchy secure status, or the
generic logind LockedHint fallback, must confirm the lock.

The local recovery correction checks native compositor `secure` status before
requesting another lock. A display-restore retry therefore preserves an
already-secure locker; it does not send another lock request merely because
the display journal is still pending. If security confirmation disappears,
the next recovery still requests and confirms locking. Advisory `requested`,
`pending`, or `locked` flags do not satisfy secure-lock confirmation.
Recovery intent remains durable until display restoration also succeeds.

After the2026-11-12 connection/display regression, the installed host was
explicitly stopped at the user's request (`MainPID=0`, no media workers).
The correction is local only; no automatic restart, unlock, journal deletion,
or security bypass is authorized as part of diagnosis. The launcher icon was
subsequently confirmed correct by the user. Actual adaptive-display recovery
and a fresh Fold connection remain unverified; this is not release acceptance.

Unit tests advance injected timestamps without sleeping or locking the laptop.
They cover ownership, heartbeat renewal, expiry, stale generations, closed
heartbeat rejection, and pending lock acknowledgement. Real network loss,
capture failure, lock confirmation, host process death, suspend/resume, and
compositor restart remain integration gates.

## Process-death recovery

Local Android 0.4.10-dev acceptance `1e_46moy` kills the actual app process
after live video and confirms isolated-host watchdog locking in 14.643 seconds.
Relaunch preserves/decrypts the same version-2 credential vault and pinned host,
then Connect restores live video and working controls using saved credentials.
This is an emulator with synthetic PAM/native lock services, not evidence of
actual Fold crash recovery. Reproduction is in
the automated checks in [Contributing](../CONTRIBUTING.md).

Before exposing a production stream, the host requires exactly one active,
local Wayland user session owned by its UID. It persists an owner-only
`active-session` marker containing the login session ID, UID, monotonic login
timestamp, and kernel boot ID. Locking revalidates that identity rather than
guessing the caller's session from a persistent systemd user service.

The installer now adds `ExecStopPost=... --recover-lock`. Startup also recovers
a pending marker before listening. A process-held file lock prevents a second
host or recovery command from racing a live host. Successful OS lock requests
require Omarchy's `WlSessionLock.secure` status within a three-second polling
window (`omarchy-shell lock lock`, followed by `lock status`). Desktops without
the native shell use `loginctl lock-session` and `LockedHint=yes` instead, before
removing and syncing the marker; failed or mismatched requests retain it and fail
closed. An idle stop with no marker issues no lock request. The service hook
is best effort during shutdown. Modern Omarchy does not listen for logind's
lock request; using that alone caused pending recovery and failed reconnection.
Active close/watchdog operations reject an absent marker instead of reporting a
successful lock; only idle startup/exit recovery treats absence as a no-op.
Loginctl queries use coreutils `timeout` (two seconds plus a one-second kill
grace), and existing markers must be owner-only regular files. The state
directory must be user-owned and not writable by other users. Parent directory
symlink/ownership validation and bounded capture/input helpers are implemented;
see the [Linux host guide](../linux-server/README.md#resource-limits).

Installer source now copies the executable atomically into
`~/.local/lib/omaremote/omaremote-host`, quotes systemd arguments, and restarts
the unit after enabling it. Recovery no longer depends on keeping a checkout
build directory. Uninstall stops on service failure and retains recovery files.
Before upgrading an older deployment without markers, disconnect its clients
and secure the local desktop; the new guard cannot reconstruct old active
sessions. Verify visible lock and reconnect behavior after upgrading.

If a login session disappeared, was reused, or the machine rebooted with a
pending marker, recovery deliberately refuses to lock a replacement session.
After confirming the old session is gone and the local desktop is secure, the
owner must archive/remove the stale marker from the configured state directory
before restarting. Never clear it merely to suppress an unexplained lock error.
The user service includes the recovery exit hook.

## Isolated host integration evidence

`HostSessionIntegrationTest` launches the real Rust TLS executable with
temporary registry/identity and a child-only PATH containing copies of
`tools/system-fixture.py`. The fixture substitutes grim, hyprctl, ydotool,
wl-copy/paste, and loginctl. No test may use these credentials/tools against
the running personal desktop.

The first executed test passed in about 18 seconds with zero skips. It verified
active-session input, transformed mouse coordinates/click command, split Ctrl+C
key arguments, text injection delivery, Unicode clipboard round-trip, deliberate
first-lock failure followed by watchdog retry, stream EOF after close, rejection
of post-close actions, and watchdog lock delivery when a still-open stream sent
no heartbeats. This validates command delivery to substitutes, not real OS
lock confirmation, real input compatibility, or Android gesture behavior.
The follow-up full suite also passed revocation during an active stream: the
owner CLI removed the device, the next heartbeat returned 401, and the existing
stream reached EOF. All 17 Android/JVM tests passed with zero skips, including
both real-host TLS integration tests. No real desktop tools were invoked.

The expanded integration test passed forced host termination, recovery refusal
while a host owns its process lock, refusal when a session ID's login timestamp
changes, successful exact-session recovery, marker removal, and an idle recovery
that issues no extra lock request. All 17 JVM tests passed (zero skips), and all
20 Rust tests passed after missing-marker and filesystem-safety regressions were
added. A further integration pass rejected a successful lock request with
`LockedHint=no`, retaining the marker until confirmed recovery succeeded.
These are isolated protocol/recovery results; real logind,
Hyprland locking, service stop/crash ordering, and sleep/reboot remain unverified.

## Reconnecting to a locked session

The requirement includes disconnecting/locking and then reconnecting to the same
logged-in desktop. A lock screen is distinct from a display-manager login.
This complete loop is still unverified; successful recovery-marker tests do not
establish it. Do not bypass Hyprlock, clear its lock state, or weaken permissions
to manufacture a passing reconnect test. A deliberate test must establish what
the phone can see after locking, whether authorized keyboard input reaches the
lock screen, and whether the session can be resumed securely.

Read-only research references for the installed Hyprland 0.56.2 are the upstream
[screenshare frame code](https://github.com/hyprwm/Hyprland/blob/v0.56.2/src/managers/screenshare/ScreenshareFrame.cpp)
and [virtual keyboard implementation](https://github.com/hyprwm/Hyprland/blob/v0.56.2/src/protocols/VirtualKeyboard.cpp).
They identify the relevant capture/input paths; source inspection alone does
not prove actual Hyprlock rendering or authentication behavior on this laptop.
Any typed authentication data must stay out of logs, argv and clipboard changes;
the stdin text-helper patch addresses the argv exposure in source.

## Held mouse buttons

Protocol-2 pointer packets include a complete three-button mask. The host keeps
it under the session control mutex, preserves transitions, and releases held
buttons before a replacement stream starts. Input failure attempts release;
uncertain release state prevents a replacement from skipping cleanup.

For an exact persisted active-session identity, recovery attempts bounded
release of all supported virtual mouse buttons before requesting logind lock.
A release failure still permits the lock attempt and confirmation check, but
retains the marker for retry. Idle recovery with no marker injects no input.
The updated isolated integration test passed replacement cleanup, mouse/wheel
command delivery, release failure with a successful lock attempt, retained
marker, retry, and idle no-op. Actual daemon failure and visible OS lock remain
runtime acceptance gates.


## Closing during an adaptive replacement

A pending replacement has two separate identities: the retired media peer and
its previous host lease, plus the new candidate awaiting acknowledgement.
Input/frame callbacks from the retired generation are invalidated immediately.
The Android owner retains the previous target only for closing and teardown;
it does not expose that identity through the new generation's input binding.

If the user leaves while negotiation is pending, closing uses the last known
lease rather than reporting immediate success because the candidate has not
received a new one. A candidate lease arriving while closing is rejected and
explicitly closed by the existing late-response cleanup. The retiring target
and peer are cleared on accepted replacement or stop. The host's normal lock
and liveness deadlines are unchanged.

A409 response to `/session/close` is not a lock acknowledgement. It can mean
a newer session owns the desktop. Android now reports that close as failure
and displays the existing unconfirmed-disconnect message. It never retries an
ambiguous control action automatically or uses an old lease to close a newer
one. A successful explicit close still requires a2xx host acknowledgement.


## Cancelling before the first lease arrives

A pending initial request cannot be treated as disconnected merely because the
client has no session ID yet. `PendingSessionClose` coordinates cancellation
with completion of that request. The UI remains “Disconnecting…” while a late
valid lease is closed through authenticated transport. Only an acknowledged
close, or cancellation before any start request was sent, confirms completion.
A sent request with a missing/malformed response or failed close remains
unconfirmed. It never authorizes closing an unknown or newer session.

The callback is delivered once, including completion-before-cancellation and
concurrent cancellation/completion. Its UI wait has a20second deadline. On expiry
the app reports unconfirmed cleanup; a later response still follows best-effort
lease cleanup but cannot overwrite that result with success. Old callbacks are
fenced by the connection generation. Late cleanup carries the user's shared
lock preference; experimental private mode retains its forced-lock limitation.
The deadline bounds the UI wait, not server recovery or every underlying socket
operation under a malicious trickling peer.

Actual emulator tests cover an initial2.5second delayed configure with Back
before the lease arrives, rejection of premature success, restoration/native
protection and prevention of a late session reopening. This is intentionally
not a rendered-video test: a cancelled negotiation may finish before any encoder
telemetry exists. Normal private/shared tests separately retain real video,
cursor, orientation and rendering requirements.
