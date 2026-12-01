# Input and shortcuts

The Android session keeps the host at its native resolution. Pinch zoom is
always available; pointer following pans the zoomed view locally.

## Mouse speed

Settings → Trackpad and Session controls → Mouse expose the same speed control.
Choose 25–300% in 5% increments, use Slow/Normal/Fast, or reset to 100%.
The slider applies and saves when released; the next gesture uses the new speed
without reconnecting. Preferences survive application restart. Existing speed
presets migrate to the same multiplier when no custom speed has been saved.

Speed affects relative trackpad movement and its optional momentum. Fractional
movement accumulates instead of dropping slow input. Direct-touch coordinates,
physical mouse absolute positioning, clicks, scrolling, and pinch gestures retain
their existing behavior. No host pointer or compositor settings are changed.

## Bottom shortcut dock

The bottom dock is the single session-controls entry point. Its gear opens
the existing controls panel; the side handle has been removed. When shortcuts
are collapsed, only a small centered handle remains at the bottom. Tap its
72×48dp touch area to restore the dock, then use the gear for controls. This
works while connecting or reconnecting as well as during live video.

Enable Show shortcut dock in session controls. Its visibility is remembered;
existing floating-tray visibility preferences migrate automatically. The dock
uses two rows in portrait and one in wide, landscape, or short keyboard
layouts. Buttons divide the available width evenly with 4dp gaps; rows scroll
when minimum touch-target widths would otherwise be lost. The collapsed dock has no button row or full-width background. It overlays the view without changing host geometry.

The dock contains Menu, Terminal, Browser, Layout, Theme, Close and Clipboard icons plus numbered
desktop buttons 1–10. Navigation and Tools groups in Controls contain the
remaining application, focus, and launcher shortcuts. Full screen, Full width,
Float, Split, and next/previous desktop actions have been removed.
All definitions live in `ShortcutCatalog.kt`; the panel essentials provide access
when the dock is collapsed without maintaining a second set of bindings.
Layout sends Super+L (cycle workspace layout), not next workspace. Theme sends
Super+Ctrl+Shift+Space (the alternate stock theme binding). Theme does not request the Android keyboard. Menu, Apps, and Keybindings open the Android keyboard after successful
shortcut delivery. Custom host bindings can differ from stock Omarchy bindings.

A pinned keyboard button opens/closes the Android keyboard without sending a
host shortcut. Hide collapses the dock; session controls can restore it. Controls
that deliver remote input are disabled while the current input channel is not
ready. All existing generation-fenced input delivery remains in use.

## Custom shortcuts

The star button in the bottom dock opens Custom shortcuts directly. Pick a
saved shortcut to send it and close the picker, or add/edit entries there.
The global app Settings page and the session’s star button offer Custom shortcuts → Add custom shortcut.
Enter a name and key combination such as `Super + Ctrl + T`. Save it, then tap
its named button during a connection. Edit changes the name/chord or deletes it.
Up to 12 shortcuts are saved on this phone and survive app restart. They use the
host's current bindings; they do not create new Hyprland bindings or run commands.

Modifiers are Super (or Meta/Win), Ctrl, Alt, and Shift. Use one letter, digit,
F1–F12, arrow/navigation key, or named key such as Enter, Space, Escape, Delete,
and Backspace. Punctuation uses the host key names, e.g. `Ctrl + Slash`.
Unsupported combinations and duplicate custom names/chords are rejected.
Custom shortcut buttons never request the phone keyboard; use the manual button.
Theme also leaves the phone keyboard hidden. Menu, Apps, and Keybindings retain
keyboard-after-acknowledgement behavior.

Browser in the dock uses the authenticated `open-browser` host action. A compatible
host requests a new default-browser window with `--new-window`, without adding a
URL or switching to an existing window. Chromium/Firefox-family defaults are
supported; custom wrappers need explicit support. Normal compositor placement
uses the workspace active when the new window maps, subject to user window rules.
It does not inject a keybinding or open
the Android keyboard. Older hosts show an update-required message; the app does
not fall back to a chord that could create an empty tab. Custom shortcuts and
physical Super + Shift + Enter retain their normal host-defined behavior.

### Session settings layout

