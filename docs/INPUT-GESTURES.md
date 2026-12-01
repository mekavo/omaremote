# Mouse gestures

Build61 follows Microsoft's Windows App Android gesture conventions where the
mouse-emulated Hyprland protocol supports them. It does not inject native Windows
touch events or create a private desktop.

| Action | Trackpad | Direct touch |
|---|---|---|
| Move pointer | Slide one finger, no button held | Touch targets content directly |
| Left click | Tap one finger | Tap at the target |
| Right click | Tap two fingers, or hold and release one | Hold and release one |
| Left drag | Double-tap and keep the second touch down while moving | Drag at the target |
| Right drag | Two-finger tap, then two-finger touch and drag | Not mapped |
| Scroll | Move two fingers vertically | Move two fingers vertically |
| Zoom | Pinch/spread locally | Pinch/spread locally |
| Keyboard | Tap three fingers | Tap three fingers |
| Workspace | Swipe three fingers left/right | Swipe three fingers left/right |

Lift or cancel to release a drag. Pinch takes precedence over two-finger drag
when the fingers spread. Tap cadence and movement thresholds follow Android's
configured gesture timings. Ordinary double-taps remain double-clicks.

Build62 shows the current mode as a compact icon beside the bottom handle and
in the expanded dock: a cursor for Trackpad and a pointing finger for Direct
touch. The48dp target keeps the existing accessible mode/action label. Tap to switch. The setting is saved per server and stays in
sync with Session controls. A brief nonblocking reminder appears on connection
and mode changes. Switching modes releases held buttons before changing input.

Direct touch can select text during an ordinary drag; this is expected mouse
emulation. Choose Trackpad for hovering without selecting. Omaremote retains its
three-finger Omarchy extensions.

Reference: https://learn.microsoft.com/en-us/windows-app/input-keyboard-mouse-touch-pen
