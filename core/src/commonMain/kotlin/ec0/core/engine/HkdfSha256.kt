/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure-Kotlin RFC 2104 HMAC-SHA256 and RFC 5869 HKDF-SHA256 in commonMain,
 * built over ec0.core.kdeconnect.Sha256 (FIPS 180-4).
 *
 * Also implements the normative ec0-engine session key derivation schedule
 * (docs/engine/design.md §3.4):
 *   salt = nonce_I (16B) || nonce_R (16B)
 *   ikm  = Z (32B X25519 shared secret)
 *   info = "ec0-v1-session" (14B) || ik_pub (32B) || rk_pub (32B) || epk_I (32B) || epk_R (32B)
 *   OKM  = 96 bytes -> [0..32) kInitToResp, [32..64) kRespToInit, [64..96) sessionId
 */
package ec0.core.engine

import ec0.core.engine.nativebridge.NativeAccelerator
import ec0.core.kdeconnect.Sha256

data class SessionKeyMaterial(
    val kInitToResp: ByteArray,
    val kRespToInit: ByteArray,
    val sessionId: ByteArray,
    val prk: ByteArray,
) {
    init {
        require(kInitToResp.size == EngineConstants.SESSION_KEY_BYTES)
        require(kRespToInit.size == EngineConstants.SESSION_KEY_BYTES)
        require(sessionId.size == EngineConstants.SESSION_ID_BYTES)
        require(prk.size == HkdfSha256.HASH_LEN)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SessionKeyMaterial) return false
        return EngineEncoding.constantTimeEquals(kInitToResp, other.kInitToResp) &&
            EngineEncoding.constantTimeEquals(kRespToInit, other.kRespToInit) &&
            EngineEncoding.constantTimeEquals(sessionId, other.sessionId) &&
            EngineEncoding.constantTimeEquals(prk, other.prk)
    }

    override fun hashCode(): Int = sessionId.contentHashCode()
}

object HkdfSha256 {
    const val HASH_LEN: Int = 32
    private const val BLOCK_SIZE: Int = 64
    private const val MAX_OKM_LEN: Int = 255 * HASH_LEN

    /** RFC 2104 HMAC-SHA256 over pure-Kotlin Sha256. */
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val normalizedKey = if (key.size > BLOCK_SIZE) Sha256.digest(key) else key
        val kPad = ByteArray(BLOCK_SIZE)
        normalizedKey.copyInto(kPad)

        val ipad = ByteArray(BLOCK_SIZE) { i -> (kPad[i].toInt() xor 0x36).toByte() }
        val opad = ByteArray(BLOCK_SIZE) { i -> (kPad[i].toInt() xor 0x5c).toByte() }

        val innerInput = ByteArray(BLOCK_SIZE + data.size)
        ipad.copyInto(innerInput, destinationOffset = 0)
        data.copyInto(innerInput, destinationOffset = BLOCK_SIZE)
        val innerHash = Sha256.digest(innerInput)

