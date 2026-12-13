/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Modular Home dashboard sections: adaptive layout breakpoints, inline multi-device
 * pairing QR card, paired-peer switcher strip, connected peer hero card, battery badge,
 * and incoming URL handoff banner.
 */
package ec0.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.PairingQr
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import kotlin.math.ceil
import kotlin.math.floor

/** Adaptive dashboard grid column count across phone, split-pane, and wide desktop viewports. */
fun computeAdaptiveTileColumns(compact: Boolean, widthDp: Float): Int =
    if (compact || widthDp < 680f) 1 else if (widthDp >= 1040f) 3 else 2

@Composable
internal fun InlinePairingQrCard(
    qr: PairingQr,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(18.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Canvas(modifier = Modifier.size(156.dp)) {
                drawRect(color = Color.White)
                val quietZone = 2
                val totalModules = qr.size + quietZone * 2
                if (qr.size > 0 && qr.modules.size >= qr.size * qr.size) {
                    val cellSize = size.minDimension / totalModules.toFloat()
                    for (y in 0 until qr.size) {
                        for (x in 0 until qr.size) {
                            if (qr.modules[y * qr.size + x]) {
                                val x0 = floor((x + quietZone) * cellSize)
                                val y0 = floor((y + quietZone) * cellSize)
                                val x1 = ceil((x + quietZone + 1) * cellSize)
                                val y1 = ceil((y + quietZone + 1) * cellSize)
                                drawRect(
                                    color = Color.Black,
                                    topLeft = Offset(x0, y0),
                                    size = Size(x1 - x0, y1 - y0),
                                )
                            }
                        }
                    }
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Pair another phone",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Scan with ec0 on another Android phone to connect multiple devices simultaneously over hybrid ML-KEM-768 + X25519.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TileButton("Refresh QR", subtle = true, onClick = onRefresh)
                    TileButton("Done", subtle = true, onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
internal fun MultiDeviceSwitcherRow(
    tilePeers: List<String>,
    connectedPeers: List<ConnectedPeerSummary>,
    devices: List<UiDevice>,
    activeId: String?,
    onSelectPeer: (String) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
    ) {
        tilePeers.forEach { deviceId ->
            val summary = connectedPeers.firstOrNull { it.deviceId.equals(deviceId, ignoreCase = true) }
            val alias = summary?.alias
                ?: devices.firstOrNull { it.id == deviceId }?.alias
                ?: deviceId.take(8)
            val selected = activeId.equals(deviceId, ignoreCase = true)
            FilledTonalButton(
                onClick = { onSelectPeer(deviceId) },
                shape = Ec0Shapes.pill,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(
                            if (summary?.connected == true) ec0Colors().success
                            else MaterialTheme.colorScheme.outline,
                            CircleShape,
                        ),
                )
                Spacer(Modifier.width(7.dp))
                val metaSuffix = when {
                    summary?.connected == true && summary.batteryPct != null -> " · ${summary.batteryPct}%"
                    summary?.connected == true -> " · ${summary.transport}"
                    else -> " · Offline"
                }
                Text(
                    "$alias$metaSuffix",
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
internal fun ConnectedPeerHeroCard(
    peer: ConnectedPeerSummary,
    bridge: UiBridge,
    mirrorRunning: Boolean,
    cameraStreaming: Boolean,
    findMyRinging: Boolean,
    compact: Boolean,
    onSendFile: () -> Unit,
) {
    Card(
        shape = Ec0Shapes.hero,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(
            1.dp,
            if (peer.connected) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            Ec0Shapes.tile,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (compact) Icons.Filled.Computer else Icons.Filled.PhoneAndroid,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            peer.alias,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        OnlineDot(peer.connected)
                        if (peer.connected && peer.postQuantumActive) {
                            Surface(
                                shape = Ec0Shapes.pill,
                                color = ec0Colors().success.copy(alpha = 0.13f),
                                border = BorderStroke(1.dp, ec0Colors().success.copy(alpha = 0.42f)),
                            ) {
                                Text(
                                    "PQ · ML-KEM-768",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ec0Colors().success,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    val metaLine = buildString {
                        append(if (peer.connected) peer.transport else "Offline · reconnecting")
                        if (peer.fingerprintPrefix.isNotBlank()) {
                            append(" · ")
                            append(peer.fingerprintPrefix.take(8))
                        }
                        peer.storageLabel?.let { append(" · $it") }
                        peer.tempCelsius?.let { append(" · $it") }
                        peer.wifiSignalPct?.let { append(" · Wi-Fi $it%") }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        if (peer.fingerprintPrefix.isNotBlank()) {
                            Icon(
                                Icons.Filled.VerifiedUser,
                                contentDescription = "Verified peer",
                                tint = ec0Colors().success,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Text(
                            metaLine,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                peer.batteryPct?.let { pct ->
                    Spacer(Modifier.width(8.dp))
                    BatteryBadge(pct = pct, charging = peer.isCharging)
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            ) {
                Button(
                    onClick = onSendFile,
                    enabled = peer.connected,
                    shape = Ec0Shapes.pill,
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Send files")
                }
                if (!compact) {
                    FilledTonalButton(
                        onClick = {
                            if (mirrorRunning) bridge.stopScreenMirror()
                            else bridge.startMirrorFor(peer.deviceId)
                        },
                        enabled = peer.connected || mirrorRunning,
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.Filled.DesktopWindows, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (mirrorRunning) "Stop mirror" else "Mirror")
                    }
                    FilledTonalButton(
                        onClick = {
                            if (cameraStreaming) bridge.stopCamera()
                            else bridge.startCameraFor(peer.deviceId)
                        },
                        enabled = peer.connected || cameraStreaming,
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.Filled.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (cameraStreaming) "Stop webcam" else "Webcam")
                    }
                    if (bridge.canRingPhone) {
                        FilledTonalButton(
                            onClick = { bridge.triggerFindMyPhone(!findMyRinging) },
                            enabled = peer.connected,
                            shape = Ec0Shapes.pill,
                            colors = if (findMyRinging) {
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            } else {
                                ButtonDefaults.filledTonalButtonColors()
                            },
                        ) {
                            Icon(Icons.Filled.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (findMyRinging) "Stop ring" else "Ring phone", maxLines = 1, softWrap = false)
                        }
                    }
                } else {
                    val remoteInput = bridge.remoteInput
                    val remoteAvail = remoteInput?.available?.collectAsState()?.value == true
                    if (remoteInput != null) {
                        FilledTonalButton(
                            onClick = { remoteInput.openTouchpad() },
                            enabled = remoteAvail,
                            shape = Ec0Shapes.pill,
                        ) {
                            Icon(Icons.Filled.TouchApp, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Trackpad")
                        }
                    }
                    if (bridge.canLockPc) {
                        FilledTonalButton(
                            onClick = bridge::lockRemoteWorkstation,
                            enabled = peer.connected,
                            shape = Ec0Shapes.pill,
                        ) {
                            Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Lock PC")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BatteryBadge(pct: Int, charging: Boolean) {
    val clamped = pct.coerceIn(0, 100)
    val tint = when {
        charging -> ec0Colors().success
        clamped <= 20 -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        shape = Ec0Shapes.chip,
        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(
                    if (charging) Icons.Filled.BatteryChargingFull else Icons.Filled.BatteryStd,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    "$clamped%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = tint,
                )
            }
            Spacer(Modifier.height(3.dp))
            LinearProgressIndicator(
                progress = { clamped / 100f },
                modifier = Modifier.width(44.dp).height(4.dp).clip(CircleShape),
                color = tint,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
    }
}

@Composable
internal fun HandoffBanner(
    url: String,
    onOpen: () -> Unit,
    onDismiss: (() -> Unit)? = null,
) {
    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Filled.OpenInBrowser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.size(22.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    "Continue from paired device",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Text(
                    url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Button(onClick = onOpen, shape = Ec0Shapes.pill) {
                Text("Open")
            }
            if (onDismiss != null) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Dismiss handoff link",
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
