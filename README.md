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
                         |   libcrux-ml-kem · ring/chacha20poly1305 · VFS  |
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

- **Post-Quantum Encrypted Transport**: Hybrid **NIST FIPS 203 ML-KEM-768** (`libcrux-ml-kem`, formally verified) + **X25519** key exchange, **Ed25519** mutual peer pinning, **ChaCha20-Poly1305** AEAD framing with forward-secret session ratcheting, 16-digit Safety Numbers, and one-click peer revocation.
- **Native Rust Core via JNI**: Core cryptographic operations (ML-KEM-768, ChaCha20-Poly1305, SHA-256, Safety Numbers), VFS path confinement, and OTP extraction execute in `libec0_core.so` (`x86_64` Linux, `arm64-v8a` and `x86_64` Android) with a pure-Kotlin fallback when native libraries are absent.
- **Universal Clipboard & 2FA OTP**: Cross-device text and image clipboard sync with a 20-item encrypted shelf, sensitive-entry scrubbing, undo toast, and a 60-second 2FA OTP prompt with Copy & Auto-Type.
- **Screen Mirroring & Universal Control**: Full-screen mirroring (Zero-ADB embedded stream or `scrcpy` with H.264 / H.265 / AV1), single-app virtual displays, and edge-crossing keyboard/mouse input.
- **Continuity Camera, Capture & Audio**: Phone camera exposed as a Linux webcam (`v4l2loopback`) with PipeWire virtual microphone, remote photo / document scan / sketch capture, instant screenshot previews, and two-way audio routing.
- **Notifications, Calls, SMS & Handoff**: Notification mirroring with inline reply, incoming/active call HUD, SMS thread sync, Focus/DND sync, browser tab & media timestamp handoff, and loopback WebDAV phone drive mounting (`~/Ec0-Phone`).
- **Off-LAN Blind Relay & Direct Transfers**: Resumable SHA-256 verified file transfers over LAN, USB-C `adb forward`, Wi-Fi Direct, or a self-hosted `ec0-relay` server that forwards only encrypted frames.
- **Simple Mode + Power Mode & Rust AI Agent (MCP) Server**: Clean, jargon-free Everyday UI by default with one-key (`Ctrl+Shift+P`) Power Mode unlocking crypto inspection, codec tuning, Blind Relay, and **`ec0-mcp`** — a static Rust Model Context Protocol server exposing 30 tools over an authenticated loopback bridge with 3-tier permissions (`Read-Only`, `Standard`, `Full Control`).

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
| `docs/` | [Protocol Specification](docs/PROTOCOL_SPEC.md), [Threat Model](docs/THREAT_MODEL.md), [AI Agent MCP Setup](docs/MCP_AGENT_SETUP.md), [Linux & Relay Setup](docs/guides/linux-setup.md), and [ColorOS Setup](docs/guides/coloros-setup.md) |

## Build & Test

Requires **JDK 17+**, **Rust stable** (for `rust-core/`), and the **Android SDK** configured in `local.properties` for `:android-app`.

```bash
# Build and test the Rust workspace
cd rust-core && cargo test --workspace && cd ..

# Run Kotlin Multiplatform, Desktop, UI, and Android (Direct + Play) unit tests
./gradlew :ui:jvmTest :core:jvmTest :desktop:jvmTest :android-app:testDirectDebugUnitTest :android-app:testPlayDebugUnitTest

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

## Security & Contributing

- Protocol specification: [docs/PROTOCOL_SPEC.md](docs/PROTOCOL_SPEC.md)
- Threat model: [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md)
- Vulnerability disclosure policy: [SECURITY.md](SECURITY.md)
- Contribution guidelines: [CONTRIBUTING.md](CONTRIBUTING.md)

## License

GPL-3.0-only — see [LICENSE](LICENSE). External tools such as `scrcpy` (Apache-2.0) and `ffmpeg` are invoked as separate system binaries.
