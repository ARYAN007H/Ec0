/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Continuity and handoff services (JVM / desktop & Android):
 *   1. UsbAdbTunnelCoordinator — USB-C `adb forward` tunnel for `ec0-engine` (`:49880`)
 *      and `CamDroid` (`:4747`).
 *   2. ContinuityVirtualMicBridge — PipeWire / PulseAudio virtual microphone
 *      (`pactl load-module module-pipe-source`) and A/V timestamp drift tracking.
 *   3. HandoffAndProximityService — Browser/app URL handoff (`xdg-open`), remote
 *      workstation lock (`loginctl lock-session`), and Find My Phone ring commands.
 *   4. LocalDaemonIpcServer & LocalDaemonIpcClient — Authenticated loopback IPC so
 *      file manager integrations (`--send-files`) and CLI commands reach the running daemon.
 *   5. TransferThroughputTracker — Exponential moving-average (EMA) speed & ETA tracker.
 */
package ec0.core.engine.services

import ec0.core.engine.CanonicalJson
import ec0.core.engine.Ec0Envelope
import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.crypto.EncryptedIdentityStore
import ec0.core.engine.protocol.CamDroidConstants
import ec0.core.engine.protocol.FindMyRingCommand
import ec0.core.engine.protocol.HandoffActivityInfo
import ec0.core.engine.protocol.HandoffOpenCommand
import ec0.core.engine.protocol.HandoffProtocol
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.protocol.WorkstationLockCommand
import ec0.core.engine.transport.Ec0Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class UsbConnectedAndroidDevice(
    val serial: String,
    val model: String,
)

data class UsbTunnelStatus(
    val serial: String,
    val model: String,
    val engineLocalPort: Int,
    val camDroidLocalPort: Int,
    val establishedAtMs: Long,
)

/**
 * Probes `adb devices -l` for physical USB-C Android devices and establishes
 * deterministic `adb -s <serial> forward tcp:<local> tcp:<remote>` tunnels for
 * `ec0-engine` (`49880`) and `CamDroid` (`4747`).
 */
class UsbAdbTunnelCoordinator(
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val adbBinary: String = "adb",
) {
    private val _activeTunnel = MutableStateFlow<UsbTunnelStatus?>(null)
    val activeTunnel: StateFlow<UsbTunnelStatus?> = _activeTunnel.asStateFlow()

    /**
     * Parses `adb devices -l` stdout into physical USB-C connected devices, ignoring
     * TCP/IP wireless ADB endpoints (`<ip>:<port>`).
     */
    fun parseUsbDevicesOutput(stdout: String): List<UsbConnectedAndroidDevice> {
        val result = mutableListOf<UsbConnectedAndroidDevice>()
        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("List of devices") || line.startsWith("*")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2) continue
            val serial = parts[0]
            val state = parts[1]
            if (state != "device") continue
            if (serial.contains(":")) continue
            if (!SAFE_SERIAL_REGEX.matches(serial)) continue
            val modelToken = parts.firstOrNull { it.startsWith("model:") }
                ?.substringAfter("model:")
                ?.replace('_', ' ')
                ?: "Android USB Device"
            result.add(UsbConnectedAndroidDevice(serial = serial, model = modelToken))
        }
        return result
    }

    fun buildForwardCommand(serial: String, localPort: Int, remotePort: Int): List<String> {
        require(SAFE_SERIAL_REGEX.matches(serial)) { "Invalid ADB serial: $serial" }
        require(localPort in 1..65535 && remotePort in 1..65535) { "Invalid port range" }
        return listOf(adbBinary, "-s", serial, "forward", "tcp:$localPort", "tcp:$remotePort")
    }

    fun probeAndEstablishUsbTunnel(
        enginePort: Int = EngineConstants.PRIMARY_PORT,
        camDroidPort: Int = CamDroidConstants.DEFAULT_TCP_PORT,
        nowMs: Long = System.currentTimeMillis(),
    ): UsbTunnelStatus? {
        val listRes = runCatching {
            launcher.runBlockingCommand(listOf(adbBinary, "devices", "-l"), timeoutMs = 2_500L)
        }.getOrNull() ?: return null
        if (listRes.exitCode != 0) return null

        val usbDevice = parseUsbDevicesOutput(listRes.stdout).firstOrNull()
        if (usbDevice == null) {
            _activeTunnel.value = null
            return null
        }

        val engineOk = runCatching {
            launcher.runBlockingCommand(
                buildForwardCommand(usbDevice.serial, enginePort, EngineConstants.PRIMARY_PORT),
                timeoutMs = 2_500L,
            ).exitCode == 0
        }.getOrDefault(false)

        if (!engineOk) {
            _activeTunnel.value = null
            return null
        }

        runCatching {
            launcher.runBlockingCommand(
                buildForwardCommand(usbDevice.serial, camDroidPort, CamDroidConstants.DEFAULT_TCP_PORT),
                timeoutMs = 2_500L,
            )
        }

        val status = UsbTunnelStatus(
            serial = usbDevice.serial,
            model = usbDevice.model,
            engineLocalPort = enginePort,
            camDroidLocalPort = camDroidPort,
            establishedAtMs = nowMs,
        )
        _activeTunnel.value = status
        return status
    }

    fun tearDownUsbTunnel(): Boolean {
        val current = _activeTunnel.value ?: return false
        _activeTunnel.value = null
        return runCatching {
            launcher.runBlockingCommand(
                listOf(adbBinary, "-s", current.serial, "forward", "--remove-all"),
                timeoutMs = 2_000L,
            ).exitCode == 0
        }.getOrDefault(false)
    }

    companion object {
        private val SAFE_SERIAL_REGEX = Regex("^[A-Za-z0-9._-]+$")
    }
}

