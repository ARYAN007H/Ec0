/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * TOFU peer key pinning store and single-use QR pairing coordinator
 * (docs/engine/design.md §3.1, §7, Amendment 3).
 */
package ec0.core.engine.crypto

import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineEncoding
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.EngineIdentity
import ec0.core.engine.PairingQrPayload
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap

class KeyMismatchException(
    val deviceId: String,
    message: String,
) : GeneralSecurityException(message)

enum class TrustLevel {
    /** Pinned via verified QR scan (`ec0://pair` + ephemeral-bound `pairing_proof`). */
    TRUSTED_QR,

    /** Pinned via Trust-On-First-Use (8-character verification badge confirmation). */
    TOFU_PINNED,
}

data class PinnedPeer(
    val deviceId: String,
    val publicKeyRaw: ByteArray,
    val alias: String,
    val trustLevel: TrustLevel,
    val pinnedAtMs: Long,
) {
    init {
        require(publicKeyRaw.size == EngineConstants.ED25519_KEY_BYTES)
        require(EngineIdentity.verifyDeviceId(deviceId, publicKeyRaw)) {
            "PinnedPeer deviceId does not match SHA-256(publicKeyRaw)"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PinnedPeer) return false
        return deviceId == other.deviceId &&
            EngineEncoding.constantTimeEquals(publicKeyRaw, other.publicKeyRaw) &&
            alias == other.alias &&
            trustLevel == other.trustLevel &&
            pinnedAtMs == other.pinnedAtMs
    }

    override fun hashCode(): Int = deviceId.hashCode()
}

/**
 * Persistent or in-memory store of pinned peer Ed25519 identities.
 * Enforces the strict key-pinning invariant: once a `deviceId` (or peer entry) is
 * pinned, any connection presenting a different public key throws [KeyMismatchException]
 * unless [unpair] is explicitly called.
 */
interface PinStore {
    fun get(deviceId: String): PinnedPeer?
    fun all(): List<PinnedPeer>
    fun allowsAutoTofu(): Boolean = true
    fun verifyOrPin(
        deviceId: String,
        publicKeyRaw: ByteArray,
        alias: String,
        trustLevel: TrustLevel,
        nowMs: Long = System.currentTimeMillis(),
    ): PinnedPeer

    fun unpair(deviceId: String): Boolean
}

class InMemoryPinStore(
    private val allowAutoTofuOnUnknownPeer: Boolean = true,
) : PinStore {
    private val peers = ConcurrentHashMap<String, PinnedPeer>()

    override fun get(deviceId: String): PinnedPeer? = peers[deviceId]

    override fun allowsAutoTofu(): Boolean = allowAutoTofuOnUnknownPeer

    override fun all(): List<PinnedPeer> = peers.values.sortedBy { it.alias }

    /**
     * Checks [deviceId] and [publicKeyRaw] against the pin store.
     * - If `deviceId` does not match `SHA-256(publicKeyRaw)`, throws [KeyMismatchException].
     * - If `deviceId` is already pinned with a different key, throws [KeyMismatchException].
     * - If `deviceId` is unknown and (`trustLevel == TRUSTED_QR` or [allowAutoTofuOnUnknownPeer]),
     *   pins and returns the new [PinnedPeer].
     */
    override fun verifyOrPin(
        deviceId: String,
        publicKeyRaw: ByteArray,
        alias: String,
        trustLevel: TrustLevel,
        nowMs: Long,
    ): PinnedPeer {
        if (publicKeyRaw.size != EngineConstants.ED25519_KEY_BYTES ||
            !EngineIdentity.verifyDeviceId(deviceId, publicKeyRaw)
        ) {
            throw KeyMismatchException(
                deviceId = deviceId,
                message = "Presented Ed25519 public key does not match claimed deviceId '$deviceId'",
            )
        }

        val existing = peers[deviceId]
        if (existing != null) {
            if (!EngineEncoding.constantTimeEquals(existing.publicKeyRaw, publicKeyRaw)) {
                throw KeyMismatchException(
                    deviceId = deviceId,
                    message = "Pinned Ed25519 key mismatch for deviceId '$deviceId'",
                )
            }
            // Upgrade TOFU -> TRUSTED_QR or update alias if changed
            val updatedTrust = if (existing.trustLevel == TrustLevel.TRUSTED_QR) {
                TrustLevel.TRUSTED_QR
            } else {
                trustLevel
            }
            val updated = existing.copy(alias = alias, trustLevel = updatedTrust)
            peers[deviceId] = updated
            return updated
        }

        if (trustLevel != TrustLevel.TRUSTED_QR && !allowAutoTofuOnUnknownPeer) {
            throw KeyMismatchException(
                deviceId = deviceId,
                message = "Unknown peer '$deviceId' requires explicit pairing or QR scan",
            )
        }

        val pinned = PinnedPeer(
            deviceId = deviceId,
            publicKeyRaw = publicKeyRaw.copyOf(),
            alias = alias,
            trustLevel = trustLevel,
            pinnedAtMs = nowMs,
        )
        peers[deviceId] = pinned
        return pinned
    }

    override fun unpair(deviceId: String): Boolean = peers.remove(deviceId) != null
}

