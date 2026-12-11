/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Apple-grade Multi-Device Continuity E2E Verification Lab:
 * Exercises 1 real Desktop Ec0EngineNode + 2 real AndroidCompanionRuntime phones
 * (Phone A + Phone B) over real loopback TCP sockets with real Hybrid Post-Quantum
 * (ML-KEM-768 + X25519 + ChaCha20-Poly1305) encryption, real persistent pin stores,
 * real VFS + WebDAV HTTP server, real CamDroid camera stream + Studio Effects IDR
 * resync + real ffmpeg filter verification, real Embedded Zero-ADB Mirror H.264->JPEG
 * decode, and two-way unpair isolation.
 */
package ec0.core.engine

import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.android.AndroidPlatformCallbacks
import ec0.core.engine.crypto.EncryptedIdentityStore
import ec0.core.engine.crypto.PersistentPinStore
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.FindMyRingCommand
import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaSessionInfo
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.VfsEntryDto
import ec0.core.engine.protocol.VfsProtocol
import ec0.core.engine.services.CamDroidFrameSource
import ec0.core.engine.services.CamDroidReceiverState
import ec0.core.engine.services.CamDroidSinkHandle
import ec0.core.engine.services.CamDroidSinkLauncher
import ec0.core.engine.services.CamDroidStreamReceiver
import ec0.core.engine.services.CamDroidStreamServer
import ec0.core.engine.services.CameraStudioEffectsController
import ec0.core.engine.services.EmbeddedMirrorFrameReceiver
import ec0.core.engine.services.InputEventSink
import ec0.core.engine.services.VfsDesktopService
import ec0.core.engine.services.VfsLoopbackWebDavServer
import ec0.core.engine.services.VfsMountDataSource
import ec0.core.engine.services.VfsPhoneService
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AppleEcosystemE2EVerificationTest {

    private fun awaitCondition(timeoutMs: Long = 8_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(25L)
        }
        return predicate()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun fullMultiDeviceContinuityEcosystemEndToEnd() {
        val root = Files.createTempDirectory("ec0-apple-e2e-lab").toFile()
        try {
            val desktopDir = File(root, "desktop").apply { mkdirs() }
            val desktopDownloads = File(root, "desktop-dl").apply { mkdirs() }
            val phoneADir = File(root, "phone-a").apply { mkdirs() }
            val phoneADownloads = File(root, "phone-a-dl").apply { mkdirs() }
            val phoneAVfsRoot = File(root, "phone-a-storage").apply { mkdirs() }
            val phoneBDir = File(root, "phone-b").apply { mkdirs() }
            val phoneBDownloads = File(root, "phone-b-dl").apply { mkdirs() }

            val samplePhotoBytes = ByteArray(16_384) { ((it * 31) and 0xFF).toByte() }
            File(phoneAVfsRoot, "vacation.jpg").writeBytes(samplePhotoBytes)

            val desktopIdentity = EncryptedIdentityStore(desktopDir).loadOrCreateIdentity()
            val desktopPinStore = PersistentPinStore(File(desktopDir, "pinned_peers.json"))
            val desktopClips = CopyOnWriteArrayList<String>()
            val desktopKeys = CopyOnWriteArrayList<InputKeyEvent>()
            val desktopPointers = CopyOnWriteArrayList<InputPointerEvent>()

            val desktop = Ec0EngineNode(
                localIdentity = desktopIdentity,
                displayName = "Arch-Hyprland-Workstation",
                pinStore = desktopPinStore,
                downloadDir = desktopDownloads,
                listenPort = 0,
                onRemoteClipboardApplied = { item -> desktopClips.add(item.asUtf8Text()) },
                inputEventSink = object : InputEventSink {
                    override fun onKeyEvent(event: InputKeyEvent) {
                        desktopKeys.add(event)
                    }
                    override fun onPointerEvent(event: InputPointerEvent) {
                        desktopPointers.add(event)
                    }
                },
            )

            val phoneAClips = CopyOnWriteArrayList<String>()
            val phoneBClips = CopyOnWriteArrayList<String>()
            val phoneARingActions = CopyOnWriteArrayList<String>()
            val phoneAReplies = CopyOnWriteArrayList<NotificationReplyCommand>()
            val phoneAMediaCmds = CopyOnWriteArrayList<MediaControlCommand>()
            val phoneATouches = CopyOnWriteArrayList<PhoneTouchCommand>()

            val phoneA = AndroidCompanionRuntime.createWithPersistentStores(
                storeDir = phoneADir,
                phoneModelName = "OPPO-CPH2733",
                downloadDir = phoneADownloads,
                listenPort = 0,
                callbacks = object : AndroidPlatformCallbacks {
                    override fun onApplyRemoteClipboard(item: ClipboardItem): Boolean {
                        phoneAClips.add(item.asUtf8Text())
                        return true
                    }
                    override fun onExecuteInlineReply(reply: NotificationReplyCommand): Boolean {
                        phoneAReplies.add(reply)
                        return true
                    }
                    override fun onMediaControlCommand(command: MediaControlCommand): MediaSessionInfo? {
                        phoneAMediaCmds.add(command)
                        return null
                    }
                    override fun onPhoneTouch(command: PhoneTouchCommand): Boolean {
                        phoneATouches.add(command)
                        return true
                    }
                    override fun onFindMyRingCommand(command: FindMyRingCommand) {
                        phoneARingActions.add(command.action)
                    }
                    override fun onCaptureRequest(command: CaptureRequestCommand): CaptureResultInfo {
                        val fakeJpeg = byteArrayOf(
                            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
                            0x42, 0x43, 0xFF.toByte(), 0xD9.toByte(),
                        )
                        return CaptureResultInfo(
                            requestId = command.requestId,
                            mode = command.mode,
                            mime = "image/jpeg",
                            sizeBytes = fakeJpeg.size.toLong(),
                            sha256Hex = sha256Hex(fakeJpeg),
                            inlineBase64Url = fakeJpeg.toBase64UrlUnpadded(),
                        )
                    }
                },
            )

            val phoneB = AndroidCompanionRuntime.createWithPersistentStores(
                storeDir = phoneBDir,
                phoneModelName = "Samsung-SM-A035F",
                downloadDir = phoneBDownloads,
                listenPort = 0,
                callbacks = object : AndroidPlatformCallbacks {
                    override fun onApplyRemoteClipboard(item: ClipboardItem): Boolean {
                        phoneBClips.add(item.asUtf8Text())
                        return true
                    }
                },
            )

            // Attach Phone A VFS responder + Desktop VFS client
            val vfsPhoneA = VfsPhoneService(
                rootsProvider = { mapOf("Pictures" to phoneAVfsRoot) },
            )
            phoneA.node.controlEnvelopeInterceptor = { peerId: String, env: Ec0Envelope ->
                val sess = phoneA.node.activeSessionFor(peerId)
                if (sess != null) {
                    vfsPhoneA.handleControlEnvelope(
                        peerDeviceId = peerId,
                        envelope = env,
                        sendInfo = { infoType, body ->
                            sess.sendInfo(infoType, body, category = VfsProtocol.CATEGORY_VFS)
                        },
                    )
                } else {
                    false
                }
            }

            val vfsDesktop = VfsDesktopService(destinationDir = desktopDownloads.toPath())
            desktop.controlEnvelopeInterceptor = { _: String, env: Ec0Envelope ->
                vfsDesktop.handleControlEnvelope(env)
            }

            try {
                desktop.startServer(startMdns = false)
                phoneA.start(startMdns = false)
                phoneB.start(startMdns = false)

                // =========================================================================
                // 1. MULTI-DEVICE PAIRING + NONCE ROTATION + POST-QUANTUM VERIFICATION (L1/L2/L3)
                // =========================================================================
                val qr1 = desktop.generatePairingQr(ips = listOf("127.0.0.1"))
                assertTrue(phoneA.pairWithDesktopQr(qr1.toUri()), "Phone A QR pairing must succeed")

                assertTrue(
                    awaitCondition { desktop.activeSessionFor(phoneA.node.localIdentity.deviceId) != null },
                    "Phone A must connect to Desktop via QR #1",
                )
                val sessAOnDesktop = desktop.activeSessionFor(phoneA.node.localIdentity.deviceId)!!
                assertTrue(sessAOnDesktop.isPostQuantum, "Session A must negotiate Hybrid ML-KEM-768 + X25519")

                // Rotate QR immediately for Phone B (distinct single-use nonce!)
                val qr2 = desktop.generatePairingQr(ips = listOf("127.0.0.1"))
                assertNotEquals(qr1.nonce, qr2.nonce, "Fresh QR for Phone B must have a distinct nonce")
                assertTrue(phoneB.pairWithDesktopQr(qr2.toUri()), "Phone B QR pairing must succeed")

                assertTrue(
                    awaitCondition { desktop.activeSessionFor(phoneB.node.localIdentity.deviceId) != null },
                    "Phone B must connect simultaneously WITHOUT unpairing Phone A",
                )
                val sessBOnDesktop = desktop.activeSessionFor(phoneB.node.localIdentity.deviceId)!!
                assertTrue(sessBOnDesktop.isPostQuantum, "Session B must negotiate Hybrid ML-KEM-768 + X25519")

                // Both phones must be simultaneously pinned and persisted in pinned_peers.json
                assertEquals(2, desktop.pinnedPeers.value.size, "Desktop must retain BOTH paired phones")
                val reloadedPinStore = PersistentPinStore(File(desktopDir, "pinned_peers.json"))
                assertEquals(2, reloadedPinStore.all().size, "pinned_peers.json must persist BOTH phones across restart")

                // Verify persisted JSON uses snake_case `device_id` (boot receiver schema contract)
                val rawPinsJson = File(desktopDir, "pinned_peers.json").readText()
                assertTrue(rawPinsJson.contains("\"device_id\""), "pinned_peers.json must contain device_id")

                // =========================================================================
                // 2. UNIVERSAL CLIPBOARD (BIDIRECTIONAL MULTI-DEVICE)
                // =========================================================================
                desktop.sendOrQueueClipboard(phoneA.node.localIdentity.deviceId, ClipboardItem.text("hello-phone-A"))
                desktop.sendOrQueueClipboard(phoneB.node.localIdentity.deviceId, ClipboardItem.text("hello-phone-B"))
                assertTrue(awaitCondition { "hello-phone-A" in phoneAClips }, "Phone A must receive desktop clipboard")
                assertTrue(awaitCondition { "hello-phone-B" in phoneBClips }, "Phone B must receive desktop clipboard")

                phoneA.node.sendOrQueueClipboard(desktopIdentity.deviceId, ClipboardItem.text("from-oppo-clipboard"))
                assertTrue(awaitCondition { "from-oppo-clipboard" in desktopClips }, "Desktop must receive Phone A clipboard")

                // =========================================================================
                // 3. ENCRYPTED FILE TRANSFER (MULTI-CHUNK + SHA-256 VERIFIED)
                // =========================================================================
                val payloadToPhone = ByteArray(128 * 1024) { ((it * 17 + 9) and 0xFF).toByte() }
                val fileToSend = File(root, "design-deck.bin").apply { writeBytes(payloadToPhone) }
                desktop.sendFileOrDirectory(phoneA.node.localIdentity.deviceId, fileToSend)
                assertTrue(
                    awaitCondition(10_000L) {
                        val f = File(phoneADownloads, "design-deck.bin")
                        f.exists() && f.length() == payloadToPhone.size.toLong()
                    },
                    "Phone A must receive encrypted multi-chunk file",
                )
                assertEquals(
                    sha256Hex(payloadToPhone),
                    sha256Hex(File(phoneADownloads, "design-deck.bin").readBytes()),
                    "Encrypted transfer SHA-256 must match byte-for-byte",
                )

                // =========================================================================
                // 4. VFS BROWSE + DOWNLOAD + AUTHENTICATED WEBDAV PHONE DRIVE (V2)
                // =========================================================================
                val dataSource = object : VfsMountDataSource {
                    override fun listDirectory(path: String): List<VfsEntryDto> {
                        val norm = if (path.isBlank()) "/" else path
                        val reply = vfsDesktop.browseAndAwait(
                            sender = { cmdType, body ->
                                sessAOnDesktop.sendCmd(cmdType, body, category = VfsProtocol.CATEGORY_VFS)
                            },
                            path = norm,
                            timeoutMs = 5_000L,
                        )
                        return reply?.entries.orEmpty()
                    }
                    override fun readFileBytes(path: String): ByteArray? {
                        return vfsDesktop.downloadAndAwait(
                            sender = { cmdType, body ->
                                sessAOnDesktop.sendCmd(cmdType, body, category = VfsProtocol.CATEGORY_VFS)
                            },
                            path = path,
                            timeoutMs = 5_000L,
                        )
                    }
                }
                val webDav = VfsLoopbackWebDavServer(dataSource = dataSource)
                try {
                    webDav.start()
                    val authHeader = "Basic " + Base64.getEncoder().encodeToString("ec0:${webDav.authToken}".toByteArray())

                    // Unauthenticated request must return 401
                    val unauthConn = (URL("http://127.0.0.1:${webDav.boundPort}/").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                    }
                    assertEquals(401, unauthConn.responseCode, "WebDAV must reject unauthenticated requests")
                    unauthConn.disconnect()

                    // Authenticated OPTIONS must succeed
                    val optConn = (URL("http://127.0.0.1:${webDav.boundPort}/").openConnection() as HttpURLConnection).apply {
                        requestMethod = "OPTIONS"
                        setRequestProperty("Authorization", authHeader)
                    }
                    assertEquals(200, optConn.responseCode, "Authenticated WebDAV OPTIONS must succeed")
                    optConn.disconnect()

                    val rootEntries = dataSource.listDirectory("/")
                    assertTrue(rootEntries.any { it.name == "Pictures" }, "VFS root must expose Pictures: $rootEntries")
                    val subEntries = dataSource.listDirectory("/Pictures")
                    assertTrue(subEntries.any { it.name == "vacation.jpg" }, "VFS browse must list vacation.jpg: $subEntries")

                    // Authenticated HTTP GET of phone file via WebDAV must return exact bytes
                    val getConn = (URL("http://127.0.0.1:${webDav.boundPort}/Pictures/vacation.jpg").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("Authorization", authHeader)
                    }
                    assertEquals(200, getConn.responseCode, "WebDAV GET must return 200")
                    val webDavBytes = getConn.inputStream.readBytes()
                    getConn.disconnect()
                    assertEquals(sha256Hex(samplePhotoBytes), sha256Hex(webDavBytes), "WebDAV file content must match phone file")
                } finally {
                    webDav.close()
                }

                // =========================================================================
                // 5. REMOTE INPUT (BOTH DIRECTIONS) + FIND MY PHONE + MEDIA + NOTIF/OTP + CAPTURE
                // =========================================================================
                val sessDesktopOnPhoneA = phoneA.node.activeSessionFor(desktopIdentity.deviceId)!!
                phoneA.node.inputShareService.sendPointerEvent(
                    InputPointerEvent(action = InputProtocol.POINTER_ACTION_MOVE, dx = 42, dy = -18),
                    sessDesktopOnPhoneA,
                )
                phoneA.node.inputShareService.sendKeyEvent(
                    InputKeyEvent(action = InputProtocol.KEY_ACTION_COMMIT_TEXT, keyCode = 0, text = "ec0-works"),
                    sessDesktopOnPhoneA,
                )
                assertTrue(awaitCondition { desktopPointers.any { it.dx == 42 && it.dy == -18 } }, "Desktop must receive pointer event")
                assertTrue(awaitCondition { desktopKeys.any { it.text == "ec0-works" } }, "Desktop must receive key commit")

                desktop.inputShareService.sendPhoneTouch(
                    PhoneTouchCommand(action = "tap", xPermille = 500, yPermille = 500),
                    sessAOnDesktop,
                )
                assertTrue(awaitCondition { phoneATouches.any { it.action == "tap" } }, "Phone A must receive desktop touch")

                desktop.handoffAndProximityService.triggerFindMyPhoneRing(start = true, session = sessAOnDesktop)
                desktop.handoffAndProximityService.triggerFindMyPhoneRing(start = false, session = sessAOnDesktop)
                assertTrue(
                    awaitCondition { phoneARingActions.containsAll(listOf("start_ring", "stop_ring")) },
                    "Find My Phone ring start/stop must arrive: $phoneARingActions",
                )

                desktop.mediaSessionBridgeService.sendMediaControl(
                    MediaControlCommand(action = "play_pause"),
                    sessAOnDesktop,
                )
                assertTrue(awaitCondition { phoneAMediaCmds.any { it.action == "play_pause" } }, "Media play_pause must arrive")

                val otpNotif = NotificationPostInfo(
                    notifId = "sms-99",
                    packageName = "com.google.android.apps.messaging",
                    appName = "Messages",
                    title = "Bank Verification",
                    body = "Your one-time verification code is 849201",
                    canReply = true,
                    timestampMs = System.currentTimeMillis(),
                )
                phoneA.node.sendOrQueueNotification(desktopIdentity.deviceId, otpNotif)
                assertTrue(
                    awaitCondition { desktop.notifications.value.any { it.notifId == "sms-99" } },
                    "Desktop must receive relayed notification",
                )
                assertEquals("849201", OtpCodeExtractor.extractOtpCode(otpNotif.title, otpNotif.body), "OTP extractor must extract 6-digit code")

                desktop.notificationRelayService.sendInlineReply(
                    NotificationReplyCommand(notifId = "sms-99", replyText = "Got it!"),
                    sessAOnDesktop,
                )
                assertTrue(awaitCondition { phoneAReplies.any { it.replyText == "Got it!" } }, "Phone A must receive quick reply")

                // Continuity Capture ("Insert from Phone")
                val captureReceived = AtomicReference<CaptureResultInfo?>(null)
                desktop.continuityCaptureService.onCaptureDeliveredHandler = { captureReceived.set(it.info) }
                desktop.continuityCaptureService.requestCaptureFromPhone(mode = "photo", session = sessAOnDesktop)
                assertTrue(awaitCondition { captureReceived.get() != null }, "Desktop must receive Continuity Capture photo")
                assertEquals("image/jpeg", captureReceived.get()?.mime)

                // =========================================================================
                // 6. SIMULTANEOUS MULTI-DEVICE SESSION COUNT (L10)
                // =========================================================================
                assertEquals(2, desktop.activeSessions().size, "Desktop must have exactly 2 live sessions (Phone A + Phone B)")

                // =========================================================================
                // 7. TWO-WAY UNPAIR ISOLATION (L4 — PHONE A UNPAIRS, PHONE B STAYS LIVE!)
                // =========================================================================
                sessDesktopOnPhoneA.sendCmd(
                    cmdType = EngineConstants.CMD_UNPAIR,
                    cmdBody = kotlinx.serialization.json.buildJsonObject {
                        put("reason", kotlinx.serialization.json.JsonPrimitive("user_unpair"))
                        put("device_id", kotlinx.serialization.json.JsonPrimitive(phoneA.node.localIdentity.deviceId))
                    },
                    category = EngineConstants.CATEGORY_SYSTEM,
                    timestampMs = System.currentTimeMillis(),
                )
                phoneA.node.unpairPeer(desktopIdentity.deviceId)
                phoneA.refreshPinnedPeers()

                // L4 verification: Phone A's runtime.pinnedPeers MUST drop to 0 immediately (no stale union!)
                assertEquals(0, phoneA.pinnedPeers.value.size, "Phone A runtime.pinnedPeers must be empty immediately after unpair")
                assertEquals(0, phoneA.node.pinnedPeers.value.size, "Phone A node.pinnedPeers must be empty immediately after unpair")

                // Desktop must immediately unpair Phone A while keeping Phone B intact & connected!
                assertTrue(
                    awaitCondition {
                        desktop.pinnedPeers.value.none { it.deviceId.equals(phoneA.node.localIdentity.deviceId, ignoreCase = true) }
                    },
                    "Desktop must revoke Phone A upon wire CMD_UNPAIR",
                )
                assertEquals(1, desktop.pinnedPeers.value.size, "Desktop must still have Phone B pinned")
                assertNotNull(desktop.activeSessionFor(phoneB.node.localIdentity.deviceId), "Phone B session must remain active")

                // Verify Phone B still functions seamlessly after Phone A unpaired
                desktop.sendOrQueueClipboard(phoneB.node.localIdentity.deviceId, ClipboardItem.text("phone-B-still-alive"))
                assertTrue(awaitCondition { "phone-B-still-alive" in phoneBClips }, "Phone B must keep syncing after Phone A unpairs")
            } finally {
                phoneA.close()
                phoneB.close()
                desktop.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun continuityCameraStudioEffectsHotReloadRequestsFreshIdrAndProducesCleanYuyv() {
        // 1. Verify CamDroidStreamReceiver hot-reload requests fresh IDR and drops stale P-frames (V3)
        val receivedControlCommands = CopyOnWriteArrayList<CamDroidControlCommand>()
        val writtenChunks = CopyOnWriteArrayList<ByteArray>()
        val pFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x11, 0x22, 0x33) // NAL type 1 (non-IDR P-frame)
        val idrFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, 0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())

        val sourceEmitRef = AtomicReference<((ByteArray) -> Unit)?>(null)
        val fakeSource = object : CamDroidFrameSource {
            override fun start(sink: (ByteArray) -> Unit, onError: (String) -> Unit) {
                sourceEmitRef.set(sink)
            }
            override fun close() {}
        }

        val server = CamDroidStreamServer(
            frameSourceFactory = { fakeSource },
            port = 0,
            width = 1280,
            height = 720,
            targetFps = 30,
            codec = "h264",
        )
        server.onControlCommand = { receivedControlCommands.add(it) }
        val arm = server.arm("test-studio-token") as ec0.core.engine.services.CamDroidArmResult.Armed

        var activeEffects = CameraEffectsCommand()
        val fakeLauncher = CamDroidSinkLauncher { _ ->
            object : CamDroidSinkHandle {
                private val open = AtomicBoolean(true)
                override val stdin: OutputStream = object : OutputStream() {
                    override fun write(b: Int) {}
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        writtenChunks.add(b.copyOfRange(off, off + len))
                    }
                }
                override val isAlive: Boolean get() = open.get()
                override fun exitCode(): Int? = if (open.get()) null else 0
                override fun close() { open.set(false) }
            }
        }

        val receiver = CamDroidStreamReceiver(
            v4l2DevicePath = "/dev/video10",
            sinkLauncher = fakeLauncher,
            effectsProvider = { activeEffects },
        )

        try {
            val snap = receiver.start("127.0.0.1", arm.port, streamToken = "test-studio-token")
            assertEquals(CamDroidReceiverState.STREAMING, snap.state)
            assertTrue(awaitCondition { sourceEmitRef.get() != null })

            // Send initial IDR + P-frame
            sourceEmitRef.get()!!.invoke(idrFrame)
            sourceEmitRef.get()!!.invoke(pFrame)
            assertTrue(awaitCondition { writtenChunks.size >= 2 })

            // Toggle Desk View -> hot-reload sink
            writtenChunks.clear()
            activeEffects = CameraEffectsCommand(deskView = true)
            assertTrue(receiver.reconfigureSinkForEffects(), "Hot-reload must succeed")

            // Phone MUST receive RequestKeyframe control command
            assertTrue(
                awaitCondition { receivedControlCommands.any { it is CamDroidControlCommand.RequestKeyframe } },
                "reconfigureSinkForEffects must send RequestKeyframe to phone",
            )

            // Emit stale P-frames BEFORE fresh IDR -> MUST be dropped (never written to new ffmpeg!)
            sourceEmitRef.get()!!.invoke(pFrame)
            sourceEmitRef.get()!!.invoke(pFrame)
            Thread.sleep(120L)
            assertEquals(0, writtenChunks.size, "Stale P-frames after Desk View toggle must be dropped to avoid green stripes")

            // Now phone emits fresh IDR -> MUST be written cleanly!
            sourceEmitRef.get()!!.invoke(idrFrame)
            assertTrue(awaitCondition { writtenChunks.size == 1 }, "Fresh IDR must resume ffmpeg feed cleanly")
        } finally {
            receiver.close()
            server.close()
        }

        // 2. Real ffmpeg filter verification (if ffmpeg is installed in environment)
        val hasFfmpeg = runCatching {
            ProcessBuilder("ffmpeg", "-version").start().waitFor(2, TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (hasFfmpeg) {
            val controller = CameraStudioEffectsController()
            val modes = listOf(
                CameraEffectsCommand(deskView = true),
                CameraEffectsCommand(centerStage = true),
                CameraEffectsCommand(deskView = true, portraitBlur = true),
            )
            // Test BOTH portrait (1080x1920) AND landscape (1920x1080) sensor inputs!
            val inputSizes = listOf("1080x1920", "1920x1080")
            for (inSize in inputSizes) {
                for (fx in modes) {
                    val vf = controller.buildStudioVideoFilterChain(fx, 1280, 720).joinToString(",") + ",format=yuyv422"
                    val proc = ProcessBuilder(
                        "ffmpeg", "-hide_banner", "-loglevel", "error",
                        "-f", "lavfi", "-i", "testsrc2=size=$inSize:rate=30:duration=0.1",
                        "-frames:v", "1",
                        "-vf", vf,
                        "-pix_fmt", "yuyv422",
                        "-f", "rawvideo", "pipe:1",
                    ).start()
                    val rawYuyv = proc.inputStream.readBytes()
                    val errText = proc.errorStream.readBytes().toString(StandardCharsets.UTF_8)
                    assertTrue(proc.waitFor(10, TimeUnit.SECONDS) && proc.exitValue() == 0, "ffmpeg filter failed ($inSize, $fx): $errText")
                    assertEquals(1280 * 720 * 2, rawYuyv.size, "Exact YUYV 4:2:2 stride (1280x720x2) required for $inSize + $fx")
                }
            }
        }
    }

    @Test
    fun embeddedZeroAdbMirrorDecodesRealH264IntoValidJpegFrames() {
        val hasFfmpeg = runCatching {
            ProcessBuilder("ffmpeg", "-version").start().waitFor(2, TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (!hasFfmpeg) return

        // Generate a real tiny Annex-B H.264 bitstream using ffmpeg
        val genProc = ProcessBuilder(
            "ffmpeg", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "testsrc=size=320x480:rate=15:duration=0.4",
            "-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p",
            "-g", "5", "-f", "h264", "pipe:1",
        ).start()
        val h264Bytes = genProc.inputStream.readBytes()
        assertTrue(genProc.waitFor(10, TimeUnit.SECONDS) && genProc.exitValue() == 0 && h264Bytes.size > 512)

        val frameLatch = CountDownLatch(1)
        val decodedJpegRef = AtomicReference<ByteArray?>(null)
        val receiver = EmbeddedMirrorFrameReceiver(
            onFrame = { jpeg ->
                if (decodedJpegRef.compareAndSet(null, jpeg)) {
                    frameLatch.countDown()
                }
            },
        )
        try {
            val (port, tokenHex) = receiver.start()
            val tokenBytes = hexToBytes(tokenHex)
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.write("EC0M".toByteArray(StandardCharsets.US_ASCII))
                out.write(tokenBytes)
                out.write(h264Bytes)
                out.flush()
                sock.shutdownOutput()
                assertTrue(frameLatch.await(10, TimeUnit.SECONDS), "EmbeddedMirrorFrameReceiver must decode real H.264 into JPEG")
            }
            val jpeg = decodedJpegRef.get()
            assertNotNull(jpeg)
            assertTrue(jpeg.size > 500, "Decoded JPEG frame must be non-empty")
            assertEquals(0xFF.toByte(), jpeg[0], "JPEG must start with SOI 0xFF")
            assertEquals(0xD8.toByte(), jpeg[1], "JPEG must start with SOI 0xD8")
            assertEquals(0xFF.toByte(), jpeg[jpeg.size - 2], "JPEG must end with EOI 0xFF")
            assertEquals(0xD9.toByte(), jpeg[jpeg.size - 1], "JPEG must end with EOI 0xD9")
        } finally {
            receiver.close()
        }
    }
}
