/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.core.engine.services

import ec0.core.engine.linux.ScreenPointerSample
import ec0.core.engine.protocol.BleProximityStateMachine
import ec0.core.engine.protocol.ProximityEvent
import ec0.core.engine.protocol.ProximityZone
import ec0.core.engine.protocol.ScreenEdge
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EdgeDragAndProximityHandoffTest {

    @Test
    fun edgeDragFileDropEnforcesDwellCooldownAndPathSafety() {
        var now = 1_000L
        val dispatched = mutableListOf<Triple<String, ScreenEdge, List<File>>>()
        val tempDir = Files.createTempDirectory("ec0-edge-drop-test").toFile()
        val goodFile = File(tempDir, "notes.txt").apply { writeText("hello from linux") }
        val badProcFile = File("/proc/version")

        try {
            val coord = EdgeDragFileHandoffCoordinator(
                activePeerIdProvider = { "pixel-9-pro" },
                onDispatchFiles = { peer, edge, files -> dispatched += Triple(peer, edge, files) },
                dwellMs = 200L,
                cooldownMs = 1_000L,
                clockMs = { now },
            )
            coord.setConfiguredEdge(ScreenEdge.RIGHT)

            // Rejects /proc and directories while accepting regular files
            val staged = coord.stageDraggedFiles(listOf(goodFile, badProcFile, tempDir))
            assertEquals(1, staged.size)
            assertEquals(goodFile.canonicalPath, staged.first().path)

            // Away from edge -> no trigger
            assertNull(coord.onPointerSample(ScreenPointerSample(1200, 500, 1920, 1080)))

            // Enters right edge at t=1000 -> starts dwell timer, does not fire yet
            assertNull(coord.onPointerSample(ScreenPointerSample(1919, 500, 1920, 1080)))

            // Still inside dwell at t=1150 -> does not fire yet
            now = 1_150L
            assertNull(coord.onPointerSample(ScreenPointerSample(1919, 505, 1920, 1080)))

            // Dwell met at t=1210 -> fires file handoff!
            now = 1_210L
            val event = coord.onPointerSample(ScreenPointerSample(1919, 505, 1920, 1080))
            assertNotNull(event)
            assertEquals("pixel-9-pro", event.peerDeviceId)
            assertEquals(ScreenEdge.RIGHT, event.edge)
            assertEquals(1, dispatched.size)
            assertEquals(goodFile.length(), event.totalBytes)

            // Direct edge drop API also works cleanly
            val direct = coord.dropFilesOnEdge(ScreenEdge.LEFT, listOf(goodFile))
            assertNotNull(direct)
            assertEquals(2, dispatched.size)
        } finally {
            goodFile.delete()
            tempDir.delete()
        }
    }

    @Test
    fun bleProximityMedianFilterRejectsSingleRfSpikeWithoutFalseLock() {
        val sm = BleProximityStateMachine(
            nearThresholdDbm = -68.0,
            farThresholdDbm = -82.0,
            lockGraceMs = 10_000L,
            emaAlpha = 1.0,
            medianWindowSize = 5,
        )

        // Establish NEAR zone with strong samples
        assertEquals(ProximityEvent.APPROACH_WAKE, sm.onRssiSample(-58, 0L).event)
        assertEquals(ProximityZone.NEAR, sm.onRssiSample(-60, 1_000L).zone)
        assertEquals(ProximityZone.NEAR, sm.onRssiSample(-59, 2_000L).zone)
        assertEquals(ProximityZone.NEAR, sm.onRssiSample(-61, 3_000L).zone)

        // A single -98 dBm RF interference dip is rejected by the rolling median filter
        val dip = sm.onRssiSample(-98, 4_000L)
        assertEquals(ProximityZone.NEAR, dip.zone)
        assertEquals(ProximityEvent.NONE, dip.event)
        assertTrue(dip.smoothedRssiDbm >= -68.0)

        // Sustained walk-away drops median below -82 dBm and locks only after 10s grace window
        sm.onRssiSample(-90, 5_000L)
        sm.onRssiSample(-92, 6_000L)
        val startedFar = sm.onRssiSample(-94, 7_000L) // median now <= -90 -> starts grace timer at 7_000
        assertEquals(ProximityEvent.NONE, startedFar.event)
        assertEquals(ProximityEvent.NONE, sm.onRssiSample(-93, 15_000L).event)

        val locked = sm.onRssiSample(-95, 17_500L) // 10.5s elapsed -> WALK_AWAY_LOCK!
        assertEquals(ProximityEvent.WALK_AWAY_LOCK, locked.event)
        assertEquals(ProximityZone.FAR, locked.zone)
    }
}
