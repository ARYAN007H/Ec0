# ec0 Rust Hyper-Core, Formal Invariants & Counterexample Audit

This document records the architectural upgrades, performance optimizations, dead-code removal, and formal invariant verification introduced in the `feat/rust-hypercore-invariants` pull request.

---

## 1. Rust Hyper-Core Acceleration (Kotlin as Thin UI/Platform Shell)

All CPU-intensive crypto, wire-framing, and protocol hot paths now execute directly in compiled Rust (`rust-core/crates/{ec0-crypto,ec0-protocol,ec0-ffi}` via `libec0_core.so`) with zero new Cargo dependencies:

| Hot Path | Previous Implementation | New Rust Hyper-Core Implementation | Key Gains |
|---|---|---|---|
| **AEAD Session Framing** | Per-frame `nonce12` + `aad41` + `ct` + `packet` allocations + per-packet `ChaCha20Poly1305` cipher setup & 32B key copy across JNI | **Fused single-allocation in-place `aead_seal_frame` / `aead_open_frame`** + memory-safe **`CachedAeadSession`** (`OnceLock<Mutex<HashMap<i64, Arc<RwLock<CachedAeadSession>>>>>` — zero `unsafe`) | Eliminates per-frame key-schedule setup, cuts allocations from 4 to 1, keeps raw session keys inside Rust with `Drop` zeroization |
| **RFC 6455 WebSocket Framing & Masking** | `ByteArrayOutputStream` (3 copies) + byte-by-byte scalar XOR loop | **Single-allocation `ws_encode_frame`** + **64-bit word-wide auto-vectorizable `ws_xor_mask_in_place`** (plus 4-byte unrolled single-alloc Kotlin fallback) | Zero intermediate stream buffers; 8 bytes/cycle SIMD-friendly masking |
| **HKDF-SHA256 & Identity Safety Numbers** | Pure-JVM `Mac.getInstance("HmacSHA256")` per call | Native Rust `hkdf_sha256_extract`, `hkdf_sha256_expand`, `compute_identity_safety_number` | Unified RFC 5869 & SAS engine across Linux, Android, and headless Rust daemon |
| **Handoff URL Normalization & Anti-Replay** | Duplicated regex/string logic | Native Rust `normalize_handoff_url` + O(1) constant-time 64-packet `ReplayWindow64` | Single canonical validator; zero regex overhead |

### Dead Code Pruned
- Removed `desktop/src/jvmMain/kotlin/ec0/desktop/localsend/LocalsendAnnouncer.kt` (68 lines, 0 callers in main or test sources).

---

## 2. Implicit Invariants & 6 Genuine Counterexamples Discovered and Fixed

During systematic invariant formalization across both Rust and Kotlin, **6 real bugs (counterexamples)** were found and eliminated:

### Counterexample #1 — `AeadSessionChannel.encodeRekeyNotice` 64-Bit Big-Endian Bit-Shift Bug
- **Invariant**: For every `epoch in 1..Int.MAX_VALUE`, `encodeRekeyNotice(epoch)` must produce the exact 8-byte unsigned big-endian encoding of `epoch` (`[0, 0, 0, 0, b3, b2, b1, b0]`) and satisfy `decodeRekeyNotice(encodeRekeyNotice(epoch)) == epoch`.
- **Counterexample**: `epoch = 1` previously executed `(epoch ushr (8 * (7 - i)))` on a 32-bit `Int`. On the JVM, `Int ushr shift` masks the shift count with `shift & 0x1F`, duplicating the low 32 bits into the upper 4 bytes: `epoch = 1` encoded as `0x00000001_00000001` (`4,294,967,297`), breaking cross-language 64-bit big-endian interoperability!
- **Fix**: Widened `val epoch64 = epoch.toLong()` prior to shifting, and updated `decodeRekeyNotice` to parse full 64-bit `Long` and reject values outside `[1, Int.MAX_VALUE]`.

### Counterexample #2 — `VfsPathGuard` Empty-Root Authorization & Root Reflexivity
- **Invariant**:
  1. Non-empty root requirement: `isInsideRoot("", p) == false` and `isInsideRoot(r, "") == false` for all paths.
  2. Reflexivity: `isInsideRoot(r, r) == true` for all valid canonical roots `r`, including `"/"`.
  3. Prefix isolation: `isInsideRoot("/a/b", "/a/b_evil/x") == false`.
- **Counterexample**: Previously `isInsideRoot("", "/etc/passwd")` returned **`true`** (authorizing the entire filesystem if root was empty!) and `isInsideRoot("/", "/")` returned **`false`** (violating reflexivity after stripping trailing slashes).
- **Fix**: Enforced empty-string rejection and explicit `"/"` handling in both Rust `vfs_is_inside_root` and Kotlin `VfsPathGuard.isInsideRoot`.

### Counterexample #3 — `ZeroRttReplayCache` Eviction Replay Vulnerability Under Flood
- **Invariant (Fail-Closed Anti-Replay)**: Once a valid unexpired 0-RTT resumption ticket `T` is consumed, no sequence of attacker tickets may ever cause `T` to be accepted a second time before `T.expiresAtMs`.
- **Counterexample**: When the bounded replay cache reached `max_entries` with unexpired tickets, both Rust `ZeroRttReplayCache` and Kotlin `ZeroRttResumptionManager` previously evicted the oldest *unexpired* entry — allowing a flood of `max_entries` tickets to evict a victim's unexpired ticket and replay it!
- **Fix**: Both Rust and Kotlin now prune expired entries first and **fail closed** (rejecting new 0-RTT tickets so the peer seamlessly falls back to a full 1-RTT X25519+ML-KEM-768 handshake) whenever the cache is full of unexpired entries.

