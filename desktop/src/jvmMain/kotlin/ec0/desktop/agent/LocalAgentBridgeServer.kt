/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Authenticated loopback IPC bridge connecting the ultra-fast Rust `ec0-mcp`
 * Model Context Protocol server to the live ec0 desktop continuity engine.
 *
 * Security model:
 *  - Binds strictly to 127.0.0.1 (never LAN/0.0.0.0) on an ephemeral port.
 *  - Writes `~/.config/ec0/agent-bridge.json` with owner-only `0600` permissions
 *    containing a fresh per-launch 256-bit cryptographically random bearer token
 *    and `"daemon": "ec0-desktop"`.
 *  - Verifies bearer token in constant time (`MessageDigest.isEqual`) on every request.
 *  - Enforces authoritative 3-tier permissions (`read_only`, `standard`, `full_control`),
 *    optional user-confirmation gating bound to SHA-256(action, canonical params),
 *    strict URL scheme / local file / remote path traversal validation, and a redacted
 *    ring-buffered audit log.
 */
package ec0.desktop.agent

import ec0.core.engine.nativebridge.RustCoreBridge
import ec0.ui.models.McpBridgeStatusUi
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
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
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.math.roundToInt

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

    private data class NotificationRuleRecord(
        val packageName: String,
        val muted: Boolean = false,
        val allowDuringFocus: Boolean = false,
        val autoExtractOtp: Boolean = true,
        val priority: String = "default",
    )

    private data class AuditEntry(
        val id: Long,
        val timestampMs: Long,
        val tool: String,
        val tier: String,
        val outcome: String,
        val summary: String,
    )

    private data class PendingApproval(
        val id: String,
        val tool: String,
        val paramsDigestHex: String,
        val summary: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        var status: String = "pending", // "pending", "approved", "rejected", "consumed"
    )

    private data class ConfirmationPolicy(
        val enabled: Boolean = false,
        val approvalTtlMs: Long = 120_000L,
        val desktopNotifications: Boolean = true,
        val tools: Set<String> = DEFAULT_GATED_TOOLS,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val running = AtomicBoolean(false)
    private val tierRef = AtomicReference(initialTier)
    private val serverSocketRef = AtomicReference<ServerSocket?>(null)
    private val rng = SecureRandom()
    private val tokenBytes: ByteArray = ByteArray(32).also { rng.nextBytes(it) }
    private val tokenHex: String = tokenBytes.joinToString("") { "%02x".format(it) }
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "ec0-agent-bridge").apply { isDaemon = true }
    }

    // Live desktop extension states (all thread-safe, wired directly to real desktop subsystems)
    private val stateLock = Any()
    private val auditSeq = AtomicLong(0L)
    private val auditLog = ArrayDeque<AuditEntry>(MAX_AUDIT_ENTRIES)
    private val pendingApprovals = LinkedHashMap<String, PendingApproval>()
    private var confirmationPolicy = ConfirmationPolicy()
    private val notificationRules = ConcurrentHashMap<String, NotificationRuleRecord>()
    private val usbAutoBoost = AtomicBoolean(true)
    private val usbStreamPreference = AtomicReference("sidecar")
    private val usbForwardPorts = ConcurrentHashMap<String, Int>()
    private val cameraPreset = AtomicReference("balanced")
    private val cameraLens = AtomicReference("back")
    private val cameraExposureEvX10 = AtomicReference(0)
    private val cameraOrientationDeg = AtomicReference(0)
    private val cameraPipPreview = AtomicBoolean(false)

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
            toolCount = TOOL_REQUIRED_TIERS.size,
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
            put("daemon", "ec0-desktop")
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
        val rawParams = req["params"]
        val params = when (rawParams) {
            null -> buildJsonObject {}
            is JsonObject -> rawParams
            else -> return errorResponse("Invalid argument: 'params' for tool '$action' must be a JSON object")
        }

        val requiredTier = TOOL_REQUIRED_TIERS[action]
            ?: return errorResponse("Unknown tool action '$action'")
        val currentTier = tierRef.get()
        if (currentTier.rank < requiredTier.rank) {
            recordAudit(action, currentTier.wireName, "denied", "requires ${requiredTier.wireName}")
            return errorResponse(
                "PERMISSION_DENIED: Tool '$action' requires '${requiredTier.wireName}' tier " +
                    "(currently '${currentTier.wireName}'). Enable Full Control in ec0 -> Settings -> Power User Mode -> AI Agents & MCP (Rust ec0-mcp).",
            )
        }

        val allowedKeys = TOOL_ALLOWED_PARAMS[action]
        if (allowedKeys != null) {
            val unknownKey = params.keys.firstOrNull { it !in allowedKeys }
            if (unknownKey != null) {
                val expected = if (allowedKeys.isEmpty()) "none" else allowedKeys.joinToString(", ")
                recordAudit(action, currentTier.wireName, "invalid_args", "unknown parameter '$unknownKey'")
                return errorResponse(
                    "Invalid argument: Unknown parameter '$unknownKey' for tool '$action' (allowed: $expected)",
                )
            }
        }

        // Enforce optional confirmation gating for high-impact tools (bound to action + canonical params)
        val gateError = checkConfirmationGate(action, params, currentTier)
        if (gateError != null) {
            return gateError
        }

        return try {
            val data = dispatchAction(action, params)
            recordAudit(action, currentTier.wireName, "ok", redactSummary(action, params))
            _status.value = _status.value.copy(
                lastActionSummary = "$action · ok",
            )
            buildJsonObject {
                put("ok", true)
                put("data", data)
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            recordAudit(action, currentTier.wireName, "error", msg.take(180))
            _status.value = _status.value.copy(
                lastActionSummary = "$action · $msg",
            )
            errorResponse(msg)
        }
    }

    private fun checkConfirmationGate(
        action: String,
        params: JsonObject,
        currentTier: AgentPermissionTier,
    ): JsonObject? {
        if (action == "ec0_mcp_audit") return null
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            pruneExpiredApprovalsLocked(now)
            if (!confirmationPolicy.enabled || action !in confirmationPolicy.tools) {
                return null
            }
            val digest = computeParamsDigestHex(action, params)
            val suppliedApprovalId = params.str("approval_id")?.trim()?.takeIf { it.isNotEmpty() }
            if (suppliedApprovalId != null) {
                val existing = pendingApprovals[suppliedApprovalId]
                    ?: run {
                        recordAudit(action, currentTier.wireName, "denied", "unknown approval_id")
                        return errorResponse("APPROVAL_INVALID: Unknown or expired approval_id '$suppliedApprovalId'")
                    }
                if (existing.expiresAtMs < now) {
                    pendingApprovals.remove(suppliedApprovalId)
                    recordAudit(action, currentTier.wireName, "denied", "expired approval_id")
                    return errorResponse("APPROVAL_EXPIRED: Approval '$suppliedApprovalId' has expired")
                }
                if (existing.status == "consumed") {
                    recordAudit(action, currentTier.wireName, "denied", "replayed approval_id")
                    return errorResponse("APPROVAL_REPLAYED: Approval '$suppliedApprovalId' was already consumed")
                }
                if (existing.status != "approved") {
                    recordAudit(action, currentTier.wireName, "denied", "approval not granted (${existing.status})")
                    return errorResponse(
                        "APPROVAL_PENDING: Approval '$suppliedApprovalId' status is '${existing.status}' (not approved)",
                    )
                }
                if (existing.tool != action || existing.paramsDigestHex != digest) {
                    recordAudit(action, currentTier.wireName, "denied", "approval parameter mismatch")
                    return errorResponse(
                        "APPROVAL_MISMATCH: Parameters or tool changed after approval '$suppliedApprovalId' was issued",
                    )
                }
                existing.status = "consumed"
                return null
            }

            // Issue a new pending approval request bound to this exact (action, params) digest
            val newIdBytes = ByteArray(12).also { rng.nextBytes(it) }
            val approvalId = "apr_" + newIdBytes.joinToString("") { "%02x".format(it) }
            val expiresAt = now + confirmationPolicy.approvalTtlMs
            pendingApprovals[approvalId] = PendingApproval(
                id = approvalId,
                tool = action,
                paramsDigestHex = digest,
                summary = redactSummary(action, params),
                createdAtMs = now,
                expiresAtMs = expiresAt,
            )
            recordAudit(action, currentTier.wireName, "approval_required", "issued $approvalId")
            return buildJsonObject {
                put("ok", false)
                put(
                    "error",
                    "APPROVAL_REQUIRED: Tool '$action' requires explicit user confirmation (approval_id=$approvalId, expiresInMs=${confirmationPolicy.approvalTtlMs})",
                )
                put("approvalId", approvalId)
                put("expiresAtMs", expiresAt)
            }
        }
    }

    private fun pruneExpiredApprovalsLocked(now: Long) {
        val iter = pendingApprovals.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (entry.expiresAtMs < now && entry.status == "pending") {
                iter.remove()
            }
        }
        while (pendingApprovals.size > 128) {
            val oldestKey = pendingApprovals.keys.firstOrNull() ?: break
            pendingApprovals.remove(oldestKey)
        }
    }

    private fun recordAudit(tool: String, tier: String, outcome: String, summary: String) {
        synchronized(stateLock) {
            if (auditLog.size >= MAX_AUDIT_ENTRIES) {
                auditLog.removeFirst()
            }
            auditLog.addLast(
                AuditEntry(
                    id = auditSeq.incrementAndGet(),
                    timestampMs = System.currentTimeMillis(),
                    tool = tool,
                    tier = tier,
                    outcome = outcome,
                    summary = summary,
                ),
            )
        }
    }

    private fun redactSummary(action: String, params: JsonObject): String {
        if (params.isEmpty()) return action
        val parts = params.entries
            .filter { it.key != "approval_id" }
            .sortedBy { it.key }
            .map { (k, v) ->
                if (k in REDACTED_PARAM_KEYS) {
                    "$k=[REDACTED]"
                } else {
                    "$k=${v.toString().take(48)}"
                }
            }
        return "$action(${parts.joinToString(", ")})"
    }

    private fun computeParamsDigestHex(action: String, params: JsonObject): String {
        val canonical = canonicalizeElement(
            JsonObject(params.filterKeys { it != "approval_id" }),
        )
        val md = MessageDigest.getInstance("SHA-256")
        md.update(action.toByteArray(Charsets.UTF_8))
        md.update(0.toByte())
        md.update(canonical.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun canonicalizeElement(el: JsonElement): String = when (el) {
        is JsonObject -> el.entries.sortedBy { it.key }
            .joinToString(prefix = "{", postfix = "}") { (k, v) ->
                "${JsonPrimitive(k)}:${canonicalizeElement(v)}"
            }
        is JsonArray -> el.joinToString(prefix = "[", postfix = "]") { canonicalizeElement(it) }
        else -> el.toString()
    }

    private fun dispatchAction(action: String, params: JsonObject): JsonObject = when (action) {
        "ec0_get_status" -> {
            val peers = uiBridge.connectedPeers.value
            val sec = uiBridge.sessionSecurity.value
            buildJsonObject {
                put("daemon", "ec0-desktop")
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
                put("toolCount", TOOL_REQUIRED_TIERS.size)
            }
        }

        "ec0_get_status_bar" -> {
            val peers = uiBridge.connectedPeers.value
            val selectedId = uiBridge.selectedPeerDeviceId.value
            val primary = peers.firstOrNull {
                it.connected && (selectedId == null || it.deviceId.equals(selectedId, ignoreCase = true))
            } ?: peers.firstOrNull { it.connected }
            val unreadCount = uiBridge.relayedNotifications.value.size
            val activeTransfers = uiBridge.transfers.value.count {
                it.state == TransferState.RUNNING || it.state == TransferState.PENDING
            }
            val pendingApprovalCount = synchronized(stateLock) {
                pruneExpiredApprovalsLocked(System.currentTimeMillis())
                pendingApprovals.values.count { it.status == "pending" }
            }
            val text = if (primary != null) {
                val bat = primary.batteryPct?.let { " $it%" }.orEmpty()
                val chg = if (primary.isCharging) "⚡" else ""
                val badge = if (unreadCount > 0) " · $unreadCount" else ""
                "${primary.alias}$bat$chg$badge"
            } else {
                "ec0 · offline"
            }
            val cssClass = when {
                pendingApprovalCount > 0 -> "warning"
                primary != null -> "connected"
                else -> "disconnected"
            }
            buildJsonObject {
                put("text", text)
                put("class", cssClass)
                put(
                    "tooltip",
                    if (primary != null) {
                        "${primary.alias} (${primary.transport}) · Focus: ${uiBridge.focusMode.value} · Transfers: $activeTransfers · Notifications: $unreadCount"
                    } else {
                        "No paired device connected"
                    },
                )
                put("connected", primary != null)
                put("activeDeviceAlias", primary?.alias ?: "")
                put("activeDeviceId", primary?.deviceId ?: "")
                primary?.batteryPct?.let { put("batteryPct", it) }
                put("isCharging", primary?.isCharging ?: false)
                primary?.wifiSignalPct?.let { put("wifiSignalPct", it) }
                put("transport", primary?.transport ?: "offline")
                put("focusMode", uiBridge.focusMode.value)
                put("unreadNotifications", unreadCount)
                put("activeTransfers", activeTransfers)
                put("pendingApprovals", pendingApprovalCount)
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
                                    put("usbActive", p.usbActive)
                                    put("selected", p.deviceId.equals(selectedId, ignoreCase = true))
                                },
                            )
                        }
                    },
                )
                put("nearbyUnpairedCount", uiBridge.devices.value.size)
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

        "ec0_mesh_switch" -> {
            val meshAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            val peers = uiBridge.connectedPeers.value
            when (meshAction) {
                "search" -> {
                    val q = params.str("query")?.trim()?.lowercase().orEmpty()
                    val matched = peers.filter { p ->
                        q.isEmpty() ||
                            p.deviceId.lowercase().contains(q) ||
                            p.alias.lowercase().contains(q) ||
                            p.transport.lowercase().contains(q)
                    }
                    buildJsonObject {
                        put("action", "search")
                        put("query", q)
                        put("count", matched.size)
                        put(
                            "matches",
                            buildJsonArray {
                                matched.forEach { p ->
                                    add(
                                        buildJsonObject {
                                            put("deviceId", p.deviceId)
                                            put("alias", p.alias)
                                            put("connected", p.connected)
                                            put("transport", p.transport)
                                            p.batteryPct?.let { put("batteryPct", it) }
                                            put("isCharging", p.isCharging)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
                "select" -> {
                    val target = params.str("target") ?: params.str("device_id") ?: params.str("query")
                        ?: error("Missing 'target' or 'device_id'")
                    val lower = target.trim().lowercase()
                    val match = peers.firstOrNull {
                        it.deviceId.equals(target, ignoreCase = true) ||
                            it.alias.equals(target, ignoreCase = true)
                    } ?: peers.firstOrNull {
                        it.deviceId.lowercase().contains(lower) || it.alias.lowercase().contains(lower)
                    } ?: error("No paired device matching '$target'")
                    uiBridge.selectActivePeer(match.deviceId)
                    buildJsonObject {
                        put("action", "select")
                        put("selectedDeviceId", match.deviceId)
                        put("alias", match.alias)
                        put("connected", match.connected)
                    }
                }
                "register" -> {
                    val devId = params.str("device_id") ?: error("Missing 'device_id'")
                    val existing = peers.firstOrNull { it.deviceId.equals(devId, ignoreCase = true) }
                    buildJsonObject {
                        put("action", "register")
                        put("deviceId", devId)
                        put("paired", existing != null)
                        put(
                            "message",
                            if (existing != null) {
                                "Device '${existing.alias}' is already paired in the live desktop mesh."
                            } else {
                                "Desktop mesh requires cryptographic QR pairing (call ec0_get_pairing_qr to pair '$devId')."
                            },
                        )
                    }
                }
                else -> error("Invalid mesh action '$meshAction'")
            }
        }

        "ec0_connect_device" -> {
            val target = params.str("device_id")
            if (target != null) {
                resolvePeerId(target) ?: error("No paired device matching '$target'")
            } else if (uiBridge.connectedPeers.value.isEmpty()) {
                error("No paired devices available to reconnect. Pair a phone first via QR code.")
            }
            val triggered = reconnectDevices(target)
            buildJsonObject {
                put("triggeredReconnects", triggered)
                put("target", target ?: "all")
            }
        }

        "ec0_get_clipboard" -> {
            val limit = (params.int("limit") ?: 10).coerceIn(1, 50)
            val query = params.str("query")?.trim()?.lowercase().orEmpty()
            val kindFilter = params.str("kind")?.trim()?.lowercase()
            val pinnedOnly = params.bool("pinned_only") == true
            val items = uiBridge.clipboardShelf.value
                .asSequence()
                .filter { item ->
                    (!pinnedOnly || item.pinned) &&
                        (kindFilter == null || item.smartKind.equals(kindFilter, ignoreCase = true)) &&
                        (query.isEmpty() || (!item.sensitive && item.preview.lowercase().contains(query)))
                }
                .take(limit)
                .toList()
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
            val mime = params.str("mime") ?: "text/plain"
            val classified = RustCoreBridge.classifyClipboard(text, mime)
            val isSensitive = params.bool("sensitive") ?: classified?.second ?: false
            val target = params.str("target") ?: "all"
            if (target != "all" && target != "active") {
                val firstTarget = target.split(',').firstOrNull()?.trim().orEmpty()
                if (firstTarget.isNotEmpty()) {
                    val peerId = resolvePeerId(firstTarget) ?: error("No paired device matching '$firstTarget'")
                    uiBridge.selectActivePeer(peerId)
                }
            }
            val synced = pushClipboardText(text)
            if (!synced) {
                uiBridge.pushClipboardNow()
            }
            buildJsonObject {
                put("synced", true)
                put("localClipboardUpdated", synced)
                put("target", target)
                put("smartKind", classified?.first ?: "text")
                put("sensitive", isSensitive)
                put("connectedDevices", uiBridge.connectedPeers.value.count { it.connected })
                put("byteLength", text.toByteArray(Charsets.UTF_8).size)
            }
        }

        "ec0_clipboard_vault" -> {
            val vaultAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            val shelf = uiBridge.clipboardShelf.value
            when (vaultAction) {
                "pin", "unpin" -> {
                    val idParam = params["id"]?.jsonPrimitive?.content ?: error("Missing 'id'")
                    val matched = shelf.firstOrNull { it.id == idParam }
                        ?: idParam.toIntOrNull()?.let { idx -> shelf.getOrNull(idx - 1) }
                        ?: error("Clipboard item '$idParam' not found")
                    val wantPinned = vaultAction == "pin"
                    if (matched.pinned != wantPinned) {
                        uiBridge.toggleClipboardPin(matched.id)
                    }
                    buildJsonObject {
                        put("action", vaultAction)
                        put("id", matched.id)
                        put("pinned", wantPinned)
                    }
                }
                "clear_unpinned", "purge_expired" -> {
                    val purged = if (vaultAction == "clear_unpinned") {
                        val before = uiBridge.clipboardShelf.value.size
                        uiBridge.clearUnpinnedClipboard()
                        (before - uiBridge.clipboardShelf.value.size).coerceAtLeast(0)
                    } else {
                        uiBridge.purgeExpiredClipboard()
                    }
                    buildJsonObject {
                        put("action", vaultAction)
                        put("purged", purged)
                        put("remainingCount", uiBridge.clipboardShelf.value.size)
                    }
                }
                "remove" -> {
                    val idParam = params["id"]?.jsonPrimitive?.content ?: error("Missing 'id'")
                    val matched = shelf.firstOrNull { it.id == idParam }
                        ?: idParam.toIntOrNull()?.let { idx -> shelf.getOrNull(idx - 1) }
                    val removed = if (matched != null) {
                        uiBridge.removeClipboardEntry(matched.id)
                    } else {
                        false
                    }
                    buildJsonObject {
                        put("action", "remove")
                        put("id", matched?.id ?: idParam)
                        put("found", matched != null)
                        put("removed", removed)
                        put("remainingCount", uiBridge.clipboardShelf.value.size)
                    }
                }
                "search" -> {
                    val limit = (params.int("limit") ?: 20).coerceIn(1, 50)
                    val q = params.str("query")?.trim()?.lowercase().orEmpty()
                    val kind = params.str("kind")?.trim()?.lowercase()
                    val pinnedOnly = params.bool("pinned_only") == true
                    val results = shelf.filter { item ->
                        (!pinnedOnly || item.pinned) &&
                            (kind == null || item.smartKind.equals(kind, ignoreCase = true)) &&
                            (q.isEmpty() || (!item.sensitive && item.preview.lowercase().contains(q)))
                    }.take(limit)
                    buildJsonObject {
                        put("action", "search")
                        put("count", results.size)
                        put(
                            "items",
                            buildJsonArray {
                                results.forEach { item ->
                                    add(
                                        buildJsonObject {
                                            put("id", item.id)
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
                else -> error("Invalid clipboard vault action '$vaultAction'")
            }
        }

        "ec0_pocket_shelf" -> {
            val shelfAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            when (shelfAction) {
                "enqueue" -> {
                    val rawPath = params.str("file_path") ?: error("Missing 'file_path'")
                    val file = validateLocalSendFile(rawPath)
                    val target = params.str("target") ?: "active"
                    val targets = when {
                        target.equals("all", ignoreCase = true) ->
                            uiBridge.connectedPeers.value.filter { it.connected }.map { it.deviceId }
                        target.equals("active", ignoreCase = true) ->
                            listOf(requireConnectedPeer())
                        else ->
                            listOf(requireConnectedPeer(target))
                    }
                    require(targets.isNotEmpty()) { "No connected paired devices available for Pocket Shelf" }
                    targets.forEach { peerId -> uiBridge.sendFileToPairedPeer(file, peerId) }
                    buildJsonObject {
                        put("action", "enqueue")
                        put("queued", true)
                        put("fileName", file.name)
                        put("sizeBytes", file.length())
                        put("targetDeviceCount", targets.size)
                    }
                }
                "list" -> {
                    val limit = (params.int("limit") ?: 20).coerceIn(1, 64)
                    val items = uiBridge.transfers.value.take(limit)
                    buildJsonObject {
                        put("action", "list")
                        put("count", items.size)
                        put(
                            "items",
                            buildJsonArray {
                                items.forEach { t ->
                                    add(
                                        buildJsonObject {
                                            put("id", t.id)
                                            put("fileName", t.fileName)
                                            put("direction", t.direction.name.lowercase())
                                            put("peerAlias", t.peerAlias)
                                            put("sizeBytes", t.sizeBytes)
                                            put("progressPct", t.progressPct)
                                            put("state", t.state.name.lowercase())
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
                "cancel" -> {
                    val idParam = params["id"]?.jsonPrimitive?.content ?: error("Missing 'id'")
                    val match = uiBridge.transfers.value.firstOrNull { it.id == idParam }
                        ?: idParam.toIntOrNull()?.let { idx -> uiBridge.transfers.value.getOrNull(idx - 1) }
                    val targetId = match?.id ?: idParam
                    uiBridge.cancelTransfer(targetId)
                    buildJsonObject {
                        put("action", "cancel")
                        put("id", targetId)
                        put("cancelled", true)
                    }
                }
                "clear_finished" -> {
                    uiBridge.clearFinishedTransfers()
                    buildJsonObject {
                        put("action", "clear_finished")
                        put("remainingCount", uiBridge.transfers.value.size)
                    }
                }
                else -> error("Invalid pocket shelf action '$shelfAction'")
            }
        }

        "ec0_ocr_document" -> {
            val rawPath = params.str("image_path") ?: error("Missing 'image_path'")
            val file = validateLocalSendFile(rawPath)
            val lang = (params.str("lang") ?: "eng").trim()
            require(lang.length in 2..32 && lang.all { it.isLetterOrDigit() || it == '+' || it == '_' || it == '-' }) {
                "Invalid OCR language code '$lang'"
            }
            val copyToClipboard = params.bool("copy_to_clipboard") == true
            runLocalOcrDocument(file = file, lang = lang, copyToClipboard = copyToClipboard)
        }

        "ec0_handoff_url" -> {
            val url = validateSafeHttpUrl(params.str("url") ?: error("Missing 'url'"))
            val mediaPos = params.long("media_position_sec")?.coerceAtLeast(0L) ?: 0L
            val selectedText = params.str("selected_text")?.take(1024)
            val resumeUrl = RustCoreBridge.buildResumeHandoffUrl(url, mediaPos, selectedText) ?: url
            val target = params.str("target") ?: "all"
            if (target != "all") {
                val peerId = requireConnectedPeer(target)
                uiBridge.selectActivePeer(peerId)
            } else {
                requireConnectedPeer()
            }
            uiBridge.sendHandoffUrl(resumeUrl)
            buildJsonObject {
                put("handedOff", true)
                put("url", url)
                put("resumeUrl", resumeUrl)
                put("target", target)
            }
        }

        "ec0_get_active_tabs" -> {
            val limit = (params.int("limit") ?: 10).coerceIn(1, 50)
            val tab = uiBridge.activeBrowserTabHandoff.value
            val remoteUrl = uiBridge.remoteHandoffUrl.value
            buildJsonObject {
                put("limit", limit)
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
            requireConnectedPeer()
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
            requireConnectedPeer()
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
            val grouped = params.bool("grouped") == true
            val list = uiBridge.relayedNotifications.value.take(limit)
            buildJsonObject {
                put("count", list.size)
                put("grouped", grouped)
                if (grouped) {
                    val threads = list.groupBy { it.appPackage.ifBlank { it.appName } }
                    put(
                        "threads",
                        buildJsonArray {
                            threads.forEach { (key, items) ->
                                val latest = items.first()
                                add(
                                    buildJsonObject {
                                        put("appKey", key)
                                        put("appName", latest.appName)
                                        put("count", items.size)
                                        put("latestTitle", latest.title)
                                        put("latestBody", latest.body)
                                        put("latestTimestampMs", latest.timestampMs)
                                    },
                                )
                            }
                        },
                    )
                }
                put(
                    "notifications",
                    buildJsonArray {
                        list.forEach { n ->
                            add(
                                buildJsonObject {
                                    put("id", n.id)
                                    put("appName", n.appName)
                                    put("appPackage", n.appPackage)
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
            requireConnectedPeer()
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
            requireConnectedPeer()
            uiBridge.sendNotificationReply(id, text)
            buildJsonObject {
                put("replied", true)
                put("notificationId", id)
            }
        }

        "ec0_notification_action" -> {
            val id = params.str("notification_id") ?: error("Missing 'notification_id'")
            val notifAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            require(notifAction in setOf("mark_read", "archive", "delete", "reply", "open", "custom")) {
                "Invalid notification action '$notifAction'"
            }
            requireConnectedPeer()
            when (notifAction) {
                "reply" -> {
                    val replyText = params.str("reply_text") ?: error("Missing 'reply_text' for reply action")
                    require(replyText.isNotBlank() && replyText.length <= 2_000) { "Reply text out of bounds" }
                    uiBridge.sendNotificationReply(id, replyText)
                }
                "delete" -> uiBridge.dismissNotification(id)
                else -> {
                    val existing = uiBridge.relayedNotifications.value.firstOrNull { it.id == id }
                    val label = params.str("action_id") ?: notifAction
                    val actionIdx = existing?.actions?.indexOfFirst {
                        it.equals(label, ignoreCase = true) ||
                            it.lowercase().contains(notifAction.replace('_', ' '))
                    }?.takeIf { it >= 0 } ?: 0
                    uiBridge.triggerNotificationAction(id, actionIdx, label)
                }
            }
            buildJsonObject {
                put("triggered", true)
                put("notificationId", id)
                put("action", notifAction)
            }
        }

        "ec0_notification_rule" -> {
            val ruleAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            when (ruleAction) {
                "set" -> {
                    val pkg = params.str("package_name")?.trim() ?: error("Missing 'package_name'")
                    require(pkg.length in 3..160 && pkg.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) {
                        "Invalid package_name '$pkg'"
                    }
                    val muted = params.bool("muted") ?: false
                    val allowDuringFocus = params.bool("allow_during_focus") ?: false
                    val autoExtractOtp = params.bool("auto_extract_otp") ?: true
                    val priority = (params.str("priority") ?: "default").lowercase()
                    require(priority in setOf("low", "default", "high", "urgent")) {
                        "Invalid priority '$priority'"
                    }
                    val rec = NotificationRuleRecord(
                        packageName = pkg,
                        muted = muted,
                        allowDuringFocus = allowDuringFocus,
                        autoExtractOtp = autoExtractOtp,
                        priority = priority,
                    )
                    notificationRules[pkg] = rec
                    if (muted) uiBridge.muteNotificationApp(pkg) else uiBridge.unmuteNotificationApp(pkg)
                    buildJsonObject {
                        put("action", "set")
                        put("packageName", rec.packageName)
                        put("muted", rec.muted)
                        put("allowDuringFocus", rec.allowDuringFocus)
                        put("autoExtractOtp", rec.autoExtractOtp)
                        put("priority", rec.priority)
                    }
                }
                "remove" -> {
                    val pkg = params.str("package_name")?.trim() ?: error("Missing 'package_name'")
                    val removed = notificationRules.remove(pkg) != null
                    uiBridge.unmuteNotificationApp(pkg)
                    buildJsonObject {
                        put("action", "remove")
                        put("packageName", pkg)
                        put("removed", removed)
                    }
                }
                "list" -> {
                    val allRules = LinkedHashMap<String, NotificationRuleRecord>()
                    uiBridge.mutedNotificationApps.value.forEach { pkg ->
                        allRules[pkg] = NotificationRuleRecord(packageName = pkg, muted = true)
                    }
                    allRules.putAll(notificationRules)
                    buildJsonObject {
                        put("action", "list")
                        put("count", allRules.size)
                        put(
                            "rules",
                            buildJsonArray {
                                allRules.values.sortedBy { it.packageName }.forEach { r ->
                                    add(
                                        buildJsonObject {
                                            put("packageName", r.packageName)
                                            put("muted", r.muted)
                                            put("allowDuringFocus", r.allowDuringFocus)
                                            put("autoExtractOtp", r.autoExtractOtp)
                                            put("priority", r.priority)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
                else -> error("Invalid notification rule action '$ruleAction'")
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
            requireConnectedPeer()
            uiBridge.sendSmsMessage(address, body)
            buildJsonObject {
                put("sent", true)
                put("address", address)
            }
        }

        "ec0_set_focus_mode" -> {
            val mode = params.str("mode") ?: error("Missing 'mode'")
            require(mode in setOf("off", "dnd", "work", "meeting", "sleep")) { "Invalid focus mode '$mode'" }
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
            requireConnectedPeer()
            val vol = params.int("volume_pct")?.coerceIn(0, 100)
            uiBridge.sendMediaControl(mediaAction, vol)
            buildJsonObject {
                put("action", mediaAction)
                vol?.let { put("volumePct", it) }
            }
        }

        "ec0_ring_device" -> {
            val ring = params.bool("ring") ?: true
            requireConnectedPeer()
            uiBridge.triggerFindMyPhone(ring)
            buildJsonObject {
                put("ringing", ring)
            }
        }

        "ec0_camera_control" -> {
            val camAction = params.str("action") ?: error("Missing 'action'")
            when (camAction) {
                "start" -> {
                    val active = requireConnectedPeer(uiBridge.selectedPeerDeviceId.value)
                    uiBridge.startCameraFor(active)
                }
                "stop" -> uiBridge.stopCamera()
                "switch_lens" -> {
                    requireConnectedPeer()
                    uiBridge.switchCameraLens()
                    val nowFront = uiBridge.cameraControls.value?.frontCamera ?: (cameraLens.get() != "front")
                    cameraLens.set(if (nowFront) "front" else "back")
                }
                "toggle_mic" -> uiBridge.toggleVirtualMic()
                "flash_on" -> {
                    requireConnectedPeer()
                    uiBridge.setCameraFlash(true)
                }
                "flash_off" -> {
                    requireConnectedPeer()
                    uiBridge.setCameraFlash(false)
                }
                "zoom" -> {
                    requireConnectedPeer()
                    uiBridge.setCameraZoom((params.int("zoom_x100") ?: 100).coerceIn(100, 500))
                }
                "studio_patch" -> {
                    params.str("lens")?.lowercase()?.let { requestedLens ->
                        require(requestedLens in setOf("back", "front", "ultra_wide")) {
                            "Invalid camera lens '$requestedLens'"
                        }
                        cameraLens.set(requestedLens)
                        val wantFront = requestedLens == "front"
                        val currentFront = uiBridge.cameraControls.value?.frontCamera
                        if (uiBridge.connectedPeers.value.any { it.connected } && currentFront != null && currentFront != wantFront) {
                            uiBridge.switchCameraLens()
                        }
                    }
                    params.int("target_fps")?.let { fps ->
                        require(fps in setOf(15, 24, 30, 60)) {
                            "Invalid target_fps '$fps' (expected 15, 24, 30, or 60)"
                        }
                        uiBridge.setCameraTargetFps(fps)
                    }
                    params.int("zoom_x100")?.let { zoom ->
                        if (uiBridge.connectedPeers.value.any { it.connected }) {
                            uiBridge.setCameraZoom(zoom.coerceIn(100, 500))
                        }
                    }
                    params.int("exposure_ev_x10")?.let { rawEv ->
                        val clamped = rawEv.coerceIn(-20, 20)
                        cameraExposureEvX10.set(clamped)
                        if (uiBridge.connectedPeers.value.any { it.connected }) {
                            val evStep = (clamped / 5.0).roundToInt().coerceIn(-4, 4)
                            uiBridge.setCameraExposure(evStep)
                        }
                    }
                    params.bool("auto_framing")?.let { want ->
                        if (uiBridge.cameraEffects.value.centerStage != want) uiBridge.toggleCameraCenterStage()
                    }
                    params.int("portrait_blur_pct")?.let { pct ->
                        val want = pct > 0
                        if (uiBridge.cameraEffects.value.portraitBlur != want) uiBridge.toggleCameraPortraitBlur()
                    }
                    params.bool("pip_preview")?.let { cameraPipPreview.set(it) }
                    params.int("orientation_deg")?.let { deg ->
                        if (deg in setOf(0, 90, 180, 270)) cameraOrientationDeg.set(deg)
                    }
                }
                "set_preset" -> {
                    val preset = params.str("preset")?.lowercase() ?: error("Missing 'preset'")
                    require(preset in setOf("balanced", "low_light", "presentation", "portrait")) {
                        "Invalid camera preset '$preset'"
                    }
                    cameraPreset.set(preset)
                    val wantPortrait = preset == "portrait"
                    val wantCenterStage = preset == "presentation"
                    if (uiBridge.cameraEffects.value.portraitBlur != wantPortrait) uiBridge.toggleCameraPortraitBlur()
                    if (uiBridge.cameraEffects.value.centerStage != wantCenterStage) uiBridge.toggleCameraCenterStage()
                    val targetEvX10 = if (preset == "low_light") 10 else 0
                    cameraExposureEvX10.set(targetEvX10)
                    if (uiBridge.connectedPeers.value.any { it.connected }) {
                        uiBridge.setCameraExposure((targetEvX10 / 5.0).roundToInt())
                    }
                }
                else -> error("Invalid camera action '$camAction'")
            }
            buildJsonObject {
                put("action", camAction)
                put("cameraState", uiBridge.cameraStateText.value ?: "idle")
                put("lens", cameraLens.get())
                put("targetFps", uiBridge.settings.value.cameraFps)
                put("preset", cameraPreset.get())
                put("centerStage", uiBridge.cameraEffects.value.centerStage)
                put("portraitBlur", uiBridge.cameraEffects.value.portraitBlur)
                put("exposureEvX10", cameraExposureEvX10.get())
                put("orientationDeg", cameraOrientationDeg.get())
                put("pipPreview", cameraPipPreview.get())
            }
        }

        "ec0_screen_mirror_control" -> {
            val mirrorAction = params.str("action") ?: error("Missing 'action'")
            val requestedDevice = params.str("device_id")
            when (mirrorAction) {
                "start" -> {
                    val target = requireConnectedPeer(requestedDevice ?: uiBridge.selectedPeerDeviceId.value)
                    uiBridge.startMirrorFor(target)
                }
                "stop" -> uiBridge.stopScreenMirror()
                "screenshot" -> {
                    requireConnectedPeer(requestedDevice)
                    uiBridge.saveMirrorScreenshot()
                }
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
                "start" -> {
                    requireConnectedPeer()
                    if (!currentlyActive) uiBridge.toggleSidecarDisplay()
                }
                "stop" -> if (currentlyActive) uiBridge.toggleSidecarDisplay()
                "toggle" -> {
                    if (!currentlyActive) requireConnectedPeer()
                    uiBridge.toggleSidecarDisplay()
                }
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
            requireConnectedPeer()
            uiBridge.requestPhoneCapture(mode)
            buildJsonObject {
                put("requested", true)
                put("mode", mode)
            }
        }

        "ec0_audio_control" -> {
            val audioAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            requireConnectedPeer()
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

        "ec0_usb_transport" -> {
            val usbAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            when (usbAction) {
                "status" -> buildJsonObject {
                    put("action", "status")
                    put("usbTunnelActive", uiBridge.usbTunnelActive.value)
                    put("adbReady", uiBridge.adbReadyForAppStreaming.value)
                    put("autoBoost", usbAutoBoost.get())
                    put("preferredStream", usbStreamPreference.get())
                    put(
                        "tunnels",
                        buildJsonObject {
                            usbForwardPorts.forEach { (serial, port) -> put(serial, port) }
                        },
                    )
                }
                "probe" -> {
                    val devices = probeAdbDevices()
                    buildJsonObject {
                        put("action", "probe")
                        put("adbAvailable", devices != null)
                        put("usbTunnelActive", uiBridge.usbTunnelActive.value)
                        put(
                            "devices",
                            buildJsonArray {
                                devices.orEmpty().forEach { (serial, state) ->
                                    add(
                                        buildJsonObject {
                                            put("serial", serial)
                                            put("state", state)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
                "set_auto_boost" -> {
                    val enabled = params.bool("enabled") ?: true
                    usbAutoBoost.set(enabled)
                    if (enabled != uiBridge.usbTunnelActive.value && uiBridge.hasUsbTunnelControl) {
                        uiBridge.toggleUsbTunnel()
                    }
                    buildJsonObject {
                        put("action", "set_auto_boost")
                        put("autoBoost", enabled)
                        put("usbTunnelActive", uiBridge.usbTunnelActive.value)
                    }
                }
                "select_stream" -> {
                    val stream = params.str("stream")?.lowercase() ?: error("Missing 'stream'")
                    require(
                        stream in setOf(
                            "control_plane",
                            "clipboard",
                            "file_transfer",
                            "phone_drive",
                            "webcam",
                            "screen_mirror",
                            "sidecar",
                        ),
                    ) { "Invalid stream '$stream'" }
                    usbStreamPreference.set(stream)
                    val route = if (uiBridge.usbTunnelActive.value && usbAutoBoost.get()) "usb_adb" else "wifi_lan"
                    buildJsonObject {
                        put("action", "select_stream")
                        put("stream", stream)
                        put("selectedTransport", route)
                    }
                }
                "setup_tunnel" -> {
                    val serial = params.str("serial")?.trim()?.takeIf { it.isNotEmpty() }
                    if (serial != null) {
                        require(
                            serial.length <= 128 &&
                                !serial.startsWith('-') &&
                                serial.all { it.isLetterOrDigit() || it in "._-" },
                        ) {
                            "Invalid ADB serial '$serial'"
                        }
                    }
                    val remotePort = (params.int("remote_port") ?: 53318).coerceIn(1, 65535)
                    val localPort = (params.int("local_port") ?: 53318).coerceIn(1, 65535)
                    val cmd = buildList {
                        add("adb")
                        if (serial != null) {
                            add("-s")
                            add(serial)
                        }
                        add("reverse")
                        add("tcp:$remotePort")
                        add("tcp:$localPort")
                    }
                    val result = runExternalCommand(cmd, timeoutMs = 4_000L)
                    if (result.first == 0) {
                        usbForwardPorts[serial ?: "default"] = localPort
                    }
                    buildJsonObject {
                        put("action", "setup_tunnel")
                        put("established", result.first == 0)
                        put("serial", serial ?: "default")
                        put("remotePort", remotePort)
                        put("localPort", localPort)
                        if (result.first != 0) {
                            put("detail", result.second.ifBlank { "adb reverse failed (exit ${result.first})" })
                        }
                    }
                }
                else -> error("Invalid usb transport action '$usbAction'")
            }
        }

        "ec0_mcp_audit" -> {
            val auditAction = params.str("action")?.lowercase() ?: error("Missing 'action'")
            val mutating = auditAction in setOf("approve", "reject", "set_policy")
            if (mutating && tierRef.get().rank < AgentPermissionTier.FULL_CONTROL.rank) {
                error(
                    "PERMISSION_DENIED: ec0_mcp_audit action '$auditAction' requires 'full_control' tier " +
                        "(currently '${tierRef.get().wireName}').",
                )
            }
            val now = System.currentTimeMillis()
            synchronized(stateLock) {
                pruneExpiredApprovalsLocked(now)
                when (auditAction) {
                    "list" -> {
                        val limit = (params.int("limit") ?: 50).coerceIn(1, 200)
                        val recent = auditLog.toList().takeLast(limit).reversed()
                        buildJsonObject {
                            put("action", "list")
                            put("count", recent.size)
                            put(
                                "entries",
                                buildJsonArray {
                                    recent.forEach { e ->
                                        add(
                                            buildJsonObject {
                                                put("id", e.id)
                                                put("timestampMs", e.timestampMs)
                                                put("tool", e.tool)
                                                put("tier", e.tier)
                                                put("outcome", e.outcome)
                                                put("summary", e.summary)
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                    "pending" -> {
                        val open = pendingApprovals.values.filter { it.status == "pending" }
                        buildJsonObject {
                            put("action", "pending")
                            put("policyEnabled", confirmationPolicy.enabled)
                            put("count", open.size)
                            put(
                                "approvals",
                                buildJsonArray {
                                    open.forEach { a ->
                                        add(
                                            buildJsonObject {
                                                put("approvalId", a.id)
                                                put("tool", a.tool)
                                                put("summary", a.summary)
                                                put("createdAtMs", a.createdAtMs)
                                                put("expiresAtMs", a.expiresAtMs)
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                    "approve", "reject" -> {
                        val id = params.str("approval_id") ?: error("Missing 'approval_id'")
                        val record = pendingApprovals[id] ?: error("Unknown approval_id '$id'")
                        require(record.status == "pending") { "Approval '$id' is already '${record.status}'" }
                        record.status = if (auditAction == "approve") "approved" else "rejected"
                        buildJsonObject {
                            put("action", auditAction)
                            put("approvalId", record.id)
                            put("tool", record.tool)
                            put("status", record.status)
                        }
                    }
                    "set_policy" -> {
                        val enabled = params.bool("enabled") ?: confirmationPolicy.enabled
                        val ttl = params.long("approval_ttl_ms")?.coerceIn(5_000L, 600_000L)
                            ?: confirmationPolicy.approvalTtlMs
                        val notify = params.bool("desktop_notifications") ?: confirmationPolicy.desktopNotifications
                        val tools = params["tools"]?.jsonArray?.mapNotNull {
                            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()
                        }?.filter { it.isNotEmpty() }?.toSet() ?: confirmationPolicy.tools
                        confirmationPolicy = ConfirmationPolicy(
                            enabled = enabled,
                            approvalTtlMs = ttl,
                            desktopNotifications = notify,
                            tools = tools,
                        )
                        buildJsonObject {
                            put("action", "set_policy")
                            put("enabled", confirmationPolicy.enabled)
                            put("approvalTtlMs", confirmationPolicy.approvalTtlMs)
                            put("desktopNotifications", confirmationPolicy.desktopNotifications)
                            put(
                                "tools",
                                buildJsonArray {
                                    confirmationPolicy.tools.sorted().forEach { add(JsonPrimitive(it)) }
                                },
                            )
                        }
                    }
                    else -> error("Invalid mcp audit action '$auditAction'")
                }
            }
        }

        "ec0_remote_input" -> {
            val inputAction = params.str("action") ?: error("Missing 'action'")
            require(inputAction in setOf("tap", "swipe", "text", "back", "home", "recents")) {
                "Invalid remote input action '$inputAction'"
            }
            requireConnectedPeer()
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
            requireConnectedPeer()
            uiBridge.launchPhoneApp(pkg)
            buildJsonObject {
                put("launched", true)
                put("packageName", pkg)
            }
        }

        "ec0_rotate_session_keys" -> {
            requireConnectedPeer()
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

    private fun runLocalOcrDocument(file: File, lang: String, copyToClipboard: Boolean): JsonObject {
        var bounds: IntArray? = null
        var enhancedTempFile: File? = null
        var nativePreprocessed = false
        val image = runCatching { ImageIO.read(file) }.getOrNull()
        if (image != null && image.width > 0 && image.height > 0 && image.width * image.height <= 16_000_000) {
            val w = image.width
            val h = image.height
            val gray = ByteArray(w * h)
            var idx = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val rgb = image.getRGB(x, y)
                    val r = (rgb ushr 16) and 0xFF
                    val g = (rgb ushr 8) and 0xFF
                    val b = rgb and 0xFF
                    gray[idx++] = ((r * 77 + g * 150 + b * 29) ushr 8).toByte()
                }
            }
            bounds = RustCoreBridge.detectDocumentBounds(w, h, gray)
            val enhanced = RustCoreBridge.enhanceDocumentContrast(w, h, gray)
            if (enhanced != null && enhanced.size == gray.size) {
                nativePreprocessed = true
                runCatching {
                    val outImg = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
                    val raster = outImg.raster
                    for (y in 0 until h) {
                        val rowOff = y * w
                        for (x in 0 until w) {
                            raster.setSample(x, y, 0, enhanced[rowOff + x].toInt() and 0xFF)
                        }
                    }
                    val tmp = Files.createTempFile("ec0-ocr-", ".png").toFile()
                    if (ImageIO.write(outImg, "png", tmp)) {
                        enhancedTempFile = tmp
                    } else {
                        tmp.delete()
                    }
                }
            }
        }

        val ocrInput = enhancedTempFile ?: file
        val (exitCode, output) = try {
            runExternalCommand(listOf("tesseract", ocrInput.absolutePath, "stdout", "-l", lang), timeoutMs = 15_000L)
        } finally {
            runCatching { enhancedTempFile?.delete() }
        }

        val extractedText = if (exitCode == 0) output.trim() else ""
        val urls = URL_REGEX.findAll(extractedText).map { it.value }.distinct().toList()
        val otps = OTP_REGEX.findAll(extractedText).map { it.groupValues[1] }.distinct().toList()
        val copied = if (copyToClipboard && extractedText.isNotEmpty()) pushClipboardText(extractedText) else false

        return buildJsonObject {
            put("imagePath", file.absolutePath)
            put("lang", lang)
            put("ocrEngineAvailable", exitCode == 0)
            put("nativePreprocessed", nativePreprocessed)
            put("text", extractedText)
            put("copiedToClipboard", copied)
            if (bounds != null && bounds.size == 4) {
                val left = bounds[0]
                val top = bounds[1]
                val right = bounds[2]
                val bottom = bounds[3]
                put(
                    "documentBounds",
                    buildJsonObject {
                        put("x", left)
                        put("y", top)
                        put("left", left)
                        put("top", top)
                        put("right", right)
                        put("bottom", bottom)
                        put("width", (right - left).coerceAtLeast(0))
                        put("height", (bottom - top).coerceAtLeast(0))
                    },
                )
            }
            put("urls", buildJsonArray { urls.forEach { add(JsonPrimitive(it)) } })
            put("otpCodes", buildJsonArray { otps.forEach { add(JsonPrimitive(it)) } })
            if (exitCode != 0) {
                put("detail", output.ifBlank { "Install 'tesseract-ocr' for local text extraction." })
            }
        }
    }

    private fun probeAdbDevices(): List<Pair<String, String>>? {
        val (code, out) = runExternalCommand(listOf("adb", "devices"), timeoutMs = 3_000L)
        if (code != 0) return null
        return out.lineSequence()
            .drop(1)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val cols = line.split(Regex("\\s+"))
                if (cols.size >= 2) cols[0] to cols[1] else null
            }
            .toList()
    }

    private fun runExternalCommand(argv: List<String>, timeoutMs: Long): Pair<Int, String> = runCatching {
        val proc = ProcessBuilder(argv)
            .redirectErrorStream(true)
            .start()
        runCatching { proc.outputStream.close() }
        var captured = ""
        val reader = Thread({
            captured = runCatching { proc.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
        }, "ec0-agent-cmd-drain").apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            runCatching { reader.join(250L) }
            return -1 to "Command timed out after ${timeoutMs}ms"
        }
        runCatching { reader.join(500L) }
        proc.exitValue() to captured
    }.getOrElse { e ->
        -1 to (e.message ?: "Command failed")
    }

    private fun resolvePeerId(query: String): String? =
        uiBridge.connectedPeers.value.firstOrNull {
            it.deviceId.equals(query, ignoreCase = true) || it.alias.equals(query, ignoreCase = true)
        }?.deviceId

    private fun requireConnectedPeer(targetQuery: String? = null): String {
        val peers = uiBridge.connectedPeers.value
        if (!targetQuery.isNullOrBlank()) {
            val matched = peers.firstOrNull {
                it.deviceId.equals(targetQuery, ignoreCase = true) ||
                    it.alias.equals(targetQuery, ignoreCase = true)
            } ?: error("No paired device matching '$targetQuery'")
            if (!matched.connected) {
                error("Paired device '${matched.alias}' is currently offline")
            }
            return matched.deviceId
        }
        val selectedId = uiBridge.selectedPeerDeviceId.value
        val activeConnected = peers.firstOrNull {
            it.connected && (selectedId == null || it.deviceId.equals(selectedId, ignoreCase = true))
        } ?: peers.firstOrNull { it.connected }
        return activeConnected?.deviceId
            ?: error("No connected paired device available. Connect your phone first.")
    }

    private fun errorResponse(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    companion object {
        private const val MAX_AUDIT_ENTRIES = 200
        private val URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
        private val OTP_REGEX = Regex("""\b(\d{6})\b""")
        private val REDACTED_PARAM_KEYS = setOf("text", "body", "reply_text", "token")
        private val DEFAULT_GATED_TOOLS = setOf(
            "ec0_send_sms",
            "ec0_reply_notification",
            "ec0_notification_action",
            "ec0_remote_input",
            "ec0_launch_phone_app",
            "ec0_revoke_device",
        )

        val TOOL_REQUIRED_TIERS: Map<String, AgentPermissionTier> = mapOf(
            // Read-only (10)
            "ec0_get_status" to AgentPermissionTier.READ_ONLY,
            "ec0_get_pairing_qr" to AgentPermissionTier.READ_ONLY,
            "ec0_list_devices" to AgentPermissionTier.READ_ONLY,
            "ec0_get_clipboard" to AgentPermissionTier.READ_ONLY,
            "ec0_list_notifications" to AgentPermissionTier.READ_ONLY,
            "ec0_get_active_tabs" to AgentPermissionTier.READ_ONLY,
            "ec0_list_remote_files" to AgentPermissionTier.READ_ONLY,
            "ec0_list_sms_threads" to AgentPermissionTier.READ_ONLY,
            "ec0_get_status_bar" to AgentPermissionTier.READ_ONLY,
            "ec0_mcp_audit" to AgentPermissionTier.READ_ONLY,
            // Standard (23)
            "ec0_select_active_device" to AgentPermissionTier.STANDARD,
            "ec0_connect_device" to AgentPermissionTier.STANDARD,
            "ec0_send_clipboard" to AgentPermissionTier.STANDARD,
            "ec0_clipboard_vault" to AgentPermissionTier.STANDARD,
            "ec0_pocket_shelf" to AgentPermissionTier.STANDARD,
            "ec0_ocr_document" to AgentPermissionTier.STANDARD,
            "ec0_handoff_url" to AgentPermissionTier.STANDARD,
            "ec0_send_file" to AgentPermissionTier.STANDARD,
            "ec0_read_remote_file" to AgentPermissionTier.STANDARD,
            "ec0_dismiss_notification" to AgentPermissionTier.STANDARD,
            "ec0_notification_rule" to AgentPermissionTier.STANDARD,
            "ec0_set_focus_mode" to AgentPermissionTier.STANDARD,
            "ec0_media_control" to AgentPermissionTier.STANDARD,
            "ec0_ring_device" to AgentPermissionTier.STANDARD,
            "ec0_camera_control" to AgentPermissionTier.STANDARD,
            "ec0_screen_mirror_control" to AgentPermissionTier.STANDARD,
            "ec0_sidecar_control" to AgentPermissionTier.STANDARD,
            "ec0_universal_control" to AgentPermissionTier.STANDARD,
            "ec0_capture_from_phone" to AgentPermissionTier.STANDARD,
            "ec0_audio_control" to AgentPermissionTier.STANDARD,
            "ec0_usb_transport" to AgentPermissionTier.STANDARD,
            "ec0_mesh_switch" to AgentPermissionTier.STANDARD,
            "ec0_rotate_session_keys" to AgentPermissionTier.STANDARD,
            // Full Control (6)
            "ec0_remote_input" to AgentPermissionTier.FULL_CONTROL,
            "ec0_reply_notification" to AgentPermissionTier.FULL_CONTROL,
            "ec0_notification_action" to AgentPermissionTier.FULL_CONTROL,
            "ec0_send_sms" to AgentPermissionTier.FULL_CONTROL,
            "ec0_launch_phone_app" to AgentPermissionTier.FULL_CONTROL,
            "ec0_revoke_device" to AgentPermissionTier.FULL_CONTROL,
        )

        val TOOL_ALLOWED_PARAMS: Map<String, Set<String>> = mapOf(
            "ec0_get_status" to emptySet(),
            "ec0_get_status_bar" to emptySet(),
            "ec0_get_pairing_qr" to setOf("refresh"),
            "ec0_list_devices" to emptySet(),
            "ec0_select_active_device" to setOf("device_id"),
            "ec0_connect_device" to setOf("device_id"),
            "ec0_get_clipboard" to setOf("limit", "query", "kind", "pinned_only", "approval_id"),
            "ec0_send_clipboard" to setOf("text", "mime", "sensitive", "ttl_ms", "target", "approval_id"),
            "ec0_clipboard_vault" to setOf("action", "id", "query", "kind", "pinned_only", "limit"),
            "ec0_pocket_shelf" to setOf("action", "file_path", "target", "id", "limit"),
            "ec0_ocr_document" to setOf("image_path", "lang", "copy_to_clipboard"),
            "ec0_handoff_url" to setOf(
                "url",
                "title",
                "scroll_pct",
                "scroll_y_px",
                "media_position_sec",
                "selected_text",
                "target",
            ),
            "ec0_get_active_tabs" to setOf("limit"),
            "ec0_send_file" to setOf("file_path", "device_id", "approval_id"),
            "ec0_list_remote_files" to setOf("remote_path"),
            "ec0_read_remote_file" to setOf("remote_path"),
            "ec0_list_notifications" to setOf("limit", "grouped"),
            "ec0_dismiss_notification" to setOf("notification_id"),
            "ec0_reply_notification" to setOf("notification_id", "reply_text", "approval_id"),
            "ec0_notification_action" to setOf("notification_id", "action", "action_id", "reply_text", "approval_id"),
            "ec0_notification_rule" to setOf(
                "action",
                "package_name",
                "muted",
                "allow_during_focus",
                "auto_extract_otp",
                "priority",
            ),
            "ec0_list_sms_threads" to setOf("refresh"),
            "ec0_send_sms" to setOf("address", "body", "approval_id"),
            "ec0_set_focus_mode" to setOf("mode"),
            "ec0_media_control" to setOf("action", "volume_pct"),
            "ec0_ring_device" to setOf("ring"),
            "ec0_camera_control" to setOf(
                "action",
                "lens",
                "preset",
                "zoom_x100",
                "exposure_ev_x10",
                "auto_framing",
                "portrait_blur_pct",
                "target_fps",
                "pip_preview",
                "orientation_deg",
            ),
            "ec0_screen_mirror_control" to setOf("action", "device_id"),
            "ec0_sidecar_control" to setOf("action"),
            "ec0_universal_control" to setOf("edge", "return_cursor"),
            "ec0_capture_from_phone" to setOf("mode"),
            "ec0_audio_control" to setOf("action"),
            "ec0_usb_transport" to setOf("action", "enabled", "stream", "serial", "remote_port", "local_port"),
            "ec0_mesh_switch" to setOf(
                "action",
                "query",
                "target",
                "device_id",
                "alias",
                "device_type",
                "online",
                "battery_pct",
                "charging",
                "signal_dbm",
                "usb_serial",
            ),
            "ec0_mcp_audit" to setOf(
                "action",
                "limit",
                "approval_id",
                "enabled",
                "approval_ttl_ms",
                "desktop_notifications",
                "tools",
            ),
            "ec0_remote_input" to setOf(
                "action",
                "x_permille",
                "y_permille",
                "end_x_permille",
                "end_y_permille",
                "duration_ms",
                "text",
                "approval_id",
            ),
            "ec0_launch_phone_app" to setOf("package_name", "approval_id"),
            "ec0_rotate_session_keys" to emptySet(),
            "ec0_revoke_device" to setOf("device_id", "approval_id"),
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
            val lower = trimmed.lowercase(Locale.ROOT)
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
