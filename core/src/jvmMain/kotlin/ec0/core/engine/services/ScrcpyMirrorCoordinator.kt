/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Scrcpy Screen Mirroring Coordinator (`docs/engine/design.md` §6.7, Amendment 5):
 *   - Negotiates `mirror_start` / `mirror_stop` over the authenticated control plane.
 *   - Normative Amendment 5 sequence on Desktop:
 *       1. Run `adb connect <host>:<adb_port>` and verify exit code == 0 and stdout
 *          contains `"connected to"` (or `"already connected to"`).
 *       2. Spawn external `scrcpy` binary (`--serial <host>:<adb_port> --window-title <title>
 *          --max-fps <fps> --video-bit-rate <bitrateKbps>K`).
 *   - Keeps `scrcpy` as an unmodified external process per GPL-3.0 / README.md §License.
 */
package ec0.core.engine.services

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.protocol.PresenceProtocol
import ec0.core.engine.protocol.ScrcpyMirrorStartCommand
import ec0.core.engine.protocol.ScrcpyMirrorStopCommand
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class CommandExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String = "",
)

typealias CommandExecutionResult = CommandExecResult

interface RunningProcessHandle : Closeable {
    val isAlive: Boolean
    fun stop()
    override fun close() = stop()
}

interface ExternalProcessLauncher {
    /** Runs a short-lived command (such as `adb connect <host>:<port>`) and returns its output. */
    fun runBlockingCommand(command: List<String>, timeoutMs: Long = 5_000L): CommandExecResult

    /** Spawns a long-lived background process (such as `scrcpy --serial ...`). */
    fun spawnProcess(command: List<String>): RunningProcessHandle
}

object SystemProcessLauncher : ExternalProcessLauncher {
    override fun runBlockingCommand(command: List<String>, timeoutMs: Long): CommandExecResult {
        val proc = ProcessBuilder(command).start()
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw IOException("Command timed out after ${timeoutMs}ms: ${command.joinToString(" ")}")
        }
        val stdout = proc.inputStream.bufferedReader().readText()
        val stderr = proc.errorStream.bufferedReader().readText()
        return CommandExecResult(proc.exitValue(), stdout, stderr)
    }

    override fun spawnProcess(command: List<String>): RunningProcessHandle {
        val proc = ProcessBuilder(command).start()
        return object : RunningProcessHandle {
            override val isAlive: Boolean
                get() = proc.isAlive

            override fun stop() {
                if (proc.isAlive) {
                    proc.destroy()
                }
            }
        }
    }
}

