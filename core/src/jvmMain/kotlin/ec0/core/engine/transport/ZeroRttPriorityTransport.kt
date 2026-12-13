/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * 0-RTT Session Resumption Tickets + Multiplexed Priority Lane Scheduler:
 *   - Wire-compatible with Rust `ec0-crypto` `seal_zero_rtt_ticket` / `open_zero_rtt_ticket`
 *     (ChaCha20-Poly1305 AEAD, AAD `"ec0-0rtt-ticket-v1"`, single-use anti-replay window,
 *     HKDF-SHA256 early-data key derivation).
 *   - 3-lane priority multiplexer (`CONTROL_HIGH` > `INPUT_REALTIME` > `BULK_FILE`) with
 *     anti-starvation fair quota so bulk file transfers never head-of-line block clipboard
 *     or 60 Hz Universal Control input.
 */
package ec0.core.engine.transport

import ec0.core.engine.EngineEncoding
import ec0.core.engine.EngineEncoding.decodeHex
import ec0.core.engine.HkdfSha256
import ec0.core.engine.crypto.AeadFrameCodec
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ZeroRttTicketData(
    val ticketIdHex: String,
    val peerDeviceIdHashHex: String,
    val epoch: Int,
    val expiresAtMs: Long,
    val resumePsk32: ByteArray,
)

data class SealedZeroRttTicket(
    val ticketIdHex: String,
    val wireBytes: ByteArray,
    val expiresAtMs: Long,
)

/**
 * Authenticated 0-RTT fast-resume ticket issuer/verifier with bounded single-use
 * anti-replay cache and HKDF-SHA256 early-data key derivation.
 */
class ZeroRttResumptionManager(
    private val issuerSecret32: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) },
    private val maxReplayEntries: Int = 512,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val rng = SecureRandom()
    private val consumedTicketIds = ConcurrentHashMap<String, Long>()

    init {
        require(issuerSecret32.size == 32) { "issuerSecret32 must be 32 bytes" }
    }

    fun issueTicket(
        peerDeviceId: String,
        epoch: Int,
        resumePsk32: ByteArray = ByteArray(32).also { rng.nextBytes(it) },
        ttlMs: Long = DEFAULT_TTL_MS,
    ): SealedZeroRttTicket {
        require(resumePsk32.size == 32) { "resumePsk32 must be 32 bytes" }
        val boundedTtl = ttlMs.coerceIn(5_000L, MAX_TTL_MS)
        val expiresAtMs = clockMs() + boundedTtl
        val ticketId = ByteArray(16).also { rng.nextBytes(it) }
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val peerHash = sha256(peerDeviceId.trim().lowercase().encodeToByteArray())

        val plain = ByteBuffer.allocate(PLAIN_LEN)
            .put(ticketId)
            .put(peerHash)
            .putInt(epoch)
            .putLong(expiresAtMs)
            .put(resumePsk32)
            .array()

        val ciphertextWithTag = AeadFrameCodec.encryptRaw(
            key32 = issuerSecret32,
            nonce12 = nonce,
            aad = TICKET_AAD,
            plaintext = plain,
        )
        plain.fill(0)

        val wire = ByteArray(12 + ciphertextWithTag.size)
        System.arraycopy(nonce, 0, wire, 0, 12)
        System.arraycopy(ciphertextWithTag, 0, wire, 12, ciphertextWithTag.size)
        return SealedZeroRttTicket(
            ticketIdHex = EngineEncoding.encodeHex(ticketId),
            wireBytes = wire,
            expiresAtMs = expiresAtMs,
        )
    }

    /**
     * Authenticates a sealed 0-RTT ticket, verifies peer identity and TTL, and consumes
     * its 16-byte ticket ID in the anti-replay cache so a ticket can never be used twice.
     */
    fun verifyAndConsumeTicket(
        wireBytes: ByteArray,
        expectedPeerDeviceId: String,
    ): ZeroRttTicketData? {
        if (wireBytes.size != EXPECTED_WIRE_LEN) return null
        val now = clockMs()
        pruneExpired(now)

        val nonce = wireBytes.copyOfRange(0, 12)
        val ctWithTag = wireBytes.copyOfRange(12, wireBytes.size)
        val plain = runCatching {
            AeadFrameCodec.decryptRaw(
                key32 = issuerSecret32,
                nonce12 = nonce,
                aad = TICKET_AAD,
                ciphertextWithTag = ctWithTag,
            )
        }.getOrNull() ?: return null

        if (plain.size != PLAIN_LEN) {
            plain.fill(0)
            return null
        }

        val buf = ByteBuffer.wrap(plain)
        val ticketId = ByteArray(16).also { buf.get(it) }
        val peerHash = ByteArray(32).also { buf.get(it) }
        val epoch = buf.int
        val expiresAtMs = buf.long
        val psk = ByteArray(32).also { buf.get(it) }
        plain.fill(0)

        val expectedPeerHash = sha256(expectedPeerDeviceId.trim().lowercase().encodeToByteArray())
        if (!EngineEncoding.constantTimeEquals(peerHash, expectedPeerHash) || now >= expiresAtMs) {
            psk.fill(0)
            return null
        }

        val ticketIdHex = EngineEncoding.encodeHex(ticketId)
        if (consumedTicketIds.containsKey(ticketIdHex)) {
            psk.fill(0)
            return null
        }
        // Fail closed when full of unexpired tickets: never evict an unexpired entry and open a replay window.
        if (consumedTicketIds.size >= maxReplayEntries) {
            psk.fill(0)
            return null
        }
        val previous = consumedTicketIds.putIfAbsent(ticketIdHex, expiresAtMs)
        if (previous != null) {
            psk.fill(0)
            return null
        }

        return ZeroRttTicketData(
            ticketIdHex = ticketIdHex,
            peerDeviceIdHashHex = EngineEncoding.encodeHex(peerHash),
            epoch = epoch,
            expiresAtMs = expiresAtMs,
            resumePsk32 = psk,
        )
    }

    /** Derives a 32-byte early-data AEAD key bound to the single-use ticket ID. */
    fun deriveEarlyDataKey(
        resumePsk32: ByteArray,
        ticketIdHex: String,
        context: String = "ec0-early-v1",
    ): ByteArray {
        require(resumePsk32.size == 32) { "resumePsk32 must be 32 bytes" }
        val salt = ticketIdHex.decodeHex()
        return HkdfSha256.deriveKey(
            ikm = resumePsk32,
            salt = salt,
            info = context.encodeToByteArray(),
            outLen = 32,
        )
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun pruneExpired(nowMs: Long) {
        consumedTicketIds.entries.removeIf { it.value <= nowMs }
    }

    companion object {
        val TICKET_AAD: ByteArray = "ec0-0rtt-ticket-v1".encodeToByteArray()
        const val PLAIN_LEN: Int = 92
        const val EXPECTED_WIRE_LEN: Int = 12 + PLAIN_LEN + 16
        const val DEFAULT_TTL_MS: Long = 120_000L
        const val MAX_TTL_MS: Long = 600_000L
    }
}

