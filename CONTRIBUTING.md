# Contributing

Keep changes focused and describe the user-visible behavior and tests run.
Use synthetic profiles and isolated fixtures for testing and screenshots.

## Host

You need Rust, a C linker, and PAM development headers. See the
[Linux host guide](linux-server/README.md) for runtime prerequisites.

```sh
cargo fmt --manifest-path linux-server/Cargo.toml -- --check
cargo test --locked --manifest-path linux-server/Cargo.toml
cargo clippy --locked --manifest-path linux-server/Cargo.toml --all-targets -- -D warnings
cargo build --locked --release --manifest-path linux-server/Cargo.toml
python3 tools/test-startup-tickets.py
```

The startup fixture uses a disposable host and a synthetic media worker.
Ownership tests require a filesystem with accurate UID and permissions.

## Android

Use JDK 17 and Android SDK 36 with build-tools 35.0.0. The repository includes
the Gradle wrapper.

```sh
OMAREMOTE_TEST_HOST="$PWD/linux-server/target/release/omaremote-host" \
  ./android-client/gradlew -p android-client :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

The host-backed JVM checks can skip when the host executable is unavailable.
Report those skips. Install instrumentation only on a device set aside for
testing.

## Security and licensing

Keep passwords, signing keys, device grants, backups, and personal desktop
captures out of patches and issues. Preserve authorization, recovery, and
session ownership checks. Contributions follow the repository's
[AGPL-3.0-or-later license](LICENSE), with existing third-party notices intact.
