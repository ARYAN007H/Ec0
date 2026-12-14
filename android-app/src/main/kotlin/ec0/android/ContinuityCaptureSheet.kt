/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pillar 3: Interactive Android Continuity Capture Sheet ("Insert from Phone").
 *
 * Responds directly to desktop `capture_request` commands:
 *   - `sketch`: Full Monochrome Studio finger/stylus drawing canvas with color swatches,
 *     stroke width selector, Undo, Clear, and high-DPI PNG rendering.
 *   - `document_scan` / `photo`: Captures via Android's native camera preview contract,
 *     applies optional document-scan luminance contrast enhancement, and streams the
 *     SHA-256 verified result back over the post-quantum encrypted link.
 */
package ec0.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.media.ExifInterface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ContinuityCaptureProtocol
import ec0.core.kdeconnect.Sha256
import ec0.ui.theme.Ec0Shapes
import java.io.ByteArrayOutputStream
import java.io.File

private data class DrawnStroke(
    val color: Color,
    val widthPx: Float,
    val points: List<Offset>,
)

@Composable
fun ContinuityCaptureSheet(
    request: CaptureRequestCommand,
    onDeliver: (CaptureResultInfo, onComplete: (Boolean, String?) -> Unit) -> Unit,
    onCancel: () -> Unit,
) {
    val isSketch = request.mode == ContinuityCaptureProtocol.MODE_SKETCH
    val isDocScan = request.mode == ContinuityCaptureProtocol.MODE_DOCUMENT_SCAN

    val context = LocalContext.current
    var capturedBitmap by remember(request.requestId) { mutableStateOf<Bitmap?>(null) }
    var pendingCaptureFile by remember(request.requestId) { mutableStateOf<File?>(null) }
    var sending by remember(request.requestId) { mutableStateOf(false) }
    var deliveryError by remember(request.requestId) { mutableStateOf<String?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { saved ->
        val file = pendingCaptureFile
        pendingCaptureFile = null
        if (saved && file != null && file.isFile && file.length() > 0L) {
            val decoded = decodeFullResCaptureFile(file, maxDimensionPx = 1600)
            runCatching { file.delete() }
            if (decoded != null) {
                deliveryError = null
                capturedBitmap = if (isDocScan && request.enhanceContrast) {
                    enhanceDocumentScanBitmap(decoded)
                } else {
                    decoded
                }
            } else {
                deliveryError = "Could not decode captured photo — please retake."
            }
        } else {
            runCatching { file?.delete() }
        }
    }

    val strokes = remember(request.requestId) { mutableStateListOf<DrawnStroke>() }
    var activePoints by remember(request.requestId) { mutableStateOf<List<Offset>>(emptyList()) }
    var canvasSize by remember { mutableStateOf(IntSize(1080, 1080)) }
    val palette = listOf(Color(0xFF111111), Color(0xFF2563EB), Color(0xFFDC2626), Color(0xFF16A34A))
    var selectedColorIdx by remember { mutableIntStateOf(0) }
    var strokeWidth by remember { mutableFloatStateOf(8f) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = when (request.mode) {
                        ContinuityCaptureProtocol.MODE_SKETCH -> Icons.Filled.Draw
                        ContinuityCaptureProtocol.MODE_DOCUMENT_SCAN -> Icons.Filled.DocumentScanner
                        else -> Icons.Filled.CameraAlt
                    },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when (request.mode) {
                            ContinuityCaptureProtocol.MODE_SKETCH -> "Continuity Sketch"
                            ContinuityCaptureProtocol.MODE_DOCUMENT_SCAN -> "Continuity Document Scan"
                            else -> "Continuity Photo"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Requested by your paired Linux workstation",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onCancel) {
                    Icon(Icons.Filled.Close, contentDescription = "Cancel capture")
                }
            }

            if (isSketch) {
                // Interactive crisp white drawing canvas
                Surface(
                    shape = Ec0Shapes.card,
                    color = Color.White,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .onSizeChanged { canvasSize = it }
                            .pointerInput(selectedColorIdx, strokeWidth) {
                                detectDragGestures(
                                    onDragStart = { start ->
                                        activePoints = listOf(start)
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        activePoints = activePoints + change.position
                                    },
                                    onDragEnd = {
                                        if (activePoints.isNotEmpty()) {
                                            strokes.add(
                                                DrawnStroke(
                                                    color = palette[selectedColorIdx],
                                                    widthPx = strokeWidth,
                                                    points = activePoints,
                                                ),
                                            )
                                        }
                                        activePoints = emptyList()
                                    },
                                    onDragCancel = { activePoints = emptyList() },
                                )
                            },
                    ) {
                        fun drawStroke(color: Color, width: Float, pts: List<Offset>) {
                            if (pts.size == 1) {
                                drawCircle(color = color, radius = width / 2f, center = pts[0])
                                return
                            }
                            if (pts.size < 2) return
                            val p = Path().apply {
                                moveTo(pts[0].x, pts[0].y)
                                for (i in 1 until pts.size) {
                                    lineTo(pts[i].x, pts[i].y)
                                }
                            }
                            drawPath(
                                path = p,
                                color = color,
                                style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                        strokes.forEach { s -> drawStroke(s.color, s.widthPx, s.points) }
                        if (activePoints.isNotEmpty()) {
                            drawStroke(palette[selectedColorIdx], strokeWidth, activePoints)
                        }
                    }
                }

                // Sketch toolbar (ink color, stroke size, undo, clear)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    palette.forEachIndexed { idx, swatch ->
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(swatch)
                                .border(
                                    width = if (idx == selectedColorIdx) 2.5.dp else 1.dp,
                                    color = if (idx == selectedColorIdx) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                    shape = CircleShape,
                                )
                                .clickable { selectedColorIdx = idx },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex) },
                        enabled = strokes.isNotEmpty(),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo stroke")
                    }
                    IconButton(
                        onClick = { strokes.clear() },
                        enabled = strokes.isNotEmpty(),
                    ) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = "Clear canvas")
                    }
                }

                if (deliveryError != null) {
                    Text(
                        deliveryError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Button(
                    onClick = {
                        if (sending) return@Button
                        val bmp = renderSketchToBitmap(
                            width = canvasSize.width.coerceIn(480, 1200),
                            height = canvasSize.height.coerceIn(480, 1200),
                            sourceW = canvasSize.width.coerceAtLeast(1),
                            sourceH = canvasSize.height.coerceAtLeast(1),
                            strokes = strokes.toList(),
                        )
                        val encoded = encodeBitmapToCaptureResult(request, bmp, preferPng = true)
                        if (encoded == null) {
                            deliveryError = "Sketch image is too large to send inline — clear some strokes and retry"
                            return@Button
                        }
                        sending = true
                        deliveryError = null
                        onDeliver(encoded) { ok, err ->
                            sending = false
                            if (!ok) {
                                deliveryError = err ?: "Could not deliver sketch — check connection and retry"
                            }
                        }
                    },
                    enabled = strokes.isNotEmpty() && !sending,
                    shape = Ec0Shapes.pill,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (sending) "Sending Sketch…" else "Insert Sketch into Linux Clipboard")
                }
            } else {
                // Photo / Document Scan capture surface
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val previewBmp = capturedBitmap
                        if (previewBmp != null) {
                            Surface(
                                shape = Ec0Shapes.card,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false)
                                    .height(320.dp),
                            ) {
                                Image(
                                    bitmap = previewBmp.asImageBitmap(),
                                    contentDescription = "Captured preview",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Text(
                            if (previewBmp != null) {
                                "Capture ready (${previewBmp.width} × ${previewBmp.height})"
                            } else if (isDocScan) {
                                "Tap below to scan a document — full HD resolution with automatic contrast enhancement."
                            } else {
                                "Tap below to snap a full-resolution photo and insert it directly into your Linux desktop."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FilledTonalButton(
                            onClick = {
                                val captureDir = File(context.cacheDir, "continuity_captures").apply { mkdirs() }
                                val outFile = File(
                                    captureDir,
                                    "cap_${request.requestId.take(12)}_${System.currentTimeMillis()}.jpg",
                                )
                                val uri = runCatching {
                                    FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        outFile,
                                    )
                                }.getOrNull()
                                if (uri == null) {
                                    deliveryError = "Could not prepare camera capture file."
                                } else {
                                    pendingCaptureFile = outFile
                                    deliveryError = null
                                    cameraLauncher.launch(uri)
                                }
                            },
                            shape = Ec0Shapes.pill,
                        ) {
                            Icon(Icons.Filled.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (capturedBitmap == null) "Open Camera" else "Retake")
                        }
                    }
                }

                if (deliveryError != null) {
                    Text(
                        deliveryError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Button(
                    onClick = {
                        if (sending) return@Button
                        val bmp = capturedBitmap ?: return@Button
                        val encoded = encodeBitmapToCaptureResult(request, bmp, preferPng = false)
                        if (encoded == null) {
                            deliveryError = "Captured image exceeds inline limit — retake closer or lower lighting complexity"
                            return@Button
                        }
                        sending = true
                        deliveryError = null
                        onDeliver(encoded) { ok, err ->
                            sending = false
                            if (!ok) {
                                deliveryError = err ?: "Could not deliver capture — check connection and retry"
                            }
                        }
                    },
                    enabled = capturedBitmap != null && !sending,
                    shape = Ec0Shapes.pill,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (sending) {
                            "Sending…"
                        } else if (isDocScan) {
                            "Send Scanned Document to PC"
                        } else {
                            "Send Photo to PC"
                        },
                    )
                }
            }
        }
    }
}