### Counterexample #4 — `find_jpeg_frame_bounds` Truncating JPEGs With Embedded EXIF Thumbnails
- **Invariant**: Given a valid JPEG frame containing an `APP1` (`FF E1`) EXIF segment with an embedded thumbnail (`FF D8 .. FF D9`), `find_jpeg_frame_bounds` must return the outer `(SOI, EOI)` bounds rather than truncating at the thumbnail's inner `FF D9`.
- **Counterexample**: Any standard Android/camera JPEG with an EXIF thumbnail inside `APP1` was truncated mid-header by the naive first-`FF D9` scan.
- **Fix**: Upgraded `ec0_protocol::find_jpeg_frame_bounds` to a segment-aware JPEG parser that skips length-prefixed marker segments (`APP0..APP15`, `COM`, `DQT`, `DHT`, `SOF*`, `DRI`, `SOS`) and respects `FF 00` byte stuffing inside entropy-coded scans.

### Counterexample #5 — `BulkDataPlaneCrypto.deriveBulkKey` Missing `sessionId32` Domain Separation
- **Invariant**: Changing any of `(sessionPrk, sessionId32, transferId, tokenHex)` must derive an independent 32-byte ChaCha20-Poly1305 bulk stream key.
- **Counterexample**: `deriveBulkKey` accepted `sessionId32` as a parameter and documented binding it into HKDF `info`, yet never included `sessionId32` in the `info` byte string.
- **Fix**: Validated `sessionId32.size == 32` and bound `encodeHex(sessionId32)` into the HKDF `info` label (`ec0-v1-bulk-plane|$sidHex|$transferId|$tokenHex`).

### Counterexample #6 — `ReconnectBackoffPolicy.nextDelayMs` `Long.MIN_VALUE` Overflow
- **Invariant**: For *every* 64-bit `jitterSeed: Long` (including `Long.MIN_VALUE`), `nextDelayMs(jitterSeed)` must stay strictly within `[initialDelayMs, maxDelayMs]` with a non-negative jitter bucket index.
- **Counterexample**: `kotlin.math.abs(Long.MIN_VALUE) == Long.MIN_VALUE` (negative due to two's-complement asymmetry), causing `abs(jitterSeed) % range` to evaluate negative.
- **Fix**: Replaced `abs(jitterSeed)` with sign-bit masking `(jitterSeed and Long.MAX_VALUE)`.

---

## 3. Verification Matrix

- **Rust Workspace Property & Fuzz Tests** (`rust-core`):
  - `property_fused_aead_frame_and_cached_session_invariants`
  - `property_zero_rtt_replay_cache_fails_closed_under_flood`
  - `property_hkdf_and_identity_safety_number_invariants`
  - `property_vfs_root_invariants_and_counterexample_fixes`
  - `property_jpeg_bounds_skips_exif_app1_embedded_thumbnail`
  - `property_ws_xor_mask_involution_and_scalar_equivalence`
  - `property_universal_control_involution_and_overflow_bounds`
  - `property_replay_window_and_handoff_url_invariants`
- **Kotlin Deterministic Property Suite**: `core/src/jvmTest/kotlin/ec0/core/engine/PropertyAndInvariantSuiteTest.kt`
- **Cross-Language Rust JNI Parity & Benchmark Suite** (`EC0_REQUIRE_NATIVE_RUST=1`): `core/src/jvmTest/kotlin/ec0/core/engine/nativebridge/RustHybridBridgeTest.kt`

---

## 4. Measured CI Performance (Run `#49145511099`, commit `7291e29`)

Verbatim measurements recorded on GitHub Actions `ubuntu-latest` (`Verify Rust Core, Security, JNI & Tests`):

| Metric | Rust Hyper-Core | JVM / Kotlin Baseline | Speedup / Reduction |
|---|---:|---:|---:|
| **ML-KEM-768 Round-Trip** (`libcrux-ml-kem =0.0.12`) | **89.2 µs** | 586.3 µs (BouncyCastle) | **6.57× faster** |
| **Cached-Cipher AEAD (64 MiB, 64 KiB frames)** | **290.4 MB/s** | 99.3 MB/s (JDK 17 JCA) | **2.92× faster** |
| **64-Bit WebSocket Masked Framing (64 MiB)** | **3,346.6 MB/s** | 2,565.9 MB/s (unrolled single-alloc Kotlin) | **1.30× faster** |
| **SHA-256 Digest (64 MiB)** | **1,277.4 MB/s** | 197.9 MB/s (pure-Kotlin `Sha256.kt`, Run `#48646746242`) | **6.45× faster** |
| **`ec0d --daemon` Idle VmRSS** | **992 KB (0.97 MiB)** | ~125 MiB (idle JVM + Skiko) | **~129× smaller** |
| **`ec0d --help` CLI Startup (15-run median)** | **0.50 ms** | 77.23 ms (bare JVM) | **154× faster** |

### Raw Stripped Native Binary Sizes (Run `#49145511099`)

| Artifact | Raw Bytes | Size |
|---|---:|---:|
| `ec0d` (`x86_64-unknown-linux-musl`) | `881,544 B` | **860.9 KiB** |
| `ec0-relay` (`x86_64-unknown-linux-musl`) | `705,384 B` | **688.9 KiB** |
| `libec0_core.so` (Linux `x86_64`, glibc 2.31) | `1,055,944 B` | **1.01 MiB** |
| `libec0_core.so` (Android `arm64-v8a`) | `651,680 B` | **636.4 KiB** |
