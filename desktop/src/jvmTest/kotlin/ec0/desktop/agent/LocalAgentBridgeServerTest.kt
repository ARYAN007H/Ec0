/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.desktop.agent

import ec0.core.engine.protocol.ClipboardContentKind
import ec0.desktop.ui.resolveClipboardSmartKind
import ec0.ui.models.Capabilities
import ec0.ui.models.ClipboardShelfItemUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.NotificationItem
import ec0.ui.models.SettingsState
import ec0.ui.models.TransferDirection
import ec0.ui.models.TransferItem
import ec0.ui.models.TransferState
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
import java.awt.image.BufferedImage
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalAgentBridgeServerTest {

    private class FakeUiBridge : UiBridge {
        override val devices: StateFlow<List<UiDevice>> = MutableStateFlow(emptyList())
        override val transfers = MutableStateFlow(
            listOf(
                TransferItem(
                    id = "tx-1",
                    fileName = "notes.pdf",
                    direction = TransferDirection.OUTGOING,
                    peerAlias = "Pixel 9 Pro",
                    sizeBytes = 1024,
                    progressPct = 50,
                    state = TransferState.RUNNING,
                ),
            ),
        )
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
        override val selectedPeerDeviceId = MutableStateFlow<String?>("pixel-9")
        override val focusMode = MutableStateFlow("off")
        override val pairingQr = MutableStateFlow<ec0.ui.models.PairingQr?>(
            ec0.ui.models.PairingQr("ec0://pair?host=127.0.0.1&port=42090&pin=123456", 1, listOf(true)),
        )
        override val sidecarActive = MutableStateFlow(false)
        override val clipboardShelf = MutableStateFlow(
            listOf(
                ClipboardShelfItemUi(
                    id = "clip-1",
                    preview = "https://ec0.dev/docs",
                    mime = "text/plain",
                    sourceDevice = "ThinkPad-X1",
                    pinned = false,
                    sensitive = false,
                    timestampMs = 1_700_000_000_000L,
                    smartKind = "URL",
                ),
            ),
        )
        override val relayedNotifications = MutableStateFlow(
            listOf(
                NotificationItem(
                    id = "notif-1",
                    appName = "Messages",
                    appPackage = "com.google.android.apps.messaging",
                    title = "Alex",
                    body = "Your code is 123456",
                    canReply = true,
                    otpCode = "123456",
                    actions = listOf("Mark as read", "Archive"),
                ),
            ),
        )
        override val mutedNotificationApps = MutableStateFlow<Set<String>>(emptySet())
        val lastTouchAction = AtomicReference<String?>(null)
        val lastHandoffUrl = AtomicReference<String?>(null)
        val lastCaptureMode = AtomicReference<String?>(null)
        val audioToggles = AtomicReference<String?>(null)
        val lastNotifAction = AtomicReference<String?>(null)
        val lastSentFile = AtomicReference<String?>(null)
        val cancelledTransferId = AtomicReference<String?>(null)
        val lastCameraExposure = AtomicReference<Int?>(null)
        var purgedClipboardCount = 0

        override fun startScan() {}
        override fun cancelTransfer(id: String) {
            cancelledTransferId.set(id)
        }
        override fun updateSettings(transform: (SettingsState) -> SettingsState) {
            settings.value = transform(settings.value)
        }
        override fun sendFile(fileRef: Any, device: UiDevice) {}
        override fun sendFileToPairedPeer(fileRef: Any, deviceId: String) {
            lastSentFile.set("$deviceId:${(fileRef as? File)?.name ?: fileRef}")
        }
        override fun selectActivePeer(deviceId: String) {
            selectedPeerDeviceId.value = deviceId
        }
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
        override fun setCameraExposure(ev: Int) {
            lastCameraExposure.set(ev)
        }
        override fun setCameraTargetFps(fps: Int) {
            settings.value = settings.value.copy(cameraFps = fps)
        }
        override fun toggleClipboardPin(entryId: String) {
            clipboardShelf.value = clipboardShelf.value.map {
                if (it.id == entryId) it.copy(pinned = !it.pinned) else it
            }
        }
        override fun removeClipboardEntry(entryId: String): Boolean {
            val before = clipboardShelf.value.size
            clipboardShelf.value = clipboardShelf.value.filterNot { it.id == entryId }
            return clipboardShelf.value.size < before
        }
        override fun purgeExpiredClipboard(): Int = purgedClipboardCount
        override fun muteNotificationApp(packageName: String) {
            mutedNotificationApps.value = mutedNotificationApps.value + packageName
        }
        override fun unmuteNotificationApp(packageName: String) {
            mutedNotificationApps.value = mutedNotificationApps.value - packageName
        }
        override fun triggerNotificationAction(notifId: String, actionIndex: Int, label: String) {
            lastNotifAction.set("$notifId:$actionIndex:$label")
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
    fun bridgeEnforcesBearerAuthTiersAndExecutesAll39ToolsOverLoopback() {
        val fakeBridge = FakeUiBridge()
        val copiedClipboard = AtomicReference<String?>(null)
        val tmpDir = Files.createTempDirectory("ec0-agent-bridge-test").toFile()
        val descriptorFile = File(tmpDir, "agent-bridge.json")
        val sampleFile = File(tmpDir, "sample.txt").apply { writeText("hello ec0") }
        val sampleImg = File(tmpDir, "doc.png").apply {
            val img = BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB)
            for (y in 8..23) {
                for (x in 8..23) {
                    img.setRGB(x, y, 0xFFFFFF)
                }
            }
            ImageIO.write(img, "png", this)
        }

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
            assertEquals("ec0-desktop", meta["daemon"]!!.jsonPrimitive.content)
            val token = meta["token"]!!.jsonPrimitive.content
            assertEquals(64, token.length)

            fun rpc(
                tok: String,
                action: String,
                params: kotlinx.serialization.json.JsonObject = buildJsonObject {},
            ): kotlinx.serialization.json.JsonObject {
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

            // 2. Valid token lists live paired devices + pairing QR + status bar pill
            val devicesResp = rpc(token, "ec0_list_devices")
            assertTrue(devicesResp["ok"]!!.jsonPrimitive.boolean)
            val paired = devicesResp["data"]!!.jsonObject["pairedDevices"]!!.jsonArray
            assertEquals(1, paired.size)
            assertEquals("Pixel 9 Pro", paired[0].jsonObject["alias"]!!.jsonPrimitive.content)

            val qrResp = rpc(token, "ec0_get_pairing_qr")
            assertTrue(qrResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(qrResp["data"]!!.jsonObject["pairingUri"]!!.jsonPrimitive.content.startsWith("ec0://pair"))

            val barResp = rpc(token, "ec0_get_status_bar")
            assertTrue(barResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(barResp["data"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("Pixel 9 Pro"))
            assertEquals("connected", barResp["data"]!!.jsonObject["class"]!!.jsonPrimitive.content)

            // 3. Standard tier tools + 9 parity tools
            val clipResp = rpc(token, "ec0_send_clipboard", buildJsonObject { put("text", "synced via mcp") })
            assertTrue(clipResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("synced via mcp", copiedClipboard.get())

            val vaultPin = rpc(token, "ec0_clipboard_vault", buildJsonObject { put("action", "pin"); put("id", 1) })
            assertTrue(vaultPin["ok"]!!.jsonPrimitive.boolean)
            assertTrue(fakeBridge.clipboardShelf.value.first().pinned)

            fakeBridge.purgedClipboardCount = 1
            val vaultPurge = rpc(token, "ec0_clipboard_vault", buildJsonObject { put("action", "purge_expired") })
            assertTrue(vaultPurge["ok"]!!.jsonPrimitive.boolean)
            assertEquals(1, vaultPurge["data"]!!.jsonObject["purged"]!!.jsonPrimitive.int)

            val pocketEnqueue = rpc(
                token,
                "ec0_pocket_shelf",
                buildJsonObject { put("action", "enqueue"); put("file_path", sampleFile.absolutePath) },
            )
            assertTrue(pocketEnqueue["ok"]!!.jsonPrimitive.boolean)
            assertEquals("pixel-9:sample.txt", fakeBridge.lastSentFile.get())

            val pocketCancel = rpc(token, "ec0_pocket_shelf", buildJsonObject { put("action", "cancel"); put("id", 1) })
            assertTrue(pocketCancel["ok"]!!.jsonPrimitive.boolean)
            assertEquals("tx-1", fakeBridge.cancelledTransferId.get())

            val ruleSet = rpc(
                token,
                "ec0_notification_rule",
                buildJsonObject {
                    put("action", "set")
                    put("package_name", "com.example.noisy")
                    put("muted", true)
                },
            )
            assertTrue(ruleSet["ok"]!!.jsonPrimitive.boolean)
            assertTrue("com.example.noisy" in fakeBridge.mutedNotificationApps.value)

            val meshSearch = rpc(token, "ec0_mesh_switch", buildJsonObject { put("action", "search"); put("query", "pixel") })
            assertTrue(meshSearch["ok"]!!.jsonPrimitive.boolean)
            assertEquals(1, meshSearch["data"]!!.jsonObject["count"]!!.jsonPrimitive.int)

            val usbStatus = rpc(token, "ec0_usb_transport", buildJsonObject { put("action", "status") })
            assertTrue(usbStatus["ok"]!!.jsonPrimitive.boolean)

            val badSerialDash = rpc(
                token,
                "ec0_usb_transport",
                buildJsonObject { put("action", "setup_tunnel"); put("serial", "-v") },
            )
            assertFalse(badSerialDash["ok"]!!.jsonPrimitive.boolean)

            val badSerialColon = rpc(
                token,
                "ec0_usb_transport",
                buildJsonObject { put("action", "setup_tunnel"); put("serial", "10.0.0.1:5555") },
            )
            assertFalse(badSerialColon["ok"]!!.jsonPrimitive.boolean)

            val ocrResp = rpc(
                token,
                "ec0_ocr_document",
                buildJsonObject { put("image_path", sampleImg.absolutePath); put("lang", "eng") },
            )
            assertTrue(ocrResp["ok"]!!.jsonPrimitive.boolean)
            ocrResp["data"]!!.jsonObject["documentBounds"]?.jsonObject?.let { db ->
                val x = db["x"]!!.jsonPrimitive.int
                val y = db["y"]!!.jsonPrimitive.int
                val right = db["right"]!!.jsonPrimitive.int
                val bottom = db["bottom"]!!.jsonPrimitive.int
                assertEquals(right - x, db["width"]!!.jsonPrimitive.int)
                assertEquals(bottom - y, db["height"]!!.jsonPrimitive.int)
            }

            val camPatch = rpc(
                token,
                "ec0_camera_control",
                buildJsonObject {
                    put("action", "studio_patch")
                    put("target_fps", 60)
                    put("exposure_ev_x10", 10)
                    put("lens", "front")
                },
            )
            assertTrue(camPatch["ok"]!!.jsonPrimitive.boolean)
            assertEquals(60, fakeBridge.settings.value.cameraFps)
            assertEquals(2, fakeBridge.lastCameraExposure.get())

            val vaultRemove = rpc(token, "ec0_clipboard_vault", buildJsonObject { put("action", "remove"); put("id", 1) })
            assertTrue(vaultRemove["ok"]!!.jsonPrimitive.boolean)
            assertTrue(vaultRemove["data"]!!.jsonObject["removed"]!!.jsonPrimitive.boolean)
            assertEquals(0, fakeBridge.clipboardShelf.value.size)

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

            // 5. Standard tier blocks Full Control actions AND mutating ec0_mcp_audit actions
            val blockedTouch = rpc(token, "ec0_remote_input", buildJsonObject { put("action", "tap") })
            assertFalse(blockedTouch["ok"]!!.jsonPrimitive.boolean)
            assertTrue(blockedTouch["error"]!!.jsonPrimitive.content.contains("PERMISSION_DENIED"))
            assertTrue(blockedTouch["error"]!!.jsonPrimitive.content.contains("Power User Mode -> AI Agents & MCP"))

            val blockedAuditPolicy = rpc(
                token,
                "ec0_mcp_audit",
                buildJsonObject { put("action", "set_policy"); put("enabled", true) },
            )
            assertFalse(blockedAuditPolicy["ok"]!!.jsonPrimitive.boolean)
            assertTrue(blockedAuditPolicy["error"]!!.jsonPrimitive.content.contains("PERMISSION_DENIED"))

            val auditList = rpc(token, "ec0_mcp_audit", buildJsonObject { put("action", "list"); put("limit", 10) })
            assertTrue(auditList["ok"]!!.jsonPrimitive.boolean)
            assertTrue(auditList["data"]!!.jsonObject["count"]!!.jsonPrimitive.int > 0)

            // 6. Sleep focus mode is supported consistently & toolCount == 39 (full parity with ec0-mcp)
            assertEquals(39, server.status.value.toolCount)
            val sleepResp = rpc(token, "ec0_set_focus_mode", buildJsonObject { put("mode", "sleep") })
            assertTrue(sleepResp["ok"]!!.jsonPrimitive.boolean)
            assertEquals("sleep", fakeBridge.focusMode.value)

            // 7. Unknown parameters are rejected instead of silently ignored (BUG-15)
            val unknownRingKey = rpc(token, "ec0_ring_device", buildJsonObject { put("active", false) })
            assertFalse(unknownRingKey["ok"]!!.jsonPrimitive.boolean)
            assertTrue(unknownRingKey["error"]!!.jsonPrimitive.content.contains("Unknown parameter 'active'"))

            val unknownVfsKey = rpc(token, "ec0_list_remote_files", buildJsonObject { put("path", "/../../etc/passwd") })
            assertFalse(unknownVfsKey["ok"]!!.jsonPrimitive.boolean)
            assertTrue(unknownVfsKey["error"]!!.jsonPrimitive.content.contains("Unknown parameter 'path'"))

            // 8. Upgrade to Full Control unlocks remote input, notification actions & confirmation policy
            server.updatePermissionTier("full_control")
            val okTouch = rpc(token, "ec0_remote_input", buildJsonObject { put("action", "tap") })
            assertTrue(okTouch["ok"]!!.jsonPrimitive.boolean)
            assertEquals("tap", fakeBridge.lastTouchAction.get())

            val okNotifAction = rpc(
                token,
                "ec0_notification_action",
                buildJsonObject { put("notification_id", "notif-1"); put("action", "archive") },
            )
            assertTrue(okNotifAction["ok"]!!.jsonPrimitive.boolean)
            assertEquals("notif-1:1:archive", fakeBridge.lastNotifAction.get())

            // 9. Confirmation gating binds approval_id to exact (action, params) and blocks tamper & replay
            val enableGate = rpc(
                token,
                "ec0_mcp_audit",
                buildJsonObject { put("action", "set_policy"); put("enabled", true) },
            )
            assertTrue(enableGate["ok"]!!.jsonPrimitive.boolean)

            val gatedReq = rpc(token, "ec0_remote_input", buildJsonObject { put("action", "home") })
            assertFalse(gatedReq["ok"]!!.jsonPrimitive.boolean)
            assertTrue(gatedReq["error"]!!.jsonPrimitive.content.contains("APPROVAL_REQUIRED"))
            val approvalId = gatedReq["approvalId"]!!.jsonPrimitive.content

            val approveResp = rpc(
                token,
                "ec0_mcp_audit",
                buildJsonObject { put("action", "approve"); put("approval_id", approvalId) },
            )
            assertTrue(approveResp["ok"]!!.jsonPrimitive.boolean)

            // Tampered params rejected
            val tampered = rpc(
                token,
                "ec0_remote_input",
                buildJsonObject { put("action", "back"); put("approval_id", approvalId) },
            )
            assertFalse(tampered["ok"]!!.jsonPrimitive.boolean)
            assertTrue(tampered["error"]!!.jsonPrimitive.content.contains("APPROVAL_MISMATCH"))

            // Exact approved params succeed once
            val approvedRun = rpc(
                token,
                "ec0_remote_input",
                buildJsonObject { put("action", "home"); put("approval_id", approvalId) },
            )
            assertTrue(approvedRun["ok"]!!.jsonPrimitive.boolean)
            assertEquals("home", fakeBridge.lastTouchAction.get())

            // Replay of consumed approval_id rejected
            val replay = rpc(
                token,
                "ec0_remote_input",
                buildJsonObject { put("action", "home"); put("approval_id", approvalId) },
            )
            assertFalse(replay["ok"]!!.jsonPrimitive.boolean)
            assertTrue(replay["error"]!!.jsonPrimitive.content.contains("APPROVAL_REPLAYED"))

            // Disable policy for offline peer checks
            rpc(token, "ec0_mcp_audit", buildJsonObject { put("action", "set_policy"); put("enabled", false) })

            // 10. Remote-device tools fail cleanly when zero peers are connected (BUG-07)
            fakeBridge.connectedPeers.value = emptyList()
            listOf(
                "ec0_ring_device" to buildJsonObject { put("ring", true) },
                "ec0_handoff_url" to buildJsonObject { put("url", "https://example.com") },
                "ec0_capture_from_phone" to buildJsonObject { put("mode", "photo") },
                "ec0_launch_phone_app" to buildJsonObject { put("package_name", "com.android.settings") },
                "ec0_media_control" to buildJsonObject { put("action", "play_pause") },
                "ec0_remote_input" to buildJsonObject { put("action", "tap") },
                "ec0_connect_device" to buildJsonObject {},
            ).forEach { (action, params) ->
                val resp = rpc(token, action, params)
                assertFalse(resp["ok"]!!.jsonPrimitive.boolean, "Expected $action to fail with 0 connected peers")
            }
        } finally {
            server.close()
            assertFalse(descriptorFile.exists(), "Bridge descriptor file must be removed on close")
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun resolveClipboardSmartKindAppliesNativeClassificationForGenericText() {
        assertEquals("SECRET", resolveClipboardSmartKind(ClipboardContentKind.TEXT, "secret" to true))
        assertEquals("CODE", resolveClipboardSmartKind(ClipboardContentKind.TEXT, "code" to false))
        assertEquals("TEXT", resolveClipboardSmartKind(ClipboardContentKind.TEXT, "text" to false))
        assertEquals("URL", resolveClipboardSmartKind(ClipboardContentKind.URL, "code" to false))
    }
}
