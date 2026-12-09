/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.ui.widgets

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.io.File
import org.jetbrains.skia.Image

private const val MAX_LOCAL_THUMB_BYTES = 16L * 1024L * 1024L

actual fun decodeEncodedImageBytes(bytes: ByteArray): ImageBitmap? = runCatching {
    if (bytes.isEmpty()) return null
    Image.makeFromEncoded(bytes).toComposeImageBitmap()
}.getOrNull()

actual fun decodeLocalImageThumbnail(path: String, maxDimPx: Int): ImageBitmap? = runCatching {
    val file = File(path)
    if (!file.isFile || !isPreviewableImageName(file.name)) return null
    val len = file.length()
    if (len <= 0L || len > MAX_LOCAL_THUMB_BYTES) return null
    val bytes = file.readBytes()
    decodeEncodedImageBytes(bytes)
}.getOrNull()
