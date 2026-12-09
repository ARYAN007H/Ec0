/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Android continuity polish unit tests:
 *  - Live Android LinkTelemetryUi calculation (grade, jitter, bitrate)
 *  - Notification self-echo suppression for ec0.android package
 */
package ec0.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidContinuityPolishTest {

    @Test
    fun computeAndroidLinkTelemetryReportsLiveGradesInsteadOfOffline() {
        val offline = computeAndroidLinkTelemetry(connected = false, rttSamplesMs = emptyList())
        assertEquals("Offline", offline.gradeLabel)
        assertEquals(0, offline.recommendedBitrateMbps)

        val excellent = computeAndroidLinkTelemetry(connected = true, rttSamplesMs = listOf(3, 5, 4, 6))
        assertEquals("Excellent", excellent.gradeLabel)
        assertEquals("Wi-Fi Encrypted", excellent.transportLabel)
        assertEquals(16, excellent.recommendedBitrateMbps)
        assertTrue(excellent.jitterMs in 1..3)

        val good = computeAndroidLinkTelemetry(connected = true, rttSamplesMs = listOf(22, 28, 25))
        assertEquals("Good", good.gradeLabel)
        assertEquals(12, good.recommendedBitrateMbps)

        val fair = computeAndroidLinkTelemetry(connected = true, rttSamplesMs = listOf(75, 85))
        assertEquals("Fair", fair.gradeLabel)
        assertEquals(8, fair.recommendedBitrateMbps)

        val degraded = computeAndroidLinkTelemetry(connected = true, rttSamplesMs = listOf(160, 180))
        assertEquals("Degraded", degraded.gradeLabel)
        assertEquals(4, degraded.recommendedBitrateMbps)
    }

    @Test
    fun notificationRelaySuppressesOwnEc0PackageToPreventEchoLoops() {
        val own = ExtractedStatusBarNotification(
            key = "0|ec0.android|1|null|1000",
            id = 1,
            tag = null,
            packageName = "ec0.android",
            appName = "ec0",
            rawTitle = "Paired PC",
            rawText = "Mirrored notification",
            rawBigText = null,
            postTimeMs = 1_000L,
            isOngoing = false,
        )
        assertTrue(NotificationRelayMapper.shouldSuppressNotification(own))

        val whatsapp = own.copy(
            key = "0|com.whatsapp|2|null|1001",
            packageName = "com.whatsapp",
            appName = "WhatsApp",
            rawTitle = "Alex",
            rawText = "See you at 5!",
        )
        assertFalse(NotificationRelayMapper.shouldSuppressNotification(whatsapp))
    }
}
