# ec0 Cryptographic & Wire Protocol Specification (v2)

**Status:** Production Rust Hyper-Core (v2)  
**License:** GPL-3.0-only

---

## 1. Identity & Addressing

- Every device owns a persistent **Ed25519** identity keypair (`RFC 8032`), sealed at rest in `identity.enc.json` via `HardwareKeySealer`:
  - **Android:** Android Keystore / StrongBox AES-256-GCM wrapping key.
  - **Linux:** Secret Service (`org.freedesktop.secrets`) with automatic `0600` local keyfile fallback when no graphical keyring is unlocked.
- A device's canonical `deviceId` is deterministically derived as the lowercase hex **SHA-256** of its 32-byte raw Ed25519 public key:
  ```text
  deviceId = hex(SHA-256(ed25519_pub_raw32))
  ```
- Every handshake verifies `deviceId == hex(SHA-256(presented_ed25519_pub))` before accepting any peer claim.

---

## 2. Out-of-Band QR Pairing & Peer Pinning

- **TOFU is disabled by default** (`allowAutoTofuOnUnknownPeer = false`). Unknown peers cannot establish a session without an active, single-use physical QR code.
- QR URI format: `ec0://pair?v=2&id=<deviceId>&pk=<base64url(rk_pub32)>&n=<hex(nonce_qr16)>&p=<port>&a=<alias>&ip=...`
- QR nonces are 16 random bytes with a strict **120-second TTL**.
- **Ephemeral-bound pairing proof:** The Initiator proves possession of the scanned QR nonce bound to its identity key, Responder's identity key, and Initiator's ephemeral X25519 key:
  ```text
  pairing_proof = HMAC-SHA256(nonce_qr16, "ec0-qr-pair-v2" || ik_pub32 || rk_pub32 || epk_i32)
  ```
- **Deferred pin commitment:** On `CLIENT_HELLO`, the Responder validates `pairing_proof` without mutating `PersistentPinStore` or consuming the QR nonce. The peer pin is committed and the single-use QR nonce is burned **only after** `CLIENT_AUTH`'s Ed25519 signature over the full handshake transcript verifies.

---

## 3. Four-Message Hybrid Post-Quantum Handshake

Transport runs over RFC 6455 WebSocket (`/ec0/v1`) either directly on LAN/USB-ADB or piped end-to-end through a stateless blind `ec0-relay`. Pre-auth WebSocket messages are strictly capped at **64 KiB** with a global semaphore (32 concurrent pre-auth sockets) and per-IP concurrency limit (4 per IP).

1. **`CLIENT_HELLO` (TEXT):** Initiator sends `device_id`, `ik_pub`, ephemeral X25519 `epk_i`, ephemeral **FIPS 203 ML-KEM-768** encapsulation key `pq_ek` (1,184 bytes, generated via Cryspen `libcrux-ml-kem` or BouncyCastle), alias, and optional `pairing_proof`.
2. **`SERVER_HELLO` (TEXT):** Responder validates `pq_ek` per FIPS 203, encapsulates `(pq_ct[1088], pq_ss[32])`, generates ephemeral X25519 `epk_r`, computes `x25519_ss`, and derives directional AEAD keys via **HKDF-SHA256**:
   ```text
   ikm = x25519_ss[32] || pq_ss[32]
   (k_i2r[32], k_r2i[32], session_id[32]) = HKDF-SHA256(salt = transcript_hash, ikm = ikm, info = "ec0-pqc-mlkem768-v1")
   ```
   Responder signs the handshake transcript with its Ed25519 key and transmits `SERVER_HELLO`. Downgrades from required PQ mode are rejected fail-closed.
3. **`CLIENT_AUTH` (BINARY, AEAD `0x01`, counter `0`):** Initiator verifies Responder's Ed25519 signature and pin, decapsulates `pq_ct` using `pq_dk`, derives identical keys, and sends its Ed25519 signature over the full transcript inside an AEAD-encrypted frame.
4. **`SERVER_AUTH_CONFIRM` (BINARY, AEAD `0x01`, counter `0`):** Responder verifies Initiator's Ed25519 signature, commits any new QR pin, and replies with an encrypted key-confirmation tag.

### Out-of-Band Safety Number (SAS)

