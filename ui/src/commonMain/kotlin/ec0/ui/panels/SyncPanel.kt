/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * More / Continuity Tools — calm, scannable grouped rows with zero text walls.
 * Everyday utilities upfront (Focus, Find My, Audio, Capture, Clipboard History,
 * Send Link); power tools cleanly tucked behind a single collapsible Advanced row.
 */
package ec0.ui.panels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

@Composable
fun SyncPanel(bridge: UiBridge) {
    val settings by bridge.settings.collectAsState()
    val focusMode by bridge.focusMode.collectAsState()
    val findMyRinging by bridge.findMyRinging.collectAsState()
    val usbActive by bridge.usbTunnelActive.collectAsState()
    val hotspotSsid by bridge.hotspotSsid.collectAsState()
    val audioSinkActive by bridge.audioSinkActive.collectAsState()
    val callAudioOnPc by bridge.callAudioOnPc.collectAsState()
    val clipboardShelf by bridge.clipboardShelf.collectAsState()
    val phoneApps by bridge.phoneApps.collectAsState()
    val smsThreads by bridge.smsThreads.collectAsState()
    val wifiDirectActive by bridge.wifiDirectTurboActive.collectAsState()
    val peerSupportsWifiDirect by bridge.peerSupportsWifiDirect.collectAsState()
    val adbReadyForAppStreaming by bridge.adbReadyForAppStreaming.collectAsState()
    val biometricUi by bridge.biometricUnlockUi.collectAsState()
    val cameraEffects by bridge.cameraEffects.collectAsState()

    var urlDraft by remember { mutableStateOf("") }
    var urlError by remember { mutableStateOf<String?>(null) }
    var smsTo by remember { mutableStateOf("") }
    var smsBody by remember { mutableStateOf("") }
    var showAdvanced by remember(settings.powerUserMode) { mutableStateOf(settings.powerUserMode) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            "More",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )

        // 1. Quick Controls
        GroupedSection("Quick Controls") {
            // Focus / DND
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.DoNotDisturbOn, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("Focus", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(64.dp))
                val modes = listOf("off" to "Off", "work" to "Work", "dnd" to "DND")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                    modes.forEachIndexed { idx, (id, label) ->
                        SegmentedButton(
                            selected = focusMode.equals(id, ignoreCase = true),
                            onClick = { bridge.setFocusMode(id) },
                            shape = SegmentedButtonDefaults.itemShape(idx, modes.size),
                        ) { Text(label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }

            if (bridge.canRingPhone) {
                SectionDivider()
                ActionRow(
                    icon = Icons.Filled.NotificationsActive,
                    title = "Find My Phone",
                    actionLabel = if (findMyRinging) "Stop" else "Ring",
                    destructive = findMyRinging,
                    onClick = { bridge.triggerFindMyPhone(!findMyRinging) },
                )
            }

            if (bridge.canLockPc) {
                SectionDivider()
                ActionRow(
                    icon = Icons.Filled.Lock,
                    title = "Lock PC",
                    actionLabel = "Lock",
                    onClick = bridge::lockRemoteWorkstation,
                )
            }

            if (bridge.hasUsbTunnelControl) {
                SectionDivider()
                ToggleRow(
                    icon = Icons.Filled.Usb,
                    title = "USB-C Direct Link",
                    checked = usbActive,
                    onCheckedChange = { bridge.toggleUsbTunnel() },
                )
            }

            hotspotSsid?.let { ssid ->
                SectionDivider()
                ActionRow(
                    icon = Icons.Filled.WifiTethering,
                    title = "Hotspot · $ssid",
                    actionLabel = "Join",
                    onClick = bridge::joinPhoneHotspot,
                )
            }
        }

        // 2. Audio & Capture
        GroupedSection("Audio & Capture") {
            ToggleRow(
                icon = Icons.Filled.Headphones,
                title = "Play Phone Audio on PC",
                checked = audioSinkActive,
                onCheckedChange = { bridge.togglePhoneAudioSink() },
            )
            SectionDivider()
            ToggleRow(
                icon = Icons.Filled.PhoneInTalk,
                title = "Route Call Audio to PC",
                checked = callAudioOnPc,
                onCheckedChange = { bridge.toggleCallAudioHandoff() },
            )
            SectionDivider()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            ) {
                Text(
                    "Insert from phone",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(end = 6.dp),
                )
                FilledTonalButton(
                    onClick = { bridge.requestPhoneCapture("photo") },
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Filled.CameraAlt, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Photo")
                }
                FilledTonalButton(
                    onClick = { bridge.requestPhoneCapture("document_scan") },
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Scan")
                }
                FilledTonalButton(
                    onClick = { bridge.requestPhoneCapture("sketch") },
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Filled.Draw, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Sketch")
                }
            }
        }

        // 3. Send Link to Phone
        GroupedSection("Send Link") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = {
                            urlDraft = it
                            if (urlError != null) urlError = null
                        },
                        placeholder = { Text("https://… or domain.com", style = MaterialTheme.typography.bodySmall) },
                        leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(17.dp)) },
                        isError = urlError != null,
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = {
                            val normalized = normalizeHandoffUrlInput(urlDraft)
                            if (normalized != null) {
                                urlError = null
                                bridge.sendHandoffUrl(normalized)
                                urlDraft = ""
                            } else {
                                urlError = "Enter a valid http:// or https:// web link (e.g. github.com/ARYAN007H/Ec0)"
                            }
                        },
                        enabled = urlDraft.isNotBlank(),
                        shape = Ec0Shapes.tile,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send link", modifier = Modifier.size(16.dp))
                    }
                }
                urlError?.let { err ->
                    Text(
                        err,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // 4. Clipboard History (compact, only shows items when available)
        if (clipboardShelf.isNotEmpty()) {
            GroupedSection(
                title = "Clipboard History",
                trailing = {
                    TextButton(onClick = bridge::clearUnpinnedClipboard) {
                        Text("Clear", style = MaterialTheme.typography.labelMedium)
                    }
                },
            ) {
                clipboardShelf.take(8).forEachIndexed { idx, item ->
                    if (idx > 0) SectionDivider()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { bridge.copyClipboardShelfEntry(item.id) }
                            .padding(vertical = 2.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                item.preview.ifBlank { item.mime },
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                item.sourceDevice,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { bridge.toggleClipboardPin(item.id) },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                Icons.Filled.PushPin,
                                contentDescription = "Pin",
                                tint = if (item.pinned) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        IconButton(
                            onClick = { bridge.copyClipboardShelfEntry(item.id) },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "Copy", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        // 5. Collapsible Advanced Drawer (keeps everyday view clean while preserving every power tool)
        Card(
            shape = Ec0Shapes.card,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvanced = !showAdvanced },
                ) {
                    Text(
                        "Advanced Tools",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        if (showAdvanced) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }

                AnimatedVisibility(visible = showAdvanced) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (peerSupportsWifiDirect || wifiDirectActive) {
                            SectionDivider()
                            ToggleRow(
                                icon = Icons.Filled.Bolt,
                                title = "Wi-Fi Direct Turbo",
                                checked = wifiDirectActive,
                                onCheckedChange = { bridge.toggleWifiDirectTurbo() },
                            )
                        }

                        SectionDivider()
                        ActionRow(
                            icon = Icons.Filled.Fingerprint,
                            title = "Biometric PC Unlock",
                            actionLabel = if (biometricUi.awaitingPhoneApproval) "Waiting…" else "Request",
                            onClick = bridge::requestBiometricDesktopUnlock,
                        )

                        // Camera Studio Effects (honest labels matching ffmpeg filter graph)
                        SectionDivider()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        ) {
                            Text("Camera FX", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 6.dp))
                            EffectToggleChip("Zoom 1.2×", cameraEffects.centerStage, bridge::toggleCameraCenterStage)
                            EffectToggleChip("Vignette", cameraEffects.portraitBlur, bridge::toggleCameraPortraitBlur)
                            EffectToggleChip("Lower Crop", cameraEffects.deskView, bridge::toggleCameraDeskView)
                        }

                        // Phone App Streaming (when phone advertised apps)
                        val uniqueApps = remember(phoneApps) { deduplicatePhoneApps(phoneApps) }
                        if (uniqueApps.isNotEmpty()) {
                            SectionDivider()
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Stream Phone App", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                if (!adbReadyForAppStreaming) {
                                    Text(
                                        "Requires USB-C or Wireless ADB (connect ADB in Settings to launch individual phone apps).",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                ) {
                                    uniqueApps.take(12).forEach { app ->
                                        FilledTonalButton(
                                            onClick = { bridge.launchPhoneApp(app.packageName) },
                                            enabled = adbReadyForAppStreaming,
                                            shape = Ec0Shapes.chip,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Text(app.label, maxLines = 1, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }

                        // Compact SMS send
                        SectionDivider()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("SMS", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            TextButton(onClick = bridge::requestSmsSync) {
                                Text("Refresh (${smsThreads.size})", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = smsTo,
                                onValueChange = { smsTo = it },
                                placeholder = { Text("Number", style = MaterialTheme.typography.bodySmall) },
                                singleLine = true,
                                modifier = Modifier.weight(0.38f),
                            )
                            OutlinedTextField(
                                value = smsBody,
                                onValueChange = { smsBody = it },
                                placeholder = { Text("Message…", style = MaterialTheme.typography.bodySmall) },
                                singleLine = true,
                                modifier = Modifier.weight(0.62f),
                            )
                            FilledTonalButton(
                                onClick = {
                                    if (smsTo.isNotBlank() && smsBody.isNotBlank()) {
                                        bridge.sendSmsMessage(smsTo.trim(), smsBody.trim())
                                        smsBody = ""
                                    }
                                },
                                enabled = smsTo.isNotBlank() && smsBody.isNotBlank(),
                                shape = Ec0Shapes.tile,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send SMS", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun GroupedSection(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
}

@Composable
private fun ToggleRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ActionRow(
    icon: ImageVector,
    title: String,
    actionLabel: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        FilledTonalButton(
            onClick = onClick,
            shape = Ec0Shapes.tile,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            colors = if (destructive) {
                ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
            } else {
                ButtonDefaults.filledTonalButtonColors()
            },
        ) {
            Text(actionLabel, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun EffectToggleChip(label: String, active: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        shape = Ec0Shapes.chip,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Text(label, maxLines = 1, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * Normalizes and validates user-entered links before handoff (`BUG-11`):
 * - Prepends `https://` to bare hostnames (e.g. `google.com`, `github.com/ARYAN007H/Ec0`)
 * - Strictly rejects unsafe schemes (`javascript:`, `file:`, `data:`, etc.), whitespace, or control chars
 * - Returns `null` when invalid so the caller preserves the user's draft and displays an inline error.
 */
fun normalizeHandoffUrlInput(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > 2_048) return null
    if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
    val schemeIdx = trimmed.indexOf("://")
    val colonIdx = trimmed.indexOf(':')
    val candidate = when {
        schemeIdx > 0 -> {
            val scheme = trimmed.substring(0, schemeIdx).lowercase()
            if (scheme != "http" && scheme != "https") return null
            trimmed
        }
        colonIdx > 0 -> {
            // Reject schemes like javascript:, data:, file:, tel:, mailto:
            val prefix = trimmed.substring(0, colonIdx)
            val isPortOnHost = prefix.contains('.') &&
                trimmed.substring(colonIdx + 1).takeWhile { it != '/' }.all { it.isDigit() } &&
                trimmed.substring(colonIdx + 1).takeWhile { it != '/' }.isNotEmpty()
            if (!isPortOnHost) return null
            "https://$trimmed"
        }
        else -> {
            val host = trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
            if (!host.contains('.') || host.startsWith('.') || host.endsWith('.')) return null
            "https://$trimmed"
        }
    }
    val afterScheme = candidate.substringAfter("://")
    val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
    if (host.isEmpty() || host.startsWith('.') || host.endsWith('.')) return null
    return candidate
}
