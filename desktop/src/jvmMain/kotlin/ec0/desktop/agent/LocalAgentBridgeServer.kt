/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Authenticated loopback IPC bridge connecting the ultra-fast Rust `ec0-mcp`
 * Model Context Protocol server to the live ec0 desktop continuity engine.
 *
 * Security model:
 *  - Binds strictly to 127.0.0.1 (never LAN/0.0.0.0) on an ephemeral port.
 *  - Writes `~/.config/ec0/agent-bridge.json` with owner-only `0600` permissions
 *    containing a fresh per-launch 256-bit cryptographically random bearer token.
 *  - Verifies bearer token in constant time (`MessageDigest.isEqual`) on every request.
 *  - Enforces authoritative 3-tier permissions (`read_only`, `standard`, `full_control`)
 *    plus strict URL scheme, local file, and remote path traversal validation.
 */
package ec0.desktop.agent

import ec0.ui.models.McpBridgeStatusUi
import ec0.ui.models.UiBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class AgentPermissionTier(val wireName: String, val rank: Int) {
    READ_ONLY("read_only", 0),
    STANDARD("standard", 1),
    FULL_CONTROL("full_control", 2);

    companion object {
        fun parse(raw: String?): AgentPermissionTier = when (raw?.trim()?.lowercase()) {
            "read_only", "readonly", "read" -> READ_ONLY
            "full_control", "full", "admin" -> FULL_CONTROL
            else -> STANDARD
        }
    }
}