/**
 * Coordinates QR pairing URI generation, single-use QR nonce lifecycle (`120 s` TTL),
 * and ephemeral-bound `pairing_proof` verification (`docs/engine/design.md` §3.1).
 */
class PairingCoordinator(
    private val identity: Ed25519KeyPair,
    val pinStore: PinStore = InMemoryPinStore(),
    private val qrNonceTtlMs: Long = EngineConstants.QR_NONCE_TTL_MS,
) {
    private val pairingLog = java.util.logging.Logger.getLogger("ec0.engine.pairing")

    private data class ActiveQrToken(
        val nonce: ByteArray,
        val createdAtMs: Long,
    )

    private val activeTokens = ConcurrentHashMap<String, ActiveQrToken>()

    /**
     * Generates a fresh [PairingQrPayload] with a single-use 16-byte random nonce
     * valid for [qrNonceTtlMs] (`120 s`).
     */
    fun generateQrPayload(
        alias: String,
        port: Int = EngineConstants.PRIMARY_PORT,
        ips: List<String> = emptyList(),
        nonceOverride: ByteArray? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): PairingQrPayload {
        purgeExpiredTokens(nowMs)
        val nonce = nonceOverride?.copyOf() ?: X25519Handshake.randomNonce16()
        val payload = PairingQrPayload(
            version = EngineConstants.PROTOCOL_VERSION,
            deviceId = identity.deviceId,
            publicKeyRaw = identity.publicKeyRaw,
            alias = alias,
            nonce = nonce,
            port = port,
            ips = ips,
        )
        activeTokens[nonce.toHex()] = ActiveQrToken(nonce = nonce, createdAtMs = nowMs)
        return payload
    }

    /**
     * Scanning side: validates a scanned `ec0://pair?...` URI, pins the Responder in
     * [pinStore] as [TrustLevel.TRUSTED_QR], and returns the parsed [PairingQrPayload].
     */
    fun acceptScannedQrUri(
        uri: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PairingQrPayload {
        val payload = PairingQrPayload.parseUri(uri)
        pinStore.verifyOrPin(
            deviceId = payload.deviceId,
            publicKeyRaw = payload.publicKeyRaw,
            alias = payload.alias,
            trustLevel = TrustLevel.TRUSTED_QR,
            nowMs = nowMs,
        )
        return payload
    }

    /**
     * Two-phase Responder authorization (prevents pin-poisoning / QR token burn before proof
     * of Ed25519 private-key possession):
     *  - Phase 1 (called on `CLIENT_HELLO`): validates the QR `pairing_proof` OR verifies the
     *    peer is permitted by [pinStore] without mutating [pinStore] or consuming the QR token.
     *  - Phase 2 (returned lambda, called ONLY after `CLIENT_AUTH` Ed25519 signature verifies):
     *    atomically consumes the single-use QR token and commits the peer pin.
     */
    fun prepareIncomingClientHello(
        clientDeviceId: String,
        ikPubRaw32: ByteArray,
        epkIRaw32: ByteArray,
        clientAlias: String,
        pairingProofHex: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): () -> PinnedPeer {
        purgeExpiredTokens(nowMs)
        if (ikPubRaw32.size != EngineConstants.ED25519_KEY_BYTES ||
            !EngineIdentity.verifyDeviceId(clientDeviceId, ikPubRaw32)
        ) {
            throw KeyMismatchException(
                deviceId = clientDeviceId,
                message = "Presented Ed25519 public key does not match claimed deviceId '$clientDeviceId'",
            )
        }
        val existing = pinStore.get(clientDeviceId)
        if (existing != null && !EngineEncoding.constantTimeEquals(existing.publicKeyRaw, ikPubRaw32)) {
            throw KeyMismatchException(
                deviceId = clientDeviceId,
                message = "Pinned Ed25519 key mismatch for deviceId '$clientDeviceId'",
            )
        }

        if (pairingProofHex != null) {
            val matchedHex = activeTokens.entries.firstOrNull { (_, token) ->
                EngineIdentity.verifyPairingProof(
                    proofHex = pairingProofHex,
                    nonceQr16 = token.nonce,
                    ikPubRaw32 = ikPubRaw32,
                    rkPubRaw32 = identity.publicKeyRaw,
                    epkIRaw32 = epkIRaw32,
                )
            }?.key
                ?: throw HandshakeSecurityException(
                    "Invalid or expired ephemeral-bound QR pairing_proof from '$clientDeviceId'",
                )
            return {
                val removed = activeTokens.remove(matchedHex)
                    ?: throw HandshakeSecurityException(
                        "QR pairing token already consumed or expired before CLIENT_AUTH for '$clientDeviceId'",
                    )
                if (nowMs - removed.createdAtMs > qrNonceTtlMs) {
                    throw HandshakeSecurityException("QR pairing token expired before CLIENT_AUTH")
                }
                val pinned = pinStore.verifyOrPin(
                    deviceId = clientDeviceId,
                    publicKeyRaw = ikPubRaw32,
                    alias = clientAlias,
                    trustLevel = TrustLevel.TRUSTED_QR,
                    nowMs = nowMs,
                )
                pairingLog.info(
                    "Paired incoming peer after CLIENT_AUTH verification: alias=$clientAlias deviceId=$clientDeviceId trust=TRUSTED_QR",
                )
                pinned
            }
        }

        // No QR proof: reject immediately if peer is not already pinned and TOFU is disabled
        if (existing == null && !pinStore.allowsAutoTofu()) {
            throw HandshakeSecurityException(
                "Unknown peer '$clientDeviceId' rejected (QR pairing required)",
            )
        }
        return {
            pinStore.verifyOrPin(
                deviceId = clientDeviceId,
                publicKeyRaw = ikPubRaw32,
                alias = clientAlias,
                trustLevel = TrustLevel.TOFU_PINNED,
                nowMs = nowMs,
            )
        }
    }

    /**
     * Responder side: authorizes an incoming `CLIENT_HELLO` immediately (legacy single-step
     * entrypoint preserved for existing unit tests). New session paths should prefer
     * [prepareIncomingClientHello] so pins commit only after `CLIENT_AUTH` Ed25519 verification.
     */
    fun authorizeIncomingClientHello(
        clientDeviceId: String,
        ikPubRaw32: ByteArray,
        epkIRaw32: ByteArray,
        clientAlias: String,
        pairingProofHex: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): PinnedPeer = prepareIncomingClientHello(
        clientDeviceId = clientDeviceId,
        ikPubRaw32 = ikPubRaw32,
        epkIRaw32 = epkIRaw32,
        clientAlias = clientAlias,
        pairingProofHex = pairingProofHex,
        nowMs = nowMs,
    ).invoke()

    private fun purgeExpiredTokens(nowMs: Long) {
        val iter = activeTokens.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowMs - entry.value.createdAtMs > qrNonceTtlMs) {
                iter.remove()
            }
        }
    }
}