class ScrcpyMirrorCoordinator(
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val adbBinary: String = "adb",
    private val scrcpyBinary: String = "scrcpy",
) : Closeable {

    /**
     * Raw `adb devices -l` output — the live serial registry. Wireless-debugging
     * serials are `ip:port` and CHANGE on every re-pairing; the live list is the
     * only durable way to find the phone (a hardcoded :5555 was the original bug).
     */
    fun adbDevicesList(): String {
        val result = launcher.runBlockingCommand(listOf(adbBinary, "devices", "-l"))
        if (result.exitCode != 0) {
            throw IOException("adb devices -l failed (exit=${result.exitCode}): ${result.stderr.trim()}")
        }
        return result.stdout
    }

    private val lock = ReentrantLock()
    private var activeProcess: RunningProcessHandle? = null
    private var activeSerial: String? = null

    val isMirroring: Boolean
        get() = lock.withLock { activeProcess?.isAlive == true }

    val currentSerial: String?
        get() = lock.withLock { activeSerial }

    fun requestStartMirror(
        cmd: ScrcpyMirrorStartCommand,
        sendCmd: (JsonObject) -> Unit,
    ) {
        sendCmd(cmd.toJsonObject())
    }

    fun requestStopMirror(
        reason: String = "stopped_by_user",
        sendCmd: (JsonObject) -> Unit,
    ) {
        stopLocalMirror()
        sendCmd(ScrcpyMirrorStopCommand(reason).toJsonObject())
    }

    /**
     * Builds the exact `adb connect <host>:<adb_port>` command line (Amendment 5).
     */
    fun buildAdbConnectArgs(cmd: ScrcpyMirrorStartCommand): List<String> =
        listOf(adbBinary, "connect", cmd.serial)

    /**
     * Builds the exact `scrcpy` command line after `adb connect` succeeds.
     * Note: scrcpy >= 2.0 forwards audio by default, so `--no-audio` is appended
     * only when [ScrcpyMirrorStartCommand.audioEnabled] is false (keeping the
     * canonical default argv identical to Amendment 5).
     */
    fun buildScrcpyArgs(cmd: ScrcpyMirrorStartCommand): List<String> = buildList {
        add(scrcpyBinary)
        add("--serial")
        add(cmd.serial)
        add("--window-title")
        add(cmd.windowTitle)
        add("--max-fps")
        add(cmd.maxFps.toString())
        add("--video-bit-rate")
        add("${cmd.bitrateKbps}K")
        if (!cmd.audioEnabled) {
            add("--no-audio")
        }
        if (cmd.turnScreenOff) {
            add("--turn-screen-off")
        }
        if (cmd.stayAwake) {
            add("--stay-awake")
        }
        if (cmd.maxSize > 0) {
            add("--max-size")
            add(cmd.maxSize.toString())
        }
        if (cmd.newDisplay != null) {
            add("--new-display=${cmd.newDisplay}")
        }
        if (cmd.startApp != null) {
            add("--start-app=${cmd.startApp}")
        }
        if (cmd.videoCodec != null) {
            add("--video-codec=${cmd.videoCodec}")
        }
    }

    /**
     * Executes the normative Amendment 5 sequence:
     *   1. `adb connect <host>:<adb_port>`
     *   2. Verify exitCode == 0 and stdout contains `"connected to"` (case-insensitive)
     *   3. Spawn `scrcpy --serial <host>:<adb_port> ...`
     */
    fun launchMirrorSession(cmd: ScrcpyMirrorStartCommand, directSerial: String? = null): RunningProcessHandle = lock.withLock {
        stopLocalMirrorLocked()

        val serial = directSerial ?: cmd.serial
        if (directSerial == null) {
            // Legacy path: dial host:port first (USB-tcpip / explicit adb connect).
            val adbArgs = buildAdbConnectArgs(cmd)
            val adbResult = launcher.runBlockingCommand(adbArgs)
            val outLower = adbResult.stdout.lowercase()
            if (adbResult.exitCode != 0 || !outLower.contains("connected to") || outLower.contains("unable to connect") || outLower.contains("failed to connect")) {
                throw IOException(
                    "adb connect ${cmd.serial} failed (exit=${adbResult.exitCode}): ${adbResult.stdout.trim()} ${adbResult.stderr.trim()}".trim(),
                )
            }
        }

        val scrcpyArgs = buildScrcpyArgs(cmd).let { args ->
            // Swap the synthesized host:port serial for the LIVE adb serial.
            if (directSerial != null && serial != cmd.serial) {
                val idx = args.indexOf(cmd.serial)
                if (idx >= 0) args.toMutableList().also { it[idx] = serial } else args + listOf("--serial", serial)
            } else args
        }
        val handle = launcher.spawnProcess(scrcpyArgs)
        activeProcess = handle
        activeSerial = serial
        handle
    }

    /**
     * Parses `adb mdns services` output for Android 11+ Wireless Debugging
     * `_adb-tls-connect._tcp` endpoints (which use dynamic ephemeral ports instead of :5555).
     */
    fun discoverWirelessAdbEndpoint(peerIp: String?): String? {
        val result = runCatching {
            launcher.runBlockingCommand(listOf(adbBinary, "mdns", "services"), timeoutMs = 4_000L)
        }.getOrNull() ?: return null
        if (result.exitCode != 0) return null
        return parseMdnsAdbConnectEndpoint(result.stdout, peerIp)
    }

    /**
     * Auto-discovers a paired phone's dynamic Wireless ADB port via `adb mdns services`
     * and connects it automatically so the user never hits `Connection refused :5555`.
     */
    fun autoDiscoverAndConnectWirelessAdb(peerIp: String?): String? {
        val endpoint = discoverWirelessAdbEndpoint(peerIp) ?: return null
        val connectResult = runCatching {
            launcher.runBlockingCommand(listOf(adbBinary, "connect", endpoint), timeoutMs = 5_000L)
        }.getOrNull() ?: return null
        val outLower = connectResult.stdout.lowercase()
        val ok = connectResult.exitCode == 0 &&
            outLower.contains("connected to") &&
            !outLower.contains("unable to connect") &&
            !outLower.contains("failed to connect")
        return if (ok) endpoint else null
    }

    /**
     * Runs `adb pair <host>:<port> <code>` after strict allowlist validation of host/port/code.
     */
    fun pairWirelessAdb(hostPort: String, pairingCode: String): Pair<Boolean, String> {
        val cleanHostPort = hostPort.trim()
        val cleanCode = pairingCode.trim()
        if (!isValidHostPort(cleanHostPort)) {
            return false to "Enter a valid Wireless Debugging IP:port (e.g. 192.168.1.42:37123)"
        }
        if (!SAFE_PAIRING_CODE_REGEX.matches(cleanCode)) {
            return false to "Enter the 6-digit Wi-Fi pairing code shown on your phone"
        }
        val result = runCatching {
            launcher.runBlockingCommand(
                listOf(adbBinary, "pair", cleanHostPort, cleanCode),
                timeoutMs = 10_000L,
            )
        }.getOrElse { e ->
            return false to "adb pair failed: ${e.message}"
        }
        val combined = "${result.stdout.trim()} ${result.stderr.trim()}".trim()
        val ok = result.exitCode == 0 && combined.lowercase().contains("successfully paired")
        return ok to (combined.ifBlank { if (ok) "Paired with $cleanHostPort" else "Pairing failed (exit=${result.exitCode})" })
    }

    /**
     * Launches a Zero-ADB token-authenticated H.264 Annex-B TCP receiver that pipes
     * frames from Android's `MediaProjection` directly into `ffplay` (no ADB or USB required).
     * Returns `(listeningPort, tokenHex)` to send to the phone over the encrypted session.
     */
    fun startZeroAdbMirrorReceiver(
        windowTitle: String,
        ffplayBinary: String = "ffplay",
    ): Pair<Int, String> = lock.withLock {
        stopLocalMirrorLocked()
        val receiver = ZeroAdbMirrorReceiver(
            windowTitle = windowTitle,
            ffplayBinary = ffplayBinary,
        )
        val (port, tokenHex) = receiver.start()
        activeProcess = receiver
        activeSerial = "zero-adb:$port"
        port to tokenHex
    }

    /**
     * Launches an embedded Zero-ADB H.264 receiver that decodes frames via `ffmpeg`
     * into latest-wins JPEG byte arrays delivered to [onFrame] so desktop renders
     * the live phone screen inside a native Compose viewport with touch forwarding.
     */
    fun startEmbeddedZeroAdbMirrorReceiver(
        ffmpegBinary: String = "ffmpeg",
        onFrame: (ByteArray) -> Unit,
        onEnded: () -> Unit = {},
        onError: (String) -> Unit = {},
    ): Pair<Int, String> = lock.withLock {
        stopLocalMirrorLocked()
        val receiver = EmbeddedMirrorFrameReceiver(
            ffmpegBinary = ffmpegBinary,
            onFrame = onFrame,
            onEnded = onEnded,
            onError = onError,
        )
        val (port, tokenHex) = receiver.start()
        activeProcess = receiver
        activeSerial = "embedded-zero-adb:$port"
        port to tokenHex
    }

    fun handleControlEnvelope(envelope: Ec0Envelope): Boolean {
        val body = envelope.innerBodyObject ?: return false
        return when (envelope.bodyType) {
            PresenceProtocol.CMD_MIRROR_START -> {
                val startCmd = ScrcpyMirrorStartCommand.fromJsonObject(body)
                launchMirrorSession(startCmd)
                true
            }
            PresenceProtocol.CMD_MIRROR_STOP -> {
                ScrcpyMirrorStopCommand.fromJsonObject(body)
                stopLocalMirror()
                true
            }
            else -> false
        }
    }

    fun stopLocalMirror() {
        lock.withLock {
            stopLocalMirrorLocked()
        }
    }

    private fun stopLocalMirrorLocked() {
        runCatching { activeProcess?.stop() }
        activeProcess = null
        activeSerial = null
    }

    override fun close() {
        stopLocalMirror()
    }

    companion object {
        private val SAFE_HOST_PORT_REGEX = Regex("^[A-Za-z0-9.:\\-]{1,128}:[0-9]{1,5}$")
        private val SAFE_PAIRING_CODE_REGEX = Regex("^[0-9]{6}$")
        private val ENDPOINT_REGEX = Regex("([0-9]{1,3}(?:\\.[0-9]{1,3}){3}):([0-9]{2,5})")

        fun isValidHostPort(raw: String): Boolean {
            if (!SAFE_HOST_PORT_REGEX.matches(raw)) return false
            val port = raw.substringAfterLast(':').toIntOrNull() ?: return false
            return port in 1..65535
        }

        /**
         * Extracts the best `_adb-tls-connect._tcp` `ip:port` endpoint from `adb mdns services`.
         * Prefers an endpoint whose IP matches [peerIp]; falls back to the only available
         * `_adb-tls-connect._tcp` service when unambiguous.
         */
        fun parseMdnsAdbConnectEndpoint(mdnsOutput: String, peerIp: String?): String? {
            val connectEndpoints = mutableListOf<String>()
            for (line in mdnsOutput.lines()) {
                if (!line.contains("_adb-tls-connect._tcp")) continue
                val match = ENDPOINT_REGEX.find(line) ?: continue
                val ip = match.groupValues[1]
                val port = match.groupValues[2].toIntOrNull() ?: continue
                if (port !in 1..65535) continue
                val endpoint = "$ip:$port"
                if (!peerIp.isNullOrBlank() && ip == peerIp.trim()) {
                    return endpoint
                }
                connectEndpoints.add(endpoint)
            }
            return connectEndpoints.singleOrNull()
        }
    }
}

