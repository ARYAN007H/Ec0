/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Security hardening regression tests covering PR #40 audit findings:
 *  1. WebDAV Host header validation rejects DNS-rebinding Host values.
 *  2. Deferred QR pinning: failed CLIENT_AUTH neither writes a pin nor burns the QR token.
 */
package ec0.core.engine

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.HandshakeSecurityException
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.crypto.PairingCoordinator
import ec0.core.engine.services.VfsLoopbackWebDavServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditHardeningRegressionTest {

    @Test
    fun webDavHostValidatorBlocksDnsRebindingAndAllowsLoopback() {
        assertTrue(VfsLoopbackWebDavServer.isAllowedLoopbackHost("127.0.0.1:53320"))
        assertTrue(VfsLoopbackWebDavServer.isAllowedLoopbackHost("127.0.0.1"))
        assertTrue(VfsLoopbackWebDavServer.isAllowedLoopbackHost("localhost:53320"))
        assertTrue(VfsLoopbackWebDavServer.isAllowedLoopbackHost("LOCALHOST"))
        assertTrue(VfsLoopbackWebDavServer.isAllowedLoopbackHost("[::1]:53320"))
        assertTrue(VfsLoopbackWebDavServer.isAllowedLoopbackHost(null))

        assertFalse(VfsLoopbackWebDavServer.isAllowedLoopbackHost("evil.example.com"))
        assertFalse(VfsLoopbackWebDavServer.isAllowedLoopbackHost("127.0.0.1.evil.com:53320"))
        assertFalse(VfsLoopbackWebDavServer.isAllowedLoopbackHost("192.168.1.42:53320"))
        assertFalse(VfsLoopbackWebDavServer.isAllowedLoopbackHost(""))
    }

    @Test
    fun qrPinningDoesNotCommitOrConsumeTokenBeforeClientAuthVerifies() {
        val desktopId = Ed25519Identity.generate()
        val phoneId = Ed25519Identity.generate()
        val pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false)
        val coordinator = PairingCoordinator(
            identity = desktopId,
            pinStore = pinStore,
        )

        val qr = coordinator.generateQrPayload(
            alias = "ThinkPad",
            port = 49880,
            ips = listOf("127.0.0.1"),
            nowMs = 1_000L,
        )
        val fakeEpk = ByteArray(32) { (it + 7).toByte() }
        val proofHex = EngineIdentity.computePairingProof(
            nonceQr16 = qr.nonce,
            ikPubRaw32 = phoneId.publicKeyRaw,
            rkPubRaw32 = desktopId.publicKeyRaw,
            epkIRaw32 = fakeEpk,
        )

        // Phase 1: CLIENT_HELLO prepares commit without mutating pinStore or consuming QR nonce
        val commit = coordinator.prepareIncomingClientHello(
            clientDeviceId = phoneId.deviceId,
            ikPubRaw32 = phoneId.publicKeyRaw,
            epkIRaw32 = fakeEpk,
            clientAlias = "Spoofed-Before-Auth",
            pairingProofHex = proofHex,
            nowMs = 1_500L,
        )
        assertNull(
            pinStore.get(phoneId.deviceId),
            "Peer must NOT be pinned before CLIENT_AUTH Ed25519 signature verification",
        )

        // Because the spoofed caller never completed CLIENT_AUTH, a legitimate caller can still use the QR token
        val legitimateCommit = coordinator.prepareIncomingClientHello(
            clientDeviceId = phoneId.deviceId,
            ikPubRaw32 = phoneId.publicKeyRaw,
            epkIRaw32 = fakeEpk,
            clientAlias = "Pixel-9-Pro",
            pairingProofHex = proofHex,
            nowMs = 2_000L,
        )
        legitimateCommit.invoke()
        assertNotNull(pinStore.get(phoneId.deviceId), "Peer must be pinned once CLIENT_AUTH commits")

        // Second commit with the same single-use QR token must now fail
        var threw = false
        try {
            commit.invoke()
        } catch (_: HandshakeSecurityException) {
            threw = true
        }
        assertTrue(threw, "Reusing an already-consumed single-use QR token must throw")
        assertEquals("Pixel-9-Pro", pinStore.get(phoneId.deviceId)?.alias)
    }
}
