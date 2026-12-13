/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression tests for Android Zero-ADB H.264 mirror stream SPS/PPS
 * deduplication (BUG-02).
 */
package ec0.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScreenMirrorSpsDedupeTest {

    @Test
    fun detectsAnnexBThreeAndFourByteSpsNals() {
        val fourByteSps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E)
        val threeByteSps = byteArrayOf(0x00, 0x00, 0x01, 0x27, 0x42, 0x00, 0x1E)
        val idrOnly = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())

        assertTrue(Ec0ScreenMirrorStreamer.containsAnnexBSpsNal(fourByteSps))
        assertTrue(Ec0ScreenMirrorStreamer.containsAnnexBSpsNal(threeByteSps))
        assertFalse(Ec0ScreenMirrorStreamer.containsAnnexBSpsNal(idrOnly))
    }

    @Test
    fun avoidsDuplicateSpsPpsPrependingWhenEncoderAlreadyIncludesSps() {
        val cachedSpsPps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E)
        val idrWithSps = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(),
        )
        val bareIdr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())

        // Already contains SPS -> MUST NOT prepend duplicate SPS/PPS
        assertFalse(
            Ec0ScreenMirrorStreamer.shouldPrependCachedSpsPps(
                isKeyFrame = true,
                cachedSpsPps = cachedSpsPps,
                encoderPrependsHeader = true,
                frameData = idrWithSps,
            ),
        )
        // Bare IDR without SPS -> MUST prepend cached SPS/PPS
        assertTrue(
            Ec0ScreenMirrorStreamer.shouldPrependCachedSpsPps(
                isKeyFrame = true,
                cachedSpsPps = cachedSpsPps,
                encoderPrependsHeader = false,
                frameData = bareIdr,
            ),
        )
        // Non-keyframe -> never prepend
        assertFalse(
            Ec0ScreenMirrorStreamer.shouldPrependCachedSpsPps(
                isKeyFrame = false,
                cachedSpsPps = cachedSpsPps,
                encoderPrependsHeader = false,
                frameData = bareIdr,
            ),
        )
    }
}