The bottom dock holds frequent desktop shortcuts, keyboard/custom-shortcut access and a separate Clipboard action. The gear opens input preferences and connection diagnostics without ending the session. Back or Close returns to the desktop; Disconnect remains at the bottom. The star groups custom shortcuts and additional Navigation/Tools commands. Clipboard opens separate Text & clipboard tools, including editing keys; there is no clipboard tab inside Settings. The header’s Help & gestures icon opens the guide. Gestures are always available without an enable toggle.

Browser launch subprocesses detach all three standard streams before starting.
Waiting for captured browser output can block the session after the launcher
exits because browser descendants retain the output pipes. Host regression
coverage keeps a browser-like descendant alive and verifies prompt acknowledgement.


### Trackpad tap-and-hold dragging

On hosts with cursor tracking, tap once, then touch again nearby within the
platform double-tap interval. Move the second touch to start dragging, or hold
it stationary until the long-press deadline to press and hold the left button.
Lift to release. Two quick taps remain a normal double-click. Cancellation,
extra fingers after a hold starts, mode/session changes and disconnect release
the held button; dragging never starts pointer momentum. Two-/three-finger
scroll, pinch, right-click and keyboard gestures retain their existing behavior.
Direct touch and physical mouse input are unchanged. Legacy hosts without a
tracked cursor keep their existing trackpad gestures.


### Move the focused window

The window-and-arrow button at the start of the dock's workspace row opens
Move window. Choose workspace 1–10 to send the move command and close the
picker. Follow window starts enabled each time; disable it to stay where you
are. Omarchy receives Super+Shift+number when following, or
Super+Shift+Alt+number when moving silently (0 selects slot10). Omarchy's own
bindings resolve monitor-specific workspace slots. Custom bindings may differ.
The picker sends no command on Cancel, Back or recreation, does not open the
keyboard, and closes if the session/binding changes. No host update is needed.

### Session tools organization

Open **Text & clipboard** from the dock to paste into the focused desktop app.
Use **Paste** for an ordinary text field or **Paste in terminal** for a terminal
that uses Ctrl+Shift+V. The panel closes after the workstation confirms the
clipboard copy so you can see the paste. **Copy from desktop** transfers text
in the opposite direction. **More text actions** offers **Type text** and
**Copy text to desktop** for apps that require a different workflow.

The star opens Shortcuts, combining custom entries and additional built-in
Navigation/Tools commands. Session settings contains input preferences, dock
visibility, help and connection diagnostics.

A fresh, never-initialized custom list contains Keybindings (Super+K). Existing
saved lists—including deliberately empty lists—are preserved. The default is
editable/removable and is never silently reinserted after deletion.

Three-finger swipe left sends Super+Tab (next desktop); right sends
Super+Shift+Tab (previous desktop). These use Omarchy's monitor-aware defaults.
The swipe commits once after lift, requires consistent horizontal movement from
all three fingers, and ignores vertical or canceled gestures. Three-finger tap
still toggles the keyboard; two-finger scroll/pinch behavior is unchanged.


### Typography

Android bundles JetBrains Mono v2.304 Regular/Medium/SemiBold/Bold and applies
it to all Material typography roles. The OFL notice is included in APK assets;
upstream URLs and asset hashes are in third_party/jetbrains-mono/provenance.json.
Dock labels are measured with the active font/scale to avoid fixed-width clipping.
The host uses the installed Omarchy JetBrainsMono Nerd Font family with
Noto Sans Mono/monospace fallbacks. This changes only application styling.


### Session preferences and dock icons — Android51
The gear groups Mouse, Controls, Video quality and expandable connection details.
Pointer momentum is available alongside speed and is saved immediately, using
the same preference as app Settings. Quality selection is saved for the next
connection; it never interrupts the current stream or resizes the host.
Familiar dock actions use shared outline icons with long-press labels and
accessibility descriptions. Workspace numbers and named custom shortcuts remain
text. Disconnect keeps its explicit text label. All dock targets remain at least
48dp and overflow scrolls horizontally. No extra remote commands were introduced.


### Background exit
When Omaremote becomes fully hidden, it disconnects to save battery and releases
the remote session. It respects Lock on exit; returning does not automatically
reconnect. A confirmed exit displays **Disconnected in background** on the server
card. Tap Connect to start another session. No background service or battery
optimization exemption is required for this policy.

Expected stream termination during requested disconnect is informational, rather
than a stream failure. Actual active-session faults and unconfirmed cleanup still
produce their existing warnings/recovery paths. Configuration-change exceptions
remain unchanged. This does not resolve the separate retry-budget or intermittent
post-recovery direct-touch findings in the stability report.
