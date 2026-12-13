/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression tests for handoff URL normalization (BUG-11) and WCAG 2.2
 * non-text outline contrast on light themes (Part 3 #7).
 */
package ec0.ui

import androidx.compose.ui.graphics.Color
import ec0.ui.panels.normalizeHandoffUrlInput
import ec0.ui.theme.Ec0Seed
import ec0.ui.theme.resolveEc0ColorScheme
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditUiRegressionTest {

    @Test
    fun normalizeHandoffUrlInputAutoPrependsHttpsAndRejectsUnsafeSchemes() {
        assertEquals("https://google.com", normalizeHandoffUrlInput("google.com"))
        assertEquals("https://github.com/ARYAN007H/Ec0", normalizeHandoffUrlInput("  github.com/ARYAN007H/Ec0  "))
        assertEquals("http://192.168.1.10:8080/test", normalizeHandoffUrlInput("http://192.168.1.10:8080/test"))
        assertEquals("https://example.org:8443/path", normalizeHandoffUrlInput("example.org:8443/path"))

        assertNull(normalizeHandoffUrlInput(""))
        assertNull(normalizeHandoffUrlInput("   "))
        assertNull(normalizeHandoffUrlInput("javascript:alert(1)"))
        assertNull(normalizeHandoffUrlInput("file:///etc/passwd"))
        assertNull(normalizeHandoffUrlInput("data:text/html,<h1>x</h1>"))
        assertNull(normalizeHandoffUrlInput("not a url"))
        assertNull(normalizeHandoffUrlInput("localhost"))
    }

    @Test
    fun lightThemeOutlinesMeetWcag22ThreeToOneContrast() {
        val daylight = resolveEc0ColorScheme(dark = false, seed = Ec0Seed.ARCHITECTURAL)
        val studio = resolveEc0ColorScheme(dark = false, seed = Ec0Seed.STUDIO)

        val daylightRatio = contrastRatio(daylight.outline, daylight.surface)
        val studioRatio = contrastRatio(studio.outline, studio.surface)

        assertTrue(
            daylightRatio >= 3.0,
            "DaylightLight outline contrast on surface must be >= 3.0:1 (was $daylightRatio)",
        )
        assertTrue(
            studioRatio >= 3.0,
            "StudioLight outline contrast on surface must be >= 3.0:1 (was $studioRatio)",
        )
    }

    private fun relativeLuminance(c: Color): Double {
        fun lin(channel: Float): Double {
            val v = channel.toDouble()
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
    }

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}
