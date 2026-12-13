# ec0

Open-source **Android ↔ Linux** Continuity suite built with **Kotlin Multiplatform**, **Compose Multiplatform**, and a **Rust cryptographic core** — local-first over LAN/USB with an optional self-hostable blind ciphertext relay for off-LAN connections.

## Architecture

```text
+----------------------------------+          Hybrid PQ Session          +----------------------------------+
|     Linux Desktop (Compose)      |   ML-KEM-768 + X25519 + Ed25519     |     Android Companion (API 28+)  |
|  desktop/  +  ui/  +  ec0d       |<========= ChaCha20-Poly1305 =======>|  android-app/  +  ui/            |
+----------------+-----------------+   Direct LAN / USB-C / Blind Relay  +----------------+-----------------+
                 |                                                                        |
                 +-----------------------------+    +-------------------------------------+
                                               v    v
                         +-------------------------------------------------+
                         |   core/ (Kotlin Multiplatform Protocol Engine)  |
                         |   JNI NativeAccelerator -> rust-core/           |
                         |   libcrux-ml-kem · chacha20poly1305 · ws-64 ·VFS|
                         +-------------------------------------------------+
                                               |
                                  (optional off-LAN transport)
                                               v
                         +-------------------------------------------------+
                         |   rust-core/crates/ec0-relay (Blind Relay)      |
                         |   Stateless ciphertext router · zero plaintext  |
                         +-------------------------------------------------+
```

## Capabilities

- **Post-Quantum Encrypted Transport**: Hybrid **NIST FIPS 203 ML-KEM-768** (Cryspen `libcrux-ml-kem =0.0.12`, formally verified) + **X25519** key exchange, **Ed25519** mutual peer pinning, **ChaCha20-Poly1305** AEAD framing with 30-minute forward-secret ratcheting, fail-closed 0-RTT resumption, 16-digit Safety Numbers, and one-click peer revocation.
- **Rust Hyper-Core via JNI**: Hot-path cryptography and protocol framing — ML-KEM-768, cached-cipher fused ChaCha20-Poly1305 sessions (`CachedAeadSession` with `Drop` zeroization), 64-bit word-wide WebSocket masked framing, SHA-256, HKDF-SHA256, Identity Safety Numbers, VFS path confinement, Handoff URL normalization, and zero-regex OTP scanning — run in `libec0_core.so` (`x86_64` Linux, `arm64-v8a` and `x86_64` Android) with a pure-Kotlin fallback.
- **Universal Clipboard & 2FA OTP**: Cross-device text and image clipboard sync with a 20-item encrypted shelf, **30-second** sensitive-entry auto-scrubbing, undo toast, and a **60-second** 2FA OTP prompt with Copy & Auto-Type.
- **Extended Sidecar, Screen Mirroring & Opposite-Edge Universal Control**: Use your Android device as a real extended secondary display (`Extend Display`), interactive screen mirroring (Zero-ADB embedded stream or `scrcpy` H.264 / H.265 / AV1), single-app virtual displays, and natural opposite-edge Universal Control (laptop right edge → phone left edge, and vice versa).
- **Continuity Camera, Capture & Audio**: Phone camera exposed as a Linux webcam (`v4l2loopback`) with PipeWire virtual microphone, remote photo / document scan / sketch capture, instant screenshot previews, and two-way audio routing.
- **Notifications, Calls, SMS & Handoff**: Notification mirroring with inline reply, incoming/active call HUD, SMS thread sync, Focus/DND sync, browser tab & media timestamp handoff, and loopback WebDAV phone drive mounting (`~/Ec0-Phone`).
- **Off-LAN Blind Relay & Direct Transfers**: Resumable SHA-256 verified file transfers with `sessionId32`-bound HKDF bulk stream keys over LAN, USB-C `adb forward`, Wi-Fi Direct, or a self-hosted `ec0-relay` server that forwards only opaque ciphertext.
- **Simple Mode + Power Mode & Rust AI Agent (MCP) Server**: Clean, jargon-free Everyday UI by default with one-key (`Ctrl+Shift+P`) Power Mode unlocking crypto inspection, codec tuning, Blind Relay, and **`ec0-mcp`** — a static Rust Model Context Protocol server exposing 30 tools over an authenticated `127.0.0.1` bridge with 3-tier permissions (`Read-Only`, `Standard`, `Full Control`).

## Repository Layout

