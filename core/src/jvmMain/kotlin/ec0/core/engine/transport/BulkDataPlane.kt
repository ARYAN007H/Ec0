/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Dedicated Encrypted Binary TCP Bulk Data Plane:
 *   - Decouples multi-gigabyte file & VFS transfers from the low-latency
 *     WebSocket control plane (zero head-of-line blocking for trackpad input,
 *     clipboard sync, notifications, and 5-second PING heartbeats).
 *   - Each transfer negotiates a one-shot 128-bit ticket over the already
 *     authenticated Ed25519/X25519 control session, deriving an isolated
 *     ChaCha20-Poly1305 key via HKDF-SHA256 bound to (sessionId || transferId || token).
 *   - Supports up to 4 MiB AEAD chunks directly over raw TCP with large kernel
 *     socket buffers and zero RFC 6455 masking overhead.
 */
package ec0.core.engine.transport

import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineEncoding
import ec0.core.engine.HkdfSha256
import ec0.core.engine.crypto.AeadFrameCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One-shot authorization ticket for a single bulk TCP transfer stream. */
data class BulkTransferTicket(
    val transferId: String,
    val tokenHex: String,
    val key32: ByteArray,
    val sessionId32: ByteArray,
    val expiresAtMs: Long,
    val onFrame: (BulkStreamFrame) -> Unit,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BulkTransferTicket) return false
        return transferId == other.transferId && tokenHex == other.tokenHex
    }

    override fun hashCode(): Int = 31 * transferId.hashCode() + tokenHex.hashCode()
}

object BulkDataPlaneCrypto {
    private val MAGIC = byteArrayOf('E'.code.toByte(), 'C'.code.toByte(), '0'.code.toByte(), 'B'.code.toByte())
    private val random = SecureRandom()

    const val HANDSHAKE_OK: Byte = 0x01
    const val HANDSHAKE_REJECT: Byte = 0x00
    const val MAX_BULK_PACKET_BYTES: Int = 4 * 1024 * 1024 + 64 * 1024
    const val SOCKET_BUFFER_BYTES: Int = 512 * 1024
    const val TICKET_TTL_MS: Long = 30_000L

    fun magicBytes(): ByteArray = MAGIC.copyOf()

    fun generateTokenHex(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return EngineEncoding.encodeHex(bytes)
    }

    /**
     * Derives an isolated 32-byte ChaCha20-Poly1305 key for one bulk stream from
     * the authenticated control session's PRK, bound to sessionId, transferId, and one-shot token.
     */
    fun deriveBulkKey(
        sessionPrk: ByteArray,
        sessionId32: ByteArray,
        transferId: String,
        tokenHex: String,
    ): ByteArray {
        require(sessionId32.size == EngineConstants.SESSION_ID_BYTES) {
            "sessionId32 must be ${EngineConstants.SESSION_ID_BYTES} bytes (got ${sessionId32.size})"
        }
        val sidHex = EngineEncoding.encodeHex(sessionId32)
        val info = "ec0-v1-bulk-plane|$sidHex|$transferId|$tokenHex".encodeToByteArray()
        return HkdfSha256.expand(prk = sessionPrk, info = info, outLen = EngineConstants.SESSION_KEY_BYTES)
    }
}

/**
 * Receiver-side ephemeral TCP listener for authenticated bulk binary streams.
 * Rejects any connection lacking a valid unexpired one-shot ticket immediately.
 */
