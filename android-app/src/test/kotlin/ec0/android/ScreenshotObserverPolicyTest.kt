/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenshotObserverPolicyTest {
    @Test
    fun classifiesScreenshotsAndCameraPhotosAndIgnoresAppCaches() {
        assertEquals(
            "screenshot",
            ScreenshotObserverPolicy.classifyKind("Pictures/Screenshots/", "Screenshot_20261209_120000.png"),
        )
        assertEquals(
            "screenshot",
            ScreenshotObserverPolicy.classifyKind("DCIM/Screenshots", "screen.jpg"),
        )
        assertEquals(
            "photo",
            ScreenshotObserverPolicy.classifyKind("DCIM/Camera/", "PXL_20261209_120000.jpg"),
        )
        assertEquals(
            "photo",
            ScreenshotObserverPolicy.classifyKind("Pictures/Camera", "IMG_20261209_120000.jpg"),
        )
        assertNull(
            ScreenshotObserverPolicy.classifyKind("Android/data/com.example/cache/", "thumb_01.png"),
        )
    }

    @Test
    fun freshnessWindowAcceptsRecentCapturesAndRejectsOldGalleryImages() {
        val now = 1_750_000_000L
        assertTrue(ScreenshotObserverPolicy.isFreshEnough(now - 3L, now))
        assertTrue(ScreenshotObserverPolicy.isFreshEnough(now + 2L, now))
        assertFalse(ScreenshotObserverPolicy.isFreshEnough(now - 45L, now))
        assertFalse(ScreenshotObserverPolicy.isFreshEnough(0L, now))
    }
}
