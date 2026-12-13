# ec0 Threat Model & Security Posture

**Scope:** Production Rust Hyper-Core Architecture (Cryspen `libcrux-ml-kem` + Rust Hyper-Core + Kotlin/Compose shells + stateless `ec0-relay`).  
**Honesty Notice:** ec0 implements formally verified ML-KEM-768 (`libcrux-ml-kem`) and automated CI supply-chain/fuzzing/property checks, **not** FIPS 140-3 government module validation and **not yet** an independent third-party audit. An external security audit is a planned milestone prior to commercial paid subscriptions.

---

## 1. Security Goals

| Property | Mechanism | Scope / Limitation |
|---|---|---|
| **Post-Quantum Confidentiality** | Hybrid `X25519 + FIPS 203 ML-KEM-768` (`libcrux-ml-kem`) | Protects recorded traffic against future quantum decryption ("harvest-now-decrypt-later"). |
| **Mutual Peer Authentication** | Pinned **Ed25519** keys + 16-digit Safety Number | Identity signatures remain classical Ed25519 (quantum adversary cannot retroactively impersonate past sessions). |
| **Forward Secrecy** | Ephemeral X25519 + ML-KEM keys per session + 30-minute AEAD rekeying | Compromise of long-term Ed25519 key does not decrypt past captured sessions. |
| **Zero-Trust Off-LAN Relay** | Blind `ec0-relay` piping opaque AEAD frames | Relay sees timing, byte counts, and IP addresses—never plaintext, file contents, or keys. |
| **Local Host Isolation** | Loopback-only `127.0.0.1` WebDAV + 256-bit `0600` token + `Host` check | Defeats LAN sniffing and browser DNS-rebinding attacks against mounted phone storage. |

---

## 2. Adversarial Scenarios

### Scenario A: Stolen or Lost Phone
- **Attacker Capability:** Physical possession of the phone (locked or eventually unlocked).
- **Mitigations:**
  1. Long-term Ed25519 seed is wrapped by Android Keystore / StrongBox (`HardwareKeySealer`), preventing raw extraction from disk without device unlock.
  2. **One-Click Revocation:** From the Linux desktop, clicking **Revoke Device** (`revokePeerAndKillSession`) immediately terminates the live socket, flushes queued outbox frames, and deletes the phone's pin. Because TOFU is disabled by default, the stolen phone is permanently locked out.
  3. **Sensitive Clipboard Scrubbing:** Detected API tokens/passwords auto-scrub after **30 seconds** (`ClipboardShelfManager.sensitiveTtlMs = 30_000L`) and are never persisted long-term.
- **Residual Risk:** If the phone is unlocked *before* the user revokes it, the attacker holds valid session credentials until revocation occurs.

### Scenario B: Compromised or Malicious Blind Relay (`ec0-relay`)
- **Attacker Capability:** Full root control of the relay server, observing, modifying, replaying, or dropping all traffic.
- **Mitigations:**
  1. The relay receives only a hashed 64-hex room token (`SHA-256("ec0-blind-relay-room-v1:...")`), never raw device IDs or public keys.
  2. All handshake transcripts and data frames are end-to-end authenticated with Ed25519 + ChaCha20-Poly1305 AEAD. Any modified, injected, or replayed frame triggers immediate Poly1305 tag / counter rejection and session teardown.
  3. Users can self-host `ec0-relay` in a `FROM scratch` container or hardened systemd unit with a private `--auth-token`.
- **Residual Risk:** Traffic analysis (connection timing, IP addresses, approximate packet sizes) and denial-of-service (dropping connections).

