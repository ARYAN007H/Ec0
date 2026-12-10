/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * End-to-end integration tests for:
 *  1. Zero-knowledge blind relay (`EC0-RELAY-V1`) carrying a full 4-message
 *     ML-KEM-768 + X25519 + Ed25519 handshake + AEAD encrypted continuity messages
 *     while proving the relay sees zero plaintext.
 *  2. One-click peer revocation & session kill (`revokePeerAndKillSession`).
 *  3. Local Ed25519 identity rotation (`PersistentIdentityStore.rotateIdentity`).
 */
package ec0.core.engine

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.HandshakeSecurityException
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.crypto.PairingCoordinator
import ec0.core.engine.crypto.PersistentIdentityStore
import ec0.core.engine.crypto.PostQuantumMode
import ec0.core.engine.transport.BlindRelayConfig
import ec0.core.engine.transport.BlindRelayTransport
import ec0.core.engine.transport.Ec0Client
import ec0.core.engine.transport.Ec0Session
import ec0.core.engine.transport.Ec0SessionEvent
import ec0.core.engine.transport.Ec0WsCodec
import ec0.core.engine.transport.RelayRole
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlindRelayAndRevocationTest {

    @Test
    fun blindRelayCarriesFullPostQuantumHandshakeAndHidesPlaintext() {
        val desktopId = Ed25519Identity.generate()
        val phoneId = Ed25519Identity.generate()
        val roomA = BlindRelayTransport.deriveRoomToken(desktopId.deviceId, phoneId.deviceId)
        val roomB = BlindRelayTransport.deriveRoomToken(phoneId.deviceId, desktopId.deviceId)
        assertEquals(roomA, roomB, "Blind relay room token must be role-symmetric")
        assertEquals(64, roomA.length)

        // Spin up a minimal loopback blind relay implementing EC0-RELAY-V1 and recording every relayed byte.
        val relayWireCapture = ByteArrayOutputStream()
        val relayServer = ServerSocket(0)
        val relayPort = relayServer.localPort
        val relayThread = thread(isDaemon = true, name = "test-blind-relay") {
            try {
                val s1 = relayServer.accept()
                val h1 = BlindRelayTransport.readAsciiLineUnbuffered(s1.getInputStream())
                require(h1 != null && h1.startsWith("EC0-RELAY-V1 $roomA ")) { "Unexpected relay header: $h1" }
                s1.getOutputStream().write("WAIT\r\n".encodeToByteArray())
                s1.getOutputStream().flush()

                val s2 = relayServer.accept()
                val h2 = BlindRelayTransport.readAsciiLineUnbuffered(s2.getInputStream())
                require(h2 != null && h2.startsWith("EC0-RELAY-V1 $roomA ")) { "Unexpected relay header 2: $h2" }
                s1.getOutputStream().write("PAIRED\r\n".encodeToByteArray())
                s1.getOutputStream().flush()
                s2.getOutputStream().write("PAIRED\r\n".encodeToByteArray())
                s2.getOutputStream().flush()

                fun pipe(src: Socket, dst: Socket) = thread(isDaemon = true) {
                    val buf = ByteArray(4096)
                    try {
                        val inp = src.getInputStream()
                        val out = dst.getOutputStream()
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            synchronized(relayWireCapture) {
                                relayWireCapture.write(buf, 0, n)
                            }
                            out.write(buf, 0, n)
                            out.flush()
                        }
                    } catch (_: Exception) {
                    } finally {
                        runCatching { dst.shutdownOutput() }
                    }
                }
                val t1 = pipe(s1, s2)
                val t2 = pipe(s2, s1)
                t1.join(5_000)
                t2.join(5_000)
                runCatching { s1.close() }
                runCatching { s2.close() }
            } catch (_: Exception) {
            }
        }

        val relayCfg = BlindRelayConfig(
            host = "127.0.0.1",
            port = relayPort,
            authToken = "test-relay-secret",
            enabled = true,
        )

        val desktopPins = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false)
        val phonePins = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false)
        val desktopPairing = PairingCoordinator(identity = desktopId, pinStore = desktopPins)
        val phonePairing = PairingCoordinator(identity = phoneId, pinStore = phonePins)
        val qr = desktopPairing.generateQrPayload(alias = "ThinkPad", port = 49880)
        phonePairing.acceptScannedQrUri(qr.toUri())

        val secretClipboardText = "TOP_SECRET_OFF_LAN_CLIPBOARD_992817"
        val receivedText = AtomicReference<String?>(null)
        val responderError = AtomicReference<Throwable?>(null)
        val responderDone = CountDownLatch(1)

        val responderThread = thread(isDaemon = true, name = "relay-responder") {
            try {
                val sock = BlindRelayTransport.connectAndPair(
                    config = relayCfg,
                    roomToken = roomA,
                    role = RelayRole.RESPONDER,
                    pairTimeoutMs = 5_000,
                )
                val inp = DataInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val reqHeader = Ec0WsCodec.readHttpHeaderBlock(inp)
                val req = Ec0WsCodec.parseClientUpgradeRequest(reqHeader)
                val clientKey = req.headers["sec-websocket-key"] ?: error("Missing WS key")
                out.write(Ec0WsCodec.buildServerUpgradeResponse(clientKey).toByteArray(Charsets.US_ASCII))
                out.flush()

                val session = Ec0Session.performResponderHandshake(
                    socket = sock,
                    input = inp,
                    output = out,
                    localIdentity = desktopId,
                    localAlias = "ThinkPad",
                    pairingCoordinator = desktopPairing,
                    postQuantumMode = PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED,
                )
                val event = session.receiveEvent()
                if (event is Ec0SessionEvent.ControlEnvelope) {
                    receivedText.set(event.envelope.msgBody.toString())
                }
                session.close()
            } catch (t: Throwable) {
                responderError.set(t)
            } finally {
                responderDone.countDown()
            }
        }

        // Wait briefly so responder registers WAIT first
        Thread.sleep(150)

        val client = Ec0Client(
            localIdentity = phoneId,
            localAlias = "Pixel-9",
            pairingCoordinator = phonePairing,
            postQuantumModeProvider = { PostQuantumMode.HYBRID_ML_KEM_768_REQUIRED },
        )
        val clientSession = client.connectViaBlindRelay(
            peerDeviceId = desktopId.deviceId,
            relayConfig = relayCfg,
            qrPairingTarget = qr.nonce to qr.publicKeyRaw,
            pairTimeoutMs = 5_000,
        )
        assertTrue(clientSession.isPostQuantum, "Relayed session MUST negotiate ML-KEM-768 post-quantum KEM")
        clientSession.sendCmd(
            cmdType = "clipboard_sync",
            cmdBody = buildJsonObject { put("text", secretClipboardText) },
        )

        assertTrue(responderDone.await(10, TimeUnit.SECONDS), "Responder should receive encrypted relayed frame")
        assertNull(responderError.get(), "Responder encountered error: ${responderError.get()}")
        assertTrue(
            receivedText.get()?.contains(secretClipboardText) == true,
            "Responder must decrypt relayed clipboard payload cleanly",
        )

        // Zero-knowledge assertion: the blind relay's captured wire stream MUST NEVER contain plaintext!
        val capturedText = synchronized(relayWireCapture) {
            relayWireCapture.toByteArray().toString(Charsets.ISO_8859_1)
        }
        assertFalse(
            capturedText.contains(secretClipboardText),
            "Blind relay MUST NOT observe plaintext clipboard data on the wire!",
        )

        clientSession.close()
        responderThread.join(2_000)
        runCatching { relayServer.close() }
        relayThread.join(2_000)
    }

    @Test
    fun oneClickRevocationKillsSessionAndBlocksReconnect() {
        val desktopId = Ed25519Identity.generate()
        val phoneId = Ed25519Identity.generate()
        val desktopNode = Ec0EngineNode(
            localIdentity = desktopId,
            displayName = "ThinkPad",
            listenPort = 0,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
        )
        val phoneNode = Ec0EngineNode(
            localIdentity = phoneId,
            displayName = "Pixel-9",
            listenPort = 0,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
        )
        try {
            desktopNode.startServer(startMdns = false)
            val port = desktopNode.server.boundPort
            val qr = desktopNode.generatePairingQr(ips = listOf("127.0.0.1"))
            val session = phoneNode.pairAndConnectWithQrUri(qr.toUri())
            assertFalse(session.isClosed)
            Thread.sleep(100)

            // One-click revoke on desktop: immediately drops active session & deletes peer pin
            val revoked = desktopNode.revokePeerAndKillSession(phoneId.deviceId)
            assertTrue(revoked)
            assertNull(desktopNode.pinStore.get(phoneId.deviceId), "Revoked peer pin must be removed")
            assertNull(desktopNode.activeSessionFor(phoneId.deviceId), "Revoked peer session must be dropped")

            // Lost phone attempting to reconnect without fresh QR pairing MUST be rejected
            var rejected = false
            try {
                phoneNode.connectToPeer(
                    peerDeviceId = desktopId.deviceId,
                    explicitHost = "127.0.0.1",
                    explicitPort = port,
                )
            } catch (_: HandshakeSecurityException) {
                rejected = true
            } catch (_: Exception) {
                rejected = true
            }
            assertTrue(rejected, "Revoked device must not be able to reconnect without fresh QR pairing")
        } finally {
            phoneNode.close()
            desktopNode.close()
        }
    }

    @Test
    fun identityRotationReplacesSealedKeypairAtomically() {
        val dir = Files.createTempDirectory("ec0-id-rotate").toFile()
        try {
            val store = PersistentIdentityStore(dir)
            val original = store.loadOrCreateIdentity()
            val rotated = store.rotateIdentity()
            assertNotEquals(original.deviceId, rotated.deviceId)

            val reloaded = PersistentIdentityStore(dir).loadOrCreateIdentity()
            assertEquals(rotated.deviceId, reloaded.deviceId)
            assertTrue(rotated.publicKeyRaw.contentEquals(reloaded.publicKeyRaw))
        } finally {
            dir.deleteRecursively()
        }
    }
}
