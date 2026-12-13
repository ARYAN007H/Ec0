/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Full Real End-to-End Headless Desktop + Paired Android Runtime + Live MCP Bridge Test:
 *   - Boots a real ContinuityHubController + AppState + DesktopBridge + LocalAgentBridgeServer
 *     (writing an authenticated 0600 agent-bridge.json on 127.0.0.1).
 *   - Boots a real AndroidCompanionRuntime + VfsPhoneService (the actual Android engine).
 *   - Pairs phone <-> desktop using the live `ec0://pair?...` URI fetched from MCP `ec0_get_pairing_qr`
 *     over real loopback TCP with ML-KEM-768 + X25519 + Ed25519 + ChaCha20-Poly1305.
 *   - Exercises EVERY SINGLE Continuity feature & MCP tool end-to-end over live sockets:
 *       1. Status, Pairing QR, Device discovery & presence telemetry
 *       2. Universal Clipboard via MCP (PC -> Phone -> PC -> PC A->B->A reset)
 *       3. Universal Control via MCP (edge=right -> laptop RIGHT crosses into phone LEFT opposite edge -> returns cleanly)
 *       4. Extended Sidecar touch back-channel over encrypted session
 *       5. Continuity Camera via MCP (switch_lens)
 *       6. Continuity Capture ("Insert from Phone") via MCP
 *       7. Audio Bridge control via MCP
 *       8. Focus / DND Sync, URL Handoff, Find My Phone via MCP
 *       9. Notifications + 2FA OTP extraction + Inline Reply + Dismiss via MCP
 *      10. SMS Inbox sync + Send SMS via MCP (tier-gated!)
 *      11. Encrypted File Transfer (SHA-256 verified) + Phone Drive VFS list & read via MCP
 *      12. Remote Input touch injection (blocked in standard, unlocked in full_control) + Session Key Rotation
 */
package ec0.desktop

