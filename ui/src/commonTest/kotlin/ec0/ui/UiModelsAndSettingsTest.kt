/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Unit tests for shared UI models, SettingsState JSON compatibility (including
 * off-LAN blind relay fields), phone app deduplication, nearby device filtering,
 * and responsive bento layout breakpoints.
 */
package ec0.ui

import ec0.core.localsend.DeviceType
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.ProtocolFamily
import ec0.ui.models.SettingsState
import ec0.ui.models.UiDevice
import ec0.ui.panels.computeAdaptiveTileColumns
import ec0.ui.panels.deduplicatePhoneApps
import ec0.ui.panels.filterUnpairedNearbyDevices
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiModelsAndSettingsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun legacySettingsJsonDeserializesWithSafeBlindRelayDefaults() {
        val legacyPayload = """
            {
              "alias": "ThinkPad",
              "requirePostQuantum": true,
              "mirrorMaxFps": 60,
              "mirrorBitrateMbps": 12
            }
        """.trimIndent()

        val decoded = json.decodeFromString(SettingsState.serializer(), legacyPayload)
        assertEquals("ThinkPad", decoded.alias)
        assertTrue(decoded.requirePostQuantum)
        assertFalse(decoded.blindRelayEnabled)
        assertEquals("", decoded.blindRelayHost)
        assertEquals(53330, decoded.blindRelayPort)
        assertEquals("", decoded.blindRelayAuthToken)
    }

    @Test
    fun blindRelaySettingsRoundTripThroughJson() {
        val original = SettingsState(
            alias = "Workstation",
            blindRelayEnabled = true,
            blindRelayHost = "relay.example.net",
            blindRelayPort = 443,
            blindRelayAuthToken = "relay-token-01",
        )
        val encoded = json.encodeToString(original)
        val decoded = json.decodeFromString(SettingsState.serializer(), encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun deduplicatePhoneAppsRemovesDuplicatePackagesLabelsAndBlanks() {
        val input = listOf(
            AndroidAppUi("com.example.photos", "Photos"),
            AndroidAppUi("com.example.photos", "Photos"),
            AndroidAppUi("com.vendor.photos", "photos"),
            AndroidAppUi("  ", "BlankPkg"),
            AndroidAppUi("com.example.blank", "   "),
            AndroidAppUi("com.example.notes", "Notes"),
        )
        val unique = deduplicatePhoneApps(input)
        assertEquals(2, unique.size)
        assertEquals("com.example.photos", unique[0].packageName)
        assertEquals("com.example.notes", unique[1].packageName)
    }

    @Test
    fun filterUnpairedNearbyDevicesHidesConnectedPeersOnly() {
        val devices = listOf(
            UiDevice(id = "peer-1", alias = "Pixel 9", deviceModel = "Pixel", deviceType = DeviceType.MOBILE, protocol = ProtocolFamily.SYNERGY, port = 49880, fingerprint = "fp-1", hostAddress = "10.0.0.2", online = true),
            UiDevice(id = "peer-2", alias = "OnePlus", deviceModel = "OP12", deviceType = DeviceType.MOBILE, protocol = ProtocolFamily.SYNERGY, port = 49880, fingerprint = "fp-2", hostAddress = "10.0.0.3", online = true),
            UiDevice(id = "peer-3", alias = "Friend Phone", deviceModel = "Galaxy", deviceType = DeviceType.MOBILE, protocol = ProtocolFamily.LOCALSEND, port = 53317, fingerprint = "fp-3", hostAddress = "10.0.0.4", online = true),
        )
        val connectedPeers = listOf(
            ConnectedPeerSummary(deviceId = "peer-1", alias = "Pixel 9", connected = true, transport = "LAN"),
            ConnectedPeerSummary(deviceId = "peer-2", alias = "OnePlus", connected = false, transport = "Offline"),
        )

        val remaining = filterUnpairedNearbyDevices(devices, connectedPeers)
        assertEquals(listOf("peer-2", "peer-3"), remaining.map { it.id })
    }

    @Test
    fun adaptiveTileColumnsRespectViewportAndCompactMode() {
        assertEquals(1, computeAdaptiveTileColumns(compact = true, widthDp = 1280f))
        assertEquals(1, computeAdaptiveTileColumns(compact = false, widthDp = 640f))
        assertEquals(2, computeAdaptiveTileColumns(compact = false, widthDp = 680f))
        assertEquals(2, computeAdaptiveTileColumns(compact = false, widthDp = 1039f))
        assertEquals(3, computeAdaptiveTileColumns(compact = false, widthDp = 1040f))
    }

    @Test
    fun mirrorTouchMappingIgnoresLetterboxBarsAndMapsExactContentCoords() {
        // Viewport 400x800 showing a 200x800 (1:4) portrait phone frame -> centered at x=[100..300], y=[0..800]
        assertEquals(
            null,
            ec0.ui.widgets.mapPointToFittedPermille(50f, 400f, 400, 800, 200, 800),
            "Tap inside left letterbox bar should be ignored",
        )
        assertEquals(
            0 to 500,
            ec0.ui.widgets.mapPointToFittedPermille(100f, 400f, 400, 800, 200, 800),
            "Left edge of fitted frame should map to x=0",
        )
        assertEquals(
            500 to 500,
            ec0.ui.widgets.mapPointToFittedPermille(200f, 400f, 400, 800, 200, 800),
            "Center of fitted frame should map to (500, 500)",
        )
        assertEquals(
            1000 to 1000,
            ec0.ui.widgets.mapPointToFittedPermille(300f, 800f, 400, 800, 200, 800),
            "Bottom-right corner of fitted frame should map to (1000, 1000)",
        )
    }
}
