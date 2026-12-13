/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Production-grade regression suite covering the live hardware audit fixes:
 *   - BUG-01: ContinuityCaptureService cancel protocol + 90s TTL auto-expiry
 *   - BUG-02: EmbeddedMirrorFrameReceiver mid-stream HW->SW fallback after Frame 1
 *   - BUG-03: SidecarStreamServer stderr capture & early-exit callback
 *   - BUG-07: ContinuityCameraCoordinator single-channel control dispatch (no 2x SwitchCamera)
 *   - BUG-09: Symmetric deterministic Identity Safety Number (desktop == phone)
 *   - BUG-10: Real Linux /sys/class/power_supply battery probing + -1 AC desktop beacon
 *   - BUG-11: Handoff banner explicit dismiss + auto-clear on local open
 */
package ec0.core.engine

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.linux.LinuxEnvironmentProbe
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CamDroidMediaKind
import ec0.core.engine.protocol.CamDroidV1Codec
import ec0.core.engine.protocol.CamDroidV1Packet
import ec0.core.engine.protocol.CameraBackend
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.protocol.ContinuityCaptureProtocol
import ec0.core.engine.protocol.HandoffActivityInfo
import ec0.core.engine.protocol.HandoffProtocol
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.services.CamDroidSinkHandle
import ec0.core.engine.services.CamDroidStreamConfig
import ec0.core.engine.services.CamDroidStreamReceiver
import ec0.core.engine.services.CommandExecutionResult
import ec0.core.engine.services.ContinuityCameraCoordinator
import ec0.core.engine.services.ContinuityCaptureService
import ec0.core.engine.services.EmbeddedMirrorFrameReceiver
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.HandoffAndProximityService
import ec0.core.engine.services.RunningProcessHandle
import ec0.core.engine.services.SidecarStreamServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditReportRegressionTest {

    private fun infoEnvelope(
        infoType: String,
        infoBody: JsonObject,
        category: String,
        timestampMs: Long = System.currentTimeMillis(),
        seq: Long = 1L,
    ): Ec0Envelope = Ec0Envelope(
        msgType = Ec0EnvelopeCodec.TYPE_INFO,
        msgBody = buildJsonObject {
            put("info_type", infoType)
            put("info_body", infoBody)
        },
        category = category,
        timestamp = timestampMs,
        seq = seq,
        nonce = seq,
        sig = "test-sig",
    )

    @Test
    fun bug01CaptureServiceCancelsAndExpiresPendingRequestsAfterNinetySeconds() {
        var nowMs = 10_000L
        val cancelledEvents = mutableListOf<Pair<String, String>>()
        val svc = ContinuityCaptureService(clockMs = { nowMs }).apply {
            onCaptureCancelledHandler = { reqId, reason -> cancelledEvents += reqId to reason }
        }

        val cmd1 = svc.requestCaptureFromPhone(mode = ContinuityCaptureProtocol.MODE_SKETCH, session = null)
        assertEquals(cmd1.requestId, svc.activePendingRequest.value?.requestId)

        // Incoming remote cancellation clears pending pill immediately
        val cancelEnv = infoEnvelope(
            infoType = ContinuityCaptureProtocol.INFO_CAPTURE_CANCELLED,
            infoBody = buildJsonObject {
                put("request_id", cmd1.requestId)
                put("reason", "cancelled_on_phone")
            },
            category = ContinuityCaptureProtocol.CATEGORY_CAPTURE,
            timestampMs = nowMs + 500,
        )
        assertTrue(svc.handleControlEnvelope(cancelEnv))
        assertNull(svc.activePendingRequest.value)
        assertEquals(listOf(cmd1.requestId to "cancelled_on_phone"), cancelledEvents)

        // Timeout expiry at > 90 seconds
        val cmd2 = svc.requestCaptureFromPhone(mode = ContinuityCaptureProtocol.MODE_PHOTO, session = null)
        nowMs += 89_000L
        assertNull(svc.expirePendingIfTimedOut())
        assertNotNull(svc.activePendingRequest.value)

        nowMs += 2_000L
        val expired = svc.expirePendingIfTimedOut()
        assertEquals(cmd2.requestId, expired?.requestId)
        assertNull(svc.activePendingRequest.value)
        assertEquals("timeout", cancelledEvents.last().second)
    }

    @Test
    fun bug02EmbeddedMirrorFallsBackToSoftwareEvenAfterFirstFrame() {
        // After Frame 1 (framesEmitted == 1), a write failure or 2.5s stall with >=16 KiB MUST fall back
        assertTrue(
            EmbeddedMirrorFrameReceiver.shouldFallbackToSoftwareDecode(
                usingHw = true,
                writeOk = false,
                framesEmitted = 1,
                msSinceLastFrame = 200L,
                bytesSinceLastFrame = 4_096L,
            ),
        )
        assertTrue(
            EmbeddedMirrorFrameReceiver.shouldFallbackToSoftwareDecode(
                usingHw = true,
                writeOk = true,
                framesEmitted = 1,
                msSinceLastFrame = EmbeddedMirrorFrameReceiver.HW_STALL_TIMEOUT_MS,
                bytesSinceLastFrame = EmbeddedMirrorFrameReceiver.HW_STALL_MIN_BYTES,
            ),
        )
        // Normal low-latency streaming must NOT trigger fallback
        assertFalse(
            EmbeddedMirrorFrameReceiver.shouldFallbackToSoftwareDecode(
                usingHw = true,
                writeOk = true,
                framesEmitted = 42,
                msSinceLastFrame = 500L,
                bytesSinceLastFrame = 64L * 1024L,
            ),
        )
        // Already on software decoder -> never re-trigger fallback
        assertFalse(
            EmbeddedMirrorFrameReceiver.shouldFallbackToSoftwareDecode(
                usingHw = false,
                writeOk = false,
                framesEmitted = 1,
                msSinceLastFrame = 5_000L,
                bytesSinceLastFrame = 128L * 1024L,
            ),
        )
    }

    @Test
    fun bug03SidecarStreamServerSurfacesEncoderExitCodeAndStderr() {
        val exitedLatch = CountDownLatch(1)
        val capturedExit = AtomicInteger(0)
        val capturedStderr = AtomicReference("")
        val server = SidecarStreamServer(
            requestedPort = 0,
            expectedToken = ByteArray(16) { it.toByte() },
            encoderArgv = listOf("/bin/sh", "-c", "echo 'x11grab display :0 failed' >&2; exit 2"),
            onEncoderExited = { code, stderr ->
                capturedExit.set(code)
                capturedStderr.set(stderr)
                exitedLatch.countDown()
            },
        )
        try {
            server.start()
            assertTrue(exitedLatch.await(4, TimeUnit.SECONDS), "Expected encoder exit callback")
            assertEquals(2, capturedExit.get())
            assertTrue(
                capturedStderr.get().contains("x11grab display :0 failed"),
                "Expected stderr tail to contain encoder diagnostic, got: ${capturedStderr.get()}",
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun bug07CameraSwitchDispatchesOnExactlyOneChannelWhenSessionPresent() {
        val tcpControls = CopyOnWriteArrayList<String>()
        val camServer = ServerSocket(0).apply { reuseAddress = true }
        val camPort = camServer.localPort
        val camThread = Thread {
            runCatching {
                val client = camServer.accept()
                val input = DataInputStream(BufferedInputStream(client.getInputStream()))
                // Handshake + start packets
                readCamPacket(input)
                readCamPacket(input)
                Thread {
                    runCatching {
                        while (!client.isClosed) {
                            val p = readCamPacket(input)
                            if (p.kind == CamDroidMediaKind.CONTROL) {
                                tcpControls += p.payload.decodeToString()
                            }
                        }
                    }
                }.apply { isDaemon = true }.start()
                client.getOutputStream().write(
                    CamDroidV1Codec.encode(
                        CamDroidV1Packet(
                            CamDroidMediaKind.METADATA,
                            CamDroidStreamConfig(640, 480, 30, "mjpeg")
                                .toJsonObject().toString().encodeToByteArray(),
                        ),
                    ),
                )
                client.getOutputStream().flush()
                Thread.sleep(600)
                runCatching { client.close() }
            }
            runCatching { camServer.close() }
        }.apply { isDaemon = true }
        camThread.start()

        val sink = object : CamDroidSinkHandle {
            val out = ByteArrayOutputStream()
            override val stdin: java.io.OutputStream = out
            override val isAlive: Boolean = true
            override fun exitCode(): Int? = null
            override fun close() = Unit
        }

        val coordinator = ContinuityCameraCoordinator(
            camDroidReceiverFactory = {
                CamDroidStreamReceiver(
                    sinkLauncher = { sink },
                    v4l2DevicePath = "/dev/video10",
                    configAwaitMs = 2_000L,
                )
            },
        )
        val status = coordinator.startCameraStream(
            host = "127.0.0.1",
            port = camPort,
            backend = CameraBackend.CAMDROID_NATIVE,
            fps = 30,
            streamToken = "deadbeef",
        )
        assertEquals(CameraStreamState.STREAMING, status.state)

        // Spin up a real loopback Ec0EngineNode session pair
        val desktopNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generate(),
            displayName = "Desktop",
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = true),
            listenPort = 0,
        )
        val phoneNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generate(),
            displayName = "Phone",
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = true),
            listenPort = 0,
        )
        assertFalse(phoneNode.cameraCoordinator.status.value.frontCamera)
        try {
            phoneNode.startServer(startMdns = false)
            val qrUri = phoneNode.generatePairingQr(ips = listOf("127.0.0.1")).toUri()
            val session = desktopNode.pairAndConnectWithQrUri(qrUri)
            coordinator.sendControlCommand(CamDroidControlCommand.SwitchCamera, session = session)
            val deadline = System.currentTimeMillis() + 3_000L
            while (!phoneNode.cameraCoordinator.status.value.frontCamera && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }
            assertTrue(
                phoneNode.cameraCoordinator.status.value.frontCamera,
                "SwitchCamera should toggle phone camera state once over encrypted session",
            )
            Thread.sleep(200)
            assertTrue(
                phoneNode.cameraCoordinator.status.value.frontCamera,
                "SwitchCamera MUST NOT toggle twice back to false",
            )
            assertTrue(
                tcpControls.isEmpty(),
                "SwitchCamera MUST NOT also be sent over raw CamDroid TCP socket when session is active (got $tcpControls)",
            )
        } finally {
            runCatching { coordinator.stopCameraStream() }
            runCatching { desktopNode.close() }
            runCatching { phoneNode.close() }
        }
    }

    @Test
    fun bug09IdentitySafetyNumberIsSymmetricAndDeterministic() {
        val pubA = ByteArray(32) { (it + 1).toByte() }
        val pubB = ByteArray(32) { (255 - it).toByte() }

        val desktopView = HkdfSha256.computeIdentitySafetyNumber(pubA, pubB)
        val phoneView = HkdfSha256.computeIdentitySafetyNumber(pubB, pubA)

        assertEquals(desktopView, phoneView, "Desktop and Phone MUST compute the exact same Safety Number")
        assertTrue(
            Regex("^\\d{4} · \\d{4} · \\d{4} · \\d{4}$").matches(desktopView),
            "Safety number format mismatch: $desktopView",
        )
        // Recomputing on reconnect produces the identical number
        assertEquals(desktopView, HkdfSha256.computeIdentitySafetyNumber(pubA, pubB))

        val pubC = ByteArray(32) { (it * 7).toByte() }
        assertNotEquals(desktopView, HkdfSha256.computeIdentitySafetyNumber(pubA, pubC))
    }

    @Test
    fun bug10LinuxBatteryProbeAndPresenceBeaconSupportAcOnlyDesktops() {
        assertEquals(73 to false, LinuxEnvironmentProbe.parseLinuxBatterySysfs("73\n", "Discharging\n"))
        assertEquals(100 to true, LinuxEnvironmentProbe.parseLinuxBatterySysfs("100", "Full"))
        assertEquals(54 to true, LinuxEnvironmentProbe.parseLinuxBatterySysfs("54", "Charging"))
        assertNull(LinuxEnvironmentProbe.parseLinuxBatterySysfs("invalid", "Discharging"))
        assertNull(LinuxEnvironmentProbe.parseLinuxBatterySysfs("150", "Charging"))

        val tempDir = Files.createTempDirectory("ec0-power-supply-test").toFile()
        try {
            // AC-only desktop (no BAT* subdirectories) returns null
            File(tempDir, "AC0").mkdirs()
            assertNull(LinuxEnvironmentProbe.readLinuxBatteryState(tempDir))

            // Laptop with BAT0 returns real percentage & charging state
            val bat0 = File(tempDir, "BAT0").apply { mkdirs() }
            File(bat0, "capacity").writeText("82\n")
            File(bat0, "status").writeText("Charging\n")
            assertEquals(82 to true, LinuxEnvironmentProbe.readLinuxBatteryState(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }

        // PresenceBeaconInfo supports -1 for AC-only desktop without battery
        val acBeacon = PresenceBeaconInfo(
            batteryPct = -1,
            isCharging = false,
            screenOn = true,
            capabilities = setOf(EngineCapability.FILE, EngineCapability.CLIPBOARD),
        )
        val roundTripped = PresenceBeaconInfo.fromJsonObject(acBeacon.toJsonObject())
        assertEquals(-1, roundTripped.batteryPct)
    }

    @Test
    fun bug11HandoffBannerClearsOnDismissAndLocalOpen() {
        val openedCommands = mutableListOf<List<String>>()
        val fakeLauncher = object : ExternalProcessLauncher {
            override fun runBlockingCommand(command: List<String>, timeoutMs: Long): CommandExecutionResult {
                openedCommands += command
                return CommandExecutionResult(exitCode = 0, stdout = "", stderr = "")
            }

            override fun spawnProcess(command: List<String>): RunningProcessHandle {
                throw UnsupportedOperationException()
            }
        }
        val handoff = HandoffAndProximityService(launcher = fakeLauncher)
        val incoming = infoEnvelope(
            infoType = HandoffProtocol.INFO_HANDOFF_ACTIVITY,
            infoBody = HandoffActivityInfo(
                activityId = "act-1",
                url = "https://github.com/ARYAN007H/Ec0",
                title = "Ec0",
                timestampMs = 1_000L,
            ).toJsonObject(),
            category = HandoffProtocol.CATEGORY_HANDOFF,
        )
        assertTrue(handoff.handleControlEnvelope(incoming))
        assertNotNull(handoff.remoteHandoffActivity.value)

        // Explicit dismiss clears banner
        handoff.clearRemoteHandoff()
        assertNull(handoff.remoteHandoffActivity.value)

        // Opening banner locally also clears it so it does not stay stuck permanently
        assertTrue(handoff.handleControlEnvelope(incoming))
        assertNotNull(handoff.remoteHandoffActivity.value)
        assertTrue(handoff.openActiveRemoteHandoffLocally())
        assertEquals(listOf("xdg-open", "https://github.com/ARYAN007H/Ec0"), openedCommands.single())
        assertNull(handoff.remoteHandoffActivity.value)
    }

    private fun readCamPacket(input: DataInputStream): CamDroidV1Packet {
        val kindByte = input.readByte()
        val length = Integer.reverseBytes(input.readInt())
        val payload = ByteArray(length)
        input.readFully(payload)
        return CamDroidV1Packet(CamDroidMediaKind.fromWireValue(kindByte), payload)
    }
}
