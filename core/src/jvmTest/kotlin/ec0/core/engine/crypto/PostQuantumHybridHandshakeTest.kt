/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Security & regression tests for NIST FIPS 203 ML-KEM-768 + X25519 Hybrid
 * Post-Quantum key exchange, Safety Number (SAS) symmetry, downgrade/tamper
 * resistance, and live over-the-wire forward-secret key rotation (FRAME_KEY_UPDATE).
 */
package ec0.core.engine.crypto

import ec0.core.engine.EngineConstants
import ec0.core.engine.HkdfSha256
import ec0.core.engine.transport.Ec0Client
import ec0.core.engine.transport.Ec0Server
import ec0.core.engine.transport.Ec0Session
import ec0.core.engine.transport.Ec0SessionEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PostQuantumHybridHandshakeTest {

    @Test
    fun mlKem768RoundTripAndImplicitRejectionOnTamperedCiphertext() {
        val kp = PostQuantumKem.generateMlKem768KeyPair()
        assertEquals(EngineConstants.ML_KEM_768_EK_BYTES, kp.encapsulationKeyRaw.size)

        val encap = PostQuantumKem.encapsulateMlKem768(kp.encapsulationKeyRaw)
        assertEquals(EngineConstants.ML_KEM_768_CT_BYTES, encap.ciphertext.size)
        assertEquals(EngineConstants.ML_KEM_768_SS_BYTES, encap.sharedSecret.size)

        val decapped = kp.decapsulate(encap.ciphertext)
        assertTrue(encap.sharedSecret.contentEquals(decapped), "ML-KEM-768 decapsulation must recover identical 32B secret")

        // Flip 1 bit in ciphertext -> FIPS 203 implicit rejection yields a distinct pseudorandom secret
        val tamperedCt = encap.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        val rejectedSecret = kp.decapsulate(tamperedCt)
        assertFalse(
            encap.sharedSecret.contentEquals(rejectedSecret),
            "Tampered ML-KEM-768 ciphertext must never recover the original shared secret",
        )
    }

    @Test
    fun hybridPostQuantumFourMessageHandshakeEstablishesMatchingKeysAndSafetyNumber() {
        val ik = Ed25519Identity.generate()
        val rk = Ed25519Identity.generate()
        val initStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = true)
        val respStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = true)

        val initiatorHs = X25519Handshake.InitiatorSession(
            identity = ik,
            alias = "arch-studio",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )
        val responderHs = X25519Handshake.ResponderSession(
            identity = rk,
            alias = "CPH2733",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )

        val clientHello = initiatorHs.createClientHelloJson()
        assertTrue(clientHello.contains("\"pqc_alg\":\"ML-KEM-768\""), "CLIENT_HELLO must advertise ML-KEM-768")
        assertTrue(clientHello.contains("\"pqc_ek\":"), "CLIENT_HELLO must carry ML-KEM-768 encapsulation key")

        val serverHello = responderHs.processClientHelloAndCreateServerHello(
            clientHelloJson = clientHello,
            peerAuthorizer = { devId, ikPub, _, alias, _ ->
                respStore.verifyOrPin(devId, ikPub, alias, TrustLevel.TOFU_PINNED)
            },
        )
        assertTrue(serverHello.contains("\"pqc_alg\":\"ML-KEM-768\""), "SERVER_HELLO must confirm ML-KEM-768")
        assertTrue(serverHello.contains("\"pqc_ct\":"), "SERVER_HELLO must carry ML-KEM-768 ciphertext")

        val clientAuth = initiatorHs.processServerHelloAndCreateClientAuth(
            serverHelloJson = serverHello,
            peerPinVerifier = { devId, rkPub, alias ->
                initStore.verifyOrPin(devId, rkPub, alias, TrustLevel.TOFU_PINNED)
            },
        )
        val (serverConfirm, respSession) = responderHs.verifyClientAuthAndCreateServerConfirm(clientAuth)
        val initSession = initiatorHs.verifyServerAuthConfirm(serverConfirm)

        assertTrue(initSession.isPostQuantum)
        assertTrue(respSession.isPostQuantum)
        assertEquals(EngineConstants.PQC_ALG_ML_KEM_768, initSession.pqcAlgorithm)
        assertEquals(EngineConstants.PQC_ALG_ML_KEM_768, respSession.pqcAlgorithm)
        assertEquals(initSession.sessionIdHex, respSession.sessionIdHex)
        assertEquals(initSession.safetyNumber, respSession.safetyNumber)
        assertTrue(
            Regex("^\\d{4} · \\d{4} · \\d{4} · \\d{4}$").matches(initSession.safetyNumber),
            "Safety number must be formatted as 4 groups of 4 digits (got '${initSession.safetyNumber}')",
        )

        // Verify bidirectional AEAD traffic under hybrid PQ-derived keys
        val msg = """{"pq":"verified"}""".encodeToByteArray()
        val sealed = initSession.aeadChannel.sealApplicationFrame(EngineConstants.FRAME_ENVELOPE_JSON, msg)
        val opened = respSession.aeadChannel.openApplicationFrame(sealed)
        assertTrue(opened.plaintext.contentEquals(msg))
    }

    @Test
    fun hybridKeysDifferFromClassicalX25519KeysForIdenticalClassicalInputs() {
        val z = ByteArray(32) { (it + 1).toByte() }
        val ssPq = ByteArray(32) { (0xA0 + it).toByte() }
        val pqcHash = ByteArray(32) { (0x50 + it).toByte() }
        val nonceI = ByteArray(16) { 0x11 }
        val nonceR = ByteArray(16) { 0x22 }
        val ik = ByteArray(32) { 0x33 }
        val rk = ByteArray(32) { 0x44 }
        val epkI = ByteArray(32) { 0x55 }
        val epkR = ByteArray(32) { 0x66 }

        val classical = HkdfSha256.deriveSessionKeys(z, nonceI, nonceR, ik, rk, epkI, epkR)
        val hybrid = HkdfSha256.deriveHybridPostQuantumSessionKeys(
            sharedSecretZ = z,
            pqcSharedSecret = ssPq,
            pqcTranscriptHash = pqcHash,
            nonceI = nonceI,
            nonceR = nonceR,
            ikPubRaw = ik,
            rkPubRaw = rk,
            epkIRaw = epkI,
            epkRRaw = epkR,
        )
        assertNotEquals(classical.sessionId.toList(), hybrid.sessionId.toList())
        assertNotEquals(classical.kInitToResp.toList(), hybrid.kInitToResp.toList())
        assertNotEquals(classical.kRespToInit.toList(), hybrid.kRespToInit.toList())
    }

    @Test
    fun strictPostQuantumModeRejectsDowngradeAndTamperedCiphertext() {
        val ik = Ed25519Identity.generate()
        val rk = Ed25519Identity.generate()

        // 1. Responder requires PQ, Initiator sends classical CLIENT_HELLO -> rejected
        val legacyInit = X25519Handshake.InitiatorSession(
            identity = ik,
            alias = "legacy",
            postQuantumMode = PostQuantumMode.DISABLED,
        )
        val strictResp = X25519Handshake.ResponderSession(
            identity = rk,
            alias = "strict-server",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )
        val legacyHello = legacyInit.createClientHelloJson()
        assertFailsWith<HandshakeSecurityException> {
            strictResp.processClientHelloAndCreateServerHello(legacyHello) { _, _, _, _, _ -> }
        }

        // 2. Initiator requires PQ, Responder replies classical SERVER_HELLO -> rejected
        val strictInit = X25519Handshake.InitiatorSession(
            identity = ik,
            alias = "strict-client",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )
        val legacyResp = X25519Handshake.ResponderSession(
            identity = rk,
            alias = "legacy-server",
            postQuantumMode = PostQuantumMode.DISABLED,
        )
        val pqHello = strictInit.createClientHelloJson()
        val downgradedServerHello = legacyResp.processClientHelloAndCreateServerHello(pqHello) { _, _, _, _, _ -> }
        assertFailsWith<HandshakeSecurityException> {
            strictInit.processServerHelloAndCreateClientAuth(downgradedServerHello) { _, _, _ -> }
        }

        // 3. MITM mutates pqc_ct in SERVER_HELLO -> Ed25519 transcript signature verification fails
        val pqInit = X25519Handshake.InitiatorSession(
            identity = ik,
            alias = "client",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )
        val pqResp = X25519Handshake.ResponderSession(
            identity = rk,
            alias = "server",
            postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
        )
        val validServerHello = pqResp.processClientHelloAndCreateServerHello(pqInit.createClientHelloJson()) { _, _, _, _, _ -> }
        val obj = Json.parseToJsonElement(validServerHello) as JsonObject
        val origCt = (obj["pqc_ct"] as JsonPrimitive).content
        val flippedChar = if (origCt[0] == 'A') 'B' else 'A'
        val tamperedJson = validServerHello.replace(origCt, flippedChar + origCt.substring(1))
        assertFailsWith<HandshakeSecurityException> {
            pqInit.processServerHelloAndCreateClientAuth(tamperedJson) { _, _, _ -> }
        }
    }

    @Test
    fun liveEc0SessionNegotiatesMlKem768AndRotatesKeysOverWire() {
        val serverId = Ed25519Identity.generate()
        val clientId = Ed25519Identity.generate()
        val serverCoord = PairingCoordinator(serverId, InMemoryPinStore(allowAutoTofuOnUnknownPeer = true))
        val clientCoord = PairingCoordinator(clientId, InMemoryPinStore(allowAutoTofuOnUnknownPeer = true))

        val serverSessionRef = AtomicReference<Ec0Session?>(null)
        val serverReadyLatch = CountDownLatch(1)

        val server = Ec0Server(
            localIdentity = serverId,
            localAlias = "linux-pq",
            pairingCoordinator = serverCoord,
            bindPort = 0,
            pingIntervalMs = 0L,
            onSessionAuthenticated = { session ->
                serverSessionRef.set(session)
                serverReadyLatch.countDown()
            },
        )
        server.start()
        try {
            val client = Ec0Client(
                localIdentity = clientId,
                localAlias = "android-pq",
                pairingCoordinator = clientCoord,
                pingIntervalMs = 0L,
            )
            val clientSession = client.connectDirect("127.0.0.1", server.boundPort)
            try {
                assertTrue(serverReadyLatch.await(5, TimeUnit.SECONDS))
                val serverSession = assertNotNull(serverSessionRef.get())

                // Default transport negotiates Hybrid ML-KEM-768 + X25519 automatically
                assertTrue(clientSession.isPostQuantum)
                assertTrue(serverSession.isPostQuantum)
                assertEquals(clientSession.safetyNumber, serverSession.safetyNumber)
                assertEquals(0, clientSession.rekeyEpoch)
                assertEquals(0, serverSession.rekeyEpoch)

                // Perform live over-the-wire forward-secret key rotation (epoch 0 -> 1)
                val newEpoch = clientSession.rotateSessionKeys()
                assertEquals(1, newEpoch)
                assertEquals(1, clientSession.rekeyEpoch)

                // Send encrypted application envelope under rotated epoch #1 keys
                clientSession.sendCmd(cmdType = "pq_rekey_probe", category = "system")

                // Server transparently processes FRAME_KEY_UPDATE then decrypts the probe under epoch #1
                val event = serverSession.receiveEvent()
                assertTrue(event is Ec0SessionEvent.ControlEnvelope)
                assertEquals("pq_rekey_probe", event.envelope.bodyType)
                assertEquals(1, serverSession.rekeyEpoch)
            } finally {
                clientSession.close()
                serverSessionRef.get()?.close()
            }
        } finally {
            server.close()
        }
    }
}
