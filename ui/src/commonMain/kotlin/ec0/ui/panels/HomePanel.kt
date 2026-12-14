/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Home Control Center — calm, zero-bloat Apple-style Continuity hub.
 * Every core feature (Screen Mirror, Extend Display / Sidecar, Universal Control,
 * Phone Webcam, Clipboard, Send Files) is 1 click away with zero duplicate cards
 * and zero walls of text.
 */
package ec0.ui.panels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.ClipboardShelfItemUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.MediaSessionUi
import ec0.ui.models.NotificationItem
import ec0.ui.models.SessionSecurityUi
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.SectionHeader
import ec0.ui.widgets.TransferStrip

/** Deduplicates advertised phone apps by packageName and display label (prevents duplicate "Photos | Photos" pills). */
fun deduplicatePhoneApps(apps: List<AndroidAppUi>): List<AndroidAppUi> {
    val seenPackages = HashSet<String>()
    val seenLabels = HashSet<String>()
    val result = ArrayList<AndroidAppUi>(apps.size)
    for (app in apps) {
        val pkgKey = app.packageName.trim().lowercase()
        val labelKey = app.label.trim().lowercase()
        if (pkgKey.isEmpty() || labelKey.isEmpty()) continue
        if (seenPackages.add(pkgKey) && seenLabels.add(labelKey)) {
            result.add(app)
        }
    }
    return result
}

/** Excludes already-connected paired peers from the "Nearby devices" grid to eliminate duplicate cards on Home. */
fun filterUnpairedNearbyDevices(
    devices: List<UiDevice>,
    connectedPeers: List<ConnectedPeerSummary>,
): List<UiDevice> {
    val livePeers = connectedPeers.filter { it.connected }
    if (livePeers.isEmpty()) return devices
    return devices.filter { d ->
        livePeers.none { p ->
            p.deviceId.equals(d.id, ignoreCase = true) ||
                (p.alias.isNotBlank() && p.alias.equals(d.alias, ignoreCase = true))
        }
    }
}

