/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Monochrome Studio floating Continuity HUD overlays:
 *  - Pillar 1: UniversalControlEdgeHud (screen-edge active indicator + instant Esc return)
 *  - Pillar 2: FloatingOtpSnifferPill (live 60s countdown + Copy / Auto-Type)
 *  - Pillar 3: PendingCaptureStatusPill (Continuity Camera / Scanner / Sketch awaiting indicator)
 *  - Pillar 4: LiveCallContinuityHud (live call timer + quick-SMS chips + PC audio handoff)
 *  - Pillar 6: FloatingHandoffDockPill (browser tab + video MM:SS timestamp resume)
 *  - Pillar 7: InstantScreenshotPreviewCard (decoded thumbnail + Copy / Save / Dismiss)
 */
package ec0.ui.widgets

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.HeadsetMic
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.ActiveCallUi
import ec0.ui.models.BrowserTabHandoffUi
import ec0.ui.models.PendingOtpUi
import ec0.ui.models.ScreenshotPreviewUi
import ec0.ui.models.UniversalControlHudUi
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import kotlinx.coroutines.delay

internal fun formatHandoffTimestamp(seconds: Long): String {
    if (seconds <= 0L) return "0:00"
    val h = seconds / 3600L
    val m = (seconds % 3600L) / 60L
    val s = seconds % 60L
    return if (h > 0L) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}

private fun formatOtpDisplay(code: String): String {
    val clean = code.trim()
    return if (clean.length == 6 && clean.all { it.isDigit() }) {
        "${clean.substring(0, 3)} ${clean.substring(3)}"
    } else {
        clean
    }
}

