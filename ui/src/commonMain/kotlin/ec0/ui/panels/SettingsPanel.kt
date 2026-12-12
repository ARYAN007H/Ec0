/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Settings screen — organized cleanly into Experience Mode, System Setup,
 * Paired Devices, Device & Appearance, and Security / Swappable Engine sections.
 */
package ec0.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ec0.ui.models.PairedPeerInfo
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.SectionHeader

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
    val powerMode = settings.powerUserMode

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionHeader("Settings")

        SettingsCard("Experience mode") {
            val modes = listOf("Simple" to false, "Power Mode" to true)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { index, (label, isPower) ->
                    SegmentedButton(
                        selected = powerMode == isPower,
                        onClick = { bridge.updateSettings { it.copy(powerUserMode = isPower) } },
                        shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                    ) { Text(label, maxLines = 1, softWrap = false) }
                }
            }
            Text(
                if (powerMode) {
                    "Power Mode is active (Ctrl+Shift+P): showing backend engine info, AI Agent (MCP) controls, encryption keys, Blind Relay, codecs, ADB wireless pairing, and diagnostics."
                } else {
                    "Simple Mode keeps things calm and everyday. Switch to Power Mode anytime for backend engine details, AI Agents (MCP), encryption keys, and developer tools."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val visibleChecks = if (powerMode) setupChecks else setupChecks.filter { !it.ready }
        if (visibleChecks.isNotEmpty()) {
            val readyCount = setupChecks.count { it.ready }
            SettingsCard(
                if (powerMode) "System setup & health ($readyCount/${setupChecks.size} ready)"
                else "Quick fixes (${visibleChecks.size} item${if (visibleChecks.size == 1) "" else "s"} need attention)",
            ) {
                visibleChecks.forEachIndexed { idx, check ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            if (check.ready) Icons.Filled.CheckCircle else Icons.Filled.WarningAmber,
                            contentDescription = null,
                            tint = if (check.ready) ec0Colors().success else ec0Colors().warning,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(check.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                check.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!check.ready && check.actionLabel != null) {
                            FilledTonalButton(
                                onClick = { bridge.runSetupCheckAction(check.id) },
                                shape = Ec0Shapes.pill,
                            ) {
                                Text(check.actionLabel)
                            }
                        }
                    }
                }
            }
        }

        if (peerManagementLocal != null) {
            SettingsCard("Paired devices") {
                if (peers.isEmpty()) {
                    Text(
                        "No paired devices yet",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                peers.forEachIndexed { idx, peer ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    }
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                peer.alias,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (peer.connected) "Connected" else "Offline",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                color = if (peer.connected) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (powerMode) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    Icons.Filled.VerifiedUser,
                                    contentDescription = null,
                                    tint = ec0Colors().success,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    "Ed25519 · ${peer.fingerprintPrefix}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (powerMode) "Allow remote input" else "Allow phone to control cursor & keyboard",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    if (powerMode) "Pointer & keyboard injection from this paired device"
                                    else "Use your phone as a wireless trackpad and keyboard",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = "remote_input" in peer.grantedCapabilities,
                                onCheckedChange = { granted ->
                                    peerManagementLocal.setCapability(peer.deviceId, "remote_input", granted)
                                },
                            )
                        }
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            FilledTonalButton(
                                onClick = { peerManagementLocal.unpair(peer.deviceId) },
                                shape = Ec0Shapes.pill,
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                            ) {
                                Text("Unpair device")
                            }
                        }
                    }
                }
            }
        }

        SettingsDeviceAndAppearanceSection(bridge = bridge, settings = settings, powerMode = powerMode)
        SettingsSecurityAndEngineSection(bridge = bridge, settings = settings, powerMode = powerMode)

        Spacer(Modifier.height(12.dp))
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
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            content()
        }
    }
}
