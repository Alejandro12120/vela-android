# Vela for Android

Read [continuity](.agent/CONTINUITY.md) for the current scope, decisions and progress.

## Builds: GitHub Actions only

- Nobody compiles locally: no `cargo`, `rustc`, `rustup`, `gradle`, `./gradlew`, `uniffi-bindgen`,
  NDK tools or container builds. Reading, editing, `git` and `gh` are allowed.
- GitHub Actions is the only build and test environment. Push a branch, open a pull request and read
  the check results and logs.
- Because nothing is compiled before pushing, re-read every import, `cfg`, visibility and Gradle
  reference you touch, and keep warnings at zero: Clippy runs with `-D warnings`.

## Continuous integration

One workflow runs on pull requests and on `main`. Jobs and the commands they run:

| Job | Commands |
| --- | --- |
| Rust (host) | `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test -p vela-android-core --locked` |
| SSH integration | Rust tests against `sshd` from OpenSSH 9.9 or later in a container (the `ubuntu-latest` OpenSSH has no ML-KEM): `mlkem768x25519-sha256` gives Post-quantum, `curve25519-sha256` gives Classical, a changed host key is rejected, and a directory is listed. These tests sign with a software key used only for tests. |
| Android | `cargo-ndk` builds `vela-android-core` for `arm64-v8a` and `x86_64`; Gradle generates the UniFFI Kotlin bindings, then runs `lint`, unit tests and `assembleDebug`. The debug APK is uploaded as a workflow artifact. |
| Instrumented | Emulator on API 33: generate an Ed25519 key in the Android Keystore, sign, and verify the signature with the exported public key. |

Cargo and Gradle caches are enabled. The exact command lines live in `.github/workflows/`; keep
this table in step with them.

### Gradle without a wrapper

The repository has no Gradle wrapper, because generating one requires running Gradle locally. CI
installs a fixed Gradle version with `gradle/actions/setup-gradle` (the version is pinned in the
workflow) and runs `gradle` directly. To change the Gradle version, edit it in the workflow and keep
it compatible with the Android Gradle Plugin in `gradle/libs.versions.toml`.

## Versions

- Choose versions from official release notes or current documentation (Context7), never from
  memory, and pin them exactly: `=x.y.z` in Cargo, exact versions in `gradle/libs.versions.toml`.
- Pin every GitHub Action by commit SHA, with the tag in a comment.
- Rust toolchain 1.98.1, edition 2024, the same as Vela (`rust-toolchain.toml`).
- `minSdk` 33.
- `vela-core` comes from `https://github.com/Alejandro12120/Vela` as a git dependency pinned to a
  commit (`rev`). It is never copied into this repository.

## User interface

- Every visible control is a Material 3 Expressive component from `androidx.compose.material3`
  (stable 1.5.x or the current stable release): `MaterialExpressiveTheme`, `Scaffold`, top app bars,
  `ListItem`, buttons, FABs, dialogs, chips, `SearchBar`, progress indicators, `ButtonGroup`, and so
  on.
- Not allowed: Material 2, third-party UI libraries, and hand-drawn controls where a Material 3
  component exists. Compose Foundation layout primitives (`Column`, `Row`, `Box`, `LazyColumn`,
  `Spacer`, padding and insets) are allowed.
- Icons: Material Symbols.
- Color: dynamic color on Android 12 and later; `expressiveLightColorScheme()` and
  `darkColorScheme()` otherwise. No app theme picker.
- Before using a component, check that it is stable. An experimental component is used only when no
  stable alternative exists, and it is recorded in `.agent/CONTINUITY.md` with the reason.
- Review UI against the principles and foundations of the apple-design skill (accessibility, color,
  contrast, typography, layout, writing, dark mode). Apple's platform conventions do not apply; where
  they conflict with Material, Material wins.

## Working rules

- Follow the Karpathy guidelines: nothing outside the requested scope, the simplest solution,
  surgical changes, and verifiable success criteria. Ask when something is ambiguous instead of
  choosing silently.
- Work on branches in this checkout; no git worktrees. One agent works on the repository at a time.
- Commits and repository documentation are in English.
- Pull requests are merged only with the owner's explicit approval.
- Never commit secrets or print them.

## SSH security

- Host keys: trust on first use. The SHA-256 fingerprint is shown in a dialog before it is trusted.
- A changed host key is a hard error with no option to continue.
- `known_hosts` lives in the app's private storage.
- The private key never leaves the Android Keystore. Rust asks Kotlin for each signature through a
  UniFFI callback that implements russh's `Signer`.