| Path | Description |
|---|---|
| `rust-core/` | Rust workspace: `ec0-crypto` (`libcrux-ml-kem`, AEAD, SHA-256), `ec0-protocol`, `ec0-engine`, `ec0-ffi` (JNI `libec0_core.so`), `ec0-daemon`, `ec0-relay`, and `ec0-mcp` (Rust MCP server) |
| `core/` | Shared Kotlin Multiplatform engine, protocols, transport, and JVM/Linux services |
| `ui/` | Shared Compose Multiplatform UI components, themes, and Simple/Power Mode panels |
| `desktop/` | Linux Desktop app, headless daemon (`ec0d`), local AI Agent IPC bridge, `.deb` and `.rpm` packaging |
| `android-app/` | Android companion app (API 28+) with `direct` (F-Droid / direct APK) and `play` (Play Store) build flavors |
| `web/` | Static browser simulator and unit tests (`node --test web/core-logic.test.mjs`) |
| `site/` | Project landing site deployed to GitHub Pages (`.github/workflows/pages.yml`) |
| `packaging/` | Packaging recipes for AppImage, Flatpak, Arch PKGBUILD, F-Droid, systemd, udev, Docker (`ec0-relay`), and `mcp/install-mcp.sh` |
| `browser-extension/` & `desktop-extensions/` | Companion browser handoff and GNOME/KDE desktop integrations |
| `docs/` | [Architecture](docs/ARCHITECTURE.md), [Protocol Specification](docs/PROTOCOL_SPEC.md), [Threat Model](docs/THREAT_MODEL.md), [Invariants & Performance](docs/INVARIANTS_AND_PERF.md), [AI Agent MCP Setup](docs/MCP_AGENT_SETUP.md), [Linux & Relay Setup](docs/guides/linux-setup.md), and [ColorOS Setup](docs/guides/coloros-setup.md) |

## Verified CI Performance Snapshot

Measured verbatim on GitHub Actions `ubuntu-latest` (Run `#49145511099`, commit `7291e29`):

| Benchmark | Rust Hyper-Core (`libec0_core.so` / `ec0d`) | JVM / Kotlin Baseline | Gain |
|---|---:|---:|---:|
| **ML-KEM-768 Round-Trip** (`libcrux-ml-kem`) | **89.2 µs** | 586.3 µs (BouncyCastle) | **6.57× faster** |
| **Cached-Cipher AEAD (64 MiB, 64 KiB frames)** | **290.4 MB/s** | 99.3 MB/s (JDK 17 JCA) | **2.92× faster** |
| **64-Bit WebSocket Masked Framing (64 MiB)** | **3,346.6 MB/s** | 2,565.9 MB/s (unrolled Kotlin) | **1.30× faster** |
| **SHA-256 Digest (64 MiB)** | **1,277.4 MB/s** | 197.9 MB/s (`Sha256.kt`, Run `#48646746242`) | **6.45× faster** |
| **`ec0d --daemon` Idle RAM (VmRSS)** | **0.97 MiB** (`992 KB`) | ~125 MiB (JVM + Skiko) | **~129× smaller** |
| **`ec0d --help` CLI Startup (median)** | **0.50 ms** | 77.23 ms (bare JVM) | **154× faster** |

## Build & Test

Requires **JDK 17+**, **Rust stable** (for `rust-core/`), and the **Android SDK** configured in `local.properties` for `:android-app`.

```bash
# Build and test the Rust workspace (unit, property, and fuzz suites)
cd rust-core && cargo test --workspace && cd ..

# Run Kotlin Multiplatform, Engine API, UI, Desktop, and Android (Direct + Play) unit tests
./gradlew :engine-api:jvmTest :ui:jvmTest :core:jvmTest :desktop:jvmTest :android-app:testDirectDebugUnitTest :android-app:testPlayDebugUnitTest

# Run web preview logic tests
node --test web/core-logic.test.mjs

# Run the Linux desktop application
./gradlew :desktop:run

# Build Linux .deb / .rpm installers
./gradlew :desktop:packageReleaseDistributionForCurrentOS

# Build Android Direct APK (full feature set) or Play AAB
./gradlew :android-app:assembleDirectRelease
./gradlew :android-app:bundlePlayRelease
```

## Security, Architecture & Contributing

- Modular architecture: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- Protocol specification: [docs/PROTOCOL_SPEC.md](docs/PROTOCOL_SPEC.md)
- Threat model: [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md)
- Formal invariants & CI benchmarks: [docs/INVARIANTS_AND_PERF.md](docs/INVARIANTS_AND_PERF.md)
- Vulnerability disclosure policy: [SECURITY.md](SECURITY.md)
- Contribution guidelines: [CONTRIBUTING.md](CONTRIBUTING.md)

## License

GPL-3.0-only — see [LICENSE](LICENSE). External tools such as `scrcpy` (Apache-2.0) and `ffmpeg` are invoked as separate system binaries.
