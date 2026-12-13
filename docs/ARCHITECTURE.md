# ec0 Modular Architecture

ec0 is structured with strict module boundaries so the **UI**, **Engine**, **Platform Shells**, and **MCP Agent Bridge** can each be modified or swapped independently.

## Module Dependency Graph

```text
                    ┌───────────────────────────────┐
                    │         :engine-api           │  Pure KMP backend SPI contract
                    │   (Ec0EngineContract + SPI)   │  Zero UI, zero Rust, zero Ktor
                    └───────────────┬───────────────┘
                                    │
         ┌──────────────────────────┼──────────────────────────┐
         ▼                          ▼                          ▼
┌─────────────────┐      ┌─────────────────────┐    ┌─────────────────────┐
│       :ui       │      │        :core        │    │   rust-core/        │
│ Compose Frontend│      │ Current Hybrid Core │    │ Pure Rust Crates:   │
│ (Zero :core dep)│      │ (Rust JNI + Kotlin) │    │  ec0-crypto (JNI)   │
└────────┬────────┘      └──────────┬──────────┘    │  ec0-protocol       │
         │                          │               │  ec0-ffi            │
         ├──────────────┬───────────┤               │  ec0-engine (ec0d)  │
         ▼              ▼                           │  ec0-relay          │
┌─────────────────┐ ┌─────────────────┐             │  ec0-mcp (MCP)      │
│  :android-app   │ │    :desktop     │             └─────────────────────┘
│ Android Shell   │ │ Linux Desktop   │
└─────────────────┘ └─────────────────┘
```

## Swapping the Engine (e.g., to 100% Pure Rust)

1. Implement `Ec0EngineContract` and `Ec0EngineProvider` from `:engine-api` with `priority = 100` (higher than `CoreHybridEngineProvider`'s `50`), backed by `ec0-ffi` / `ec0d` Unix IPC or any custom backend.
2. Register your provider in `Ec0EngineRegistry.register(YourRustEngineProvider)` during app startup.
3. **Zero changes** are required in `:ui`, Android Compose screens, Desktop Compose views, or `ec0-mcp`.

## Swapping or Restyling the UI

- `:ui` depends ONLY on Compose Multiplatform + `:engine-api` — it has **zero dependency on `:core` or Rust**.
- All design tokens (`Blueprint` dark `#0B213B`/`#EDF5FF`/`#E66B4C` & `Daylight` light `#F3EEE2`/`#172E22`/`#B84A2D` architectural themes, typography, hairline surfaces, shapes) live in `ui/src/commonMain/kotlin/ec0/ui/theme/Ec0Theme.kt`, aligned 1:1 with the landing page (`site/styles.css`).
- Everyday users see a calm `Everyday` filter on Home; power users toggle `All tools` or `Power mode` in Settings to expose diagnostics, `:engine-api` engine inspection, and Rust `ec0-mcp` AI agent controls.

## Modular File Breakdown (No God Files)

| Area | Former Monolith | Split Modules |
| :--- | :--- | :--- |
| **Shared UI Home** | `HomePanel.kt` (1,482 lines) | `HomePanel.kt`, `HomeContinuityTiles.kt`, `HomeClipboardAndNotifTiles.kt`, `HomeDeviceComponents.kt`, `HomePairingSection.kt` |
| **Shared UI Settings** | `SettingsPanel.kt` (1,003 lines) | `SettingsPanel.kt`, `SettingsDeviceAndAppearanceSection.kt`, `SettingsSecurityAndEngineSection.kt` |
| **Android Activity** | `MainActivity.kt` (1,848 lines) | `MainActivity.kt`, `AndroidAppState.kt`, `AndroidAppStateTransfersAndIntents.kt`, `AndroidShareAndLinkHelpers.kt` |
| **Android Service** | `Ec0CompanionService.kt` (2,217 lines) | `Ec0CompanionService.kt`, `CompanionServiceHost.kt`, `Ec0CompanionServiceHelpers.kt`, `AndroidHonestPlatformCallbacks.kt`, `ColorOsBatteryHelper.kt` |
| **Desktop Bridge** | `DesktopBridge.kt` (1,701 lines) | `DesktopBridge.kt`, `DesktopBridgeVfsAndTransfers.kt`, `DesktopBridgeMcpHelper.kt` |
| **Desktop Continuity Hub** | `ContinuityHubController.kt` (2,611 lines) | `ContinuityHubController.kt`, `ContinuityHubLoopsAndIpc.kt`, `ContinuityHubMirrorAndCamera.kt`, `ContinuityHubEcosystemActions.kt` |

## Rust Hyper-Core JNI Primitives (`ec0-ffi`, Zero `unsafe`)

Hot-path cryptography, wire framing, and validation execute in compiled Rust (`libec0_core.so`, statically linked with zero `unsafe` blocks in `ec0-ffi`), leaving Kotlin as a thin Compose UI and OS-service shell:

| Subsystem | Rust Entry Points (`ec0-crypto` / `ec0-protocol` → `ec0-ffi`) | Role |
| :--- | :--- | :--- |
| **Post-Quantum KEM** | `mlkem768_keygen`, `mlkem768_encaps`, `mlkem768_decaps` | Formally verified Cryspen `libcrux-ml-kem =0.0.12` (FIPS 203) |
| **Cached AEAD Sessions** | `aead_session_create`, `aead_session_seal_frame`, `aead_session_open_frame`, `aead_session_rekey`, `aead_session_destroy` | Fused single-allocation RFC 8439 ChaCha20-Poly1305 sessions stored in Rust `OnceLock<Mutex<HashMap<i64, Arc<RwLock<CachedAeadSession>>>>>` with `Drop` zeroization |
| **64-Bit WebSocket Framing** | `ws_encode_frame`, `ws_xor_mask_in_place` | Single-allocation RFC 6455 header encoding and 8-byte word-wide auto-vectorizable masking |
| **KDF, Hashing & SAS** | `sha256`, `hkdf_sha256_extract`, `hkdf_sha256_expand`, `compute_sas_16`, `compute_identity_safety_number` | Unified RFC 5869 HKDF, file integrity hashing, and 16-digit Safety Numbers |
| **Protocol & Security Guards** | `vfs_is_inside_root`, `extract_otp_code`, `normalize_handoff_url`, `find_jpeg_frame_bounds`, `ReplayWindow64`, `ZeroRttReplayCache` | Canonical VFS confinement, zero-regex OTP scanner, EXIF-aware JPEG parser, O(1) anti-replay, and fail-closed 0-RTT ticket cache |

For formal invariant proofs, the 6 counterexamples discovered and fixed, and full CI benchmark logs, see [docs/INVARIANTS_AND_PERF.md](INVARIANTS_AND_PERF.md).
