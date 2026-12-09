/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Wave 3 & 4 Production Verification + Two-Node Loopback E2E Stress Suite:
 *   - LinkQualityEngine adaptive RTT/jitter grading & recommendations
 *   - BatteryAlertTracker deduplicated <=15% low & 100% full-charge alerts
 *   - ClipboardSmartDetector URL / 2FA OTP / Email / Phone / JSON classifier
 *   - CommandPaletteFuzzyMatcher Spotlight subsequence/prefix ranking
 *   - ReconnectBackoffPolicy exponential backoff, jitter bounds & reset
 *   - NotificationRelayService per-app mute & timed snooze enforcement
 *   - ClipboardService 5-second echo-loop suppression window
 *   - LinuxNetworkManagerBridge argv-only nmcli injection safety + USB tether detection
 *   - AtomicFileWriter crash-safe write + strict POSIX 0600 permissions
 *   - PiiRedactor IPv6, Wi-Fi passphrase/SSID, and home directory path scrubbing
 *   - Ec0CliCommand --version, --help, and --doctor --json parsing
 *   - Real two-node encrypted loopback E2E stress test: enriched presence telemetry,
 *     concurrent multi-file transfer + SHA-256 verification, rapid clipboard storm,
 *     and notification mute/snooze relay over live ChaCha20-Poly1305 sessions.
 */
