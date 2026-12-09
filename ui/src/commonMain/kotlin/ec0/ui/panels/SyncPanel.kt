/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.automirrored.filled.ScheduleSend
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.BiometricHardwareKeyCard
import ec0.ui.widgets.ClipboardShelfCard
import ec0.ui.widgets.ContinuityStudioAndCaptureCard
import ec0.ui.widgets.FocusSidecarAndTurboCard
import ec0.ui.widgets.LinkTelemetrySparkline
import ec0.ui.widgets.SectionHeader
import ec0.ui.widgets.SingleAppVirtualDisplayCard
import ec0.ui.widgets.SmsInboxCard

/**
 * Continuity — ships only verified, working end-to-end pillars:
 * Remote Input, Universal Clipboard + Encrypted Clipboard Shelf,
 * Notification Relay (+ Desktop→Phone privacy policy), USB-C Direct Link,
 * Native Phone Storage Mount (WebDAV), URL Handoff, and Live Link Telemetry.
 */
@Composable
fun SyncPanel(bridge: UiBridge) {
    val caps = bridge.capabilities
    val settings by bridge.settings.collectAsState()

    val clipboardSyncEnabled = remember { bridge.clipboardSyncEnabled }.collectAsState()
    val notificationRelayEnabled = remember { bridge.notificationRelayEnabled }.collectAsState()
    val usbTunnelActive by bridge.usbTunnelActive.collectAsState()
    val webDavMountUrl by bridge.webDavMountUrl.collectAsState()
    val audioSinkActive by bridge.audioSinkActive.collectAsState()
    val outboxPendingCount by bridge.outboxPendingCount.collectAsState()
    val universalControlBackend by bridge.universalControlBackend.collectAsState()
    val remoteHandoffUrl by bridge.remoteHandoffUrl.collectAsState()
    val linkTelemetry by bridge.linkTelemetry.collectAsState()
    val hotspotSsid by bridge.hotspotSsid.collectAsState()
    val mutedNotificationApps by bridge.mutedNotificationApps.collectAsState()

    val remoteInputLocal = bridge.remoteInput
    val remoteInputAvailable: Boolean = if (remoteInputLocal != null) {
        remoteInputLocal.available.collectAsState().value
    } else {
        false
    }

    var handoffDraft by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionHeader("Continuity")

        // Remote input (Android touchpad/keyboard/media controller)
        bridge.remoteInput?.let { remoteInput ->
            FeatureCard(
                icon = Icons.Filled.Mouse,
                title = "Remote Input",
                live = remoteInputAvailable,
                onToggle = if (remoteInputAvailable) ({ _ -> remoteInput.openTouchpad() }) else null,
                detail = if (remoteInputAvailable) {
                    "Precision trackpad, keyboard, presentation & media remote for your paired PC"
                } else {
                    "Connects automatically when paired desktop is reachable"
                },
            )
        }

        // Universal Clipboard
        FeatureCard(
            icon = Icons.Filled.ContentCopy,
            title = "Universal Clipboard",
            live = caps.clipboardSync && clipboardSyncEnabled.value,
            checked = clipboardSyncEnabled.value,
            onToggle = { bridge.setClipboardSyncEnabled(it) },
            detail = when {
                !clipboardSyncEnabled.value -> "Clipboard sync paused — toggle to resume"
                caps.clipboardSync -> "Copy on one device, paste on the other — sensitive OTPs auto-scrub in 30s"
                else -> "Waiting for paired link — sync resumes automatically"
            },
        )

        // Notification Relay (Phone ↔ Desktop)
        FeatureCard(
            icon = Icons.Filled.Notifications,
            title = "Notification Relay",
            live = caps.notifications && notificationRelayEnabled.value,
            checked = notificationRelayEnabled.value,
            onToggle = { bridge.setNotificationRelayEnabled(it) },
            detail = when {
                !notificationRelayEnabled.value && caps.notifications -> "Notification relay paused — toggle to resume"
                caps.notifications -> "Notifications & inline replies mirrored over encrypted session"
                else -> "Enable notification access on your phone to mirror alerts"
            },
        )

        // Desktop-only: Desktop → Phone notification relay policy (privacy & quiet hours)
        if (bridge.hasDesktopIntegration) {
            Card(
                shape = Ec0Shapes.card,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Mirror desktop alerts to phone",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Forwards Linux desktop notifications to your paired phone",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.notifRelayEnabled,
                            onCheckedChange = { enabled ->
                                bridge.updateSettings { it.copy(notifRelayEnabled = enabled) }
                            },
                        )
                    }
                    if (settings.notifRelayEnabled) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Title-only privacy mode", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Hide notification message body on the phone",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = settings.notifTitleOnly,
                                onCheckedChange = { titleOnly ->
                                    bridge.updateSettings { it.copy(notifTitleOnly = titleOnly) }
                                },
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Quiet hours (22:00 – 08:00)", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Pause desktop-to-phone notification forwarding overnight",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = settings.notifQuietHoursEnabled,
                                onCheckedChange = { quiet ->
                                    bridge.updateSettings { it.copy(notifQuietHoursEnabled = quiet) }
                                },
                            )
                        }
                    }
                }
            }
        }

        // Desktop-only: Native Phone Storage Mount (Loopback WebDAV for Dolphin/Nautilus)
        if (bridge.hasDesktopIntegration) {
            FeatureCard(
                icon = Icons.Filled.FolderShared,
                title = "Phone Storage Mount",
                live = webDavMountUrl != null,
                checked = webDavMountUrl != null,
                onToggle = { bridge.toggleWebDavPhoneMount() },
                detail = webDavMountUrl?.let { "Mounted at $it — open directly in Dolphin or Nautilus" }
                    ?: "Expose paired phone storage as a local authenticated WebDAV mount",
            )

            // PipeWire Bidirectional Audio Bridge (Phone -> PC live PCM16 sink)
            FeatureCard(
                icon = Icons.Filled.GraphicEq,
                title = "Phone Audio Sink",
                live = audioSinkActive,
                checked = audioSinkActive,
                onToggle = { bridge.togglePhoneAudioSink() },
                detail = if (audioSinkActive) {
                    "Streaming 48 kHz phone audio into Linux PipeWire / PulseAudio speakers"
                } else {
                    "Stream phone playback or mic audio directly through your PC speakers via PipeWire"
                },
            )

            // Universal Control screen-edge cursor handoff with Wayland portal capability status
            Card(
                shape = Ec0Shapes.card,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Universal Control Edge",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Slide PC cursor off an edge to control phone · $universalControlBackend",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val edges = listOf("off" to "Off", "left" to "Left", "right" to "Right", "top" to "Top", "bottom" to "Bottom")
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        edges.forEachIndexed { idx, (wire, label) ->
                            SegmentedButton(
                                selected = settings.universalControlEdge.equals(wire, ignoreCase = true),
                                onClick = { bridge.setUniversalControlEdge(wire) },
                                shape = SegmentedButtonDefaults.itemShape(idx, edges.size),
                            ) {
                                Text(label, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            // Continuity Capture (Photo/Scan/Sketch), Two-Way PipeWire Audio & Studio Effects
            ContinuityStudioAndCaptureCard(bridge)

            // Single-App Virtual Display Launcher + Hardware Codec (H.264 / H.265 / AV1)
            SingleAppVirtualDisplayCard(bridge)

            // Walk-Away Auto-Lock & Post-Quantum Biometric Desktop Unlock
            BiometricHardwareKeyCard(bridge)

            // Focus / DND Sync, Sidecar Display & Wi-Fi Direct Turbo
            FocusSidecarAndTurboCard(bridge)

            // Persistent SMS Inbox & Quick Compose
            SmsInboxCard(bridge)
        }

        // Offline Continuity Outbox status badge when items are queued for reconnect
        if (outboxPendingCount > 0) {
            Surface(
                shape = Ec0Shapes.card,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ScheduleSend, contentDescription = null, tint = ec0Colors().warning, modifier = Modifier.size(18.dp))
                    Text(
                        "$outboxPendingCount item(s) queued in Continuity Outbox — will auto-deliver on reconnect",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        // Desktop-only: USB-C Direct Tunnel (Tier-0 ultra-low-latency transport)
        if (bridge.hasUsbTunnelControl) {
            FeatureCard(
                icon = Icons.Filled.Usb,
                title = "USB-C Direct Link",
                live = usbTunnelActive,
                checked = usbTunnelActive,
                onToggle = { bridge.toggleUsbTunnel() },
                detail = if (usbTunnelActive) {
                    "Active over USB-C — ultra-low latency for files, webcam & mirroring"
                } else {
                    "Plug in your phone over USB-C for zero-Wi-Fi gigabit continuity"
                },
            )
        }

        // Desktop-only: Instant Hotspot 1-click connect via NetworkManager / USB Tethering
        if (bridge.hasDesktopIntegration) {
            Card(
                shape = Ec0Shapes.card,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.tile),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.WifiTethering,
                            contentDescription = null,
                            tint = if (hotspotSsid != null) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Instant Hotspot", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            hotspotSsid?.let { "Phone hotspot '$it' advertised — 1-click join via NetworkManager" }
                                ?: "Request phone hotspot or auto-detect USB tethering with one click",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(onClick = bridge::joinPhoneHotspot, shape = Ec0Shapes.pill) {
                        Text(if (hotspotSsid != null) "Join" else "Activate", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Muted Notification Apps management card (only visible when at least one app is muted)
        if (mutedNotificationApps.isNotEmpty()) {
            Card(
                shape = Ec0Shapes.card,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.NotificationsOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Muted Notification Apps", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                    mutedNotificationApps.sorted().forEach { pkg ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                pkg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FilledTonalButton(
                                onClick = { bridge.unmuteNotificationApp(pkg) },
                                shape = Ec0Shapes.pill,
                            ) {
                                Text("Unmute", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }

        // Real-Time Link Telemetry Sparkline Card
        Card(
            shape = Ec0Shapes.card,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.Speed, contentDescription = null, tint = ec0Colors().success, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Link Telemetry · ${linkTelemetry.gradeLabel}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val latestRtt = linkTelemetry.rttSamplesMs.lastOrNull()
                        Text(
                            buildString {
                                append(linkTelemetry.transportLabel)
                                if (latestRtt != null) append(" · ${latestRtt} ms RTT")
                                if (linkTelemetry.jitterMs > 0) append(" · ±${linkTelemetry.jitterMs} ms jitter")
                                append(" · ${linkTelemetry.recommendedBitrateMbps} Mbps rec")
                                if (linkTelemetry.autoFailoverActive) append(" · failover")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                LinkTelemetrySparkline(
                    samplesMs = linkTelemetry.rttSamplesMs,
                    accent = if (linkTelemetry.rttSamplesMs.isNotEmpty()) ec0Colors().success else MaterialTheme.colorScheme.outline,
                )
            }
        }

        // URL Handoff Card — send a link directly to the paired device's browser
        Card(
            shape = Ec0Shapes.card,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.tile),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.Link,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("URL Handoff", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Open any https:// link immediately on your paired device",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val sendUrl = {
                    val url = handoffDraft.trim()
                    if (url.isNotEmpty()) {
                        bridge.sendHandoffUrl(url)
                        handoffDraft = ""
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = handoffDraft,
                        onValueChange = { handoffDraft = it },
                        placeholder = { Text("https://example.com") },
                        singleLine = true,
                        shape = Ec0Shapes.chip,
                        keyboardActions = KeyboardActions(onSend = { sendUrl() }),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = sendUrl,
                        enabled = handoffDraft.trim().startsWith("http://") || handoffDraft.trim().startsWith("https://"),
                        shape = Ec0Shapes.pill,
                    ) {
                        Text("Send", maxLines = 1, softWrap = false)
                    }
                }
                remoteHandoffUrl?.takeIf { it.isNotBlank() }?.let { incomingUrl ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Filled.OpenInBrowser,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            incomingUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        FilledTonalButton(onClick = bridge::openRemoteHandoff, shape = Ec0Shapes.pill) {
                            Text("Open", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Real encrypted 20-slot cross-device Clipboard Shelf
        ClipboardShelfCard(bridge)
    }
}

@Composable
private fun FeatureCard(
    icon: ImageVector,
    title: String,
    live: Boolean,
    detail: String,
    checked: Boolean = live,
    onToggle: ((Boolean) -> Unit)? = null,
) {
    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(
            1.dp,
            if (live) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.tile),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (live) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(
                                if (live) ec0Colors().success else MaterialTheme.colorScheme.outlineVariant,
                                CircleShape,
                            ),
                    )
                }
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onToggle != null) {
                Spacer(Modifier.width(10.dp))
                Switch(checked = checked, onCheckedChange = { onToggle(it) })
            }
        }
    }
}
