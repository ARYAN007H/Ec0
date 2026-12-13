/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Shared Home dashboard primitives: architectural link indicator,
 * single-elevation hairline tile shell, action button, nearby device cards,
 * and incoming transfer confirmation card.
 */
package ec0.ui.panels

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.SensorDoor
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ec0.core.localsend.DeviceType
import ec0.ui.models.IncomingRequest
import ec0.ui.models.PeerLinkState
import ec0.ui.models.UiDevice
import ec0.ui.theme.Ec0Motion
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.theme.protocolAccent
import ec0.ui.widgets.DeviceTypeIcon
import ec0.ui.widgets.ProtocolChip
import ec0.ui.widgets.formatByteSize

/** Unboxed live-link indicator for the dashboard header (zero decorative pill chrome). */
@Composable
internal fun PeerLinkChip(link: PeerLinkState) {
    val label = if (link.connected) link.transport else "Searching for paired device…"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(
                    if (link.connected) ec0Colors().success else MaterialTheme.colorScheme.outline,
                    CircleShape,
                ),
        )
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = if (link.connected) FontFamily.Monospace else FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
            color = if (link.connected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Single-elevation hairline dashboard tile shell — clean architectural border,
 * restrained live dot, intrinsic height so controls never clip.
 */
@Composable
internal fun DashboardTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    iconTint: Color,
    live: Boolean?,
    modifier: Modifier = Modifier,
    clippedSubtitle: Boolean = false,
    content: @Composable ColumnScope.() -> Unit = {},
) {
    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (live == true) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(9.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (live != null) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(
                                if (live) ec0Colors().success else MaterialTheme.colorScheme.outlineVariant,
                                CircleShape,
                            ),
                    )
                }
            }
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (clippedSubtitle) 2 else 3,
                overflow = TextOverflow.Ellipsis,
            )
            content()
        }
    }
}

@Composable
internal fun TileButton(
    label: String,
    destructive: Boolean = false,
    subtle: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = Ec0Shapes.pill,
        border = if (subtle && enabled) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 6.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = when {
                destructive -> MaterialTheme.colorScheme.errorContainer
                subtle -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> MaterialTheme.colorScheme.primary
            },
            contentColor = when {
                destructive -> MaterialTheme.colorScheme.onErrorContainer
                subtle -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onPrimary
            },
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            disabledContentColor = MaterialTheme.colorScheme.outline,
        ),
    ) {
        Text(label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun EmptyNearby(scanning: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.SensorDoor,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                modifier = Modifier.size(36.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                if (scanning) "Listening for nearby devices…" else "No nearby devices yet",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "Devices running ec0 on the same Wi-Fi appear here automatically",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Device tile with subtle GPU hover lift and tap-to-send action. */
@Composable
fun DeviceCard(
    device: UiDevice,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val liftPx by animateFloatAsState(
        targetValue = if (hovered) -4f else 0f,
        animationSpec = Ec0Motion.snappy(),
        label = "hoverLift",
    )
    val accent = protocolAccent(device.protocol)

    Card(
        shape = Ec0Shapes.card,
        interactionSource = interaction,
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { translationY = liftPx },
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(accent.copy(alpha = 0.14f), Ec0Shapes.tile),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        DeviceTypeIcon.forDevice(device),
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        device.alias,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        device.deviceModel ?: "Nearby device",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OnlineDot(device.online)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ProtocolChip(device.protocol, accent)
                if (device.hostAddress.isNotBlank()) {
                    Text(
                        device.hostAddress,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = onClick,
                shape = Ec0Shapes.pill,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("Send files")
            }
        }
    }
}

@Composable
fun OnlineDot(online: Boolean) {
    val color = if (online) ec0Colors().success else MaterialTheme.colorScheme.outlineVariant
    Box(
        modifier = Modifier
            .size(8.dp)
            .background(color, CircleShape),
    )
}

@Composable
fun deviceIcon(type: DeviceType): ImageVector = when (type) {
    DeviceType.MOBILE -> Icons.Filled.PhoneAndroid
    else -> Icons.Filled.Computer
}

internal fun gridHeight(count: Int, compact: Boolean): Dp {
    val cols = if (compact) 1 else 2
    val rows = (count + cols - 1) / cols
    return (rows * 190).dp
}

/** Incoming-transfer decision card (accept / accept & trust / decline). */
@Composable
internal fun IncomingRequestCard(
    request: IncomingRequest,
    onAccept: () -> Unit,
    onAcceptTrust: () -> Unit,
    onDecline: () -> Unit,
) {
    val accent = ec0Colors().synergy
    Card(
        shape = Ec0Shapes.hero,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Incoming transfer",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "${request.senderAlias} · ${request.files.size} file(s)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                )
            }
            request.files.take(4).forEach { f ->
                Text(
                    "• ${f.fileName} (${formatByteSize(f.size)})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                Button(onClick = onAccept, shape = Ec0Shapes.pill) {
                    Text("Accept", maxLines = 1, softWrap = false)
                }
                FilledTonalButton(onClick = onAcceptTrust, shape = Ec0Shapes.pill) {
                    Text("Accept & trust", maxLines = 1, softWrap = false)
                }
                FilledTonalButton(onClick = onDecline, shape = Ec0Shapes.pill) {
                    Text("Decline", maxLines = 1, softWrap = false)
                }
            }
            Text(
                "Trusted devices are accepted automatically next time",
                style = MaterialTheme.typography.labelSmall,
                color = accent.copy(alpha = 0.9f),
            )
        }
    }
}
