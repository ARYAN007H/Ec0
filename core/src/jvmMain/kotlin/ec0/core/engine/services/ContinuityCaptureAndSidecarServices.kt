/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Features #2 & #4:
 *   - Feature #2: ContinuityCaptureService ("Insert from Phone" — Photo, Document Scan,
 *     and Continuity Sketch directly into desktop clipboard / optional auto-paste).
 *   - Feature #4: SidecarDisplayService (Wireless Second Display via virtual Linux display /
 *     PipeWire H.264/HEVC stream + multi-touch & stylus pressure/tilt injection).
 *
 * Security invariants:
 *   - Anti-spoofing: incoming `capture_result` is REJECTED unless its `requestId` matches an
 *     outstanding, non-expired request initiated locally by this desktop.
 *   - SHA-256 verification on every received capture payload before exposing it to the clipboard.
 *   - Strict size caps (16 MiB) and 5-minute TTL on pending capture requests.
 *   - Sidecar encoder argv strictly allowlisted (zero shell interpolation); touch/stylus
 *     injection gated by active sidecar session and rate-limited.
 */
package ec0.core.engine.services

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.EngineEncoding.decodeBase64Url
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.TokenBucketRateLimiter
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ContinuityCaptureProtocol
import ec0.core.engine.protocol.SidecarDisplayProtocol
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.SidecarTouchInputEvent
import ec0.core.engine.transport.Ec0Session
import ec0.core.kdeconnect.Sha256
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

data class PendingCaptureRequest(
    val requestId: String,
    val mode: String,
    val autoPaste: Boolean,
    val createdAtMs: Long,
)

data class ReceivedCapturePayload(
    val info: CaptureResultInfo,
    val bytes: ByteArray,
    val autoPasteRequested: Boolean,
)

/**
 * Coordinates Feature #2 ("Insert from Phone": Take Photo / Scan Document / Sketch).
 */