@Composable
fun UniversalControlEdgeHud(
    hud: UniversalControlHudUi,
    onReturnCursor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = Ec0Shapes.pill,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, ec0Colors().success),
        shadowElevation = 10.dp,
        modifier = modifier.widthIn(max = 520.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(ec0Colors().success, CircleShape),
            )
            Icon(
                Icons.Filled.Mouse,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(16.dp),
            )
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    "Universal Control · Pointer on ${hud.peerAlias.ifBlank { "Phone" }}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${hud.edge.uppercase()} edge · ${hud.backend} · Esc to return",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FilledTonalButton(
                onClick = onReturnCursor,
                shape = Ec0Shapes.pill,
            ) {
                Text("Return", maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
fun FloatingOtpSnifferPill(
    otp: PendingOtpUi,
    onCopy: () -> Unit,
    onAutoType: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var remainingSec by remember(otp.code, otp.expiresAtMs) {
        mutableLongStateOf(((otp.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceIn(0L, 60L))
    }

    LaunchedEffect(otp.code, otp.expiresAtMs) {
        while (true) {
            val left = ((otp.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            remainingSec = left
            if (left <= 0L) {
                onDismiss()
                break
            }
            delay(500L)
        }
    }

    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
        shadowElevation = 12.dp,
        modifier = modifier.widthIn(max = 360.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, Ec0Shapes.chip),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Key,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "2FA Code · ${otp.sender.ifBlank { "Phone" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        formatOtpDisplay(otp.code),
                        style = MaterialTheme.typography.titleLarge,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    "${remainingSec}s",
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(26.dp)) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Dismiss OTP",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            LinearProgressIndicator(
                progress = { (remainingSec / 60f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainer,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilledTonalButton(
                    onClick = onCopy,
                    shape = Ec0Shapes.pill,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Copy", maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onAutoType,
                    shape = Ec0Shapes.pill,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.Keyboard, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Auto-Type", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
fun PendingCaptureStatusPill(
    mode: String,
    onCancel: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val label = when (mode.lowercase()) {
        "document_scan" -> "Scan Document"
        "sketch" -> "Insert Sketch"
        else -> "Take Photo"
    }
    Surface(
        shape = Ec0Shapes.pill,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 8.dp,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Icon(
                Icons.Filled.CameraAlt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(15.dp),
            )
            Text(
                "Continuity Capture · Waiting for phone ($label)…",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            IconButton(
                onClick = onCancel,
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Cancel capture request",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
fun FloatingHandoffDockPill(
    tab: BrowserTabHandoffUi?,
    remoteUrl: String?,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = tab?.title?.takeIf { it.isNotBlank() }
        ?: tab?.url
        ?: remoteUrl
        ?: return
    val subtitle = when {
        tab != null && tab.mediaPositionSec > 0L -> "Resume at ${formatHandoffTimestamp(tab.mediaPositionSec)}"
        tab != null -> tab.url
        else -> "Continue from paired phone"
    }

    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 10.dp,
        modifier = modifier.widthIn(max = 380.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.chip),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.OpenInBrowser,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(17.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Handoff · $title",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FilledTonalButton(onClick = onOpen, shape = Ec0Shapes.pill) {
                Text("Open", maxLines = 1, softWrap = false)
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(26.dp)) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Dismiss Handoff",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
fun InstantScreenshotPreviewCard(
    preview: ScreenshotPreviewUi,
    onCopy: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap = remember(preview.fileName, preview.sizeBytes, preview.previewBytes.contentHashCode()) {
        decodeEncodedImageBytes(preview.previewBytes)
    }
    val kindLabel = when (preview.sourceKind.lowercase()) {
        "document_scan" -> "Document Scan"
        "sketch" -> "Phone Sketch"
        "photo" -> "Phone Photo"
        else -> "Phone Screenshot"
    }

    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 12.dp,
        modifier = modifier.widthIn(max = 310.dp),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Filled.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        kindLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            if (preview.width > 0 && preview.height > 0) {
                                append("${preview.width}×${preview.height} · ")
                            }
                            append(formatByteSize(preview.sizeBytes))
                            append(" · Copied")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(26.dp)) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Dismiss preview",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = preview.fileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(132.dp)
                        .clip(Ec0Shapes.tile)
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilledTonalButton(
                    onClick = onCopy,
                    shape = Ec0Shapes.pill,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Copy", maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onSave,
                    shape = Ec0Shapes.pill,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Save", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
fun LiveCallContinuityHud(
    call: ActiveCallUi,
    callAudioOnPc: Boolean,
    onAnswer: () -> Unit,
    onDeclineOrEnd: () -> Unit,
    onSendQuickSms: (String) -> Unit,
    onToggleCallAudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRinging = call.state.equals("ringing", ignoreCase = true)
    var showQuickReplies by remember(call.callId) { mutableStateOf(false) }
    var elapsedSec by remember(call.callId, isRinging) { mutableIntStateOf(0) }

    LaunchedEffect(call.callId, isRinging) {
        if (!isRinging) {
            while (true) {
                delay(1_000L)
                elapsedSec += 1
            }
        }
    }

    val quickReplies = remember {
        listOf(
            "I'll call you right back.",
            "In a meeting, text me.",
            "On my way.",
        )
    }

    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, if (isRinging) ec0Colors().success else MaterialTheme.colorScheme.outline),
        shadowElevation = 12.dp,
        modifier = modifier.widthIn(max = 540.dp).fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(ec0Colors().success.copy(alpha = 0.16f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Call,
                        contentDescription = null,
                        tint = ec0Colors().success,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        call.callerName.ifBlank { call.phoneNumber.ifBlank { "Incoming Call" } },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            if (isRinging) {
                                append("Incoming phone call")
                            } else {
                                append("Active call · ${formatHandoffTimestamp(elapsedSec.toLong())}")
                                if (callAudioOnPc) append(" · Audio on PC")
                            }
                            if (call.phoneNumber.isNotBlank()) append(" · ${call.phoneNumber}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isRinging) {
                    Button(
                        onClick = onAnswer,
                        colors = ButtonDefaults.buttonColors(containerColor = ec0Colors().success),
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.Filled.Call, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Answer", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = { showQuickReplies = !showQuickReplies },
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Message, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Quick SMS", maxLines = 1, softWrap = false)
                    }
                } else {
                    FilledTonalButton(
                        onClick = onToggleCallAudio,
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.Filled.HeadsetMic, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (callAudioOnPc) "Audio: PC" else "Route to PC", maxLines = 1, softWrap = false)
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onDeclineOrEnd,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Icon(Icons.Filled.CallEnd, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (isRinging) "Decline" else "End", maxLines = 1, softWrap = false)
                }
            }

            AnimatedVisibility(visible = isRinging && showQuickReplies) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                ) {
                    quickReplies.forEach { reply ->
                        FilledTonalButton(
                            onClick = {
                                onSendQuickSms(reply)
                                showQuickReplies = false
                            },
                            shape = Ec0Shapes.pill,
                        ) {
                            Text(reply, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}
