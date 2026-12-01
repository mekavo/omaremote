# Omaremote Android client

Native Kotlin/Compose Material3 client for phones and tablets, including folding
devices. Current source is development preview **0.4.77-preview-dev / build 83**.

The app includes saved hosts and credential profiles, favorites/group search,
compact/expanded navigation, light/dark themes, encrypted `.orb` backups,
a continuous remote desktop surface, pinch zoom, pointer-follow and Omarchy
shortcut controls. Connection feedback includes reduced-motion support.
Credentials are encrypted with Android Keystore; host identity is pinned.

Use debug APKs for development testing. The public binary release is pending.

## Arrow keys

Tap the four-arrow icon in the dock's navigation row to replace desktop shortcuts
with Left, Up, Down, Right and Return (Enter) keys. Tap the desktop icon to switch back. The
arrows send ordinary unmodified key presses to the focused remote application;
they do not switch workspaces or open/dismiss Android's keyboard. Each tap sends
one key press. While typing, a pending word is committed before the arrow moves
the caret. The dock still collapses to its bottom handle; short/landscape
layouts use the existing horizontally scrollable single row.

## Video quality

New installations default to **Automatic**. Remote, VPN, cellular, hostname-only
and uncertain connections use Save data. A positively identified direct IPv4
Wi-Fi/Ethernet LAN may use Balanced. If video fails, an existing automatic retry
uses Save data. Quality changes occur at stream startup; a healthy session is
never restarted merely to change its quality. This is not live bitrate or
congestion control, and it does not guarantee a loss-free connection.

Balanced, Text clarity and Save data remain manual choices. Existing saved
choices are preserved on update. Preferences apply on the next connection;
Connection details shows the host-confirmed profile, or Host default when the
host cannot acknowledge a profile. Video-loss/decoding messages use available
numeric evidence and remain generic when evidence is missing.

## Build

Use JDK17 and the SDK/build tools configured in `app/build.gradle.kts`. The
repository wrapper selects Gradle8.13 and verifies its distribution SHA256; no
system Gradle installation is needed. First use downloads the pinned distribution.
The wrapper JAR was checked against Gradle's official published checksum.
From the repository root:

```bash
./android-client/gradlew -p android-client :app:assembleDebug :app:lintDebug
OMAREMOTE_TEST_HOST="$PWD/linux-server/target/release/omaremote-host" \
  ./android-client/gradlew -p android-client :app:testDebugUnitTest
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Unit tests cover geometry,
input queue behavior, encrypted archives, and pinned identity. Real-host tests
require a built Rust executable and otherwise explicitly skip; their substituted
desktop tools do not verify real Hyprland input or lock surfaces.

## Connect

Add a server name and LAN/Tailscale address. The application always uses port
47991; users do not need to enter a port. Use the existing Linux username and
password for the account running the laptop desktop. On Android edit the saved
server, enter that login, press **Save**, then connect.
There is no separate Omaremote account to create.
Home cards show the saved computer name without its address. Open **Edit host**
to review or change the stored LAN/VPN address; hiding it does not change the
connection or host-identity checks.
Existing pinned identities are preserved. New profiles inspect the public
certificate without sending credentials, then require explicit trust before
signing in over pinned TLS; identity details are available for comparison. Plain HTTP, redirects,
and changed identities are rejected. No pairing code is needed for this flow.

Connections use a pinned identity and separate credential reference. Secrets
are encrypted using Android Keystore; encrypted backups include secrets under
the chosen password. Removing a server or local credential does not revoke
device access on the host. Revoke devices in the laptop owner window or CLI.
Linux usernames and passwords are saved as reusable encrypted credential profiles.
They can be edited or removed in Credentials. Successful sign-in also stores an
independent revocable device credential per host. Authentication rejection ends immediately; initial
stream failures stop after three attempts with an actionable error.

In a session, tap the bottom handle to expand the shortcut dock. The gear opens
Session controls for mouse preferences, video quality, connection details and
disconnect. Keyboard, clipboard and window/workspace actions stay in the dock.
The desktop starts fitted with its aspect ratio preserved. Pinch to zoom and pan;
pinch inward to return to the full desktop. Scaling buttons are removed.
Tap with three fingers to toggle the remote keyboard. Drag two fingers
vertically to scroll. In Trackpad mode, drag one finger to move the pointer,
tap to left-click, and tap with two fingers or hold and release one finger to
right-click. Double-tap and hold one finger to left-drag, or two fingers to
right-drag. In Direct touch mode, tap the mapped point to click and drag directly
to select text or move an item. Hold and release without dragging to right-click.
The mouse-mode icon stays visible beside the collapsed dock handle (cursor for
Trackpad, pointing finger for Direct touch). Tap it to
switch modes; a brief reminder appears on connection and mode changes. See
[gesture reference](../docs/INPUT-GESTURES.md). The session drawer has a Touch gestures
guide and a Show keyboard button.

In **Settings → Trackpad**, choose **Slow**, **Normal**, or **Fast** for
relative pointer motion. **Pointer momentum** is off by default. When enabled,
a quick flick adds a short glide that stops on the next touch.

Emulator checks cover hardware-mouse and keyboard injection. Physical device,
posture, keyboard-provider, network recovery and input/lock acceptance remain
separate release checks.

See the [backup format](../docs/BACKUP-FORMAT.md) and [security model](../SECURITY.md).

## Shared desktop and local zoom

Automatic host resizing is retired, including saved device-matching preferences.
Pinch to magnify and pan the video locally. Trackpad and hardware mouse motion
follow the zoomed view; capable hosts also report physical laptop cursor motion.
Phone rotation and folding keep the same desktop media session. Local and remote
input share the laptop cursor. See behavior and limitations.

The session controls include **Windows → Cycle workspace layout (Super + L)**.
This sends the stock Omarchy layout-cycle shortcut; custom host bindings can
change its behavior. It changes the workspace layout and may enable a bottom dock.

Buttons use a consistent softly rounded rectangle shape, including server Connect actions,
filter/input-mode/group/speed chips, video quality choices and touch controls.
Session scaling is gesture-only; the old Fit/Fill/zoom/reset buttons are removed.

Enable **Show shortcut dock** in session controls for the bottom shortcut dock.
Tap its handle to expand it; Hide removes it and the same switch restores it.
Menu sends Super+Space and opens the Android keyboard after delivery is confirmed.
Close sends Super+W. The desktop row scrolls horizontally through desktops1–10
using stock Super+1…0 bindings. Custom host keybindings can change these actions.
Pinch-to-zoom remains always available directly on the desktop; no zoom switch or
tray zoom controls are required.

## Input controls

See [Input and shortcuts](../docs/INPUT-AND-SHORTCUTS.md) for the bottom dock,
keyboard control, and saved 25–300% trackpad sensitivity. These controls change
client input only; they do not alter the host resolution or pointer settings.

## Brief app switches

An established desktop session stays connected for up to **15 seconds** after
Omaremote goes into the background. Returning before the deadline retains the
session and zoom position. Input stops and held mouse buttons are released when
you leave. After the deadline, Omaremote disconnects and applies the selected
lock-on-exit preference. Explicit Disconnect remains immediate; incomplete
sign-in/connection attempts are cancelled when leaving the app.

The laptop can remain unlocked during this grace period. Video and heartbeats
continue, so background retention uses battery and network data. Android process
termination, device sleep, or network loss may still end the connection sooner;
no foreground service, wake lock, or battery exemption is installed. A delayed
timer cannot extend the grace period when returning after device sleep.
