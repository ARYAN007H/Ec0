/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure-JVM Android unit tests for:
 *   1. AnnexBNalSplitter (Extended Sidecar H.264/HEVC streaming NAL framing)
 *   2. VirtualCursorState opposite-edge entry & return-to-desktop overshoot detection
 *   3. ClipboardPushSender remote-apply reset & forceFocused/forcePush image/text sync
 */
package ec0.android

import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.ScreenEdge
import ec0.core.kdeconnect.Sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidSidecarAndCursorTest {

    @Test
    fun annexBNalSplitterHandlesFragmentedStartCodesAndIdentifiesConfigUnits() {
        val splitter = AnnexBNalSplitter(isHevc = false)
        // SPS (0x67), PPS (0x68), IDR (0x65), P-frame (0x41)
        val stream = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x38,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(),
            0x00, 0x00, 0x01, 0x41, 0x9A.toByte(),
        )
        // Feed in tiny 3-byte TCP fragments to prove chunk-boundary safety
        val emitted = mutableListOf<AnnexBNalSplitter.NalUnit>()
        var offset = 0
        while (offset < stream.size) {
            val len = minOf(3, stream.size - offset)
            emitted += splitter.feed(stream.copyOfRange(offset, offset + len), len)
            offset += len
        }
        assertEquals(3, emitted.size)
        assertEquals(7, emitted[0].nalType)
        assertTrue(emitted[0].isConfig)
        assertEquals(8, emitted[1].nalType)
        assertTrue(emitted[1].isConfig)
        assertEquals(5, emitted[2].nalType)
        assertFalse(emitted[2].isConfig)
    }

    @Test
    fun virtualCursorEntersOnLeftMovesFreelyAndSignalsReturnOnlyPastLeftEdge() {
        val cursor = VirtualCursorState(initialWidth = 1080, initialHeight = 2400)
        cursor.onHandoff(
            CursorHandoffCommand(
                action = CursorHandoffCommand.ACTION_ENTER,
                edge = ScreenEdge.LEFT,
                positionPermille = 500,
            ),
        )
        assertTrue(cursor.active)
        assertEquals(ScreenEdge.LEFT, cursor.entryEdge)
        assertEquals(4f, cursor.x, 0.01f)

        // Move right onto phone screen
        val r1 = cursor.applyMoveWithReturnCheck(dx = 200, dy = 0)
        assertFalse(r1.crossedReturnEdge)
        assertEquals(204f, r1.x, 0.01f)

        // Move left while still on phone screen -> does NOT trigger return
        val r2 = cursor.applyMoveWithReturnCheck(dx = -100, dy = 0)
        assertFalse(r2.crossedReturnEdge)
        assertEquals(104f, r2.x, 0.01f)

        // Push left past LEFT entry edge -> signals return to desktop!
        val r3 = cursor.applyMoveWithReturnCheck(dx = -140, dy = 0)
        assertTrue(r3.crossedReturnEdge)
        assertEquals(ScreenEdge.LEFT, r3.returnEdge)
        assertEquals(0f, r3.x, 0.01f)
    }

    @Test
    fun clipboardPushSenderResetsLocalDedupeAfterDesktopClipAndSupportsForceFocusedImages() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val echoGuard = ClipboardEchoGuard()
            val pushed = mutableListOf<ClipboardItem>()
            val sender = ClipboardPushSender(
                echoGuard = echoGuard,
                isAppFocused = { false }, // Simulate background/Activity-forced push
                pushScope = scope,
                isSyncEnabled = { true },
                onPush = { pushed += it },
            )

            // Push clip A from Activity
            sender.pushCandidate("hello-A", sensitive = false, forceFocused = true)
            assertEquals(1, pushed.size)

            // Desktop sends clip B -> updates echoGuard
            echoGuard.lastAppliedFromDesktopSha256 = Sha256.digest("from-pc-B".encodeToByteArray()).toHex()

            // Re-copying clip A on phone must now push again!
            sender.pushCandidate("hello-A", sensitive = false, forceFocused = true)
            assertEquals(2, pushed.size)

            // Image push with forceFocused=true succeeds even when isAppFocused() returns false
            val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            assertTrue(sender.pushImageCandidate("image/png", fakePng, sensitive = false, forceFocused = true))
            assertEquals(3, pushed.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sidecarSurfaceFitsAspectRatioWithoutDistortion() {
        // 2400x1080 ultrawide phone showing 1920x1080 (16:9) desktop -> pillarboxed to 1920x1080
        assertEquals(1920 to 1080, SidecarDisplayActivity.computeFittedSurfaceSize(2400, 1080, 1920, 1080))
        // 1600x1200 tablet showing 1920x1080 (16:9) desktop -> letterboxed to 1600x900
        assertEquals(1600 to 900, SidecarDisplayActivity.computeFittedSurfaceSize(1600, 1200, 1920, 1080))
    }
}
