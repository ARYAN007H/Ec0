/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Settings screen — calm, zero-bloat grouped settings.
 * Everyday options upfront (Paired Devices, Device Name, Theme, Startup/Privacy,
 * Mirror & Camera quality); developer & security tools cleanly collapsed under
 * a single Advanced drawer.
 */
package ec0.ui.panels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ec0.ui.models.PairedPeerInfo
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Seed
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors

@Composable
fun SettingsPanel(bridge: UiBridge) {
    val peerManagementLocal = bridge.peerManagement
    val peers: List<PairedPeerInfo> = if (peerManagementLocal != null) {
        peerManagementLocal.peers.collectAsState().value
    } else {
        emptyList()
    }
    val settings by bridge.settings.collectAsState()
    val setupChecks by bridge.setupChecks.collectAsState()
    val phoneCameraGrant = bridge.phoneCamera?.grant?.collectAsState()?.value
    var showAdvanced by remember(settings.powerUserMode) { mutableStateOf(settings.powerUserMode) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            "Settings",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )

        // 1. Only surface Setup fixes if something actually needs attention
        val missingChecks = setupChecks.filter { !it.ready }
        if (missingChecks.isNotEmpty()) {
            SettingsCard("Needs Attention") {
                missingChecks.forEachIndexed { idx, check ->
                    if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            Icons.Filled.WarningAmber,
                            contentDescription = null,
                            tint = ec0Colors().warning,
                            modifier = Modifier.size(18.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(check.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                check.subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (check.actionLabel != null) {
                            FilledTonalButton(
                                onClick = { bridge.runSetupCheckAction(check.id) },
                                shape = Ec0Shapes.tile,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) { Text(check.actionLabel, maxLines = 1) }
                        }
                    }
                }
            }
        }

        // Android camera permission prompt (only when not granted yet)
        if (phoneCameraGrant != null && !phoneCameraGrant.granted) {
            SettingsCard("Phone Camera") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Camera permission", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            phoneCameraGrant.stateLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(
                        onClick = { bridge.phoneCamera?.requestGrant() },
                        shape = Ec0Shapes.tile,
                    ) { Text("Allow") }
                }
            }
        }

        // 2. Paired Devices
        if (peerManagementLocal != null) {
            SettingsCard("Paired Devices") {
                if (peers.isEmpty()) {
                    Text(
                        "No paired devices",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                peers.forEachIndexed { idx, peer ->
                    if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(peer.alias, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (peer.connected) "Connected" else "Offline",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (peer.connected) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            FilledTonalButton(
                                onClick = { peerManagementLocal.unpair(peer.deviceId) },
                                shape = Ec0Shapes.tile,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                            ) { Text("Unpair", style = MaterialTheme.typography.labelMedium) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "Remote cursor & keyboard",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = "remote_input" in peer.grantedCapabilities,
                                onCheckedChange = { granted ->
                                    peerManagementLocal.setCapability(peer.deviceId, "remote_input", granted)
                                },
                            )
                        }
                    }
                }
            }
        }

        // 3. General & Appearance
        SettingsCard("General") {
            OutlinedTextField(
                value = settings.alias,
                onValueChange = { alias -> bridge.updateSettings { it.copy(alias = alias) } },
                label = { Text("Device name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            // Theme mode
            val themeModes = listOf(null to "System", false to "Light", true to "Dark")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                themeModes.forEachIndexed { idx, (darkVal, label) ->
                    SegmentedButton(
                        selected = settings.darkTheme == darkVal,
                        onClick = { bridge.updateSettings { it.copy(darkTheme = darkVal) } },
                        shape = SegmentedButtonDefaults.itemShape(idx, themeModes.size),
                    ) { Text(label, maxLines = 1, softWrap = false) }
                }
            }

            // Accent swatch row
            val currentSeed = Ec0Seed.fromId(settings.themeSeed)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Accent", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                Ec0Seed.entries.forEach { seed ->
                    val selected = seed == currentSeed
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(seed.swatch)
                            .border(
                                width = if (selected) 2.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant,
                                shape = CircleShape,
                            )
                            .clickable { bridge.updateSettings { it.copy(themeSeed = seed.id) } },
                    ) {
                        if (selected) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = seed.label,
                                tint = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }

            if (bridge.hasDesktopIntegration) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                SimpleSettingSwitch(
                    label = "Start on login",
                    checked = settings.autostartOnLogin,
                    onCheckedChange = bridge::setAutostartOnLogin,
                )
                SimpleSettingSwitch(
                    label = "Minimize to system tray",
                    checked = settings.minimizeToTray,
                    onCheckedChange = { v -> bridge.updateSettings { it.copy(minimizeToTray = v) } },
                )
                SimpleSettingSwitch(
                    label = "Lock PC when phone walks away",
                    checked = settings.walkAwayAutoLock,
                    onCheckedChange = bridge::setWalkAwayAutoLock,
                )
            } else {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                SimpleSettingSwitch(
                    label = "Auto-send screenshots to PC",
                    checked = settings.autoRelayScreenshots,
                    onCheckedChange = { v -> bridge.updateSettings { it.copy(autoRelayScreenshots = v) } },
                )
                SimpleSettingSwitch(
                    label = "Allow PC file uploads",
                    checked = settings.allowVfsUploads,
                    onCheckedChange = { v -> bridge.updateSettings { it.copy(allowVfsUploads = v) } },
                )
            }
        }

        // 4. Mirror & Webcam Essentials
        SettingsCard("Display & Webcam") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Mirror FPS", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                val fpsChoices = listOf(30, 60, 120)
                SingleChoiceSegmentedButtonRow {
                    fpsChoices.forEachIndexed { idx, fps ->
                        SegmentedButton(
                            selected = settings.mirrorMaxFps == fps,
                            onClick = { bridge.updateSettings { it.copy(mirrorMaxFps = fps) } },
                            shape = SegmentedButtonDefaults.itemShape(idx, fpsChoices.size),
                        ) { Text("$fps", maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Webcam Quality", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                val resChoices = listOf("720p", "1080p")
                SingleChoiceSegmentedButtonRow {
                    resChoices.forEachIndexed { idx, res ->
                        SegmentedButton(
                            selected = settings.cameraResolution.equals(res, ignoreCase = true),
                            onClick = { bridge.updateSettings { it.copy(cameraResolution = res) } },
                            shape = SegmentedButtonDefaults.itemShape(idx, resChoices.size),
                        ) { Text(res, maxLines = 1, style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
            SimpleSettingSwitch(
                label = "Forward phone audio while mirroring",
                checked = settings.mirrorAudio,
                onCheckedChange = { v -> bridge.updateSettings { it.copy(mirrorAudio = v) } },
            )
            SimpleSettingSwitch(
                label = "Turn off phone screen while mirroring",
                checked = settings.mirrorTurnScreenOff,
                onCheckedChange = { v -> bridge.updateSettings { it.copy(mirrorTurnScreenOff = v) } },
            )
        }

        // 5. Collapsed Advanced & Developer Drawer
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
                        .clickable {
                            showAdvanced = !showAdvanced
                            bridge.updateSettings { it.copy(powerUserMode = showAdvanced) }
                        },
                ) {
                    Text(
                        "Advanced & Developer",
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
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        SettingsSecurityAndEngineSection(
                            bridge = bridge,
                            settings = settings,
                            powerMode = true,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun SimpleSettingSwitch(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun SettingsCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
}
