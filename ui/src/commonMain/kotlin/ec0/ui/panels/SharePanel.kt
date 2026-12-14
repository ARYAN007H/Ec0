/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Unified Files hub — Send files, browse Phone Drive (VFS + WebDAV mount),
 * monitor active/recent Transfers, and discover Nearby devices in one place.
 */
package ec0.ui.panels

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.EmptyState

private enum class FilesSubTab { PHONE, TRANSFERS, NEARBY }

@Composable
fun SharePanel(
    bridge: UiBridge,
    pickFile: (onPicked: (Any?) -> Unit) -> Unit,
    compact: Boolean = false,
) {
    val devices by bridge.devices.collectAsState()
    val connectedPeers by bridge.connectedPeers.collectAsState()
    val transfers by bridge.transfers.collectAsState()
    val scanning by bridge.scanning.collectAsState()
    val mountUrl by bridge.webDavMountUrl.collectAsState()
    val symlinkPath by bridge.phoneDriveSymlinkPath.collectAsState()

    val livePaired = remember(connectedPeers) { connectedPeers.filter { it.connected } }
    val primaryPeer = livePaired.firstOrNull()
    val extraNearby = remember(devices, connectedPeers) {
        filterUnpairedNearbyDevices(devices, connectedPeers)
    }
    val activeTransferCount = transfers.count {
        it.state == TransferState.RUNNING || it.state == TransferState.PENDING
    }

    val tabs = remember(compact) {
        if (compact) listOf(FilesSubTab.TRANSFERS, FilesSubTab.NEARBY)
        else listOf(FilesSubTab.PHONE, FilesSubTab.TRANSFERS, FilesSubTab.NEARBY)
    }
    var selectedTab by remember(compact) {
        mutableStateOf(if (compact) FilesSubTab.TRANSFERS else FilesSubTab.PHONE)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = if (compact) 16.dp else 28.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Responsive header: stacks actions below title on narrow tiled windows
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val stackHeader = maxWidth < 460.dp
            val sendTargetDevice = devices.firstOrNull()
            val headerActions: @Composable () -> Unit = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!compact && bridge.hasDesktopIntegration) {
                        val hasSymlinkMount = symlinkPath != null
                        val hasWebDavOnly = mountUrl != null && !hasSymlinkMount
                        FilledTonalButton(
                            onClick = {
                                if (hasSymlinkMount) bridge.openPhoneDriveInFileManager()
                                else bridge.toggleWebDavPhoneMount()
                            },
                            shape = Ec0Shapes.tile,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Icon(
                                if (hasSymlinkMount) Icons.AutoMirrored.Filled.OpenInNew else Icons.Filled.FolderShared,
                                contentDescription = null,
                                tint = if (hasSymlinkMount || hasWebDavOnly) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                when {
                                    hasSymlinkMount -> "Open Drive"
                                    hasWebDavOnly -> "Stop WebDAV"
                                    else -> "Mount Drive"
                                },
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        if (hasSymlinkMount) {
                            TextButton(onClick = bridge::toggleWebDavPhoneMount) {
                                Text("Unmount", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    Button(
                        onClick = {
                            if (primaryPeer != null) {
                                pickFile { ref -> ref?.let { bridge.sendFileToPairedPeer(it, primaryPeer.deviceId) } }
                            } else if (sendTargetDevice != null) {
                                pickFile { ref -> ref?.let { bridge.sendFile(it, sendTargetDevice) } }
                            }
                        },
                        enabled = primaryPeer != null || sendTargetDevice != null,
                        shape = Ec0Shapes.tile,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Send", maxLines = 1, softWrap = false)
                    }
                }
            }
            if (stackHeader) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Files",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    headerActions()
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Files",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    headerActions()
                }
            }
        }

        // Clean segmented navigation inside Files
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            tabs.forEachIndexed { idx, tab ->
                val label = when (tab) {
                    FilesSubTab.PHONE -> "Phone Drive"
                    FilesSubTab.TRANSFERS -> if (activeTransferCount > 0) "Transfers ($activeTransferCount)" else "Transfers"
                    FilesSubTab.NEARBY -> if (extraNearby.isNotEmpty()) "Nearby (${extraNearby.size})" else "Nearby"
                }
                SegmentedButton(
                    selected = selectedTab == tab,
                    onClick = { selectedTab = tab },
                    shape = SegmentedButtonDefaults.itemShape(idx, tabs.size),
                ) {
                    Text(label, maxLines = 1, softWrap = false)
                }
            }
        }

        // Active sub-tab content
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedTab) {
                FilesSubTab.PHONE -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        VfsPanel(bridge, pickFile = pickFile)
                        Spacer(Modifier.height(12.dp))
                    }
                }

                FilesSubTab.TRANSFERS -> {
                    TransfersPanel(bridge)
                }

                FilesSubTab.NEARBY -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (extraNearby.isEmpty()) "Nearby Wi-Fi devices" else "${extraNearby.size} nearby",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            FilledTonalIconButton(onClick = bridge::startScan, enabled = !scanning) {
                                Icon(Icons.Filled.Refresh, contentDescription = "Scan", modifier = Modifier.size(18.dp))
                            }
                        }
                        if (extraNearby.isEmpty()) {
                            EmptyState(
                                icon = Icons.Filled.Share,
                                title = if (livePaired.isNotEmpty()) "All paired devices connected" else "No nearby devices",
                                hint = "Devices running ec0 on the same Wi-Fi appear automatically.",
                            )
                        } else {
                            extraNearby.forEach { device ->
                                DeviceCard(device) {
                                    pickFile { ref -> ref?.let { bridge.sendFile(it, device) } }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}
