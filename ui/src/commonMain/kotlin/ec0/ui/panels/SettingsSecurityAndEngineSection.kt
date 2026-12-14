/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Swappable Backend Engine, AI Agents (MCP), Session Encryption,
 * Blind Relay, Sharing Safety, Diagnostics, and About cards.
 */
package ec0.ui.panels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.engine.api.Ec0EngineRegistry
import ec0.ui.models.SettingsState
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.HealthDiagnosticsCard

@Composable
internal fun SettingsSecurityAndEngineSection(
    bridge: UiBridge,
    settings: SettingsState,
    powerMode: Boolean,
) {
    val sessionSecurity by bridge.sessionSecurity.collectAsState()
    val mcpStatus by bridge.mcpBridgeStatus.collectAsState()
    val updateStatusText by bridge.updateStatusText.collectAsState()

    if (powerMode) {
        val engineDescriptor = remember { Ec0EngineRegistry.activeDescriptor() }
        SettingsCard("Backend Engine (:engine-api)") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.tile),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        engineDescriptor?.kind?.displayName ?: "Hybrid Rust JNI + Kotlin Core",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        engineDescriptor?.let {
                            "${it.id} · v${it.version} · ${it.cipherSuite}"
                        } ?: "Decoupled via :engine-api SPI — swap to pure Rust ec0-engine without touching :ui or ec0-mcp",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "Frontend (:ui) depends only on :engine-api. Any backend engine (Rust JNI, pure Rust ec0-engine daemon, or custom transport) can be registered in Ec0EngineRegistry without modifying UI screens.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (powerMode && bridge.hasDesktopIntegration) {
        SettingsCard("AI Agents & MCP (Rust ec0-mcp)") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Enable local AI Agent bridge", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (mcpStatus.running) {
                            "Listening locally on 127.0.0.1:${mcpStatus.port} · ${mcpStatus.toolCount} MCP tools ready · ${mcpStatus.lastActionSummary}"
                        } else {
                            "Expose all ec0 features over authenticated loopback IPC to Claude, Cursor, Windsurf, Codex, or custom AI agents"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.mcpBridgeEnabled,
                    onCheckedChange = { bridge.setMcpBridgeEnabled(it) },
                )
            }

            if (settings.mcpBridgeEnabled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                Text("Agent permission tier", style = MaterialTheme.typography.titleSmall)
                val tiers = listOf(
                    "Read-Only" to "read_only",
                    "Standard" to "standard",
                    "Full Control" to "full_control",
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    tiers.forEachIndexed { index, (label, wire) ->
                        SegmentedButton(
                            selected = settings.mcpPermissionTier == wire,
                            onClick = { bridge.setMcpPermissionTier(wire) },
                            shape = SegmentedButtonDefaults.itemShape(index, tiers.size),
                        ) { Text(label, maxLines = 1, softWrap = false) }
                    }
                }
                Text(
                    when (settings.mcpPermissionTier) {
                        "read_only" -> "Agents can inspect devices, battery, clipboard, notifications, SMS threads, and phone files — zero write actions."
                        "full_control" -> "Full automation: adds remote touch/text input, notification replies, SMS sending, app launching, and device revocation."
                        else -> "Everyday continuity: clipboard sync, URL handoff, file transfer, Focus mode, media, camera, mirror, and Find My. Blocks remote touch & SMS."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FilledTonalButton(
                        onClick = { bridge.copyMcpConfig("claude") },
                        shape = Ec0Shapes.pill,
                    ) { Text("Claude config", maxLines = 1, softWrap = false) }
                    FilledTonalButton(
                        onClick = { bridge.copyMcpConfig("cursor") },
                        shape = Ec0Shapes.pill,
                    ) { Text("Cursor / Windsurf", maxLines = 1, softWrap = false) }
                    FilledTonalButton(
                        onClick = { bridge.copyMcpConfig("claude-code") },
                        shape = Ec0Shapes.pill,
                    ) { Text("Claude Code CLI", maxLines = 1, softWrap = false) }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FilledTonalButton(
                        onClick = { bridge.copyMcpConfig("codex") },
                        shape = Ec0Shapes.pill,
                    ) { Text("Codex TOML", maxLines = 1, softWrap = false) }
                    FilledTonalButton(
                        onClick = bridge::copyAgentIntegrationGuide,
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy Agent Prompt", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }

    if (!powerMode) {
        SettingsCard("Privacy") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Filled.Shield,
                    contentDescription = null,
                    tint = ec0Colors().success,
                    modifier = Modifier.size(22.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text("Private & end-to-end encrypted", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Everything stays directly between your paired devices — no cloud accounts, no tracking.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (powerMode) {
        SettingsCard("Session Encryption") {
            val pqAccent = if (sessionSecurity.postQuantumActive) {
                ec0Colors().success
            } else if (sessionSecurity.connected) {
                ec0Colors().warning
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.tile),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Shield,
                        contentDescription = null,
                        tint = pqAccent,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        when {
                            sessionSecurity.postQuantumActive -> "Encrypted (ML-KEM-768 + X25519)"
                            sessionSecurity.connected -> "Encrypted (X25519 legacy peer)"
                            else -> "ML-KEM-768 + X25519 ready"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        sessionSecurity.cipherSuite,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    if (sessionSecurity.postQuantumActive) "ML-KEM-768"
                    else if (sessionSecurity.connected) "X25519"
                    else "Standby",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = pqAccent,
                )
            }

            if (sessionSecurity.connected && sessionSecurity.safetyNumber.isNotBlank()) {
                Surface(
                    shape = Ec0Shapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Text(
                            "Identity Safety Number (verify on both devices)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            sessionSecurity.safetyNumber,
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                        )
                        FilledTonalButton(
                            onClick = bridge::copySafetyNumber,
                            shape = Ec0Shapes.pill,
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy Safety Number", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Key Ratchet · Epoch #${sessionSecurity.rekeyEpoch}",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Session keys ratchet automatically every 30 min",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = bridge::rotateSessionKeysNow,
                    enabled = sessionSecurity.connected,
                    shape = Ec0Shapes.pill,
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Rotate Keys", maxLines = 1, softWrap = false)
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Require hybrid ML-KEM-768", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Reject connections that attempt to downgrade from hybrid ML-KEM-768 + X25519",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.requirePostQuantum,
                    onCheckedChange = { required ->
                        bridge.updateSettings { s -> s.copy(requirePostQuantum = required) }
                    },
                )
            }
        }

        SettingsCard("Off-LAN Blind Relay") {
            var showRelayGuide by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("Enable self-hosted relay fallback", style = MaterialTheme.typography.titleSmall)
                        IconButton(
                            onClick = { showRelayGuide = !showRelayGuide },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Filled.Info,
                                contentDescription = "How Off-LAN Blind Relay works",
                                tint = if (showRelayGuide) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    Text(
                        "Used only when direct LAN discovery fails (cellular or isolated Wi-Fi). The relay sees ciphertext only.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.blindRelayEnabled,
                    onCheckedChange = { enabled ->
                        bridge.updateSettings { s -> s.copy(blindRelayEnabled = enabled) }
                    },
                )
            }
            AnimatedVisibility(visible = showRelayGuide) {
                Surface(
                    shape = Ec0Shapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(12.dp),
                    ) {
                        Text(
                            "How to self-host ec0-relay (zero-knowledge)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            "Run the bundled static binary on any VPS or home server with TCP port 53330 open:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            shape = Ec0Shapes.chip,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "ec0-relay --bind 0.0.0.0:53330 --auth-token <secret>",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                        Text(
                            "Enter the exact same Host, Port, and Token on both Linux and Android. End-to-end ML-KEM-768 + ChaCha20-Poly1305 encryption happens on-device — the relay only forwards opaque ciphertext.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (settings.blindRelayEnabled) {
                var hostDraft by remember(settings.blindRelayHost) { mutableStateOf(settings.blindRelayHost) }
                var portDraft by remember(settings.blindRelayPort) { mutableStateOf(settings.blindRelayPort.toString()) }
                var tokenDraft by remember(settings.blindRelayAuthToken) { mutableStateOf(settings.blindRelayAuthToken) }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = hostDraft,
                        onValueChange = { v ->
                            hostDraft = v
                            bridge.updateSettings { it.copy(blindRelayHost = v.trim()) }
                        },
                        label = { Text("Relay host") },
                        placeholder = { Text("relay.example.com") },
                        singleLine = true,
                        shape = Ec0Shapes.chip,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = portDraft,
                        onValueChange = { v ->
                            val clean = v.filter { it.isDigit() }.take(5)
                            portDraft = clean
                            val parsed = clean.toIntOrNull()?.coerceIn(1, 65535) ?: 53330
                            bridge.updateSettings { it.copy(blindRelayPort = parsed) }
                        },
                        label = { Text("Port") },
                        singleLine = true,
                        shape = Ec0Shapes.chip,
                        modifier = Modifier.width(104.dp),
                    )
                }
                OutlinedTextField(
                    value = tokenDraft,
                    onValueChange = { v ->
                        tokenDraft = v
                        bridge.updateSettings { it.copy(blindRelayAuthToken = v.trim()) }
                    },
                    label = { Text("Shared relay token (optional)") },
                    singleLine = true,
                    shape = Ec0Shapes.chip,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    SettingsCard(if (powerMode) "Security" else "Sharing safety") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Require PIN for unpaired transfers", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Unpaired LAN devices must enter a PIN before sending files",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = settings.requirePin,
                onCheckedChange = { checked -> bridge.updateSettings { s -> s.copy(requirePin = checked) } },
            )
        }
        if (settings.requirePin) {
            OutlinedTextField(
                value = settings.pin,
                onValueChange = { v -> bridge.updateSettings { it.copy(pin = v.filter { c -> c.isDigit() }.take(8)) } },
                label = { Text("PIN (digits)") },
                singleLine = true,
                shape = Ec0Shapes.chip,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!bridge.hasDesktopIntegration) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Allow desktop file uploads", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Permits paired Linux desktop to upload files into granted storage folders",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.allowVfsUploads,
                    onCheckedChange = { checked -> bridge.updateSettings { s -> s.copy(allowVfsUploads = checked) } },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Auto-relay copied images & screenshots", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Pushes newly copied screenshots (up to 8 MB) straight to your desktop clipboard",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.autoRelayScreenshots,
                    onCheckedChange = { checked -> bridge.updateSettings { s -> s.copy(autoRelayScreenshots = checked) } },
                )
            }
        }
    }

    if (powerMode) {
        HealthDiagnosticsCard(bridge)
    }

    SettingsCard("About") {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "ec0 v1.0.0",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    if (powerMode) {
                        "Android and Linux continuity · ML-KEM-768 + X25519 · Ed25519 · ChaCha20-Poly1305 · Rust MCP · GPL-3.0"
                    } else {
                        "Seamless, private continuity between Android and Linux · Free & open source"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                updateStatusText?.takeIf { it.isNotBlank() }?.let { status ->
                    Text(
                        status,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            if (bridge.hasDesktopIntegration) {
                FilledTonalButton(
                    onClick = bridge::checkForUpdates,
                    shape = Ec0Shapes.pill,
                ) {
                    Text("Check for updates", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
