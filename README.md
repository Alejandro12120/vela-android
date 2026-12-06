# Vela for Android

Android client for [Vela](https://github.com/Alejandro12120/Vela), the SSH/SFTP client.

Status: phase 1 in progress ("connect and list"). Nothing is released yet.

Implemented: create, list and delete Android Keystore Ed25519 keys; view, copy and share their
OpenSSH public keys. Keys can require strong biometrics for every use. Biometric signing is part
of the upcoming connection step; non-biometric signing has an Android 13 instrumented test.

Phase 1 scope:

- Generate an Ed25519 key in the Android Keystore (never exportable) and share its OpenSSH public key.
- Save servers (name, host, port, user, key).
- Connect with post-quantum key exchange (`mlkem768x25519-sha256`) when the server supports it, with
  trust-on-first-use host key verification and a Post-quantum / Classical / Unknown indicator.
- Browse remote folders over SFTP, read-only.

## Architecture

- `app/`: Kotlin and Jetpack Compose UI, Material 3 Expressive components only.
- `vela-android-core/`: Rust crate exposed to Kotlin through UniFFI. The skeleton exports its
  version; an instrumented test checks it on Android 13.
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
network permissions and opens the Keys screen with a Material 3 Expressive theme that follows the
device's light/dark mode and dynamic colors. Private keys remain in the Keystore; only names and
biometric flags are stored in app-private SharedPreferences. App backup is disabled because
restoring metadata cannot restore a Keystore private key. The biometric permission is used to
check whether strong biometrics are enrolled before creating a protected key.

JVM unit tests cover OpenSSH encoding, strict SPKI validation and the RFC 8032 test-1 public key.
The API 33 emulator test signs in the Keystore, verifies solely from the exported OpenSSH line,
rejects a tampered message, checks that the private key is not exportable, and deletes the entry.
Because API 33 lacks an Ed25519 public-key factory in its platform providers, verification uses
an explicit Bouncy Castle provider instance in the instrumented test only. The app has no Bouncy
Castle dependency and the test does not register a provider globally.

The two [Material Symbols](https://github.com/google/material-design-icons) vector drawables are
licensed under [Apache-2.0](third_party/material-symbols/LICENSE).

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
