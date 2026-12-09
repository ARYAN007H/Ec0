/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Multiplatform encoded image decoder (PNG/JPEG → Compose ImageBitmap) used by
 * the Embedded Mirror Viewport and inline Clipboard Shelf image thumbnails.
 */
package ec0.ui.widgets

import androidx.compose.ui.graphics.ImageBitmap
import java.util.Base64

expect fun decodeEncodedImageBytes(bytes: ByteArray): ImageBitmap?

fun decodeBase64ImageBitmap(base64: String): ImageBitmap? = runCatching {
    val clean = base64.trim()
    if (clean.isEmpty()) return null
    val raw = Base64.getDecoder().decode(clean)
    decodeEncodedImageBytes(raw)
}.getOrNull()