        val outerInput = ByteArray(BLOCK_SIZE + HASH_LEN)
        opad.copyInto(outerInput, destinationOffset = 0)
        innerHash.copyInto(outerInput, destinationOffset = BLOCK_SIZE)
        return Sha256.digest(outerInput)
    }

    /**
     * RFC 5869 §2.2 `HKDF-Extract(salt, IKM) -> PRK`.
     * If [salt] is empty, defaults to [HASH_LEN] zero bytes per RFC 5869 §2.2.
     */
    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        if (NativeAccelerator.isNativeAvailable) {
            NativeAccelerator.hkdfSha256Extract(salt, ikm)?.let { return it }
        }
        return extractKotlin(salt, ikm)
    }

    internal fun extractKotlin(salt: ByteArray, ikm: ByteArray): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_LEN) else salt
        return hmacSha256(effectiveSalt, ikm)
    }

    /**
     * RFC 5869 §2.3 `HKDF-Expand(PRK, info, L) -> OKM`.
     */
    fun expand(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        require(prk.size >= HASH_LEN) { "PRK must be at least $HASH_LEN bytes (got ${prk.size})" }
        require(outLen in 1..MAX_OKM_LEN) { "Invalid HKDF output length: $outLen" }
        if (NativeAccelerator.isNativeAvailable) {
            NativeAccelerator.hkdfSha256Expand(prk, info, outLen)?.let { return it }
        }
        return expandKotlin(prk, info, outLen)
    }

    internal fun expandKotlin(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        val out = ByteArray(outLen)
        var t = ByteArray(0)
        var generated = 0
        var counter = 1
        while (generated < outLen) {
            val hmacInput = ByteArray(t.size + info.size + 1)
            t.copyInto(hmacInput, destinationOffset = 0)
            info.copyInto(hmacInput, destinationOffset = t.size)
            hmacInput[t.size + info.size] = counter.toByte()
            t = hmacSha256(prk, hmacInput)
            val copyLen = minOf(HASH_LEN, outLen - generated)
            t.copyInto(out, destinationOffset = generated, startIndex = 0, endIndex = copyLen)
            generated += copyLen
            counter++
        }
        return out
    }

    /** Combined RFC 5869 Extract + Expand. */
    fun deriveKey(salt: ByteArray, ikm: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        val prk = extract(salt, ikm)
        return expand(prk, info, outLen)
    }

    /** Alias for [deriveKey] with `length` parameter name. */
    fun extractAndExpand(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray =
        deriveKey(salt = salt, ikm = ikm, info = info, outLen = length)

    /**
     * Normative `ec0-engine` session key derivation (`docs/engine/design.md` §3.4).
     */
    fun deriveSessionKeys(
        sharedSecretZ: ByteArray,
        nonceI: ByteArray,
        nonceR: ByteArray,
        ikPubRaw: ByteArray,
        rkPubRaw: ByteArray,
        epkIRaw: ByteArray,
        epkRRaw: ByteArray,
    ): SessionKeyMaterial {
        require(sharedSecretZ.size == EngineConstants.X25519_KEY_BYTES) { "Z must be 32 bytes" }
        require(!sharedSecretZ.all { it == 0.toByte() }) { "All-zero X25519 shared secret rejected" }
        require(nonceI.size == EngineConstants.HANDSHAKE_NONCE_BYTES) { "nonce_I must be 16 bytes" }
        require(nonceR.size == EngineConstants.HANDSHAKE_NONCE_BYTES) { "nonce_R must be 16 bytes" }
        require(ikPubRaw.size == EngineConstants.ED25519_KEY_BYTES) { "ik_pub must be 32 bytes" }
        require(rkPubRaw.size == EngineConstants.ED25519_KEY_BYTES) { "rk_pub must be 32 bytes" }
        require(epkIRaw.size == EngineConstants.X25519_KEY_BYTES) { "epk_I must be 32 bytes" }
        require(epkRRaw.size == EngineConstants.X25519_KEY_BYTES) { "epk_R must be 32 bytes" }

        val salt = ByteArray(32)
        nonceI.copyInto(salt, destinationOffset = 0)
        nonceR.copyInto(salt, destinationOffset = 16)

        val tagBytes = EngineConstants.SESSION_INFO_TAG.encodeToByteArray() // 14 bytes
        val info = ByteArray(tagBytes.size + 128) // 142 bytes total
        var offset = 0
        tagBytes.copyInto(info, offset); offset += tagBytes.size
        ikPubRaw.copyInto(info, offset); offset += 32
        rkPubRaw.copyInto(info, offset); offset += 32
        epkIRaw.copyInto(info, offset); offset += 32
        epkRRaw.copyInto(info, offset)

        val prk = extract(salt, sharedSecretZ)
        val okm = expand(prk, info, 96)
        return SessionKeyMaterial(
            kInitToResp = okm.copyOfRange(0, 32),
            kRespToInit = okm.copyOfRange(32, 64),
            sessionId = okm.copyOfRange(64, 96),
            prk = prk,
        )
    }

    /**
     * Hybrid Post-Quantum session key derivation combining RFC 7748 X25519
     * (`sharedSecretZ`, 32B) with NIST FIPS 203 ML-KEM-768 (`pqcSharedSecret`, 32B)
     * and full transcript commitment `pqcTranscriptHash = SHA-256("ec0-pqc-mlkem768-v1" || ek || ct)`:
     *   `salt = nonce_I (16B) || nonce_R (16B)`
     *   `ikm  = sharedSecretZ (32B) || pqcSharedSecret (32B)`
     *   `info = "ec0-v1-session-pq" || ik_pub (32B) || rk_pub (32B) || epk_I (32B) || epk_R (32B) || pqcTranscriptHash (32B)`
     *
     * Provides "Harvest Now, Decrypt Later" resistance: session confidentiality holds
     * as long as EITHER X25519 OR ML-KEM-768 remains secure.
     */
    fun deriveHybridPostQuantumSessionKeys(
        sharedSecretZ: ByteArray,
        pqcSharedSecret: ByteArray,
        pqcTranscriptHash: ByteArray,
        nonceI: ByteArray,
        nonceR: ByteArray,
        ikPubRaw: ByteArray,
        rkPubRaw: ByteArray,
        epkIRaw: ByteArray,
        epkRRaw: ByteArray,
    ): SessionKeyMaterial {
        require(sharedSecretZ.size == EngineConstants.X25519_KEY_BYTES) { "Z must be 32 bytes" }
        require(!sharedSecretZ.all { it == 0.toByte() }) { "All-zero X25519 shared secret rejected" }
        require(pqcSharedSecret.size == EngineConstants.ML_KEM_768_SS_BYTES) { "ML-KEM-768 shared secret must be 32 bytes" }
        require(!pqcSharedSecret.all { it == 0.toByte() }) { "All-zero ML-KEM-768 shared secret rejected" }
        require(pqcTranscriptHash.size == HASH_LEN) { "pqcTranscriptHash must be 32 bytes" }
        require(nonceI.size == EngineConstants.HANDSHAKE_NONCE_BYTES) { "nonce_I must be 16 bytes" }
        require(nonceR.size == EngineConstants.HANDSHAKE_NONCE_BYTES) { "nonce_R must be 16 bytes" }
        require(ikPubRaw.size == EngineConstants.ED25519_KEY_BYTES) { "ik_pub must be 32 bytes" }
        require(rkPubRaw.size == EngineConstants.ED25519_KEY_BYTES) { "rk_pub must be 32 bytes" }
        require(epkIRaw.size == EngineConstants.X25519_KEY_BYTES) { "epk_I must be 32 bytes" }
        require(epkRRaw.size == EngineConstants.X25519_KEY_BYTES) { "epk_R must be 32 bytes" }

        val salt = ByteArray(32)
        nonceI.copyInto(salt, destinationOffset = 0)
        nonceR.copyInto(salt, destinationOffset = 16)

        val combinedIkm = ByteArray(64)
        sharedSecretZ.copyInto(combinedIkm, destinationOffset = 0)
        pqcSharedSecret.copyInto(combinedIkm, destinationOffset = 32)

        val tagBytes = EngineConstants.SESSION_PQ_INFO_TAG.encodeToByteArray()
        val info = ByteArray(tagBytes.size + 160)
        var offset = 0
        tagBytes.copyInto(info, offset); offset += tagBytes.size
        ikPubRaw.copyInto(info, offset); offset += 32
        rkPubRaw.copyInto(info, offset); offset += 32
        epkIRaw.copyInto(info, offset); offset += 32
        epkRRaw.copyInto(info, offset); offset += 32
        pqcTranscriptHash.copyInto(info, offset)

        return try {
            val prk = extract(salt, combinedIkm)
            val okm = expand(prk, info, 96)
            SessionKeyMaterial(
                kInitToResp = okm.copyOfRange(0, 32),
                kRespToInit = okm.copyOfRange(32, 64),
                sessionId = okm.copyOfRange(64, 96),
                prk = prk,
            )
        } finally {
            combinedIkm.fill(0)
        }
    }

    /**
     * Computes a role-symmetric 16-digit human-verifiable Safety Number (SAS)
     * formatted as `"XXXX · XXXX · XXXX · XXXX"` bound to both Ed25519 identity
     * keys, the session ID, and whether Post-Quantum ML-KEM-768 was negotiated.
     * Both Initiator and Responder compute the exact same digits.
     */
    fun computeSafetyNumber(
        localPubRaw32: ByteArray,
        peerPubRaw32: ByteArray,
        sessionId32: ByteArray,
        postQuantum: Boolean,
    ): String {
        require(localPubRaw32.size == EngineConstants.ED25519_KEY_BYTES)
        require(peerPubRaw32.size == EngineConstants.ED25519_KEY_BYTES)
        require(sessionId32.size == EngineConstants.SESSION_ID_BYTES)
        if (NativeAccelerator.isNativeAvailable) {
            NativeAccelerator.computeSafetyNumber(
                localPub32 = localPubRaw32,
                peerPub32 = peerPubRaw32,
                sessionId32 = sessionId32,
                postQuantum = postQuantum,
            )?.let { return it }
        }
        val firstIsLocal = compareUnsignedLex(localPubRaw32, peerPubRaw32) <= 0
        val k1 = if (firstIsLocal) localPubRaw32 else peerPubRaw32
        val k2 = if (firstIsLocal) peerPubRaw32 else localPubRaw32
        val tag = EngineConstants.SAFETY_NUMBER_TAG.encodeToByteArray()
        val preimage = ByteArray(tag.size + 1 + 32 + 32 + 32)
        var off = 0
        tag.copyInto(preimage, off); off += tag.size
        preimage[off++] = if (postQuantum) 1.toByte() else 0.toByte()
        k1.copyInto(preimage, off); off += 32
        k2.copyInto(preimage, off); off += 32
        sessionId32.copyInto(preimage, off)
        val digest = Sha256.digest(preimage)
        val groups = (0 until 4).map { idx ->
            val base = idx * 4
            val v = ((digest[base].toInt() and 0x7f) shl 24) or
                ((digest[base + 1].toInt() and 0xff) shl 16) or
                ((digest[base + 2].toInt() and 0xff) shl 8) or
                (digest[base + 3].toInt() and 0xff)
            (v % 10_000).toString().padStart(4, '0')
        }
        return groups.joinToString(" · ")
    }

    /**
     * Computes a deterministic, role-symmetric 16-digit Identity Safety Number
     * (`"XXXX · XXXX · XXXX · XXXX"`) bound strictly to the two pinned Ed25519
     * identity public keys (`min(pubA, pubB) || max(pubA, pubB)`).
     *
     * Unlike ephemeral session-ID digests, this fingerprint stays 100% identical
     * on phone and desktop across silent TCP/Wi-Fi reconnects (Signal-style
     * Contact Key Verification) so both devices always display the exact same digits.
     */
    fun computeIdentitySafetyNumber(
        localPubRaw32: ByteArray,
        peerPubRaw32: ByteArray,
    ): String {
        require(localPubRaw32.size == EngineConstants.ED25519_KEY_BYTES)
        require(peerPubRaw32.size == EngineConstants.ED25519_KEY_BYTES)
        if (NativeAccelerator.isNativeAvailable) {
            NativeAccelerator.computeIdentitySafetyNumber(localPubRaw32, peerPubRaw32)?.let { return it }
        }
        val firstIsLocal = compareUnsignedLex(localPubRaw32, peerPubRaw32) <= 0
        val k1 = if (firstIsLocal) localPubRaw32 else peerPubRaw32
        val k2 = if (firstIsLocal) peerPubRaw32 else localPubRaw32
        val tag = "ec0-identity-safety-number-v1".encodeToByteArray()
        val preimage = ByteArray(tag.size + 32 + 32)
        tag.copyInto(preimage, 0)
        k1.copyInto(preimage, tag.size)
        k2.copyInto(preimage, tag.size + 32)
        val digest = Sha256.digest(preimage)
        val groups = (0 until 4).map { idx ->
            val base = idx * 4
            val v = ((digest[base].toInt() and 0x7f) shl 24) or
                ((digest[base + 1].toInt() and 0xff) shl 16) or
                ((digest[base + 2].toInt() and 0xff) shl 8) or
                (digest[base + 3].toInt() and 0xff)
            (v % 10_000).toString().padStart(4, '0')
        }
        return groups.joinToString(" · ")
    }

    private fun compareUnsignedLex(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val ai = a[i].toInt() and 0xff
            val bi = b[i].toInt() and 0xff
            if (ai != bi) return ai - bi
        }
        return 0
    }

    const val BULK_LANE_INFO_TAG: String = "ec0-v1-bulk-lane"

    /**
     * Derives a dedicated 32-byte ChaCha20-Poly1305 subkey for a parallel bulk
     * transfer lane bound to an authenticated session's [prk] and [sessionId]:
     *   `K_bulk = HKDF-Expand(PRK, "ec0-v1-bulk-lane" || sessionId_32B, 32)`
     */
    fun deriveBulkLaneKey(prk: ByteArray, sessionId: ByteArray): ByteArray {
        require(prk.size == HASH_LEN) { "PRK must be $HASH_LEN bytes (got ${prk.size})" }
        require(sessionId.size == EngineConstants.SESSION_ID_BYTES) {
            "sessionId must be ${EngineConstants.SESSION_ID_BYTES} bytes (got ${sessionId.size})"
        }
        val tagBytes = BULK_LANE_INFO_TAG.encodeToByteArray()
        val info = ByteArray(tagBytes.size + sessionId.size)
        tagBytes.copyInto(info, 0)
        sessionId.copyInto(info, tagBytes.size)
        return expand(prk, info, EngineConstants.SESSION_KEY_BYTES)
    }

    /**
     * Rotates session keys forward (`KEY_UPDATE` frame `0x04`) for long-lived background
     * daemon sessions (`epoch >= 1`):
     *   `PRK_{n+1} = HKDF-Extract(salt = sessionId, IKM = PRK_n)`
     *   `OKM       = HKDF-Expand(PRK_{n+1}, "ec0-v1-rekey" || sessionId || epoch_be4, 64)`
     * Preserves the immutable 32-byte `sessionId` while replacing `kInitToResp`,
     * `kRespToInit`, and `prk` so old keys can be zeroized.
     */
    fun deriveRekeyedSessionKeys(
        current: SessionKeyMaterial,
        epoch: Int,
    ): SessionKeyMaterial {
        require(epoch >= 1) { "Re-key epoch must be >= 1 (got $epoch)" }
        val nextPrk = extract(salt = current.sessionId, ikm = current.prk)
        val tagBytes = EngineConstants.REKEY_INFO_TAG.encodeToByteArray()
        val info = ByteArray(tagBytes.size + current.sessionId.size + 4)
        tagBytes.copyInto(info, 0)
        current.sessionId.copyInto(info, tagBytes.size)
        val epochOffset = tagBytes.size + current.sessionId.size
        info[epochOffset] = (epoch ushr 24).toByte()
        info[epochOffset + 1] = (epoch ushr 16).toByte()
        info[epochOffset + 2] = (epoch ushr 8).toByte()
        info[epochOffset + 3] = epoch.toByte()

        val okm = expand(nextPrk, info, 64)
        return SessionKeyMaterial(
            kInitToResp = okm.copyOfRange(0, 32),
            kRespToInit = okm.copyOfRange(32, 64),
            sessionId = current.sessionId.copyOf(),
            prk = nextPrk,
        )
    }
}
