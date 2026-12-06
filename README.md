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
- `vela-android-core/`: Rust crate exposed to Kotlin through UniFFI. It opens the SSH connection
  with [russh](https://github.com/Eugeny/russh), asks Kotlin to sign with the Keystore key, and
  runs SFTP through `vela-core` from Vela, consumed as a git dependency pinned to a commit.

Requires Android 13 (API 33) or later.

## Building

Builds and tests run only on GitHub Actions. Every pull request produces a debug APK as a workflow
artifact. See [AGENTS.md](AGENTS.md) for the jobs and their commands.

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
