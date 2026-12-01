# Third-party dependencies and notices

Omaremote's own source is AGPL-3.0-or-later. Dependency code and tools keep their
upstream licenses; this file does not relicense them or certify a complete binary
redistribution review.

The Android candidate also packages the project AGPL text as
`assets/licenses/OMAREMOTE-AGPL-3.0.txt`, with source guidance and the Apache2.0
text reproduced from AndroidX artifacts. These additions do not close the
complete redistribution review.

## Dependency sources

- Rust dependencies and exact resolved versions: `linux-server/Cargo.toml` and
  `linux-server/Cargo.lock`. Collect their license/notice texts for each shipped
  binary; include transitive and platform-specific components.
- Android dependencies: `android-client/app/build.gradle.kts` and
  `android-client/build.gradle.kts`, including AndroidX/Compose, Kotlin and the
  pinned WebRTC SDK. Resolve the release graph when preparing artifacts.
- Bundled Android WebRTC notice text and source/hash provenance:
  [WEBRTC.md](android-client/app/src/main/assets/licenses/WEBRTC.md) and
  [SOURCE.txt](android-client/app/src/main/assets/licenses/SOURCE.txt).
  Preserve these assets when packaging the APK.
- System tools such as Hyprland, GTK, GStreamer, Quickshell, wf-recorder,
  wl-clipboard, wtype and ydotool are separate upstream projects. If a release
  bundles or copies their binaries, supply the applicable upstream notices and
  corresponding-source obligations as well.

The installer prefers the system wf-recorder and can copy it into the per-user
installation. Do not publish a prebuilt recorder/toolchain bundle without
reviewing its exact build, licenses and source availability.

## Before binary publication

Generate a dependency/license inventory from the exact release build, preserve
all required copyright/license/NOTICE files, verify native WebRTC and codec
components, and document the corresponding source. This audit remains an open
release gate; existing notice assets are not evidence that every dependency's
obligations have been reviewed.

The top-level [LICENSE](LICENSE) is the GNU AGPL version3 text obtained from
SPDX's `license-list-data` entry `AGPL-3.0-or-later`, matching the project's
pre-existing package declaration.

## Prepared early-preview collections

The [Android notice index](release/early-preview/notices/android/README.md) records
resolved Maven coordinates, POM declarations, cached artifact
inspection, exact native APK entries and copies of its packaged license texts. The [host notice index](release/early-preview/notices/host/README.md)
collects the selected host dependency texts. Both are preparation evidence;
complete native/codec/source-obligation review and publication approval remain open.
