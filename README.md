# Vela for Android

Android client for [Vela](https://github.com/Alejandro12120/Vela), the SSH/SFTP client.

Status: phase 1 in progress ("connect and list"). Nothing is released yet.

Implemented: create, list and delete Android Keystore Ed25519 keys; view, copy and share their
OpenSSH public keys. Keys can require strong biometrics for every use. The connection core supports
Keystore-backed SSH authentication, trust-on-first-use host verification, a live key-exchange
security indicator, and read-only SFTP home-directory/listing operations. Connection screens and
saved servers are the next step. Biometric signing needs device verification; CI exercises
non-biometric signing through both Kotlin and Rust on Android 13.

Phase 1 scope:

- Generate an Ed25519 key in the Android Keystore (never exportable) and share its OpenSSH public key.
- Save servers (name, host, port, user, key).
- Connect with post-quantum key exchange (`mlkem768x25519-sha256`) when the server supports it, with
  trust-on-first-use host key verification and a Post-quantum / Classical / Unknown indicator.
- Browse remote folders over SFTP, read-only.

## Architecture

- `app/`: Kotlin and Jetpack Compose UI, Material 3 Expressive components only.
- `vela-android-core/`: Rust SSH/SFTP core exposed through asynchronous UniFFI APIs.
- `uniffi-bindgen/`: host-side binding generator, using the same UniFFI version as the core.

The connection layer uses [russh](https://github.com/warp-tech/russh), asks Kotlin to sign
with the Keystore key, and runs SFTP through `vela-core` from Vela, consumed as a git dependency
pinned to a commit. russh uses the `ring` backend and pure-Rust ML-KEM, with AWS-LC disabled.

`connect` takes a target, a `KeySigner` and a `HostKeyPrompt`. Callers supply an app-private
`known_hosts_path` (for example `File(context.filesDir, "known_hosts").absolutePath`) and display
the host, port, algorithm and SHA-256 fingerprint before accepting an unknown host. A changed
key fails immediately and never offers a trust prompt. The file uses OpenSSH host lines, or
`[host]:port` for nonstandard ports; existing hashed host entries are recognized. It is app-owned,
not an imported system known-hosts file or a certificate-authority store.
Errors are typed; Kotlin exposes each error payload's Rust `message` as `detail` to avoid
colliding with `Exception.message` in UniFFI-generated code.

Create the Kotlin bridge with `KeystoreSigner.create(keys, id, activityProvider)` from a coroutine.
Its public-key callback uses a cached public line; Keystore operations run on `Dispatchers.IO`.
For biometric keys, pass a provider returning the current foreground Activity. A fresh initialized
`Signature` is authorized by the system prompt for each signing operation; it never leaves Kotlin.
Without an Activity provider a biometric key fails closed. Strong-biometric enrollment and signing
must be checked on a device because CI has no enrolled biometrics.

Directory entries follow `vela-core::Entry::is_directory`, including symlinks whose targets are
directories. Listings put folders first, then case-insensitive names with a deterministic tie break.
Remote non-UTF-8 names use Unicode replacement characters at the UniFFI string boundary.
Call `disconnect` when finished; it closes SFTP before SSH and may be called repeatedly.

Host unit tests cover host-file persistence, fingerprints, security classification and sorting.
Five ignored integration tests run only in the SSH CI job against Debian trixie's OpenSSH 10,
including forced ML-KEM and classical exchanges and host-key rejection/change behavior.

Requires Android 13 (API 33) or later.

## Building

Builds and tests run only on GitHub Actions. Every pull request produces a debug APK as a workflow
artifact. See [AGENTS.md](AGENTS.md) for the jobs and their commands.

CI installs Gradle 9.9.3 directly; there is no Gradle wrapper. Gradle builds the Rust library for
`arm64-v8a` and `x86_64`, generates the Kotlin bindings, and packages both ABIs in the APK. All
generated sources and native libraries stay under `app/build/`. The app requests Internet access
for SSH and opens the Keys screen with a Material 3 Expressive theme that follows the
device's light/dark mode and dynamic colors. Private keys remain in the Keystore; only names and
biometric flags are stored in app-private SharedPreferences. App backup is disabled because
restoring metadata cannot restore a Keystore private key. The biometric permission is used to
check enrollment before creating a protected key and to authorize each use of that key.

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
