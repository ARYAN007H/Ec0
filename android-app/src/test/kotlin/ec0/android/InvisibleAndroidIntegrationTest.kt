/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.android

import android.content.Intent
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InvisibleAndroidIntegrationTest {

    @Test
    fun quickShareRoutesUrlsToHandoffAndPlainTextToClipboard() {
        val urlDecision = QuickShareRouter.decide(
            action = Intent.ACTION_SEND,
            rawUriStrings = emptyList(),
            sharedText = "https://github.com/ARYAN007H/Ec0",
            processText = null,
            hasPairedPeers = true,
        )
        assertEquals(QuickShareDecision.HandOffUrl("https://github.com/ARYAN007H/Ec0"), urlDecision)

        val textDecision = QuickShareRouter.decide(
            action = Intent.ACTION_SEND,
            rawUriStrings = emptyList(),
            sharedText = "Meet me at 5pm near the station",
            processText = null,
            hasPairedPeers = true,
        )
        assertEquals(QuickShareDecision.PushClipboardText("Meet me at 5pm near the station"), textDecision)
    }

    @Test
    fun processTextSelectionRoutesLinksAndSnippetsSilently() {
        val linkSel = QuickShareRouter.decide(
            action = Intent.ACTION_PROCESS_TEXT,
            rawUriStrings = emptyList(),
            sharedText = null,
            processText = "https://example.org/docs",
            hasPairedPeers = true,
        )
        assertEquals(QuickShareDecision.HandOffUrl("https://example.org/docs"), linkSel)

        val snippetSel = QuickShareRouter.decide(
            action = Intent.ACTION_PROCESS_TEXT,
            rawUriStrings = emptyList(),
            sharedText = null,
            processText = "OTP 918273",
            hasPairedPeers = true,
        )
        assertEquals(QuickShareDecision.PushClipboardText("OTP 918273"), snippetSel)
    }

    @Test
    fun quickShareBlocksUnsafeFileAndSelfProviderUrisAndAllowsValidContentUris() {
        val blocked = QuickShareRouter.decide(
            action = Intent.ACTION_SEND,
            rawUriStrings = listOf("file:///data/data/ec0.android/files/secret", "content://ec0.android.fileprovider/x"),
            sharedText = null,
            processText = null,
            hasPairedPeers = true,
        )
        assertEquals(QuickShareDecision.BlockedUnsafeUri, blocked)

        val allowed = QuickShareRouter.decide(
            action = Intent.ACTION_SEND_MULTIPLE,
            rawUriStrings = listOf(
                "content://media/external/images/media/101",
                "file:///etc/passwd",
                "content://com.android.providers.downloads.documents/document/42",
            ),
            sharedText = null,
            processText = null,
            hasPairedPeers = true,
        )
        assertEquals(
            QuickShareDecision.SendFiles(
                listOf(
                    "content://media/external/images/media/101",
                    "content://com.android.providers.downloads.documents/document/42",
                ),
            ),
            allowed,
        )
    }

    @Test
    fun quickShareFallsBackToMainAppWhenUnpaired() {
        val decision = QuickShareRouter.decide(
            action = Intent.ACTION_SEND,
            rawUriStrings = emptyList(),
            sharedText = "https://example.com",
            processText = null,
            hasPairedPeers = false,
        )
        assertEquals(QuickShareDecision.OpenMainApp, decision)
    }

    @Test
    fun bootPolicyAutoStartsOnlyWhenRealPersistentPinStoreHasPeers() {
        val dir = createTempDirectory("ec0-boot-test").toFile()
        try {
            assertFalse(Ec0BootPolicy.shouldAutoStartOnBoot(dir))

            // Empty real store must NOT trigger boot auto-start
            val storeFile = File(dir, "pinned_peers.json")
            val pinStore = ec0.core.engine.crypto.PersistentPinStore(storeFile = storeFile)
            assertFalse(Ec0BootPolicy.shouldAutoStartOnBoot(dir))

            // Real PersistentPinStore writes {"version":1,"peers":[{"device_id":...}]}
            val peerIdentity = ec0.core.engine.crypto.Ed25519Identity.generate()
            pinStore.verifyOrPin(
                deviceId = peerIdentity.deviceId,
                publicKeyRaw = peerIdentity.publicKeyRaw,
                alias = "ThinkPad-Linux",
                trustLevel = ec0.core.engine.crypto.TrustLevel.TRUSTED_QR,
            )
            assertTrue(storeFile.isFile, "PersistentPinStore should persist pinned_peers.json")
            assertTrue(
                Ec0BootPolicy.shouldAutoStartOnBoot(dir),
                "Boot policy must detect real snake_case device_id records written by PersistentPinStore",
            )

            // Unpairing the last peer must disable boot auto-start again
            pinStore.unpair(peerIdentity.deviceId)
            assertFalse(Ec0BootPolicy.shouldAutoStartOnBoot(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