enum class OutboundFramePriority(val rank: Int) {
    /** Clipboard sync, 2FA, Focus/DND, calls, 0-RTT control. */
    CONTROL_HIGH(0),
    /** 60 Hz Universal Control cursor/keyboard and edge-drag handoff signals. */
    INPUT_REALTIME(1),
    /** 64 KiB file chunks and background media uploads. */
    BULK_FILE(2),
}

data class PrioritizedOutboundFrame<T>(
    val priority: OutboundFramePriority,
    val payload: T,
    val enqueuedAtMs: Long,
)

data class PriorityMultiplexerStats(
    val controlQueued: Int,
    val inputQueued: Int,
    val bulkQueued: Int,
    val dispatchedControl: Long,
    val dispatchedInput: Long,
    val dispatchedBulk: Long,
)

/**
 * QUIC-inspired priority lane scheduler that eliminates head-of-line blocking:
 * `CONTROL_HIGH` and `INPUT_REALTIME` frames preempt queued `BULK_FILE` chunks,
 * while a bounded consecutive high-priority burst cap prevents bulk starvation.
 */
class PriorityFrameMultiplexer<T>(
    private val maxHighPriorityBurstBeforeBulk: Int = 8,
    private val maxPerLaneCapacity: Int = 2_048,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = ReentrantLock()
    private val controlLane = ArrayDeque<PrioritizedOutboundFrame<T>>()
    private val inputLane = ArrayDeque<PrioritizedOutboundFrame<T>>()
    private val bulkLane = ArrayDeque<PrioritizedOutboundFrame<T>>()

    private var consecutiveHighPriorityDispatches = 0
    private var dispatchedControl = 0L
    private var dispatchedInput = 0L
    private var dispatchedBulk = 0L

    fun enqueue(priority: OutboundFramePriority, payload: T): Boolean = lock.withLock {
        val target = when (priority) {
            OutboundFramePriority.CONTROL_HIGH -> controlLane
            OutboundFramePriority.INPUT_REALTIME -> inputLane
            OutboundFramePriority.BULK_FILE -> bulkLane
        }
        if (target.size >= maxPerLaneCapacity) {
            // For realtime input under saturation, drop oldest stale delta rather than stalling.
            if (priority == OutboundFramePriority.INPUT_REALTIME) {
                target.pollFirst()
            } else {
                return false
            }
        }
        target.addLast(PrioritizedOutboundFrame(priority, payload, clockMs()))
        true
    }

    fun pollNext(): PrioritizedOutboundFrame<T>? = lock.withLock {
        val hasHigh = controlLane.isNotEmpty() || inputLane.isNotEmpty()
        if (bulkLane.isNotEmpty() && hasHigh && consecutiveHighPriorityDispatches >= maxHighPriorityBurstBeforeBulk) {
            consecutiveHighPriorityDispatches = 0
            dispatchedBulk++
            return bulkLane.pollFirst()
        }
        if (controlLane.isNotEmpty()) {
            consecutiveHighPriorityDispatches++
            dispatchedControl++
            return controlLane.pollFirst()
        }
        if (inputLane.isNotEmpty()) {
            consecutiveHighPriorityDispatches++
            dispatchedInput++
            return inputLane.pollFirst()
        }
        if (bulkLane.isNotEmpty()) {
            consecutiveHighPriorityDispatches = 0
            dispatchedBulk++
            return bulkLane.pollFirst()
        }
        null
    }

    fun stats(): PriorityMultiplexerStats = lock.withLock {
        PriorityMultiplexerStats(
            controlQueued = controlLane.size,
            inputQueued = inputLane.size,
            bulkQueued = bulkLane.size,
            dispatchedControl = dispatchedControl,
            dispatchedInput = dispatchedInput,
            dispatchedBulk = dispatchedBulk,
        )
    }

    fun clear() = lock.withLock {
        controlLane.clear()
        inputLane.clear()
        bulkLane.clear()
        consecutiveHighPriorityDispatches = 0
    }
}
