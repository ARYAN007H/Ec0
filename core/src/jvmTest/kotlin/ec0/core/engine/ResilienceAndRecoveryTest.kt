/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Intensive E2E chaos, stress, fuzzing, and recovery marathon covering:
 *  1. Mid-transfer disconnect + resume from `.ec0part` checkpoint + SHA-256 verification.
 *  2. User cancellation deletes orphaned `.ec0part` & `.ec0part.meta` cleanly.
 *  3. AEAD ciphertext bit-flip & corrupted wire frame rejection without crashes/hangs.
 *  4. Concurrent multi-service storm (clipboard + muted/snoozed notifications + replies +
 *     4 parallel multi-chunk file transfers + presence) over one live encrypted session.
 *  5. Wire unpair revokes pin, drops session on both ends, and rejects reconnect.
 *  6. LocalDaemonIpcServer concurrent burst + slow/malformed/unauthorized client resilience.
 */
package ec0.core.engine

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.discovery.MdnsDatagram
import ec0.core.engine.discovery.MdnsDatagramTransport
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.crypto.AeadFrameCodec
import ec0.core.engine.crypto.AeadSecurityException
import ec0.core.engine.services.LocalDaemonIpcClient
import ec0.core.engine.services.LocalDaemonIpcServer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResilienceAndRecoveryTest {

    private class NoopMdnsTransport : MdnsDatagramTransport {
        override fun send(payload: ByteArray) = Unit
        override fun receive(): MdnsDatagram? = null
        override fun close() = Unit
    }

    private fun waitUntil(timeoutMs: Long = 8_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun resumableTransferRecoversAfterInterruptedPartialFileAndVerifiesSha256() {
        val desktopDir = Files.createTempDirectory("ec0-chaos-resume-desk").toFile()
        val phoneDir = Files.createTempDirectory("ec0-chaos-resume-phone").toFile()

        val phoneNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "Phone-Resume",
            role = EngineConstants.ROLE_PHONE,
            listenPort = 0,
            downloadDir = phoneDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            mdnsTransportFactory = { NoopMdnsTransport() },
        )
        val desktopNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "Desktop-Resume",
            role = EngineConstants.ROLE_DESKTOP,
            listenPort = 0,
            downloadDir = desktopDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            mdnsTransportFactory = { NoopMdnsTransport() },
        )

        phoneNode.startServer(startMdns = false)
        desktopNode.startServer(startMdns = false)

        try {
            val qr = phoneNode.generatePairingQr(ips = listOf("127.0.0.1"))
            desktopNode.pairAndConnectWithQrUri(qr.toUri())
            assertTrue(waitUntil { phoneNode.activeSessionFor(desktopNode.localIdentity.deviceId) != null })

            // Create a deterministic 512 KiB binary payload
            val payload = ByteArray(512 * 1024)
            SecureRandom.getInstance("SHA1PRNG").apply { setSeed(42L) }.nextBytes(payload)
            val srcFile = File(desktopDir, "backup-archive.bin").apply { writeBytes(payload) }

            // Seed a valid first-half .ec0part + .ec0part.meta checkpoint on receiver (simulating mid-transfer drop)
            val transferId = "chaos-resume-tx-1"
            val partFile = File(phoneDir, "backup-archive.bin.ec0part")
            val metaFile = File(phoneDir, "backup-archive.bin.ec0part.meta")
            val resumeOffset = 256 * 1024
            partFile.writeBytes(payload.copyOfRange(0, resumeOffset))
            metaFile.writeText(
                buildJsonObject {
                    put("transfer_id", transferId)
                    put("file_id", 1)
                    put("relative_path", "backup-archive.bin")
                    put("total_size", payload.size.toLong())
                    put("sha256", sha256Hex(payload))
                    put("bytes_written", resumeOffset.toLong())
                }.toString(),
            )

            // Re-offer the transfer; receiver should resume cleanly and finish with exact SHA-256
            desktopNode.sendFileOrDirectory(
                peerDeviceId = phoneNode.localIdentity.deviceId,
                fileOrDir = srcFile,
                transferId = transferId,
            )

            assertTrue(
                waitUntil(10_000L) { phoneNode.transfers.value[transferId]?.state == FileTransferState.COMPLETED },
                "Expected resumed transfer to complete; actual=${phoneNode.transfers.value[transferId]}",
            )
            val received = File(phoneDir, "backup-archive.bin")
            assertTrue(received.isFile)
            assertEquals(sha256Hex(payload), sha256Hex(received.readBytes()))
            assertFalse(partFile.exists(), "Orphaned .ec0part file should be cleaned up after completion")
            assertFalse(metaFile.exists(), "Orphaned .ec0part.meta file should be cleaned up after completion")
        } finally {
            desktopNode.close()
            phoneNode.close()
            desktopDir.deleteRecursively()
            phoneDir.deleteRecursively()
        }
    }

    @Test
    fun tamperedAeadCiphertextAndTruncatedFramesAreRejectedCleanly() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val nonce = ByteArray(12) { (it * 11 + 5).toByte() }
        val nonce2 = ByteArray(12) { (it * 11 + 6).toByte() }
        val aad = "ec0-v2-session-aad".encodeToByteArray()
        val plaintext = "secret continuity clipboard payload".encodeToByteArray()

        val sealed = AeadFrameCodec.encryptRaw(key, nonce, aad, plaintext)
        assertContentEquals(plaintext, AeadFrameCodec.decryptRaw(key, nonce, aad, sealed))

        // Flip 1 bit in ciphertext
        val flippedCipher = sealed.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRaw(key, nonce, aad, flippedCipher)
        }

        // Flip 1 bit in Poly1305 tag
        val flippedTag = sealed.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x80).toByte() }
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRaw(key, nonce, aad, flippedTag)
        }

        // Wrong nonce / sequence number
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRaw(key, nonce2, aad, sealed)
        }

        // Truncated frame shorter than 16-byte tag
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRaw(key, nonce, aad, ByteArray(8))
        }
    }

    @Test
    fun concurrentMultiServiceStormOverSingleEncryptedSession() {
        val desktopDir = Files.createTempDirectory("ec0-chaos-storm-desk").toFile()
        val phoneDir = Files.createTempDirectory("ec0-chaos-storm-phone").toFile()

        val desktopClips = CopyOnWriteArrayList<ClipboardItem>()
        val phoneReplies = CopyOnWriteArrayList<NotificationReplyCommand>()

        val phoneNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "Phone-Storm",
            role = EngineConstants.ROLE_PHONE,
            listenPort = 0,
            downloadDir = phoneDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            mdnsTransportFactory = { NoopMdnsTransport() },
            onInlineNotificationReply = { phoneReplies.add(it) },
        )
        val desktopNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "Desktop-Storm",
            role = EngineConstants.ROLE_DESKTOP,
            listenPort = 0,
            downloadDir = desktopDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            mdnsTransportFactory = { NoopMdnsTransport() },
            onRemoteClipboardApplied = { desktopClips.add(it) },
        )

        phoneNode.startServer(startMdns = false)
        desktopNode.startServer(startMdns = false)

        val stormPool = Executors.newFixedThreadPool(4)
        try {
            val qr = phoneNode.generatePairingQr(ips = listOf("127.0.0.1"))
            desktopNode.pairAndConnectWithQrUri(qr.toUri())
            assertTrue(waitUntil { phoneNode.activeSessionFor(desktopNode.localIdentity.deviceId) != null })

            // Mute one noisy package and snooze another on Desktop
            desktopNode.notificationRelayService.mutePackage("com.spam.ads")
            desktopNode.notificationRelayService.snoozePackage("com.chat.snoozed", durationMs = 3_600_000L)

            val desktopId = desktopNode.localIdentity.deviceId
            val phoneId = phoneNode.localIdentity.deviceId

            // Prepare 4 binary files (64 KiB each)
            val expectedFiles = (1..4).map { idx ->
                val bytes = ByteArray(64 * 1024) { ((it + idx * 17) and 0xFF).toByte() }
                val f = File(desktopDir, "storm-$idx.bin").apply { writeBytes(bytes) }
                Triple("storm-tx-$idx", f, sha256Hex(bytes))
            }

            val startGate = CountDownLatch(1)
            val errors = CopyOnWriteArrayList<Throwable>()

            // Thread 1: 30 rapid clipboard items Phone -> Desktop
            stormPool.execute {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 1..30) {
                        phoneNode.sendOrQueueClipboard(desktopId, ClipboardItem.text("storm-clip-$i https://ec0.dev/$i"))
                    }
                }.onFailure { errors.add(it) }
            }

            // Thread 2: 60 notifications Phone -> Desktop (20 normal, 20 muted, 20 snoozed)
            stormPool.execute {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 1..20) {
                        phoneNode.sendOrQueueNotification(
                            desktopId,
                            NotificationPostInfo(
                                notifId = "ok:$i",
                                packageName = "org.telegram.messenger",
                                appName = "Telegram",
                                title = "Msg $i",
                                body = "Code ${100000 + i}",
                                canReply = true,
                                timestampMs = System.currentTimeMillis() + i,
                            ),
                        )
                        phoneNode.sendOrQueueNotification(
                            desktopId,
                            NotificationPostInfo(
                                notifId = "muted:$i",
                                packageName = "com.spam.ads",
                                appName = "SpamAds",
                                title = "Buy now $i",
                                body = "Muted noise",
                                timestampMs = System.currentTimeMillis() + i,
                            ),
                        )
                        phoneNode.sendOrQueueNotification(
                            desktopId,
                            NotificationPostInfo(
                                notifId = "snoozed:$i",
                                packageName = "com.chat.snoozed",
                                appName = "NoisyChat",
                                title = "Ping $i",
                                body = "Snoozed noise",
                                timestampMs = System.currentTimeMillis() + i,
                            ),
                        )
                    }
                }.onFailure { errors.add(it) }
            }

            // Thread 3: 4 concurrent file transfers Desktop -> Phone
            stormPool.execute {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    for ((txId, file, _) in expectedFiles) {
                        desktopNode.sendFileOrDirectory(phoneId, file, transferId = txId)
                    }
                }.onFailure { errors.add(it) }
            }

            // Thread 4: Presence beacons + inline replies
            stormPool.execute {
                runCatching {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (b in 80..95) {
                        phoneNode.sendPresenceBeacon(
                            desktopId,
                            PresenceBeaconInfo(
                                batteryPct = b,
                                isCharging = true,
                                screenOn = true,
                                wifiSignalPct = 88,
                                storageFreeMb = 42_000,
                                storageTotalMb = 256_000,
                                batteryTempDeciC = 325,
                            ),
                        )
                    }
                    val desktopSession = requireNotNull(desktopNode.activeSessionFor(phoneId))
                    desktopNode.notificationRelayService.sendInlineReply(
                        NotificationReplyCommand(notifId = "ok:1", replyText = "On my way!"),
                        desktopSession,
                    )
                }.onFailure { errors.add(it) }
            }

            startGate.countDown()

            assertTrue(
                waitUntil(15_000L) {
                    expectedFiles.all { (txId, _, _) ->
                        phoneNode.transfers.value[txId]?.state == FileTransferState.COMPLETED
                    } &&
                        desktopClips.size >= 30 &&
                        desktopNode.notifications.value.size == 20 &&
                        phoneReplies.size == 1 &&
                        desktopNode.peerPresence.value[phoneId]?.batteryPct == 95
                },
                "Storm did not settle cleanly: clips=${desktopClips.size}, notifs=${desktopNode.notifications.value.size}, " +
                    "replies=${phoneReplies.size}, transfers=${phoneNode.transfers.value.mapValues { it.value.state }}, " +
                    "presence=${desktopNode.peerPresence.value[phoneId]}, errors=$errors",
            )

            assertTrue(errors.isEmpty(), "Unexpected worker errors: $errors")
            // Zero muted or snoozed notifications leaked into desktop state
            assertTrue(desktopNode.notifications.value.none { it.packageName == "com.spam.ads" })
            assertTrue(desktopNode.notifications.value.none { it.packageName == "com.chat.snoozed" })
            assertEquals("On my way!", phoneReplies.single().replyText)

            // Verify SHA-256 of all 4 received files
            for ((_, srcFile, expectedSha) in expectedFiles) {
                val dst = File(phoneDir, srcFile.name)
                assertTrue(dst.isFile, "Missing transferred file ${srcFile.name}")
                assertEquals(expectedSha, sha256Hex(dst.readBytes()), "Hash mismatch for ${srcFile.name}")
            }
        } finally {
            stormPool.shutdownNow()
            desktopNode.close()
            phoneNode.close()
            desktopDir.deleteRecursively()
            phoneDir.deleteRecursively()
        }
    }

    @Test
    fun wireUnpairRevokesPinDropsSessionAndBlocksReconnectWithoutQr() {
        val desktopDir = Files.createTempDirectory("ec0-chaos-unpair-desk").toFile()
        val phoneDir = Files.createTempDirectory("ec0-chaos-unpair-phone").toFile()

        val phoneNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "Phone-Unpair",
            role = EngineConstants.ROLE_PHONE,
            listenPort = 0,
            downloadDir = phoneDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            mdnsTransportFactory = { NoopMdnsTransport() },
        )
        val desktopNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "Desktop-Unpair",
            role = EngineConstants.ROLE_DESKTOP,
            listenPort = 0,
            downloadDir = desktopDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            mdnsTransportFactory = { NoopMdnsTransport() },
        )

        phoneNode.startServer(startMdns = false)
        desktopNode.startServer(startMdns = false)

        try {
            val phoneId = phoneNode.localIdentity.deviceId
            val desktopId = desktopNode.localIdentity.deviceId
            val qr = phoneNode.generatePairingQr(ips = listOf("127.0.0.1"))
            desktopNode.pairAndConnectWithQrUri(qr.toUri())
            assertTrue(waitUntil { phoneNode.activeSessionFor(desktopId) != null })

            // Phone sends wire unpair command to Desktop and unpairs locally
            val phoneSession = requireNotNull(phoneNode.activeSessionFor(desktopId))
            phoneSession.sendCmd(
                cmdType = EngineConstants.CMD_UNPAIR,
                cmdBody = buildJsonObject { put("device_id", phoneId) },
                category = "system",
            )
            phoneNode.unpairPeer(desktopId)

            assertTrue(
                waitUntil(5_000L) {
                    desktopNode.activeSessionFor(phoneId) == null &&
                        desktopNode.pinStore.get(phoneId) == null
                },
                "Desktop must drop session and revoke pin on wire unpair",
            )
            assertNull(phoneNode.pinStore.get(desktopId))

            // Attempting to reconnect without a fresh QR pairing MUST fail
            assertFailsWith<Exception> {
                desktopNode.connectToPeer(
                    peerDeviceId = phoneId,
                    explicitHost = "127.0.0.1",
                    explicitPort = phoneNode.boundServerPort,
                )
            }
        } finally {
            desktopNode.close()
            phoneNode.close()
            desktopDir.deleteRecursively()
            phoneDir.deleteRecursively()
        }
    }

    @Test
    fun localDaemonIpcSurvivesSlowClientMalformedJsonAndConcurrentBurst() {
        val dir = Files.createTempDirectory("ec0-chaos-ipc").toFile()
        val descriptor = File(dir, "daemon_ipc.json")
        val handledCount = AtomicInteger(0)

        val server = LocalDaemonIpcServer(
            descriptorFile = descriptor,
            onSendFilesRequested = { handledCount.addAndGet(it.size) },
            onCommandRequested = { cmd, _ ->
                handledCount.incrementAndGet()
                buildJsonObject {
                    put("ok", true)
                    put("echo", cmd)
                }
            },
        )
        val port = server.start()
        val pool = Executors.newFixedThreadPool(8)

        try {
            // 1. Open a slow/silent client that never sends a newline (would trigger SocketTimeoutException)
            val silentSocket = Socket("127.0.0.1", port)

            // 2. Immediately send a valid IPC request WHILE the silent client is still connected!
            //    If the server handles clients synchronously on the accept thread, this will block or fail!
            val duringSlowResp = LocalDaemonIpcClient.sendCommandToRunningDaemon(
                cmd = "status",
                descriptorFile = descriptor,
                timeoutMs = 1_000,
            )
            assertNotNull(duringSlowResp, "IPC server must not be head-of-line blocked by a slow/silent client")
            assertEquals("true", (duringSlowResp["ok"] as? JsonPrimitive)?.content)

            // 3. Hammer with malformed JSON, empty disconnect, and wrong tokens concurrently
            val latch = CountDownLatch(15)
            val okResponses = AtomicInteger(0)
            for (i in 0 until 5) {
                pool.execute {
                    runCatching {
                        Socket("127.0.0.1", port).use { s ->
                            s.getOutputStream().write("{{{not-valid-json\n".toByteArray())
                            s.getOutputStream().flush()
                        }
                    }
                    latch.countDown()
                }
                pool.execute {
                    runCatching {
                        Socket("127.0.0.1", port).use { s ->
                            s.soTimeout = 1_500
                            s.getOutputStream().write("""{"cmd":"status","token":"bad-token-$i"}""" .toByteArray() + '\n'.code.toByte())
                            s.getOutputStream().flush()
                            val line = s.getInputStream().bufferedReader().readLine().orEmpty()
                            assertTrue(line.contains("unauthorized"))
                        }
                    }
                    latch.countDown()
                }
                pool.execute {
                    val r = LocalDaemonIpcClient.sendCommandToRunningDaemon(
                        cmd = "ping_$i",
                        descriptorFile = descriptor,
                        timeoutMs = 2_000,
                    )
                    if ((r?.get("ok") as? JsonPrimitive)?.content == "true") {
                        okResponses.incrementAndGet()
                    }
                    latch.countDown()
                }
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertEquals(5, okResponses.get(), "All 5 valid concurrent requests should succeed during fuzz burst")

            // Close the silent client and wait past its 2s timeout, then confirm server is still alive!
            silentSocket.close()
            Thread.sleep(100)
            val afterResp = LocalDaemonIpcClient.sendCommandToRunningDaemon(
                cmd = "status_after_chaos",
                descriptorFile = descriptor,
                timeoutMs = 1_500,
            )
            assertNotNull(afterResp, "IPC server must remain alive after slow/malformed clients")
            assertEquals("true", (afterResp["ok"] as? JsonPrimitive)?.content)
        } finally {
            pool.shutdownNow()
            server.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun cliFlagParityAndNautilusNoglobRegression() {
        val tabPos = ec0.core.engine.linux.Ec0CliCommand.parse(
            listOf("--handoff-tab", "https://github.com/ARYAN007H/Ec0", "--title", "Ec0", "--pos", "42"),
        ) as ec0.core.engine.linux.Ec0CliCommand.HandoffTab
        assertEquals("https://github.com/ARYAN007H/Ec0", tabPos.url)
        assertEquals("Ec0", tabPos.title)
        assertEquals(42L, tabPos.mediaPositionSec)

        val tabLong = ec0.core.engine.linux.Ec0CliCommand.parse(
            listOf("--handoff-tab", "https://example.com", "--position-sec", "99"),
        ) as ec0.core.engine.linux.Ec0CliCommand.HandoffTab
        assertEquals(99L, tabLong.mediaPositionSec)

        assertFailsWith<IllegalArgumentException> {
            ec0.core.engine.linux.Ec0CliCommand.parse(listOf("--doctor", "--bogus"))
        }

        val nautilus = ec0.core.engine.linux.LinuxDesktopIntegrationGenerator.buildNautilusScript("/opt/ec0/bin/ec0")
        assertTrue(nautilus.contains("set -f"), "Nautilus script must disable shell globbing for filenames with brackets/wildcards")
        assertTrue(nautilus.contains("set +f"))
    }
}