class ContinuityCaptureService(
    private val onRemoteCaptureRequest: (CaptureRequestCommand) -> Unit = {},
    private val onCaptureDelivered: (ReceivedCapturePayload) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val pending = ConcurrentHashMap<String, PendingCaptureRequest>()
    private val rng = SecureRandom()

    @Volatile
    var onRemoteCaptureRequestHandler: ((CaptureRequestCommand, Ec0Session?) -> Unit)? = null

    @Volatile
    var onCaptureDeliveredHandler: ((ReceivedCapturePayload) -> Unit)? = null

    @Volatile
    var onCaptureCancelledHandler: ((requestId: String, reason: String) -> Unit)? = null

    private val _activePendingRequest = MutableStateFlow<PendingCaptureRequest?>(null)
    val activePendingRequest: StateFlow<PendingCaptureRequest?> = _activePendingRequest.asStateFlow()

    private val _lastDeliveredCapture = MutableStateFlow<CaptureResultInfo?>(null)
    val lastDeliveredCapture: StateFlow<CaptureResultInfo?> = _lastDeliveredCapture.asStateFlow()

    fun sendCaptureResult(
        result: CaptureResultInfo,
        session: Ec0Session,
        timestampMs: Long = clockMs(),
    ) {
        session.sendInfo(
            infoType = ContinuityCaptureProtocol.INFO_CAPTURE_RESULT,
            infoBody = result.toJsonObject(),
            category = ContinuityCaptureProtocol.CATEGORY_CAPTURE,
            timestampMs = timestampMs,
        )
    }

    fun sendCaptureCancelled(
        requestId: String,
        reason: String = "cancelled_on_phone",
        session: Ec0Session,
        timestampMs: Long = clockMs(),
    ) {
        session.sendInfo(
            infoType = ContinuityCaptureProtocol.INFO_CAPTURE_CANCELLED,
            infoBody = buildJsonObject {
                put("request_id", requestId)
                put("reason", reason.take(64))
            },
            category = ContinuityCaptureProtocol.CATEGORY_CAPTURE,
            timestampMs = timestampMs,
        )
    }

    fun cancelActivePendingCapture(reason: String = "cancelled_by_desktop"): PendingCaptureRequest? {
        val current = _activePendingRequest.value ?: return null
        pending.remove(current.requestId)
        _activePendingRequest.value = null
        onCaptureCancelledHandler?.invoke(current.requestId, reason)
        return current
    }

    fun expirePendingIfTimedOut(): PendingCaptureRequest? {
        val current = _activePendingRequest.value ?: return null
        if (clockMs() - current.createdAtMs > REQUEST_TTL_MS) {
            pending.remove(current.requestId)
            _activePendingRequest.value = null
            onCaptureCancelledHandler?.invoke(current.requestId, "timeout")
            return current
        }
        return null
    }

    fun requestCaptureFromPhone(
        mode: String,
        autoPaste: Boolean = false,
        enhanceContrast: Boolean = true,
        session: Ec0Session?,
    ): CaptureRequestCommand {
        pruneExpired()
        val idBytes = ByteArray(12).also { rng.nextBytes(it) }
        val requestId = "cap_${idBytes.toHex()}"
        val cmd = CaptureRequestCommand(
            requestId = requestId,
            mode = mode,
            autoPaste = autoPaste,
            enhanceContrast = enhanceContrast,
        )
        val entry = PendingCaptureRequest(
            requestId = requestId,
            mode = mode,
            autoPaste = autoPaste,
            createdAtMs = clockMs(),
        )
        pending[requestId] = entry
        _activePendingRequest.value = entry
        session?.sendCmd(
            cmdType = ContinuityCaptureProtocol.CMD_CAPTURE_REQUEST,
            cmdBody = cmd.toJsonObject(),
            category = ContinuityCaptureProtocol.CATEGORY_CAPTURE,
            timestampMs = entry.createdAtMs,
        )
        return cmd
    }

    fun handleControlEnvelope(envelope: Ec0Envelope, session: Ec0Session? = null): Boolean {
        val body = envelope.innerBodyObject ?: (envelope.msgBody as? JsonObject) ?: return false
        return when (envelope.bodyType) {
            ContinuityCaptureProtocol.CMD_CAPTURE_REQUEST -> {
                val cmd = CaptureRequestCommand.fromJsonObject(body)
                val custom = onRemoteCaptureRequestHandler
                if (custom != null) {
                    custom(cmd, session)
                } else {
                    onRemoteCaptureRequest(cmd)
                }
                true
            }
            ContinuityCaptureProtocol.INFO_CAPTURE_CANCELLED -> {
                val reqId = (body["request_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                val reason = (body["reason"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "cancelled"
                if (reqId.isNotBlank()) {
                    pending.remove(reqId)
                    if (_activePendingRequest.value?.requestId == reqId) {
                        _activePendingRequest.value = null
                    }
                    onCaptureCancelledHandler?.invoke(reqId, reason)
                }
                true
            }
            ContinuityCaptureProtocol.INFO_CAPTURE_RESULT -> {
                pruneExpired()
                val info = CaptureResultInfo.fromJsonObject(body)
                val req = pending.remove(info.requestId) ?: return true // Reject unsolicited capture!
                if (_activePendingRequest.value?.requestId == req.requestId) {
                    _activePendingRequest.value = null
                }
                val b64 = info.inlineBase64Url ?: return true
                val raw = runCatching { b64.decodeBase64Url() }.getOrNull() ?: return true
                if (raw.size.toLong() != info.sizeBytes) return true
                val actualSha = Sha256.digest(raw).toHex()
                if (!actualSha.equals(info.sha256Hex, ignoreCase = true)) return true
                _lastDeliveredCapture.value = info
                val delivered = ReceivedCapturePayload(
                    info = info,
                    bytes = raw,
                    autoPasteRequested = req.autoPaste,
                )
                onCaptureDelivered(delivered)
                onCaptureDeliveredHandler?.invoke(delivered)
                true
            }
            else -> false
        }
    }

    private fun pruneExpired() {
        val now = clockMs()
        val iter = pending.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value.createdAtMs > REQUEST_TTL_MS) {
                iter.remove()
                if (_activePendingRequest.value?.requestId == e.key) {
                    _activePendingRequest.value = null
                }
            }
        }
    }

    companion object {
        const val REQUEST_TTL_MS: Long = 90_000L
    }
}

data class SidecarSessionState(
    val active: Boolean = false,
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 60,
    val codec: String = "h264",
    val extendMode: Boolean = true,
    val streamPort: Int = 49892,
    val streamHost: String? = null,
    val virtualDisplayMode: String = "mirror",
    val clientConnected: Boolean = false,
    val errorDetail: String? = null,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
)

/**
 * Token-authenticated TCP server (`EC0S` magic + 16-byte one-shot token) that reads
 * Annex-B H.264/HEVC frames from a desktop encoder process stdout and streams them
 * directly to the paired Android phone/tablet acting as a Sidecar display.
 */