Both devices display an identical, role-symmetric 16-digit verification code:
```text
(k1, k2) = sort_lex(local_pub32, peer_pub32)
digest   = SHA-256("ec0-sas-v1" || pq_flag_byte || k1 || k2 || session_id32)
SAS      = 4 groups of 4 decimal digits from digest[0..16]
```

---

## 4. Authenticated Record Layer & Forward Secrecy

- **Cipher:** RFC 8439 **ChaCha20-Poly1305** with 12-byte monotonic counter nonces structured as `[0x00, 0x00, 0x00, frame_type] || counter_be[8]` and 41-byte AAD binding `frame_type[1] || counter_be[8] || session_id[32]`.
- **Cached Rust Session State:** On Linux and Android, `CachedAeadSession` (`ec0-crypto` + `ec0-ffi`) holds the expanded `ChaCha20Poly1305` cipher schedules and `session_id` inside Rust memory, eliminating per-frame key copies and zeroizing keys on `Drop` or rekey.
- **Frame Types:** `0x01` Handshake Auth (strictly counter `0`), `0x02` Signed Control Envelope (`Ec0Envelope`), `0x03` Bulk Binary Stream Chunk (resumable SHA-256 file transfers & clipboard images), `0x04` Key Update (`FRAME_KEY_UPDATE`).
- **30-Minute Forward-Secret Rekeying:** Every 30 minutes (or on explicit user rotation), the client seals `FRAME_KEY_UPDATE` containing the unsigned 64-bit big-endian next epoch (`[0, 0, 0, 0, b3, b2, b1, b0]`) under the current send key and ratchets directional keys through HKDF-SHA256, zeroizing prior epoch keys.
- **Fail-Closed 0-RTT Resumption:** Resumption tickets carry strict expiry timestamps and are validated against a bounded anti-replay cache (`ZeroRttReplayCache` / `ZeroRttResumptionManager`). If the cache fills with unexpired entries, new 0-RTT tickets fail closed and fall back to a full 1-RTT X25519 + ML-KEM-768 handshake — unexpired entries are never evicted.
- **Bulk Data Plane Domain Separation:** Dedicated high-throughput transfer sockets derive independent ChaCha20-Poly1305 keys via `HKDF-SHA256(prk = sessionPrk, info = "ec0-v1-bulk-plane|" || hex(session_id32) || "|" || transferId || "|" || tokenHex)`, binding every bulk stream to the exact 32-byte authenticated session ID.

---

## 5. Blind Zero-Knowledge Relay Protocol (`EC0-RELAY-V1`)

When LAN/USB-ADB endpoints are unreachable, peers fall back to a self-hostable or hosted `ec0-relay` server:

1. Both peers compute an opaque, role-symmetric 64-hex-char room token:
   ```text
   room_token = hex(SHA-256("ec0-blind-relay-room-v1:" || min(id_a, id_b) || ":" || max(id_a, id_b)))
   ```
2. Each peer opens a TCP/TLS connection and sends:
   ```text
   EC0-RELAY-V1 <room_token_64hex> <I|R> [optional_relay_auth_token]\r\n
   ```
3. The first peer receives `WAIT\r\n`; once the complementary peer connects, both receive `PAIRED\r\n` and the relay executes a blind bidirectional byte pipe (`copy_bidirectional`).
4. Both peers immediately execute Sections 3 and 4 end-to-end inside the piped stream. The relay never holds keys, never inspects plaintext, and stores zero persistent state.

---

## 6. Local Services & Loopback Containment

- **Loopback WebDAV (`ec0d` & Kotlin `VfsLoopbackWebDavServer`):** Binds strictly to `127.0.0.1`, requires a constant-time 256-bit CSPRNG Bearer/Basic token (persisted at `0600`), rejects non-loopback `Host` headers (`403 Forbidden`, defeating DNS rebinding), and enforces lexical + `canonicalize` symlink containment inside the granted VFS root.
- **Revocation & Identity Rotation:** `revokePeerAndKillSession` immediately closes active sockets, purges queued outbox envelopes, and deletes the peer's pin from `PersistentPinStore`. `rotateIdentity` atomically seals a new Ed25519 keypair and requires fresh physical QR pairing.
