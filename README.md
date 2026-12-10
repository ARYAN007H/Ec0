# ec0 (Pure Rust Experiment — PR #41)

Full **Pure Rust** port of the **Android ↔ Linux Continuity** ecosystem (`ec0`), preserving all security, protocol, invisible OS integration, and UI capabilities while benchmarking native Rust performance against the Kotlin & Compose Multiplatform baseline (PR #40).

## Workspace Crates

| Crate / Path | Role |
|---|---|
| `crates/ec0-crypto` | Pure-Rust NIST FIPS 203 **ML-KEM-768 + X25519** hybrid handshake, **Ed25519** pinning & 16-digit Safety Numbers, **ChaCha20-Poly1305** AEAD + HKDF-SHA256 key ratcheting, single-use biometric unlock verifier |
| `crates/ec0-protocol` | Wire envelopes, Universal Clipboard 20-item shelf, sensitive scrubber, 60s 2FA OTP sniffer, VFS path guard, Android `QuickShareRouter`, proximity RSSI Kalman estimator, LocalSend v2 & KDE Connect DTOs, QR matrix |
| `crates/ec0-engine` | Tokio async encrypted TCP control & bulk transfer plane, loopback WebDAV server (`~/Ec0-Phone`), Unix Domain Socket single-instance IPC, invisible Linux OS integration (`.desktop` Dock Actions, `--tray` Autostart, Nemo/Dolphin menus, `ec0://` handler) |
| `crates/ec0-ui` | Shared Pure-Rust Monochrome Studio UI (`egui`) for Linux Desktop & Android |
| `crates/ec0-desktop` | Native Linux binary (`ec0`) + headless daemon (`--daemon`, `--tray`, single-instance IPC) |
| `crates/ec0-android` | Native Rust Android library (`libec0_android.so`) with `android_main` (`NativeActivity` + `eframe`) and JNI bridge |
| `crates/ec0-bench` | Deterministic performance & memory benchmark suite |
| `android-shell/` | Ultra-thin APK shell (Manifest + <220 LOC pure-Java OS hook shims calling `libec0_android.so`, zero Kotlin/Compose runtime) |

## Build & Test

```bash
# Run all unit & async tests
cargo test --workspace

# Run native release benchmarks
cargo run --release -p ec0-bench

# Build native stripped Linux release binary
cargo build --release -p ec0-desktop

# Cross-compile Android arm64-v8a library & release APK
cargo ndk -t arm64-v8a -p 28 -o android-shell/app/src/main/jniLibs build --release -p ec0-android
cd android-shell && gradle :app:assembleRelease
```
