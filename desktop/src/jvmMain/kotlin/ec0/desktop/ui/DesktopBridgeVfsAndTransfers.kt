/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Transfer queue mapping, peer summaries, setup checks, host resolution,
 * and VFS / WebDAV data source helpers extracted from DesktopBridge.
 */
package ec0.desktop.ui

import ec0.core.engine.EngineConnectionState
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.VfsEntryDto
import ec0.core.engine.protocol.VfsProtocol
import ec0.core.engine.services.VfsMountDataSource
import ec0.core.engine.transport.Ec0Session
import ec0.desktop.continuity.ContinuityHubController
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.SetupCheckItem
import ec0.ui.models.TransferDirection
import ec0.ui.models.TransferItem
import ec0.ui.models.TransferState
import ec0.ui.models.UiDevice
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal fun DesktopBridge.buildTransferQueueFlow(): StateFlow<List<TransferItem>> {
    val h = hubRef ?: return appStateRef.transfers
    return combine(appStateRef.transfers, h.transfers, h.pinnedPeers) { lanItems, engineMap, pinned ->
        val defaultPeerAlias = pinned.firstOrNull()?.alias ?: "Paired device"
        val engineItems = engineMap.values.map { snap ->
            val pct = if (snap.totalBytes > 0L) {
                ((snap.transferredBytes * 100L) / snap.totalBytes).toInt().coerceIn(0, 100)
            } else if (snap.state == FileTransferState.COMPLETED) {
                100
            } else {
                0
            }
            val speedSample = if (snap.state == FileTransferState.TRANSFERRING) {
                h.formatTransferThroughput(snap)
            } else {
                null
            }
            TransferItem(
                id = "ec0:${snap.transferId}",
                fileName = snap.displayName.ifBlank {
                    if (snap.totalFiles > 1) "${snap.totalFiles} files" else snap.transferId.take(8)
                },
                direction = if (snap.isOutgoing) TransferDirection.OUTGOING else TransferDirection.INCOMING,
                peerAlias = defaultPeerAlias,
                sizeBytes = snap.totalBytes,
                progressPct = pct,
                state = when (snap.state) {
                    FileTransferState.OFFERED -> TransferState.PENDING
                    FileTransferState.TRANSFERRING -> TransferState.RUNNING
                    FileTransferState.COMPLETED -> TransferState.DONE
                    FileTransferState.CANCELLED -> TransferState.CANCELLED
                    FileTransferState.FAILED -> TransferState.FAILED
                },
                error = snap.failureReason,
                speedText = speedSample?.formattedSpeed,
                etaText = speedSample?.formattedEta,
                encrypted = true,
                localPath = snap.savedLocalPath,
            )
        }
        lanItems + engineItems
    }.stateIn(bridgeScope, SharingStarted.Eagerly, appStateRef.transfers.value)
}

internal fun DesktopBridge.buildConnectedPeersFlow(): StateFlow<List<ConnectedPeerSummary>> {
    val h = hubRef ?: return MutableStateFlow(emptyList())
    return combine(
        h.pinnedPeers,
        h.node.connectionStates,
        h.peerPresence,
        h.usbTunnelStatus,
    ) { pinned, states, presence, tunnel ->
        pinned.map { peer ->
            val id = peer.deviceId.lowercase()
            val connected = states[id] == EngineConnectionState.CONNECTED || tunnel != null
            val beacon = presence[id] ?: presence[peer.deviceId]
            val fp = ec0.core.kdeconnect.Sha256.digest(peer.publicKeyRaw)
                .joinToString("") { "%02x".format(it) }.take(16)
            val storageLabel = beacon?.takeIf { it.storageTotalMb > 0 }?.let { b ->
                val freeGb = b.storageFreeMb / 1024.0
                val totalGb = b.storageTotalMb / 1024.0
                "%.1f/%.0f GB free".format(freeGb, totalGb)
            }
            val tempCelsius = beacon?.takeIf { it.batteryTempDeciC > 0 }?.let { b ->
                "%.1f°C".format(b.batteryTempDeciC / 10.0)
            }
            val wifiSignal = beacon?.wifiSignalPct?.takeIf { it in 0..100 }
            val liveSession = h.node.activeSessionFor(peer.deviceId)
            val pqActive = liveSession?.isPostQuantum == true
            ConnectedPeerSummary(
                deviceId = peer.deviceId,
                alias = peer.alias,
                transport = when {
                    tunnel != null && pqActive -> "USB-C PQ-Encrypted"
                    tunnel != null -> "USB-C Direct"
                    connected && pqActive -> "Wi-Fi PQ-Encrypted"
                    connected -> "Wi-Fi Encrypted"
                    else -> "Offline"
                },
                connected = connected,
                batteryPct = beacon?.batteryPct?.takeIf { it in 0..100 },
                isCharging = beacon?.isCharging == true,
                screenOn = beacon?.screenOn ?: true,
                fingerprintPrefix = fp,
                usbActive = tunnel != null,
                storageLabel = storageLabel,
                tempCelsius = tempCelsius,
                wifiSignalPct = wifiSignal,
                postQuantumActive = pqActive,
                cipherSuite = liveSession?.cipherSuiteLabel ?: "",
            )
        }.sortedByDescending { it.connected }
    }.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList())
}

