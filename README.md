# Omaremote

Omaremote lets you control an existing Omarchy / Hyprland workstation from
a native Android app over a trusted LAN or VPN. It shares the physical
desktop, including its screen and input, with anyone at the workstation.

**Development preview.** Build from source for testing. The first public
binary release is pending physical acceptance, clean-system testing, and
release signing.

## What you can do

- View your desktop with WebRTC video, pinch to zoom, and pointer follow.
- Use touch, trackpad gestures, keyboard input, and Omarchy shortcuts.
- Save hosts and encrypted credentials on Android.
- Manage paired devices and sessions in the GTK host window.

## Getting started

1. Check the prerequisites and install the host as your desktop user.
   Follow the [Linux host guide](linux-server/README.md).
2. Build a debug APK for your test device using the
   [Android guide](android-client/README.md).
3. Open **Omaremote Host** on the workstation. Add its LAN or VPN address
   in the Android app. Verify the host identity before signing in.

Read the [security model](SECURITY.md) before enabling access. Direct exposure
to the public internet is outside this preview's support scope.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for build and test commands.
The optional [Omarchy bar plugin](docs/OMARCHY-PLUGIN.md) adds local host
status and controls.

## License

Omaremote is licensed under [AGPL-3.0-or-later](LICENSE).
See [third-party notices](THIRD_PARTY_NOTICES.md) for dependency attribution.