/**
 * Zero-ADB desktop receiver for Android `MediaProjection` H.264 Annex-B streams:
 * listens on an ephemeral TCP port, validates a 4-byte magic (`EC0M`) + 16-byte one-shot
 * token delivered over the encrypted ec0 control session, and pipes the raw H.264
 * Annex-B stream directly into `ffplay` with ultra-low-latency flags.
 */
class ZeroAdbMirrorReceiver(
    private val windowTitle: String,
    private val ffplayBinary: String = "ffplay",
) : RunningProcessHandle {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var serverSocket: java.net.ServerSocket? = null
    @Volatile private var clientSocket: java.net.Socket? = null
    @Volatile private var playerProcess: Process? = null
    @Volatile private var workerThread: Thread? = null

    override val isAlive: Boolean
        get() = !closed.get() && (playerProcess?.isAlive == true || serverSocket?.isClosed == false)

    fun start(): Pair<Int, String> {
        val tokenBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val tokenHex = ec0.core.engine.EngineEncoding.encodeHex(tokenBytes)
        val ss = java.net.ServerSocket().apply {
            reuseAddress = true
            soTimeout = 30_000
            bind(java.net.InetSocketAddress(0))
        }
        serverSocket = ss
        val port = ss.localPort
        workerThread = Thread({
            runCatching {
                val sock = ss.accept()
                clientSocket = sock
                sock.tcpNoDelay = true
                sock.soTimeout = 15_000
                val input = java.io.DataInputStream(java.io.BufferedInputStream(sock.getInputStream(), 256 * 1024))
                val magic = ByteArray(4)
                input.readFully(magic)
                val expectedMagic = byteArrayOf('E'.code.toByte(), 'C'.code.toByte(), '0'.code.toByte(), 'M'.code.toByte())
                val receivedToken = ByteArray(16)
                input.readFully(receivedToken)
                if (!ec0.core.engine.EngineEncoding.constantTimeEquals(magic, expectedMagic) ||
                    !ec0.core.engine.EngineEncoding.constantTimeEquals(receivedToken, tokenBytes)
                ) {
                    sock.close()
                    return@runCatching
                }
                val proc = ProcessBuilder(
                    listOf(
                        ffplayBinary,
                        "-hide_banner",
                        "-loglevel", "error",
                        "-fflags", "nobuffer",
                        "-flags", "low_delay",
                        "-probesize", "32768",
                        "-analyzeduration", "100000",
                        "-framedrop",
                        "-f", "h264",
                        "-window_title", windowTitle,
                        "-i", "pipe:0",
                    ),
                ).redirectErrorStream(true).start()
                playerProcess = proc
                // Drain ffplay stderr/stdout so pipe never deadlocks
                Thread({
                    runCatching { proc.inputStream.copyTo(java.io.OutputStream.nullOutputStream()) }
                }, "ec0-ffplay-log").apply { isDaemon = true }.start()

                val stdin = java.io.BufferedOutputStream(proc.outputStream, 128 * 1024)
                val buf = ByteArray(64 * 1024)
                while (!closed.get() && proc.isAlive) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    stdin.write(buf, 0, read)
                    stdin.flush()
                }
                runCatching { stdin.close() }
            }
            stop()
        }, "ec0-zero-adb-mirror").apply { isDaemon = true }
        workerThread?.start()
        return port to tokenHex
    }

    override fun stop() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { clientSocket?.close() }
        runCatching { serverSocket?.close() }
        runCatching { playerProcess?.destroy() }
        clientSocket = null
        serverSocket = null
        playerProcess = null
    }
}