internal fun DesktopBridge.buildDesktopSetupChecksFlow(): StateFlow<List<SetupCheckItem>> {
    val h = hubRef ?: return MutableStateFlow(emptyList())
    return combine(
        h.linuxCapabilities,
        h.pinnedPeers,
        appStateRef.settings,
        h.desktopIntegrationRefreshTick,
    ) { caps, pinned, s, _ ->
        val dataHome = ec0.core.engine.linux.LinuxDesktopIntegrationGenerator.defaultXdgDataHome()
        val menusReady = File(dataHome, "kio/servicemenus/ec0-airdrop.desktop").isFile ||
            File(dataHome, "nautilus/scripts/Send via ec0 AirDrop").isFile ||
            File(dataHome, "kio/servicemenus/ec0-send.desktop").isFile ||
            File(dataHome, "nautilus/scripts/Send via ec0").isFile
        listOf(
            SetupCheckItem(
                id = "paired",
                title = "Paired Android device",
                subtitle = if (pinned.isNotEmpty()) "${pinned.size} verified Ed25519 device(s)" else "Scan QR code from ec0 on Android",
                ready = pinned.isNotEmpty(),
            ),
            SetupCheckItem(
                id = "v4l2",
                title = "Virtual webcam driver (v4l2loopback)",
                subtitle = if (caps.v4l2DeviceReady) "/dev/video10 writable for Phone Webcam" else "Load v4l2loopback kernel module for 1080p webcam",
                ready = caps.v4l2DeviceReady,
                actionLabel = if (caps.v4l2DeviceReady) null else "Load driver",
            ),
            SetupCheckItem(
                id = "uinput",
                title = "Remote Trackpad & Keyboard input",
                subtitle = if (caps.remoteInputReady) {
                    "Active via ${caps.remoteInputBackendLabel}"
                } else {
                    "Grant /dev/uinput access for universal Wayland & X11 trackpad control"
                },
                ready = caps.remoteInputReady,
                actionLabel = if (caps.remoteInputReady) null else "Enable uinput",
            ),
            SetupCheckItem(
                id = "scrcpy",
                title = "Screen Mirror & App Streaming engine",
                subtitle = if (caps.hasScrcpy) {
                    "scrcpy + Zero-ADB MediaProjection ready"
                } else if (caps.hasFfplay) {
                    "Zero-ADB MediaProjection ready (install scrcpy for interactive USB/Wireless control)"
                } else {
                    "Install scrcpy or ffmpeg (ffplay) for instant screen mirroring"
                },
                ready = caps.screenMirrorReady,
            ),
            SetupCheckItem(
                id = "autostart",
                title = "Background login autostart",
                subtitle = if (s.autostartOnLogin) "Starts silently into system tray at login" else "Enable for zero-click continuity after reboot",
                ready = s.autostartOnLogin,
                actionLabel = if (s.autostartOnLogin) null else "Enable",
            ),
            SetupCheckItem(
                id = "menus",
                title = "File manager right-click integration",
                subtitle = if (menusReady) {
                    "\"Send via ec0 AirDrop\" installed for Dolphin, Nautilus & Nemo"
                } else {
                    "Adds \"Send via ec0 AirDrop\" to Dolphin, Nautilus & Nemo"
                },
                ready = menusReady,
                actionLabel = if (menusReady) null else "Install",
            ),
        )
    }.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList())
}

internal fun DesktopBridge.mirrorHostImpl(): String {
    val h = hubRef ?: return "127.0.0.1"
    if (h.usbTunnelStatus.value != null) return "127.0.0.1"
    val pinnedIds = h.pinnedPeers.value.map { it.deviceId }
    for (id in pinnedIds) {
        val ip = h.node.activeSessionFor(id)?.peerRemoteIp
        if (!ip.isNullOrBlank()) return ip
    }
    val mdnsIp = h.node.mdnsDiscovery.peers.value
        .firstOrNull { it.deviceId in pinnedIds }
        ?.addresses?.firstOrNull { it.isNotBlank() }
    if (mdnsIp != null) return mdnsIp
    for (id in pinnedIds) {
        val cached = h.node.endpointResolver.lastKnownFor(id)?.host
        if (!cached.isNullOrBlank()) return cached
    }
    return "127.0.0.1"
}

internal fun DesktopBridge.mirrorHostForImpl(deviceId: String): String {
    val h = hubRef ?: return "127.0.0.1"
    if (h.usbTunnelStatus.value != null) return "127.0.0.1"
    val liveIp = h.node.activeSessionFor(deviceId)?.peerRemoteIp
    if (!liveIp.isNullOrBlank()) return liveIp
    val exact = h.node.mdnsDiscovery.peers.value
        .firstOrNull { it.deviceId.equals(deviceId, ignoreCase = true) }
        ?.addresses?.firstOrNull { it.isNotBlank() }
    if (exact != null) return exact
    val cached = h.node.endpointResolver.lastKnownFor(deviceId)?.host
    if (!cached.isNullOrBlank()) return cached
    return mirrorHostImpl()
}