@Composable
fun HomePanel(
    bridge: UiBridge,
    pickFile: (onPicked: (Any?) -> Unit) -> Unit,
    compact: Boolean = false,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val devices by bridge.devices.collectAsState()
        val transfers by bridge.transfers.collectAsState()
        val scanning by bridge.scanning.collectAsState()
        val settings by bridge.settings.collectAsState()
        val incoming by bridge.incomingRequest.collectAsState()
        val peerLink by bridge.peerLink.collectAsState()
        val connectedPeers by bridge.connectedPeers.collectAsState()
        val mirrorRunning by bridge.mirrorRunning.collectAsState()
        val sidecarActive by bridge.sidecarActive.collectAsState()
        val cameraState by bridge.cameraStateText.collectAsState()
        val cameraControls by bridge.cameraControls.collectAsState()
        val clipSummary by bridge.clipboardSummary.collectAsState()
        val clipboardShelf by bridge.clipboardShelf.collectAsState()
        val autoSync by bridge.autoSyncClipboard.collectAsState()
        val notifications by bridge.relayedNotifications.collectAsState()
        val mediaSession by bridge.mediaSession.collectAsState()
        val remoteHandoffUrl by bridge.remoteHandoffUrl.collectAsState()
        val ec0PairingQr by bridge.pairingQr.collectAsState()
        val bridgeSelectedPeerId by bridge.selectedPeerDeviceId.collectAsState()
        val focusMode by bridge.focusMode.collectAsState()
        val sessionSecurity by bridge.sessionSecurity.collectAsState()
        val remoteInputAvailable = bridge.remoteInput?.available?.collectAsState()?.value == true
        var showPairDeviceQr by remember { mutableStateOf(false) }

        val rootMaxWidth = maxWidth
        val cols = when {
            compact -> 1
            rootMaxWidth.value >= 920f -> 3
            rootMaxWidth.value >= 560f -> 2
            else -> 1
        }

        val peerIds = connectedPeers.map { it.deviceId }.distinct()
        val activeId = bridgeSelectedPeerId?.let { sel ->
            peerIds.firstOrNull { it.equals(sel, ignoreCase = true) }
        } ?: peerIds.firstOrNull()
        val activePeer = connectedPeers.firstOrNull { it.deviceId.equals(activeId, ignoreCase = true) }
            ?: connectedPeers.firstOrNull()
        val isPeerOnline = activePeer?.connected == true
        val cameraLive = cameraControls?.streaming == true || cameraState?.startsWith("streaming") == true
        val activeTransfers = transfers.filter { it.state == TransferState.RUNNING || it.state == TransferState.PENDING }
        val extraNearby = remember(devices, connectedPeers) {
            filterUnpairedNearbyDevices(devices, connectedPeers)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (compact) 16.dp else 28.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Incoming transfer confirmation (highest priority when active)
            incoming?.let { request ->
                IncomingRequestCard(
                    request = request,
                    onAccept = { bridge.acceptIncoming(trust = false) },
                    onAcceptTrust = { bridge.acceptIncoming(trust = true) },
                    onDecline = { bridge.declineIncoming() },
                )
            }

            // Minimal header: connected peer or local device name + single-line status + 2 clean icon/text buttons
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = activePeer?.alias ?: settings.alias,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(
                                    if (isPeerOnline || peerLink?.connected == true) ec0Colors().success
                                    else MaterialTheme.colorScheme.outline,
                                    CircleShape,
                                ),
                        )
                        val statusLine = buildString {
                            if (activePeer != null) {
                                append(if (activePeer.connected) activePeer.transport.ifBlank { "Connected" } else "Offline")
                                activePeer.batteryPct?.let { pct ->
                                    append(" · $pct%")
                                    if (activePeer.isCharging) append(" charging")
                                }
                            } else {
                                append(if (peerLink?.connected == true) peerLink!!.transport else "Ready to pair")
                            }
                        }
                        Text(
                            statusLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!compact && ec0PairingQr != null) {
                        FilledTonalButton(
                            onClick = {
                                if (!showPairDeviceQr) bridge.refreshPairingQr()
                                showPairDeviceQr = !showPairDeviceQr
                            },
                            shape = Ec0Shapes.tile,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Icon(Icons.Filled.QrCode2, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (showPairDeviceQr) "Hide QR" else "Pair", maxLines = 1, softWrap = false)
                        }
                    }
                    FilledTonalIconButton(
                        onClick = bridge::startScan,
                        enabled = !scanning,
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Scan devices", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            // Optional inline QR drawer when user taps Pair
            AnimatedVisibility(visible = showPairDeviceQr && ec0PairingQr != null) {
                ec0PairingQr?.let { qr ->
                    InlinePairingQrCard(
                        qr = qr,
                        onRefresh = bridge::refreshPairingQr,
                        onDismiss = { showPairDeviceQr = false },
                    )
                }
            }

            // Multi-device switcher (only when 2+ paired devices exist)
            if (peerIds.size > 1) {
                MultiDeviceSwitcherRow(
                    tilePeers = peerIds,
                    connectedPeers = connectedPeers,
                    devices = devices,
                    activeId = activeId,
                    onSelectPeer = bridge::selectActivePeer,
                )
            }

            // Active URL handoff banner (only when received)
            remoteHandoffUrl?.takeIf { it.isNotBlank() }?.let { url ->
                HandoffBanner(
                    url = url,
                    onOpen = bridge::openRemoteHandoff,
                    onDismiss = bridge::dismissRemoteHandoff,
                )
            }

            // ---- Core Control Center Grid (6 crisp, 1-click tiles — zero duplicates, zero text walls) ----
            val controlTiles = buildList<@Composable (Modifier) -> Unit> {
                // 1. Screen Mirror (Desktop) or Remote Trackpad (Android)
                if (!compact) {
                    add { mod ->
                        ControlTile(
                            title = "Screen Mirror",
                            status = if (mirrorRunning) "Live" else "Off",
                            icon = Icons.Filled.ScreenShare,
                            active = mirrorRunning,
                            modifier = mod,
                        ) {
                            PrimaryTileAction(
                                label = if (mirrorRunning) "Stop" else "Mirror",
                                active = mirrorRunning,
                                enabled = isPeerOnline || mirrorRunning,
                            ) {
                                if (mirrorRunning) bridge.stopScreenMirror()
                                else activeId?.let(bridge::startMirrorFor) ?: bridge.startScreenMirror()
                            }
                        }
                    }

                    // 2. Extend Display (Sidecar)
                    add { mod ->
                        ControlTile(
                            title = "Extend Display",
                            status = if (sidecarActive) "Sidecar active" else "Use phone as screen",
                            icon = Icons.Filled.DesktopWindows,
                            active = sidecarActive,
                            modifier = mod,
                        ) {
                            PrimaryTileAction(
                                label = if (sidecarActive) "Stop" else "Extend",
                                active = sidecarActive,
                                enabled = isPeerOnline || sidecarActive,
                            ) {
                                bridge.toggleSidecarDisplay()
                            }
                        }
                    }

                    // 3. Universal Control (inline Off / Left / Right right on Home!)
                    add { mod ->
                        val edge = settings.universalControlEdge.lowercase()
                        val edgeActive = edge != "off"
                        ControlTile(
                            title = "Universal Control",
                            status = when (edge) {
                                "left" -> "Phone on left"
                                "right" -> "Phone on right"
                                "top" -> "Phone above"
                                "bottom" -> "Phone below"
                                else -> "Off"
                            },
                            icon = Icons.Filled.Mouse,
                            active = edgeActive,
                            modifier = mod,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                listOf("off" to "Off", "left" to "Left", "right" to "Right").forEach { (id, label) ->
                                    val selected = edge == id
                                    Surface(
                                        onClick = { bridge.setUniversalControlEdge(id) },
                                        shape = Ec0Shapes.chip,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.padding(vertical = 7.dp),
                                        ) {
                                            Text(
                                                label,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Android compact: Remote Trackpad tile
                    add { mod ->
                        ControlTile(
                            title = "Remote Trackpad",
                            status = if (remoteInputAvailable) "Ready" else "Connect to PC",
                            icon = Icons.Filled.TouchApp,
                            active = remoteInputAvailable,
                            modifier = mod,
                        ) {
                            PrimaryTileAction(
                                label = "Open",
                                active = false,
                                enabled = remoteInputAvailable,
                            ) {
                                bridge.remoteInput?.openTouchpad()
                            }
                        }
                    }
                }

                // 4. Phone Webcam (Continuity Camera)
                add { mod ->
                    ControlTile(
                        title = "Phone Webcam",
                        status = if (cameraLive) {
                            "${cameraControls?.resolution ?: settings.cameraResolution} · ${cameraControls?.fps ?: settings.cameraFps}fps"
                        } else {
                            "Off"
                        },
                        icon = Icons.Filled.Videocam,
                        active = cameraLive,
                        modifier = mod,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            PrimaryTileAction(
                                label = if (cameraLive) "Stop" else "Start",
                                active = cameraLive,
                                enabled = isPeerOnline || cameraLive,
                                modifier = Modifier.weight(1f),
                            ) {
                                if (cameraLive) bridge.stopCamera()
                                else activeId?.let(bridge::startCameraFor) ?: bridge.startCamera()
                            }
                            if (cameraLive) {
                                IconButton(
                                    onClick = bridge::switchCameraLens,
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(Icons.Filled.Cameraswitch, contentDescription = "Switch lens", modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    onClick = { bridge.setCameraFlash(!(cameraControls?.flashEnabled ?: false)) },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        if (cameraControls?.flashEnabled == true) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                                        contentDescription = "Flash",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                if (!compact) {
                                    IconButton(
                                        onClick = bridge::toggleVirtualMic,
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            if (cameraControls?.virtualMicActive == true) Icons.Filled.Mic else Icons.Filled.MicOff,
                                            contentDescription = "Mic",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 5. Universal Clipboard
                add { mod ->
                    val latestText = clipboardShelf.firstOrNull()?.preview?.takeIf { it.isNotBlank() }
                        ?: clipSummary.takeIf { it.isNotBlank() && !it.startsWith("No clipboard") }
                        ?: if (autoSync) "Auto-sync on" else "Paused"
                    ControlTile(
                        title = "Clipboard",
                        status = latestText,
                        icon = Icons.Filled.ContentPaste,
                        active = autoSync,
                        modifier = mod,
                        trailing = {
                            Switch(
                                checked = autoSync,
                                onCheckedChange = bridge::setAutoSyncClipboard,
                            )
                        },
                    ) {
                        PrimaryTileAction(
                            label = "Sync now",
                            active = false,
                            subtle = true,
                            enabled = isPeerOnline || compact,
                        ) {
                            bridge.pushClipboardNow()
                        }
                    }
                }

                // 6. Send Files
                add { mod ->
                    val activeTx = activeTransfers.firstOrNull()
                    ControlTile(
                        title = "Send Files",
                        status = when {
                            activeTx != null -> "${activeTx.fileName} (${activeTx.progressPct}%)"
                            !compact -> "Drop files or pick"
                            else -> "Photos, videos & files"
                        },
                        icon = Icons.AutoMirrored.Filled.Send,
                        active = activeTx != null,
                        modifier = mod,
                    ) {
                        val fallbackDevice = devices.firstOrNull()
                        PrimaryTileAction(
                            label = "Choose files",
                            active = false,
                            enabled = isPeerOnline || fallbackDevice != null,
                        ) {
                            if (activePeer != null && activePeer.connected) {
                                pickFile { ref -> ref?.let { bridge.sendFileToPairedPeer(it, activePeer.deviceId) } }
                            } else if (fallbackDevice != null) {
                                pickFile { ref -> ref?.let { bridge.sendFile(it, fallbackDevice) } }
                            }
                        }
                    }
                }
            }

            controlTiles.chunked(cols).forEach { rowTiles ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    rowTiles.forEach { renderTile -> renderTile(Modifier.weight(1f)) }
                    repeat(cols - rowTiles.size) { Spacer(Modifier.weight(1f)) }
                }
            }

            // Active transfers strip (only when transfers exist)
            if (activeTransfers.isNotEmpty()) {
                TransferStrip(activeTransfers.takeLast(3).asReversed())
            }

            // Desktop Quick Continuity & Recent Activity row (fills wide-window canvas with calm utility)
            if (!compact) {
                val twoCol = rootMaxWidth.value >= 720f
                if (twoCol) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        QuickContinuityActionsCard(
                            focusMode = focusMode,
                            isPeerOnline = isPeerOnline,
                            onSetFocus = bridge::setFocusMode,
                            onCapture = bridge::requestPhoneCapture,
                            onRingPhone = { bridge.triggerFindMyPhone(true) },
                            modifier = Modifier.weight(1f),
                        )
                        RecentClipboardAndLinkCard(
                            clipboardShelf = clipboardShelf.take(3),
                            sessionSecurity = sessionSecurity,
                            isPeerOnline = isPeerOnline,
                            onCopyEntry = bridge::copyClipboardShelfEntry,
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else {
                    QuickContinuityActionsCard(
                        focusMode = focusMode,
                        isPeerOnline = isPeerOnline,
                        onSetFocus = bridge::setFocusMode,
                        onCapture = bridge::requestPhoneCapture,
                        onRingPhone = { bridge.triggerFindMyPhone(true) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    RecentClipboardAndLinkCard(
                        clipboardShelf = clipboardShelf.take(3),
                        sessionSecurity = sessionSecurity,
                        isPeerOnline = isPeerOnline,
                        onCopyEntry = bridge::copyClipboardShelfEntry,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Compact Now Playing strip (only when media is active)
            mediaSession?.let { media ->
                CompactMediaBar(media = media, onControl = bridge::sendMediaControl)
            }

            // Compact Notifications card (only when notifications exist)
            if (notifications.isNotEmpty()) {
                CompactNotificationsCard(notifications = notifications.take(3), bridge = bridge)
            }

            // Nearby unpaired devices (only when found OR when no paired device is online)
            if (extraNearby.isNotEmpty() || !isPeerOnline) {
                SectionHeader("Nearby", badge = extraNearby.size.takeIf { it > 0 }?.toString())
                if (extraNearby.isEmpty()) {
                    EmptyNearby(scanning)
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 240.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.height(gridHeight(extraNearby.size, compact)),
                    ) {
                        items(extraNearby, key = { it.id }) { device ->
                            DeviceCard(device) {
                                pickFile { ref -> ref?.let { bridge.sendFile(it, device) } }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ControlTile(
    title: String,
    status: String,
    icon: ImageVector,
    active: Boolean,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    action: @Composable () -> Unit,
) {
    val accent = if (active) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (active) ec0Colors().success.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .background(
                            if (active) ec0Colors().success.copy(alpha = 0.14f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                            Ec0Shapes.tile,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        status,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (active) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                trailing?.invoke()
            }
            action()
        }
    }
}

@Composable
private fun PrimaryTileAction(
    label: String,
    active: Boolean,
    subtle: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = Ec0Shapes.tile,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = when {
                active -> MaterialTheme.colorScheme.errorContainer
                subtle -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.primary
            },
            contentColor = when {
                active -> MaterialTheme.colorScheme.onErrorContainer
                subtle -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onPrimary
            },
        ),
        modifier = modifier,
    ) {
        Text(label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun CompactMediaBar(
    media: MediaSessionUi,
    onControl: (String, Int?) -> Unit,
) {
    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    media.title.ifBlank { media.playerName },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (media.artist.isNotBlank()) {
                    Text(
                        media.artist,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = { onControl("previous", null) }) {
                Icon(Icons.Filled.SkipPrevious, contentDescription = "Previous", modifier = Modifier.size(20.dp))
            }
            FilledTonalIconButton(onClick = { onControl(if (media.playing) "pause" else "play", null) }) {
                Icon(
                    if (media.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (media.playing) "Pause" else "Play",
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(onClick = { onControl("next", null) }) {
                Icon(Icons.Filled.SkipNext, contentDescription = "Next", modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun CompactNotificationsCard(
    notifications: List<NotificationItem>,
    bridge: UiBridge,
) {
    var replyTargetId by remember { mutableStateOf<String?>(null) }
    var replyDraft by remember { mutableStateOf("") }

    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Filled.Notifications,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    "Notifications",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            notifications.forEachIndexed { idx, notif ->
                if (idx > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${notif.appName} · ${notif.title}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (notif.body.isNotBlank()) {
                                Text(
                                    notif.body,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        notif.otpCode?.let { code ->
                            FilledTonalButton(
                                onClick = { bridge.copyOtpCode(code) },
                                shape = Ec0Shapes.chip,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        if (notif.canReply) {
                            TextButton(
                                onClick = {
                                    replyTargetId = if (replyTargetId == notif.id) null else notif.id
                                    replyDraft = ""
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text("Reply", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        IconButton(
                            onClick = { bridge.dismissNotification(notif.id) },
                            modifier = Modifier.size(26.dp),
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Dismiss", modifier = Modifier.size(15.dp))
                        }
                    }
                    if (replyTargetId == notif.id) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            OutlinedTextField(
                                value = replyDraft,
                                onValueChange = { replyDraft = it },
                                placeholder = { Text("Reply…", style = MaterialTheme.typography.bodySmall) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            FilledTonalButton(
                                onClick = {
                                    val msg = replyDraft.trim()
                                    if (msg.isNotEmpty()) {
                                        bridge.sendNotificationReply(notif.id, msg)
                                        replyDraft = ""
                                        replyTargetId = null
                                    }
                                },
                                shape = Ec0Shapes.tile,
                            ) { Text("Send") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickContinuityActionsCard(
    focusMode: String,
    isPeerOnline: Boolean,
    onSetFocus: (String) -> Unit,
    onCapture: (String) -> Unit,
    onRingPhone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Filled.DoNotDisturbOn,
                    contentDescription = null,
                    tint = if (focusMode != "off") ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    "Focus & Quick Capture",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    focusMode.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (focusMode != "off") ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                listOf("off" to "Off", "work" to "Work", "meeting" to "Meeting", "dnd" to "DND").forEach { (id, label) ->
                    val selected = focusMode.equals(id, ignoreCase = true)
                    Surface(
                        onClick = { onSetFocus(id) },
                        shape = Ec0Shapes.chip,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(vertical = 7.dp),
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilledTonalButton(
                    onClick = { onCapture("photo") },
                    enabled = isPeerOnline,
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.CameraAlt, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Photo", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = { onCapture("document_scan") },
                    enabled = isPeerOnline,
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.DocumentScanner, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Scan", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = { onCapture("sketch") },
                    enabled = isPeerOnline,
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.Draw, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Sketch", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = onRingPhone,
                    enabled = isPeerOnline,
                    shape = Ec0Shapes.tile,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.NotificationsActive, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Ring", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun RecentClipboardAndLinkCard(
    clipboardShelf: List<ClipboardShelfItemUi>,
    sessionSecurity: SessionSecurityUi,
    isPeerOnline: Boolean,
    onCopyEntry: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = Ec0Shapes.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Filled.Shield,
                    contentDescription = null,
                    tint = if (isPeerOnline && sessionSecurity.postQuantumActive) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    "Clipboard Shelf & Link",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    when {
                        isPeerOnline && sessionSecurity.postQuantumActive -> "ML-KEM-768 · #${sessionSecurity.rekeyEpoch}"
                        isPeerOnline -> "Encrypted · #${sessionSecurity.rekeyEpoch}"
                        else -> "Standby"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (isPeerOnline) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (clipboardShelf.isEmpty()) {
                Text(
                    "Copy text, links, OTP codes, or screenshots on either device to sync them here instantly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                clipboardShelf.forEachIndexed { idx, item ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(Ec0Shapes.chip)
                            .clickable { onCopyEntry(item.id) }
                            .padding(vertical = 3.dp),
                    ) {
                        Surface(
                            shape = Ec0Shapes.chip,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                item.smartKind,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            if (item.sensitive) "Sensitive item (click to copy)" else item.preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = "Copy",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}
