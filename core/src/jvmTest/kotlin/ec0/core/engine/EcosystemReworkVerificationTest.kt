/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * End-to-end verification tests for the Ec0 Ecosystem Rework:
 *   - Encrypted TCP Bulk Data Plane (AEAD + HKDF + one-shot ticket enforcement)
 *   - FileTransferService streaming over the Bulk Data Plane with SHA-256 verification
 *   - Disk-backed VfsDesktopService download streaming & overflow cap protection
 *   - Real Linux busctl --json=short scalar MPRIS2 parsing & dynamic player scoring
 *   - LocalSend UDP self-discovery exclusion by local NIC IP & fingerprint
 *   - Wireless ADB mDNS discovery parsing & pairing validation
 *   - Safe pkexec /dev/uinput udev+ACL setup command generation
 */
package ec0.core.engine

import ec0.core.engine.linux.UinputSetupHelper
import ec0.core.engine.protocol.FileTransferProtocol
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.MediaPlaybackState
import ec0.core.engine.protocol.VfsProtocol
import ec0.core.engine.services.CommandExecutionResult
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.FileTransferService
import ec0.core.engine.services.MprisDesktopMediaSource
import ec0.core.engine.services.MprisParser
import ec0.core.engine.services.RunningProcessHandle
import ec0.core.engine.services.ScrcpyMirrorCoordinator
import ec0.core.engine.services.Sha256FileHasher
import ec0.core.engine.services.VfsDesktopService
import ec0.core.engine.transport.BulkDataPlaneClient
import ec0.core.engine.transport.BulkDataPlaneServer
import ec0.core.engine.transport.BulkStreamFrame
import ec0.core.localsend.client.LocalsendUdpDiscovery
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EcosystemReworkVerificationTest {

    @Test
    fun bulkDataPlaneTransfersMultiMegabytePayloadWithAeadAndRejectsBadTicket() {
        val sessionPrk = ByteArray(32) { (it * 7 + 3).toByte() }
        val sessionId32 = ByteArray(32) { (it + 11).toByte() }
        val transferId = "tx-bulk-01"

        val receivedFrames = CopyOnWriteArrayList<BulkStreamFrame>()
        val doneLatch = CountDownLatch(3)

        BulkDataPlaneServer().use { server ->
            val ticketPair = server.issueTicket(
                transferId = transferId,
                sessionPrk = sessionPrk,
                sessionId32 = sessionId32,
                onFrame = { frame ->
                    receivedFrames.add(frame)
                    doneLatch.countDown()
                },
            )
            assertNotNull(ticketPair)
            val (port, tokenHex) = ticketPair

            // 1. Invalid token must be rejected immediately.
            val badToken = "00112233445566778899aabbccddeeff"
            assertFailsWith<IOException> {
                BulkDataPlaneClient.connect(
                    host = "127.0.0.1",
                    port = port,
                    transferId = transferId,
                    tokenHex = badToken,
                    sessionPrk = sessionPrk,
                    sessionId32 = sessionId32,
                ).close()
            }

            // 2. Valid one-shot ticket transfers 3 x 1 MiB chunks cleanly.
            val chunkPayload = ByteArray(1024 * 1024) { (it % 251).toByte() }
            val chunkHash = Sha256FileHasher.sha256Bytes(chunkPayload)
            BulkDataPlaneClient.connect(
                host = "127.0.0.1",
                port = port,
                transferId = transferId,
                tokenHex = tokenHex,
                sessionPrk = sessionPrk,
                sessionId32 = sessionId32,
            ).use { client ->
                for (i in 0 until 3) {
                    client.sendFrame(
                        BulkStreamFrame(
                            streamId = 7,
                            chunkIndex = i,
                            flags = if (i == 2) BulkStreamFrame.FLAG_FINAL_CHUNK else BulkStreamFrame.FLAG_DATA,
                            sha256 = chunkHash,
                            payload = chunkPayload,
                        ),
                    )
                }
                client.finishCleanly()
            }

            assertTrue(doneLatch.await(10, TimeUnit.SECONDS), "All 3 bulk frames should arrive")
            assertEquals(3, receivedFrames.size)
            assertEquals(0, receivedFrames[0].chunkIndex)
            assertEquals(2, receivedFrames[2].chunkIndex)
            assertEquals(BulkStreamFrame.FLAG_FINAL_CHUNK, receivedFrames[2].flags)
            assertTrue(receivedFrames[0].payload.contentEquals(chunkPayload))

            // 3. Replaying the same one-shot token must be rejected.
            assertFailsWith<IOException> {
                BulkDataPlaneClient.connect(
                    host = "127.0.0.1",
                    port = port,
                    transferId = transferId,
                    tokenHex = tokenHex,
                    sessionPrk = sessionPrk,
                    sessionId32 = sessionId32,
                ).close()
            }
        }
    }

    private fun cmdEnv(cmdType: String, cmdBody: JsonObject): Ec0Envelope = Ec0Envelope(
        msgType = Ec0EnvelopeCodec.TYPE_CMD,
        msgBody = buildJsonObject {
            put("cmd_type", cmdType)
            put("cmd_body", cmdBody)
        },
        timestamp = 1L,
        seq = 1L,
        nonce = 1L,
        sig = "test-sig",
    )

    private fun infoEnv(infoType: String, infoBody: JsonObject): Ec0Envelope = Ec0Envelope(
        msgType = Ec0EnvelopeCodec.TYPE_INFO,
        msgBody = buildJsonObject {
            put("info_type", infoType)
            put("info_body", infoBody)
        },
        timestamp = 1L,
        seq = 1L,
        nonce = 1L,
        sig = "test-sig",
    )

    @Test
    fun fileTransferServiceStreamsViaBulkDataPlaneEndToEndWithSha256Verification() {
        val tempDir = Files.createTempDirectory("ec0-bulk-e2e")
        val srcFile = tempDir.resolve("payload-3mb.bin")
        val recvDir = tempDir.resolve("downloads")
        Files.createDirectories(recvDir)

        val payload = ByteArray(3 * 1024 * 1024 + 137)
        SecureRandom().nextBytes(payload)
        Files.write(srcFile, payload)
        val expectedSha256 = Sha256FileHasher.sha256Hex(payload)

        val sessionPrk = ByteArray(32) { (it * 13 + 5).toByte() }
        val sessionId32 = ByteArray(32) { (it + 29).toByte() }
        val asyncExec = Executors.newCachedThreadPool()

        lateinit var senderSvc: FileTransferService
        lateinit var receiverSvc: FileTransferService

        val bulkServer = BulkDataPlaneServer()
        try {
            lateinit var senderTransport: FileTransferService.OutboundTransport
            lateinit var receiverTransport: FileTransferService.OutboundTransport

            receiverTransport = object : FileTransferService.OutboundTransport {
                override fun sendCmd(cmdType: String, cmdBody: JsonObject) {
                    senderSvc.handleControlEnvelope(cmdEnv(cmdType, cmdBody), senderTransport)
                }

                override fun sendInfo(infoType: String, infoBody: JsonObject) {
                    senderSvc.handleControlEnvelope(infoEnv(infoType, infoBody), senderTransport)
                }

                override fun sendChunk(frame: BulkStreamFrame) {
                    senderSvc.handleBulkChunk(frame, senderTransport)
                }

                override fun negotiateBulkReceiver(transferId: String, onFrame: (BulkStreamFrame) -> Unit): Pair<Int, String>? {
                    return bulkServer.issueTicket(
                        transferId = transferId,
                        sessionPrk = sessionPrk,
                        sessionId32 = sessionId32,
                        onFrame = onFrame,
                    )
                }
            }

            senderTransport = object : FileTransferService.OutboundTransport {
                override fun sendCmd(cmdType: String, cmdBody: JsonObject) {
                    receiverSvc.handleControlEnvelope(cmdEnv(cmdType, cmdBody), receiverTransport)
                }

                override fun sendInfo(infoType: String, infoBody: JsonObject) {
                    receiverSvc.handleControlEnvelope(infoEnv(infoType, infoBody), receiverTransport)
                }

                override fun sendChunk(frame: BulkStreamFrame) {
                    error("Should use BulkDataPlaneClient, not WebSocket fallback")
                }

                override fun openBulkSender(transferId: String, bulkPort: Int, bulkToken: String): BulkDataPlaneClient {
                    return BulkDataPlaneClient.connect(
                        host = "127.0.0.1",
                        port = bulkPort,
                        transferId = transferId,
                        tokenHex = bulkToken,
                        sessionPrk = sessionPrk,
                        sessionId32 = sessionId32,
                    )
                }

                override fun runAsyncTransfer(task: () -> Unit) {
                    asyncExec.execute(task)
                }
            }

            senderSvc = FileTransferService(
                downloadDir = tempDir.resolve("sender-recv").toFile(),
                defaultChunkSize = FileTransferService.FAST_LAN_CHUNK_BYTES,
                autoAcceptIncomingOffers = true,
            )
            receiverSvc = FileTransferService(
                downloadDir = recvDir.toFile(),
                defaultChunkSize = FileTransferService.FAST_LAN_CHUNK_BYTES,
                autoAcceptIncomingOffers = true,
            )

            val offer = senderSvc.registerOutgoingOffer(listOf(srcFile.toFile() to "payload-3mb.bin"))
            senderTransport.sendCmd(FileTransferProtocol.CMD_FILE_OFFER, offer.toJsonObject())

            val deadline = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < deadline) {
                val recvState = receiverSvc.transfers.value[offer.transferId]
                val sendState = senderSvc.transfers.value[offer.transferId]
                if (recvState?.state == FileTransferState.COMPLETED && sendState?.state == FileTransferState.COMPLETED) {
                    break
                }
                Thread.sleep(25)
            }

            val recvState = receiverSvc.transfers.value[offer.transferId]
            val sendState = senderSvc.transfers.value[offer.transferId]
            assertNotNull(recvState)
            assertNotNull(sendState)
            assertEquals(FileTransferState.COMPLETED, recvState.state, "Receiver transfer failed: ${recvState.failureReason}")
            assertEquals(FileTransferState.COMPLETED, sendState.state, "Sender transfer failed: ${sendState.failureReason}")
            assertFalse(recvState.isOutgoing)

            val savedFile = recvDir.resolve("payload-3mb.bin")
            assertTrue(Files.exists(savedFile))
            assertEquals(payload.size.toLong(), Files.size(savedFile))
            assertEquals(expectedSha256, Sha256FileHasher.sha256Hex(savedFile.toFile()))
        } finally {
            bulkServer.close()
            asyncExec.shutdownNow()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun vfsDesktopServiceStreamsDirectlyToDiskAndEnforcesSizeCap() {
        val tempDir = Files.createTempDirectory("ec0-vfs-disk")
        try {
            val svc = VfsDesktopService(
                destinationDir = tempDir,
                maxDownloadBytes = 2048L,
            )
            svc.download({ _, _ -> }, "/DCIM/photo.jpg")

            val part1 = ByteArray(1000) { 0x41 }
            val part2 = ByteArray(500) { 0x42 }
            val env1 = infoEnv(
                infoType = VfsProtocol.INFO_VFS_CHUNK,
                infoBody = buildJsonObject {
                    put("offset", 0L)
                    put("buffer_b64", Base64.getEncoder().encodeToString(part1))
                    put("eof", false)
                },
            )
            val env2 = infoEnv(
                infoType = VfsProtocol.INFO_VFS_CHUNK,
                infoBody = buildJsonObject {
                    put("offset", 1000L)
                    put("buffer_b64", Base64.getEncoder().encodeToString(part2))
                    put("eof", true)
                },
            )

            assertTrue(svc.handleControlEnvelope(env1))
            assertTrue(svc.handleControlEnvelope(env2))

            val savedPath = svc.lastDownloadedPath.value
            assertNotNull(savedPath)
            val savedBytes = Files.readAllBytes(java.nio.file.Path.of(savedPath))
            assertEquals(1500, savedBytes.size)
            assertEquals(0x41.toByte(), savedBytes[0])
            assertEquals(0x42.toByte(), savedBytes[1000])

            // Now verify size cap overflow aborts cleanly with an error instead of writing > maxDownloadBytes.
            svc.download({ _, _ -> }, "/DCIM/huge.bin")
            val hugeChunk = ByteArray(3000) { 0x55 }
            val envHuge = infoEnv(
                infoType = VfsProtocol.INFO_VFS_CHUNK,
                infoBody = buildJsonObject {
                    put("offset", 0L)
                    put("buffer_b64", Base64.getEncoder().encodeToString(hugeChunk))
                    put("eof", true)
                },
            )
            assertTrue(svc.handleControlEnvelope(envHuge))
            assertNotNull(svc.error.value)
            assertFalse(Files.exists(tempDir.resolve("huge.bin")))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun mprisParserHandlesRealBusctlScalarJsonAndFriendlyNames() {
        // Real Linux systemd `busctl --user get-property ... --json=short` scalar shapes
        assertEquals("Playing", MprisParser.parseStringProperty("""{"type":"s","data":"Playing"}"""))
        assertEquals(123456000L, MprisParser.parseInt64Property("""{"type":"x","data":123456000}"""))

        val realMetadata = """
            {"type":"a{sv}","data":{
              "xesam:title":{"type":"s","data":"Interstellar Main Theme"},
              "xesam:artist":{"type":"as","data":["Hans Zimmer"]},
              "xesam:album":{"type":"s","data":"Interstellar OST"},
              "mpris:length":{"type":"x","data":285000000}
            }}
        """.trimIndent()
        val parsed = MprisParser.parseMetadata(realMetadata)
        assertEquals("Interstellar Main Theme", parsed["xesam:title"])
        assertEquals("Hans Zimmer", parsed["xesam:artist"])
        assertEquals("Interstellar OST", parsed["xesam:album"])
        assertEquals("285000000", parsed["mpris:length"])

        // Friendly browser name stripping while keeping simple names like "vlc" untouched
        assertEquals("Brave", MprisParser.formatFriendlyPlayerName("org.mpris.MediaPlayer2.brave.instance2627"))
        assertEquals("Firefox", MprisParser.formatFriendlyPlayerName("org.mpris.MediaPlayer2.firefox.instance998"))
        assertEquals("vlc", MprisParser.formatFriendlyPlayerName("org.mpris.MediaPlayer2.vlc"))
    }

    @Test
    fun mprisDesktopMediaSourceScoresActivePlayerOverIdleBrowserAndClearsStopped() {
        var braveStatus = """{"type":"s","data":"Stopped"}"""
        var spotifyStatus = """{"type":"s","data":"Playing"}"""
        var spotifyMeta = """{"type":"a{sv}","data":{"xesam:title":{"type":"s","data":"Time"},"xesam:artist":{"type":"as","data":["Pink Floyd"]}}}"""

        val fakeLauncher = object : ExternalProcessLauncher {
            override fun runBlockingCommand(command: List<String>, timeoutMs: Long): CommandExecutionResult {
                return when {
                    command.contains("list") -> CommandExecutionResult(
                        0,
                        """
                        org.mpris.MediaPlayer2.brave.instance2627 2627 brave aryan
                        org.mpris.MediaPlayer2.spotify 4410 spotify aryan
                        """.trimIndent(),
                        "",
                    )
                    command.contains("org.mpris.MediaPlayer2.brave.instance2627") && command.contains("PlaybackStatus") ->
                        CommandExecutionResult(0, braveStatus, "")
                    command.contains("org.mpris.MediaPlayer2.brave.instance2627") && command.contains("Metadata") ->
                        CommandExecutionResult(0, """{"type":"a{sv}","data":{}}""", "")
                    command.contains("org.mpris.MediaPlayer2.spotify") && command.contains("PlaybackStatus") ->
                        CommandExecutionResult(0, spotifyStatus, "")
                    command.contains("org.mpris.MediaPlayer2.spotify") && command.contains("Metadata") ->
                        CommandExecutionResult(0, spotifyMeta, "")
                    else -> CommandExecutionResult(0, """{"type":"x","data":0}""", "")
                }
            }

            override fun spawnProcess(command: List<String>): RunningProcessHandle =
                error("Not used in MPRIS test")
        }

        val source = MprisDesktopMediaSource(launcher = fakeLauncher)
        val first = source.poll()
        assertNotNull(first)
        assertEquals("spotify", first.playerName)
        assertEquals("Time", first.title)
        assertEquals(MediaPlaybackState.PLAYING, first.state)

        // When all players stop with empty metadata, stale "Unknown title" must clear to null.
        spotifyStatus = """{"type":"s","data":"Stopped"}"""
        spotifyMeta = """{"type":"a{sv}","data":{}}"""
        val cleared = source.poll()
        assertNull(cleared)
        assertNull(source.mediaSession.value)
    }

    @Test
    fun localsendUdpDiscoveryFiltersLocalNicAddressesAndOwnFingerprint() {
        val localIps = setOf("127.0.0.1", "192.168.1.42", "fe80::1")

        assertTrue(
            LocalsendUdpDiscovery.shouldIgnorePacket(
                senderHostAddress = "192.168.1.42",
                msgFingerprint = "different-fp",
                ownFingerprint = "own-fp",
                localAddresses = localIps,
            ),
        )
        assertTrue(
            LocalsendUdpDiscovery.shouldIgnorePacket(
                senderHostAddress = "fe80::1%wlan0",
                msgFingerprint = "different-fp",
                ownFingerprint = "own-fp",
                localAddresses = localIps,
            ),
        )
        assertTrue(
            LocalsendUdpDiscovery.shouldIgnorePacket(
                senderHostAddress = "192.168.1.99",
                msgFingerprint = "own-fp",
                ownFingerprint = "own-fp",
                localAddresses = localIps,
            ),
        )
        assertFalse(
            LocalsendUdpDiscovery.shouldIgnorePacket(
                senderHostAddress = "192.168.1.99",
                msgFingerprint = "peer-fp",
                ownFingerprint = "own-fp",
                localAddresses = localIps,
            ),
        )
    }

    @Test
    fun scrcpyMirrorCoordinatorParsesWirelessAdbMdnsAndPairsSafely() {
        val mdnsOut = """
            List of discovered mdns services
            adb-CPH2639-xyz	_adb-tls-pairing._tcp	192.168.1.77:37111
            adb-CPH2639-abc	_adb-tls-connect._tcp	192.168.1.77:41829
            adb-OtherPhone	_adb-tls-connect._tcp	192.168.1.88:42001
        """.trimIndent()

        assertEquals(
            "192.168.1.77:41829",
            ScrcpyMirrorCoordinator.parseMdnsAdbConnectEndpoint(mdnsOut, peerIp = "192.168.1.77"),
        )
        assertEquals(
            "192.168.1.88:42001",
            ScrcpyMirrorCoordinator.parseMdnsAdbConnectEndpoint(mdnsOut, peerIp = "192.168.1.88"),
        )

        val pairedArgs = mutableListOf<List<String>>()
        val coord = ScrcpyMirrorCoordinator(
            launcher = object : ExternalProcessLauncher {
                override fun runBlockingCommand(command: List<String>, timeoutMs: Long): CommandExecutionResult {
                    pairedArgs.add(command)
                    return CommandExecutionResult(0, "Successfully paired to 192.168.1.77:37111 [guid=adb-1]", "")
                }

                override fun spawnProcess(command: List<String>): RunningProcessHandle = error("unused")
            },
        )

        // Rejects shell injection or bad codes before executing adb
        assertFalse(coord.pairWirelessAdb("192.168.1.77:37111; rm -rf /", "123456").first)
        assertFalse(coord.pairWirelessAdb("192.168.1.77:37111", "12ab56").first)
        assertTrue(pairedArgs.isEmpty())

        // Valid IP:port + 6-digit code succeeds
        val (ok, msg) = coord.pairWirelessAdb("192.168.1.77:37111", "482910")
        assertTrue(ok, msg)
        assertEquals(listOf("adb", "pair", "192.168.1.77:37111", "482910"), pairedArgs.single())
    }

    @Test
    fun uinputSetupHelperBuildsSafePkexecCommandAndRejectsUnsafeUsernames() {
        val cmd = UinputSetupHelper.buildPkexecSetupCommand("aryan")
        assertNotNull(cmd)
        assertEquals("pkexec", cmd[0])
        assertEquals("sh", cmd[1])
        assertEquals("-c", cmd[2])
        assertTrue(cmd[3].contains("/etc/udev/rules.d/99-ec0-uinput.rules"))
        assertTrue(cmd[3].contains("setfacl -m u:aryan:rw /dev/uinput"))

        assertNull(UinputSetupHelper.buildPkexecSetupCommand("aryan; id"))
        assertNull(UinputSetupHelper.buildPkexecSetupCommand(""))
        assertNull(UinputSetupHelper.buildPkexecSetupCommand("../root"))
    }
}