/**
 * Manages a Linux PipeWire / PulseAudio virtual microphone source (`CamDroidMic`)
 * backed by a named PCM pipe (`module-pipe-source`) and computes A/V timestamp
 * drift from `CamDroidV2Packet` capture timestamps.
 */
class ContinuityVirtualMicBridge(
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val pactlBinary: String = "pactl",
    val pipeFilePath: String = defaultSecurePipePath(),
) {
    companion object {
        /**
         * Resolves a user-private `0700` runtime path (`$XDG_RUNTIME_DIR/ec0/camdroid-mic.pcm`
         * or `~/.config/ec0/run/camdroid-mic.pcm`) instead of world-writable `/tmp`
         * to prevent local symlink-clobber / eavesdropping attacks.
         */
        fun defaultSecurePipePath(): String {
            val xdgRuntime = System.getenv("XDG_RUNTIME_DIR")?.trim().orEmpty()
            val runDir = if (xdgRuntime.isNotEmpty() && File(xdgRuntime).isDirectory) {
                File(xdgRuntime, "ec0")
            } else {
                File(EncryptedIdentityStore.defaultConfigDir(), "run")
            }
            EncryptedIdentityStore.ensureDirectoryPermissions(runDir)
            return File(runDir, "camdroid-mic.pcm").absolutePath
        }
    }

    private val _virtualMicActive = MutableStateFlow(false)
    val virtualMicActive: StateFlow<Boolean> = _virtualMicActive.asStateFlow()

    private val _loadedModuleId = MutableStateFlow<Int?>(null)
    val loadedModuleId: StateFlow<Int?> = _loadedModuleId.asStateFlow()

    private val _avDriftMs = MutableStateFlow(0L)
    val avDriftMs: StateFlow<Long> = _avDriftMs.asStateFlow()

    fun buildLoadPipeSourceCommand(
        sourceName: String = "CamDroidMic",
        sampleRateHz: Int = 48_000,
        channels: Int = 1,
    ): List<String> = listOf(
        pactlBinary,
        "load-module",
        "module-pipe-source",
        "source_name=$sourceName",
        "file=$pipeFilePath",
        "format=s16le",
        "rate=$sampleRateHz",
        "channels=$channels",
        "source_properties=device.description=CamDroid_Continuity_Mic",
    )

    fun buildUnloadModuleCommand(moduleId: Int): List<String> =
        listOf(pactlBinary, "unload-module", moduleId.toString())

    fun enableVirtualMic(): Boolean {
        if (_virtualMicActive.value) return true
        val res = runCatching {
            launcher.runBlockingCommand(buildLoadPipeSourceCommand(), timeoutMs = 3_000L)
        }.getOrNull() ?: return false
        if (res.exitCode != 0) return false
        val modId = res.stdout.trim().toIntOrNull()
        _loadedModuleId.value = modId
        _virtualMicActive.value = true
        return true
    }

    fun disableVirtualMic(): Boolean {
        val modId = _loadedModuleId.value
        _virtualMicActive.value = false
        _loadedModuleId.value = null
        if (modId == null) return true
        return runCatching {
            launcher.runBlockingCommand(buildUnloadModuleCommand(modId), timeoutMs = 3_000L).exitCode == 0
        }.getOrDefault(false)
    }

    /**
     * Computes A/V drift in milliseconds (`(videoCaptureNs - audioCaptureNs) / 1_000_000`)
     * from `CamDroidV2Packet` hardware timestamps.
     */
    fun recordCaptureTimestamps(videoCaptureNs: Long, audioCaptureNs: Long): Long {
        val drift = (videoCaptureNs - audioCaptureNs) / 1_000_000L
        _avDriftMs.value = drift
        return drift
    }
}

