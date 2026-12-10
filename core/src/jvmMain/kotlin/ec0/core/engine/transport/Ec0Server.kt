/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Inbound ec0-engine TCP + RFC 6455 WebSocket server that upgrades connections
 * on `/ec0/v1` and runs the 4-message Responder mutual authentication handshake.
 */
package ec0.core.engine.transport

import ec0.core.engine.EngineConstants
import ec0.core.engine.OfflineFlushDeduplicator
import ec0.core.engine.crypto.Ed25519KeyPair
import ec0.core.engine.crypto.PairingCoordinator
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class Ec0Server(
    private val localIdentity: Ed25519KeyPair,
    private val localAlias: String,
    private val pairingCoordinator: PairingCoordinator,
    private val bindPort: Int = EngineConstants.PRIMARY_PORT,
    private val offlineDeduplicator: OfflineFlushDeduplicator = OfflineFlushDeduplicator(),
    private val ioTimeoutMs: Int = 50_000,
    private val pingIntervalMs: Long = 5_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onSessionAuthenticated: (Ec0Session) -> Unit = {},
    private val onHandshakeError: ( Throwable) -> Unit = {},
    private val postQuantumModeProvider: () -> ec0.core.engine.crypto.PostQuantumMode = {
        ec0.core.engine.crypto.PostQuantumMode.HYBRID_ML_KEM_768_PREFERRED
    },
) : Closeable {

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private val running = AtomicBoolean(false)
    private val activeSockets = CopyOnWriteArrayList<Socket>()

    /**
     * M2 (docs/security-audit.md): bounds concurrent PRE-AUTHENTICATION
     * handshakes. The accept loop previously spawned an unbounded cached-pool
     * thread per connection, so a silent LAN peer could park up to the whole
     * read timeout per socket with no ceiling — the one surface an
     * unauthenticated peer could exhaust. Past authentication, per-peer
     * session tracking already scopes everything.
     */
    private val handshakePermits = java.util.concurrent.Semaphore(32)
    private val perIpPreAuthCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val maxPreAuthPerIp: Int = 4

    val boundPort: Int
        get() = serverSocket?.localPort ?: bindPort

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        bindWithTierFallback(ss)
        serverSocket = ss

        val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "ec0-server-${ss.localPort}").apply { isDaemon = true }
        }
        executor = pool

        pool.execute {
            while (running.get() && !ss.isClosed) {
                val clientSocket = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                activeSockets.add(clientSocket)
                pool.execute {
                    handleConnection(clientSocket)
                }
            }
        }
    }

    /**
     * Binds [bindPort]; on `BindException` walks the shared high-port fallback tier
     * (`EngineConstants.DEFAULT_PORT_LIST`) and finally defers to an OS ephemeral port.
     *
     * Reconnect ladders dial the standard tier blindly, so a busy 49880 must degrade to
     * a tier port — not kill startup — and two engine instances on one host stay legal.
     */
    private fun bindWithTierFallback(ss: ServerSocket) {
        val candidates = if (bindPort == 0) {
            listOf(0)
        } else {
            listOf(bindPort) + EngineConstants.DEFAULT_PORT_LIST.filter { it != bindPort } + listOf(0)
        }
        var lastError: IOException? = null
        for (port in candidates) {
            try {
                ss.bind(InetSocketAddress(port))
                return
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Unable to bind ec0 engine server on any port tier")
    }

    private fun handleConnection(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        val ipCounter = perIpPreAuthCounts.computeIfAbsent(remoteIp) { java.util.concurrent.atomic.AtomicInteger(0) }
        if (ipCounter.incrementAndGet() > maxPreAuthPerIp) {
            ipCounter.decrementAndGet()
            runCatching { socket.close() }
            activeSockets.remove(socket)
            onHandshakeError(java.io.IOException("per-IP handshake concurrency bound reached for $remoteIp"))
            return
        }
        val acquired = handshakePermits.tryAcquire()
        if (!acquired) {
            if (ipCounter.decrementAndGet() <= 0) perIpPreAuthCounts.remove(remoteIp, ipCounter)
            runCatching { socket.close() }
            activeSockets.remove(socket)
            onHandshakeError(java.io.IOException("handshake concurrency bound reached; closing connection"))
            return
        }
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = ioTimeoutMs
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val rawHeaders = Ec0WsCodec.readHttpHeaderBlock(input)
            val upgradeReq = Ec0WsCodec.parseClientUpgradeRequest(rawHeaders)
            val response = Ec0WsCodec.buildServerUpgradeResponse(upgradeReq.clientKey)
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()

            val session = Ec0Session.performResponderHandshake(
                socket = socket,
                input = input,
                output = output,
                localIdentity = localIdentity,
                localAlias = localAlias,
                pairingCoordinator = pairingCoordinator,
                offlineDeduplicator = offlineDeduplicator,
                nowMs = nowMs,
                postQuantumMode = postQuantumModeProvider(),
            )
            session.startPingLoop(pingIntervalMs)
            onSessionAuthenticated(session)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            activeSockets.remove(socket)
            onHandshakeError(t)
        } finally {
            // Handshake ended: on success the authenticated session owns the
            // socket from here; on failure it was closed above.
            handshakePermits.release()
            if (ipCounter.decrementAndGet() <= 0) {
                perIpPreAuthCounts.remove(remoteIp, ipCounter)
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        for (s in activeSockets) {
            runCatching { s.close() }
        }
        activeSockets.clear()
        executor?.shutdownNow()
    }
}