class BulkDataPlaneServer(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val tickets = ConcurrentHashMap<String, BulkTransferTicket>()
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "ec0-bulk-server").apply { isDaemon = true }
    }

    private var serverSocket: ServerSocket? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    @Synchronized
    fun startIfNeeded(): Int {
        serverSocket?.let { if (!it.isClosed) return it.localPort }
        if (closed.get()) return -1
        val ss = ServerSocket().apply {
            reuseAddress = true
            receiveBufferSize = BulkDataPlaneCrypto.SOCKET_BUFFER_BYTES
            bind(InetSocketAddress(0))
        }
        serverSocket = ss
        executor.execute { acceptLoop(ss) }
        return ss.localPort
    }

    fun issueTicket(
        transferId: String,
        sessionPrk: ByteArray,
        sessionId32: ByteArray,
        onFrame: (BulkStreamFrame) -> Unit,
    ): Pair<Int, String>? {
        val port = startIfNeeded()
        if (port <= 0) return null
        pruneExpiredTickets()
        val tokenHex = BulkDataPlaneCrypto.generateTokenHex()
        val key32 = BulkDataPlaneCrypto.deriveBulkKey(sessionPrk, sessionId32, transferId, tokenHex)
        tickets[tokenHex] = BulkTransferTicket(
            transferId = transferId,
            tokenHex = tokenHex,
            key32 = key32,
            sessionId32 = sessionId32.copyOf(),
            expiresAtMs = clockMs() + BulkDataPlaneCrypto.TICKET_TTL_MS,
            onFrame = onFrame,
        )
        return port to tokenHex
    }

    private fun pruneExpiredTickets() {
        val now = clockMs()
        val expired = tickets.entries.filter { it.value.expiresAtMs < now }.map { it.key }
        for (k in expired) tickets.remove(k)
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.tcpNoDelay = true
                s.soTimeout = 15_000
                s.receiveBufferSize = BulkDataPlaneCrypto.SOCKET_BUFFER_BYTES
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), BulkDataPlaneCrypto.SOCKET_BUFFER_BYTES))
                val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1024))

                val magic = ByteArray(4)
                input.readFully(magic)
                if (!EngineEncoding.constantTimeEquals(magic, BulkDataPlaneCrypto.magicBytes())) {
                    output.writeByte(BulkDataPlaneCrypto.HANDSHAKE_REJECT.toInt())
                    output.flush()
                    return
                }
                val tokenBytes = ByteArray(16)
                input.readFully(tokenBytes)
                val tokenHex = EngineEncoding.encodeHex(tokenBytes)
                val ticket = tickets.remove(tokenHex)
                if (ticket == null || ticket.expiresAtMs < clockMs()) {
                    output.writeByte(BulkDataPlaneCrypto.HANDSHAKE_REJECT.toInt())
                    output.flush()
                    return
                }

                output.writeByte(BulkDataPlaneCrypto.HANDSHAKE_OK.toInt())
                output.flush()

                // Stream AEAD-authenticated BulkStreamFrames until EOF or EOS sentinel (len == 0).
                s.soTimeout = 30_000
                var expectedCounter = 1L
                while (!closed.get() && !s.isClosed) {
                    val frameLen = try {
                        input.readInt()
                    } catch (_: EOFException) {
                        break
                    }
                    if (frameLen == 0) break // Clean EOS sentinel
                    if (frameLen < EngineConstants.AEAD_HEADER_BYTES + EngineConstants.AEAD_TAG_BYTES ||
                        frameLen > BulkDataPlaneCrypto.MAX_BULK_PACKET_BYTES
                    ) {
                        throw IOException("Invalid bulk frame length: $frameLen")
                    }
                    val packet = ByteArray(frameLen)
                    input.readFully(packet)
                    val decrypted = AeadFrameCodec.openFrame(
                        key32 = ticket.key32,
                        sessionId32 = ticket.sessionId32,
                        expectedCounter = expectedCounter,
                        packet = packet,
                    )
                    if (decrypted.frameType != EngineConstants.FRAME_BULK_CHUNK) {
                        throw IOException("Unexpected frameType on bulk plane: ${decrypted.frameType}")
                    }
                    expectedCounter++
                    val bulkFrame = BulkStreamFrame.fromBytes(decrypted.plaintext)
                    ticket.onFrame(bulkFrame)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        tickets.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor.shutdownNow()
    }
}

/**
 * Sender-side client connection to a peer's [BulkDataPlaneServer].
 * Encrypts and transmits [BulkStreamFrame]s sequentially over a dedicated TCP socket.
 */
class BulkDataPlaneClient(
    private val socket: Socket,
    private val key32: ByteArray,
    private val sessionId32: ByteArray,
) : Closeable {
    private val output = DataOutputStream(
        BufferedOutputStream(socket.getOutputStream(), BulkDataPlaneCrypto.SOCKET_BUFFER_BYTES),
    )
    private val sendCounter = AtomicLong(1L)
    private val closed = AtomicBoolean(false)

    fun sendFrame(frame: BulkStreamFrame) {
        if (closed.get()) throw IOException("BulkDataPlaneClient already closed")
        val plain = frame.toBytes()
        val counter = sendCounter.getAndIncrement()
        val packet = AeadFrameCodec.sealFrame(
            key32 = key32,
            sessionId32 = sessionId32,
            frameType = EngineConstants.FRAME_BULK_CHUNK,
            counter = counter,
            plaintext = plain,
        )
        output.writeInt(packet.size)
        output.write(packet)
    }

    fun finishCleanly() {
        if (closed.get()) return
        runCatching {
            output.writeInt(0) // Clean EOS sentinel
            output.flush()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { output.flush() }
        runCatching { socket.close() }
    }

    companion object {
        fun connect(
            host: String,
            port: Int,
            transferId: String,
            tokenHex: String,
            sessionPrk: ByteArray,
            sessionId32: ByteArray,
            connectTimeoutMs: Int = 4_000,
        ): BulkDataPlaneClient {
            val tokenBytes = EngineEncoding.fromHex(tokenHex)
            require(tokenBytes.size == 16) { "Invalid bulk token length" }
            val key32 = BulkDataPlaneCrypto.deriveBulkKey(sessionPrk, sessionId32, transferId, tokenHex)
            val sock = Socket()
            try {
                sock.tcpNoDelay = true
                sock.sendBufferSize = BulkDataPlaneCrypto.SOCKET_BUFFER_BYTES
                sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
                sock.soTimeout = 10_000
                val out = sock.getOutputStream()
                out.write(BulkDataPlaneCrypto.magicBytes())
                out.write(tokenBytes)
                out.flush()
                val status = sock.getInputStream().read()
                if (status != BulkDataPlaneCrypto.HANDSHAKE_OK.toInt()) {
                    throw IOException("Bulk data plane ticket rejected (status=$status)")
                }
                sock.soTimeout = 30_000
                return BulkDataPlaneClient(sock, key32, sessionId32.copyOf())
            } catch (e: Exception) {
                runCatching { sock.close() }
                throw e
            }
        }
    }
}
