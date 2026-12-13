/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Embedded Monochrome Studio Phone Mirror Viewport:
 *   - Renders live Zero-ADB H.264 frames decoded into Compose ImageBitmaps right
 *     inside the desktop studio window (zero external ffplay windows required).
 *   - Translates pointer taps & drags into normalized permille `CMD_PHONE_TOUCH`
 *     gestures delivered directly to Android's AccessibilityService.
 *   - Includes hardware-style Back / Home / Recents / Screenshot / Pop-out / Stop
 *     controls and a live keyboard commit input bar.
 */
package ec0.ui.widgets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.Home
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors

@Composable
fun MirrorViewportOverlay(
    bridge: UiBridge,
    onStop: () -> Unit,
    isPoppedOut: Boolean = false,
) {
    val frameBytes by bridge.embeddedMirrorFrame.collectAsState()
    val statusBanner by bridge.statusBanner.collectAsState()
    val bitmap = remember(frameBytes) { frameBytes?.let { decodeEncodedImageBytes(it) } }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
    var dragEnd by remember { mutableStateOf(Offset.Zero) }
    var textDraft by remember { mutableStateOf("") }

    Box(
        modifier = if (isPoppedOut) {
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
        } else {
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.72f))
                .padding(24.dp)
        },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = if (isPoppedOut) Ec0Shapes.tile else Ec0Shapes.card,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = if (isPoppedOut) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = if (isPoppedOut) 0.dp else 16.dp,
            modifier = if (isPoppedOut) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxHeight(0.92f)
            },
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Studio top bar
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(ec0Colors().success, CircleShape),
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Live Phone Mirror",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Zero-ADB H.264 · Click or drag to control",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { bridge.saveMirrorScreenshot() }) {
                        Icon(Icons.Filled.CameraAlt, contentDescription = "Save screenshot", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = {
                            if (isPoppedOut) bridge.setMirrorPoppedOut(false) else bridge.popOutMirrorWindow()
                        },
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = if (isPoppedOut) "Dock back into studio" else "Pop out interactive window",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onStop) {
                        Icon(Icons.Filled.Close, contentDescription = "Stop mirror", modifier = Modifier.size(18.dp))
                    }
                }

                // Interactive Phone Frame Surface
                val contentW = bitmap?.width ?: 0
                val contentH = bitmap?.height ?: 0
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(Ec0Shapes.tile)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                        .onSizeChanged { viewportSize = it }
                        .pointerInput(contentW, contentH) {
                            detectTapGestures { pos ->
                                val mapped = mapPointToFittedPermille(
                                    pointX = pos.x,
                                    pointY = pos.y,
                                    viewportWidth = viewportSize.width,
                                    viewportHeight = viewportSize.height,
                                    contentWidth = contentW,
                                    contentHeight = contentH,
                                ) ?: return@detectTapGestures
                                bridge.sendPhoneTouch("tap", mapped.first, mapped.second, mapped.first, mapped.second, 50, null)
                            }
                        }
                        .pointerInput(contentW, contentH) {
                            detectDragGestures(
                                onDragStart = { start ->
                                    dragStart = start
                                    dragEnd = start
                                },
                                onDrag = { change, _ ->
                                    dragEnd = change.position
                                },
                                onDragEnd = {
                                    val s = mapPointToFittedPermille(
                                        pointX = dragStart.x,
                                        pointY = dragStart.y,
                                        viewportWidth = viewportSize.width,
                                        viewportHeight = viewportSize.height,
                                        contentWidth = contentW,
                                        contentHeight = contentH,
                                        clampOutside = true,
                                    ) ?: return@detectDragGestures
                                    val e = mapPointToFittedPermille(
                                        pointX = dragEnd.x,
                                        pointY = dragEnd.y,
                                        viewportWidth = viewportSize.width,
                                        viewportHeight = viewportSize.height,
                                        contentWidth = contentW,
                                        contentHeight = contentH,
                                        clampOutside = true,
                                    ) ?: return@detectDragGestures
                                    bridge.sendPhoneTouch("swipe", s.first, s.second, e.first, e.second, 180, null)
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "Live mirrored phone display",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(24.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(28.dp),
                                strokeWidth = 2.5.dp,
                            )
                            Text(
                                "Waiting for first H.264 keyframe from phone…",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                statusBanner?.takeIf { it.isNotBlank() }
                                    ?: "Approve the screen-cast prompt on your phone to begin streaming",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                // Keyboard text commit input
                val submitText = {
                    val clean = textDraft
                    if (clean.isNotEmpty()) {
                        bridge.sendPhoneTouch("text", 500, 500, 500, 500, 50, clean)
                        textDraft = ""
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = textDraft,
                        onValueChange = { textDraft = it },
                        placeholder = { Text("Type text to phone (Enter to send)…") },
                        singleLine = true,
                        shape = Ec0Shapes.chip,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submitText() }),
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalIconButton(onClick = submitText) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send text", modifier = Modifier.size(18.dp))
                    }
                }

                // Android system navigation + hardware volume bar
                Row(
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().height(40.dp),
                ) {
                    IconButton(onClick = { bridge.sendMediaControl("volume_down") }) {
                        Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = "Volume down", modifier = Modifier.size(19.dp))
                    }
                    IconButton(onClick = { bridge.sendPhoneTouch("back", 500, 500, 500, 500, 50, null) }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = { bridge.sendPhoneTouch("home", 500, 500, 500, 500, 50, null) }) {
                        Icon(Icons.Filled.Home, contentDescription = "Home", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = { bridge.sendPhoneTouch("recents", 500, 500, 500, 500, 50, null) }) {
                        Icon(Icons.Filled.CropSquare, contentDescription = "Recents", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { bridge.sendMediaControl("volume_up") }) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "Volume up", modifier = Modifier.size(19.dp))
                    }
                }
            }
        }
    }
}

/**
 * Maps a pointer coordinate inside a [ContentScale.Fit] viewport box into normalized
 * `0..1000` permille coordinates of the underlying mirrored phone frame, ignoring letterbox bars.
 * Returns `null` if the click lands inside the letterbox area (unless [clampOutside] is true).
 */
internal fun mapPointToFittedPermille(
    pointX: Float,
    pointY: Float,
    viewportWidth: Int,
    viewportHeight: Int,
    contentWidth: Int,
    contentHeight: Int,
    clampOutside: Boolean = false,
): Pair<Int, Int>? {
    if (viewportWidth <= 0 || viewportHeight <= 0) return null
    val imgLeft: Float
    val imgTop: Float
    val imgW: Float
    val imgH: Float
    if (contentWidth > 0 && contentHeight > 0) {
        val scale = minOf(
            viewportWidth.toFloat() / contentWidth.toFloat(),
            viewportHeight.toFloat() / contentHeight.toFloat(),
        )
        imgW = contentWidth * scale
        imgH = contentHeight * scale
        imgLeft = (viewportWidth - imgW) / 2f
        imgTop = (viewportHeight - imgH) / 2f
    } else {
        imgLeft = 0f
        imgTop = 0f
        imgW = viewportWidth.toFloat()
        imgH = viewportHeight.toFloat()
    }
    if (!clampOutside) {
        if (pointX < imgLeft || pointX > imgLeft + imgW || pointY < imgTop || pointY > imgTop + imgH) {
            return null
        }
    }
    val xP = (((pointX - imgLeft) / imgW.coerceAtLeast(1f)) * 1000f).toInt().coerceIn(0, 1000)
    val yP = (((pointY - imgTop) / imgH.coerceAtLeast(1f)) * 1000f).toInt().coerceIn(0, 1000)
    return xP to yP
}
