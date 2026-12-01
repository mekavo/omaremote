# Omaremote

Omaremote lets you control an existing Omarchy / Hyprland workstation from
a native Android app over a trusted LAN or VPN. It shares the physical
desktop, including its screen and input, with anyone at the workstation.

**Development preview.** The first public binary release is pending
clean-system testing and release signing.

## What you can do

- View your desktop with WebRTC video, pinch to zoom, and pointer follow.
- Use touch, trackpad gestures, keyboard input, and Omarchy shortcuts.
- Save hosts and encrypted credentials on Android.
- Manage paired devices and sessions in the GTK host window.

## Install on Omarchy

When the binary preview is available, open [GitHub Releases](https://github.com/mekavo/omaremote/releases)
and download `omaremote-host-install-x86_64.sh` and its `.sha256` file from
the same release. In an unlocked Hyprland terminal, open the download folder
and run:

```sh
sha256sum -c omaremote-host-install-x86_64.sh.sha256 && bash omaremote-host-install-x86_64.sh
```

Follow the prompts. The installer installs missing dependencies, sets up input
and native lock integration, and prints the host address when the service is
listening. In the matching Android app, enter that address, verify the host
identity, and sign in with your Linux username and password.

See the [Linux host guide](linux-server/README.md) for firewall, VPN, and
source-build instructions. To test before binaries are available, build the
host from source and follow the [Android build guide](android-client/README.md).

Read the [security model](SECURITY.md) before enabling access. Direct exposure
to the public internet is outside this preview's support scope.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for build and test commands.
The optional [Omarchy bar plugin](docs/OMARCHY-PLUGIN.md) adds local host
status and controls.

## License

Omaremote is licensed under [AGPL-3.0-or-later](LICENSE).
See [third-party notices](THIRD_PARTY_NOTICES.md) for dependency attribution.
