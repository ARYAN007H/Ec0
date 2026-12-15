/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression tests for desktop startup resilience:
 *  - Launching GUI when headless `ec0 --daemon` is running must open a real window
 *    instead of exiting immediately on a headless `show_window` reply.
 *  - Skiko/OpenGL graphics failures are classified accurately for SOFTWARE fallback.
 */
package ec0.desktop

import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.InMemoryPinStore
import ec0.desktop.continuity.ContinuityHubController
import ec0.desktop.continuity.handleDaemonIpcCommandImpl
import ec0.desktop.ui.isGraphicsOrSkikoFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupResilienceTest {

    @Test
    fun headlessShowWindowReplyDoesNotSuppressGuiLaunch() {
        assertFalse(didGuiInstanceAcceptWindowCommand(null))
        assertFalse(
            didGuiInstanceAcceptWindowCommand(
                buildJsonObject {
                    put("ok", false)
                    put("has_window", false)
                    put("headless", true)
                },
            ),
        )
        assertFalse(
            didGuiInstanceAcceptWindowCommand(
                buildJsonObject {
                    put("ok", true)
                    put("has_window", false)
                    put("headless", true)
                },
            ),
        )
        assertTrue(
            didGuiInstanceAcceptWindowCommand(
                buildJsonObject {
                    put("ok", true)
                    put("has_window", true)
                    put("headless", false)
                },
            ),
        )
        // Legacy GUI replies without explicit has_window remain accepted
        assertTrue(didGuiInstanceAcceptWindowCommand(buildJsonObject { put("ok", true) }))
    }

    @Test
    fun headlessHubReportsHasWindowFalseOnShowWindowAndStatus() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hub = ContinuityHubController(
            scope = scope,
            localIdentity = Ed25519Identity.generate(),
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            peerGrantsFile = null,
            hasGuiWindow = false,
        )
        try {
            val showReply = hub.handleDaemonIpcCommandImpl("show_window", buildJsonObject {})
            assertEquals("false", (showReply["ok"] as? JsonPrimitive)?.content)
            assertEquals("false", (showReply["has_window"] as? JsonPrimitive)?.content)
            assertEquals("true", (showReply["headless"] as? JsonPrimitive)?.content)

            val statusReply = hub.handleDaemonIpcCommandImpl("status", buildJsonObject {})
            assertEquals("true", (statusReply["ok"] as? JsonPrimitive)?.content)
            assertEquals("false", (statusReply["has_window"] as? JsonPrimitive)?.content)
            assertEquals("true", (statusReply["headless"] as? JsonPrimitive)?.content)
        } finally {
            hub.close()
            scope.cancel()
        }
    }

    @Test
    fun guiHubReportsHasWindowTrueOnShowWindow() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hub = ContinuityHubController(
            scope = scope,
            localIdentity = Ed25519Identity.generate(),
            pinStore = InMemoryPinStore(allowAutoTofuOnUnknownPeer = false),
            peerGrantsFile = null,
            hasGuiWindow = true,
        )
        try {
            val showReply = hub.handleDaemonIpcCommandImpl("show_window", buildJsonObject {})
            assertEquals("true", (showReply["ok"] as? JsonPrimitive)?.content)
            assertEquals("true", (showReply["has_window"] as? JsonPrimitive)?.content)
            assertEquals("false", (showReply["headless"] as? JsonPrimitive)?.content)
        } finally {
            hub.close()
            scope.cancel()
        }
    }

    @Test
    fun graphicsFailureClassifierIdentifiesSkikoAndNativeRenderErrors() {
        assertTrue(isGraphicsOrSkikoFailure(UnsatisfiedLinkError("libskiko-linux-x64.so")))
        assertTrue(isGraphicsOrSkikoFailure(RuntimeException("Failed to initialize OpenGL context")))
        assertTrue(isGraphicsOrSkikoFailure(RuntimeException("outer", IllegalStateException("GLX fbconfig unavailable"))))
        assertFalse(isGraphicsOrSkikoFailure(IllegalArgumentException("invalid port")))
    }
}