private fun renderSketchToBitmap(
    width: Int,
    height: Int,
    sourceW: Int,
    sourceH: Int,
    strokes: List<DrawnStroke>,
): Bitmap {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    canvas.drawColor(AndroidColor.WHITE)
    val sx = width.toFloat() / sourceW.toFloat()
    val sy = height.toFloat() / sourceH.toFloat()
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    for (s in strokes) {
        paint.color = s.color.toArgb()
        paint.strokeWidth = s.widthPx * ((sx + sy) / 2f)
        if (s.points.size == 1) {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(s.points[0].x * sx, s.points[0].y * sy, paint.strokeWidth / 2f, paint)
            paint.style = Paint.Style.STROKE
        } else if (s.points.size >= 2) {
            val path = AndroidPath().apply {
                moveTo(s.points[0].x * sx, s.points[0].y * sy)
                for (i in 1 until s.points.size) {
                    lineTo(s.points[i].x * sx, s.points[i].y * sy)
                }
            }
            canvas.drawPath(path, paint)
        }
    }
    return bmp
}

private fun enhanceDocumentScanBitmap(source: Bitmap): Bitmap {
    val w = source.width
    val h = source.height
    val pixels = IntArray(w * h)
    source.getPixels(pixels, 0, w, 0, 0, w, h)
    for (i in pixels.indices) {
        val px = pixels[i]
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        val lum = (0.299f * r + 0.587f * g + 0.114f * b)
        // High-contrast paper whitening curve
        val boosted = (((lum - 128f) * 1.65f) + 142f).toInt().coerceIn(0, 255)
        pixels[i] = (0xFF shl 24) or (boosted shl 16) or (boosted shl 8) or boosted
    }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, w, 0, 0, w, h)
    }
}

