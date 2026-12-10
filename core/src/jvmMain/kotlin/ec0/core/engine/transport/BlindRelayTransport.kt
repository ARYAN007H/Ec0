/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Blind Zero-Knowledge Relay Transport (`ec0-relay`):
 * Enables off-LAN connectivity (cellular 5G, isolated Wi-Fi, NAT) without ever
 * exposing plaintext, device IDs, or cryptographic keys to the relay server.
 *
 * Once the stateless relay replies `PAIRED\r\n`, the returned TCP Socket carries
 * the exact same end-to-end WebSocket upgrade + 4-message ML-KEM-768 + X25519 +
 * Ed25519 handshake + ChaCha20-Poly1305 AEAD session as a direct LAN connection.
 */
package ec0.core.engine.transport

import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.crypto.Sha256
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

data class BlindRelayConfig(
    val host: String,
    val port: Int = 53330,
    val authToken: String = "",
    val enabled: Boolean = false,
) {
    val isConfigured: Boolean
        get() = enabled && host.isNotBlank() && port in 1..65535
}

enum class RelayRole(val wireCode: String) {
    INITIATOR("I"),
    RESPONDER("R"),
}

enum class ActiveTransportKind {
    USB_ADB,
    LAN_DIRECT,
    BLIND_RELAY,
}

object BlindRelayTransport {
    private const val PROTOCOL_PREFIX = "EC0-RELAY-V1"
    private const val ROOM_DOMAIN = "ec0-blind-relay-room-v1:"
    private const val MAX_HEADER_LINE_BYTES = 256

    /**
     * Derives the role-symmetric 64-hex-char blind rendezvous room token matching
     * Rust `ec0_crypto::derive_relay_room_token`.
     */
    fun deriveRoomToken(deviceIdA: String, deviceIdB: String): String {
        val a = deviceIdA.trim().lowercase()
        val b = deviceIdB.trim().lowercase()
        val (first, second) = if (a <= b) a to b else b to a
        val input = "$ROOM_DOMAIN$first:$second".encodeToByteArray()
        return Sha256.hash(input).toHex()
    }

    /**
     * Connects to an `ec0-relay` server, completes the `EC0-RELAY-V1` rendezvous,
     * waits for `PAIRED`, and returns the live socket ready for end-to-end `Ec0Session`
     * WebSocket + PQ ML-KEM-768 handshake.
     */
    fun connectAndPair(
        config: BlindRelayConfig,
        roomToken: String,
        role: RelayRole,
        connectTimeoutMs: Int = 5_000,
        pairTimeoutMs: Int = 30_000,
    ): Socket {
        require(config.isConfigured) { "BlindRelayConfig is not enabled or missing host/port" }
        require(roomToken.length == 64 && roomToken.all { it in '0'..'9' || it in 'a'..'f' }) {
            "roomToken must be 64 lowercase hex characters"
        }

        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(config.host, config.port), connectTimeoutMs)
            socket.soTimeout = pairTimeoutMs

            val out = socket.getOutputStream()
            val header = buildString {
                append(PROTOCOL_PREFIX)
                append(' ')
                append(roomToken)
                append(' ')
                append(role.wireCode)
                if (config.authToken.isNotBlank()) {
                    append(' ')
                    append(config.authToken.trim())
                }
                append("\r\n")
            }
            out.write(header.encodeToByteArray())
            out.flush()

            // Read lines strictly without over-buffering past the `\n` boundary so subsequent
            // HTTP/WS bytes remain untouched in the socket stream.
            val rawIn = socket.getInputStream()
            while (true) {
                val line = readAsciiLineUnbuffered(rawIn)
                    ?: throw IOException("Relay closed connection before pairing completed")
                when (line) {
                    "WAIT" -> continue
                    "PAIRED" -> return socket
                    else -> throw IOException("Blind relay rejected rendezvous: $line")
                }
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /**
     * Byte-by-byte CRLF reader so zero post-`PAIRED` bytes are ever consumed into a
     * BufferedInputStream ahead of the end-to-end WebSocket upgrade.
     */
    internal fun readAsciiLineUnbuffered(input: java.io.InputStream): String? {
        val buf = StringBuilder(32)
        while (buf.length < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b < 0) {
                return if (buf.isEmpty()) null else buf.toString().trim()
            }
            if (b == '\n'.code) {
                return buf.toString().trim()
            }
            if (b != '\r'.code) {
                buf.append(b.toChar())
            }
        }
        throw IOException("Relay response line exceeded $MAX_HEADER_LINE_BYTES bytes")
    }
}
