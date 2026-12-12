/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Verifies concurrent multi-device fan-out from a desktop node to multiple
 * simultaneously connected paired devices (phone + tablet):
 *  - broadcastFocusModeToAll propagates Focus/DND state to all active peers
 *  - broadcastBrowserTabToAll propagates Browser Tab Handoff to all active peers
 */
package ec0.core.engine

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.core.engine.protocol.BrowserTabHandoffInfo
import ec0.core.engine.protocol.FocusSyncProtocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MultiDeviceConcurrentBroadcastTest {

    @Test
    fun desktopBroadcastsFocusAndBrowserTabToMultipleConnectedPeersSimultaneously() {
        val desktopId = Ed25519Identity.generate()
        val phoneId = Ed25519Identity.generate()
        val tabletId = Ed25519Identity.generate()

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
        val tabletNode = Ec0EngineNode(
            localIdentity = tabletId,
            displayName = "Tab-S9",
            listenPort = 0,
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
        )

        val focusLatch = CountDownLatch(2)
        val tabLatch = CountDownLatch(2)

        phoneNode.focusSyncService.onLocalFocusAppliedHandler = { info ->
            if (info.mode == FocusSyncProtocol.MODE_WORK) focusLatch.countDown()
        }
        tabletNode.focusSyncService.onLocalFocusAppliedHandler = { info ->
            if (info.mode == FocusSyncProtocol.MODE_WORK) focusLatch.countDown()
        }
        phoneNode.browserTabHandoffService.onRemoteTabReceivedHandler = { info ->
            if (info.url == "https://ec0.dev/docs") tabLatch.countDown()
        }
        tabletNode.browserTabHandoffService.onRemoteTabReceivedHandler = { info ->
            if (info.url == "https://ec0.dev/docs") tabLatch.countDown()
        }

        try {
            desktopNode.startServer(startMdns = false)

            // Pair and connect phone + tablet concurrently to the same desktop node
            val qrForPhone = desktopNode.generatePairingQr(ips = listOf("127.0.0.1"))
            val phoneSession = phoneNode.pairAndConnectWithQrUri(qrForPhone.toUri())

            val qrForTablet = desktopNode.generatePairingQr(ips = listOf("127.0.0.1"))
            val tabletSession = tabletNode.pairAndConnectWithQrUri(qrForTablet.toUri())

            // Wait briefly for desktop accept loop to register both responder sessions
            val deadline = System.currentTimeMillis() + 5_000L
            while (desktopNode.activeSessions().size < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }
            assertEquals(2, desktopNode.activeSessions().size, "Desktop should maintain 2 concurrent active sessions")

            // 1. Broadcast Focus mode to all connected devices
            val (focusState, focusSyncedCount) = desktopNode.broadcastFocusModeToAll(
                mode = FocusSyncProtocol.MODE_WORK,
                source = "manual",
            )
            assertEquals(FocusSyncProtocol.MODE_WORK, focusState.mode)
            assertEquals(2, focusSyncedCount, "Focus update must fan out to both connected devices")
            assertTrue(focusLatch.await(5, TimeUnit.SECONDS), "Both phone and tablet must receive Focus update")
            assertEquals(FocusSyncProtocol.MODE_WORK, phoneNode.focusSyncService.focusState.value.mode)
            assertEquals(FocusSyncProtocol.MODE_WORK, tabletNode.focusSyncService.focusState.value.mode)

            // 2. Broadcast Browser Tab Handoff to all connected devices
            val tabInfo = BrowserTabHandoffInfo(
                tabId = "tab-multi-1",
                url = "https://ec0.dev/docs",
                title = "ec0 Protocol Spec",
                browserName = "Firefox",
                mediaPositionSec = 42,
                mediaDurationSec = 180,
                timestampMs = System.currentTimeMillis(),
            )
            val tabSyncedCount = desktopNode.broadcastBrowserTabToAll(tabInfo)
            assertEquals(2, tabSyncedCount, "Browser tab handoff must fan out to both connected devices")
            assertTrue(tabLatch.await(5, TimeUnit.SECONDS), "Both phone and tablet must receive Browser Tab Handoff")
            assertEquals("https://ec0.dev/docs", phoneNode.browserTabHandoffService.activeRemoteTab.value?.url)
            assertEquals("https://ec0.dev/docs", tabletNode.browserTabHandoffService.activeRemoteTab.value?.url)

            phoneSession.close()
            tabletSession.close()
        } finally {
            phoneNode.close()
            tabletNode.close()
            desktopNode.close()
        }
    }
}
