/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidBatterySurvivalTest {
    @Test
    fun oemGuidanceMatchesAggressiveVendorsAndStockAndroid() {
        val onePlus = OemSurvivalGuide.guidanceFor("OnePlus")
        assertTrue(onePlus.aggressiveKillerRisk)
        assertTrue(onePlus.vendorFamily.contains("OxygenOS"))
        assertTrue(onePlus.steps.size >= 3)

        val samsung = OemSurvivalGuide.guidanceFor("samsung")
        assertTrue(samsung.aggressiveKillerRisk)
        assertEquals("Samsung One UI", samsung.vendorFamily)

        val xiaomi = OemSurvivalGuide.guidanceFor("Xiaomi")
        assertTrue(xiaomi.aggressiveKillerRisk)
        assertTrue(xiaomi.vendorFamily.contains("HyperOS"))

        val pixel = OemSurvivalGuide.guidanceFor("Google")
        assertFalse(pixel.aggressiveKillerRisk)
        assertEquals("Stock / Pixel Android", pixel.vendorFamily)
    }

    @Test
    fun distributionCapabilitiesMatchFlavor() {
        val channel = DistributionCapabilities.channel
        assertTrue(channel == "direct" || channel == "play")
        if (channel == "play") {
            assertFalse(DistributionCapabilities.smsContinuityEnabled)
            assertFalse(DistributionCapabilities.allFilesVfsEnabled)
        } else {
            assertTrue(DistributionCapabilities.smsContinuityEnabled)
            assertTrue(DistributionCapabilities.allFilesVfsEnabled)
        }
    }
}
