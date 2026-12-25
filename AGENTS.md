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
| Rust (host) | `cargo update --workspace` + `git diff --exit-code -- Cargo.lock`, `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test -p vela-android-core --locked`. |
| Android | `cargo install cargo-ndk --version 4.1.2 --locked`; `gradle lint testDebugUnitTest assembleDebug`. Gradle runs the native build and UniFFI generation described below. JVM tests also cover terminal extra-key mappings/modifiers/FN rows, viewport metrics, zoom bounds, sparse UTF-8 frame merges, silent/nonzero shell-exit notice policy, reconnect decisions on resume and before a transfer, permission drafts/octal/symbolic forms and chmod result notices, retryable transfer retention/eviction/same-server reconnect/grant-lease handover, terminal tab lifecycle, selection and clipboard routing with fakes from `app/src/sharedTest`. Verify both ABI libraries in the APK and upload `vela-android-debug-apk`. |
| Instrumented | Same native tool setup, then `gradle connectedDebugAndroidTest` on API 33 and 34 `google_apis` / `x86_64` emulators. Tests check the Rust crate version, non-exportable Keystore Ed25519 signing and the UniFFI signer self-test, verify with the exported OpenSSH public key, reject a tampered message, and delete the key. API 34 also parses/imports a test-only OpenSSH Ed25519 fixture, checks its public line and Rust signature interoperability; API 33 refuses import. Terminal Compose tests cover extra-key labels/callbacks, FN swapping, CTRL/ALT checked and announced state, keyboard toggling and Files/Terminal NavigationBar selection on both APIs. Terminal rendering tests capture the actual hardware-accelerated TerminalSurface through PixelCopy in dynamic light/dark schemes, checking populated rows followed by hidden/blank rows, selected cells, a font change without new output and that the surface never paints over the bar above it. Terminal tests also cover RTL arrow callbacks, shell-close navigation with missing/zero/nonzero status, and retaining Terminal on transport/open failure, tab switching/adding/closing/paste, the selection bar, and long-press/drag selection with hardware clipboard shortcuts. The Keys FAB test covers both menu callbacks, expanded/collapsed accessibility state and closing on selection on API 34, and direct generation on API 33. Server tests cover private-store round trip/update/delete (including password-auth servers and legacy v1 entries), the Compose host-trust dialog's fingerprint and accept/reject answers, the Compose password prompt dialog's submit/retry/cancel answers, folder-delete confirmation wording and confirm/cancel callbacks, and the permissions dialog's bit/octal sync, special bits, folder-only scopes, running/stopping state, Apply/Cancel callbacks and fit at double font size. Transfer tests cover leave-session choices, the saving row's accessible cancel/phase/byte labels, failed/cancelled transfer retry/dismiss states and accessible labels, upload conflict metadata/actions/apply-to-all and non-dismissal on Back, and the browser FAB menu's callbacks, accessible state, closing on selection and Back. |
| SSH integration | Official `rust:1.99.1-slim-trixie` container pinned by digest; install Debian `openssh-server`, log its version and require ML-KEM. `cargo test -p vela-android-core --locked -- --ignored --test-threads=1` runs thirty-eight isolated loopback sshd cases: PQ, classical, changed key, rejected key, password host-key ordering/cancel/retry failures, listing, mkdir, rename without overwriting an existing name, file delete with fresh folder-consent enforcement, recursive tree delete with protected root/home and nested-link safety, directory-symlink unlink preserving its target, file/file-link download, nested/empty folder download, staging byte-limit failure, large-download cancellation, selected folder-link download with reported nested-link skips; file upload with mode/mtime, merged nested/empty folder upload, upload conflicts (Overwrite, Skip, Rename, Cancel), apply-to-all across duplicate selected names, large-upload cancellation with no remote partial/temporary files, cancelling/dropping a pending conflict unblocking the queue, and retrying an upload with leftovers to clean stale `.vela-part` files and flag truncated overwrites; terminal shell command/input echo, resize via stty, independent terminals alongside SFTP, alternate-screen enter/leave, terminal-only close preserving the connection, remote exit status after EOF, and opening in an initial directory; move within the server; chmod of a file and of every folder scope without changing symlink targets, and recursive chmod cancellation. |

Cargo and Gradle caches are enabled. The exact command lines live in `.github/workflows/`; keep
this table in step with them. The workflow also supports manual dispatch. `Cargo.lock` is committed and
every build and test uses `--locked`. The Rust job first runs `cargo update --workspace` and fails
if `Cargo.lock` changes, uploading the regenerated file as the `cargo-lock` artifact. After a
manifest change, download that artifact from the failed run and commit it.

Gradle's typed `Exec` tasks declare their inputs and output directories. `buildRustJniLibs` runs
`cargo ndk -t arm64-v8a -t x86_64 --platform 33 -o <app/build/rustJniLibs> build --locked -p vela-android-core`.
`generateUniffiBindings` runs
`cargo run --locked -p uniffi-bindgen -- generate --library <app/build/rustJniLibs/arm64-v8a/libvela_android_core.so> --language kotlin --out-dir <app/build/generated/uniffi> --no-format`.
AGP's Variant API registers these outputs as generated JNI libraries and Kotlin sources. Nothing is
generated in `src/`. The same debug Rust library is used for all Android build types in this skeleton.

The API 33/34 instrumented jobs also call Rust's `self_test_signer` through `KeystoreSigner`, proving
raw Ed25519 signature interoperability without exporting the private key. Biometric signing uses
the platform `BiometricPrompt.CryptoObject(Signature)`; CI cannot exercise it because the emulator
has no enrolled strong biometrics. The SSH integration container runs as root so sshd can drop
privileges to a dedicated, password-disabled test account; `StrictModes no` applies only to its
temporary fixture configuration. Debian trixie supplies OpenSSH 10.0p1 (package version is logged
on every run); the runner's default OpenSSH is not used for these tests.

### Gradle without a wrapper

The repository has no Gradle wrapper, because generating one requires running Gradle locally. CI
installs a fixed Gradle version with `gradle/actions/setup-gradle` (the version is pinned in the
workflow) and runs `gradle` directly. To change the Gradle version, edit it in the workflow and keep
it compatible with the Android Gradle Plugin in `gradle/libs.versions.toml`.

## Versions

- Choose versions from official release notes or current documentation (Context7), never from
  memory, and pin them exactly: `=x.y.z` in Cargo, exact versions in `gradle/libs.versions.toml`.
- Pin every GitHub Action by commit SHA, with the tag in a comment.
- Rust toolchain 1.99.1, edition 2024, the same as Vela (`rust-toolchain.toml`).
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
- Color: dynamic color (Android 12 and later). With `minSdk` 33 it is always available, so there is
  no static fallback scheme. No app theme picker.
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
- Import accepts only pasted, unencrypted OpenSSH Ed25519 keys on Android 14+. Rust parses and
  validates the seed/public pair before Kotlin imports it into the Keystore and wipes the seed.
  Private text is never saved in a Bundle or persisted by the app. Imported keys never use `KeyInfo`.
- Password servers ask for a password only after TOFU host-key verification succeeds, support both
  SSH `password` and single-prompt `keyboard-interactive` authentication, never save passwords to
  disk or a Bundle, and clear password buffers immediately after each attempt.
