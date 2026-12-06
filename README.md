# Vela for Android

Android client for [Vela](https://github.com/Alejandro12120/Vela), the SSH/SFTP client.

Status: phase 1 in progress ("connect and list"). Nothing is released yet.

Phase 1 scope:

- Generate an Ed25519 key in the Android Keystore (never exportable) and share its OpenSSH public key.
- Save servers (name, host, port, user, key).
- Connect with post-quantum key exchange (`mlkem768x25519-sha256`) when the server supports it, with
  trust-on-first-use host key verification and a Post-quantum / Classical / Unknown indicator.
- Browse remote folders over SFTP, read-only.

## Architecture

- `app/`: Kotlin and Jetpack Compose UI, Material 3 Expressive components only.
- `vela-android-core/`: Rust crate exposed to Kotlin through UniFFI. The skeleton exports its
  version; the app displays it and an instrumented test checks it on Android 13.
- `uniffi-bindgen/`: host-side binding generator, using the same UniFFI version as the core.

The planned connection layer uses [russh](https://github.com/Eugeny/russh), asks Kotlin to sign
with the Keystore key, and runs SFTP through `vela-core` from Vela, consumed as a git dependency
pinned to a commit.

Requires Android 13 (API 33) or later.

## Building

Builds and tests run only on GitHub Actions. Every pull request produces a debug APK as a workflow
artifact. See [AGENTS.md](AGENTS.md) for the jobs and their commands.

CI installs Gradle 9.9.3 directly; there is no Gradle wrapper. Gradle builds the Rust library for
`arm64-v8a` and `x86_64`, generates the Kotlin bindings, and packages both ABIs in the APK. All
generated sources and native libraries stay under `app/build/`. The current app requires no
network permissions and only shows the native core version with a Material 3 Expressive theme
that follows the device's light/dark mode and dynamic colors.

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
