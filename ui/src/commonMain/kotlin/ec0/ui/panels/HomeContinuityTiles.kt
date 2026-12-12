/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Continuity capability tiles extracted from HomePanel:
 * Screen Mirror, Continuity Camera, Media Remote, Remote Input, and Find My / Lock PC.
 */
package ec0.ui.panels

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.CameraControlsState
import ec0.ui.models.MediaSessionUi
import ec0.ui.models.SettingsState
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors

@Composable
internal fun MirrorTile(
    bridge: UiBridge,
    running: Boolean,
    settings: SettingsState,
    activeDeviceId: String?,
    phoneApps: List<AndroidAppUi>,
    modifier: Modifier = Modifier,
) {
    var showAdbPair by remember { mutableStateOf(false) }
    var adbHostPort by remember { mutableStateOf("") }
    var adbPairCode by remember { mutableStateOf("") }

    val powerMode = settings.powerUserMode
    DashboardTile(
        title = if (powerMode) "Screen Mirror" else "Phone Screen",
        subtitle = if (running) {
            if (powerMode) {
                "Live · ${settings.mirrorMaxFps} fps · ${settings.mirrorBitrateMbps} Mbps" +
                    if (settings.mirrorAudio) " · audio on" else " · muted"
            } else {
                "Live · sound " + if (settings.mirrorAudio) "on" else "muted"
            }
        } else if (powerMode) {
            "Zero-ADB instant mirror + automatic USB/Wireless ADB interactive control"
        } else {
            "View and control your phone screen right from your desktop"
        },
        icon = Icons.Filled.DesktopWindows,
        iconTint = MaterialTheme.colorScheme.onSurface,
        live = running,
        modifier = modifier,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
            if (running) {
                TileButton("Stop mirror", destructive = true) { bridge.stopScreenMirror() }
            } else {
                TileButton("Mirror screen") { bridge.startMirrorFor(deviceId = activeDeviceId ?: "") }
            }
            TileButton(
                if (settings.mirrorAudio) "Sound On" else "Muted",
                subtle = !settings.mirrorAudio,
            ) { bridge.updateSettings { it.copy(mirrorAudio = !it.mirrorAudio) } }
            if (powerMode) {
                TileButton(
                    if (showAdbPair) "Hide ADB pair" else "Pair Wireless ADB",
                    subtle = !showAdbPair,
                ) { showAdbPair = !showAdbPair }
                TileButton(
                    if (settings.mirrorTurnScreenOff) "Screen Off" else "Screen On",
                    subtle = !settings.mirrorTurnScreenOff,
                ) { bridge.updateSettings { it.copy(mirrorTurnScreenOff = !it.mirrorTurnScreenOff) } }
            }
        }
        if (powerMode && showAdbPair) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Phone: Developer Options → Wireless debugging → Pair device with pairing code",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = adbHostPort,
                        onValueChange = { adbHostPort = it },
                        placeholder = { Text("192.168.1.5:37123", style = MaterialTheme.typography.bodySmall) },
                        singleLine = true,
                        shape = Ec0Shapes.chip,
                        modifier = Modifier.weight(1.4f),
                    )
                    OutlinedTextField(
                        value = adbPairCode,
                        onValueChange = { adbPairCode = it.filter { c -> c.isDigit() }.take(6) },
                        placeholder = { Text("6-digit", style = MaterialTheme.typography.bodySmall) },
                        singleLine = true,
                        shape = Ec0Shapes.chip,
                        modifier = Modifier.weight(0.9f),
                    )
                    TileButton(
                        "Pair",
                        enabled = adbHostPort.contains(":") && adbPairCode.length == 6,
                    ) {
                        bridge.pairWirelessAdb(adbHostPort.trim(), adbPairCode.trim())
                        adbPairCode = ""
                        showAdbPair = false
                    }
                }
            }
        }
        if (powerMode) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                Text("FPS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(30, 60).forEach { fps ->
                    TileButton(
                        "$fps",
                        subtle = settings.mirrorMaxFps != fps,
                    ) { bridge.updateSettings { it.copy(mirrorMaxFps = fps) } }
                }
                Spacer(Modifier.width(4.dp))
                Text("Bitrate", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(4, 8, 16).forEach { mbps ->
                    TileButton(
                        "${mbps}M",
                        subtle = settings.mirrorBitrateMbps != mbps,
                    ) { bridge.updateSettings { it.copy(mirrorBitrateMbps = mbps) } }
                }
            }
        }
        val uniqueApps = remember(phoneApps) { deduplicatePhoneApps(phoneApps) }
        if (uniqueApps.isNotEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                Icon(
                    Icons.Filled.Apps,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                uniqueApps.take(12).forEach { app ->
                    TileButton(app.label, subtle = true) {
                        bridge.launchPhoneApp(app.packageName)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CameraTile(
    bridge: UiBridge,
    cameraState: String?,
    controls: CameraControlsState?,
    v4l2Preflight: String?,
    settings: SettingsState,
    activeDeviceId: String?,
    modifier: Modifier = Modifier,
) {
    val isLive = controls?.streaming == true || (cameraState != null && cameraState.startsWith("streaming"))
    val powerMode = settings.powerUserMode
    val hasDriverIssue = v4l2Preflight != null &&
        (v4l2Preflight.startsWith("Run:") || v4l2Preflight.contains("failed", ignoreCase = true))
    DashboardTile(
        title = if (powerMode) "Continuity Camera" else "Phone Webcam",
        subtitle = if (isLive) {
            if (powerMode) {
                "${controls?.resolution ?: settings.cameraResolution} @ ${controls?.fps ?: settings.cameraFps} fps · ${cameraState ?: "live"}"
            } else {
                "Webcam live · ready in Zoom, Meet & Discord"
            }
        } else if (powerMode) {
            cameraState?.takeIf { it != "idle" }
                ?: "1080p desktop webcam & PipeWire virtual mic"
        } else {
            "Use your phone camera & mic for video calls"
        },
        icon = Icons.Filled.CameraAlt,
        iconTint = if (isLive) ec0Colors().success else MaterialTheme.colorScheme.onSurface,
        live = isLive,
        modifier = modifier,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
            if (isLive) {
                TileButton("Stop webcam", destructive = true) { bridge.stopCamera() }
            } else {
                TileButton("Start webcam") {
                    if (activeDeviceId != null) bridge.startCameraFor(activeDeviceId)
                    else bridge.startCamera()
                }
            }
            if (powerMode || hasDriverIssue) {
                TileButton(if (powerMode) "Check v4l2" else "Fix webcam driver", subtle = true) {
                    bridge.setupV4l2Loopback()
                }
            }
        }

        if (powerMode) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                listOf("720p", "1080p").forEach { res ->
                    TileButton(
                        res,
                        subtle = settings.cameraResolution != res,
                    ) { bridge.updateSettings { it.copy(cameraResolution = res) } }
                }
                listOf(30, 60).forEach { fps ->
                    TileButton(
                        "${fps}fps",
                        subtle = settings.cameraFps != fps,
                    ) { bridge.updateSettings { it.copy(cameraFps = fps) } }
                }
                listOf("h264" to "H.264", "mjpeg" to "MJPEG").forEach { (codecKey, label) ->
                    TileButton(
                        label,
                        subtle = !settings.cameraCodec.equals(codecKey, ignoreCase = true),
                    ) { bridge.updateSettings { it.copy(cameraCodec = codecKey) } }
                }
            }
        }

        if (controls != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                FilledTonalIconButton(
                    onClick = bridge::switchCameraLens,
                    enabled = isLive,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(Icons.Filled.Cameraswitch, contentDescription = "Switch lens", modifier = Modifier.size(16.dp))
                }
                FilledTonalIconButton(
                    onClick = { bridge.setCameraFlash(!controls.flashEnabled) },
                    enabled = isLive,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        if (controls.flashEnabled) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                        contentDescription = "Toggle torch",
                        modifier = Modifier.size(16.dp),
                    )
                }
                FilledTonalIconButton(
                    onClick = bridge::toggleVirtualMic,
                    enabled = isLive,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        if (controls.virtualMicActive) Icons.Filled.Mic else Icons.Filled.MicOff,
                        contentDescription = "Toggle virtual mic",
                        tint = if (controls.virtualMicActive && isLive) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                listOf(100 to "1×", 200 to "2×", 300 to "3×").forEach { (zoomVal, label) ->
                    TileButton(
                        label,
                        subtle = controls.zoomX100 != zoomVal,
                        enabled = isLive,
                    ) {
                        bridge.setCameraZoom(zoomVal)
                    }
                }
            }
        }

        if (v4l2Preflight != null) {
            Text(
                v4l2Preflight,
                style = MaterialTheme.typography.labelSmall,
                color = if (v4l2Preflight.startsWith("Run:") || v4l2Preflight.contains("failed", ignoreCase = true)) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun MediaTile(
    bridge: UiBridge,
    session: MediaSessionUi?,
    modifier: Modifier = Modifier,
) {
    DashboardTile(
        title = "Now Playing",
        subtitle = if (session != null) {
            buildString {
                append(session.title)
                if (session.artist.isNotBlank()) append(" — ${session.artist}")
                if (session.playerName.isNotBlank()) append(" · ${session.playerName}")
            }
        } else {
            "Control desktop & phone playback remotely"
        },
        icon = Icons.Filled.MusicNote,
        iconTint = MaterialTheme.colorScheme.onSurface,
        live = session?.playing == true,
        clippedSubtitle = true,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        ) {
            FilledTonalIconButton(
                onClick = { bridge.sendMediaControl("previous") },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous", modifier = Modifier.size(18.dp))
            }
            FilledTonalIconButton(
                onClick = { bridge.sendMediaControl("play_pause") },
                modifier = Modifier.size(38.dp),
            ) {
                Icon(
                    if (session?.playing == true) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = "Play/Pause",
                    modifier = Modifier.size(20.dp),
                )
            }
            FilledTonalIconButton(
                onClick = { bridge.sendMediaControl("next") },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(Icons.Filled.SkipNext, contentDescription = "Next", modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(4.dp))
            FilledTonalIconButton(
                onClick = {
                    val cur = session?.volumePct ?: 70
                    bridge.sendMediaControl("set_volume", (cur - 10).coerceAtLeast(0))
                },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = "Volume down", modifier = Modifier.size(17.dp))
            }
            session?.volumePct?.let { vol ->
                Text(
                    "${vol.coerceIn(0, 100)}%",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalIconButton(
                onClick = {
                    val cur = session?.volumePct ?: 70
                    bridge.sendMediaControl("set_volume", (cur + 10).coerceAtMost(100))
                },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "Volume up", modifier = Modifier.size(17.dp))
            }
        }
    }
}

@Composable
internal fun RemoteInputTile(bridge: UiBridge, modifier: Modifier = Modifier) {
    val remoteInput = bridge.remoteInput
    val available = remoteInput?.available?.collectAsState()?.value == true
    DashboardTile(
        title = "Remote Input",
        subtitle = if (available) {
            "Use this phone as a precision trackpad, keyboard & media remote"
        } else {
            "Zero-latency virtual trackpad & keyboard over encrypted link"
        },
        icon = Icons.Filled.TouchApp,
        iconTint = MaterialTheme.colorScheme.onSurface,
        live = available,
        modifier = if (available) modifier.clickable { remoteInput?.openTouchpad() } else modifier,
    ) {
        if (remoteInput != null) {
            TileButton("Open trackpad", enabled = available) {
                remoteInput.openTouchpad()
            }
        }
    }
}

@Composable
internal fun FindMyTile(
    bridge: UiBridge,
    ringing: Boolean,
    modifier: Modifier = Modifier,
) {
    val isDesktopHost = bridge.canRingPhone
    DashboardTile(
        title = if (isDesktopHost) "Find My Phone" else "Workstation Security",
        subtitle = when {
            isDesktopHost && ringing -> "Ringing paired phone at max alarm volume"
            isDesktopHost -> "Ring your paired phone even in Silent or DND mode"
            else -> "Lock your paired Linux workstation immediately"
        },
        icon = if (isDesktopHost) Icons.Filled.NotificationsActive else Icons.Filled.Lock,
        iconTint = if (ringing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        live = if (isDesktopHost) ringing else null,
        modifier = modifier,
    ) {
        if (isDesktopHost) {
            TileButton(
                label = if (ringing) "Stop ringing" else "Ring phone",
                destructive = ringing,
            ) { bridge.triggerFindMyPhone(!ringing) }
        } else if (bridge.canLockPc) {
            TileButton("Lock PC") { bridge.lockRemoteWorkstation() }
        }
    }
}
