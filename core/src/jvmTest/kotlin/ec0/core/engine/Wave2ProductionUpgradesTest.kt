/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Production-grade Wave 2 verification suite covering:
 *  1. Zero-ADB PhoneTouchCommand wire serialization, bounds clamping, and InputShareService routing
 *  2. Embedded Mirror Viewport JpegStreamFrameExtractor chunk boundary & oversized frame recovery
 *  3. PipeWire PhoneAudioStreamReceiver EC0A auth handshake, PCM streaming, and bad-token rejection
 *  4. Pipelined multi-file FileTransferService bulk transfer + EMA speed/ETA snapshot telemetry
 *  5. Offline ContinuityOutboxService enqueue, dedup, TTL expiry, bounded capacity, and auto-drain
 *  6. Opt-in GitHubReleaseChecker JSON parsing, semver comparison, and HTTPS URL enforcement
 *  7. Linux CLI `--command-palette` parsing + Wayland Universal Control capability probe labels
 *  8. Image ClipboardShelfEntry thumbnail population (and sensitive-item redaction)
 */
package ec0.core.engine

import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.linux.Ec0CliCommand
import ec0.core.engine.linux.LinuxDisplayServer
import ec0.core.engine.linux.LinuxSystemCapabilities
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.services.ClipboardShelfManager
import ec0.core.engine.services.ContinuityOutboxService
import ec0.core.engine.services.GitHubReleaseChecker
import ec0.core.engine.services.InputEventSink
import ec0.core.engine.services.JpegStreamFrameExtractor
import ec0.core.engine.services.PhoneAudioStreamReceiver
import ec0.core.engine.services.ReleaseCheckResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave2ProductionUpgradesTest {

    @Test
    fun phoneTouchCommandWireRoundtripAndValidation() {
        val cmd = PhoneTouchCommand(
            action = InputProtocol.TOUCH_ACTION_SWIPE,
            xPermille = 120,
            yPermille = 850,
            endXPermille = 120,
            endYPermille = 220,
            durationMs = 240,
            text = null,
        )
        val parsed = PhoneTouchCommand.fromJsonObject(cmd.toJsonObject())
        assertEquals(cmd, parsed)

        val textCmd = PhoneTouchCommand(
            action = InputProtocol.TOUCH_ACTION_TEXT,
            text = "hello ec0",
        )
        assertEquals("hello ec0", PhoneTouchCommand.fromJsonObject(textCmd.toJsonObject()).text)

        assertFailsWith<IllegalArgumentException> {
            PhoneTouchCommand(action = "exec_shell")
        }
        assertFailsWith<IllegalArgumentException> {
            PhoneTouchCommand(action = InputProtocol.TOUCH_ACTION_TAP, xPermille = 1500)
        }
        assertFailsWith<IllegalArgumentException> {
            PhoneTouchCommand(action = InputProtocol.TOUCH_ACTION_TAP, durationMs = 5_000)
        }
    }

    @Test
    fun inputShareServiceDeliversPhoneTouchOverLiveEncryptedSession() {
        val touchReceived = CountDownLatch(1)
        val captured = CopyOnWriteArrayList<PhoneTouchCommand>()

        val dirA = Files.createTempDirectory("ec0-w2-touch-a").toFile()
        val dirB = Files.createTempDirectory("ec0-w2-touch-b").toFile()
        val nodeA = Ec0EngineNode(
            localIdentity = Ed25519Identity.generate(),
            displayName = "Desktop-A",
            listenPort = 0,
            pinStore = InMemoryPinStore(),
            downloadDir = dirA,
        )
        val nodeB = Ec0EngineNode(
            localIdentity = Ed25519Identity.generate(),
            displayName = "Phone-B",
            listenPort = 0,
            pinStore = InMemoryPinStore(),
            downloadDir = dirB,
            inputEventSink = object : InputEventSink {
                override fun onPointerEvent(event: InputPointerEvent) = Unit
                override fun onKeyEvent(event: InputKeyEvent) = Unit
                override fun onPhoneTouch(command: PhoneTouchCommand) {
                    captured += command
                    touchReceived.countDown()
                }
            },
        )
        try {
            nodeB.startServer(startMdns = false)
            val qr = nodeB.generatePairingQr(ips = listOf("127.0.0.1"))
            val sessionA = nodeA.pairAndConnectWithQrUri(qr.toUri())

            val sent = nodeA.inputShareService.sendPhoneTouch(
                command = PhoneTouchCommand(
                    action = InputProtocol.TOUCH_ACTION_TAP,
                    xPermille = 410,
                    yPermille = 720,
                ),
                session = sessionA,
            )
            assertTrue(sent, "Expected sendPhoneTouch to succeed")
            assertTrue(touchReceived.await(5, TimeUnit.SECONDS), "Expected remote phone touch delivery")
            assertEquals(1, captured.size)
            assertEquals(InputProtocol.TOUCH_ACTION_TAP, captured[0].action)
            assertEquals(410, captured[0].xPermille)
            assertEquals(720, captured[0].yPermille)
        } finally {
            nodeA.close()
            nodeB.close()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun jpegStreamFrameExtractorSplitsMultiFrameChunksAndRecoversFromOversizedFrames() {
        val frames = mutableListOf<ByteArray>()
        val extractor = JpegStreamFrameExtractor(maxFrameBytes = 32) { frames += it }

        val jpeg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03, 0xFF.toByte(), 0xD9.toByte())
        val jpeg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val garbage = byteArrayOf(0x00, 0x11, 0x22)
        val combined = garbage + jpeg1 + jpeg2

        var offset = 0
        while (offset < combined.size) {
            val chunk = combined.copyOfRange(offset, minOf(offset + 3, combined.size))
            extractor.feed(chunk)
            offset += 3
        }
        assertEquals(2, frames.size)
        assertContentEquals(jpeg1, frames[0])
        assertContentEquals(jpeg2, frames[1])

        val oversized = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(64) { 0x42 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        extractor.feed(oversized)
        assertEquals(2, frames.size, "Oversized frame should be dropped")
        extractor.feed(jpeg2)
        assertEquals(3, frames.size, "Extractor should recover cleanly after oversized frame")
        assertContentEquals(jpeg2, frames[2])
    }

    @Test
    fun phoneAudioStreamReceiverAuthenticatesTokenAndStreamsPcm() {
        val capturedPcm = ByteArrayOutputStream()
        val dataReceived = CountDownLatch(1)
        val receiver = PhoneAudioStreamReceiver(
            sampleRateHz = 48_000,
            channels = 2,
            pcmConsumerFactory = {
                object : java.io.OutputStream() {
                    override fun write(b: Int) {
                        capturedPcm.write(b)
                    }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        capturedPcm.write(b, off, len)
                        if (capturedPcm.size() >= 16) dataReceived.countDown()
                    }
                }
            },
        )
        try {
            val (port, tokenHex) = receiver.start()
            val tokenBytes = tokenHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

            Socket("127.0.0.1", port).use { bad ->
                bad.getOutputStream().write("EC0A".toByteArray(Charsets.US_ASCII))
                bad.getOutputStream().write(ByteArray(16) { 0x7F })
                bad.getOutputStream().write(byteArrayOf(9, 9, 9, 9))
                bad.getOutputStream().flush()
            }
            Thread.sleep(60)
            assertEquals(0, capturedPcm.size(), "Unauthorized audio client must be rejected")

            val samplePayload = ByteArray(32) { idx -> (idx + 1).toByte() }
            Socket("127.0.0.1", port).use { good ->
                good.getOutputStream().write("EC0A".toByteArray(Charsets.US_ASCII))
                good.getOutputStream().write(tokenBytes)
                good.getOutputStream().write(samplePayload)
                good.getOutputStream().flush()
                assertTrue(dataReceived.await(5, TimeUnit.SECONDS), "Expected PCM frames to reach consumer")
            }
            assertContentEquals(samplePayload, capturedPcm.toByteArray())
        } finally {
            receiver.close()
        }
    }

    @Test
    fun fileTransferPopulatesSpeedTelemetryAndTransfersMultipleFilesEndToEnd() {
        val dirA = Files.createTempDirectory("ec0-w2-xfer-a").toFile()
        val dirB = Files.createTempDirectory("ec0-w2-xfer-b").toFile()
        val nodeA = Ec0EngineNode(
            localIdentity = Ed25519Identity.generate(),
            displayName = "Desktop-Xfer",
            listenPort = 0,
            pinStore = InMemoryPinStore(),
            downloadDir = dirA,
        )
        val nodeB = Ec0EngineNode(
            localIdentity = Ed25519Identity.generate(),
            displayName = "Phone-Xfer",
            listenPort = 0,
            pinStore = InMemoryPinStore(),
            downloadDir = dirB,
        )
        try {
            nodeB.startServer(startMdns = false)
            val qr = nodeB.generatePairingQr(ips = listOf("127.0.0.1"))
            nodeA.pairAndConnectWithQrUri(qr.toUri())

            val srcDir = File(dirA, "batch").apply { mkdirs() }
            val f1 = File(srcDir, "one.bin").apply { writeBytes(ByteArray(96 * 1024) { (it % 251).toByte() }) }
            val f2 = File(srcDir, "two.bin").apply { writeBytes(ByteArray(128 * 1024) { ((it * 7) % 251).toByte() }) }
            val f3 = File(srcDir, "three.bin").apply { writeBytes(ByteArray(64 * 1024) { ((it * 13) % 251).toByte() }) }

            val offer = nodeA.sendFileOrDirectory(nodeB.localIdentity.deviceId, srcDir)
            val deadline = System.currentTimeMillis() + 10_000L
            var snap = nodeA.transfers.value[offer.transferId]
            while (System.currentTimeMillis() < deadline &&
                (snap == null || (snap.state != FileTransferState.COMPLETED && snap.state != FileTransferState.FAILED))
            ) {
                Thread.sleep(25)
                snap = nodeA.transfers.value[offer.transferId]
            }
            assertNotNull(snap, "Expected transfer progress snapshot for ${offer.transferId}")
            assertEquals(FileTransferState.COMPLETED, snap.state)
            assertEquals(f1.length() + f2.length() + f3.length(), snap.transferredBytes)
            assertTrue(snap.speedBytesPerSec >= 0L, "Snapshot must carry speedBytesPerSec telemetry")
            assertEquals(0L, snap.etaSeconds, "Completed transfer ETA should be 0s")

            val dstDir = File(dirB, "batch")
            assertContentEquals(f1.readBytes(), File(dstDir, "one.bin").readBytes())
            assertContentEquals(f2.readBytes(), File(dstDir, "two.bin").readBytes())
            assertContentEquals(f3.readBytes(), File(dstDir, "three.bin").readBytes())
        } finally {
            nodeA.close()
            nodeB.close()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun continuityOutboxQueuesDedupsExpiresAndRetainsFailedItemsOnDrain() {
        var fakeNow = 1_000L
        val outbox = ContinuityOutboxService(
            maxItems = 3,
            ttlMs = 60_000L,
            clockMs = { fakeNow },
        )
        val tmp1 = File.createTempFile("ec0-outbox-1", ".txt").apply { writeText("one") }
        val tmp2 = File.createTempFile("ec0-outbox-2", ".txt").apply { writeText("two") }
        try {
            assertTrue(outbox.enqueueFile(tmp1, "peerA"))
            assertFalse(outbox.enqueueFile(tmp1, "peerA"), "Duplicate enqueue must be ignored")
            assertTrue(outbox.enqueueUrl("https://example.com/a", "Tab A"))
            assertTrue(outbox.enqueueClipboard(ClipboardItem.text("clip-1")))
            assertEquals(3, outbox.pendingCount.value)

            assertTrue(outbox.enqueueFile(tmp2, "peerA"))
            assertEquals(3, outbox.pendingCount.value)

            val deliveredUrls = mutableListOf<String>()
            val delivered = outbox.drain(
                onFile = { _, _ -> false },
                onUrl = { url, _ -> deliveredUrls += url; true },
                onClipboard = { true },
            )
            assertEquals(2, delivered)
            assertEquals(listOf("https://example.com/a"), deliveredUrls)
            assertEquals(1, outbox.pendingCount.value, "Failed file send should stay queued for retry")

            fakeNow += 120_000L
            assertEquals(0, outbox.drain(onFile = { _, _ -> true }, onUrl = { _, _ -> true }, onClipboard = { true }))
            assertEquals(0, outbox.pendingCount.value)
        } finally {
            tmp1.delete()
            tmp2.delete()
        }
    }

    @Test
    fun gitHubReleaseCheckerComparesVersionsAndRejectsNonHttps() {
        val newerJson = """
            {
              "tag_name": "v0.3.0",
              "name": "ec0 v0.3.0",
              "html_url": "https://github.com/ARYAN007H/Ec0/releases/tag/v0.3.0",
              "published_at": "2026-12-08T12:00:00Z"
            }
        """.trimIndent()
        val update = GitHubReleaseChecker.evaluateReleaseJson(newerJson, currentVersion = "0.2.0")
        assertTrue(update is ReleaseCheckResult.UpdateAvailable)
        assertEquals("v0.3.0", update.release.tagName)
        assertEquals("0.3.0", update.release.normalizedVersion)

        val same = GitHubReleaseChecker.evaluateReleaseJson(newerJson, currentVersion = "0.3.0")
        assertTrue(same is ReleaseCheckResult.UpToDate)

        val insecureJson = """
            {
              "tag_name": "v0.4.0",
              "html_url": "http://evil.example.com/ec0.deb"
            }
        """.trimIndent()
        assertNull(GitHubReleaseChecker.parseReleaseJson(insecureJson), "Non-HTTPS release URL must be rejected")
    }

    @Test
    fun cliParsesCommandPaletteAndLinuxCapsReportUniversalControlBackend() {
        assertEquals(Ec0CliCommand.OpenCommandPalette, Ec0CliCommand.parse(arrayOf("--command-palette")))
        assertEquals(Ec0CliCommand.OpenCommandPalette, Ec0CliCommand.parse(arrayOf("--palette")))

        val waylandPortalCaps = LinuxSystemCapabilities(
            displayServer = LinuxDisplayServer.WAYLAND,
            hasWlClipboard = true,
            hasXclip = false,
            hasNotifySend = true,
            hasGdbus = true,
            hasAdb = true,
            hasScrcpy = true,
            hasCamDroidCli = false,
            v4l2DevicePath = "/dev/video10",
            v4l2DeviceReady = true,
            uinputWritable = true,
            hasYdotool = false,
            hasXdotool = false,
            hasFfmpeg = true,
            hasFfplay = true,
            hasPwCat = true,
            hasXdgDesktopPortal = true,
            hasInputCapturePortal = true,
            hasLibei = true,
        )
        assertTrue(waylandPortalCaps.universalControlBackendLabel.contains("InputCapture"))
        assertTrue(waylandPortalCaps.universalControlBackendLabel.contains("libei"))
    }

    @Test
    fun clipboardShelfPopulatesImageThumbnailAndRedactsSensitiveImages() {
        val shelf = ClipboardShelfManager()
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val sha = MessageDigest.getInstance("SHA-256").digest(fakePng).toHex()
        val normalImg = ClipboardItem(mime = "image/png", bytes = fakePng, sha256Hex = sha, isSensitive = false)
        val entry = shelf.recordItem(normalImg, sourceAlias = "Pixel", isRemote = true)
        assertNotNull(entry.imageBytesB64, "Non-sensitive image should populate thumbnail base64")

        val sensitiveImg = ClipboardItem(mime = "image/png", bytes = fakePng, sha256Hex = sha, isSensitive = true)
        val secretEntry = shelf.recordItem(sensitiveImg, sourceAlias = "Pixel", isRemote = true)
        assertNull(secretEntry.imageBytesB64, "Sensitive image must not cache unredacted thumbnail")
    }
}
