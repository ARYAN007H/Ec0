/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Cross-language verification and benchmark suite for the Hybrid architecture
 * (Kotlin/JVM + Rust native JNI core `libec0_core.so`):
 *  1. Proves wire-identical NIST FIPS 203 ML-KEM-768 interoperability in BOTH directions:
 *     - Rust keygen -> BouncyCastle encaps -> Rust decaps
 *     - BouncyCastle keygen -> Rust encaps -> BouncyCastle decaps
 *  2. Proves byte-for-byte RFC 8439 ChaCha20-Poly1305 AEAD raw, fused-frame, and
 *     cached-cipher `AeadSessionChannel` parity & tamper rejection.
 *  3. Proves SHA-256, HKDF-SHA256, 2FA OTP sniffer, VFS path guard (including empty-root
 *     and `"/"` counterexamples), EXIF-aware JPEG scanner, WebSocket 64-bit masking,
 *     Handoff URL normalization, and Identity/Session Safety Number parity.
 *  4. Emits apples-to-apples Hybrid (Kotlin -> Rust JNI) vs Pure Kotlin/JVM throughput
 *     measurements on the exact same machine (`HYBRID_BENCH_JSON=...`).
 */
package ec0.core.engine.nativebridge

import ec0.core.engine.EngineConstants
import ec0.core.engine.HkdfSha256
import ec0.core.engine.SessionKeyMaterial
import ec0.core.engine.crypto.AeadFrameCodec
import ec0.core.engine.crypto.AeadSecurityException
import ec0.core.engine.crypto.AeadSessionChannel
import ec0.core.engine.crypto.PostQuantumKem
import ec0.core.engine.protocol.HandoffProtocol
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.VfsPathGuard
import ec0.core.engine.transport.Ec0WsCodec
import ec0.core.engine.transport.Ec0WsOpcode
import ec0.core.kdeconnect.Sha256
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RustHybridBridgeTest {

    private fun requireNativeOrSkip(): Boolean {
        val enforce = System.getenv("EC0_REQUIRE_NATIVE_RUST") == "1"
        if (enforce) {
            assertTrue(
                RustCoreBridge.isNativeAvailable,
                "EC0_REQUIRE_NATIVE_RUST=1 set, but libec0_core.so failed to load (backend=${RustCoreBridge.engineBackendLabel})",
            )
        }
        return RustCoreBridge.isNativeAvailable
    }

    @Test
    fun mlKem768BidirectionalInteropRustAndBouncyCastle() {
        if (!requireNativeOrSkip()) return

        // Direction A: Rust generates keypair -> BouncyCastle encapsulates -> Rust decapsulates
        val rustPair = PostQuantumKem.generateMlKem768KeyPair()
        assertEquals(1184, rustPair.encapsulationKeyRaw.size)
        val bcEncap = PostQuantumKem.encapsulateMlKem768Jvm(rustPair.encapsulationKeyRaw)
        val rustDecapSs = rustPair.decapsulate(bcEncap.ciphertext)
        assertContentEquals(bcEncap.sharedSecret, rustDecapSs)

        // Direction B: BouncyCastle generates keypair -> Rust encapsulates -> BouncyCastle decapsulates
        val bcPair = PostQuantumKem.generateMlKem768KeyPairJvm()
        val rustEncap = PostQuantumKem.encapsulateMlKem768(bcPair.encapsulationKeyRaw)
        val bcDecapSs = bcPair.decapsulate(rustEncap.ciphertext)
        assertContentEquals(rustEncap.sharedSecret, bcDecapSs)
    }

    @Test
    fun aeadChaCha20Poly1305RawFusedAndCachedSessionMatchJvmByteForByte() {
        if (!requireNativeOrSkip()) return

        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val recvKey = ByteArray(32) { (it * 11 + 5).toByte() }
        val sid = ByteArray(32) { (it * 13 + 1).toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = "ec0-hybrid-aead-aad-v1".encodeToByteArray()
        val pt = "Seamless Android-to-Linux Continuity frame payload".encodeToByteArray()

        // 1. Raw AEAD parity
        val rustCt = AeadFrameCodec.encryptRaw(key, nonce, aad, pt)
        val jvmCt = AeadFrameCodec.encryptRawJvm(key, nonce, aad, pt)
        assertContentEquals(jvmCt, rustCt)
        assertContentEquals(pt, AeadFrameCodec.decryptRaw(key, nonce, aad, jvmCt))
        assertContentEquals(pt, AeadFrameCodec.decryptRawJvm(key, nonce, aad, rustCt))

        val tampered = rustCt.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRaw(key, nonce, aad, tampered)
        }

        // 2. Fused single-allocation AEAD frame parity
        val rustFrame = AeadFrameCodec.sealFrame(key, sid, EngineConstants.FRAME_ENVELOPE_JSON, 7L, pt)
        val jvmFrame = AeadFrameCodec.sealFrameJvm(key, sid, EngineConstants.FRAME_ENVELOPE_JSON, 7L, pt)
        assertContentEquals(jvmFrame, rustFrame)
        assertContentEquals(pt, AeadFrameCodec.openFrame(key, sid, 7L, jvmFrame).plaintext)
        assertContentEquals(pt, AeadFrameCodec.openFrameJvm(key, sid, 7L, rustFrame).plaintext)

        // 3. Cached-cipher native AeadSessionChannel parity + live rekey + clean close
        val keys = SessionKeyMaterial(kInitToResp = key, kRespToInit = recvKey, sessionId = sid, prk = key)
        AeadSessionChannel(keys, isInitiator = true).use { initCh ->
            AeadSessionChannel(keys, isInitiator = false).use { respCh ->
                val authPkt = initCh.sealAuthConfirm("auth-confirm".encodeToByteArray())
                assertContentEquals("auth-confirm".encodeToByteArray(), respCh.openAuthConfirm(authPkt))

                val appPkt = initCh.sealApplicationFrame(EngineConstants.FRAME_BULK_CHUNK, pt)
                val expectedJvm = AeadFrameCodec.sealFrameJvm(key, sid, EngineConstants.FRAME_BULK_CHUNK, 1L, pt)
                assertContentEquals(expectedJvm, appPkt)
                assertContentEquals(pt, respCh.openApplicationFrame(appPkt).plaintext)

                val rekeyPkt = initCh.sealRekeyNotice()
                val nextEpoch = initCh.rotateKeys()
                assertEquals(nextEpoch, respCh.openRekeyNotice(rekeyPkt))
                val postRekey = initCh.sealApplicationFrame(EngineConstants.FRAME_ENVELOPE_JSON, pt)
                assertContentEquals(pt, respCh.openApplicationFrame(postRekey).plaintext)
            }
        }
    }

    @Test
    fun sha256HkdfWebSocketOtpVfsJpegHandoffAndSafetyNumbersMatchKotlin() {
        if (!requireNativeOrSkip()) return

        val sample = "ec0-post-quantum-continuity-2026".encodeToByteArray()
        val rustHash = assertNotNull(RustCoreBridge.sha256(sample))
        val kotlinHash = Sha256.digest(sample)
        assertContentEquals(kotlinHash, rustHash)

        // HKDF-SHA256 Extract & Expand parity
        val salt = "ec0-salt-v1".encodeToByteArray()
        val info = "ec0-info-v1".encodeToByteArray()
        val rustPrk = assertNotNull(RustCoreBridge.hkdfSha256Extract(salt, sample))
        val ktPrk = HkdfSha256.extractKotlin(salt, sample)
        assertContentEquals(ktPrk, rustPrk)
        val rustOkm = assertNotNull(RustCoreBridge.hkdfSha256Expand(rustPrk, info, 96))
        val ktOkm = HkdfSha256.expandKotlin(ktPrk, info, 96)
        assertContentEquals(ktOkm, rustOkm)

        // 64-bit word-wide WebSocket framing & XOR masking parity
        val wsPayload = ByteArray(2049) { (it * 31 + 7).toByte() }
        val wsMask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        val rustWs = assertNotNull(RustCoreBridge.wsEncodeFrame(Ec0WsOpcode.BINARY, true, wsMask, wsPayload))
        val ktWs = Ec0WsCodec.encodeFrameKotlinSingleAlloc(Ec0WsOpcode.BINARY, wsPayload, true, wsMask)
        assertContentEquals(ktWs, rustWs)
        val unmasked = assertNotNull(RustCoreBridge.wsXorMask(rustWs.copyOfRange(rustWs.size - wsPayload.size, rustWs.size), wsMask))
        assertContentEquals(wsPayload, unmasked)

        // 2FA OTP parity
        val otpCases = listOf(
            "Google" to "G-482910 is your Google verification code.",
            "Bank" to "Your login OTP is 482-910. Do not share.",
            "Security" to "Copyright 2025 login code: 819204",
            "Chat" to "Let's meet at 123456 tomorrow",
        )
        for ((title, body) in otpCases) {
            assertEquals(
                OtpCodeExtractor.extractOtpCode(title, body),
                RustCoreBridge.extractOtp(title, body),
                "OTP mismatch for ($title, $body)",
            )
        }

        // VFS containment parity (including Counterexample #2 witnesses: "" and "/")
        assertTrue(RustCoreBridge.vfsIsInsideRoot("/home/u/Downloads", "/home/u/Downloads/DCIM/a.jpg") == true)
        assertFalse(RustCoreBridge.vfsIsInsideRoot("/home/u/Downloads", "/home/u/Downloads_evil/x") == true)
        assertFalse(RustCoreBridge.vfsIsInsideRoot("", "/etc/passwd") == true)
        assertTrue(RustCoreBridge.vfsIsInsideRoot("/", "/") == true)
        assertEquals(
            VfsPathGuard.isInsideRoot("/home/u/Downloads", "/home/u/Downloads"),
            RustCoreBridge.vfsIsInsideRoot("/home/u/Downloads", "/home/u/Downloads"),
        )

        // Counterexample #4 witness: EXIF APP1 embedded thumbnail MUST NOT truncate outer JPEG
        val exifJpeg = byteArrayOf(
            0x00, 0xFF.toByte(), 0xD8.toByte(), // SOI at index 1
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0A, 0x45, 0x78,
            0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xFF.toByte(), 0xD9.toByte(), // nested thumbnail
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x01, 0x02,
            0x11, 0xFF.toByte(), 0x00, 0x22, 0xFF.toByte(), 0xD9.toByte(), // real EOI ending at 27
        )
        assertEquals(1 to exifJpeg.size, RustCoreBridge.findJpegFrameBounds(exifJpeg))

        // Handoff URL normalizer parity
        assertEquals("https://github.com/ARYAN007H/Ec0", RustCoreBridge.normalizeHandoffUrl("  github.com/ARYAN007H/Ec0 "))
        assertNull(RustCoreBridge.normalizeHandoffUrl("javascript:alert(1)"))
        assertEquals(
            HandoffProtocol.normalizeHandoffUrl("example.org:8443/path"),
            RustCoreBridge.normalizeHandoffUrl("example.org:8443/path"),
        )

        // Session & Identity Safety Number parity (`ec0-sas-v1` & `ec0-identity-safety-number-v1`)
        val pubA = ByteArray(32) { (it + 10).toByte() }
        val pubB = ByteArray(32) { (250 - it).toByte() }
        val sid = ByteArray(32) { (it * 3).toByte() }
        assertEquals(
            HkdfSha256.computeSafetyNumber(pubA, pubB, sid, postQuantum = true),
            RustCoreBridge.computeSafetyNumber(pubA, pubB, sid, postQuantum = true),
        )
        assertEquals(
            HkdfSha256.computeIdentitySafetyNumber(pubA, pubB),
            RustCoreBridge.computeIdentitySafetyNumber(pubA, pubB),
        )
        assertEquals(
            RustCoreBridge.computeIdentitySafetyNumber(pubA, pubB),
            RustCoreBridge.computeIdentitySafetyNumber(pubB, pubA),
        )
        assertNull(RustCoreBridge.extractOtp("Dinner", "See you at 1830"))

        // Smart clipboard classifier, resume handoff URL, and grayscale document vision JNI parity
        val otpClass = assertNotNull(RustCoreBridge.classifyClipboard("Your Google code is 482910", "text/plain"))
        assertEquals("otp", otpClass.first)
        assertTrue(otpClass.second)
        val urlClass = assertNotNull(RustCoreBridge.classifyClipboard("https://github.com/ARYAN007H/Ec0", "text/plain"))
        assertEquals("url", urlClass.first)
        assertFalse(urlClass.second)

        val ytResume = assertNotNull(
            RustCoreBridge.buildResumeHandoffUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ", 125L, null),
        )
        assertTrue(ytResume.contains("t=125s"), "Expected YouTube timestamp in $ytResume")
        val textResume = assertNotNull(
            RustCoreBridge.buildResumeHandoffUrl("https://example.org/docs", 0L, "post quantum"),
        )
        assertTrue(textResume.contains("#:~:text="), "Expected W3C text fragment in $textResume")

        val docW = 16
        val docH = 16
        val gray = ByteArray(docW * docH) { idx ->
            val x = idx % docW
            val y = idx / docW
            if (x in 3..12 && y in 4..11) 235.toByte() else 18.toByte()
        }
        val bounds = assertNotNull(RustCoreBridge.detectDocumentBounds(docW, docH, gray))
        assertEquals(4, bounds.size)
        assertTrue(bounds[0] in 0..4 && bounds[2] >= 11, "Unexpected bounds: ${bounds.contentToString()}")
        val enhanced = assertNotNull(RustCoreBridge.enhanceDocumentContrast(docW, docH, gray))
        assertEquals(gray.size, enhanced.size)
    }

    @Test
    fun benchmarkHybridJniVsPureJvm() {
        if (!requireNativeOrSkip()) return

        // 1. ML-KEM-768 full round-trip (keygen + encaps + decaps)
        val kemIters = 100
        repeat(15) {
            val kp = PostQuantumKem.generateMlKem768KeyPair()
            val enc = PostQuantumKem.encapsulateMlKem768(kp.encapsulationKeyRaw)
            kp.decapsulate(enc.ciphertext)
            val jkp = PostQuantumKem.generateMlKem768KeyPairJvm()
            val jenc = PostQuantumKem.encapsulateMlKem768Jvm(jkp.encapsulationKeyRaw)
            jkp.decapsulate(jenc.ciphertext)
        }
        val tKemHybridStart = System.nanoTime()
        repeat(kemIters) {
            val kp = PostQuantumKem.generateMlKem768KeyPair()
            val enc = PostQuantumKem.encapsulateMlKem768(kp.encapsulationKeyRaw)
            kp.decapsulate(enc.ciphertext)
        }
        val kemHybridUs = (System.nanoTime() - tKemHybridStart) / 1_000.0 / kemIters

        val tKemJvmStart = System.nanoTime()
        repeat(kemIters) {
            val kp = PostQuantumKem.generateMlKem768KeyPairJvm()
            val enc = PostQuantumKem.encapsulateMlKem768Jvm(kp.encapsulationKeyRaw)
            kp.decapsulate(enc.ciphertext)
        }
        val kemJvmUs = (System.nanoTime() - tKemJvmStart) / 1_000.0 / kemIters

        // 2. ChaCha20-Poly1305 AEAD Cached-Cipher Session vs Pure-JVM Frame Seal+Open (64 MiB in 64 KiB chunks)
        val chunk = ByteArray(64 * 1024) { (it and 0xff).toByte() }
        val key = ByteArray(32) { 0x42 }
        val sid = ByteArray(32) { 0x11 }
        val chunks = 1024 // 64 MiB
        val sessionKeys = SessionKeyMaterial(kInitToResp = key, kRespToInit = key, sessionId = sid, prk = key)

        val aeadCachedMBs = AeadSessionChannel(sessionKeys, isInitiator = true, requireAuthConfirm = false).use { tx ->
            AeadSessionChannel(sessionKeys, isInitiator = false, requireAuthConfirm = false).use { rx ->
                repeat(16) {
                    val pkt = tx.sealApplicationFrame(EngineConstants.FRAME_BULK_CHUNK, chunk)
                    rx.openApplicationFrame(pkt)
                }
                val tStart = System.nanoTime()
                repeat(chunks) {
                    val pkt = tx.sealApplicationFrame(EngineConstants.FRAME_BULK_CHUNK, chunk)
                    rx.openApplicationFrame(pkt)
                }
                64.0 / ((System.nanoTime() - tStart) / 1e9)
            }
        }

        repeat(16) { idx ->
            val pkt = AeadFrameCodec.sealFrameJvm(key, sid, EngineConstants.FRAME_BULK_CHUNK, idx + 1L, chunk)
            AeadFrameCodec.openFrameJvm(key, sid, idx + 1L, pkt)
        }
        val tAeadJvmStart = System.nanoTime()
        repeat(chunks) { idx ->
            val pkt = AeadFrameCodec.sealFrameJvm(key, sid, EngineConstants.FRAME_BULK_CHUNK, idx + 1L, chunk)
            AeadFrameCodec.openFrameJvm(key, sid, idx + 1L, pkt)
        }
        val aeadJvmMBs = 64.0 / ((System.nanoTime() - tAeadJvmStart) / 1e9)

        // 3. WebSocket 64-bit Masked Framing throughput (64 MiB in 64 KiB frames)
        val wsMask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        repeat(16) {
            RustCoreBridge.wsEncodeFrame(Ec0WsOpcode.BINARY, true, wsMask, chunk)
            Ec0WsCodec.encodeFrameKotlinSingleAlloc(Ec0WsOpcode.BINARY, chunk, true, wsMask)
        }
        val tWsRustStart = System.nanoTime()
        repeat(chunks) { RustCoreBridge.wsEncodeFrame(Ec0WsOpcode.BINARY, true, wsMask, chunk) }
        val wsRustMBs = 64.0 / ((System.nanoTime() - tWsRustStart) / 1e9)

        val tWsKtStart = System.nanoTime()
        repeat(chunks) { Ec0WsCodec.encodeFrameKotlinSingleAlloc(Ec0WsOpcode.BINARY, chunk, true, wsMask) }
        val wsKotlinMBs = 64.0 / ((System.nanoTime() - tWsKtStart) / 1e9)

        // 4. SHA-256 throughput over 64 MiB (1 MiB blocks x 64)
        val mbBlock = ByteArray(1024 * 1024) { (it and 0xff).toByte() }
        repeat(4) {
            RustCoreBridge.sha256(mbBlock)
            Sha256.digest(mbBlock)
        }
        val tShaHybridStart = System.nanoTime()
        repeat(64) { RustCoreBridge.sha256(mbBlock) }
        val shaHybridMBs = 64.0 / ((System.nanoTime() - tShaHybridStart) / 1e9)

        val tShaJvmStart = System.nanoTime()
        repeat(64) { Sha256.digest(mbBlock) }
        val shaJvmMBs = 64.0 / ((System.nanoTime() - tShaJvmStart) / 1e9)

        // 5. 2FA OTP Sniffer latency (20,000 ops)
        val otpTitle = "Google"
        val otpBody = "G-482910 is your Google verification code. Do not share it."
        val otpIters = 20_000
        repeat(1_000) {
            RustCoreBridge.extractOtp(otpTitle, otpBody)
            OtpCodeExtractor.extractOtpCode(otpTitle, otpBody)
        }
        val tOtpHybridStart = System.nanoTime()
        repeat(otpIters) { RustCoreBridge.extractOtp(otpTitle, otpBody) }
        val otpHybridNs = (System.nanoTime() - tOtpHybridStart).toDouble() / otpIters

        val tOtpJvmStart = System.nanoTime()
        repeat(otpIters) { OtpCodeExtractor.extractOtpCode(otpTitle, otpBody) }
        val otpJvmNs = (System.nanoTime() - tOtpJvmStart).toDouble() / otpIters

        val json = String.format(
            Locale.US,
            """{"backend":"%s","ml_kem_768_hybrid_us":%.1f,"ml_kem_768_jvm_us":%.1f,"aead_64mb_cached_rust_mbs":%.1f,"aead_64mb_jvm_mbs":%.1f,"ws_64mb_rust_mbs":%.1f,"ws_64mb_kotlin_mbs":%.1f,"sha256_64mb_hybrid_mbs":%.1f,"sha256_64mb_kotlin_mbs":%.1f,"otp_hybrid_ns":%.1f,"otp_jvm_ns":%.1f}""",
            RustCoreBridge.engineBackendLabel,
            kemHybridUs,
            kemJvmUs,
            aeadCachedMBs,
            aeadJvmMBs,
            wsRustMBs,
            wsKotlinMBs,
            shaHybridMBs,
            shaJvmMBs,
            otpHybridNs,
            otpJvmNs,
        )
        println("HYBRID_BENCH_JSON=$json")
    }

    @Test
    fun nativeAcceleratorMirrorFlagsAndDiagnosticsChecks() {
        val sample = "ec0-native-accelerator-check".encodeToByteArray()
        assertEquals(32, Sha256.digest(sample).size)
        assertEquals(RustCoreBridge.isNativeAvailable, NativeAccelerator.isNativeAvailable)
        assertEquals(RustCoreBridge.engineBackendLabel, NativeAccelerator.engineBackendLabel)

        val ffmpegArgs = ec0.core.engine.services.EmbeddedMirrorFrameReceiver.buildLowLatencyFfmpegArgs("ffmpeg")
        assertTrue(ffmpegArgs.contains("-flush_packets"))
        assertTrue(ffmpegArgs.contains("-flags2"))
        assertTrue(ffmpegArgs.contains("fast"))
        assertTrue(ffmpegArgs.contains("-threads"))

        val configuredRunner = ec0.core.engine.services.SystemHealthDiagnosticsRunner(
            commandRunner = { 0 },
            nativeRustProvider = { true to "Rust Native (libec0_core.so)" },
            blindRelayProvider = {
                ec0.core.engine.transport.BlindRelayConfig(host = "relay.example.net", port = 53330, enabled = true)
            },
        )
        val checks = configuredRunner.runAllChecks()
        val ids = checks.map { it.id }.toSet()
        assertTrue("native_engine" in ids)
        assertTrue("blind_relay" in ids)
        assertTrue("gvfs_mount" in ids)
        assertEquals(9, checks.size)
        val relayCheck = checks.first { it.id == "blind_relay" }
        assertEquals(ec0.core.engine.services.DiagnosticSeverity.OK, relayCheck.severity)
        assertTrue(relayCheck.summary.contains("relay.example.net:53330"))
    }
}
