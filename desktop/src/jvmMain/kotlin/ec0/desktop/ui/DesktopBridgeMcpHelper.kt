/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * AI Agent (MCP) loopback bridge factory, config snippet generator,
 * Smart Connect pairing QR builder, and v4l2 preflight helper extracted from DesktopBridge.
 */
package ec0.desktop.ui

import ec0.core.engine.services.V4l2Outcome
import ec0.desktop.agent.AgentPermissionTier
import ec0.desktop.agent.LocalAgentBridgeServer
import ec0.ui.models.SmartConnectPairingQr
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal fun DesktopBridge.buildSmartConnectPairingQrImpl(): SmartConnectPairingQr? {
    val coordinator = hubRef?.node?.smartConnectCoordinator ?: return null
    return runCatching {
        val nowMs = System.currentTimeMillis()
        val payload = coordinator.buildPairingQrPayload(nowMs)
        val matrix = coordinator.buildPairingQrMatrix(nowMs)
        SmartConnectPairingQr(
            payload = payload,
            size = matrix.size,
            modules = matrix.toRowMajorList(),
            wsPort = smartConnectWsPortRef ?: coordinator.boundPort,
            deviceName = coordinator.deviceName,
        )
    }.getOrNull()
}

internal fun DesktopBridge.setupV4l2LoopbackImpl() {
    val coordinator = hubRef?.node?.cameraCoordinator ?: run {
        _v4l2Preflight.value = "Engine offline — start the hub first"
        return
    }
    bridgeScope.launch(Dispatchers.IO) {
        _v4l2Preflight.value = "Checking virtual camera driver…"
        val result = coordinator.v4l2Preflight()
        _v4l2Preflight.value = when (result.outcome) {
            V4l2Outcome.READY ->
                "Virtual camera ready (/dev/video10)"
            V4l2Outcome.NEEDS_PASSWORD ->
                "Run: ${result.remediationCommand}"
            V4l2Outcome.MODPROBE_FAILED ->
                "Driver load failed. Run: ${result.remediationCommand}"
            V4l2Outcome.SCRCPY_UNSUPPORTED ->
                "scrcpy ${result.scrcpyVersionText ?: "not found"} — need >= 2.2"
        }
    }
}

internal fun DesktopBridge.createAgentBridgeServerImpl(): LocalAgentBridgeServer? {
    val h = hubRef ?: return null
    return LocalAgentBridgeServer(
        uiBridge = this,
        pushClipboardText = { text ->
            runCatching {
                val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                cb.setContents(java.awt.datatransfer.StringSelection(text), null)
            }.isSuccess
        },
        reconnectDevices = { targetId ->
            val targets = if (targetId.isNullOrBlank() || targetId.equals("all", ignoreCase = true)) {
                h.pinnedPeers.value.map { it.deviceId }
            } else {
                listOf(targetId)
            }
            targets.forEach { pid ->
                bridgeScope.launch(Dispatchers.IO) {
                    runCatching { h.node.connectToPeer(pid) }
                }
            }
            targets.size
        },
        initialTier = AgentPermissionTier.parse(settings.value.mcpPermissionTier),
    ).also { srv ->
        if (settings.value.mcpBridgeEnabled) {
            runCatching { srv.start() }
        }
    }
}

internal object DesktopMcpHelper {
    fun buildMcpConfigSnippet(client: String, bin: String = resolveMcpBinaryPath()): String =
        when (client.lowercase()) {
            "claude-code" -> "claude mcp add ec0 -- $bin"
            "codex" -> "[mcp_servers.ec0]\ncommand = \"$bin\"\nargs = []"
            "cursor", "windsurf" -> """
                {
                  "mcpServers": {
                    "ec0": {
                      "command": "$bin",
                      "args": [],
                      "env": {}
                    }
                  }
                }
            """.trimIndent()
            else -> """
                {
                  "mcpServers": {
                    "ec0": {
                      "command": "$bin",
                      "args": []
                    }
                  }
                }
            """.trimIndent()
        }

    val AGENT_INTEGRATION_GUIDE: String = """
        # ec0 Ecosystem MCP Tools (Local Post-Quantum Continuity)
        You have access to the `ec0` MCP server controlling the user's paired Linux & Android devices.
        - Always call `ec0_list_devices` first to see which phones/tablets are online and their battery levels.
        - Use `ec0_send_clipboard`, `ec0_handoff_url`, `ec0_send_file`, `ec0_list_remote_files`, `ec0_read_remote_file`, `ec0_list_notifications`, `ec0_set_focus_mode`, `ec0_media_control`, `ec0_camera_control`, `ec0_screen_mirror_control`, and `ec0_ring_device`.
        - Pass `"target": "all"` (or `"device_id": "all"`) to fan out across all connected devices simultaneously.
        - Ask for user confirmation before sending SMS (`ec0_send_sms`), replying to notifications (`ec0_reply_notification`), injecting touch input (`ec0_remote_input`), or revoking a device (`ec0_revoke_device`).
    """.trimIndent()

    fun resolveMcpBinaryPath(): String {
        val candidates = listOf(
            File("/opt/ec0/lib/app/resources/ec0-mcp"),
            File("/usr/local/bin/ec0-mcp"),
            File(System.getProperty("user.home", "."), ".local/bin/ec0-mcp"),
        )
        return candidates.firstOrNull { it.exists() && it.canExecute() }?.absolutePath ?: "ec0-mcp"
    }

    fun copyTextToSystemClipboard(text: String) {
        runCatching {
            val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
            cb.setContents(java.awt.datatransfer.StringSelection(text), null)
        }
    }
}
