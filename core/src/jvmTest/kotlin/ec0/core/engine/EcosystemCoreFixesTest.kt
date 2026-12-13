/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Comprehensive regression & acceptance tests for core Continuity fixes:
 *   1. Universal Control opposite-edge handoff (all 4 edges) + center-anchor pointer warping
 *   2. Extended Sidecar protocol round-trip, pipe encoder argv, and token-authenticated TCP stream server
 *   3. Universal Clipboard remote-apply reset, per-peer fan-out, forcePush, and Wayland PNG-as-text guard
 *   4. Continuity Camera & Display Mirror H.264 probe bounds and capability readiness
 */
package ec0.core.engine

import ec0.core.engine.linux.BinaryCommandExecutor
import ec0.core.engine.linux.BinaryCommandResult
import ec0.core.engine.linux.LinuxClipboardBridge
import ec0.core.engine.linux.LinuxDisplayServer
import ec0.core.engine.linux.LinuxScreenEdgeWatcher
import ec0.core.engine.linux.LinuxSystemCapabilities
import ec0.core.engine.linux.ScreenPointerSample
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.ClipboardMime
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.ScreenEdge
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.services.CamDroidStreamConfig
import ec0.core.engine.services.CamDroidStreamReceiver
import ec0.core.engine.services.ClipboardPushOutcome
import ec0.core.engine.services.ClipboardService
import ec0.core.engine.services.EmbeddedMirrorFrameReceiver
import ec0.core.engine.services.SidecarDisplayService
import ec0.core.engine.services.UniversalControlService
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EcosystemCoreFixesTest {

    @Test
    fun universalControlEmitsOppositeEntryEdgeForAllFourDirections() {
        val cases = listOf(
            Triple(ScreenEdge.RIGHT, 1919 to 540, ScreenEdge.LEFT),
            Triple(ScreenEdge.LEFT, 0 to 540, ScreenEdge.RIGHT),
            Triple(ScreenEdge.TOP, 960 to 0, ScreenEdge.BOTTOM),
            Triple(ScreenEdge.BOTTOM, 960 to 1079, ScreenEdge.TOP),
        )
        for ((localEdge, coords, expectedRemoteEdge) in cases) {
            val svc = UniversalControlService(initialTargetEdge = localEdge, handoffCooldownMs = 50L)
            val cmd = svc.evaluateLocalPointerAtEdge(
                x = coords.first,
                y = coords.second,
                screenWidth = 1920,
                screenHeight = 1080,
                peerDeviceId = "phone-1",
                nowMs = 1_000L,
            )
            assertNotNull(cmd, "Expected handoff for local edge $localEdge")
            assertEquals(CursorHandoffCommand.ACTION_ENTER, cmd.action)
            assertEquals(expectedRemoteEdge, cmd.edge, "Local $localEdge must enter phone on $expectedRemoteEdge")
        }
    }

    @Test
    fun universalControlAnchorWarpMovesRightAndLeftFreelyAndReturnsOnlyPastPhoneEntryEdge() {
        val ucService = UniversalControlService(initialTargetEdge = ScreenEdge.RIGHT, handoffCooldownMs = 100L)
        var sample = ScreenPointerSample(x = 960, y = 540, screenWidth = 1920, screenHeight = 1080)
        val warpedTo = mutableListOf<Pair<Int, Int>>()
        val deltas = mutableListOf<Pair<Int, Int>>()
        val handoffs = mutableListOf<CursorHandoffCommand>()
        val now = AtomicLong(10_000L)

        val watcher = LinuxScreenEdgeWatcher(
            universalControlService = ucService,
            activePeerProvider = { "phone-1" to null },
            onRemotePointerDelta = { dx, dy -> deltas += dx to dy },
            onHandoffChanged = { handoffs += it },
            pointerSampler = { sample },
            clockMs = { now.get() },
            pollIntervalMs = 60_000L,
            pointerWarper = { x, y ->
                warpedTo += x to y
                sample = sample.copy(x = x, y = y)
                true
            },
        )
        try {
            watcher.configureEdge(ScreenEdge.RIGHT)

            // Cross right edge of laptop -> enters phone on its LEFT edge and warps desktop pointer to center (960, 540)
            sample = ScreenPointerSample(x = 1919, y = 540, screenWidth = 1920, screenHeight = 1080)
            now.addAndGet(500L)
            watcher.pollOnce()
            assertTrue(watcher.isRemoteActive)
            assertEquals(ScreenEdge.LEFT, handoffs.last().edge)
            assertEquals(960 to 540, warpedTo.last())

            // Continue moving RIGHT on mouse -> emits positive dx (+120) and re-centers desktop cursor
            sample = ScreenPointerSample(x = 1080, y = 550, screenWidth = 1920, screenHeight = 1080)
            now.addAndGet(16L)
            watcher.pollOnce()
            assertTrue(watcher.isRemoteActive)
            assertEquals(120 to 10, deltas.last())
            assertEquals(960 to 540, warpedTo.last())

            // Move LEFT inside phone (-60px) -> stays active on phone (does NOT prematurely yank back to laptop!)
            sample = ScreenPointerSample(x = 900, y = 540, screenWidth = 1920, screenHeight = 1080)
            now.addAndGet(16L)
            watcher.pollOnce()
            assertTrue(watcher.isRemoteActive, "Moving left while inside phone must NOT pull back prematurely")
            assertEquals(-60 to 0, deltas.last())

            // Push further LEFT past phone's LEFT entry edge (-120px) -> returns cleanly to laptop just inside right edge
            sample = ScreenPointerSample(x = 840, y = 540, screenWidth = 1920, screenHeight = 1080)
            now.addAndGet(16L)
            watcher.pollOnce()
            assertFalse(watcher.isRemoteActive, "Pushing past phone's LEFT entry edge should return to laptop")
            assertEquals(CursorHandoffCommand.ACTION_LEAVE, handoffs.last().action)
            assertTrue(warpedTo.last().first in 1850..1900, "Returned cursor should sit safely inside right edge, got ${warpedTo.last()}")
        } finally {
            watcher.close()
        }
    }

    @Test
    fun sidecarStartCommandRoundTripsStreamHostAndTokenAndBuildsSafePipeArgv() {
        val token = "0123456789abcdef0123456789abcdef"
        val cmd = SidecarStartCommand(
            width = 1920,
            height = 1080,
            fps = 60,
            bitrateKbps = 8000,
            codec = "h264",
            extendMode = true,
            streamPort = 49892,
            streamHost = "192.168.1.42",
            streamTokenHex = token,
        )
        val parsed = SidecarStartCommand.fromJsonObject(cmd.toJsonObject())
        assertEquals(cmd, parsed)

        val svc = SidecarDisplayService()
        val argv = svc.buildSidecarPipeEncoderArgv(cmd, displaySource = ":0.0")
        assertTrue(argv.contains("yuv420p"), "Pipe encoder must enforce yuv420p for Android MediaCodec: $argv")
        assertTrue(argv.contains("pipe:1"), "Pipe encoder must write Annex-B stream to stdout pipe:1: $argv")
        assertTrue(argv.contains("repeat-headers=1:scenecut=0"), "H.264 encoder must repeat SPS/PPS headers: $argv")
    }

    @Test
    fun clipboardAllowsRecopyAfterRemoteUpdateAndFansOutAcrossMultiplePeers() {
        var nowMs = 1_000L
        val applied = mutableListOf<ClipboardItem>()
        val svc = ClipboardService(
            echoCooldownMs = 5_000L,
            clockMs = { nowMs },
            onRemoteClipboardApplied = { applied += it },
        )

        val clipA = ClipboardItem.text("alpha-token")
        val sentA = mutableListOf<String>()
        assertEquals(
            ClipboardPushOutcome.SENT_INLINE,
            svc.pushLocalClipboard(clipA, sendControl = { sentA += "peer-1" }, peerKey = "peer-1"),
        )
        // Fan-out of the exact same clip to peer-2 must NOT be dropped!
        assertEquals(
            ClipboardPushOutcome.SENT_INLINE,
            svc.pushLocalClipboard(clipA, sendControl = { sentA += "peer-2" }, peerKey = "peer-2"),
        )
        assertEquals(listOf("peer-1", "peer-2"), sentA)

        // Duplicate to peer-1 is suppressed unless forcePush = true
        assertEquals(
            ClipboardPushOutcome.SUPPRESSED_DUPLICATE_LOCAL,
            svc.pushLocalClipboard(clipA, sendControl = {}, peerKey = "peer-1"),
        )
        assertEquals(
            ClipboardPushOutcome.SENT_INLINE,
            svc.pushLocalClipboard(clipA, sendControl = {}, peerKey = "peer-1", forcePush = true),
        )

        // Simulate receiving remote clip B from phone -> must clear local sent dedupe so re-copying A works!
        val clipB = ClipboardItem.text("beta-from-phone")
        val env = Ec0Envelope(
            msgType = "cmd",
            category = "clipboard",
            timestamp = nowMs,
            seq = 1L,
            nonce = 1L,
            sig = "00".repeat(32),
            msgBody = Ec0EnvelopeCodec.buildCmdBody(
                cmdType = ec0.core.engine.protocol.ClipboardSyncPayload.CMD_CLIPBOARD_SYNC,
                cmdBody = ec0.core.engine.protocol.ClipboardSyncPayload.fromInlineItem(clipB).toJsonObject(),
            ),
        )
        assertTrue(svc.handleControlEnvelope(env))
        assertEquals(1, applied.size)

        nowMs += 100L
        assertEquals(
            ClipboardPushOutcome.SENT_INLINE,
            svc.pushLocalClipboard(clipA, sendControl = {}, peerKey = "peer-1"),
            "Re-copying earlier local clip A after receiving remote clip B must succeed",
        )
    }

    @Test
    fun waylandClipboardBridgeDoesNotCorruptPngScreenshotAsPlainText() {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
        val fakeExec = object : BinaryCommandExecutor {
            override fun execute(command: List<String>, stdin: ByteArray, timeoutMs: Long): BinaryCommandResult {
                return when {
                    command == listOf("wl-paste", "--no-newline", "--type", "text/plain") ->
                        BinaryCommandResult(exitCode = 1, stdout = ByteArray(0))
                    command == listOf("wl-paste", "--no-newline", "--type", "text/plain;charset=utf-8") ->
                        BinaryCommandResult(exitCode = 1, stdout = ByteArray(0))
                    command == listOf("wl-paste", "--no-newline") ->
                        // Simulates wl-paste auto-negotiating and dumping raw PNG bytes!
                        BinaryCommandResult(exitCode = 0, stdout = fakePng)
                    command == listOf("wl-paste", "--type", "image/png") ->
                        BinaryCommandResult(exitCode = 0, stdout = fakePng)
                    else -> BinaryCommandResult(exitCode = 1, stdout = ByteArray(0))
                }
            }
        }
        val bridge = LinuxClipboardBridge(
            executor = fakeExec,
            displayServerProvider = { LinuxDisplayServer.WAYLAND },
        )
        val item = bridge.pollLocalClipboardForChange()
        assertNotNull(item)
        assertEquals(ClipboardMime.IMAGE_PNG, item.mime, "PNG screenshot must be read as image/png, not text/plain")
    }

    @Test
    fun mirrorAndCameraFfmpegProbesAreSafeAndFfmpegMarksMirrorReady() {
        val mirrorArgs = EmbeddedMirrorFrameReceiver.buildLowLatencyFfmpegArgs("ffmpeg")
        assertTrue(mirrorArgs.contains("-probesize") && mirrorArgs.contains("32768"), "Mirror probesize must be 32768: $mirrorArgs")
        assertTrue(mirrorArgs.contains("-analyzeduration") && mirrorArgs.contains("100000"), "Mirror analyzeduration must be 100000: $mirrorArgs")

        val camReceiver = CamDroidStreamReceiver()
        val camArgs = camReceiver.buildFfmpegArgv(CamDroidStreamConfig(1920, 1080, 30, "h264"))
        assertTrue(camArgs.contains("-probesize") && camArgs.contains("32768"), "Camera probesize must be 32768: $camArgs")

        val capsWithOnlyFfmpeg = LinuxSystemCapabilities(
            displayServer = LinuxDisplayServer.WAYLAND,
            hasWlClipboard = false,
            hasXclip = false,
            hasNotifySend = false,
            hasGdbus = false,
            hasAdb = false,
            hasScrcpy = false,
            hasCamDroidCli = false,
            hasFfmpeg = true,
            hasFfplay = false,
        )
        assertTrue(capsWithOnlyFfmpeg.screenMirrorReady, "Embedded Zero-ADB mirror only needs ffmpeg")
    }

    @Test
    fun sidecarWaylandRecorderArgvAndHyprlandMonitorOffsetParsingWork() {
        val svc = SidecarDisplayService()
        val cmd = SidecarStartCommand(width = 1920, height = 1080, fps = 60, bitrateKbps = 8000, codec = "h264")
        val wfArgv = svc.buildSidecarWaylandEncoderArgv(cmd, outputName = "ec0-sidecar", tool = "wf-recorder")
        assertEquals("wf-recorder", wfArgv.first())
        assertTrue(wfArgv.contains("-o") && wfArgv.contains("ec0-sidecar"))
        assertTrue(wfArgv.contains("/dev/stdout"))
        assertTrue(wfArgv.contains("x264-params=repeat-headers=1:scenecut=0"))

        val wlArgv = svc.buildSidecarWaylandEncoderArgv(cmd, outputName = "ec0-sidecar", tool = "wl-screenrec")
        assertEquals("wl-screenrec", wlArgv.first())
        assertTrue(wlArgv.contains("ec0-sidecar") && wlArgv.contains("/dev/stdout"))

        val sampleHyprOut = """
            Monitor eDP-1 (ID 0):
            	1920x1080@60.00000 at 0x0
            	scale: 1.00
            Monitor ec0-sidecar (ID 1):
            	1920x1080@60.00000 at 1920x0
            	scale: 1.00
        """.trimIndent()
        assertEquals(1920 to 0, SidecarDisplayService.parseHyprlandMonitorOffset(sampleHyprOut, "ec0-sidecar"))
        assertEquals(0 to 0, SidecarDisplayService.parseHyprlandMonitorOffset(sampleHyprOut, "eDP-1"))
    }

    @Test
    fun realFfmpegH264SidecarStreamServerAuthenticatesAndDeliversAnnexBNals() {
        val ffmpegBin = listOf("/usr/bin/ffmpeg", "ffmpeg").firstOrNull { path ->
            runCatching {
                val p = ProcessBuilder(path, "-version").redirectErrorStream(true).start()
                p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
        } ?: return // Skip gracefully only if ffmpeg is absent

        val token = ByteArray(16) { (0xA0 + it).toByte() }
        val encoderArgv = listOf(
            ffmpegBin,
            "-loglevel", "error",
            "-re",
            "-f", "lavfi",
            "-i", "testsrc2=size=320x240:rate=15",
            "-t", "4",
            "-pix_fmt", "yuv420p",
            "-c:v", "libx264",
            "-preset", "ultrafast",
            "-tune", "zerolatency",
            "-g", "15",
            "-x264-params", "repeat-headers=1:scenecut=0",
            "-f", "h264",
            "pipe:1",
        )

        val clientConnected = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = ec0.core.engine.services.SidecarStreamServer(
            requestedPort = 0,
            expectedToken = token,
            encoderArgv = encoderArgv,
            onClientConnectionChanged = { connected -> if (connected) clientConnected.set(true) },
        )

        try {
            val port = server.start()
            assertTrue(port > 0, "SidecarStreamServer must bind an ephemeral port")

            // 1. Wrong token MUST be rejected and closed immediately
            java.net.Socket("127.0.0.1", port).use { badSock ->
                badSock.soTimeout = 2_000
                val badHeader = "EC0S".toByteArray(Charsets.US_ASCII) + ByteArray(16) { 0x00 }
                badSock.getOutputStream().write(badHeader)
                badSock.getOutputStream().flush()
                val read = runCatching { badSock.getInputStream().read() }.getOrDefault(-1)
                assertEquals(-1, read, "Wrong Sidecar token must close socket with no video bytes")
            }

            // 2. Valid EC0S + 16-byte token receives real H.264 Annex-B SPS/PPS/IDR bytes
            java.net.Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val header = "EC0S".toByteArray(Charsets.US_ASCII) + token
                sock.getOutputStream().write(header)
                sock.getOutputStream().flush()

                val collected = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                val deadline = System.currentTimeMillis() + 4_500L
                while (System.currentTimeMillis() < deadline && collected.size() < 4096) {
                    val n = sock.getInputStream().read(buf)
                    if (n <= 0) break
                    collected.write(buf, 0, n)
                }
                val bytes = collected.toByteArray()
                assertTrue(bytes.size >= 512, "Expected real H.264 stream bytes from SidecarStreamServer, got ${bytes.size}")
                assertTrue(clientConnected.get(), "Server must report authenticated Sidecar client connected")
                assertTrue(
                    ec0.core.engine.services.SidecarStreamServer.containsAnnexBConfigNal(bytes),
                    "Live H.264 Sidecar stream must contain Annex-B SPS/PPS parameter sets",
                )
            }
        } finally {
            server.close()
        }
    }
}
