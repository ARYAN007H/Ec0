/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression tests for Monochrome Studio UX fixes & bidirectional continuity sync:
 *  - MirrorTile phoneApps deduplication ("Photos | Photos" bug)
 *  - Home/Files nearby-peer deduplication against already-connected paired peers
 *  - VFS Explorer search & sort (Name / Largest / Photos)
 *  - Image thumbnail extension filtering
 *  - Bidirectional Find My Phone STOP_RING state sync
 */
package ec0.desktop

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.Ec0EnvelopeCodec
import ec0.core.engine.protocol.FindMyRingCommand
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.services.HandoffAndProximityService
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.ProtocolFamily
import ec0.ui.models.UiDevice
import ec0.ui.models.VfsEntry
import ec0.ui.panels.VfsSortMode
import ec0.ui.panels.deduplicatePhoneApps
import ec0.ui.panels.filterAndSortVfsEntries
import ec0.ui.panels.filterUnpairedNearbyDevices
import ec0.ui.widgets.isPreviewableImageName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StudioUxAndContinuityRegressionTest {

    @Test
    fun deduplicatePhoneAppsRemovesDuplicateLabelsAndPackages() {
        val raw = listOf(
            AndroidAppUi("com.android.camera", "Camera"),
            AndroidAppUi("org.kde.kdeconnect_tp", "KDE Connect"),
            AndroidAppUi("com.google.android.apps.photos", "Photos"),
            AndroidAppUi("com.coloros.gallery3d", "Photos"),
            AndroidAppUi("com.android.camera", "Camera App"),
            AndroidAppUi("", "BlankPkg"),
        )
        val deduped = deduplicatePhoneApps(raw)
        assertEquals(listOf("Camera", "KDE Connect", "Photos"), deduped.map { it.label })
    }

    @Test
    fun filterUnpairedNearbyDevicesHidesAlreadyConnectedPeers() {
        val devices = listOf(
            UiDevice(
                id = "peer-1",
                alias = "CPH2733",
                protocol = ProtocolFamily.LOCALSEND,
                port = 53317,
                fingerprint = "fp-peer-1",
                hostAddress = "192.168.1.40",
            ),
            UiDevice(
                id = "other-2",
                alias = "Pixel 9",
                protocol = ProtocolFamily.LOCALSEND,
                port = 53317,
                fingerprint = "fp-other-2",
                hostAddress = "192.168.1.41",
            ),
        )
        val connected = listOf(
            ConnectedPeerSummary(deviceId = "peer-1", alias = "CPH2733", transport = "Wi-Fi Encrypted", connected = true),
        )
        val extra = filterUnpairedNearbyDevices(devices, connected)
        assertEquals(listOf("Pixel 9"), extra.map { it.alias })

        // When no peer is connected, all discovered nearby devices remain visible
        val offline = listOf(connected.first().copy(connected = false))
        assertEquals(2, filterUnpairedNearbyDevices(devices, offline).size)
    }

    @Test
    fun filterAndSortVfsEntriesSupportsSearchAndAllSortModes() {
        val entries = listOf(
            VfsEntry(name = "notes.txt", isDir = false, size = 500),
            VfsEntry(name = "Screenshots", isDir = true, size = 0),
            VfsEntry(name = "vacation.jpg", isDir = false, size = 2_400_000, mimeHint = "image/jpeg"),
            VfsEntry(name = "archive.zip", isDir = false, size = 10_000_000),
        )

        val byName = filterAndSortVfsEntries(entries, "", VfsSortMode.NAME)
        assertEquals(listOf("Screenshots", "archive.zip", "notes.txt", "vacation.jpg"), byName.map { it.name })

        val bySize = filterAndSortVfsEntries(entries, "", VfsSortMode.SIZE)
        assertEquals(listOf("Screenshots", "archive.zip", "vacation.jpg", "notes.txt"), bySize.map { it.name })

        val photosFirst = filterAndSortVfsEntries(entries, "", VfsSortMode.PHOTOS_FIRST)
        assertEquals("vacation.jpg", photosFirst.first().name)

        val searched = filterAndSortVfsEntries(entries, "vac", VfsSortMode.NAME)
        assertEquals(listOf("vacation.jpg"), searched.map { it.name })
    }

    @Test
    fun isPreviewableImageNameMatchesOnlySafeRasterFormats() {
        assertTrue(isPreviewableImageName("Screenshot_2026.PNG"))
        assertTrue(isPreviewableImageName("photo.jpg"))
        assertTrue(isPreviewableImageName("avatar.webp"))
        assertFalse(isPreviewableImageName("document.pdf"))
        assertFalse(isPreviewableImageName("app-release.apk"))
    }

    @Test
    fun findMyPhoneStopRingFromPhoneResetsDesktopRingingStateImmediately() {
        val desktopService = HandoffAndProximityService()

        // Desktop starts ringing phone
        desktopService.triggerFindMyPhoneRing(start = true, durationSeconds = 30, session = null)
        assertTrue(desktopService.findMyRinging.value)

        // Phone user taps "I'm here — stop ringing" and sends ACTION_STOP_RING back
        val stopEnvelope = Ec0Envelope(
            msgType = Ec0EnvelopeCodec.TYPE_CMD,
            msgBody = Ec0EnvelopeCodec.buildCmdBody(
                cmdType = ProximitySecurityProtocol.CMD_FIND_MY_RING,
                cmdBody = FindMyRingCommand(action = FindMyRingCommand.ACTION_STOP_RING, durationSeconds = 1).toJsonObject(),
            ),
            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
            timestamp = System.currentTimeMillis(),
            seq = 2L,
            nonce = 42L,
            sig = "test-sig",
        )
        assertTrue(desktopService.handleControlEnvelope(stopEnvelope))
        assertFalse(desktopService.findMyRinging.value, "Desktop findMyRinging must clear immediately when phone stops siren")
    }
}
