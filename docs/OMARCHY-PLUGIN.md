# Optional Omarchy shell plugin

Development preview, version 0.1.0. The plugin is built in the same repository
as the Linux host and Android client. It adds an **Omaremote** bar widget;
it does not replace either application or install the host service.

## What it offers

- A compact themed status icon; active connections use the bar's active color.
- A popup with host state, connected device, and actionable failure messages.
- Open the installed host app for settings, recovery and detailed diagnostics.
- Refresh status, or confirm disconnect for the displayed remote session.
- Recovery status without a misleading disconnect button during cleanup.

The popup uses the installed Omarchy `BarWidget`, `BarIconButton`, `PopupCard`
and `Button` components, including their theme and reduced-motion behavior.
It scrolls on short screens. Text is rendered as plain text. Buttons support
keyboard focus and names; Escape closes the focused panel. Actual compositor
focus, screen-reader behavior and physical keyboard navigation still need live
acceptance. The shade is cosmetic; the plugin does not add console isolation.

## Requirements and compatibility

Requires the Omarchy shell's schemaVersion 1 plugin API, Quickshell's
`Quickshell.Io`, `qs.Ui` and `qs.Commons`, plus `/usr/bin/python3` (stdlib only).
Older Waybar-only Omarchy installations do not support this shell plugin.
Updates to the shell API may require plugin updates.
Removing the plugin leaves the remote host running.

Install Omaremote separately using the [Linux host guide](../linux-server/README.md).
The host must expose its local `session-status` owner operation with
`generation_text` and `instance`, and fenced `take-control`.
Supported fixed lookup paths, in priority order:

| Component | User install | Future system package layout |
| --- | --- | --- |
| Host binary | `~/.local/lib/omaremote/omaremote-host` | `/usr/bin/omaremote-host` |
| Host GUI | `~/.local/lib/omaremote/omaremote-owner.py` | `/usr/lib/omaremote/omaremote-owner.py` |

Files and their ancestors must be regular/directories, owned by the current
user or root, without symlinks or group/world write access. Unsupported paths,
unsafe permissions, old hosts or stopped services fail safely. Use the host
app to diagnose/repair the host; the plugin does not restart services.

## Installation and removal

From a supported Omarchy desktop, the repository can be added as a preview
bar widget:

```sh
omarchy plugin add https://github.com/mekavo/omaremote.git --enable
```

The host service requires a separate install. The widget has not completed
validation on clean stock Omarchy installations.

To unload it (this leaves the remote host and any remote session running):

```bash
omarchy plugin disable omaremote.host
omarchy plugin remove omaremote.host
```

If the shell cannot respond, restore its backed-up configuration and remove
only the trial plugin directory before restarting the shell locally. Root
snapshot recovery remains available for the later live trial.

## Security and failure behavior

Omarchy plugins execute unsandboxed in the shell; enable only trusted code.
This plugin delegates to a fixed Python helper with argument arrays, never a
shell command or configurable executable. It reads no credentials, pairing
codes, device database or journal. The same-user Unix owner API authenticates
requests; the host remains the authority for cleanup and lock policy.

Generations remain decimal **strings** to avoid JavaScript rounding of uint64
values. Disconnect records the displayed instance/generation, re-reads status,
refuses changed or recovering sessions, then asks the host to disconnect that
same pair. The host checks it again under its session lock. A stale panel
cannot target a replacement session. The confirmation explains that the host's
lock-on-exit policy still applies. Failed writes are never retried automatically.

Helper output, process duration and device names are bounded. Unknown/malformed
status disables disconnect and directs users to diagnostics. Raw subprocess
errors and stderr are not shown. No continuous animation or video work runs in
the shell, and the remote session survives plugin unload/reload.

## Acceptance status

Validate live install, uninstall, host launch, disconnect and reconnect
on the Omarchy version you intend to support.
