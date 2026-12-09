# ec0

Native, open-source **Android ↔ Linux** Continuity ecosystem built in Kotlin & Compose Multiplatform — local-first, zero cloud relays, and post-quantum encrypted.

## Highlights

- **Post-Quantum Security**: Hybrid **NIST FIPS 203 ML-KEM-768 + X25519** key exchange, **Ed25519** mutual peer pinning, **ChaCha20-Poly1305** AEAD transport with forward-secret key ratcheting, 16-digit Safety Numbers, and single-use Ed25519 biometric desktop unlock.
- **Universal Clipboard & 2FA OTP Sniffer**: Real-time cross-device text/image clipboard sync with a 20-item encrypted shelf, 1-click Undo toast, automatic sensitive-item scrubbing, and floating 60-second 2FA OTP pill with Copy & Auto-Type.
- **Universal Control & Screen Mirroring**: Slide your Linux cursor across a screen edge into your phone (`Esc` instant return), mirror full screens (Zero-ADB or scrcpy with H.264 / H.265 / AV1), or launch individual Android apps in floating virtual displays while keeping the phone screen dark.
- **Continuity Camera, Scanner, Sketch & Screenshots**: Stream your phone camera as a Linux webcam (`v4l2loopback`) + wireless PipeWire mic, request photos, high-contrast document scans, or finger/stylus sketches directly from your phone, and get instant corner previews of new phone screenshots.
- **Live Calls, Notifications, SMS & Handoff**: Floating incoming/active call HUD with live timer, quick-SMS replies, and PipeWire call audio routing; bidirectional notification relay + Focus/DND sync; browser tab & video timestamp handoff; and instant `~/Ec0-Phone` loopback WebDAV mount for Nautilus & Dolphin.
- **Direct Transfers & Compatibility**: Resumable SHA-256 verified file transfers (drag-and-drop, USB-C direct tunnel, Wi-Fi Direct turbo), plus LocalSend and KDE Connect LAN compatibility.

## Repository Layout

| Path | Description |
|---|---|
| `core/` | Shared Kotlin Multiplatform engine, post-quantum crypto, protocols & Linux/JVM services |
| `ui/` | Shared Compose Multiplatform UI (Monochrome Studio design system, floating HUDs, Command Palette) |
| `desktop/` | Linux Desktop app & headless daemon (`ec0d`), `.deb` & `.rpm` native packaging |
| `android-app/` | Android companion app (API 28+ / Android 9+), Quick Settings tiles, BiometricPrompt, Sketch/Scanner & MediaStore watcher |
| `synergy-proto/` | Protobuf/gRPC protocol definitions for interoperability tests |
| `packaging/` | Linux desktop integration (AppImage, Arch PKGBUILD, Flatpak, systemd, udev) |
| `browser-extension/` & `desktop-extensions/` | Companion browser handoff & desktop shell extensions |
| `docs/` | Architecture specs (`docs/engine/`), security audit (`docs/security-audit.md`), and ColorOS setup guide (`docs/guides/`) |

## Build & Test

Requires **JDK 17+** (and Android SDK configured in `local.properties` for `:android-app`).

```bash
# Run all unit & protocol tests
./gradlew :core:jvmTest :desktop:jvmTest :android-app:testDebugUnitTest

# Run the Linux desktop app
./gradlew :desktop:run

# Build optimized, ProGuard-shrunk Linux .deb / .rpm packages
./gradlew :desktop:packageReleaseDistributionForCurrentOS

# Build optimized, R8-shrunk Android APK
./gradlew :android-app:assembleRelease
```

## License

GPL-3.0-only — see [LICENSE](LICENSE). External tools such as `scrcpy` (Apache-2.0) and `ffmpeg` are invoked as separate system binaries.
