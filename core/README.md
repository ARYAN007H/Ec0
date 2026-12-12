# `core`

Shared Kotlin Multiplatform protocol engine for **ec0**.

## Package Overview

- `ec0.core.engine` — Session spine, canonical JSON framing, HKDF-SHA256 key derivation, and `Ec0EngineNode` coordinator
- `ec0.core.engine.crypto` — Hybrid NIST FIPS 203 ML-KEM-768 + X25519 handshake, Ed25519 peer identity pinning, ChaCha20-Poly1305 AEAD, and key rotation/revocation
- `ec0.core.engine.nativebridge` — `NativeAccelerator` (`expect`/`actual`) and `RustCoreBridge` JNI bindings to `libec0_core.so`
- `ec0.core.engine.protocol` — Wire models for clipboard, notifications, remote input, VFS path confinement, SMS, camera, audio, focus sync, and handoff
- `ec0.core.engine.services` — Desktop and Android services (file transfer, screen mirror, Continuity Camera, PipeWire audio, WebDAV phone drive, diagnostics)
- `ec0.core.engine.transport` — Authenticated WebSocket transport, reconnect supervisor, and off-LAN blind relay client
- `ec0.core.localsend` / `ec0.core.kdeconnect` — LAN compatibility layers for LocalSend v2 and KDE Connect