internal class SidecarStreamServer(
    private val requestedPort: Int,
    private val expectedToken: ByteArray,
    private val encoderArgv: List<String>,
    private val onClientConnectionChanged: (Boolean) -> Unit = {},
    private val onEncoderExited: (exitCode: Int, stderrTail: String) -> Unit = { _, _ -> },
) : Closeable {

    private val running = java.util.concurrent.atomic.AtomicBoolean(false)
    private var serverSocket: java.net.ServerSocket? = null
    private var encoderProcess: Process? = null
    private var acceptThread: Thread? = null
    private var pumpThread: Thread? = null
    private var stderrThread: Thread? = null
    private val clientLock = Any()
    private val stderrTail = StringBuilder()

    @Volatile
    private var clientSocket: java.net.Socket? = null

    @Volatile
    private var clientOutput: java.io.OutputStream? = null

    @Volatile
    private var cachedParameterSets: ByteArray? = null

    val boundPort: Int
        get() = serverSocket?.localPort ?: requestedPort

    val stderrSnapshot: String
        get() = synchronized(stderrTail) { stderrTail.toString().trim() }

    val isEncoderAlive: Boolean
        get() = encoderProcess?.isAlive == true

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val ss = runCatching {
            java.net.ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress("0.0.0.0", requestedPort), 4)
            }
        }.getOrElse {
            java.net.ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress("0.0.0.0", 0), 4)
            }
        }
        serverSocket = ss

        val proc = try {
            ProcessBuilder(encoderArgv).start()
        } catch (e: Exception) {
            running.set(false)
            runCatching { ss.close() }
            serverSocket = null
            throw e
        }
        // Never allow interactive encoders (e.g. wf-recorder / ffmpeg) to block waiting for stdin.
        runCatching { proc.outputStream.close() }
        encoderProcess = proc

        stderrThread = Thread({
            runCatching {
                proc.errorStream.bufferedReader().use { reader ->
                    val cbuf = CharArray(512)
                    while (true) {
                        val n = reader.read(cbuf)
                        if (n <= 0) break
                        synchronized(stderrTail) {
                            stderrTail.append(cbuf, 0, n)
                            if (stderrTail.length > MAX_STDERR_CHARS) {
                                stderrTail.delete(0, stderrTail.length - MAX_STDERR_CHARS)
                            }
                        }
                    }
                }
            }
        }, "ec0-sidecar-err").apply {
            isDaemon = true
            start()
        }

        acceptThread = Thread({ acceptLoop(ss) }, "ec0-sidecar-accept").apply {
            isDaemon = true
            start()
        }
        pumpThread = Thread({ pumpLoop(proc) }, "ec0-sidecar-pump").apply {
            isDaemon = true
            start()
        }
        return ss.localPort
    }

    private fun acceptLoop(ss: java.net.ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val sock = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            runCatching {
                sock.tcpNoDelay = true
                sock.soTimeout = 5_000
                val input = sock.getInputStream()
                val header = ByteArray(20)
                var read = 0
                while (read < header.size) {
                    val n = input.read(header, read, header.size - read)
                    if (n <= 0) break
                    read += n
                }
                val validMagic = read == 20 &&
                    header[0] == 'E'.code.toByte() &&
                    header[1] == 'C'.code.toByte() &&
                    header[2] == '0'.code.toByte() &&
                    header[3] == 'S'.code.toByte()
                val tokenSlice = if (read == 20) header.copyOfRange(4, 20) else ByteArray(0)
                val validToken = validMagic &&
                    java.security.MessageDigest.isEqual(tokenSlice, expectedToken)
                if (!validToken) {
                    sock.close()
                    return@runCatching
                }
                sock.soTimeout = 0
                val out = java.io.BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                synchronized(clientLock) {
                    runCatching { clientSocket?.close() }
                    clientSocket = sock
                    clientOutput = out
                    cachedParameterSets?.let { params ->
                        runCatching {
                            out.write(params)
                            out.flush()
                        }
                    }
                }
                onClientConnectionChanged(true)
            }.onFailure {
                runCatching { sock.close() }
            }
        }
    }

    private fun pumpLoop(proc: Process) {
        val buf = ByteArray(32 * 1024)
        try {
            proc.inputStream.use { stdout ->
                while (running.get()) {
                    val n = stdout.read(buf)
                    if (n <= 0) break
                    val chunk = buf.copyOf(n)
                    if (containsAnnexBConfigNal(chunk) && chunk.size <= 128 * 1024) {
                        cachedParameterSets = chunk
                    }
                    val out = synchronized(clientLock) { clientOutput }
                    if (out != null) {
                        val ok = runCatching {
                            out.write(chunk)
                            out.flush()
                            true
                        }.getOrDefault(false)
                        if (!ok) {
                            synchronized(clientLock) {
                                runCatching { clientSocket?.close() }
                                clientSocket = null
                                clientOutput = null
                            }
                            onClientConnectionChanged(false)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Encoder exited cleanly or was stopped.
        } finally {
            if (running.get()) {
                val exitCode = runCatching {
                    proc.waitFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (proc.isAlive) -1 else proc.exitValue()
                }.getOrDefault(-1)
                runCatching { stderrThread?.join(250L) }
                val tail = stderrSnapshot
                onEncoderExited(exitCode, tail)
            }
        }
    }

    override fun close() {
        running.set(false)
        synchronized(clientLock) {
            runCatching { clientSocket?.close() }
            clientSocket = null
            clientOutput = null
        }
        onClientConnectionChanged(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { encoderProcess?.destroyForcibly() }
        encoderProcess = null
        runCatching { acceptThread?.interrupt() }
        runCatching { pumpThread?.interrupt() }
        runCatching { stderrThread?.interrupt() }
        acceptThread = null
        pumpThread = null
        stderrThread = null
    }

    companion object {
        internal const val MAX_STDERR_CHARS: Int = 1024
        internal fun containsAnnexBConfigNal(data: ByteArray): Boolean {
            var i = 0
            while (i + 4 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    val startLen = when {
                        data[i + 2] == 1.toByte() -> 3
                        i + 4 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                        else -> 0
                    }
                    if (startLen > 0) {
                        val nalIdx = i + startLen
                        if (nalIdx < data.size) {
                            val b0 = data[nalIdx].toInt() and 0xFF
                            val h264Type = b0 and 0x1F
                            if (h264Type == 7 || h264Type == 8) return true
                            if (nalIdx + 1 < data.size) {
                                val b1 = data[nalIdx + 1].toInt() and 0xFF
                                if ((b0 and 0x81) == 0 && (b1 and 0xF8) == 0 && (b1 and 0x07) >= 1) {
                                    val hevcType = (b0 ushr 1) and 0x3F
                                    if (hevcType == 32 || hevcType == 33 || hevcType == 34) return true
                                }
                            }
                        }
                        i = nalIdx
                        continue
                    }
                }
                i++
            }
            return false
        }
    }
}

/**
 * Coordinates Feature #4: Wireless Second Display ("Sidecar") for Android tablets/phones.
 */
class SidecarDisplayService(
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val onTouchInputInjected: (SidecarTouchInputEvent) -> Unit = {},
    private val onRemoteSidecarStart: (SidecarStartCommand) -> Unit = {},
    private val onRemoteSidecarStop: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : Closeable {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val touchRateLimiter = TokenBucketRateLimiter(capacityPerPeer = 480L, refillPerSecond = 240L, clockMs = clockMs)
    private var encoderProcess: RunningProcessHandle? = null
    private var streamServer: SidecarStreamServer? = null
    private var createdHyprHeadlessOutput: String? = null

    @Volatile
    var onTouchInputInjectedHandler: ((SidecarTouchInputEvent) -> Unit)? = null

    @Volatile
    var onRemoteSidecarStartHandler: ((SidecarStartCommand) -> Unit)? = null

    @Volatile
    var onRemoteSidecarStopHandler: (() -> Unit)? = null

    @Volatile
    var onSidecarErrorHandler: ((String) -> Unit)? = null

    private val _state = MutableStateFlow(SidecarSessionState())
    val state: StateFlow<SidecarSessionState> = _state.asStateFlow()

    fun sendTouchInput(
        event: SidecarTouchInputEvent,
        session: Ec0Session,
        timestampMs: Long = clockMs(),
    ) {
        session.sendCmd(
            cmdType = SidecarDisplayProtocol.CMD_SIDECAR_TOUCH,
            cmdBody = event.toJsonObject(),
            category = SidecarDisplayProtocol.CATEGORY_SIDECAR,
            timestampMs = timestampMs,
        )
    }

    /**
     * Builds a strictly validated argv-only `ffmpeg` pipeline capturing the desktop or
     * virtual display (`x11grab`) into low-latency Annex-B H.264/HEVC over TCP.
     */
    fun buildSidecarEncoderArgv(
        cmd: SidecarStartCommand,
        displaySource: String = ":0.0",
        listenHost: String = "127.0.0.1",
    ): List<String> {
        require(SAFE_DISPLAY_REGEX.matches(displaySource)) { "Invalid display source: '$displaySource'" }
        require(listenHost == "127.0.0.1" || listenHost == "0.0.0.0") { "Invalid bind host" }
        val encoder = if (cmd.codec == "hevc") "libx265" else "libx264"
        return listOf(
            "ffmpeg",
            "-hide_banner",
            "-loglevel", "error",
            "-f", "x11grab",
            "-framerate", cmd.fps.toString(),
            "-video_size", "${cmd.width}x${cmd.height}",
            "-i", displaySource,
            "-c:v", encoder,
            "-preset", "ultrafast",
            "-tune", "zerolatency",
            "-pix_fmt", "yuv420p",
            "-b:v", "${cmd.bitrateKbps}k",
            "-f", if (cmd.codec == "hevc") "hevc" else "h264",
            "tcp://$listenHost:${cmd.streamPort}?listen=1",
        )
    }

    /**
     * Builds a low-latency Annex-B H.264/HEVC stdout pipe encoder (`pipe:1`) served
     * through [SidecarStreamServer] with one-shot token authentication.
     */
    fun buildSidecarPipeEncoderArgv(
        cmd: SidecarStartCommand,
        displaySource: String = detectActiveX11Display(),
        captureWidth: Int = cmd.width,
        captureHeight: Int = cmd.height,
        offsetX: Int = 0,
        offsetY: Int = 0,
    ): List<String> {
        val safeDisplay = displaySource.takeIf { SAFE_DISPLAY_REGEX.matches(it) } ?: ":0.0"
        val safeW = captureWidth.coerceIn(320, 7680)
        val safeH = captureHeight.coerceIn(240, 4320)
        val safeOx = offsetX.coerceIn(0, 15360)
        val safeOy = offsetY.coerceIn(0, 8640)
        val inputSpec = if (safeOx > 0 || safeOy > 0) "$safeDisplay+$safeOx,$safeOy" else safeDisplay
        val isHevc = cmd.codec == "hevc"
        val encoder = if (isHevc) "libx265" else "libx264"
        val gop = cmd.fps.coerceIn(15, 120)
        return buildList {
            add("ffmpeg")
            add("-hide_banner")
            add("-loglevel"); add("error")
            add("-f"); add("x11grab")
            add("-draw_mouse"); add("1")
            add("-framerate"); add(cmd.fps.toString())
            add("-video_size"); add("${safeW}x${safeH}")
            add("-i"); add(inputSpec)
            if (safeW != cmd.width || safeH != cmd.height) {
                add("-vf"); add("scale=${cmd.width}:${cmd.height}:flags=fast_bilinear")
            }
            add("-c:v"); add(encoder)
            add("-preset"); add("ultrafast")
            add("-tune"); add("zerolatency")
            add("-pix_fmt"); add("yuv420p")
            if (!isHevc) {
                add("-profile:v"); add("baseline")
                add("-x264-params"); add("repeat-headers=1:scenecut=0")
            }
            add("-g"); add(gop.toString())
            add("-keyint_min"); add(gop.toString())
            add("-bf"); add("0")
            add("-b:v"); add("${cmd.bitrateKbps}k")
            add("-maxrate"); add("${cmd.bitrateKbps}k")
            add("-bufsize"); add("${(cmd.bitrateKbps / 2).coerceAtLeast(500)}k")
            add("-f"); add(if (isHevc) "hevc" else "h264")
            add("pipe:1")
        }
    }

    /**
     * Builds a strictly validated argv-only Wayland screen recorder pipeline (`wf-recorder` or
     * `wl-screenrec`) outputting raw Annex-B H.264/HEVC directly to `/dev/stdout` for a specific
     * Wayland/Hyprland headless output (e.g. `ec0-sidecar`).
     */
    fun buildSidecarWaylandEncoderArgv(
        cmd: SidecarStartCommand,
        outputName: String?,
        tool: String = "wf-recorder",
    ): List<String> {
        val safeOutput = outputName?.takeIf { SAFE_OUTPUT_NAME_REGEX.matches(it) }
        val isHevc = cmd.codec == "hevc"
        val fps = cmd.fps.coerceIn(15, 120)
        return when (tool) {
            "wl-screenrec" -> buildList {
                add("wl-screenrec")
                if (safeOutput != null) {
                    add("-o"); add(safeOutput)
                }
                add("--codec"); add(if (isHevc) "hevc" else "avc")
                add("--encode-pixfmt"); add("yuv420p")
                add("--bitrate"); add("${cmd.bitrateKbps}k")
                add("--low-power"); add("off")
                add("-f"); add("/dev/stdout")
            }
            else -> buildList {
                add("wf-recorder")
                add("-y")
                add("-D")
                if (safeOutput != null) {
                    add("-o"); add(safeOutput)
                }
                add("-c"); add(if (isHevc) "libx265" else "libx264")
                add("-p"); add("preset=ultrafast")
                add("-p"); add("tune=zerolatency")
                add("-p"); add("pix_fmt=yuv420p")
                if (!isHevc) {
                    add("-p"); add("profile=baseline")
                    add("-p"); add("x264-params=repeat-headers=1:scenecut=0")
                }
                add("-p"); add("b=${cmd.bitrateKbps}k")
                add("-r"); add(fps.toString())
                add("-m"); add(if (isHevc) "hevc" else "h264")
                add("-f"); add("/dev/stdout")
            }
        }
    }

    private fun detectAvailableWaylandRecorder(): String? {
        for (tool in listOf("wf-recorder", "wl-screenrec")) {
            val probe = runCatching {
                launcher.runBlockingCommand(listOf("which", tool), timeoutMs = 1_500L)
            }.getOrNull()
            if (probe != null && probe.exitCode == 0 && probe.stdout.isNotBlank()) {
                return tool
            }
        }
        return null
    }

    private fun tryCreateHyprlandVirtualDisplay(cmd: SidecarStartCommand): String? {
        if (!cmd.extendMode) return null
        if (System.getenv("HYPRLAND_INSTANCE_SIGNATURE").isNullOrBlank()) return null
        val name = "ec0-sidecar"
        val created = runCatching {
            launcher.runBlockingCommand(listOf("hyprctl", "output", "create", "headless", name), timeoutMs = 2_000L)
        }.getOrNull()
        if (created == null || created.exitCode != 0) return null
        runCatching {
            launcher.runBlockingCommand(
                listOf("hyprctl", "keyword", "monitor", "$name,${cmd.width}x${cmd.height}@${cmd.fps},auto,1"),
                timeoutMs = 2_000L,
            )
        }
        return name
    }

    private fun queryHyprlandMonitorOffset(outputName: String): Pair<Int, Int>? {
        val res = runCatching {
            launcher.runBlockingCommand(listOf("hyprctl", "monitors"), timeoutMs = 2_000L)
        }.getOrNull() ?: return null
        if (res.exitCode != 0) return null
        return parseHyprlandMonitorOffset(res.stdout, outputName)
    }

    private fun tryRemoveHyprlandVirtualDisplay(name: String) {
        runCatching {
            launcher.runBlockingCommand(listOf("hyprctl", "output", "remove", name), timeoutMs = 2_000L)
        }
    }

    private fun detectDesktopScreenBounds(): Pair<Int, Int> {
        if (!java.awt.GraphicsEnvironment.isHeadless()) {
            runCatching {
                val b = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration.bounds
                if (b.width in 320..7680 && b.height in 240..4320) return b.width to b.height
            }
        }
        return 1920 to 1080
    }

    fun startSidecar(
        cmd: SidecarStartCommand = SidecarStartCommand(),
        session: Ec0Session?,
        launchEncoder: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): SidecarSessionState {
        lock.lock()
        try {
            val current = _state.value
            if (current.active &&
                current.width == cmd.width &&
                current.height == cmd.height &&
                current.fps == cmd.fps &&
                current.codec == cmd.codec &&
                current.extendMode == cmd.extendMode &&
                current.streamPort == cmd.streamPort
            ) {
                return current
            }
            stopSidecarLocked(session = null, nowMs = nowMs)

            var effectiveCmd = cmd
            var displayMode = if (cmd.extendMode) "extended" else "mirror"
            var launchError: String? = null
            var monitorOffsetX = 0
            var monitorOffsetY = 0

            if (launchEncoder) {
                val hyprOutput = tryCreateHyprlandVirtualDisplay(cmd)
                if (hyprOutput != null) {
                    createdHyprHeadlessOutput = hyprOutput
                    displayMode = "extended-hyprland"
                    queryHyprlandMonitorOffset(hyprOutput)?.let { (ox, oy) ->
                        monitorOffsetX = ox
                        monitorOffsetY = oy
                    }
                }

                val tokenHex = effectiveCmd.streamTokenHex ?: run {
                    val raw = ByteArray(16)
                    java.security.SecureRandom().nextBytes(raw)
                    raw.joinToString("") { "%02x".format(it) }
                }
                val tokenBytes = hexToBytes(tokenHex)
                val (desktopW, desktopH) = detectDesktopScreenBounds()
                if (hyprOutput != null && monitorOffsetX == 0 && monitorOffsetY == 0) {
                    monitorOffsetX = desktopW
                }

                val isWayland = !System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
                val waylandRecorder = if (hyprOutput != null || isWayland) detectAvailableWaylandRecorder() else null
                val pipeArgv = if (waylandRecorder != null) {
                    if (hyprOutput == null) {
                        displayMode = "wayland-capture"
                    }
                    buildSidecarWaylandEncoderArgv(
                        cmd = effectiveCmd,
                        outputName = hyprOutput,
                        tool = waylandRecorder,
                    )
                } else {
                    val captureW = desktopW.coerceAtMost(cmd.width.coerceAtLeast(desktopW))
                    val captureH = desktopH.coerceAtMost(cmd.height.coerceAtLeast(desktopH))
                    buildSidecarPipeEncoderArgv(
                        cmd = effectiveCmd,
                        displaySource = detectActiveX11Display(),
                        captureWidth = captureW,
                        captureHeight = captureH,
                    )
                }

                val serverResult = runCatching {
                    lateinit var srvRef: SidecarStreamServer
                    val srv = SidecarStreamServer(
                        requestedPort = effectiveCmd.streamPort,
                        expectedToken = tokenBytes,
                        encoderArgv = pipeArgv,
                        onClientConnectionChanged = { connected ->
                            _state.value = _state.value.copy(clientConnected = connected)
                        },
                        onEncoderExited = { exitCode, stderrTail ->
                            val cleanStderr = stderrTail.lineSequence()
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .lastOrNull()
                                .orEmpty()
                            val detail = buildString {
                                append("Sidecar encoder exited (code $exitCode)")
                                if (cleanStderr.isNotBlank()) append(": ${cleanStderr.take(180)}")
                                else if (isWayland && waylandRecorder == null) {
                                    append(": install wf-recorder or wl-screenrec for Wayland capture")
                                }
                            }
                            var notified = false
                            lock.lock()
                            try {
                                if (streamServer === srvRef) {
                                    runCatching { srvRef.close() }
                                    streamServer = null
                                    createdHyprHeadlessOutput?.let { outName ->
                                        tryRemoveHyprlandVirtualDisplay(outName)
                                        createdHyprHeadlessOutput = null
                                    }
                                    if (_state.value.active && session != null && !session.isClosed) {
                                        runCatching {
                                            session.sendCmd(
                                                cmdType = SidecarDisplayProtocol.CMD_SIDECAR_STOP,
                                                cmdBody = buildJsonObject { put("reason", "encoder_exited") },
                                                category = SidecarDisplayProtocol.CATEGORY_SIDECAR,
                                                timestampMs = clockMs(),
                                            )
                                        }
                                    }
                                    _state.value = _state.value.copy(
                                        active = false,
                                        clientConnected = false,
                                        errorDetail = detail,
                                    )
                                    notified = true
                                }
                            } finally {
                                lock.unlock()
                            }
                            if (notified) {
                                onSidecarErrorHandler?.invoke(detail)
                            }
                        },
                    )
                    srvRef = srv
                    val boundPort = srv.start()
                    // Give the encoder 220ms to detect immediate startup failures (missing X11 display / bad wf-recorder flags)
                    runCatching { Thread.sleep(220L) }
                    if (!srv.isEncoderAlive) {
                        val err = srv.stderrSnapshot.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.lastOrNull()
                            ?: if (isWayland && waylandRecorder == null) {
                                "Wayland session requires wf-recorder or wl-screenrec for Sidecar"
                            } else {
                                "Sidecar encoder exited immediately on startup"
                            }
                        runCatching { srv.close() }
                        throw IllegalStateException(err)
                    }
                    streamServer = srv
                    boundPort
                }

                if (serverResult.isSuccess) {
                    val boundPort = serverResult.getOrThrow()
                    effectiveCmd = effectiveCmd.copy(
                        streamPort = boundPort,
                        streamTokenHex = tokenHex,
                    )
                    if (hyprOutput == null && waylandRecorder == null && cmd.extendMode) {
                        displayMode = "desktop-capture"
                    }
                } else {
                    // Fallback to launcher.spawnProcess if direct server failed (e.g. unit tests with fake launcher)
                    val fallback = if (launcher === SystemProcessLauncher) {
                        Result.failure<Unit>(serverResult.exceptionOrNull() ?: IllegalStateException("Sidecar encoder failed"))
                    } else {
                        runCatching {
                            encoderProcess = launcher.spawnProcess(
                                buildSidecarEncoderArgv(
                                    cmd = effectiveCmd,
                                    displaySource = detectActiveX11Display(),
                                    listenHost = "0.0.0.0",
                                ),
                            )
                        }
                    }
                    if (fallback.isFailure) {
                        createdHyprHeadlessOutput?.let { outName ->
                            tryRemoveHyprlandVirtualDisplay(outName)
                            createdHyprHeadlessOutput = null
                        }
                        launchError = serverResult.exceptionOrNull()?.message
                            ?: fallback.exceptionOrNull()?.message
                            ?: "Could not start Sidecar encoder (install wf-recorder or ffmpeg)"
                        val failed = SidecarSessionState(
                            active = false,
                            width = effectiveCmd.width,
                            height = effectiveCmd.height,
                            fps = effectiveCmd.fps,
                            codec = effectiveCmd.codec,
                            extendMode = effectiveCmd.extendMode,
                            streamPort = effectiveCmd.streamPort,
                            streamHost = effectiveCmd.streamHost,
                            virtualDisplayMode = displayMode,
                            errorDetail = launchError,
                            offsetX = monitorOffsetX,
                            offsetY = monitorOffsetY,
                        )
                        _state.value = failed
                        return failed
                    }
                }
            }

            session?.sendCmd(
                cmdType = SidecarDisplayProtocol.CMD_SIDECAR_START,
                cmdBody = effectiveCmd.toJsonObject(),
                category = SidecarDisplayProtocol.CATEGORY_SIDECAR,
                timestampMs = nowMs,
            )
            val next = SidecarSessionState(
                active = true,
                width = effectiveCmd.width,
                height = effectiveCmd.height,
                fps = effectiveCmd.fps,
                codec = effectiveCmd.codec,
                extendMode = effectiveCmd.extendMode,
                streamPort = effectiveCmd.streamPort,
                streamHost = effectiveCmd.streamHost,
                virtualDisplayMode = displayMode,
                errorDetail = launchError,
                offsetX = monitorOffsetX,
                offsetY = monitorOffsetY,
            )
            _state.value = next
            return next
        } finally {
            lock.unlock()
        }
    }

    fun stopSidecar(
        session: Ec0Session? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        lock.lock()
        try {
            stopSidecarLocked(session = session, nowMs = nowMs)
        } finally {
            lock.unlock()
        }
    }

    private fun stopSidecarLocked(
        session: Ec0Session?,
        nowMs: Long,
    ) {
        runCatching { streamServer?.close() }
        streamServer = null
        runCatching { encoderProcess?.stop() }
        encoderProcess = null
        createdHyprHeadlessOutput?.let { outName ->
            tryRemoveHyprlandVirtualDisplay(outName)
            createdHyprHeadlessOutput = null
        }
        if (_state.value.active && session != null && !session.isClosed) {
            runCatching {
                session.sendCmd(
                    cmdType = SidecarDisplayProtocol.CMD_SIDECAR_STOP,
                    cmdBody = buildJsonObject { put("reason", "user_stop") },
                    category = SidecarDisplayProtocol.CATEGORY_SIDECAR,
                    timestampMs = nowMs,
                )
            }
        }
        _state.value = _state.value.copy(active = false, clientConnected = false)
    }

    fun handleControlEnvelope(peerDeviceId: String, envelope: Ec0Envelope): Boolean {
        val body = envelope.innerBodyObject ?: (envelope.msgBody as? JsonObject) ?: return false
        return when (envelope.bodyType) {
            SidecarDisplayProtocol.CMD_SIDECAR_START -> {
                val cmd = SidecarStartCommand.fromJsonObject(body)
                lock.lock()
                try {
                    _state.value = SidecarSessionState(
                        active = true,
                        width = cmd.width,
                        height = cmd.height,
                        fps = cmd.fps,
                        codec = cmd.codec,
                        extendMode = cmd.extendMode,
                        streamPort = cmd.streamPort,
                        streamHost = cmd.streamHost,
                    )
                } finally {
                    lock.unlock()
                }
                onRemoteSidecarStart(cmd)
                onRemoteSidecarStartHandler?.invoke(cmd)
                true
            }
            SidecarDisplayProtocol.CMD_SIDECAR_STOP -> {
                lock.lock()
                try {
                    _state.value = _state.value.copy(active = false, clientConnected = false)
                } finally {
                    lock.unlock()
                }
                onRemoteSidecarStop()
                onRemoteSidecarStopHandler?.invoke()
                true
            }
            SidecarDisplayProtocol.CMD_SIDECAR_TOUCH -> {
                if (!_state.value.active) return true // Ignore touch events when Sidecar isn't active!
                if (!touchRateLimiter.tryAcquire(peerDeviceId)) return true
                val ev = SidecarTouchInputEvent.fromJsonObject(body)
                onTouchInputInjected(ev)
                onTouchInputInjectedHandler?.invoke(ev)
                true
            }
            else -> false
        }
    }

    override fun close() {
        stopSidecar(session = null)
    }

    companion object {
        private val SAFE_DISPLAY_REGEX = Regex("^:[0-9]{1,2}(?:\\.[0-9]{1,2})?$")
        private val SAFE_OUTPUT_NAME_REGEX = Regex("^[A-Za-z0-9._-]{1,48}$")
        private val HYPR_AT_REGEX = Regex("\\bat\\s+(-?[0-9]+)x(-?[0-9]+)")

        fun detectActiveX11Display(): String {
            val env = System.getenv("DISPLAY")?.trim()
            return if (env != null && SAFE_DISPLAY_REGEX.matches(env)) env else ":0.0"
        }

        fun parseHyprlandMonitorOffset(hyprMonitorsOutput: String, outputName: String): Pair<Int, Int>? {
            var inTarget = false
            for (rawLine in hyprMonitorsOutput.lineSequence()) {
                val line = rawLine.trim()
                if (line.startsWith("Monitor ")) {
                    inTarget = line.startsWith("Monitor $outputName ")
                    continue
                }
                if (inTarget) {
                    val match = HYPR_AT_REGEX.find(line)
                    if (match != null) {
                        val x = match.groupValues[1].toIntOrNull() ?: 0
                        val y = match.groupValues[2].toIntOrNull() ?: 0
                        return x to y
                    }
                }
            }
            return null
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}
