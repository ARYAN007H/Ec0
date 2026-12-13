/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.desktop.agent

import ec0.ui.models.Capabilities
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.SettingsState
import ec0.ui.models.TransferItem
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalAgentBridgeServerTest {

    private class FakeUiBridge : UiBridge {
        override val devices: StateFlow<List<UiDevice>> = MutableStateFlow(emptyList())
        override val transfers: StateFlow<List<TransferItem>> = MutableStateFlow(emptyList())
        override val settings = MutableStateFlow(SettingsState(alias = "ThinkPad-X1"))
        override val scanning: StateFlow<Boolean> = MutableStateFlow(false)
        override val capabilities = Capabilities(true, true, true, false, true)
        override val connectedPeers = MutableStateFlow(
            listOf(
                ConnectedPeerSummary(
                    deviceId = "pixel-9",
                    alias = "Pixel 9 Pro",
                    transport = "Wi-Fi PQ-Encrypted",
                    connected = true,
                    batteryPct = 86,
                    postQuantumActive = true,
                ),
            ),
        )
        override val focusMode = MutableStateFlow("off")
        override val pairingQr = MutableStateFlow<ec0.ui.models.PairingQr?>(
            ec0.ui.models.PairingQr("ec0://pair?host=127.0.0.1&port=42090&pin=123456", 1, listOf(true)),
        )
        override val sidecarActive = MutableStateFlow(false)
        val lastTouchAction = AtomicReference<String?>(null)
        val lastHandoffUrl = AtomicReference<String?>(null)
        val lastCaptureMode = AtomicReference<String?>(null)
        val audioToggles = AtomicReference<String?>(null)

        override fun startScan() {}
        override fun cancelTransfer(id: String) {}
        override fun updateSettings(transform: (SettingsState) -> SettingsState) {
            settings.value = transform(settings.value)
        }
        override fun sendFile(fileRef: Any, device: UiDevice) {}
        override fun setFocusMode(mode: String) {
            focusMode.value = mode
        }
        override fun sendHandoffUrl(url: String) {
            lastHandoffUrl.set(url)
        }
        override fun toggleSidecarDisplay() {
            sidecarActive.value = !sidecarActive.value
        }
        override fun setUniversalControlEdge(edge: String) {
            settings.value = settings.value.copy(universalControlEdge = edge)
        }
        override fun requestPhoneCapture(mode: String) {
            lastCaptureMode.set(mode)
        }
        override fun togglePhoneAudioSink() {
            audioToggles.set("phone_audio")
        }
        override fun toggleCallAudioHandoff() {
            audioToggles.set("call_audio")
        }
        override fun sendPhoneTouch(
            action: String,
            xPermille: Int,
            yPermille: Int,
            endXPermille: Int,
            endYPermille: Int,
            durationMs: Int,
            text: String?,
        ) {
            lastTouchAction.set(action)
        }
    }

    @Test
    fun bridgeEnforcesBearerAuthTiersAndExecutesLiveActionsOverLoopback() {
        val fakeBridge = FakeUiBridge()
        val copiedClipboard = AtomicReference<String?>(null)
        val tmpDir = Files.createTempDirectory("ec0-agent-bridge-test").toFile()
        val descriptorFile = File(tmpDir, "agent-bridge.json")

        val server = LocalAgentBridgeServer(
            uiBridge = fakeBridge,
            pushClipboardText = { text -> copiedClipboard.set(text); true },
            reconnectDevices = { 1 },
            descriptorFile = descriptorFile,
            initialTier = AgentPermissionTier.STANDARD,
        )

        try {
            val port = server.start()
            assertTrue(port > 0)
            assertTrue(descriptorFile.exists(), "Bridge descriptor file must be written on start")

            val meta = Json.parseToJsonElement(descriptorFile.readText()).jsonObject
            assertEquals("127.0.0.1", meta["host"]!!.jsonPrimitive.content)
            assertEquals(port, meta["port"]!!.jsonPrimitive.int)
            val token = meta["token"]!!.jsonPrimitive.content
            assertEquals(64, token.length)

            fun rpc(tok: String, action: String, params: kotlinx.serialization.json.JsonObject = buildJsonObject {}): kotlinx.serialization.json.JsonObject {
                Socket("127.0.0.1", port).use { sock ->
                    val payload = buildJsonObject {
                        put("token", tok)
                        put("action", action)
                        put("params", params)
                    }.toString() + "\n"
                    sock.getOutputStream().write(payload.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    val line = BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
                    return Json.parseToJsonElement(line).jsonObject
                }
            }

            // 1. Wrong token rejected
            val unauth = rpc("wrong-token", "ec0_list_devices")
            assertFalse(unauth["ok"]!!.jsonPrimitive.boolean)
            assertTrue(unauth["error"]!!.jsonPrimitive.content.contains("UNAUTHORIZED"))

            // 2. Valid token lists live paired devices + pairing QR
            val devicesResp = rpc(token, "ec0_list_devices")
            assertTrue(devicesResp["ok"]!!.jsonPrimitive.boolean)
            val paired = devicesResp["data"]!!.jsonObject["pairedDevices"]!!.jsonArray
            assertEquals(1, paired.size)
            assertEquals("Pixel 9 Pro", paired[0].jsonObject["alias"]!!.jsonPrimitive.content)

            val qrResp = rpc(token, "ec0_get_pairing_qr")
            assertTrue(qrResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(qrResp["data"]!!.jsonObject["pairingUri"]!!.jsonPrimitive.content.startsWith("ec0://pair"))

            // 3. Standard tier allows clipboard push, focus mode, sidecar, universal control, capture & audio
            val clipResp = rpc(token, "ec0_send_clipboard", buildJsonObject { put("text", "synced via mcp") })
            assertTrue(clipResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("synced via mcp", copiedClipboard.get())

            val focusResp = rpc(token, "ec0_set_focus_mode", buildJsonObject { put("mode", "work") })
            assertTrue(focusResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("work", fakeBridge.focusMode.value)

            val sidecarResp = rpc(token, "ec0_sidecar_control", buildJsonObject { put("action", "start") })
            assertTrue(sidecarResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(fakeBridge.sidecarActive.value)

            val ucResp = rpc(token, "ec0_universal_control", buildJsonObject { put("edge", "right") })
            assertTrue(ucResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("right", fakeBridge.settings.value.universalControlEdge)

            val capResp = rpc(token, "ec0_capture_from_phone", buildJsonObject { put("mode", "document_scan") })
            assertTrue(capResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("document_scan", fakeBridge.lastCaptureMode.get())

            val audResp = rpc(token, "ec0_audio_control", buildJsonObject { put("action", "toggle_phone_audio") })
            assertTrue(audResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("phone_audio", fakeBridge.audioToggles.get())

            // 4. Blocks unsafe javascript: URL and path traversal
            val badUrl = rpc(token, "ec0_handoff_url", buildJsonObject { put("url", "javascript:alert(1)") })
            assertFalse(badUrl["ok"]!!.jsonPrimitive.boolean)

            val badPath = rpc(token, "ec0_list_remote_files", buildJsonObject { put("remote_path", "/../../etc") })
            assertFalse(badPath["ok"]!!.jsonPrimitive.boolean)

            // 5. Standard tier blocks Full Control actions until explicitly upgraded
            val blockedTouch = rpc(token, "ec0_remote_input", buildJsonObject { put("action", "tap") })
            assertFalse(blockedTouch["ok"]!!.jsonPrimitive.boolean)
            assertTrue(blockedTouch["error"]!!.jsonPrimitive.content.contains("PERMISSION_DENIED"))

            // 6. Upgrade to Full Control unlocks remote input immediately
            server.updatePermissionTier("full_control")
            val okTouch = rpc(token, "ec0_remote_input", buildJsonObject { put("action", "tap") })
            assertTrue(okTouch["ok"]!!.jsonPrimitive.boolean)
            assertEquals("tap", fakeBridge.lastTouchAction.get())
        } finally {
            server.close()
            assertFalse(descriptorFile.exists(), "Bridge descriptor file must be removed on close")
            tmpDir.deleteRecursively()
        }
    }
}