/**
 * Pure, streaming JPEG frame boundary parser (`SOI = FF D8`, `EOI = FF D9`) used by
 * [EmbeddedMirrorFrameReceiver] to split `ffmpeg -f image2pipe -vcodec mjpeg` output
 * into complete individual frames with bounded memory usage.
 */
class JpegStreamFrameExtractor(
    private val maxFrameBytes: Int = 4 * 1024 * 1024,
    private val onFrame: (ByteArray) -> Unit,
) {
    private val buffer = java.io.ByteArrayOutputStream(64 * 1024)
    private var inFrame = false
    private var prevByte = -1

    fun feed(data: ByteArray, length: Int = data.size) {
        for (i in 0 until length) {
            val b = data[i].toInt() and 0xFF
            if (!inFrame) {
                if (prevByte == 0xFF && b == 0xD8) {
                    buffer.reset()
                    buffer.write(0xFF)
                    buffer.write(0xD8)
                    inFrame = true
                    prevByte = -1
                    continue
                }
            } else {
                if (buffer.size() >= maxFrameBytes) {
                    buffer.reset()
                    inFrame = false
                    prevByte = b
                    continue
                }
                buffer.write(b)
                if (prevByte == 0xFF && b == 0xD9) {
                    val frame = buffer.toByteArray()
                    buffer.reset()
                    inFrame = false
                    prevByte = -1
                    onFrame(frame)
                    continue
                }
            }
            prevByte = b
        }
    }

    fun reset() {
        buffer.reset()
        inFrame = false
        prevByte = -1
    }
}