### Scenario C: Malicious or Compromised Paired Device
- **Attacker Capability:** A previously trusted peer attempts privilege escalation on the host (path traversal, remote input abuse, memory exhaustion, or fake biometric unlock).
- **Mitigations:**
  1. **VFS Containment:** Both Kotlin (`VfsPathGuard`) and Rust (`ec0-protocol` + `fs::canonicalize`) reject empty roots, `..`, backslashes, NUL/control bytes, sibling prefix escapes, and symlink escapes outside granted roots; verified by property tests and 10,000+ deterministic fuzz iterations in CI.
  2. **Capability Gating:** Remote keyboard/pointer input (`InputShareService`) requires explicit per-peer capability grant and drops keystrokes immediately upon capability revocation.
  3. **Biometric Unlock Bounds:** Desktop unlock challenges use 32-byte single-use nonces, 5–30 s TTL, constant-time compare, and a hard cap (`MAX_PENDING_CHALLENGES = 32`).
  4. **Transfer Integrity & Domain Separation:** Every bulk stream derives a `sessionId32`-bound ChaCha20-Poly1305 key via HKDF-SHA256, lands in a `.ec0part` staging file, and is atomically promoted only after full SHA-256 verification.

### Scenario D: Hostile Local Wi-Fi / LAN Attacker
- **Attacker Capability:** Passive sniffing, active MITM, connection flooding, 0-RTT ticket flooding, or oversized handshake frames on public Wi-Fi.
- **Mitigations:**
  1. Pre-auth WebSocket frames are capped at **64 KiB**, with a global semaphore (32 permits), per-IP concurrency limit (4 per IP), and 50 s socket timeout.
  2. Deferred QR pinning prevents an attacker who overhears a QR nonce from poisoning `PersistentPinStore` or burning the single-use token before proving Ed25519 private key possession.
  3. **Fail-Closed 0-RTT Anti-Replay:** `ZeroRttReplayCache` / `ZeroRttResumptionManager` never evicts unexpired ticket entries under flood; when full, new 0-RTT tickets fail closed and fall back to a full 1-RTT X25519 + ML-KEM-768 handshake (see [docs/INVARIANTS_AND_PERF.md](INVARIANTS_AND_PERF.md)).
  4. Android disables global cleartext traffic (`usesCleartextTraffic="false"`), permitting cleartext strictly for `127.0.0.1` / `localhost`.

### Scenario E: Malicious Browser Page on Local Machine (DNS Rebinding)
- **Attacker Capability:** JavaScript on a malicious website rebinds a domain to `127.0.0.1` to probe local WebDAV.
- **Mitigations:** Both Kotlin and Rust loopback WebDAV servers reject any `Host` header outside `127.0.0.1`, `localhost`, or `[::1]` with `403 Forbidden`, in addition to requiring the 256-bit constant-time Bearer/Basic session token.

---

## 3. Supply-Chain & Reproducibility Controls

- **Pinned Verified PQ Crypto:** `libcrux-ml-kem = "=0.0.12"` (Cryspen formally verified via hax/F*) locked in committed `rust-core/Cargo.lock` with `--locked` CI builds.
- **Automated Auditing:** `cargo-deny` runs on every PR and nightly schedule checking RustSec CVE advisories, OSI/GPL-compatible licenses, wildcard bans, and crates.io-only sources.
- **Portability & Provenance:** `ec0d` and `ec0-relay` compile as static `x86_64-unknown-linux-musl` binaries; `libec0_core.so` targets `glibc 2.31` via `cargo-zigbuild`; tagged releases emit `SHA256SUMS.txt`, keyless Sigstore `cosign` signatures, and GitHub SLSA Build Provenance attestations (`actions/attest-build-provenance`).

---

## 4. Known Non-Goals & Pre-Commercial Milestones

1. **Independent Third-Party Security Audit:** Required before marketing ec0 as "audited" or charging enterprise customers.
2. **Physical Hardware QA Matrix:** Automated CI verifies unit, crypto interop, relay, and packaging tests, not physical OEM Android devices (Pixel, Samsung, OnePlus/ColorOS, Xiaomi) across live Wi-Fi/5G handoffs.
3. **16-Digit SAS Entropy:** Suitable for interactive MITM detection over authenticated pairings; may optionally expand to 60 digits or a word list in v2.
