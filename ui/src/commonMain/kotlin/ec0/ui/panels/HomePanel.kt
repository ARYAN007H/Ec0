/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Home dashboard — Blueprint / Daylight architectural surface with
 * connected device hero, calm Everyday / All tools capability filter,
 * URL handoff banner, and nearby LAN peers.
 */
package ec0.ui.panels

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.SectionHeader
import ec0.ui.widgets.TransferStrip

private val EVERYDAY_TILE_IDS = setOf("file", "clip", "mirror", "notif")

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
        val cameraState by bridge.cameraStateText.collectAsState()
        val cameraControls by bridge.cameraControls.collectAsState()
        val v4l2Preflight by bridge.v4l2PreflightText.collectAsState()
        val clipSummary by bridge.clipboardSummary.collectAsState()
        val clipboardShelf by bridge.clipboardShelf.collectAsState()
        val autoSync by bridge.autoSyncClipboard.collectAsState()
        val notifications by bridge.relayedNotifications.collectAsState()
        val mediaSession by bridge.mediaSession.collectAsState()
        val findMyRinging by bridge.findMyRinging.collectAsState()
        val remoteHandoffUrl by bridge.remoteHandoffUrl.collectAsState()
        val tiles by bridge.tiles.collectAsState()
        val phoneApps by bridge.phoneApps.collectAsState()
        val ec0PairingQr by bridge.pairingQr.collectAsState()
        val bridgeSelectedPeerId by bridge.selectedPeerDeviceId.collectAsState()
        var showPairDeviceQr by remember { mutableStateOf(false) }
        var showAllTools by remember(settings.powerUserMode) { mutableStateOf(settings.powerUserMode) }

        val tileColumns = computeAdaptiveTileColumns(compact = compact, widthDp = maxWidth.value)

        val tilePeers = (connectedPeers.map { it.deviceId } + tiles.map { it.deviceId }).distinct()
        val activeId = bridgeSelectedPeerId?.let { sel ->
            tilePeers.firstOrNull { it.equals(sel, ignoreCase = true) }
        } ?: tilePeers.firstOrNull()
        val activePeerSummary = connectedPeers.firstOrNull { it.deviceId.equals(activeId, ignoreCase = true) }
            ?: connectedPeers.firstOrNull()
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
            incoming?.let { request ->
                IncomingRequestCard(
                    request = request,
                    onAccept = { bridge.acceptIncoming(trust = false) },
                    onAcceptTrust = { bridge.acceptIncoming(trust = true) },
                    onDecline = { bridge.declineIncoming() },
                )
            }

            if (compact && cameraState?.startsWith("streaming") == true) {
                Card(
                    shape = Ec0Shapes.card,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, ec0Colors().success.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(ec0Colors().success, CircleShape),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Phone Webcam Active",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                cameraState ?: "Streaming to paired Linux PC",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TileButton("Stop", destructive = true) { bridge.stopCamera() }
                    }
                }
            }

            // Studio header: device name, unboxed link line, and compact actions.
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        settings.alias,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    peerLink?.let { link ->
                        Spacer(Modifier.height(4.dp))
                        PeerLinkChip(link)
                    }
                }
                Spacer(Modifier.width(8.dp))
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
                            shape = Ec0Shapes.pill,
                        ) {
                            Icon(Icons.Filled.QrCode2, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (showPairDeviceQr) "Hide QR" else "Pair device", maxLines = 1, softWrap = false)
                        }
                    }
                    FilledTonalButton(
                        onClick = bridge::startScan,
                        enabled = !scanning,
                        shape = Ec0Shapes.pill,
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(if (scanning) "Scanning" else "Scan", maxLines = 1, softWrap = false)
                    }
                }
            }

            AnimatedVisibility(visible = showPairDeviceQr && ec0PairingQr != null) {
                ec0PairingQr?.let { qr ->
                    InlinePairingQrCard(
                        qr = qr,
                        onRefresh = bridge::refreshPairingQr,
                        onDismiss = { showPairDeviceQr = false },
                    )
                }
            }

            if (tilePeers.size > 1) {
                MultiDeviceSwitcherRow(
                    tilePeers = tilePeers,
                    connectedPeers = connectedPeers,
                    devices = devices,
                    activeId = activeId,
                    onSelectPeer = bridge::selectActivePeer,
                )
            }

            activePeerSummary?.let { peer ->
                ConnectedPeerHeroCard(
                    peer = peer,
                    bridge = bridge,
                    mirrorRunning = mirrorRunning,
                    cameraStreaming = cameraControls?.streaming == true,
                    findMyRinging = findMyRinging,
                    compact = compact,
                    onSendFile = {
                        pickFile { ref -> ref?.let { bridge.sendFileToPairedPeer(it, peer.deviceId) } }
                    },
                )
            }

            remoteHandoffUrl?.takeIf { it.isNotBlank() }?.let { url ->
                HandoffBanner(url = url, onOpen = bridge::openRemoteHandoff)
            }

            val activeTiles = tiles.filter { it.deviceId == activeId }
            val latestClip = clipboardShelf.firstOrNull()
            val tileFactories: Map<String, @Composable (Modifier) -> Unit> = mapOf(
                "mirror" to { m -> MirrorTile(bridge, mirrorRunning, settings, activeId, phoneApps, m) },
                "cam" to { m -> CameraTile(bridge, cameraState, cameraControls, v4l2Preflight, settings, activeId, m) },
                "file" to { m -> FilesTile(transfers, devices, activeId, bridge, pickFile, m) },
                "clip" to { m -> ClipboardTile(bridge, clipSummary, latestClip, autoSync, compact, m) },
                "notif" to { m -> NotificationsTile(bridge, notifications, m) },
                "input" to { m -> RemoteInputTile(bridge, m) },
                "media" to { m -> MediaTile(bridge, mediaSession, m) },
                "find_my" to { m -> FindMyTile(bridge, findMyRinging, m) },
            )

            val allTileIds = activeTiles.map { it.capabilityId }.toMutableList()
            if (mediaSession != null && "media" !in allTileIds) {
                allTileIds.add("media")
            }

            val hasSecondaryTools = allTileIds.any { it !in EVERYDAY_TILE_IDS }
            val visibleTileIds = if (showAllTools || !hasSecondaryTools) {
                allTileIds
            } else {
                val essentials = allTileIds.filter { id ->
                    id in EVERYDAY_TILE_IDS ||
                        (id == "cam" && (cameraControls?.streaming == true || cameraState?.startsWith("streaming") == true)) ||
                        (id == "media" && mediaSession?.playing == true) ||
                        (id == "find_my" && findMyRinging)
                }
                essentials.ifEmpty { allTileIds }
            }

            if (allTileIds.isNotEmpty() && hasSecondaryTools) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Workspace",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    val scopeOptions = listOf("Everyday" to false, "All tools (${allTileIds.size})" to true)
                    SingleChoiceSegmentedButtonRow {
                        scopeOptions.forEachIndexed { index, (label, all) ->
                            SegmentedButton(
                                selected = showAllTools == all,
                                onClick = { showAllTools = all },
                                shape = SegmentedButtonDefaults.itemShape(index, scopeOptions.size),
                            ) {
                                Text(label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            visibleTileIds.chunked(tileColumns).forEach { rowIds ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    rowIds.forEach { capId ->
                        tileFactories[capId]?.invoke(Modifier.weight(1f))
                            ?: Spacer(Modifier.weight(1f))
                    }
                    repeat(tileColumns - rowIds.size) { Spacer(Modifier.weight(1f)) }
                }
            }

            if (transfers.isNotEmpty()) {
                SectionHeader("Recent transfers", badge = transfers.size.toString())
                TransferStrip(transfers.takeLast(3).asReversed())
            }

            val hasLivePairedPeer = activePeerSummary?.connected == true
            if (extraNearby.isNotEmpty() || !hasLivePairedPeer) {
                SectionHeader("Nearby devices", badge = extraNearby.size.toString())
                if (extraNearby.isEmpty()) {
                    EmptyNearby(scanning)
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 250.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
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
