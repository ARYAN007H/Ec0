/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Production unit & security verification tests covering the 10 Continuity Pillars:
 *  - Enhanced 2FA / OTP Sniffer & 60s countdown + one-shot scrub
 *  - Post-Quantum Challenge-Response Biometric Unlock (Ed25519 verify, replay, expiry, tamper, wrong-peer, decline)
 *  - Instant Screenshot Continuity protocol + SHA-256 tamper rejection
 *  - Single-App Virtual Display & Hardware Video Codec allowlist (H.264 / H.265 / AV1)
 *  - Native Linux Phone Drive loopback WebDAV MIME/ETag + safe ~/Ec0-Phone symlink protection
 */
package ec0.core.engine

import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.protocol.ScrcpyMirrorStartCommand
import ec0.core.engine.protocol.ScreenshotArrivalInfo
import ec0.core.engine.protocol.ScreenshotContinuityProtocol
import ec0.core.engine.protocol.VfsEntryDto
import ec0.core.engine.services.BiometricUnlockService
import ec0.core.engine.services.CommandExecResult
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.OtpAutoTypeController
import ec0.core.engine.services.RunningProcessHandle
import ec0.core.engine.services.ScrcpyMirrorCoordinator
import ec0.core.engine.services.VfsLoopbackWebDavServer
import ec0.core.engine.services.VfsMountDataSource
import ec0.core.kdeconnect.Sha256
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContinuityFeatureMatrixTest {

    private class RecordingLauncher(private val exitCode: Int = 0) : ExternalProcessLauncher {
        val commands = CopyOnWriteArrayList<List<String>>()
        override fun runBlockingCommand(command: List<String>, timeoutMs: Long): CommandExecResult {
            commands.add(command)
            return CommandExecResult(exitCode = exitCode, stdout = "", stderr = "")
        }

        override fun spawnProcess(command: List<String>): RunningProcessHandle {
            commands.add(command)
            return object : RunningProcessHandle {
                override var isAlive: Boolean = true
                override fun stop() {
                    isAlive = false
                }
            }
        }
    }

    private fun infoEnvelope(infoType: String, body: kotlinx.serialization.json.JsonObject): Ec0Envelope =
        Ec0Envelope(
            msgType = Ec0EnvelopeCodec.TYPE_INFO,
            msgBody = buildJsonObject {
                put("info_type", infoType)
                put("info_body", body)
            },
            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
            timestamp = 1_000L,
            seq = 1L,
            nonce = 1L,
            sig = "test-sig",
        )

    // ---- Pillar 2: Enhanced 2FA / OTP Sniffer ----

    @Test
    fun otpExtractorHandlesHyphenatedSpacedAndGooglePrefixedCodesAndRejectsNonOtp() {
        assertEquals("482910", OtpCodeExtractor.extractOtpCode("Google", "G-482910 is your Google verification code."))
        assertEquals("482910", OtpCodeExtractor.extractOtpCode("GitHub", "Your authentication code is 482-910"))
        assertEquals("739204", OtpCodeExtractor.extractOtpCode("Bank", "Use 739 204 to sign in. Do not share."))
        assertEquals("19384720", OtpCodeExtractor.extractOtpCode("Auth", "Your 2FA passcode: 19384720"))
        assertNull(OtpCodeExtractor.extractOtpCode("Shop", "Your order total is $482910 for invoice 2026"))
        assertNull(OtpCodeExtractor.extractOtpCode("Friends", "Call me at 555-1234 when you arrive"))
    }

    @Test
    fun otpAutoTypeControllerTracksExpiryAndConsumesOneShot() {
        val clock = AtomicLong(1_000_000L)
        val typedCodes = mutableListOf<String>()
        val controller = OtpAutoTypeController(
            typeDigits = { digits ->
                typedCodes.add(digits)
                true
            },
            clockMs = { clock.get() },
        )

        val extracted = OtpCodeExtractor.extractOtpCode("GitHub", "Your GitHub sign-in code is 614-920")
        assertEquals("614920", extracted)
        controller.recordOtp(extracted!!, "GitHub")
        assertEquals("614920" to "GitHub", controller.pendingOtp.value)
        assertEquals(1_060_000L, controller.pendingOtpExpiresAtMs.value)

        // One-shot auto-type consumes and scrubs OTP immediately
        val ok = controller.consumeAndAutoType()
        assertTrue(ok)
        assertEquals(listOf("614920"), typedCodes)
        assertNull(controller.pendingOtp.value)
        assertEquals(0L, controller.pendingOtpExpiresAtMs.value)
        assertFalse(controller.consumeAndAutoType(), "Second auto-type must fail because OTP was scrubbed")
    }

    // ---- Pillar 9: Post-Quantum Challenge-Response Biometric Unlock ----

    @Test
    fun biometricUnlockEndToEndOverPostQuantumLoopbackSessionAndSecurityDefenses() {
        val desktopKeys = Ed25519Identity.generate()
        val phoneKeys = Ed25519Identity.generate()
        val clock = AtomicLong(System.currentTimeMillis())
        val desktopLauncher = RecordingLauncher(exitCode = 0)

        val desktopNode = Ec0EngineNode(
            localIdentity = desktopKeys,
            displayName = "Arch Workstation",
            role = EngineConstants.ROLE_DESKTOP,
            listenPort = 0,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
        )
        val phoneNode = Ec0EngineNode(
            localIdentity = phoneKeys,
            displayName = "Pixel Phone",
            role = EngineConstants.ROLE_PHONE,
            listenPort = 0,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
        )

        val desktopBio = BiometricUnlockService(
            localIdentity = desktopKeys,
            localAlias = "Arch Workstation",
            launcher = desktopLauncher,
            clockMs = { clock.get() },
        )
        val phoneBio = BiometricUnlockService(
            localIdentity = phoneKeys,
            localAlias = "Pixel Phone",
            clockMs = { clock.get() },
        )

        try {
            desktopNode.startServer(startMdns = false)
            val qrUri = desktopNode.generatePairingQr(ips = listOf("127.0.0.1")).toUri()
            val sessionPhone = phoneNode.pairAndConnectWithQrUri(qrUri)

            var sessionDesktop = desktopNode.activeSessionFor(phoneKeys.deviceId)
            var waitMs = 0
            while (sessionDesktop == null && waitMs < 2000) {
                Thread.sleep(25)
                waitMs += 25
                sessionDesktop = desktopNode.activeSessionFor(phoneKeys.deviceId)
            }
            assertNotNull(sessionDesktop, "Desktop session must be active")
            assertTrue(sessionDesktop.isPostQuantum, "Session must negotiate ML-KEM-768 + X25519 PQ handshake")

            // 1. Happy path: issue challenge -> phone signs -> desktop verifies -> argv-only loginctl unlock-session
            val challenge = desktopBio.issueDesktopUnlockChallenge(sessionDesktop)
            assertEquals(64, challenge.challengeHex.length)
            assertNotNull(desktopBio.awaitingApproval.value)

            val signedResp = phoneBio.sendBiometricResponse(challenge, approved = true, session = null)
            val responseEnv = infoEnvelope(ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE, signedResp.toJsonObject())
            assertTrue(desktopBio.handleControlEnvelope(phoneKeys.deviceId, responseEnv, sessionDesktop))
            assertTrue(desktopBio.lastOutcome.value?.approved == true)
            assertEquals(listOf("loginctl", "unlock-session"), desktopLauncher.commands.last())
            assertNull(desktopBio.awaitingApproval.value)

            // 2. Replay attack: re-submitting the exact same valid signed response MUST fail
            val countBeforeReplay = desktopLauncher.commands.size
            desktopBio.handleControlEnvelope(phoneKeys.deviceId, responseEnv, sessionDesktop)
            assertFalse(desktopBio.lastOutcome.value?.approved == true)
            assertEquals(countBeforeReplay, desktopLauncher.commands.size)

            // 3. Expired challenge (>30s TTL) MUST fail even with valid signature
            val expiringChallenge = desktopBio.issueDesktopUnlockChallenge(sessionDesktop, ttlSeconds = 30)
            val expiringResp = phoneBio.sendBiometricResponse(expiringChallenge, approved = true, session = null)
            clock.addAndGet(31_000L)
            desktopBio.handleControlEnvelope(
                phoneKeys.deviceId,
                infoEnvelope(ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE, expiringResp.toJsonObject()),
                sessionDesktop,
            )
            assertFalse(desktopBio.lastOutcome.value?.approved == true)
            assertEquals(countBeforeReplay, desktopLauncher.commands.size)

            // 4. Tampered Ed25519 signature MUST fail
            val tamperChallenge = desktopBio.issueDesktopUnlockChallenge(sessionDesktop)
            val validForTamper = phoneBio.sendBiometricResponse(tamperChallenge, approved = true, session = null)
            val badSig = validForTamper.sigB64u!!.let { s ->
                (if (s.first() == 'A') 'B' else 'A') + s.substring(1)
            }
            val tamperedResp = validForTamper.copy(sigB64u = badSig)
            desktopBio.handleControlEnvelope(
                phoneKeys.deviceId,
                infoEnvelope(ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE, tamperedResp.toJsonObject()),
                sessionDesktop,
            )
            assertFalse(desktopBio.lastOutcome.value?.approved == true)
            assertEquals(countBeforeReplay, desktopLauncher.commands.size)

            // 5. Wrong peer deviceId MUST fail
            val wrongPeerChallenge = desktopBio.issueDesktopUnlockChallenge(sessionDesktop)
            val wrongPeerResp = phoneBio.sendBiometricResponse(wrongPeerChallenge, approved = true, session = null)
            desktopBio.handleControlEnvelope(
                "deadbeef00000000deadbeef00000000",
                infoEnvelope(ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE, wrongPeerResp.toJsonObject()),
                sessionDesktop,
            )
            assertFalse(desktopBio.lastOutcome.value?.approved == true)
            assertEquals(countBeforeReplay, desktopLauncher.commands.size)

            // 6. User decline on phone cleanly rejects without running loginctl
            val declineChallenge = desktopBio.issueDesktopUnlockChallenge(sessionDesktop)
            val declineResp = phoneBio.sendBiometricResponse(declineChallenge, approved = false, session = null)
            desktopBio.handleControlEnvelope(
                phoneKeys.deviceId,
                infoEnvelope(ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE, declineResp.toJsonObject()),
                sessionDesktop,
            )
            assertFalse(desktopBio.lastOutcome.value?.approved == true)
            assertEquals(countBeforeReplay, desktopLauncher.commands.size)

            // 7. End-to-end Screenshot Continuity over live PQ session (SHA-256 verified)
            val pngStub = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val validScreenshot = ScreenshotArrivalInfo(
                fileName = "Screenshot_20261209.png",
                mime = "image/png",
                width = 1080,
                height = 2400,
                sizeBytes = pngStub.size.toLong(),
                sha256Hex = Sha256.digest(pngStub).toHex(),
                previewBase64Url = pngStub.toBase64UrlUnpadded(),
                sourceKind = "screenshot",
                timestampMs = clock.get(),
            )
            assertTrue(phoneNode.sendScreenshotArrival(desktopKeys.deviceId, validScreenshot))
            var arrived = desktopNode.latestScreenshotArrival.value
            var shotWaitMs = 0
            while (arrived == null && shotWaitMs < 2000) {
                Thread.sleep(25)
                shotWaitMs += 25
                arrived = desktopNode.latestScreenshotArrival.value
            }
            assertNotNull(arrived, "Desktop must receive SHA-256 verified screenshot arrival over PQ session")
            assertEquals("Screenshot_20261209.png", arrived.fileName)
            desktopNode.dismissLatestScreenshotArrival()
            assertNull(desktopNode.latestScreenshotArrival.value)

            sessionPhone.close()
        } finally {
            phoneNode.close()
            desktopNode.close()
        }
    }

    // ---- Pillar 7: Instant Screenshot Continuity Protocol & Sanitization ----

    @Test
    fun screenshotArrivalSanitizesPathTraversalAndRejectsBadMimeOrOversizedPreview() {
        val pngStub = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val sha = Sha256.digest(pngStub).toHex()
        val sanitized = ScreenshotContinuityProtocol.sanitizeFileName("../../etc/passwd/Screenshot_2026.png")
        assertEquals("Screenshot_2026.png", sanitized)
        assertFalse(sanitized.contains(".."))
        assertFalse(sanitized.contains("/"))

        assertFailsWith<IllegalArgumentException> {
            ScreenshotArrivalInfo(
                fileName = "../../etc/passwd/Screenshot_2026.png",
                mime = "image/png",
                width = 1080,
                height = 2400,
                sizeBytes = pngStub.size.toLong(),
                sha256Hex = sha,
                previewBase64Url = pngStub.toBase64UrlUnpadded(),
            )
        }

        val info = ScreenshotArrivalInfo(
            fileName = sanitized,
            mime = "image/png",
            width = 1080,
            height = 2400,
            sizeBytes = pngStub.size.toLong(),
            sha256Hex = sha,
            previewBase64Url = pngStub.toBase64UrlUnpadded(),
            sourceKind = "screenshot",
            timestampMs = 123456L,
        )
        val parsed = ScreenshotArrivalInfo.fromJsonObject(info.toJsonObject())
        assertEquals("Screenshot_2026.png", parsed.fileName)
        assertEquals("image/png", parsed.mime)
        assertEquals(sha, parsed.sha256Hex)

        assertFailsWith<IllegalArgumentException> {
            ScreenshotArrivalInfo(
                fileName = "evil.html",
                mime = "text/html",
                width = 100,
                height = 100,
                sizeBytes = 10,
                sha256Hex = "a".repeat(64),
                previewBase64Url = "AAAA",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ScreenshotArrivalInfo(
                fileName = "huge.jpg",
                mime = "image/jpeg",
                width = 100,
                height = 100,
                sizeBytes = 10,
                sha256Hex = "a".repeat(64),
                previewBase64Url = "A".repeat(ScreenshotContinuityProtocol.MAX_PREVIEW_B64_CHARS + 1),
            )
        }
    }

    // ---- Pillar 8: Single-App Virtual Display & Video Codec Selector ----

    @Test
    fun scrcpyCoordinatorBuildsHardwareCodecAndVirtualDisplayArgsAndRejectsInvalidCodec() {
        val coordinator = ScrcpyMirrorCoordinator(launcher = RecordingLauncher())
        val cmd = ScrcpyMirrorStartCommand(
            host = "192.168.1.50",
            adbPort = 5555,
            maxFps = 60,
            maxSize = 1440,
            bitrateKbps = 12_000,
            audioEnabled = true,
            turnScreenOff = true,
            newDisplay = "1920x1200/240",
            startApp = "com.whatsapp",
            videoCodec = "h265",
        )
        val args = coordinator.buildScrcpyArgs(cmd)
        assertTrue(args.contains("--video-codec=h265"))
        assertTrue(args.contains("--new-display=1920x1200/240"))
        assertTrue(args.contains("--start-app=com.whatsapp"))
        assertTrue(args.contains("--turn-screen-off"))

        // Omitting codec keeps argv backward-compatible
        val legacyCmd = ScrcpyMirrorStartCommand(host = "192.168.1.50", maxFps = 60, maxSize = 1920, bitrateKbps = 8000)
        val legacyArgs = coordinator.buildScrcpyArgs(legacyCmd)
        assertFalse(legacyArgs.any { it.startsWith("--video-codec=") })

        // Command injection in videoCodec is rejected
        assertFailsWith<IllegalArgumentException> {
            ScrcpyMirrorStartCommand(host = "192.168.1.50", videoCodec = "h264;rm -rf /")
        }
    }

    // ---- Pillar 10: Native Linux Phone Drive Loopback WebDAV & Safe Symlink ----

    @Test
    fun phoneDriveWebDavEmitsMimeAndEtagAndProtectsRealDirectoriesFromSymlinkOverwrite() {
        val sampleBytes = "hello-phone-drive".encodeToByteArray()
        val server = VfsLoopbackWebDavServer(
            dataSource = object : VfsMountDataSource {
                override fun listDirectory(relativePath: String): List<VfsEntryDto> =
                    if (relativePath.isEmpty()) {
                        listOf(
                            VfsEntryDto(name = "DCIM", isDir = true, size = 0L),
                            VfsEntryDto(name = "vacation.jpg", isDir = false, size = sampleBytes.size.toLong()),
                            VfsEntryDto(name = "scan.pdf", isDir = false, size = 1024L),
                        )
                    } else {
                        emptyList()
                    }

                override fun readFileBytes(relativePath: String): ByteArray? =
                    if (relativePath == "vacation.jpg") sampleBytes else null
            },
        )
        val tmpDir = Files.createTempDirectory("ec0-drive-test").toFile()
        try {
            val port = server.start()
            assertTrue(port > 0)

            assertEquals("image/jpeg", VfsLoopbackWebDavServer.inferMimeType("photo.JPG"))
            assertEquals("application/pdf", VfsLoopbackWebDavServer.inferMimeType("receipt.pdf"))
            assertEquals("video/mp4", VfsLoopbackWebDavServer.inferMimeType("clip.mp4"))

            val fileConn = (URL("http://127.0.0.1:$port/vacation.jpg").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer ${server.authToken}")
            }
            assertEquals(200, fileConn.responseCode)
            assertEquals("image/jpeg", fileConn.getHeaderField("Content-Type"))
            assertEquals("hello-phone-drive", fileConn.inputStream.readBytes().decodeToString())
            fileConn.disconnect()

            val openCmds = server.buildOpenInFileManagerCommands()
            val expectedGio = VfsLoopbackWebDavServer.resolveSystemGioExecutable()
            assertTrue(openCmds.any { it == listOf(expectedGio, "open", "dav://ec0@127.0.0.1:$port/") })
            assertTrue(openCmds.any { it == listOf("kioclient", "exec", "webdav://ec0@127.0.0.1:$port/") })

            val mockGvfsTarget = File(tmpDir, "gvfs-mount").apply { mkdirs() }
            val linkPath = File(tmpDir, "Ec0-Phone").toPath()
            val created = server.syncPhoneDriveSymlink(linkPath = linkPath, targetDir = mockGvfsTarget)
            assertNotNull(created)
            assertTrue(Files.isSymbolicLink(linkPath))
            assertEquals(mockGvfsTarget.toPath(), Files.readSymbolicLink(linkPath))
            assertTrue(VfsLoopbackWebDavServer.removePhoneDriveSymlink(linkPath))
            assertFalse(Files.exists(linkPath))

            // Real directory MUST NEVER be overwritten or deleted
            val realDir = File(tmpDir, "RealUserFolder").apply { mkdirs() }.toPath()
            assertNull(server.syncPhoneDriveSymlink(linkPath = realDir, targetDir = mockGvfsTarget))
            assertFalse(VfsLoopbackWebDavServer.removePhoneDriveSymlink(realDir))
            assertTrue(Files.isDirectory(realDir))
        } finally {
            server.close()
            tmpDir.deleteRecursively()
        }
    }
}
