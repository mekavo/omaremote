# Omaremote

Omaremote lets you control an existing Omarchy / Hyprland workstation from
a native Android app over a trusted LAN or VPN. It shares the physical
desktop, including its screen and input, with anyone at the workstation.

**Installable preview** for x86-64 Omarchy workstations and Android phones.

## What you can do

- View your desktop with WebRTC video, pinch to zoom, and pointer follow.
- Use touch, trackpad gestures, keyboard input, and Omarchy shortcuts.
- Save hosts and encrypted credentials on Android.
- Manage paired devices and sessions in the GTK host window.

## Screenshots

![Omarchy theme picker showing Gruvbox with the Omaremote shortcut dock below](assets/screenshots/omarchy-theme-picker.jpg)

![Live Omarchy desktop with the Omaremote shortcut dock below](assets/screenshots/omarchy-remote-desktop.jpg)

## Install and connect

Open [GitHub Releases](https://github.com/mekavo/omaremote/releases) and use the
Android APK and Omarchy installer from the same release.

### Omarchy workstation

Download `omaremote-host-install-x86_64.sh`. In a terminal on your unlocked
Omarchy desktop, open the download folder and run:

```sh
bash omaremote-host-install-x86_64.sh
```

Follow the prompts. The installer installs missing dependencies, sets up input
and native lock integration, and prints the host address when the service is
listening. Open **Omaremote Host** to see that address and its certificate
fingerprint.

To verify the download before running it, also download the matching `.sha256`
file and run `sha256sum -c omaremote-host-install-x86_64.sh.sha256`.

### Android phone

Download `omaremote-android.apk` on your phone and open it. If Android asks,
allow the browser or file manager to install the APK. Open **Omaremote**, enter
the host address, compare the certificate fingerprint with the one shown on
your workstation, and sign in with your Linux username and password.

See the [Linux host guide](linux-server/README.md) for firewall, VPN, uninstall,
and source-build instructions. For Android development, see the
[Android build guide](android-client/README.md).

Read the [security model](SECURITY.md) before enabling access. Direct exposure
to the public internet is outside this preview's support scope.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for build and test commands.
The optional [Omarchy bar plugin](docs/OMARCHY-PLUGIN.md) adds local host
status and controls.

## License

Omaremote is licensed under [AGPL-3.0-or-later](LICENSE).
See [third-party notices](THIRD_PARTY_NOTICES.md) for dependency attribution.
