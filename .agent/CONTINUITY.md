[PLANS]
- 2026-12-06T18:33Z [USER] Phase 1 "connect and list" in order, each step leaving CI green: (1) Vela PR making vela-core build for Android (`desktop` default feature, transport-independent `Session` constructor, Android check job); (2) bootstrap commit on main; (3) skeleton and CI: Rust workspace, Android project, UniFFI round trip, M3 Expressive theme, debug APK artifact; (4) Keystore Ed25519 keys with an instrumented test; (5) russh connection, TOFU, PQ indicator, SSH integration tests; (6) server list and read-only SFTP browser. Out of scope: terminal, transfers, remote rename/delete, password auth, SSH agent, ProxyJump, key import, foreground service, MCP, iOS, Play Store, release signing, theme picker.

[DECISIONS]
- 2026-12-06T18:33Z [USER] Repository is `Alejandro12120/vela-android` (the brief's `vela-mobile` does not exist); the Rust crate is `vela-android-core`.
- 2026-12-06T18:33Z [USER] Kotlin + Jetpack Compose UI with Material 3 Expressive only; UniFFI bridge; russh with ML-KEM and Keystore-only key auth; vela-core as a git dependency pinned to a commit, never copied. minSdk 33. Rust 1.98.1, edition 2024. GPL-3.0-or-later because it depends on vela-core.
- 2026-12-06T18:33Z [USER] No local builds; GitHub Actions is the only build and test environment. Orchestrated by Claude Opus 5.5 with Codex gpt-6.1-sol (high) coding delegates.
- 2026-12-06T18:33Z [ASSUMPTION] Gradle runs without a wrapper through `gradle/actions/setup-gradle` with a pinned version, because generating a wrapper needs a local Gradle run. Simplest option; revisit if the owner wants Android Studio builds.
- 2026-12-06T18:33Z [CODE] vela-core's `config::Server` stores `auth: Auth::{Agent{identity_pub, agent_socket}, Password}`, which does not fit a Keystore key alias, so the app keeps its own minimal server model (name, host, port, user, key alias). `vela_core::kex::is_post_quantum` and `KexInfo` are public and are reused for the indicator.

[PROGRESS]
- 2026-12-06T18:33Z [TOOL] Bootstrap commit on main: README, LICENSE (GPL-3.0 text copied from Vela), .gitignore, AGENTS.md, this file.

[DISCOVERIES]
- 2026-12-06T18:40Z [TOOL] Ed25519 in the Android Keystore on API 33, from official sources: `KeyPairGenerator.getInstance("EC", "AndroidKeyStore")` with `KeyGenParameterSpec.Builder(alias, PURPOSE_SIGN or PURPOSE_VERIFY).setAlgorithmParameterSpec(ECGenParameterSpec("ed25519"))`. AOSP android13-release `AndroidKeyStoreKeyPairGeneratorSpi` maps "ed25519" to KeyMint `EcCurve.CURVE_25519` and rejects `NamedParameterSpec` initialization, key-agreement purposes and StrongBox. `Signature` "Ed25519" and `NamedParameterSpec.ED25519` are API 33+ (developer.android.com reference). `KeyProperties` has no Ed25519 constant. The third-party claim that "Ed25519" as an algorithm name needs API 35 does not matter: the EC generator path works on 33.
- 2026-12-06T18:30Z [TOOL] russh 0.66.1 puts `mlkem768x25519-sha256` first in `Preferred::DEFAULT` behind the default `kex-mlkem` feature (pure Rust); `Handler::kex_done` exposes the negotiated kex. No `sntrup761x25519-sha512`, so OpenSSH 9.0–9.8 servers negotiate classical kex from Android.
- 2026-12-06T18:33Z [CODE] openssh-sftp-client's `Sftp::new` accepts any `AsyncRead`/`AsyncWrite` (Vela `crates/vela-core/src/sftp.rs`, `rename_v3`), so SFTP can run over a russh `sftp` subsystem channel.
- 2026-12-06T18:33Z [TOOL] OpenSSH on `ubuntu-latest` runners lacks ML-KEM; the post-quantum integration test needs OpenSSH 9.9 or later in a container (for example `debian:trixie`).

[OUTCOMES]