/**
 * Coordinates Seamless App/Browser URL Handoff (`xdg-open`), remote workstation lock
 * (`loginctl lock-session`), and "Find My Phone" DND-override siren (`find_my_ring`).
 */
class HandoffAndProximityService(
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val onHandoffOpenRequested: (HandoffOpenCommand) -> Unit = {},
    private val onWorkstationLockRequested: (WorkstationLockCommand) -> Unit = {},
    /**
     * Phone-side ring executor hook. Assigned by the Android host service so incoming
     * `CMD_FIND_MY_RING` commands trigger the device ringtone / siren.
     */
    var onFindMyRingRequested: (FindMyRingCommand) -> Unit = {},
    var onHandoffOpenHandler: ((HandoffOpenCommand) -> Unit)? = null,
) {
    private val _remoteHandoffActivity = MutableStateFlow<HandoffActivityInfo?>(null)
    val remoteHandoffActivity: StateFlow<HandoffActivityInfo?> = _remoteHandoffActivity.asStateFlow()

    private val _findMyRinging = MutableStateFlow(false)
    val findMyRinging: StateFlow<Boolean> = _findMyRinging.asStateFlow()

    fun buildXdgOpenCommand(rawUrl: String): List<String> {
        val safeUrl = HandoffProtocol.validateSafeHandoffUrl(rawUrl)
        return listOf("xdg-open", safeUrl)
    }

    fun buildLoginctlLockCommand(): List<String> =
        listOf("loginctl", "lock-session")

    fun publishHandoffActivity(
        activity: HandoffActivityInfo,
        session: Ec0Session?,
        nowMs: Long = System.currentTimeMillis(),
    ): Ec0Envelope? {
        return session?.sendInfo(
            infoType = HandoffProtocol.INFO_HANDOFF_ACTIVITY,
            infoBody = activity.toJsonObject(),
            category = HandoffProtocol.CATEGORY_HANDOFF,
            timestampMs = nowMs,
        )
    }

    fun sendHandoffOpen(
        url: String,
        title: String = "",
        scrollPermille: Int = 0,
        session: Ec0Session?,
        nowMs: Long = System.currentTimeMillis(),
    ): Ec0Envelope? {
        val cmd = HandoffOpenCommand(url = url, title = title, scrollPermille = scrollPermille)
        return session?.sendCmd(
            cmdType = HandoffProtocol.CMD_HANDOFF_OPEN,
            cmdBody = cmd.toJsonObject(),
            category = HandoffProtocol.CATEGORY_HANDOFF,
            timestampMs = nowMs,
        )
    }

    fun clearRemoteHandoff() {
        _remoteHandoffActivity.value = null
    }

    fun openActiveRemoteHandoffLocally(): Boolean {
        val activity = _remoteHandoffActivity.value ?: return false
        val argv = buildXdgOpenCommand(activity.url)
        val ok = runCatching {
            launcher.runBlockingCommand(argv, timeoutMs = 3_000L).exitCode == 0
        }.getOrDefault(false)
        if (ok) {
            _remoteHandoffActivity.value = null
        }
        return ok
    }

    fun triggerFindMyPhoneRing(
        start: Boolean = true,
        durationSeconds: Int = 15,
        session: Ec0Session?,
        nowMs: Long = System.currentTimeMillis(),
    ): Ec0Envelope? {
        val cmd = FindMyRingCommand(
            action = if (start) FindMyRingCommand.ACTION_START_RING else FindMyRingCommand.ACTION_STOP_RING,
            durationSeconds = durationSeconds,
            overrideDnd = true,
        )
        _findMyRinging.value = start
        return session?.sendCmd(
            cmdType = ProximitySecurityProtocol.CMD_FIND_MY_RING,
            cmdBody = cmd.toJsonObject(),
            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
            timestampMs = nowMs,
        )
    }

    fun lockLocalWorkstation(): Boolean {
        return runCatching {
            launcher.runBlockingCommand(buildLoginctlLockCommand(), timeoutMs = 3_000L).exitCode == 0
        }.getOrDefault(false)
    }

    fun sendRemoteWorkstationLock(
        session: Ec0Session?,
        nowMs: Long = System.currentTimeMillis(),
    ): Ec0Envelope? {
        val cmd = WorkstationLockCommand(action = WorkstationLockCommand.ACTION_LOCK)
        return session?.sendCmd(
            cmdType = ProximitySecurityProtocol.CMD_WORKSTATION_LOCK,
            cmdBody = cmd.toJsonObject(),
            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
            timestampMs = nowMs,
        )
    }

    fun handleControlEnvelope(envelope: Ec0Envelope): Boolean {
        val body = envelope.innerBodyObject ?: (envelope.msgBody as? JsonObject) ?: return false
        return when (envelope.bodyType) {
            HandoffProtocol.INFO_HANDOFF_ACTIVITY -> {
                _remoteHandoffActivity.value = HandoffActivityInfo.fromJsonObject(body)
                true
            }
            HandoffProtocol.CMD_HANDOFF_OPEN -> {
                val cmd = HandoffOpenCommand.fromJsonObject(body)
                val safeUrl = runCatching { HandoffProtocol.validateSafeHandoffUrl(cmd.url) }.getOrNull() ?: return false
                _remoteHandoffActivity.value = HandoffActivityInfo(
                    activityId = "handoff-${envelope.seq}",
                    title = cmd.title,
                    url = safeUrl,
                    sourceApp = "Handoff",
                    scrollPermille = cmd.scrollPermille,
                    timestampMs = envelope.timestamp,
                )
                val safeCmd = cmd.copy(url = safeUrl)
                onHandoffOpenRequested(safeCmd)
                val customHandler = onHandoffOpenHandler
                if (customHandler != null) {
                    customHandler(safeCmd)
                } else {
                    runCatching {
                        launcher.runBlockingCommand(buildXdgOpenCommand(safeUrl), timeoutMs = 3_000L)
                    }
                }
                true
            }
            ProximitySecurityProtocol.CMD_WORKSTATION_LOCK -> {
                val cmd = WorkstationLockCommand.fromJsonObject(body)
                onWorkstationLockRequested(cmd)
                if (cmd.action == WorkstationLockCommand.ACTION_LOCK) {
                    lockLocalWorkstation()
                }
                true
            }
            ProximitySecurityProtocol.CMD_FIND_MY_RING -> {
                val cmd = FindMyRingCommand.fromJsonObject(body)
                _findMyRinging.value = (cmd.action == FindMyRingCommand.ACTION_START_RING)
                onFindMyRingRequested(cmd)
                true
            }
            else -> false
        }
    }
}