internal fun resolveActiveVfsDeviceIdImpl(h: ContinuityHubController): String? {
    val selected = h.selectedPeerDeviceId.value
    if (selected != null && h.node.activeSessionFor(selected) != null) return selected
    return h.peerPresence.value.keys.firstOrNull { nodeId ->
        h.node.activeSessionFor(nodeId) != null
    } ?: h.pinnedPeers.value.firstOrNull { p ->
        h.node.activeSessionFor(p.deviceId) != null
    }?.deviceId
}

internal fun DesktopBridge.vfsDownloadImpl(path: String) {
    val h = hubRef ?: return
    val deviceId = resolveActiveVfsDeviceIdImpl(h) ?: return
    val session = h.node.activeSessionFor(deviceId) ?: return
    vfsDesktopService.download(
        sender = { cmdType, body ->
            session.sendCmd(cmdType = cmdType, cmdBody = body, category = VfsProtocol.CATEGORY_VFS)
        },
        path = path,
    )
}

internal fun DesktopBridge.vfsUploadImpl(remoteDirPath: String, fileRef: Any) {
    val files = extractFilesFromRef(fileRef).filter { it.isFile }
    if (files.isEmpty()) return
    val h = hubRef ?: return
    val deviceId = resolveActiveVfsDeviceIdImpl(h) ?: return
    val session = h.node.activeSessionFor(deviceId) ?: return
    bridgeScope.launch(Dispatchers.IO) {
        for (file in files) {
            vfsDesktopService.upload(
                sender = { cmdType, body ->
                    session.sendCmd(cmdType = cmdType, cmdBody = body, category = VfsProtocol.CATEGORY_VFS)
                },
                remoteDirPath = remoteDirPath,
                localFile = file,
            )
        }
        vfsBrowse(remoteDirPath)
    }
}

internal fun DesktopBridge.vfsBrowseImpl(path: String) {
    val h = hubRef ?: return
    val deviceId = resolveActiveVfsDeviceIdImpl(h) ?: return
    val session = h.node.activeSessionFor(deviceId) ?: return
    vfsDesktopService.browse(
        sender = { cmdType, body ->
            session.sendCmd(cmdType = cmdType, cmdBody = body, category = VfsProtocol.CATEGORY_VFS)
        },
        path = path,
    )
}

internal fun DesktopBridge.buildAwaitableWebDavDataSourceImpl(): VfsMountDataSource =
    object : VfsMountDataSource {
        private fun activeVfsSession(): Ec0Session? {
            val h = hubRef ?: return null
            val deviceId = resolveActiveVfsDeviceIdImpl(h) ?: return null
            return h.node.activeSessionFor(deviceId)
        }

        override fun listDirectory(relativePath: String): List<VfsEntryDto>? {
            val session = activeVfsSession() ?: return null
            val norm = if (relativePath.isBlank()) "/" else "/${relativePath.trimStart('/')}"
            val reply = vfsDesktopService.browseAndAwait(
                sender = { cmdType, body ->
                    session.sendCmd(cmdType = cmdType, cmdBody = body, category = VfsProtocol.CATEGORY_VFS)
                },
                path = norm,
                timeoutMs = 5_000L,
            )
            return reply?.entries
        }

        override fun readFileBytes(relativePath: String): ByteArray? {
            val session = activeVfsSession() ?: return null
            val norm = if (relativePath.startsWith("/")) relativePath else "/$relativePath"
            val bytes = vfsDesktopService.downloadAndAwait(
                sender = { cmdType, body ->
                    session.sendCmd(cmdType = cmdType, cmdBody = body, category = VfsProtocol.CATEGORY_VFS)
                },
                path = norm,
                timeoutMs = 15_000L,
            ) ?: return null
            return if (bytes.size.toLong() <= 8L * 1024L * 1024L) bytes else null
        }
    }

internal fun extractFilesFromRef(fileRef: Any): List<File> = when (fileRef) {
    is File -> listOf(fileRef)
    is List<*> -> fileRef.filterIsInstance<File>()
    else -> emptyList()
}

internal fun DesktopBridge.resolveLivePairedDeviceIdImpl(device: UiDevice): String? {
    val h = hubRef ?: return null
    val pinned = h.pinnedPeers.value
    val byId = pinned.firstOrNull {
        it.deviceId.equals(device.id, ignoreCase = true) && h.node.activeSessionFor(it.deviceId) != null
    }
    if (byId != null) return byId.deviceId

    val byIp = device.hostAddress.takeIf { it.isNotBlank() }?.let { host ->
        pinned.firstOrNull { peer ->
            val session = h.node.activeSessionFor(peer.deviceId)
            session != null && session.peerRemoteIp == host
        }
    }
    if (byIp != null) return byIp.deviceId

    val byAlias = pinned.firstOrNull {
        it.alias.equals(device.alias, ignoreCase = true) && h.node.activeSessionFor(it.deviceId) != null
    }
    return byAlias?.deviceId
}
