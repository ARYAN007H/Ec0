/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Everyday transfer, clipboard, and notification tiles extracted from HomePanel.
 */
package ec0.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.ClipboardShelfItemUi
import ec0.ui.models.NotificationItem
import ec0.ui.models.TransferItem
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import ec0.ui.theme.Ec0Shapes
import ec0.ui.widgets.formatByteSize

@Composable
internal fun FilesTile(
    transfers: List<TransferItem>,
    devices: List<UiDevice>,
    activeDeviceId: String?,
    bridge: UiBridge,
    pickFile: (onPicked: (Any?) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = transfers.firstOrNull { it.state == TransferState.RUNNING } ?: transfers.lastOrNull()
    val failed = transfers.lastOrNull { it.state == TransferState.FAILED }
    DashboardTile(
        title = "Fast Share",
        subtitle = when {
            active != null && active.state == TransferState.RUNNING -> buildString {
                append("${active.fileName} · ${active.progressPct}%")
                active.speedText?.let { append(" · $it") }
            }
            active != null && active.state == TransferState.DONE -> "Last: ${active.fileName} (${formatByteSize(active.sizeBytes)})"
            activeDeviceId != null -> "Encrypted multi-file & folder transfer ready"
            devices.isEmpty() -> "Listening for nearby ec0 devices on Wi-Fi…"
            else -> "${devices.size} nearby device(s) ready"
        },
        icon = Icons.Filled.ArrowUpward,
        iconTint = MaterialTheme.colorScheme.onSurface,
        live = activeDeviceId != null || devices.isNotEmpty(),
        clippedSubtitle = true,
        modifier = modifier,
    ) {
        if (activeDeviceId != null) {
            TileButton("Send files") {
                pickFile { ref -> ref?.let { bridge.sendFileToPairedPeer(it, activeDeviceId) } }
            }
        }
        if (failed != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    Icons.Filled.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    "Failed: ${failed.error ?: "transfer error"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ClipboardTile(
    bridge: UiBridge,
    summary: String,
    latestClip: ClipboardShelfItemUi?,
    autoSync: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val displaySubtitle = when {
        latestClip != null -> {
            val tag = when (latestClip.smartKind) {
                "URL" -> " · Link"
                "OTP" -> " · 2FA Code"
                "EMAIL" -> " · Email"
                "JSON" -> " · JSON"
                else -> ""
            }
            "${latestClip.sourceDevice}$tag"
        }
        else -> summary
    }
    DashboardTile(
        title = "Universal Clipboard",
        subtitle = displaySubtitle,
        icon = Icons.Filled.ContentPaste,
        iconTint = MaterialTheme.colorScheme.onSurface,
        live = autoSync,
        clippedSubtitle = true,
        modifier = modifier,
    ) {
        if (latestClip != null) {
            Surface(
                shape = Ec0Shapes.chip,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(
                        if (latestClip.sensitive) "•••••••• (sensitive · 30s TTL)" else latestClip.preview,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (latestClip.smartKind == "OTP" || latestClip.smartKind == "URL") FontFamily.Monospace else FontFamily.SansSerif,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (latestClip.smartKind == "URL" && !latestClip.smartValue.isNullOrBlank() && !latestClip.sensitive) {
                        IconButton(
                            onClick = { bridge.sendHandoffUrl(latestClip.smartValue) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = "Open link on peer",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    } else if (latestClip.smartKind == "OTP" && !latestClip.smartValue.isNullOrBlank()) {
                        IconButton(
                            onClick = { bridge.copyOtpCode(latestClip.smartValue) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Filled.Key,
                                contentDescription = "Copy OTP",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    IconButton(
                        onClick = { bridge.copyClipboardShelfEntry(latestClip.id) },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = "Copy to clipboard",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "Auto-sync",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TileButton("Push", subtle = true) { bridge.pushClipboardNow() }
            Switch(checked = autoSync, onCheckedChange = { bridge.setAutoSyncClipboard(it) })
        }
        if (compact && latestClip == null) {
            Text(
                "PC → phone syncs anytime; phone → PC pushes while ec0 is open.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun NotificationsTile(
    bridge: UiBridge,
    notifications: List<NotificationItem>,
    modifier: Modifier = Modifier,
) {
    val visibleNotifs = notifications.take(3)
    val head = visibleNotifs.firstOrNull()
    val latestReplyable = notifications.firstOrNull { it.canReply }
    DashboardTile(
        title = if (notifications.isEmpty()) "Notifications" else "Notifications (${notifications.size})",
        subtitle = if (head == null) {
            "Relayed notifications appear here with quick reply & OTP copy"
        } else {
            "${head.appName} · ${head.title.ifBlank { head.body }}"
        },
        icon = Icons.Filled.Notifications,
        iconTint = MaterialTheme.colorScheme.onSurface,
        live = notifications.isNotEmpty(),
        clippedSubtitle = true,
        modifier = modifier,
    ) {
        if (visibleNotifs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                visibleNotifs.forEachIndexed { nIdx, item ->
                    Surface(
                        shape = Ec0Shapes.chip,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        buildString {
                                            append(item.appName)
                                            if (item.title.isNotBlank() && !item.title.equals(item.appName, ignoreCase = true)) {
                                                append(" · ${item.title}")
                                            }
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.body.isNotBlank()) {
                                        Text(
                                            item.body,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { bridge.dismissNotification(item.id) },
                                    modifier = Modifier.size(24.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "Dismiss notification",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                            if (nIdx == 0) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                ) {
                                    item.otpCode?.takeIf { it.isNotBlank() }?.let { otp ->
                                        TileButton("Copy $otp") { bridge.copyOtpCode(otp) }
                                    }
                                    item.actions.take(3).forEachIndexed { idx, actionLabel ->
                                        TileButton(actionLabel, subtle = true) {
                                            bridge.triggerNotificationAction(item.id, idx, actionLabel)
                                        }
                                    }
                                    if (item.appPackage.isNotBlank()) {
                                        TileButton("Snooze 1h", subtle = true) { bridge.snoozeNotificationApp(item.appPackage, 60) }
                                        TileButton("Mute", subtle = true) { bridge.muteNotificationApp(item.appPackage) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (latestReplyable != null) {
            var reply by remember(latestReplyable.id) { mutableStateOf("") }
            val send = {
                if (reply.isNotBlank()) {
                    bridge.sendNotificationReply(latestReplyable.id, reply)
                    reply = ""
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = reply,
                    onValueChange = { reply = it },
                    placeholder = { Text("Reply to ${latestReplyable.appName}…", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    shape = Ec0Shapes.pill,
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                TileButton("Send", enabled = reply.isNotBlank()) { send() }
            }
        }
    }
}