class LocalAgentBridgeServer(
    private val uiBridge: UiBridge,
    private val pushClipboardText: (String) -> Boolean,
    private val reconnectDevices: (String?) -> Int,
    private val descriptorFile: File = defaultDescriptorFile(),
    initialTier: AgentPermissionTier = AgentPermissionTier.STANDARD,
) : Closeable {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val running = AtomicBoolean(false)
    private val tierRef = AtomicReference(initialTier)
    private val serverSocketRef = AtomicReference<ServerSocket?>(null)
    private val tokenBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val tokenHex: String = tokenBytes.joinToString("") { "%02x".format(it) }
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "ec0-agent-bridge").apply { isDaemon = true }
    }

    private val _status = MutableStateFlow(
        McpBridgeStatusUi(
            enabled = false,
            running = false,
            port = 0,
            permissionTier = initialTier.wireName,
            bridgeFilePath = descriptorFile.absolutePath,
            toolCount = TOOL_REQUIRED_TIERS.size,
        ),
    )
    val status: StateFlow<McpBridgeStatusUi> = _status.asStateFlow()

    val boundPort: Int
        get() = serverSocketRef.get()?.localPort ?: 0

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocketRef.set(server)
        writeDescriptorFile(server.localPort)
        _status.value = _status.value.copy(
            enabled = true,
            running = true,
            port = server.localPort,
            permissionTier = tierRef.get().wireName,
        )
        executor.submit { acceptLoop(server) }
        return server.localPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocketRef.getAndSet(null)?.close() }
        runCatching { if (descriptorFile.exists()) descriptorFile.delete() }
        _status.value = _status.value.copy(
            enabled = false,
            running = false,
            port = 0,
        )
    }

    fun updatePermissionTier(rawTier: String) {
        val next = AgentPermissionTier.parse(rawTier)
        tierRef.set(next)
        if (running.get() && boundPort > 0) {
            writeDescriptorFile(boundPort)
        }
        _status.value = _status.value.copy(permissionTier = next.wireName)
    }

    override fun close() {
        stop()
        executor.shutdownNow()
    }

    private fun writeDescriptorFile(port: Int) {
        val parent = descriptorFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val content = buildJsonObject {
            put("host", "127.0.0.1")
            put("port", port)
            put("token", tokenHex)
            put("permissionTier", tierRef.get().wireName)
            put("pid", ProcessHandle.current().pid())
        }.toString()
        descriptorFile.writeText(content)
        runCatching {
            Files.setPosixFilePermissions(
                descriptorFile.toPath(),
                PosixFilePermissions.fromString("rw-------"),
            )
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            executor.submit { handleConnection(socket) }
        }
    }

    private fun handleConnection(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val out = sock.getOutputStream()
            val line = reader.readLine() ?: return
            val response = processRequestLine(line)
            out.write((response.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    internal fun processRequestLine(line: String): JsonObject {
        val req = try {
            json.parseToJsonElement(line).jsonObject
        } catch (e: Exception) {
            return errorResponse("Invalid JSON request: ${e.message}")
        }

        val suppliedToken = req["token"]?.jsonPrimitive?.content ?: ""
        if (!MessageDigest.isEqual(
                suppliedToken.toByteArray(Charsets.UTF_8),
                tokenHex.toByteArray(Charsets.UTF_8),
            )
        ) {
            return errorResponse("UNAUTHORIZED: Invalid local bridge bearer token")
        }

        val action = req["action"]?.jsonPrimitive?.content?.trim().orEmpty()
        val params = req["params"] as? JsonObject ?: buildJsonObject {}

        val requiredTier = TOOL_REQUIRED_TIERS[action]
            ?: return errorResponse("Unknown tool action '$action'")
        val currentTier = tierRef.get()
        if (currentTier.rank < requiredTier.rank) {
            return errorResponse(
                "PERMISSION_DENIED: Tool '$action' requires '${requiredTier.wireName}' tier " +
                    "(currently '${currentTier.wireName}'). Enable Full Control in ec0 Settings -> Power Mode -> AI Agents.",
            )
        }

        return try {
            val data = dispatchAction(action, params)
            _status.value = _status.value.copy(
                lastActionSummary = "$action · ok",
            )
            buildJsonObject {
                put("ok", true)
                put("data", data)
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            _status.value = _status.value.copy(
                lastActionSummary = "$action · $msg",
            )
            errorResponse(msg)
        }
    }

    private fun dispatchAction(action: String, params: JsonObject): JsonObject = when (action) {
        "ec0_get_status" -> {
            val peers = uiBridge.connectedPeers.value
            val sec = uiBridge.sessionSecurity.value
            buildJsonObject {
                put("alias", uiBridge.settings.value.alias)
                put("connectedDevices", peers.count { it.connected })
                put("pairedDevices", peers.size)
                put("activeDeviceId", uiBridge.selectedPeerDeviceId.value ?: peers.firstOrNull { it.connected }?.deviceId ?: "")
                put("focusMode", uiBridge.focusMode.value)
                put("mirrorRunning", uiBridge.mirrorRunning.value)
                put("sidecarActive", uiBridge.sidecarActive.value)
                put("universalControlEdge", uiBridge.settings.value.universalControlEdge)
                put("universalControlActive", uiBridge.universalControlHud.value.active)
                put("cameraState", uiBridge.cameraStateText.value ?: "idle")
                put("postQuantumActive", sec.postQuantumActive)
                put("cipherSuite", sec.cipherSuite)
                put("rekeyEpoch", sec.rekeyEpoch)
                put("permissionTier", tierRef.get().wireName)
                put("powerUserMode", uiBridge.settings.value.powerUserMode)
            }
        }

        "ec0_get_pairing_qr" -> {
            if (uiBridge.pairingQr.value == null || params.bool("refresh") == true) {
                uiBridge.refreshPairingQr()
                val deadline = System.currentTimeMillis() + 500L
                while (uiBridge.pairingQr.value == null && System.currentTimeMillis() < deadline) {
                    Thread.sleep(15L)
                }
            }
            val qr = uiBridge.pairingQr.value
            buildJsonObject {
                put("available", qr != null)
                put("uri", qr?.uri ?: "")
                put("pairingUri", qr?.uri ?: "")
            }
        }

        "ec0_list_devices" -> {
            val selectedId = uiBridge.selectedPeerDeviceId.value
            val peers = uiBridge.connectedPeers.value
            buildJsonObject {
                put("activeDeviceId", selectedId ?: peers.firstOrNull { it.connected }?.deviceId ?: "")
                put(
                    "pairedDevices",
                    buildJsonArray {
                        peers.forEach { p ->
                            add(
                                buildJsonObject {
                                    put("deviceId", p.deviceId)
                                    put("alias", p.alias)
                                    put("connected", p.connected)
                                    put("transport", p.transport)
                                    p.batteryPct?.let { put("batteryPct", it) }
                                    put("isCharging", p.isCharging)
                                    put("postQuantumActive", p.postQuantumActive)
                                    put("selected", p.deviceId.equals(selectedId, ignoreCase = true))
                                },
                            )
                        }
                    },
                )
                put(
                    "nearbyUnpairedCount",
                    uiBridge.devices.value.size,
                )
            }
        }

        "ec0_select_active_device" -> {
            val query = params.str("device_id") ?: error("Missing 'device_id'")
            val match = uiBridge.connectedPeers.value.firstOrNull {
                it.deviceId.equals(query, ignoreCase = true) || it.alias.equals(query, ignoreCase = true)
            } ?: error("No paired device matching '$query'")
            uiBridge.selectActivePeer(match.deviceId)
            buildJsonObject {
                put("selectedDeviceId", match.deviceId)
                put("alias", match.alias)
                put("connected", match.connected)
            }
        }

        "ec0_connect_device" -> {
            val target = params.str("device_id")
            val triggered = reconnectDevices(target)
            buildJsonObject {
                put("triggeredReconnects", triggered)
                put("target", target ?: "all")
            }
        }

        "ec0_get_clipboard" -> {
            val limit = (params.int("limit") ?: 10).coerceIn(1, 20)
            val items = uiBridge.clipboardShelf.value.take(limit)
            buildJsonObject {
                put("summary", uiBridge.clipboardSummary.value)
                put("autoSyncEnabled", uiBridge.autoSyncClipboard.value)
                put(
                    "items",
                    buildJsonArray {
                        items.forEach { item ->
                            add(
                                buildJsonObject {
                                    put("id", item.id)
                                    put("sourceDevice", item.sourceDevice)
                                    put("smartKind", item.smartKind)
                                    put("sensitive", item.sensitive)
                                    put("pinned", item.pinned)
                                    put("preview", if (item.sensitive) "[REDACTED SENSITIVE ITEM]" else item.preview)
                                    put("timestampMs", item.timestampMs)
                                },
                            )
                        }
                    },
                )
            }
        }

        "ec0_send_clipboard" -> {
            val text = params.str("text") ?: error("Missing 'text'")
            require(text.isNotEmpty() && text.length <= 262_144) { "Clipboard text out of bounds" }
            val target = params.str("target") ?: "all"
            if (target != "all") {
                resolvePeerId(target)?.let { uiBridge.selectActivePeer(it) }
            }
            val synced = pushClipboardText(text)
            if (!synced) {
                uiBridge.pushClipboardNow()
            }
            buildJsonObject {
                put("synced", true)
                put("localClipboardUpdated", synced)
                put("target", target)
                put("byteLength", text.toByteArray(Charsets.UTF_8).size)
            }
        }

        "ec0_handoff_url" -> {
            val url = validateSafeHttpUrl(params.str("url") ?: error("Missing 'url'"))
            val target = params.str("target") ?: "all"
            if (target != "all") {
                resolvePeerId(target)?.let { uiBridge.selectActivePeer(it) }
            }
            uiBridge.sendHandoffUrl(url)
            buildJsonObject {
                put("handedOff", true)
                put("url", url)
                put("target", target)
            }
        }

        "ec0_get_active_tabs" -> {
            val tab = uiBridge.activeBrowserTabHandoff.value
            val remoteUrl = uiBridge.remoteHandoffUrl.value
            buildJsonObject {
                put("remoteHandoffUrl", remoteUrl ?: "")
                if (tab != null) {
                    put(
                        "activeBrowserTab",
                        buildJsonObject {
                            put("url", tab.url)
                            put("title", tab.title)
                            put("resumeUrl", tab.resumeUrl)
                            put("mediaPositionSec", tab.mediaPositionSec)
                        },
                    )
                }
            }
        }

        "ec0_send_file" -> {
            val rawPath = params.str("file_path") ?: error("Missing 'file_path'")
            val file = validateLocalSendFile(rawPath)
            val requestedTarget = params.str("device_id")
            val targets = when {
                requestedTarget.equals("all", ignoreCase = true) ->
                    uiBridge.connectedPeers.value.filter { it.connected }.map { it.deviceId }
                !requestedTarget.isNullOrBlank() ->
                    listOf(resolvePeerId(requestedTarget) ?: error("No paired device matching '$requestedTarget'"))
                else -> {
                    val active = uiBridge.selectedPeerDeviceId.value
                        ?: uiBridge.connectedPeers.value.firstOrNull { it.connected }?.deviceId
                        ?: error("No connected paired device available")
                    listOf(active)
                }
            }
            require(targets.isNotEmpty()) { "No connected paired devices available to receive file" }
            targets.forEach { peerId -> uiBridge.sendFileToPairedPeer(file, peerId) }
            buildJsonObject {
                put("queued", true)
                put("fileName", file.name)
                put("sizeBytes", file.length())
                put("targetDeviceCount", targets.size)
            }
        }

        "ec0_list_remote_files" -> {
            val remotePath = validateSafeRemotePath(params.str("remote_path") ?: "/")
            val previous = uiBridge.vfsBrowseState.value
            uiBridge.vfsBrowse(remotePath)
            val deadline = System.currentTimeMillis() + 3_000L
            var state = uiBridge.vfsBrowseState.value
            while (System.currentTimeMillis() < deadline) {
                val cur = uiBridge.vfsBrowseState.value
                if (cur != null && cur !== previous && (cur.path == remotePath || cur.error != null)) {
                    state = cur
                    break
                }
                if (cur != null && cur.path == remotePath && cur.entries.isNotEmpty()) {
                    state = cur
                    break
                }
                Thread.sleep(20L)
                state = uiBridge.vfsBrowseState.value
            }
            buildJsonObject {
                put("requestedPath", remotePath)
                put("currentPath", state?.path ?: remotePath)
                state?.error?.let { put("error", it) }
                put(
                    "entries",
                    buildJsonArray {
                        state?.entries.orEmpty().forEach { e ->
                            add(
                                buildJsonObject {
                                    put("name", e.name)
                                    put("isDir", e.isDir)
                                    put("size", e.size)
                                },
                            )
                        }
                    },
                )
            }
        }

        "ec0_read_remote_file" -> {
            val remotePath = validateSafeRemotePath(params.str("remote_path") ?: error("Missing 'remote_path'"))
            val prevPath = uiBridge.vfsBrowseState.value?.lastDownloadedPath
            uiBridge.vfsDownload(remotePath)
            val deadline = System.currentTimeMillis() + 5_000L
            var downloaded = uiBridge.vfsBrowseState.value?.lastDownloadedPath
            while (System.currentTimeMillis() < deadline) {
                val cur = uiBridge.vfsBrowseState.value?.lastDownloadedPath
                if (!cur.isNullOrBlank() && cur != prevPath) {
                    downloaded = cur
                    break
                }
                if (uiBridge.vfsBrowseState.value?.error != null) break
                Thread.sleep(25L)
                downloaded = uiBridge.vfsBrowseState.value?.lastDownloadedPath
            }
            buildJsonObject {
                put("downloadStarted", true)
                put("remotePath", remotePath)
                put("lastDownloadedPath", downloaded ?: "")
                uiBridge.vfsBrowseState.value?.error?.let { put("error", it) }
            }
        }

        "ec0_list_notifications" -> {
            val limit = (params.int("limit") ?: 20).coerceIn(1, 50)
            val list = uiBridge.relayedNotifications.value.take(limit)
            buildJsonObject {
                put("count", list.size)
                put(
                    "notifications",
                    buildJsonArray {
                        list.forEach { n ->
                            add(
                                buildJsonObject {
                                    put("id", n.id)
                                    put("appName", n.appName)
                                    put("title", n.title)
                                    put("body", n.body)
                                    put("canReply", n.canReply)
                                    n.otpCode?.let { put("otpCode", it) }
                                    put("timestampMs", n.timestampMs)
                                },
                            )
                        }
                    },
                )
            }
        }

        "ec0_dismiss_notification" -> {
            val id = params.str("notification_id") ?: error("Missing 'notification_id'")
            uiBridge.dismissNotification(id)
            buildJsonObject {
                put("dismissed", true)
                put("notificationId", id)
            }
        }

        "ec0_reply_notification" -> {
            val id = params.str("notification_id") ?: error("Missing 'notification_id'")
            val text = params.str("reply_text") ?: error("Missing 'reply_text'")
            require(text.isNotBlank() && text.length <= 2_000) { "Reply text out of bounds" }
            uiBridge.sendNotificationReply(id, text)
            buildJsonObject {
                put("replied", true)
                put("notificationId", id)
            }
        }

        "ec0_list_sms_threads" -> {
            if (params.bool("refresh") == true) {
                uiBridge.requestSmsSync()
            }
            val threads = uiBridge.smsThreads.value
            buildJsonObject {
                put("count", threads.size)
                put(
                    "threads",
                    buildJsonArray {
                        threads.forEach { t ->
                            add(
                                buildJsonObject {
                                    put("threadId", t.threadId)
                                    put("address", t.address)
                                    put("displayName", t.displayName)
                                    put("lastBody", t.lastBody)
                                    put("messageCount", t.messageCount)
                                    put("lastTimestampMs", t.lastTimestampMs)
                                },
                            )
                        }
                    },
                )
            }
        }

        "ec0_send_sms" -> {
            val address = params.str("address") ?: error("Missing 'address'")
            val body = params.str("body") ?: error("Missing 'body'")
            require(address.length in 3..32 && body.isNotBlank() && body.length <= 1_600) {
                "Invalid SMS address or body"
            }
            uiBridge.sendSmsMessage(address, body)
            buildJsonObject {
                put("sent", true)
                put("address", address)
            }
        }

        "ec0_set_focus_mode" -> {
            val mode = params.str("mode") ?: error("Missing 'mode'")
            require(mode in setOf("off", "dnd", "work", "meeting")) { "Invalid focus mode '$mode'" }
            uiBridge.setFocusMode(mode)
            buildJsonObject {
                put("focusMode", mode)
                put("connectedDevices", uiBridge.connectedPeers.value.count { it.connected })
            }
        }

        "ec0_media_control" -> {
            val mediaAction = params.str("action") ?: error("Missing 'action'")
            require(mediaAction in setOf("play_pause", "next", "previous", "set_volume")) {
                "Invalid media action '$mediaAction'"
            }
            val vol = params.int("volume_pct")?.coerceIn(0, 100)
            uiBridge.sendMediaControl(mediaAction, vol)
            buildJsonObject {
                put("action", mediaAction)
                vol?.let { put("volumePct", it) }
            }
        }

        "ec0_ring_device" -> {
            val ring = params.bool("ring") ?: true
            uiBridge.triggerFindMyPhone(ring)
            buildJsonObject {
                put("ringing", ring)
            }
        }

        "ec0_camera_control" -> {
            val camAction = params.str("action") ?: error("Missing 'action'")
            when (camAction) {
                "start" -> {
                    val active = uiBridge.selectedPeerDeviceId.value
                    if (active != null) uiBridge.startCameraFor(active) else uiBridge.startCamera()
                }
                "stop" -> uiBridge.stopCamera()
                "switch_lens" -> uiBridge.switchCameraLens()
                "toggle_mic" -> uiBridge.toggleVirtualMic()
                "flash_on" -> uiBridge.setCameraFlash(true)
                "flash_off" -> uiBridge.setCameraFlash(false)
                "zoom" -> uiBridge.setCameraZoom((params.int("zoom_x100") ?: 100).coerceIn(100, 500))
                else -> error("Invalid camera action '$camAction'")
            }
            buildJsonObject {
                put("action", camAction)
                put("cameraState", uiBridge.cameraStateText.value ?: "idle")
            }
        }

        "ec0_screen_mirror_control" -> {
            val mirrorAction = params.str("action") ?: error("Missing 'action'")
            val target = params.str("device_id") ?: uiBridge.selectedPeerDeviceId.value ?: ""
            when (mirrorAction) {
                "start" -> if (target.isNotBlank()) uiBridge.startMirrorFor(target) else uiBridge.startScreenMirror()
                "stop" -> uiBridge.stopScreenMirror()
                "screenshot" -> uiBridge.saveMirrorScreenshot()
                else -> error("Invalid mirror action '$mirrorAction'")
            }
            buildJsonObject {
                put("action", mirrorAction)
                put("mirrorRunning", uiBridge.mirrorRunning.value)
            }
        }

        "ec0_sidecar_control" -> {
            val sidecarAction = params.str("action") ?: error("Missing 'action'")
            val currentlyActive = uiBridge.sidecarActive.value
            when (sidecarAction) {
                "start" -> if (!currentlyActive) uiBridge.toggleSidecarDisplay()
                "stop" -> if (currentlyActive) uiBridge.toggleSidecarDisplay()
                "toggle" -> uiBridge.toggleSidecarDisplay()
                else -> error("Invalid sidecar action '$sidecarAction'")
            }
            buildJsonObject {
                put("action", sidecarAction)
                put("sidecarActive", uiBridge.sidecarActive.value)
            }
        }

        "ec0_universal_control" -> {
            val edge = params.str("edge")?.lowercase()
            val returnCursor = params.bool("return_cursor") == true
            if (edge != null) {
                require(edge in setOf("off", "left", "right", "top", "bottom")) {
                    "Invalid Universal Control edge '$edge'"
                }
                uiBridge.setUniversalControlEdge(edge)
            }
            if (returnCursor) {
                uiBridge.returnUniversalControlCursor()
            }
            buildJsonObject {
                put("edge", uiBridge.settings.value.universalControlEdge)
                put("active", uiBridge.universalControlHud.value.active)
                put("returnedCursor", returnCursor)
            }
        }

        "ec0_capture_from_phone" -> {
            val mode = params.str("mode")?.lowercase() ?: "photo"
            require(mode in setOf("photo", "document_scan", "sketch")) {
                "Invalid capture mode '$mode'"
            }
            uiBridge.requestPhoneCapture(mode)
            buildJsonObject {
                put("requested", true)
                put("mode", mode)
            }
        }

        "ec0_audio_control" -> {
            val audioAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            when (audioAction) {
                "toggle_phone_audio" -> uiBridge.togglePhoneAudioSink()
                "toggle_call_audio" -> uiBridge.toggleCallAudioHandoff()
                else -> error("Invalid audio action '$audioAction'")
            }
            buildJsonObject {
                put("action", audioAction)
                put("audioSinkActive", uiBridge.audioSinkActive.value)
                put("callAudioOnPc", uiBridge.callAudioOnPc.value)
            }
        }

        "ec0_remote_input" -> {
            val inputAction = params.str("action") ?: error("Missing 'action'")
            require(inputAction in setOf("tap", "swipe", "text", "back", "home", "recents")) {
                "Invalid remote input action '$inputAction'"
            }
            uiBridge.sendPhoneTouch(
                action = inputAction,
                xPermille = (params.int("x_permille") ?: 500).coerceIn(0, 1000),
                yPermille = (params.int("y_permille") ?: 500).coerceIn(0, 1000),
                endXPermille = (params.int("end_x_permille") ?: 500).coerceIn(0, 1000),
                endYPermille = (params.int("end_y_permille") ?: 500).coerceIn(0, 1000),
                durationMs = (params.int("duration_ms") ?: 120).coerceIn(10, 2000),
                text = params.str("text")?.take(2048),
            )
            buildJsonObject {
                put("injected", true)
                put("action", inputAction)
            }
        }

        "ec0_launch_phone_app" -> {
            val pkg = params.str("package_name") ?: error("Missing 'package_name'")
            require(pkg.length in 3..160 && pkg.all { it.isLetterOrDigit() || it == '.' || it == '_' }) {
                "Invalid Android package name '$pkg'"
            }
            uiBridge.launchPhoneApp(pkg)
            buildJsonObject {
                put("launched", true)
                put("packageName", pkg)
            }
        }

        "ec0_rotate_session_keys" -> {
            uiBridge.rotateSessionKeysNow()
            buildJsonObject {
                put("rotated", true)
                put("rekeyEpoch", uiBridge.sessionSecurity.value.rekeyEpoch)
            }
        }

        "ec0_revoke_device" -> {
            val query = params.str("device_id") ?: error("Missing 'device_id'")
            val peerId = resolvePeerId(query) ?: error("No paired device matching '$query'")
            uiBridge.peerManagement?.unpair(peerId) ?: error("Peer management unavailable")
            buildJsonObject {
                put("revoked", true)
                put("deviceId", peerId)
            }
        }

        else -> error("Unsupported action '$action'")
    }

    private fun resolvePeerId(query: String): String? =
        uiBridge.connectedPeers.value.firstOrNull {
            it.deviceId.equals(query, ignoreCase = true) || it.alias.equals(query, ignoreCase = true)
        }?.deviceId

    private fun errorResponse(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    companion object {
        val TOOL_REQUIRED_TIERS: Map<String, AgentPermissionTier> = mapOf(
            // Read-only
            "ec0_get_status" to AgentPermissionTier.READ_ONLY,
            "ec0_get_pairing_qr" to AgentPermissionTier.READ_ONLY,
            "ec0_list_devices" to AgentPermissionTier.READ_ONLY,
            "ec0_get_clipboard" to AgentPermissionTier.READ_ONLY,
            "ec0_list_notifications" to AgentPermissionTier.READ_ONLY,
            "ec0_get_active_tabs" to AgentPermissionTier.READ_ONLY,
            "ec0_list_remote_files" to AgentPermissionTier.READ_ONLY,
            "ec0_list_sms_threads" to AgentPermissionTier.READ_ONLY,
            // Standard
            "ec0_select_active_device" to AgentPermissionTier.STANDARD,
            "ec0_connect_device" to AgentPermissionTier.STANDARD,
            "ec0_send_clipboard" to AgentPermissionTier.STANDARD,
            "ec0_handoff_url" to AgentPermissionTier.STANDARD,
            "ec0_send_file" to AgentPermissionTier.STANDARD,
            "ec0_read_remote_file" to AgentPermissionTier.STANDARD,
            "ec0_dismiss_notification" to AgentPermissionTier.STANDARD,
            "ec0_set_focus_mode" to AgentPermissionTier.STANDARD,
            "ec0_media_control" to AgentPermissionTier.STANDARD,
            "ec0_ring_device" to AgentPermissionTier.STANDARD,
            "ec0_camera_control" to AgentPermissionTier.STANDARD,
            "ec0_screen_mirror_control" to AgentPermissionTier.STANDARD,
            "ec0_sidecar_control" to AgentPermissionTier.STANDARD,
            "ec0_universal_control" to AgentPermissionTier.STANDARD,
            "ec0_capture_from_phone" to AgentPermissionTier.STANDARD,
            "ec0_audio_control" to AgentPermissionTier.STANDARD,
            "ec0_rotate_session_keys" to AgentPermissionTier.STANDARD,
            // Full Control
            "ec0_remote_input" to AgentPermissionTier.FULL_CONTROL,
            "ec0_reply_notification" to AgentPermissionTier.FULL_CONTROL,
            "ec0_send_sms" to AgentPermissionTier.FULL_CONTROL,
            "ec0_launch_phone_app" to AgentPermissionTier.FULL_CONTROL,
            "ec0_revoke_device" to AgentPermissionTier.FULL_CONTROL,
        )

        fun defaultDescriptorFile(): File {
            val envOverride = System.getenv("EC0_AGENT_BRIDGE_FILE")?.trim()?.takeIf { it.isNotEmpty() }
            if (envOverride != null) return File(envOverride)
            val xdg = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            val base = if (xdg != null) File(xdg) else File(System.getProperty("user.home", "."), ".config")
            return File(File(base, "ec0"), "agent-bridge.json")
        }

        fun validateSafeHttpUrl(raw: String): String {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty() && trimmed.length <= 4096) { "URL length out of bounds" }
            require(trimmed.none { it.isISOControl() }) { "URL contains control characters" }
            val lower = trimmed.lowercase()
            require(lower.startsWith("https://") || lower.startsWith("http://")) {
                "Only http:// and https:// URLs are allowed"
            }
            return trimmed
        }

        fun validateSafeRemotePath(raw: String): String {
            require(raw.isNotEmpty() && raw.length <= 1024 && !raw.contains('\u0000') && !raw.contains('\\')) {
                "Invalid remote phone path"
            }
            val segments = raw.split('/')
            require(segments.none { it == ".." }) { "Path traversal ('..') is forbidden" }
            return raw
        }

        fun validateLocalSendFile(raw: String): File {
            require(raw.isNotBlank() && !raw.contains('\u0000')) { "Invalid file_path" }
            val f = File(raw)
            require(f.isAbsolute) { "file_path must be absolute" }
            val canonical = f.canonicalFile
            val p = canonical.path
            require(!p.startsWith("/proc/") && !p.startsWith("/sys/") && !p.startsWith("/dev/")) {
                "Cannot send files from system pseudo-filesystems"
            }
            require(canonical.exists() && canonical.isFile) { "file_path must point to an existing regular file" }
            return canonical
        }
    }
}
