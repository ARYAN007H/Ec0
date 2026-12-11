/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Cross-language verification and benchmark suite for the Hybrid architecture
 * (Kotlin/JVM + Rust native JNI core `libec0_core.so`):
 *  1. Proves wire-identical NIST FIPS 203 ML-KEM-768 interoperability in BOTH directions:
 *     - Rust keygen -> BouncyCastle encaps -> Rust decaps
 *     - BouncyCastle keygen -> Rust encaps -> BouncyCastle decaps
 *  2. Proves byte-for-byte RFC 8439 ChaCha20-Poly1305 AEAD parity & tamper rejection.
 *  3. Proves SHA-256, 2FA OTP sniffer, VFS path guard, and Safety Number parity.
 *  4. Emits apples-to-apples Hybrid (Kotlin -> Rust JNI) vs Pure Kotlin/JVM throughput
 *     measurements on the exact same machine (`HYBRID_BENCH_JSON=...`).
 */
package ec0.core.engine.nativebridge

import ec0.core.engine.HkdfSha256
import ec0.core.engine.crypto.AeadFrameCodec
import ec0.core.engine.crypto.AeadSecurityException
import ec0.core.engine.crypto.PostQuantumKem
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.VfsPathGuard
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
    fun aeadChaCha20Poly1305MatchesJvmByteForByteAndRejectsTamper() {
        if (!requireNativeOrSkip()) return

        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = "ec0-hybrid-aead-aad-v1".encodeToByteArray()
        val pt = "Seamless Android-to-Linux Continuity frame payload".encodeToByteArray()

        val rustCt = AeadFrameCodec.encryptRaw(key, nonce, aad, pt)
        val jvmCt = AeadFrameCodec.encryptRawJvm(key, nonce, aad, pt)
        assertContentEquals(jvmCt, rustCt)

        // Cross-decrypt both ways
        assertContentEquals(pt, AeadFrameCodec.decryptRaw(key, nonce, aad, jvmCt))
        assertContentEquals(pt, AeadFrameCodec.decryptRawJvm(key, nonce, aad, rustCt))

        // Tamper 1 bit -> must throw AeadSecurityException
        val tampered = rustCt.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRaw(key, nonce, aad, tampered)
        }
    }

    @Test
    fun sha256OtpVfsAndSafetyNumberMatchKotlin() {
        if (!requireNativeOrSkip()) return

        val sample = "ec0-post-quantum-continuity-2026".encodeToByteArray()
        val rustHash = assertNotNull(RustCoreBridge.sha256(sample))
        val kotlinHash = Sha256.digest(sample)
        assertContentEquals(kotlinHash, rustHash)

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

        // VFS containment parity
        assertTrue(RustCoreBridge.vfsIsInsideRoot("/home/u/Downloads", "/home/u/Downloads/DCIM/a.jpg") == true)
        assertFalse(RustCoreBridge.vfsIsInsideRoot("/home/u/Downloads", "/home/u/Downloads_evil/x") == true)
        assertEquals(
            VfsPathGuard.isInsideRoot("/home/u/Downloads", "/home/u/Downloads"),
            RustCoreBridge.vfsIsInsideRoot("/home/u/Downloads", "/home/u/Downloads"),
        )

        // Safety Number parity (`ec0-sas-v1`)
        val pubA = ByteArray(32) { (it + 10).toByte() }
        val pubB = ByteArray(32) { (250 - it).toByte() }
        val sid = ByteArray(32) { (it * 3).toByte() }
        val kotlinSas = HkdfSha256.computeSafetyNumber(pubA, pubB, sid, postQuantum = true)
        val rustSas = RustCoreBridge.computeSafetyNumber(pubA, pubB, sid, postQuantum = true)
        assertEquals(kotlinSas, rustSas)
        assertNull(RustCoreBridge.extractOtp("Dinner", "See you at 1830"))
    }

    @Test
    fun benchmarkHybridJniVsPureJvm() {
        if (!requireNativeOrSkip()) return

        // 1. ML-KEM-768 full round-trip (keygen + encaps + decaps)
        val kemIters = 100
        // Warmup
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

        // 2. ChaCha20-Poly1305 AEAD Seal+Open throughput (64 MiB total in 64 KiB chunks)
        val chunk = ByteArray(64 * 1024) { (it and 0xff).toByte() }
        val key = ByteArray(32) { 0x42 }
        val nonce = ByteArray(12) { 0x07 }
        val aad = ByteArray(41) { 0x11 }
        val chunks = 1024 // 64 MiB
        // Warmup
        repeat(16) {
            val ct = AeadFrameCodec.encryptRaw(key, nonce, aad, chunk)
            AeadFrameCodec.decryptRaw(key, nonce, aad, ct)
            val jct = AeadFrameCodec.encryptRawJvm(key, nonce, aad, chunk)
            AeadFrameCodec.decryptRawJvm(key, nonce, aad, jct)
        }
        val tAeadHybridStart = System.nanoTime()
        repeat(chunks) {
            val ct = AeadFrameCodec.encryptRaw(key, nonce, aad, chunk)
            AeadFrameCodec.decryptRaw(key, nonce, aad, ct)
        }
        val aeadHybridSec = (System.nanoTime() - tAeadHybridStart) / 1e9
        val aeadHybridMBs = 64.0 / aeadHybridSec

        val tAeadJvmStart = System.nanoTime()
        repeat(chunks) {
            val ct = AeadFrameCodec.encryptRawJvm(key, nonce, aad, chunk)
            AeadFrameCodec.decryptRawJvm(key, nonce, aad, ct)
        }
        val aeadJvmSec = (System.nanoTime() - tAeadJvmStart) / 1e9
        val aeadJvmMBs = 64.0 / aeadJvmSec

        // 3. SHA-256 throughput over 64 MiB (1 MiB blocks x 64)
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

        // 4. 2FA OTP Sniffer latency (20,000 ops)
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
            """{"backend":"%s","ml_kem_768_hybrid_us":%.1f,"ml_kem_768_jvm_us":%.1f,"aead_64mb_hybrid_mbs":%.1f,"aead_64mb_jvm_mbs":%.1f,"sha256_64mb_hybrid_mbs":%.1f,"sha256_64mb_kotlin_mbs":%.1f,"otp_hybrid_ns":%.1f,"otp_jvm_ns":%.1f}""",
            RustCoreBridge.engineBackendLabel,
            kemHybridUs,
            kemJvmUs,
            aeadHybridMBs,
            aeadJvmMBs,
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
