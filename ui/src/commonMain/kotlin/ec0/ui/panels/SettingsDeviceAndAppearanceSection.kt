/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Device setup, OS integration, QR pairing, profile, and Blueprint/Daylight appearance cards.
 */
package ec0.ui.panels

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ec0.ui.models.SettingsState
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Seed
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors

@Composable
internal fun SettingsDeviceAndAppearanceSection(
    bridge: UiBridge,
    settings: SettingsState,
    powerMode: Boolean,
) {
    val pairingQr by bridge.smartConnectPairingQr.collectAsState()
    val ec0Qr by bridge.pairingQr.collectAsState()
    var aliasDraft by remember(settings.alias) { mutableStateOf(settings.alias) }

    val phoneCameraLocal = bridge.phoneCamera
    if (phoneCameraLocal != null) {
        val cameraGrant by phoneCameraLocal.grant.collectAsState()
        SettingsCard("Phone Webcam permission") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Camera streaming", style = MaterialTheme.typography.titleSmall)
                    Text(
                        cameraGrant.detailLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!cameraGrant.granted) {
                    Button(
                        onClick = { phoneCameraLocal.requestGrant() },
                        shape = Ec0Shapes.pill,
                    ) {
                        Text(if (cameraGrant.needsSystemSettings) "Open settings" else "Enable")
                    }
                } else {
                    Text(
                        cameraGrant.stateLine,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = ec0Colors().success,
                    )
                }
            }
        }
    }

    if (bridge.hasDesktopIntegration) {
        SettingsCard(if (powerMode) "System presence & tray" else "Startup & background") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (powerMode) "Start silently in tray on login" else "Start automatically when you sign in",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (powerMode) "Launches ec0 --tray on desktop login with zero startup window; single-instance IPC wakes this window on demand"
                        else "Runs quietly in the background so your phone connects as soon as you open your laptop",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.autostartOnLogin,
                    onCheckedChange = { enabled -> bridge.setAutostartOnLogin(enabled) },
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (powerMode) "Keep running in tray on close" else "Stay connected when window is closed",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        if (powerMode) "Closing the window keeps clipboard, OTP auto-type, Focus, VFS mount, and AirDrop active from the tray menu"
                        else "Keeps clipboard sync, notifications, and file sharing working in the menu bar",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.minimizeToTray,
                    onCheckedChange = { checked -> bridge.updateSettings { s -> s.copy(minimizeToTray = checked) } },
                )
            }
        }
    } else {
        SettingsCard("Invisible system integration") {
            Text(
                "ec0 works across Android without opening this window: highlight text anywhere and tap \"Send to PC\", share links or files from Chrome/Gallery straight to your Linux desktop, long-press the ec0 icon for instant actions, or add the 4 Quick Settings tiles (Clipboard sync, Send to PC, Focus sync, Lock my PC). Paired devices reconnect automatically after reboot.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    ec0Qr?.let { qr ->
        SettingsCard("Pair another ec0 device (QR)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QrMatrixCanvas(sizePx = 180, matrixSize = qr.size, modules = qr.modules.toBooleanArray())
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Multi-device encrypted pairing",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Scan this QR with the ec0 Android app to add another phone without removing existing paired devices. Rotates automatically after every pair.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(
                        onClick = bridge::refreshPairingQr,
                        shape = Ec0Shapes.pill,
                    ) {
                        Text("New QR code", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }

    if (powerMode) {
        pairingQr?.let { qr ->
            SettingsCard("Quick-pair QR (Smart Connect compatible)") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QrMatrixCanvas(sizePx = 200, matrixSize = qr.size, modules = qr.modules.toBooleanArray())
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${qr.deviceName} · port ${qr.wsPort}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Optional interoperability QR for TLS-pinned Smart Connect clients on your local network.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    SettingsCard("Device profile") {
        OutlinedTextField(
            value = aliasDraft,
            onValueChange = { aliasDraft = it },
            label = { Text("Device name") },
            singleLine = true,
            shape = Ec0Shapes.chip,
            modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                if (aliasDraft != settings.alias) {
                    TextButton(onClick = {
                        bridge.updateSettings { it.copy(alias = aliasDraft.trim().ifBlank { "ec0" }) }
                    }) { Text("Save") }
                }
            },
        )
        Text(
            "Shown to nearby and paired devices on your network",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SettingsCard("Appearance") {
        val currentSeed = Ec0Seed.fromId(settings.themeSeed)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Accent palette", style = MaterialTheme.typography.titleSmall)
                Text(
                    currentSeed.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Ec0Seed.entries.forEach { seed ->
                val selected = currentSeed == seed
                Box(
                    modifier = Modifier
                        .padding(start = 10.dp)
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(seed.swatch)
                        .border(
                            width = if (selected) 2.5.dp else 1.dp,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            shape = CircleShape,
                        )
                        .clickable { bridge.updateSettings { it.copy(themeSeed = seed.id) } },
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(
                "Theme (Blueprint dark / Daylight light)",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                softWrap = false,
            )
            val options = listOf("System", "Light", "Dark")
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                options.forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = when (label) {
                            "System" -> settings.darkTheme == null
                            "Light" -> settings.darkTheme == false
                            else -> settings.darkTheme == true
                        },
                        onClick = {
                            bridge.updateSettings {
                                it.copy(
                                    darkTheme = when (label) {
                                        "System" -> null
                                        "Light" -> false
                                        else -> true
                                    },
                                )
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    ) { Text(label, maxLines = 1, softWrap = false) }
                }
            }
        }
        if (bridge.supportsDynamicColor) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Dynamic wallpaper colors", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Adapt ec0's palette automatically to your Material You wallpaper",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.dynamicColor,
                    onCheckedChange = { checked -> bridge.updateSettings { s -> s.copy(dynamicColor = checked) } },
                )
            }
        }
    }
}

@Composable
private fun QrMatrixCanvas(
    sizePx: Int,
    matrixSize: Int,
    modules: BooleanArray,
) {
    Canvas(modifier = Modifier.size(sizePx.dp)) {
        drawRect(color = Color.White)
        val quietZone = 2
        val totalModules = matrixSize + quietZone * 2
        if (matrixSize > 0 && modules.size >= matrixSize * matrixSize) {
            val cellSize = size.minDimension / totalModules.toFloat()
            for (y in 0 until matrixSize) {
                for (x in 0 until matrixSize) {
                    if (modules[y * matrixSize + x]) {
                        val x0 = kotlin.math.floor((x + quietZone) * cellSize)
                        val y0 = kotlin.math.floor((y + quietZone) * cellSize)
                        val x1 = kotlin.math.ceil((x + quietZone + 1) * cellSize)
                        val y1 = kotlin.math.ceil((y + quietZone + 1) * cellSize)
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
}