/**
 * Authenticated loopback CLI IPC server (`127.0.0.1`) so Dolphin / Nautilus
 * right-click integrations (`ec0-desktop --send-files ...`) can hand file paths
 * to an already-running `ec0` desktop daemon without launching a second JVM.
 */
class LocalDaemonIpcServer(
    private val descriptorFile: File = File(EncryptedIdentityStore.defaultConfigDir(), "daemon_ipc.json"),
    private val onSendFilesRequested: (List<File>) -> Unit,
    private val onCommandRequested: ((cmd: String, payload: JsonObject) -> JsonObject)? = null,
) : Closeable {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val acceptExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ec0-daemon-ipc-accept").apply { isDaemon = true }
    }
    private val clientExecutor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "ec0-daemon-ipc-worker").apply { isDaemon = true }
    }

    var boundPort: Int = 0
        private set

    var authTokenHex: String = ""
        private set

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val tokenBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        authTokenHex = tokenBytes.toHex()

        val sock = ServerSocket()
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        serverSocket = sock
        boundPort = sock.localPort

        val descriptorJson = buildJsonObject {
            put("port", boundPort)
            put("token", authTokenHex)
        }
        EncryptedIdentityStore.ensureDirectoryPermissions(descriptorFile.parentFile ?: File("."))
        EncryptedIdentityStore.atomicWriteText(descriptorFile, CanonicalJson.encode(descriptorJson))

        acceptExecutor.execute {
            while (running.get() && !sock.isClosed) {
                val client = runCatching { sock.accept() }.getOrNull() ?: break
                runCatching {
                    clientExecutor.execute {
                        runCatching { handleClient(client) }.onFailure {
                            runCatching { client.close() }
                        }
                    }
                }.onFailure {
                    runCatching { client.close() }
                }
            }
        }
        return boundPort
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 2_000
            val line = readBoundedLine(sock.getInputStream(), MAX_IPC_LINE_BYTES) ?: return
            val obj = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return
            val token = (obj["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
            val tokenOk = token.length == authTokenHex.length &&
                ec0.core.engine.EngineEncoding.constantTimeEquals(
                    token.encodeToByteArray(),
                    authTokenHex.encodeToByteArray(),
                )
            if (!tokenOk) {
                writeResponse(sock, ok = false, message = "unauthorized")
                return
            }
            val cmd = (obj["cmd"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
                ?: "send_files"
            if (cmd == "send_files") {
                val pathsArr = obj["files"] as? JsonArray ?: JsonArray(emptyList())
                val files = pathsArr.take(MAX_IPC_FILES).mapNotNull { el ->
                    val raw = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                    if (raw.contains('\u0000')) return@mapNotNull null
                    File(raw).takeIf { it.exists() }
                }
                if (files.isNotEmpty()) {
                    onSendFilesRequested(files)
                }
                writeResponse(sock, ok = true, message = "queued:${files.size}")
                return
            }
            val handler = onCommandRequested
            if (handler == null) {
                writeResponse(sock, ok = false, message = "unsupported_cmd:$cmd")
                return
            }
            val data = runCatching { handler(cmd, obj) }.getOrElse { err ->
                writeResponse(sock, ok = false, message = "error:${err.javaClass.simpleName}")
                return
            }
            val resp = buildJsonObject {
                put("cmd", cmd)
                put("data", data)
                put("ok", true)
            }
            runCatching {
                val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
                writer.write(resp.toString() + "\n")
                writer.flush()
            }
        }
    }

    private fun readBoundedLine(input: java.io.InputStream, maxBytes: Int): String? {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < maxBytes) {
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        if (out.size() == 0) return null
        return out.toString(StandardCharsets.UTF_8)
    }

    private fun writeResponse(sock: Socket, ok: Boolean, message: String) {
        runCatching {
            val resp = buildJsonObject {
                put("message", message)
                put("ok", ok)
            }
            val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
            writer.write(CanonicalJson.encode(resp) + "\n")
            writer.flush()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        runCatching { descriptorFile.delete() }
        acceptExecutor.shutdownNow()
        clientExecutor.shutdownNow()
    }

    companion object {
        const val MAX_IPC_LINE_BYTES: Int = 64 * 1024
        const val MAX_IPC_FILES: Int = 128
    }
}

object LocalDaemonIpcClient {
    /**
     * Sends any authenticated JSON command to an already-running local `ec0` daemon
     * (used by CLI flags, GNOME/KDE applets, browser Native Messaging host, and thin UI).
     */
    fun sendCommandToRunningDaemon(
        cmd: String,
        extraFields: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
        descriptorFile: File = File(EncryptedIdentityStore.defaultConfigDir(), "daemon_ipc.json"),
        timeoutMs: Int = 1_500,
    ): JsonObject? {
        if (!descriptorFile.isFile) return null
        return try {
            val obj = Json.parseToJsonElement(descriptorFile.readText()) as? JsonObject ?: return null
            val port = (obj["port"] as? JsonPrimitive)?.intOrNull ?: return null
            val token = (obj["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null

            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                sock.soTimeout = timeoutMs
                val req = buildJsonObject {
                    put("cmd", cmd)
                    put("token", token)
                    for ((k, v) in extraFields) {
                        if (k != "cmd" && k != "token") put(k, v)
                    }
                }
                val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
                writer.write(req.toString() + "\n")
                writer.flush()

                val respLine = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8)).readLine()
                    ?: return null
                Json.parseToJsonElement(respLine) as? JsonObject
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Attempts to hand off [filePaths] to an already-running local `ec0` daemon
     * via [descriptorFile]. Returns `true` if the running daemon accepted the batch.
     */
    fun trySendFilesToRunningDaemon(
        filePaths: List<String>,
        descriptorFile: File = File(EncryptedIdentityStore.defaultConfigDir(), "daemon_ipc.json"),
        timeoutMs: Int = 1_500,
    ): Boolean {
        val resp = sendCommandToRunningDaemon(
            cmd = "send_files",
            extraFields = mapOf(
                "files" to buildJsonArray {
                    for (p in filePaths) add(JsonPrimitive(p))
                },
            ),
            descriptorFile = descriptorFile,
            timeoutMs = timeoutMs,
        ) ?: return false
        return (resp["ok"] as? JsonPrimitive)?.content == "true"
    }
}

data class TransferSpeedSample(
    val bytesPerSecond: Long,
    val etaSeconds: Long,
) {
    val formattedSpeed: String
        get() = when {
            bytesPerSecond <= 0L -> ""
            bytesPerSecond >= 1024L * 1024L -> {
                val mbps = bytesPerSecond.toDouble() / (1024.0 * 1024.0)
                "${(mbps * 10.0).toLong() / 10.0} MB/s"
            }
            bytesPerSecond >= 1024L -> "${bytesPerSecond / 1024L} KB/s"
            else -> "$bytesPerSecond B/s"
        }

    val formattedEta: String
        get() {
            if (bytesPerSecond <= 0L) return ""
            val mins = (etaSeconds / 60L).coerceAtLeast(0L).toString().padStart(2, '0')
            val secs = (etaSeconds % 60L).coerceAtLeast(0L).toString().padStart(2, '0')
            return "$mins:$secs"
        }

    fun formatTabular(): String {
        val mbps = bytesPerSecond.toDouble() / (1024.0 * 1024.0)
        val mbpsFormatted = ((mbps * 10.0).toLong() / 10.0).toString()
        val mins = (etaSeconds / 60L).coerceAtLeast(0L).toString().padStart(2, '0')
        val secs = (etaSeconds % 60L).coerceAtLeast(0L).toString().padStart(2, '0')
        return "$mbpsFormatted MB/s · ETA $mins:$secs"
    }
}

/**
 * Exponential Moving Average (EMA) transfer throughput & ETA tracker.
 */
class TransferThroughputTracker(
    private val alphaPermille: Int = 350,
) {
    private data class State(
        val lastBytes: Long,
        val lastTimestampMs: Long,
        val emaBytesPerSec: Long,
    )

    private val states = ConcurrentHashMap<String, State>()

    fun recordProgress(
        transferId: String,
        transferredBytes: Long,
        totalBytes: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): TransferSpeedSample {
        val prev = states[transferId]
        if (prev == null) {
            states[transferId] = State(transferredBytes, nowMs, 0L)
            return TransferSpeedSample(bytesPerSecond = 0L, etaSeconds = 0L)
        }
        val dtMs = (nowMs - prev.lastTimestampMs).coerceAtLeast(1L)
        val dBytes = (transferredBytes - prev.lastBytes).coerceAtLeast(0L)
        val instantBps = (dBytes * 1_000L) / dtMs
        val nextEma = if (prev.emaBytesPerSec == 0L) {
            instantBps
        } else {
            ((instantBps * alphaPermille) + (prev.emaBytesPerSec * (1_000 - alphaPermille))) / 1_000L
        }
        states[transferId] = State(transferredBytes, nowMs, nextEma)
        val remaining = (totalBytes - transferredBytes).coerceAtLeast(0L)
        val etaSec = if (nextEma > 0L) remaining / nextEma else 0L
        return TransferSpeedSample(bytesPerSecond = nextEma, etaSeconds = etaSec)
    }

    fun remove(transferId: String) {
        states.remove(transferId)
    }
}
