# Android dependency notices — preparation only

This source companion records 84 Maven coordinates, including BOM and
constraint modules, and 57 inspected AAR or JAR files. Review the exact
dependency graph and native binaries again before distributing a build.

- [Runtime modules](runtime-modules.json) identify the exact resolved coordinates.
- [POM declarations](pom-declarations.json) preserve their declared licenses and
  POM hashes; the Guava declaration is inherited from its parent POM.
- [Artifact inspection](artifact-inspection.json) records cached artifact hashes
  and notice entries found in the coordinate-equivalent audited baseline.
- [Apache2.0](APACHE-2.0.txt), [WebRTC notices](WEBRTC-NOTICES.txt),
  [WebRTC provenance](WEBRTC-SOURCE.txt) and [font OFL](JETBRAINS-MONO-OFL.txt)
  are byte-for-byte copies of the application's packaged source assets.
- Omaremote's own license is the root [AGPL3 license](../../../../LICENSE).

This index does not certify completeness of upstream copyright/NOTICE texts,
codec/patent permissions, source obligations or binary redistribution. Native
WebRTC contains components beyond the Maven wrapper. Those checks and owner
approval remain release gates; preserve upstream texts without editing them.

Before a later binary release, resolve the runtime graph again, inspect the exact
artifacts and their notices, update this index and verify packaged asset hashes.
A dependency/source change requires another review. The prepared installer does
not grant permission to redistribute unrelated system toolchain binaries.

The audited preview’s four WebRTC native libraries byte-matched the public
[v150.7871.04 release AAR](https://github.com/webrtc-sdk/android/releases/tag/v150.7871.04)
at wrapper commit `1d6a68a74162d3f218f9681d49c6b5eef8f02800`. The
downloaded `libwebrtc.aar` matched the release asset SHA-256
`f15e6bf94c1cbb9d6defaa95f04d1ae16b84e897f584032781091022d8366e30`.
The notice at that tag has the same SHA-256 as the bundled notice.
The wrapper's artifact workflow imports the native build from a separate
repository. The matching [upstream build tag](https://github.com/webrtc-sdk/webrtc-build/releases/tag/m150.7871.04)
pins [WebRTC source commit `a545de45259b47dfac5f3635863e47cb601f1bb2`](https://github.com/webrtc-sdk/webrtc-build/blob/717ec1dc5a94389d691e09cccaf3d7b3364fb4b7/build/VERSION).
Its [CI run](https://github.com/webrtc-sdk/webrtc-build/actions/runs/39894397638)
published Android archive `12477894989` with SHA-256
`4890990088d09d7a3f5178763b4a2f0827690d6f5ed46bda68daedacec24f1d2`.
The [wrapper import job](https://github.com/webrtc-sdk/android/actions/runs/39913434661/job/120281448260)
succeeded. GitHub's unauthenticated API exposed both job records but denied
access to the archive bytes and the import log. The exact archive-to-wrapper
link and corresponding third-party source inventory still need verification.
The pinned source's [DEPS file](https://raw.githubusercontent.com/webrtc-sdk/webrtc/a545de45259b47dfac5f3635863e47cb601f1bb2/DEPS)
identifies the checkout inputs, including Chromium's third-party tree at
`7c92732938de0ef7e28f5da231994723f938f407` and the WebRTC build support
tree at `d2fe8a958bfecec159f7a478ba487e41dd635a13`. The inventory of
components linked into the Android binary still depends on the build targets.

Recheck [Android page-size compatibility](https://developer.android.com/guide/practices/page-sizes)
and the packaged notice assets for the exact APK before distribution.