private fun encodeBitmapToCaptureResult(
    request: CaptureRequestCommand,
    bitmap: Bitmap,
    preferPng: Boolean,
): CaptureResultInfo? {
    val out = ByteArrayOutputStream()
    val mime: String
    val rawBytes: ByteArray
    if (preferPng) {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        val png = out.toByteArray()
        if (png.size <= 240 * 1024) {
            mime = "image/png"
            rawBytes = png
        } else {
            out.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 84, out)
            mime = "image/jpeg"
            rawBytes = out.toByteArray()
        }
    } else {
        var q = 86
        var jpg: ByteArray
        do {
            out.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
            jpg = out.toByteArray()
            q -= 12
        } while (jpg.size > 240 * 1024 && q >= 38)
        mime = "image/jpeg"
        rawBytes = jpg
    }
    val b64u = rawBytes.toBase64UrlUnpadded()
    if (b64u.length > ContinuityCaptureProtocol.MAX_INLINE_B64_CHARS) return null
    return CaptureResultInfo(
        requestId = request.requestId,
        mode = request.mode,
        mime = mime,
        width = bitmap.width,
        height = bitmap.height,
        sizeBytes = rawBytes.size.toLong(),
        sha256Hex = Sha256.digest(rawBytes).toHex(),
        inlineBase64Url = b64u,
    )
}

/**
 * Decodes a full-resolution camera file captured via [ActivityResultContracts.TakePicture],
 * downsampling safely to [maxDimensionPx] (preventing OOM on 50MP+ sensors while delivering
 * crisp HD captures instead of 153×204 preview thumbnails) and normalizing EXIF rotation.
 */
private fun decodeFullResCaptureFile(file: File, maxDimensionPx: Int = 1600): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    var longest = maxOf(bounds.outWidth, bounds.outHeight)
    while (longest / (sampleSize * 2) >= maxDimensionPx) {
        sampleSize *= 2
    }

    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    var bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

    // Apply EXIF orientation so portrait photos/scans arrive upright on Linux.
    val rotationDeg = runCatching {
        when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }.getOrDefault(0f)

    if (rotationDeg != 0f) {
        val m = Matrix().apply { postRotate(rotationDeg) }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (rotated !== bmp) bmp.recycle()
        bmp = rotated
    }

    val finalLongest = maxOf(bmp.width, bmp.height)
    if (finalLongest > maxDimensionPx) {
        val scale = maxDimensionPx.toFloat() / finalLongest.toFloat()
        val targetW = (bmp.width * scale).toInt().coerceAtLeast(1)
        val targetH = (bmp.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
        if (scaled !== bmp) bmp.recycle()
        bmp = scaled
    }
    return bmp
}
