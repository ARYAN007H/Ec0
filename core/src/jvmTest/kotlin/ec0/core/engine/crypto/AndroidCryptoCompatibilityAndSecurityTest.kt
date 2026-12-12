/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression & security verification tests for Android-compatible crypto
 * (Ed25519, X25519, ChaCha20-Poly1305 BouncyCastle lightweight paths + hybrid
 * ML-KEM-768 handshake), pairing URI normalization / friendly errors, and
 * LocalSend server abuse protections.
 */
package ec0.core.engine.crypto

import ec0.core.engine.EngineIdentity
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.localsend.ProtocolType
import ec0.core.localsend.dto.FileDto
import ec0.core.localsend.dto.RegisterDtoV2
import ec0.core.localsend.server.IncomingSessionStatus
import ec0.core.localsend.server.IncomingSessionStore
import java.io.File
import java.net.ConnectException
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidCryptoCompatibilityAndSecurityTest {

    @Test
    fun ed25519BouncyCastlePathWorksWithoutJcaEd25519Provider() {
        val kp = Ed25519Identity.generateBouncyCastle()
        assertEquals(32, kp.privateSeedRaw.size)
        assertEquals(32, kp.publicKeyRaw.size)
        assertTrue(EngineIdentity.verifyDeviceId(kp.deviceId, kp.publicKeyRaw))

        val derivedPub = Ed25519Identity.derivePublicKeyFromSeed(kp.privateSeedRaw)
        assertContentEquals(kp.publicKeyRaw, derivedPub)

        val msg = "ec0-android-api28-safe-identity".toByteArray(StandardCharsets.UTF_8)
        val sig = Ed25519Identity.signRawBouncyCastle(kp.privateSeedRaw, msg)
        assertEquals(64, sig.size)
        assertTrue(Ed25519Identity.verifyBouncyCastle(kp.publicKeyRaw, msg, sig))
        assertTrue(Ed25519Identity.verify(kp.publicKeyRaw, msg, sig))

        val tampered = sig.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFalse(Ed25519Identity.verifyBouncyCastle(kp.publicKeyRaw, msg, tampered))
    }

    @Test
    fun x25519BouncyCastlePathAgreesAndRejectsAllZeroLowOrderPoint() {
        val alice = X25519Handshake.generateEphemeralKeyPairBouncyCastle()
        val bob = X25519Handshake.generateEphemeralKeyPairBouncyCastle()

        val s1 = X25519Handshake.computeSharedSecretBouncyCastle(alice.privateScalarRaw, bob.publicKeyRaw)
        val s2 = X25519Handshake.computeSharedSecretBouncyCastle(bob.privateScalarRaw, alice.publicKeyRaw)
        assertEquals(32, s1.size)
        assertContentEquals(s1, s2)
        assertTrue(s1.any { it != 0.toByte() })

        val zeroPoint = ByteArray(32)
        assertFailsWith<HandshakeSecurityException> {
            X25519Handshake.computeSharedSecretBouncyCastle(alice.privateScalarRaw, zeroPoint)
        }
    }

    @Test
    fun aeadBouncyCastleCrossInteropsWithJvmAndRejectsTampering() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = "ec0-session-aad".toByteArray(StandardCharsets.UTF_8)
        val plaintext = "Hello across Android API 28 and Linux".toByteArray(StandardCharsets.UTF_8)

        val ctBc = AeadFrameCodec.encryptRawBouncyCastle(key, nonce, aad, plaintext)
        val ctJvm = AeadFrameCodec.encryptRawJvm(key, nonce, aad, plaintext)
        assertContentEquals(ctJvm, ctBc)

        val ptFromJvm = AeadFrameCodec.decryptRawJvm(key, nonce, aad, ctBc)
        val ptFromBc = AeadFrameCodec.decryptRawBouncyCastle(key, nonce, aad, ctJvm)
        assertContentEquals(plaintext, ptFromJvm)
        assertContentEquals(plaintext, ptFromBc)

        val corrupted = ctBc.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertFailsWith<AeadSecurityException> {
            AeadFrameCodec.decryptRawBouncyCastle(key, nonce, aad, corrupted)
        }
    }

    @Test
    fun fullHybridMlKemAndX25519MutualHandshakeSucceeds() {
        val phoneId = Ed25519Identity.generateBouncyCastle()
        val desktopId = Ed25519Identity.generateBouncyCastle()

        val desktopCoord = PairingCoordinator(desktopId, InMemoryPinStore(allowAutoTofuOnUnknownPeer = false))
        val phoneCoord = PairingCoordinator(phoneId, InMemoryPinStore(allowAutoTofuOnUnknownPeer = false))

        val qr = desktopCoord.generateQrPayload(alias = "Linux-PC", port = 49880, ips = listOf("127.0.0.1"))
        val parsed = phoneCoord.acceptScannedQrUri(qr.toUri())

        val initiator = X25519Handshake.InitiatorSession(
            identity = phoneId,
            alias = "Android-Phone",
            qrPairingTarget = parsed.nonce to parsed.publicKeyRaw,
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )
        val responder = X25519Handshake.ResponderSession(
            identity = desktopId,
            alias = "Linux-PC",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )

        var commitPeer: (() -> PinnedPeer)? = null
        val m1 = initiator.createClientHelloJson()
        val m2 = responder.processClientHelloAndCreateServerHello(m1) { devId, ikPub, epkI, alias, proof ->
            commitPeer = desktopCoord.prepareIncomingClientHello(devId, ikPub, epkI, alias, proof)
        }
        val m3 = initiator.processServerHelloAndCreateClientAuth(m2) { devId, rkPub, alias ->
            phoneCoord.pinStore.verifyOrPin(devId, rkPub, alias, TrustLevel.TRUSTED_QR)
        }
        val (m4, responderResult) = responder.verifyClientAuthAndCreateServerConfirm(m3)
        commitPeer?.invoke()
        val initiatorResult = initiator.verifyServerAuthConfirm(m4)

        assertTrue(initiatorResult.isPostQuantum)
        assertTrue(responderResult.isPostQuantum)
        assertContentEquals(initiatorResult.sessionKeys.sessionId, responderResult.sessionKeys.sessionId)
        assertContentEquals(initiatorResult.sessionKeys.kInitToResp, responderResult.sessionKeys.kInitToResp)
        assertContentEquals(initiatorResult.sessionKeys.kRespToInit, responderResult.sessionKeys.kRespToInit)
        assertEquals(desktopId.deviceId, initiatorResult.peerDeviceId)
        assertEquals(phoneId.deviceId, responderResult.peerDeviceId)
    }

    @Test
    fun normalizePairingUriHandlesMessagingWrappersAndLineBreaks() {
        val raw = "  `Here is my PC: ec0pair://v=1&id=abc\n&pk=def&name=Desk&nonce=1234&port=49880`  "
        val normalized = AndroidCompanionRuntime.normalizePairingUri(raw)
        assertEquals("ec0://pair?v=1&id=abc&pk=def&name=Desk&nonce=1234&port=49880", normalized)

        val friendlyConnect = AndroidCompanionRuntime.friendlyPairingError(
            stage = "CONNECT",
            alias = "Work-Laptop",
            error = ConnectException("failed to connect to /192.168.1.50 (port 49880)"),
        )
        assertTrue(friendlyConnect.contains("Work-Laptop"))
        assertTrue(friendlyConnect.contains("Wi-Fi"))
        assertFalse(friendlyConnect.contains("ConnectException"))

        val friendlyParse = AndroidCompanionRuntime.friendlyPairingError(
            stage = "URI_PARSE",
            alias = null,
            error = IllegalArgumentException("Missing 'pk' in pairing URI"),
        )
        assertTrue(friendlyParse.contains("pairing link"))
    }

    @Test
    fun incomingSessionStoreBoundsDownloadSessionsAndRejectsWrongTokens() {
        val store = IncomingSessionStore()
        val tempDir = File(System.getProperty("java.io.tmpdir"), "ec0-store-${System.nanoTime()}").apply {
            mkdirs()
        }
        try {
            val dto = FileDto(
                id = "f1",
                fileName = "photo.jpg",
                size = 1024,
                fileType = "image/jpeg",
            )
            val sender = RegisterDtoV2(
                alias = "Test-Sender",
                version = "2.1",
                fingerprint = "fp-123456",
                port = 53317,
                protocol = ProtocolType.HTTPS,
            )
            val session = store.createSession(
                sessionId = "up-1",
                senderIp = "127.0.0.1",
                sender = sender,
                files = mapOf("f1" to dto),
                destination = tempDir.toPath(),
                status = IncomingSessionStatus.PENDING,
            )
            val validToken = session.files.getValue("f1").token
            assertNull(store.validateAndClaim("up-1", "127.0.0.1", "f1", "wrong-token"))
            assertNull(store.validateAndClaim("up-1", "10.0.0.9", "f1", validToken))
            assertNotNull(store.validateAndClaim("up-1", "127.0.0.1", "f1", validToken))
            // Second claim with same single-use token must fail
            assertNull(store.validateAndClaim("up-1", "127.0.0.1", "f1", validToken))

            // Download session cap (128) must evict oldest entries
            store.createDownloadSession("dl-0", "127.0.0.1", setOf("f1"))
            assertTrue(store.validateDownloadSession("dl-0", "127.0.0.1", "f1"))
            assertFalse(store.validateDownloadSession("dl-0", "192.168.1.99", "f1"))
            for (i in 1..140) {
                store.createDownloadSession("dl-$i", "127.0.0.1", setOf("f1"))
            }
            assertFalse(store.validateDownloadSession("dl-0", "127.0.0.1", "f1"))
            assertTrue(store.validateDownloadSession("dl-140", "127.0.0.1", "f1"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