/**
 * Embedded Zero-ADB desktop receiver: authenticates `EC0M` + 16-byte one-shot token,
 * pipes raw H.264 Annex-B into `ffmpeg` (`image2pipe` MJPEG low-delay), and emits
 * decoded JPEG frames to [onFrame] for direct rendering inside Compose Desktop.
 */
class EmbeddedMirrorFrameReceiver(
    private val ffmpegBinary: String = "ffmpeg",
    private val onFrame: (ByteArray) -> Unit,
    private val onEnded: () -> Unit = {},
    private val onError: (String) -> Unit = {},
) : RunningProcessHandle {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var serverSocket: java.net.ServerSocket? = null
    @Volatile private var clientSocket: java.net.Socket? = null
    @Volatile private var decoderProcess: Process? = null
    @Volatile private var workerThread: Thread? = null

    override val isAlive: Boolean
        get() = !closed.get() && (decoderProcess?.isAlive == true || serverSocket?.isClosed == false)

    fun start(): Pair<Int, String> {
        val tokenBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val tokenHex = ec0.core.engine.EngineEncoding.encodeHex(tokenBytes)
        val ss = java.net.ServerSocket().apply {
            reuseAddress = true
            soTimeout = 45_000
            bind(java.net.InetSocketAddress(0))
        }
        serverSocket = ss
        val port = ss.localPort
        workerThread = Thread({
            val stderrTail = StringBuilder()
            try {
                val sock = ss.accept()
                clientSocket = sock
                sock.tcpNoDelay = true
                sock.soTimeout = 15_000
                val input = java.io.DataInputStream(java.io.BufferedInputStream(sock.getInputStream(), 256 * 1024))
                val magic = ByteArray(4)
                input.readFully(magic)
                val expectedMagic = byteArrayOf('E'.code.toByte(), 'C'.code.toByte(), '0'.code.toByte(), 'M'.code.toByte())
                val receivedToken = ByteArray(16)
                input.readFully(receivedToken)
                if (!ec0.core.engine.EngineEncoding.constantTimeEquals(magic, expectedMagic) ||
                    !ec0.core.engine.EngineEncoding.constantTimeEquals(receivedToken, tokenBytes)
                ) {
                    runCatching { onError("Mirror stream authentication rejected (token mismatch)") }
                    sock.close()
                    return@Thread
                }

                val hwReport = ec0.core.engine.linux.LinuxHardwareVideoDecoderProbe.probe(ffmpegBinary = ffmpegBinary)
                val initialCache = java.io.ByteArrayOutputStream(256 * 1024)
                val framesEmitted = java.util.concurrent.atomic.AtomicInteger(0)
                val lastFrameAtMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                val bytesSinceLastFrame = java.util.concurrent.atomic.AtomicLong(0L)
                val latestConfigChunk = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)

                fun launchDecoder(useHw: Boolean): Triple<Process, Thread, java.io.BufferedOutputStream> {
                    synchronized(stderrTail) { stderrTail.setLength(0) }
                    val proc = ProcessBuilder(
                        buildLowLatencyFfmpegArgs(ffmpegBinary, if (useHw) hwReport else null),
                    ).start()
                    decoderProcess = proc
                    Thread({
                        runCatching {
                            proc.errorStream.bufferedReader().use { reader ->
                                val buf = CharArray(512)
                                while (true) {
                                    val n = reader.read(buf)
                                    if (n <= 0) break
                                    synchronized(stderrTail) {
                                        stderrTail.append(buf, 0, n)
                                        if (stderrTail.length > 1024) {
                                            stderrTail.delete(0, stderrTail.length - 1024)
                                        }
                                    }
                                }
                            }
                        }
                    }, "ec0-mirror-ffmpeg-err").apply { isDaemon = true }.start()

                    val rxThread = Thread({
                        val extractor = JpegStreamFrameExtractor { frame ->
                            framesEmitted.incrementAndGet()
                            lastFrameAtMs.set(System.currentTimeMillis())
                            bytesSinceLastFrame.set(0L)
                            onFrame(frame)
                        }
                        val outBuf = ByteArray(64 * 1024)
                        runCatching {
                            val stdout = proc.inputStream
                            while (!closed.get()) {
                                val n = stdout.read(outBuf)
                                if (n <= 0) break
                                extractor.feed(outBuf, n)
                            }
                        }
                    }, "ec0-mirror-frame-rx").apply { isDaemon = true }
                    rxThread.start()
                    return Triple(proc, rxThread, java.io.BufferedOutputStream(proc.outputStream, 128 * 1024))
                }

                var usingHw = ec0.core.engine.linux.LinuxHardwareVideoDecoderProbe.buildFfmpegHwDecodeArgs(hwReport).isNotEmpty()
                var (proc, readerThread, stdin) = launchDecoder(usingHw)
                val inBuf = ByteArray(64 * 1024)
                while (!closed.get()) {
                    val read = input.read(inBuf)
                    if (read <= 0) break
                    bytesSinceLastFrame.addAndGet(read.toLong())
                    if (initialCache.size() < 256 * 1024) {
                        initialCache.write(inBuf, 0, read.coerceAtMost(256 * 1024 - initialCache.size()))
                    }
                    val chunkCopy = inBuf.copyOf(read)
                    if (SidecarStreamServer.containsAnnexBConfigNal(chunkCopy) && chunkCopy.size <= 128 * 1024) {
                        latestConfigChunk.set(chunkCopy)
                    }
                    val writeOk = if (proc.isAlive) {
                        runCatching {
                            stdin.write(inBuf, 0, read)
                            stdin.flush()
                            true
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    val msSinceFrame = System.currentTimeMillis() - lastFrameAtMs.get()
                    val shouldFallback = shouldFallbackToSoftwareDecode(
                        usingHw = usingHw,
                        writeOk = writeOk,
                        framesEmitted = framesEmitted.get(),
                        msSinceLastFrame = msSinceFrame,
                        bytesSinceLastFrame = bytesSinceLastFrame.get(),
                    )
                    if (shouldFallback && !closed.get()) {
                        // Hardware decode driver rejected or stalled stream (even after Frame 1) —
                        // seamlessly fall back to CPU software decode without dropping the phone stream!
                        runCatching { stdin.close() }
                        runCatching { proc.destroyForcibly() }
                        usingHw = false
                        lastFrameAtMs.set(System.currentTimeMillis())
                        bytesSinceLastFrame.set(0L)
                        val sw = launchDecoder(useHw = false)
                        proc = sw.first
                        readerThread = sw.second
                        stdin = sw.third
                        val replay = latestConfigChunk.get() ?: initialCache.toByteArray()
                        if (replay.isNotEmpty()) {
                            runCatching {
                                stdin.write(replay)
                                stdin.flush()
                            }
                        }
                        continue
                    }
                    if (!writeOk) break
                }
                runCatching { stdin.close() }
                runCatching { readerThread.join(500) }
                val errText = synchronized(stderrTail) { stderrTail.toString().trim() }
                if (!closed.get() && errText.isNotBlank() && framesEmitted.get() == 0) {
                    runCatching { onError("ffmpeg mirror decoder error: $errText") }
                }
            } catch (e: java.net.SocketTimeoutException) {
                if (!closed.get()) {
                    runCatching { onError("Mirror timed out waiting for phone screen cast approval or stream") }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    val errText = synchronized(stderrTail) { stderrTail.toString().trim() }
                    val detail = errText.ifBlank { e.message ?: e.javaClass.simpleName }
                    runCatching { onError("Mirror stream ended: $detail") }
                }
            } finally {
                stop()
                runCatching { onEnded() }
            }
        }, "ec0-embedded-mirror").apply { isDaemon = true }
        workerThread?.start()
        return port to tokenHex
    }

    override fun stop() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { clientSocket?.close() }
        runCatching { serverSocket?.close() }
        runCatching { decoderProcess?.destroy() }
        clientSocket = null
        serverSocket = null
        decoderProcess = null
    }

    companion object {
        internal const val HW_STALL_TIMEOUT_MS: Long = 2_500L
        internal const val HW_STALL_MIN_BYTES: Long = 16L * 1024L

        internal fun shouldFallbackToSoftwareDecode(
            usingHw: Boolean,
            writeOk: Boolean,
            framesEmitted: Int,
            msSinceLastFrame: Long,
            bytesSinceLastFrame: Long,
        ): Boolean {
            if (!usingHw) return false
            if (!writeOk) return true
            if (msSinceLastFrame >= HW_STALL_TIMEOUT_MS && bytesSinceLastFrame >= HW_STALL_MIN_BYTES) {
                return true
            }
            return false
        }
        /**
         * Builds the low-latency ffmpeg pipeline for decoding raw H.264 Annex-B into
         * immediately-flushed MJPEG frames for the embedded Compose Desktop viewport,
         * prepending VA-API / NVDEC / Vulkan hardware decode flags when detected.
         */
        fun buildLowLatencyFfmpegArgs(
            ffmpegBinary: String = "ffmpeg",
            hwReport: ec0.core.engine.linux.HardwareVideoDecoderReport? = null,
        ): List<String> = buildList {
            add(ffmpegBinary)
            add("-hide_banner")
            add("-loglevel")
            add("error")
            if (hwReport != null) {
                addAll(ec0.core.engine.linux.LinuxHardwareVideoDecoderProbe.buildFfmpegHwDecodeArgs(hwReport))
            }
            add("-fflags")
            add("nobuffer")
            add("-flags")
            add("low_delay")
            add("-flags2")
            add("fast")
            add("-threads")
            add("2")
            add("-probesize")
            add("32768")
            add("-analyzeduration")
            add("100000")
            add("-f")
            add("h264")
            add("-i")
            add("pipe:0")
            add("-flush_packets")
            add("1")
            add("-f")
            add("image2pipe")
            add("-vcodec")
            add("mjpeg")
            add("-q:v")
            add("6")
            add("-")
        }
    }
}

