# Desktop startup and reboot recovery

## Implemented correction

The generated host unit now starts through `omaremote-session.py` for both
ExecStart and ExecStopPost. Before the host opens its listener, the launcher:

1. Waits up to30 seconds for the user manager's graphical variables.
2. Requires exactly one active, local Wayland user login owned by the host UID.
3. Matches that login to the manager's session ID and the compositor process's
   session ID. The manager's compositor signature/display must exactly match
   a live `hyprctl instances -j` entry; the newest display is never guessed.
4. Checks the private runtime directory and display socket owner, then verifies
   its actual Unix peer PID/UID against the selected compositor.
5. Validates Omarchy's canonical installation paths and adds its helper bin
   directory to PATH. Packaged command symlinks are supported when their
   resolved paths and ancestors are trusted.
6. Imports only the four graphical variables, preserving the service's
   existing configuration. It never imports an unrelated manager credential.

Unavailable, stale or ambiguous context prevents listener startup with a safe
reason category. Existing systemd Restart=on-failure retries. Recovery uses a
shorter five-second context wait; with no durable lock marker, the Rust no-op
recovery runs directly rather than waiting for a closed desktop. No native
lock/PAM, TLS, registration, media or Android security control is disabled.
Compositor replacement while an already-running host retains an old environment
still requires lifecycle work; this guard fixes initial startup/restart context.

## Readiness check

Run this in a terminal on the workstation:

```sh
python3 tools/omaremote-session.py --check
```

The check verifies graphical context without starting the host or changing
the desktop. If it reports a stale or unavailable session, verify that the
local Hyprland session is running and has imported its environment into the
systemd user manager. Host recovery must keep any unresolved lock marker.