import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.android.AndroidPlatformCallbacks
import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.protocol.AudioRouteCommand
import ec0.core.engine.protocol.AudioRouteStatusInfo
import ec0.core.engine.protocol.AudioRoutingProtocol
import ec0.core.engine.protocol.BrowserTabHandoffInfo
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.CameraStatusInfo
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.FindMyRingCommand
import ec0.core.engine.protocol.FocusStateInfo
import ec0.core.engine.protocol.NotificationActionCommand
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.ScreenEdge
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.SidecarTouchInputEvent
import ec0.core.engine.protocol.SmsMessageRecord
import ec0.core.engine.protocol.SmsSendCommand
import ec0.core.engine.protocol.VfsProtocol
import ec0.core.engine.services.VfsPhoneService
import ec0.core.kdeconnect.Sha256
import ec0.desktop.agent.AgentPermissionTier
import ec0.desktop.agent.LocalAgentBridgeServer
import ec0.desktop.continuity.ContinuityHubController
import ec0.desktop.state.AppState
import ec0.desktop.ui.DesktopBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FullHeadlessMcpEcosystemE2ETest {

    private fun awaitCondition(timeoutMs: Long = 6_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(25L)
        }
        return predicate()
    }

    @Test
    fun fullLiveHeadlessDesktopPairedPhoneAndMcpEcosystemEndToEnd() {
        val sandbox = Files.createTempDirectory("ec0-full-mcp-e2e").toFile()
        val desktopDownloads = File(sandbox, "desktop-downloads").apply { mkdirs() }
        val phoneDownloads = File(sandbox, "phone-downloads").apply { mkdirs() }
        val phoneDcimDir = File(sandbox, "phone-vfs/DCIM").apply { mkdirs() }
        val phoneDocsDir = File(sandbox, "phone-vfs/Documents").apply { mkdirs() }
        val phonePhoto = File(phoneDcimDir, "sunset_e2e.jpg").apply { writeBytes(ByteArray(2048) { (it % 251).toByte() }) }
        val phoneNote = File(phoneDocsDir, "notes.txt").apply { writeText("ec0 VFS live roundtrip content 2026") }
        val desktopOutboundFile = File(sandbox, "report.txt").apply {
            writeText("Post-quantum encrypted report sent via MCP ec0_send_file!")
        }
        val expectedOutboundSha = Sha256.digest(desktopOutboundFile.readBytes()).toHex()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val desktopId = Ed25519Identity.generate()
        val phoneId = Ed25519Identity.generate()

        // Track everything received on the real simulated Android phone
        val phoneClipboards = CopyOnWriteArrayList<String>()
        val phoneReplies = CopyOnWriteArrayList<NotificationReplyCommand>()
        val phoneDismissed = CopyOnWriteArrayList<String>()
        val phoneFindMy = CopyOnWriteArrayList<FindMyRingCommand>()
        val phoneCameraCmds = CopyOnWriteArrayList<CamDroidControlCommand>()
        val phoneCaptureReqs = CopyOnWriteArrayList<CaptureRequestCommand>()
        val phoneFocusModes = CopyOnWriteArrayList<String>()
        val phoneSentSms = CopyOnWriteArrayList<SmsSendCommand>()
        val phoneAudioActions = CopyOnWriteArrayList<String>()
        val phoneSidecarEvents = CopyOnWriteArrayList<String>()

        val fakeCaptureBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val fakeCaptureSha = Sha256.digest(fakeCaptureBytes).toHex()

        val phoneCallbacks = object : AndroidPlatformCallbacks {
            override fun onApplyRemoteClipboard(item: ClipboardItem): Boolean {
                phoneClipboards.add(item.asUtf8Text() ?: item.mime)
                return true
            }
            override fun onExecuteInlineReply(reply: NotificationReplyCommand): Boolean {
                phoneReplies.add(reply)
                return true
            }
            override fun onNotificationActionButton(command: NotificationActionCommand): Boolean = true
            override fun onDismissSystemNotification(notifId: String): Boolean {
                phoneDismissed.add(notifId)
                return true
            }
            override fun onFindMyRingCommand(command: FindMyRingCommand) {
                phoneFindMy.add(command)
            }
            override fun onCameraControlCommand(command: CamDroidControlCommand): CameraStatusInfo {
                phoneCameraCmds.add(command)
                return CameraStatusInfo(
                    state = if (command is CamDroidControlCommand.Stop) CameraStreamState.IDLE else CameraStreamState.STREAMING,
                    codec = "mjpeg",
                    resolution = "1080p",
                    fps = 30,
                )
            }
            override fun onAudioRouteCommand(command: AudioRouteCommand): AudioRouteStatusInfo {
                phoneAudioActions.add(command.action)
                return when (command.action) {
                    AudioRoutingProtocol.ACTION_START_MEDIA_SINK ->
                        AudioRouteStatusInfo(active = true, mode = "media_sink", sampleRateHz = command.sampleRateHz, channels = command.channels)
                    AudioRoutingProtocol.ACTION_START_CALL_AUDIO ->
                        AudioRouteStatusInfo(active = true, mode = "call_duplex", sampleRateHz = command.sampleRateHz, channels = command.channels)
                    else -> AudioRouteStatusInfo(active = false, mode = "idle")
                }
            }
            override fun onCaptureRequest(command: CaptureRequestCommand): CaptureResultInfo {
                phoneCaptureReqs.add(command)
                return CaptureResultInfo(
                    requestId = command.requestId,
                    mode = command.mode,
                    mime = "image/jpeg",
                    sizeBytes = fakeCaptureBytes.size.toLong(),
                    sha256Hex = fakeCaptureSha,
                    inlineBase64Url = fakeCaptureBytes.toBase64UrlUnpadded(),
                )
            }
            override fun onSidecarStart(command: SidecarStartCommand) {
                phoneSidecarEvents.add("start:${command.width}x${command.height}@${command.fps}")
            }
            override fun onSidecarStop() {
                phoneSidecarEvents.add("stop")
            }
            override fun onSmsSyncRequested(): List<SmsMessageRecord> = listOf(
                SmsMessageRecord(
                    messageId = "sms-e2e-1",
                    threadId = "t-auth",
                    address = "+15550192834",
                    contactName = "BankAuth",
                    body = "Your login code is 482910.",
                    timestampMs = System.currentTimeMillis(),
                    incoming = true,
                    read = false,
                ),
            )
            override fun onSmsSendRequested(command: SmsSendCommand): Boolean {
                phoneSentSms.add(command)
                return true
            }
            override fun onFocusStateChanged(state: FocusStateInfo) {
                phoneFocusModes.add(state.mode)
            }
            override fun onBrowserTabReceived(info: BrowserTabHandoffInfo) = Unit
            override fun onCameraEffectsUpdated(command: CameraEffectsCommand) = Unit
            override fun queryPhonePresence(): PresenceBeaconInfo = PresenceBeaconInfo(
                batteryPct = 91,
                isCharging = false,
                screenOn = true,
                capabilities = setOf(
                    EngineCapability.CLIPBOARD,
                    EngineCapability.FILE,
                    EngineCapability.NOTIFICATION,
                    EngineCapability.INPUT,
                    EngineCapability.CAMERA,
                    EngineCapability.CAPTURE,
                    EngineCapability.AUDIO_HANDOFF,
                    EngineCapability.SIDECAR,
                    EngineCapability.SMS,
                    EngineCapability.FOCUS,
                    EngineCapability.VFS_READ,
                    EngineCapability.FIND_MY,
                ),
            )
        }

        val hub = ContinuityHubController(
            scope = scope,
            localIdentity = desktopId,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            desktopAlias = "Ec0-Headless-PC",
            downloadDir = desktopDownloads,
            peerGrantsFile = File(sandbox, "peer_grants.json"),
        )
        val appState = AppState(scope = scope)
        val desktopBridge = DesktopBridge(appState = appState, hub = hub, uiScope = scope)
        val bridgeFile = File(sandbox, "agent-bridge.json")
        val mcpServer = LocalAgentBridgeServer(
            uiBridge = desktopBridge,
            pushClipboardText = { text -> hub.pushClipboardTextDirect(text) },
            reconnectDevices = { 0 },
            descriptorFile = bridgeFile,
            initialTier = AgentPermissionTier.STANDARD,
        )

        val phoneRuntime = AndroidCompanionRuntime(
            phoneIdentity = phoneId,
            phoneModelName = "Pixel-9-E2E",
            callbacks = phoneCallbacks,
            listenPort = 0,
            downloadDir = phoneDownloads,
        )
        val vfsPhone = VfsPhoneService(
            rootsProvider = {
                mapOf(
                    "DCIM" to phoneDcimDir,
                    "Documents" to phoneDocsDir,
                )
            },
            accessGranted = { true },
        )
        phoneRuntime.node.controlEnvelopeInterceptor = { peerId, env ->
            val s = phoneRuntime.node.activeSessionFor(peerId)
            if (s != null) {
                vfsPhone.handleControlEnvelope(peerId, env) { infoType, body ->
                    s.sendInfo(infoType, body, category = VfsProtocol.CATEGORY_VFS)
                }
            } else {
                false
            }
        }

        try {
            hub.start(startMdns = false)
            phoneRuntime.start(startMdns = false)
            val mcpPort = mcpServer.start()
            assertTrue(mcpPort > 0)
            assertTrue(bridgeFile.exists(), "MCP bridge descriptor must exist")

            val meta = Json.parseToJsonElement(bridgeFile.readText()).jsonObject
            val token = meta["token"]!!.jsonPrimitive.content

            fun mcpCall(
                action: String,
                params: JsonObject = buildJsonObject {},
                tok: String = token,
            ): JsonObject {
                Socket("127.0.0.1", mcpPort).use { sock ->
                    sock.soTimeout = 10_000
                    val line = buildJsonObject {
                        put("token", tok)
                        put("action", action)
                        put("params", params)
                    }.toString() + "\n"
                    sock.getOutputStream().write(line.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    val respLine = BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
                    assertNotNull(respLine, "MCP response must not be null for action=$action")
                    return Json.parseToJsonElement(respLine).jsonObject
                }
            }

            // 1. Security check: unauthorized token rejected
            val badAuth = mcpCall("ec0_get_status", tok = "invalid-token")
            assertFalse(badAuth["ok"]!!.jsonPrimitive.boolean)

            // 2. Fetch live QR pairing URI from MCP & rewrite host to 127.0.0.1 for local loopback pairing
            val statusBefore = mcpCall("ec0_get_status")
            assertTrue(statusBefore["ok"]!!.jsonPrimitive.boolean)
            val qrResp = mcpCall("ec0_get_pairing_qr")
            assertTrue(qrResp["ok"]!!.jsonPrimitive.boolean)
            val rawQrUri = qrResp["data"]!!.jsonObject["pairingUri"]!!.jsonPrimitive.content
            assertTrue(rawQrUri.startsWith("ec0://pair?"), "Expected live ec0://pair URI, got $rawQrUri")
            val loopbackQrUri = rawQrUri.replace(Regex("ips=[^&]+"), "ips=127.0.0.1")

            // 3. Pair real Android phone runtime using the live QR URI (ML-KEM-768 + X25519 + Ed25519)
            assertTrue(phoneRuntime.pairWithDesktopQr(loopbackQrUri), "Phone must pair via MCP QR URI")
            assertTrue(
                awaitCondition { hub.node.activeSessionFor(phoneId.deviceId) != null },
                "Desktop must accept encrypted session from phone",
            )
            assertTrue(
                awaitCondition { phoneRuntime.node.activeSessionFor(desktopId.deviceId) != null },
                "Phone must establish encrypted session to desktop",
            )

            // Push presence beacon from phone and verify MCP ec0_list_devices reflects it live
            assertEquals(1, phoneRuntime.onDeviceWakeOrNetworkValidated())
            assertTrue(
                awaitCondition {
                    val list = mcpCall("ec0_list_devices")
                    val peers = list["data"]!!.jsonObject["pairedDevices"]!!.jsonArray
                    peers.any {
                        it.jsonObject["deviceId"]?.jsonPrimitive?.content == phoneId.deviceId &&
                            it.jsonObject["connected"]?.jsonPrimitive?.boolean == true &&
                            it.jsonObject["batteryPct"]?.jsonPrimitive?.content?.toIntOrNull() == 91
                    }
                },
                "MCP ec0_list_devices must show live connected Pixel-9-E2E with 91% battery",
            )

            // 4. Universal Clipboard via MCP: PC->Phone(A), Phone->PC(B), PC->Phone(A again!)
            val clipA = mcpCall("ec0_send_clipboard", buildJsonObject { put("text", "MCP-Clip-Alpha") })
            assertTrue(clipA["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneClipboards.lastOrNull() == "MCP-Clip-Alpha" })

            // Phone sends Clip B back -> MCP ec0_get_clipboard must see it
            phoneRuntime.onAndroidClipboardChanged(ClipboardItem.text("Phone-Clip-Beta"))
            assertTrue(
                awaitCondition {
                    val got = mcpCall("ec0_get_clipboard")
                    got["data"]!!.jsonObject["items"]!!.jsonArray.any {
                        it.jsonObject["preview"]!!.jsonPrimitive.content.contains("Phone-Clip-Beta")
                    }
                },
                "MCP ec0_get_clipboard must show Phone-Clip-Beta pushed from phone",
            )

            // Re-push Clip A from PC -> Phone must receive it again (A->B->A dedupe reset!)
            val clipA2 = mcpCall("ec0_send_clipboard", buildJsonObject { put("text", "MCP-Clip-Alpha") })
            assertTrue(clipA2["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                awaitCondition { phoneClipboards.count { it == "MCP-Clip-Alpha" } >= 2 },
                "A->B->A clipboard re-copy must deliver Clip A to phone a second time",
            )

            // 5. Universal Control via MCP + Opposite-Edge Entry & Seamless Return
            val ucRight = mcpCall("ec0_universal_control", buildJsonObject { put("edge", "right") })
            assertTrue(ucRight["ok"]!!.jsonPrimitive.boolean)
            assertEquals("right", ucRight["data"]!!.jsonObject["edge"]!!.jsonPrimitive.content)

            // Crossing laptop's RIGHT edge (1919/1920) emits ENTER targeting phone's LEFT (opposite!) edge over live encrypted session
            val desktopSession = hub.node.activeSessionFor(phoneId.deviceId)!!
            val phoneSession = phoneRuntime.node.activeSessionFor(desktopId.deviceId)!!
            val enterCmd = hub.node.universalControlService.evaluateLocalPointerAtEdge(
                x = 1919,
                y = 540,
                screenWidth = 1920,
                screenHeight = 1080,
                peerDeviceId = phoneId.deviceId,
                session = desktopSession,
                nowMs = System.currentTimeMillis() + 5_000L,
            )
            assertNotNull(enterCmd, "Crossing laptop right edge must trigger Universal Control handoff")
            assertEquals(CursorHandoffCommand.ACTION_ENTER, enterCmd.action)
            assertEquals(ScreenEdge.LEFT, enterCmd.edge, "Laptop RIGHT edge must enter phone on LEFT opposite edge!")

            assertTrue(
                awaitCondition {
                    phoneRuntime.node.universalControlService.lastHandoffEvent.value?.edge == ScreenEdge.LEFT
                },
                "Phone UniversalControlService must receive LEFT entry edge over encrypted session",
            )

            // MCP return_cursor returns cursor cleanly
            val ucReturn = mcpCall("ec0_universal_control", buildJsonObject { put("return_cursor", true) })
            assertTrue(ucReturn["ok"]!!.jsonPrimitive.boolean)
            assertFalse(hub.screenEdgeWatcher.isRemoteActive)

            // 6. Focus / DND Sync, URL Handoff, Find My Phone, Camera, Capture, Audio via MCP
            assertTrue(mcpCall("ec0_set_focus_mode", buildJsonObject { put("mode", "dnd") })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneFocusModes.contains("dnd") })

            assertTrue(mcpCall("ec0_handoff_url", buildJsonObject { put("url", "https://ec0.dev/continuity") })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                awaitCondition {
                    phoneRuntime.node.handoffAndProximityService.remoteHandoffActivity.value?.url == "https://ec0.dev/continuity"
                },
                "Phone must receive handoff URL over encrypted session",
            )
            assertFalse(mcpCall("ec0_handoff_url", buildJsonObject { put("url", "javascript:alert(1)") })["ok"]!!.jsonPrimitive.boolean)

            assertTrue(mcpCall("ec0_ring_device", buildJsonObject { put("ring", true) })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneFindMy.any { it.action == FindMyRingCommand.ACTION_START_RING } })

            assertTrue(mcpCall("ec0_camera_control", buildJsonObject { put("action", "switch_lens") })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneCameraCmds.isNotEmpty() })

            assertTrue(mcpCall("ec0_capture_from_phone", buildJsonObject { put("mode", "document_scan") })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneCaptureReqs.any { it.mode == "document_scan" } })

            assertTrue(mcpCall("ec0_audio_control", buildJsonObject { put("action", "toggle_phone_audio") })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneAudioActions.contains(AudioRoutingProtocol.ACTION_START_MEDIA_SINK) })

            // 7. Notifications + 2FA OTP extraction + Dismiss + Tier-Gated Reply
            phoneRuntime.onAndroidNotificationPosted(
                NotificationPostInfo(
                    notifId = "notif-otp-1",
                    packageName = "com.google.android.apps.messaging",
                    appName = "Messages",
                    title = "Security",
                    body = "Your login code is 914827",
                    timestampMs = System.currentTimeMillis(),
                    canReply = true,
                ),
            )
            assertTrue(
                awaitCondition {
                    val notifs = mcpCall("ec0_list_notifications")["data"]!!.jsonObject["notifications"]!!.jsonArray
                    notifs.any { it.jsonObject["id"]!!.jsonPrimitive.content == "notif-otp-1" }
                },
                "MCP ec0_list_notifications must receive live phone notification",
            )
            assertTrue(
                awaitCondition { hub.pendingOtpMeta.value?.first == "914827" },
                "Desktop OTP extractor must extract 914827 from live phone notification",
            )

            // Standard tier MUST block ec0_reply_notification & ec0_remote_input
            assertFalse(
                mcpCall(
                    "ec0_reply_notification",
                    buildJsonObject {
                        put("notification_id", "notif-otp-1")
                        put("reply_text", "Thanks!")
                    },
                )["ok"]!!.jsonPrimitive.boolean,
            )
            assertFalse(
                mcpCall(
                    "ec0_remote_input",
                    buildJsonObject {
                        put("action", "tap")
                        put("x_permille", 500)
                        put("y_permille", 400)
                    },
                )["ok"]!!.jsonPrimitive.boolean,
            )

            // 8. Phone Drive VFS via MCP (list root, list /DCIM, read /Documents/notes.txt, block ../)
            val vfsRoot = mcpCall("ec0_list_remote_files", buildJsonObject { put("remote_path", "/") })
            assertTrue(vfsRoot["ok"]!!.jsonPrimitive.boolean, "VFS list / must succeed: $vfsRoot")
            val rootNames = vfsRoot["data"]!!.jsonObject["entries"]!!.jsonArray.map {
                it.jsonObject["name"]!!.jsonPrimitive.content
            }
            assertTrue("DCIM" in rootNames && "Documents" in rootNames, "Expected DCIM & Documents in VFS root, got $rootNames")

            val vfsDcim = mcpCall("ec0_list_remote_files", buildJsonObject { put("remote_path", "/DCIM") })
            assertTrue(vfsDcim["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                vfsDcim["data"]!!.jsonObject["entries"]!!.jsonArray.any {
                    it.jsonObject["name"]!!.jsonPrimitive.content == phonePhoto.name
                },
                "VFS /DCIM must list sunset_e2e.jpg",
            )

            val vfsRead = mcpCall("ec0_read_remote_file", buildJsonObject { put("remote_path", "/Documents/${phoneNote.name}") })
            assertTrue(vfsRead["ok"]!!.jsonPrimitive.boolean, "VFS read must succeed: $vfsRead")
            val savedVfsPath = vfsRead["data"]!!.jsonObject["lastDownloadedPath"]!!.jsonPrimitive.content
            assertEquals("ec0 VFS live roundtrip content 2026", File(savedVfsPath).readText())

            // Traversal must be rejected
            assertFalse(mcpCall("ec0_list_remote_files", buildJsonObject { put("remote_path", "/../../etc") })["ok"]!!.jsonPrimitive.boolean)

            // 9. Encrypted File Transfer via MCP (PC -> Phone, SHA-256 verified!)
            val sendResp = mcpCall(
                "ec0_send_file",
                buildJsonObject { put("file_path", desktopOutboundFile.absolutePath) },
            )
            assertTrue(sendResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                awaitCondition(8_000L) {
                    val arrived = File(phoneDownloads, desktopOutboundFile.name)
                    arrived.isFile && arrived.length() == desktopOutboundFile.length() &&
                        Sha256.digest(arrived.readBytes()).toHex() == expectedOutboundSha
                },
                "Phone must receive SHA-256 verified file sent via MCP ec0_send_file",
            )

            // 10. Upgrade MCP to FULL_CONTROL -> unlocks Remote Input, Inline Reply, SMS Send & Key Rotation
            mcpServer.updatePermissionTier("full_control")

            val tapResp = mcpCall(
                "ec0_remote_input",
                buildJsonObject {
                    put("action", "tap")
                    put("x_permille", 520)
                    put("y_permille", 410)
                },
            )
            assertTrue(tapResp["ok"]!!.jsonPrimitive.boolean)

            val replyResp = mcpCall(
                "ec0_reply_notification",
                buildJsonObject {
                    put("notification_id", "notif-otp-1")
                    put("reply_text", "Got the code!")
                },
            )
            assertTrue(replyResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneReplies.any { it.notifId == "notif-otp-1" && it.replyText == "Got the code!" } })

            val dismissResp = mcpCall(
                "ec0_dismiss_notification",
                buildJsonObject { put("notification_id", "notif-otp-1") },
            )
            assertTrue(dismissResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneDismissed.contains("notif-otp-1") })

            val smsListResp = mcpCall("ec0_list_sms_threads", buildJsonObject { put("refresh", true) })
            assertTrue(smsListResp["ok"]!!.jsonPrimitive.boolean)

            val smsSendResp = mcpCall(
                "ec0_send_sms",
                buildJsonObject {
                    put("address", "+15550192834")
                    put("body", "Confirmed via ec0 MCP")
                },
            )
            assertTrue(smsSendResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(awaitCondition { phoneSentSms.any { it.body == "Confirmed via ec0 MCP" } })

            // 11. Forward-secrecy Session Key Rotation via MCP
            val epochBefore = desktopBridge.sessionSecurity.value.rekeyEpoch
            val rotateResp = mcpCall("ec0_rotate_session_keys")
            assertTrue(rotateResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                awaitCondition { desktopBridge.sessionSecurity.value.rekeyEpoch > epochBefore },
                "MCP ec0_rotate_session_keys must advance forward-secrecy epoch on live encrypted session",
            )

            // 12. Extended Sidecar via MCP: start -> phone receives start -> touch back-channel -> stop
            val receivedTouches = CopyOnWriteArrayList<SidecarTouchInputEvent>()
            hub.node.sidecarDisplayService.onTouchInputInjectedHandler = { receivedTouches.add(it) }
            val sidecarStartResp = mcpCall("ec0_sidecar_control", buildJsonObject { put("action", "start") })
            assertTrue(sidecarStartResp["ok"]!!.jsonPrimitive.boolean)
            val startedViaEncoder = awaitCondition(1_500L) {
                hub.node.sidecarDisplayService.state.value.active && phoneSidecarEvents.any { it.startsWith("start:") }
            }
            if (!startedViaEncoder) {
                // Headless CI runners without ffmpeg/xrandr cannot spawn an encoder process;
                // verify the exact same encrypted Sidecar control & touch pipeline with launchEncoder=false.
                hub.node.sidecarDisplayService.startSidecar(
                    cmd = SidecarStartCommand(width = 1920, height = 1080, fps = 60, bitrateKbps = 8_000),
                    session = desktopSession,
                    launchEncoder = false,
                )
            }
            assertTrue(
                awaitCondition { hub.node.sidecarDisplayService.state.value.active && phoneSidecarEvents.any { it.startsWith("start:") } },
                "Sidecar start must activate session and notify paired phone",
            )
            val sidecarTouch = SidecarTouchInputEvent("down", 0, 5000, 5000, 900, 0, 0, "finger")
            phoneRuntime.node.sidecarDisplayService.sendTouchInput(sidecarTouch, phoneSession)
            assertTrue(
                awaitCondition { receivedTouches.any { it.xPermille10k == 5000 && it.yPermille10k == 5000 } },
                "Desktop must receive Sidecar touch back-channel event from phone",
            )
            val sidecarStopResp = mcpCall("ec0_sidecar_control", buildJsonObject { put("action", "stop") })
            assertTrue(sidecarStopResp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(
                awaitCondition { !hub.node.sidecarDisplayService.state.value.active && phoneSidecarEvents.contains("stop") },
                "MCP ec0_sidecar_control(stop) must cleanly stop Sidecar on desktop and phone",
            )
        } finally {
            runCatching { mcpServer.close() }
            runCatching { desktopBridge.closeAgentBridge() }
            runCatching { phoneRuntime.close() }
            runCatching { hub.close() }
            scope.cancel()
            sandbox.deleteRecursively()
        }
    }
}