/**
 * Picks the adb serial for the phone from `adb devices -l` output — the LIVE serial
 * registry. Wireless-debugging serials are `ip:port` and change on every re-pairing,
 * so a hardcoded `host:5555` can never survive real usage; the running adb daemon is
 * the source of truth.
 *
 * Matching order: adb `model:` vs the engine peer alias (normalized `-`/`_`
 * case-insensitive), then a serial whose `ip:` prefix matches the peer's LAN IP.
 * Returns null when no connected device matches.
 */
fun resolveMirrorSerial(
    adbDevicesOutput: String,
    peerAlias: String,
    peerIp: String?,
): String? {
    fun normalize(s: String): String = s.replace("-", "_").lowercase()
    val wanted = normalize(peerAlias)
    // Whitespace-agnostic: adb's separator between the serial and the status varies
    // (tabs over USB, spaces observed over mDNS connect via ProcessBuilder capture) —
    // parse TOKENS: serial, status("device"), then key:value fields.
    for (rawLine in adbDevicesOutput.lines()) {
        val tokens = rawLine.trim().split(Regex("\\s+"))
        if (tokens.size < 2 || tokens[1] != "device") continue
        val serial = tokens[0]
        val model = tokens.firstOrNull { it.startsWith("model:") }?.substringAfter("model:") ?: ""
        if (wanted.isNotEmpty() && model.isNotEmpty() &&
            (normalize(model) == wanted || normalize(model).contains(wanted) || wanted.contains(normalize(model)))
        ) {
            return serial
        }
        if (!peerIp.isNullOrBlank() && serial.startsWith("$peerIp:")) return serial
    }
    return null
}
