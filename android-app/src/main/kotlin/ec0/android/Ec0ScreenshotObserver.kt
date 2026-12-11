/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pillar 7: Instant Screenshot & Photo Continuity MediaStore Observer.
 *
 * Watches Android's `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` for freshly
 * captured screenshots and camera photos, downscales a crisp bounded JPEG preview
 * (<= 240 KiB, SHA-256 verified), and relays `ScreenshotArrivalInfo` over the
 * active post-quantum encrypted session to the paired Linux desktop.
 */
package ec0.android

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.protocol.ScreenshotArrivalInfo
import ec0.core.engine.protocol.ScreenshotContinuityProtocol
import ec0.core.kdeconnect.Sha256
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.Collections

/** Pure-Kotlin filter helpers for Android MediaStore screenshot/photo relay (100% JVM unit-testable). */
object ScreenshotObserverPolicy {
    const val MAX_AGE_SECONDS: Long = 20L
    const val MAX_PREVIEW_DIM_PX: Int = 1080
    const val MAX_PREVIEW_BYTES: Int = 240 * 1024

    fun classifyKind(relativePath: String?, displayName: String?): String? {
        val path = (relativePath ?: "").lowercase()
        val name = (displayName ?: "").lowercase()
        return when {
            path.contains("screenshot") || name.startsWith("screenshot") -> "screenshot"
            path.contains("dcim/camera") || name.startsWith("img_") || name.startsWith("pxl_") -> "photo"
            else -> null
        }
    }

    fun isFreshEnough(dateAddedSec: Long, nowSec: Long): Boolean =
        dateAddedSec > 0L && (nowSec - dateAddedSec) in -5L..MAX_AGE_SECONDS
}

class Ec0ScreenshotObserver(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val isEnabled: () -> Boolean,
    private val onScreenshotReady: (ScreenshotArrivalInfo) -> Unit,
) : Closeable {

    private val seenIds: MutableSet<Long> = Collections.synchronizedSet(LinkedHashSet<Long>())
    @Volatile private var registered = false

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (!isEnabled()) return
            scope.launch(Dispatchers.IO) {
                inspectLatestMediaImage(uri)
            }
        }
    }

    fun start() {
        if (registered) return
        runCatching {
            appContext.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer,
            )
            registered = true
        }
    }

    private fun inspectLatestMediaImage(changedUri: Uri?) {
        val queryUri = if (changedUri != null && changedUri.toString().startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())) {
            changedUri
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val projection = buildList {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.DATE_ADDED)
            add(MediaStore.Images.Media.SIZE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Images.Media.RELATIVE_PATH)
                add(MediaStore.Images.Media.IS_PENDING)
            }
        }.toTypedArray()

        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        runCatching {
            appContext.contentResolver.query(queryUri, projection, null, null, sortOrder)?.use { cursor ->
                if (!cursor.moveToFirst()) return
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)) ?: return
                val dateAdded = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED))
                val origSize = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE))
                val relPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val idx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
                val isPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val idx = cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                    idx >= 0 && cursor.getInt(idx) != 0
                } else {
                    false
                }
                if (isPending) return
                val nowSec = System.currentTimeMillis() / 1000L
                if (!ScreenshotObserverPolicy.isFreshEnough(dateAdded, nowSec)) return
                val kind = ScreenshotObserverPolicy.classifyKind(relPath, name) ?: return
                synchronized(seenIds) {
                    if (!seenIds.add(id)) return
                    while (seenIds.size > 128) {
                        seenIds.iterator().let { it.next(); it.remove() }
                    }
                }
                val itemUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val info = buildBoundedPreview(itemUri, name, kind, origSize) ?: return
                onScreenshotReady(info)
            }
        }
    }

    private fun buildBoundedPreview(
        uri: Uri,
        displayName: String,
        kind: String,
        origSize: Long,
    ): ScreenshotArrivalInfo? {
        val rawBitmap = appContext.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream)
        } ?: return null

        val maxDim = ScreenshotObserverPolicy.MAX_PREVIEW_DIM_PX
        val scaled = if (rawBitmap.width > maxDim || rawBitmap.height > maxDim) {
            val ratio = minOf(maxDim.toFloat() / rawBitmap.width, maxDim.toFloat() / rawBitmap.height)
            val w = (rawBitmap.width * ratio).toInt().coerceAtLeast(1)
            val h = (rawBitmap.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(rawBitmap, w, h, true).also {
                if (it !== rawBitmap) rawBitmap.recycle()
            }
        } else {
            rawBitmap
        }

        val outBytes = ByteArrayOutputStream()
        var quality = 82
        var jpegBytes: ByteArray
        try {
            do {
                outBytes.reset()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, outBytes)
                jpegBytes = outBytes.toByteArray()
                quality -= 12
            } while (jpegBytes.size > ScreenshotObserverPolicy.MAX_PREVIEW_BYTES && quality >= 34)
            if (jpegBytes.size > ScreenshotObserverPolicy.MAX_PREVIEW_BYTES) return null

            val b64u = jpegBytes.toBase64UrlUnpadded()
            if (b64u.length > ScreenshotContinuityProtocol.MAX_PREVIEW_B64_CHARS) return null

            return ScreenshotArrivalInfo(
                fileName = ScreenshotContinuityProtocol.sanitizeFileName(displayName),
                mime = "image/jpeg",
                width = scaled.width,
                height = scaled.height,
                sizeBytes = origSize.coerceAtLeast(jpegBytes.size.toLong()),
                sha256Hex = Sha256.digest(jpegBytes).toHex(),
                sourceKind = kind,
                previewBase64Url = b64u,
                timestampMs = System.currentTimeMillis(),
            )
        } finally {
            scaled.recycle()
        }
    }

    override fun close() {
        if (!registered) return
        registered = false
        runCatching { appContext.contentResolver.unregisterContentObserver(observer) }
    }
}
