/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Unit tests for Android rework fixes:
 *   - Notification noise suppression (ongoing non-reply, screen recorder, systemui)
 *   - Auto-healing persisted desktop default identity pollution on Android
 */
package ec0.android

import ec0.core.localsend.DeviceType
import ec0.core.localsend.ProtocolType
import ec0.ui.models.SettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidReworkUnitTest {

    @Test
    fun notificationRelaySuppressesSystemNoiseAndOngoingNonReplyAlerts() {
        val screenRecorder = ExtractedStatusBarNotification(
            key = "0|com.coloros.screenrecorder|1|null|1000",
            id = 1,
            tag = null,
            packageName = "com.coloros.screenrecorder",
            appName = "Screen Recorder",
            rawTitle = "Recording screen",
            rawText = "00:42",
            rawBigText = null,
            postTimeMs = 1_000L,
            isOngoing = true,
        )
        assertTrue(NotificationRelayMapper.shouldSuppressNotification(screenRecorder))
        assertNull(NotificationRelayMapper.mapExtractedToRelayModel(screenRecorder))

        val androidSystem = ExtractedStatusBarNotification(
            key = "0|android|2|null|1000",
            id = 2,
            tag = null,
            packageName = "android",
            appName = "Android System",
            rawTitle = "USB debugging connected",
            rawText = "Tap to turn off",
            rawBigText = null,
            postTimeMs = 2_000L,
            isOngoing = false,
        )
        assertTrue(NotificationRelayMapper.shouldSuppressNotification(androidSystem))
        assertNull(NotificationRelayMapper.mapExtractedToRelayModel(androidSystem))

        val ongoingVpn = ExtractedStatusBarNotification(
            key = "0|com.wireguard.android|3|null|1000",
            id = 3,
            tag = null,
            packageName = "com.wireguard.android",
            appName = "WireGuard",
            rawTitle = "VPN active",
            rawText = "Connected",
            rawBigText = null,
            postTimeMs = 3_000L,
            isOngoing = true,
            replyActions = emptyList(),
        )
        assertTrue(NotificationRelayMapper.shouldSuppressNotification(ongoingVpn))
        assertNull(NotificationRelayMapper.mapExtractedToRelayModel(ongoingVpn))
    }

    @Test
    fun notificationRelayAllowsRealMessagesAndReplyableAlerts() {
        val whatsapp = ExtractedStatusBarNotification(
            key = "0|com.whatsapp|42|chat|10123",
            id = 42,
            tag = "chat",
            packageName = "com.whatsapp",
            appName = "WhatsApp",
            rawTitle = "Alex",
            rawText = "Are we shipping today?",
            rawBigText = null,
            postTimeMs = 4_000L,
            isOngoing = false,
            replyActions = listOf(RegisteredReplyAction("Reply", listOf("key_text"))),
        )
        assertFalse(NotificationRelayMapper.shouldSuppressNotification(whatsapp))
        val mapped = NotificationRelayMapper.mapExtractedToRelayModel(whatsapp)
        assertNotNull(mapped)
        assertEquals("WhatsApp", mapped!!.appName)
        assertEquals("Alex", mapped.title)
        assertTrue(mapped.canReply)
    }

    @Test
    fun repairDesktopDefaultPollutionHealsDesktopDefaultsAndPreservesCustomAlias() {
        val fallback = SettingsState(
            alias = "CPH2639",
            deviceModel = "OnePlus CPH2639",
            deviceType = DeviceType.MOBILE,
            protocol = ProtocolType.HTTP,
        )

        val polluted = SettingsState(
            alias = "ec0-desktop",
            deviceModel = "Linux",
            deviceType = DeviceType.DESKTOP,
            ownFingerprint = "abc123",
        )
        val healed = Ec0CompanionService.repairDesktopDefaultPollution(polluted, fallback)
        assertEquals("CPH2639", healed.alias)
        assertEquals("OnePlus CPH2639", healed.deviceModel)
        assertEquals(DeviceType.MOBILE, healed.deviceType)
        assertEquals("abc123", healed.ownFingerprint)

        val customPhone = SettingsState(
            alias = "Aryan's OnePlus",
            deviceModel = "OnePlus CPH2639",
            deviceType = DeviceType.MOBILE,
            ownFingerprint = "abc123",
        )
        val preserved = Ec0CompanionService.repairDesktopDefaultPollution(customPhone, fallback)
        assertEquals("Aryan's OnePlus", preserved.alias)
        assertEquals(DeviceType.MOBILE, preserved.deviceType)
    }

    @Test
    fun phoneTouchMapperClampsPermilleToScreenBounds() {
        assertEquals(0f, PhoneTouchMapper.permilleToPixel(0, 1080), 0.01f)
        assertEquals(539.5f, PhoneTouchMapper.permilleToPixel(500, 1080), 0.01f)
        assertEquals(1079f, PhoneTouchMapper.permilleToPixel(1000, 1080), 0.01f)
        assertEquals(0f, PhoneTouchMapper.permilleToPixel(-200, 1080), 0.01f)
        assertEquals(1079f, PhoneTouchMapper.permilleToPixel(2500, 1080), 0.01f)
    }

    @Test
    fun settingsStateDefaultsToHardwareH264CameraCodec() {
        assertEquals("h264", SettingsState().cameraCodec)
    }
}
