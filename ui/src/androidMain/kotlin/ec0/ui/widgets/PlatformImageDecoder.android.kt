/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.ui.widgets

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File

private const val MAX_LOCAL_THUMB_BYTES = 16L * 1024L * 1024L

actual fun decodeEncodedImageBytes(bytes: ByteArray): ImageBitmap? = runCatching {
    if (bytes.isEmpty()) return null
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
}.getOrNull()

actual fun decodeLocalImageThumbnail(path: String, maxDimPx: Int): ImageBitmap? = runCatching {
    val file = File(path)
    if (!file.isFile || !isPreviewableImageName(file.name)) return null
    val len = file.length()
    if (len <= 0L || len > MAX_LOCAL_THUMB_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val target = maxDimPx.coerceIn(32, 512)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
}.getOrNull()
