/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.ui.widgets

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

actual fun decodeEncodedImageBytes(bytes: ByteArray): ImageBitmap? = runCatching {
    if (bytes.isEmpty()) return null
    Image.makeFromEncoded(bytes).toComposeImageBitmap()
}.getOrNull()