package ec0.core.engine

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.linux.AtomicFileWriter
import ec0.core.engine.linux.Ec0CliCommand
import ec0.core.engine.linux.LinuxNetworkManagerBridge
import ec0.core.engine.protocol.BatteryAlertKind
import ec0.core.engine.protocol.BatteryAlertTracker
import ec0.core.engine.protocol.ClipboardContentKind
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.ClipboardSmartDetector
import ec0.core.engine.protocol.ClipboardSyncPayload
import ec0.core.engine.protocol.CommandPaletteFuzzyMatcher
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.HotspotStatusInfo
import ec0.core.engine.protocol.LinkGrade
import ec0.core.engine.protocol.LinkQualityEngine
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationProtocol
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.ReconnectBackoffPolicy
import ec0.core.engine.services.ClipboardPushOutcome
import ec0.core.engine.services.ClipboardService
import ec0.core.engine.services.CommandExecResult
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.NotificationRelayService
import ec0.core.engine.services.PiiRedactor
import ec0.core.engine.services.RunningProcessHandle
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave3And4ProductionSuiteTest {

    @Test
    fun linkQualityEngineGradesRttJitterAndUsbTunnel() {
        val engine = LinkQualityEngine()
        assertEquals(LinkGrade.OFFLINE, engine.evaluate(connected = false).grade)

        repeat(6) { engine.recordRtt(4) }
        val excellent = engine.evaluate(connected = true, usbTunnelActive = false)
        assertEquals(LinkGrade.EXCELLENT, excellent.grade)
        assertEquals(12_000, excellent.recommendedMirrorBitrateKbps)
        assertEquals(60, excellent.recommendedMirrorFps)

        val usbExcellent = engine.evaluate(connected = true, usbTunnelActive = true)
        assertEquals(LinkGrade.EXCELLENT, usbExcellent.grade)
        assertEquals(16_000, usbExcellent.recommendedMirrorBitrateKbps)

        engine.reset()
        listOf(45, 70, 52, 85, 60).forEach { engine.recordRtt(it) }
        val fair = engine.evaluate(connected = true)
        assertEquals(LinkGrade.FAIR, fair.grade)
        assertTrue(fair.jitterMs > 0)
        assertEquals(30, fair.recommendedMirrorFps)

        engine.reset()
        listOf(120, 260, 140, 310).forEach { engine.recordRtt(it) }
        val degraded = engine.evaluate(connected = true)
        assertEquals(LinkGrade.DEGRADED, degraded.grade)
        assertEquals(2_000, degraded.recommendedMirrorBitrateKbps)
    }

    @Test
    fun batteryAlertTrackerDeduplicatesPerCycle() {
        val tracker = BatteryAlertTracker()
        assertNull(tracker.onBeacon("phone-1", "Pixel", batteryPct = 40, isCharging = false))

        val low = tracker.onBeacon("phone-1", "Pixel", batteryPct = 14, isCharging = false)
        assertNotNull(low)
        assertEquals(BatteryAlertKind.LOW_BATTERY, low.kind)
        // Deduplicated while still low
        assertNull(tracker.onBeacon("phone-1", "Pixel", batteryPct = 12, isCharging = false))

        // Plugging in resets low-battery latch; reaching 100% triggers full charge alert once
        assertNull(tracker.onBeacon("phone-1", "Pixel", batteryPct = 80, isCharging = true))
        val full = tracker.onBeacon("phone-1", "Pixel", batteryPct = 100, isCharging = true)
        assertNotNull(full)
        assertEquals(BatteryAlertKind.FULLY_CHARGED, full.kind)
        assertNull(tracker.onBeacon("phone-1", "Pixel", batteryPct = 100, isCharging = true))
    }

    @Test
    fun clipboardSmartDetectorClassifiesActionableContentSafely() {
        val url = ClipboardSmartDetector.detect("Check out https://github.com/ARYAN007H/Ec0.")
        assertEquals(ClipboardContentKind.URL, url.kind)
        assertEquals("https://github.com/ARYAN007H/Ec0", url.extractedValue)

        // Sensitive text must NOT expose URLs or emails
        val sensitiveUrl = ClipboardSmartDetector.detect("https://secret.example/token", isSensitive = true)
        assertEquals(ClipboardContentKind.TEXT, sensitiveUrl.kind)

        val otp = ClipboardSmartDetector.detect("Your login verification code is 849201")
        assertEquals(ClipboardContentKind.OTP, otp.kind)
        assertEquals("849201", otp.extractedValue)

        val email = ClipboardSmartDetector.detect("dev@example.com")
        assertEquals(ClipboardContentKind.EMAIL, email.kind)

        val phone = ClipboardSmartDetector.detect("+1 (415) 555-0192")
        assertEquals(ClipboardContentKind.PHONE, phone.kind)

        val json = ClipboardSmartDetector.detect("""{"ok":true}""")
        assertEquals(ClipboardContentKind.JSON, json.kind)
    }

    @Test
    fun commandPaletteFuzzyMatcherRanksPrefixAndSubsequence() {
        val exact = CommandPaletteFuzzyMatcher.score("mirror", "Start Phone Screen Mirror", "", "mirror scrcpy")
        val subseq = CommandPaletteFuzzyMatcher.score("spsm", "Start Phone Screen Mirror", "", "mirror")
        val miss = CommandPaletteFuzzyMatcher.score("zzzz", "Start Phone Screen Mirror", "", "mirror")
        assertTrue(exact > subseq, "Expected exact keyword/substring ($exact) > subsequence ($subseq)")
        assertTrue(subseq > 0, "Expected subsequence 'spsm' to match 'Start Phone Screen Mirror'")
        assertEquals(-1, miss)
    }

    @Test
    fun reconnectBackoffPolicyScalesWithinBoundsAndResets() {
        val policy = ReconnectBackoffPolicy(initialDelayMs = 500L, maxDelayMs = 15_000L, jitterPercent = 15)
        val d1 = policy.nextDelayMs(jitterSeed = 1L)
        val d2 = policy.nextDelayMs(jitterSeed = 2L)
        val d3 = policy.nextDelayMs(jitterSeed = 3L)
        assertTrue(d1 in 500L..600L)
        assertTrue(d2 in 850L..1150L)
        assertTrue(d3 in 1700L..2300L)
        repeat(10) {
            val capped = policy.nextDelayMs()
            assertTrue(capped in 500L..15_000L)
        }
        policy.reset()
        assertEquals(0, policy.currentAttempt)
    }

    @Test
    fun notificationRelayServiceEnforcesMuteAndTimedSnooze() {
        var now = 1_000_000L
        val svc = NotificationRelayService(clockMs = { now })
        svc.mutePackage("com.noisy.ads")
        assertTrue(svc.isPackageSuppressed("com.noisy.ads"))

        val mutedPost = NotificationPostInfo(
            notifId = "n1",
            packageName = "com.noisy.ads",
            appName = "Ads",
            title = "Sale",
            body = "Buy now",
            timestampMs = now,
        )
        val env = Ec0Envelope(
            msgType = Ec0EnvelopeCodec.TYPE_INFO,
            msgBody = buildJsonObject {
                put("info_type", JsonPrimitive(NotificationProtocol.INFO_NOTIF_POST))
                put("info_body", mutedPost.toJsonObject())
            },
            category = NotificationProtocol.CATEGORY_NOTIF,
            timestamp = now,
            seq = 1L,
            nonce = 1L,
            sig = "test",
        )
        assertTrue(svc.handleControlEnvelope(env))
        assertEquals(0, svc.notifications.value.size)

        svc.unmutePackage("com.noisy.ads")
        assertFalse(svc.isPackageSuppressed("com.noisy.ads"))
        assertTrue(svc.handleControlEnvelope(env))
        assertEquals(1, svc.notifications.value.size)

        // Timed snooze expires automatically
        svc.snoozePackage("com.chat.app", durationMs = 60_000L)
        assertTrue(svc.isPackageSuppressed("com.chat.app"))
        now += 61_000L
        assertFalse(svc.isPackageSuppressed("com.chat.app"))
    }

    @Test
    fun clipboardServiceEchoWindowSuppressesDelayedOsCallbacks() {
        var now = 10_000L
        val svc = ClipboardService(clockMs = { now })
        val item1 = ClipboardItem.text("hello from phone")
        val item2 = ClipboardItem.text("second item")

        val env1 = Ec0Envelope(
            msgType = Ec0EnvelopeCodec.TYPE_CMD,
            msgBody = buildJsonObject {
                put("cmd_type", JsonPrimitive(ClipboardSyncPayload.CMD_CLIPBOARD_SYNC))
                put("cmd_body", ClipboardSyncPayload.fromInlineItem(item1).toJsonObject())
            },
            category = ClipboardSyncPayload.CATEGORY_CLIPBOARD,
            timestamp = now,
            seq = 1L,
            nonce = 1L,
            sig = "test",
        )
        assertTrue(svc.handleControlEnvelope(env1))
        assertEquals(
            ClipboardPushOutcome.SUPPRESSED_LOOPBACK_ECHO,
            svc.pushLocalClipboard(item1, sendControl = {}),
        )

        // Even after another remote item arrives, delayed OS callback for item1 within 5s window is still suppressed
        now += 2_000L
        val env2 = Ec0Envelope(
            msgType = Ec0EnvelopeCodec.TYPE_CMD,
            msgBody = buildJsonObject {
                put("cmd_type", JsonPrimitive(ClipboardSyncPayload.CMD_CLIPBOARD_SYNC))
                put("cmd_body", ClipboardSyncPayload.fromInlineItem(item2).toJsonObject())
            },
            category = ClipboardSyncPayload.CATEGORY_CLIPBOARD,
            timestamp = now,
            seq = 2L,
            nonce = 2L,
            sig = "test",
        )
        assertTrue(svc.handleControlEnvelope(env2))
        assertEquals(
            ClipboardPushOutcome.SUPPRESSED_LOOPBACK_ECHO,
            svc.pushLocalClipboard(item1, sendControl = {}),
        )

        // After the 5-second window expires, copying item1 again locally is broadcast normally
        now += 4_000L
        assertEquals(
            ClipboardPushOutcome.SENT_INLINE,
            svc.pushLocalClipboard(item1, sendControl = {}),
        )
    }

    @Test
    fun linuxNetworkManagerBridgePreventsShellInjectionAndPrefersUsbTether() {
        val detected = LinuxNetworkManagerBridge.detectUsbTetheringInterfaces(
            listOf("lo", "wlan0", "eth0", "usb0", "enp0s20f0u1", "rndis0"),
        )
        assertEquals(listOf("enp0s20f0u1", "rndis0", "usb0"), detected)

        val usbRes = LinuxNetworkManagerBridge.joinHotspot(
            status = HotspotStatusInfo(enabled = false),
            usbInterfaces = listOf("usb0"),
        )
        assertTrue(usbRes.connected)
        assertEquals("usb_tether", usbRes.method)

        // Unsafe SSID with shell metacharacters must be rejected cleanly
        val badRes = LinuxNetworkManagerBridge.joinHotspot(
            status = HotspotStatusInfo(enabled = true, ssid = "evil;rm -rf /", passphrase = "password123"),
            usbInterfaces = emptyList(),
        )
        assertFalse(badRes.connected)

        // Safe SSID invokes argv-only nmcli
        var capturedArgv: List<String>? = null
        val fakeLauncher = object : ExternalProcessLauncher {
            override fun runBlockingCommand(command: List<String>, timeoutMs: Long): CommandExecResult {
                capturedArgv = command
                return CommandExecResult(exitCode = 0, stdout = "Device successfully activated", stderr = "")
            }

            override fun spawnProcess(command: List<String>): RunningProcessHandle =
                object : RunningProcessHandle {
                    override val isAlive: Boolean = false
                    override fun stop() = Unit
                }
        }
        val okRes = LinuxNetworkManagerBridge.joinHotspot(
            status = HotspotStatusInfo(enabled = true, ssid = "Pixel-Hotspot-5G", passphrase = "CorrectHorseBattery"),
            launcher = fakeLauncher,
            usbInterfaces = emptyList(),
        )
        assertTrue(okRes.connected)
        assertEquals(
            listOf("nmcli", "device", "wifi", "connect", "Pixel-Hotspot-5G", "password", "CorrectHorseBattery"),
            capturedArgv,
        )
    }

    @Test
    fun atomicFileWriterCreatesOwnerOnly0600File() {
        val dir = createTempDirectory("ec0-atomic-test").toFile()
        try {
            val target = File(dir, "state.json")
            AtomicFileWriter.writeUtf8Atomically(target, """{"ok":true}""", ownerOnlyPermissions = true)
            assertEquals("""{"ok":true}""", target.readText())
            val perms = Files.getPosixFilePermissions(target.toPath())
            assertTrue(PosixFilePermission.OWNER_READ in perms)
            assertTrue(PosixFilePermission.OWNER_WRITE in perms)
            assertFalse(PosixFilePermission.OTHERS_READ in perms)
            assertFalse(PosixFilePermission.GROUP_READ in perms)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun piiRedactorScrubsIpv6WifiSecretsAndHomePaths() {
        val raw = "Peer 2001:db8:85a3::8a2e:370:7334 ssid=MyHomeWifi passphrase=SuperSecret99 path=/home/aryan/Downloads/tax.pdf"
        val scrubbed = PiiRedactor.redact(raw)
        assertFalse(scrubbed.contains("2001:db8"))
        assertFalse(scrubbed.contains("MyHomeWifi"))
        assertFalse(scrubbed.contains("SuperSecret99"))
        assertFalse(scrubbed.contains("/home/aryan/"))
        assertTrue(scrubbed.contains("[REDACTED_IPV6]"))
        assertTrue(scrubbed.contains("/home/[USER]/"))
    }

    @Test
    fun cliParserSupportsVersionHelpAndDoctorJson() {
        assertIs<Ec0CliCommand.Version>(Ec0CliCommand.parse(arrayOf("--version")))
        assertIs<Ec0CliCommand.Version>(Ec0CliCommand.parse(arrayOf("-v")))
        assertIs<Ec0CliCommand.Help>(Ec0CliCommand.parse(arrayOf("--help")))
        assertIs<Ec0CliCommand.Help>(Ec0CliCommand.parse(arrayOf("-h")))
        val docText = assertIs<Ec0CliCommand.Doctor>(Ec0CliCommand.parse(arrayOf("--doctor")))
        assertFalse(docText.json)
        val docJson = assertIs<Ec0CliCommand.Doctor>(Ec0CliCommand.parse(arrayOf("--doctor", "--json")))
        assertTrue(docJson.json)
    }

    @Test
    fun twoNodeLoopbackEndToEndStressMarathon() {
        val desktopDir = createTempDirectory("ec0-e2e-desktop").toFile()
        val phoneDir = createTempDirectory("ec0-e2e-phone").toFile()
        val srcDir = createTempDirectory("ec0-e2e-src").toFile()
        val phoneReceivedClips = CopyOnWriteArrayList<String>()

        val desktopNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "ec0-linux-studio",
            role = EngineConstants.ROLE_DESKTOP,
            listenPort = 0,
            downloadDir = desktopDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
        )
        val phoneNode = Ec0EngineNode(
            localIdentity = Ed25519Identity.generateKeyPair(),
            displayName = "ec0-pixel-phone",
            role = EngineConstants.ROLE_PHONE,
            listenPort = 0,
            downloadDir = phoneDir,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            onRemoteClipboardApplied = { item ->
                phoneReceivedClips.add(item.bytes.decodeToString())
            },
        )

        try {
            desktopNode.startServer(startMdns = false)
            phoneNode.startServer(startMdns = false)

            val qr = desktopNode.generatePairingQr(ips = listOf("127.0.0.1"))
            val phoneSession = phoneNode.pairAndConnectWithQrUri(qr.toUri())

            waitUntil(4_000L) {
                desktopNode.activeSessionFor(phoneNode.localIdentity.deviceId) != null
            }
            val desktopSession = desktopNode.activeSessionFor(phoneNode.localIdentity.deviceId)!!

            // 1. Enriched presence telemetry round-trip
            val enrichedBeacon = PresenceBeaconInfo(
                batteryPct = 82,
                isCharging = true,
                screenOn = true,
                capabilities = setOf(EngineCapability.FILE, EngineCapability.CLIPBOARD, EngineCapability.CAMERA),
                storageFreeMb = 48_128,
                storageTotalMb = 128_000,
                batteryTempDeciC = 324,
                wifiSignalPct = 91,
            )
            phoneNode.presenceService.broadcastBeacon(enrichedBeacon, phoneSession)
            waitUntil(3_000L) {
                desktopNode.peerPresence.value[phoneNode.localIdentity.deviceId]?.storageFreeMb == 48_128
            }
            val receivedBeacon = desktopNode.peerPresence.value[phoneNode.localIdentity.deviceId]!!
            assertEquals(128_000, receivedBeacon.storageTotalMb)
            assertEquals(324, receivedBeacon.batteryTempDeciC)
            assertEquals(91, receivedBeacon.wifiSignalPct)

            // 2. Notification mute suppression over live encrypted session
            desktopNode.notificationRelayService.mutePackage("com.spam.promo")
            phoneNode.notificationRelayService.postNotification(
                NotificationPostInfo(
                    notifId = "spam-1",
                    packageName = "com.spam.promo",
                    appName = "Promo",
                    title = "Spam",
                    body = "Muted",
                    timestampMs = System.currentTimeMillis(),
                ),
                phoneSession,
            )
            phoneNode.notificationRelayService.postNotification(
                NotificationPostInfo(
                    notifId = "real-1",
                    packageName = "com.signal.chat",
                    appName = "Signal",
                    title = "Alice",
                    body = "Your code is 492817",
                    canReply = true,
                    timestampMs = System.currentTimeMillis(),
                ),
                phoneSession,
            )
            waitUntil(3_000L) {
                desktopNode.notifications.value.any { it.notifId == "real-1" }
            }
            assertFalse(desktopNode.notifications.value.any { it.notifId == "spam-1" })

            // 3. Multi-file encrypted transfer + SHA-256 verification
            val f1 = File(srcDir, "design-spec.bin").apply { writeBytes(ByteArray(384 * 1024) { (it * 7).toByte() }) }
            val f2 = File(srcDir, "release-notes.txt").apply { writeText("ec0 Wave 3 & 4 production release\n".repeat(400)) }
            val offer = desktopNode.sendFiles(phoneNode.localIdentity.deviceId, listOf(f1, f2))
            waitUntil(8_000L) {
                phoneNode.transfers.value[offer.transferId]?.state == FileTransferState.COMPLETED
            }
            val recv1 = File(phoneDir, f1.name)
            val recv2 = File(phoneDir, f2.name)
            assertTrue(recv1.isFile && recv2.isFile)
            assertEquals(sha256Hex(f1), sha256Hex(recv1))
            assertEquals(sha256Hex(f2), sha256Hex(recv2))

            // 4. Rapid 20-item clipboard storm stays consistent with zero crashes
            for (i in 1..20) {
                val clip = ClipboardItem.text("clip-storm-item-$i https://example.com/$i")
                desktopNode.sendOrQueueClipboard(phoneNode.localIdentity.deviceId, clip)
            }
            waitUntil(4_000L) {
                phoneReceivedClips.lastOrNull() == "clip-storm-item-20 https://example.com/20"
            }
            assertEquals(20, phoneReceivedClips.size)

            // 5. Verify desktopSession is still healthy after full marathon
            assertNotNull(desktopNode.activeSessionFor(phoneNode.localIdentity.deviceId))
            assertEquals(phoneNode.localIdentity.deviceId, desktopSession.peerDeviceId)
        } finally {
            runCatching { phoneNode.close() }
            runCatching { desktopNode.close() }
            desktopDir.deleteRecursively()
            phoneDir.deleteRecursively()
            srcDir.deleteRecursively()
        }
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25L)
        }
        assertTrue(predicate(), "Condition did not become true within ${timeoutMs}ms")
    }
}
