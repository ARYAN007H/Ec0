/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Multiplatform encoded image decoder (PNG/JPEG/WebP → Compose ImageBitmap)
 * used by the Embedded Mirror Viewport, Clipboard Shelf, VFS photo previews,
 * and completed Transfer thumbnails.
 */
package ec0.ui.widgets

import androidx.compose.ui.graphics.ImageBitmap
import java.util.Base64

expect fun decodeEncodedImageBytes(bytes: ByteArray): ImageBitmap?

/**
 * Safely decodes a local image file on disk into a bounded thumbnail [ImageBitmap],
 * returning null for non-image files, oversized files (>16 MB), or decode errors.
 */
expect fun decodeLocalImageThumbnail(path: String, maxDimPx: Int = 128): ImageBitmap?

fun isPreviewableImageName(name: String): Boolean {
    val lower = name.trim().lowercase()
    return lower.endsWith(".png") ||
        lower.endsWith(".jpg") ||
        lower.endsWith(".jpeg") ||
        lower.endsWith(".webp") ||
        lower.endsWith(".bmp")
}

fun decodeBase64ImageBitmap(base64: String): ImageBitmap? = runCatching {
    val clean = base64.trim()
    if (clean.isEmpty()) return null
    val raw = Base64.getDecoder().decode(clean)
    decodeEncodedImageBytes(raw)
}.getOrNull()
