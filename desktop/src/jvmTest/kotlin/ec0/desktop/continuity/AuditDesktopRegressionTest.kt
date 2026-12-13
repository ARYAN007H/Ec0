/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression tests for desktop Wayland input overlay isolation (BUG-04) and
 * honest capability advertising for Remote Trackpad / uinput (BUG-05).
 */
package ec0.desktop.continuity

import ec0.core.engine.EngineCapability
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditDesktopRegressionTest {

    @Test
    fun universalControlOverlayDetectsWaylandSessions() {
        assertTrue(
            UniversalControlInputOverlay.isWaylandSession(
                waylandDisplay = "wayland-1",
                xdgSessionType = null,
            ),
        )
        assertTrue(
            UniversalControlInputOverlay.isWaylandSession(
                waylandDisplay = "",
                xdgSessionType = "Wayland",
            ),
        )
        assertFalse(
            UniversalControlInputOverlay.isWaylandSession(
                waylandDisplay = null,
                xdgSessionType = "x11",
            ),
        )
        assertFalse(
            UniversalControlInputOverlay.isWaylandSession(
                waylandDisplay = "",
                xdgSessionType = "",
            ),
        )
    }

    @Test
    fun desktopBeaconOmitsInputCapabilityWhenInjectionUnavailable() {
        val withoutInput = desktopBeaconCapabilities(
            mediaControlSupported = false,
            inputInjectionReady = false,
        )
        assertFalse(
            EngineCapability.INPUT in withoutInput,
            "Desktop must not advertise input capability when /dev/uinput and ydotoold are unavailable",
        )
        assertTrue(EngineCapability.CLIPBOARD in withoutInput)
        assertTrue(EngineCapability.FILE in withoutInput)

        val withInput = desktopBeaconCapabilities(
            mediaControlSupported = false,
            inputInjectionReady = true,
        )
        assertTrue(EngineCapability.INPUT in withInput)
    }
}
