/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Desktop host for the shared UI (:ui). Adapts AppState + ContinuityHubController
 * into one unified, encrypted-first UiBridge.
 */
package ec0.desktop.ui

import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineConnectionState
import ec0.core.engine.protocol.CallActionCommand
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.protocol.ClipboardSmartDetector
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.MediaPlaybackState
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.desktop.continuity.ContinuityHubController
import ec0.desktop.state.AppState
import ec0.ui.models.ActiveCallUi
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.BrowserTabHandoffUi
import ec0.ui.models.CameraControlsState
import ec0.ui.models.CameraEffectsUi
import ec0.ui.models.Capabilities
import ec0.ui.models.CapabilityTile
import ec0.ui.models.ClipboardShelfItemUi
import ec0.ui.models.ClipboardToastUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.DiagnosticCheckUi
import ec0.ui.models.LinkTelemetryUi
import ec0.ui.models.MediaSessionUi
import ec0.ui.models.NotificationItem
import ec0.ui.models.PairedPeerInfo
import ec0.ui.models.PairingQr
import ec0.ui.models.PeerLinkState
import ec0.ui.models.PeerManagementBridge
import ec0.ui.models.SettingsState
import ec0.ui.models.SetupCheckItem
import ec0.ui.models.SmartConnectPairingQr
import ec0.ui.models.SmsThreadUi
import ec0.ui.models.TransferDirection
import ec0.ui.models.TransferItem
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import ec0.ui.models.VfsBrowseState
import ec0.ui.models.VfsEntry
import ec0.ui.models.computeTileRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class DesktopBridge(
    private val appState: AppState,
    private val hub: ContinuityHubController? = null,
    private val smartConnectWsPort: Int? = null,
    uiScope: CoroutineScope? = null,
) : UiBridge {
    private val bridgeScope: CoroutineScope =
        uiScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val devices: StateFlow<List<UiDevice>> = appState.devices

    /**
     * Unified transfer queue: merges encrypted ec0-engine transfers (with live EMA
     * MB/s & ETA) with direct-LAN transfers so every transfer shows up in one place.
     */
    override val transfers: StateFlow<List<TransferItem>> =
        if (hub == null) {
            appState.transfers
        } else {
            combine(appState.transfers, hub.transfers, hub.pinnedPeers) { lanItems, engineMap, pinned ->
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
                        hub.formatTransferThroughput(snap)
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
            }.stateIn(bridgeScope, SharingStarted.Eagerly, appState.transfers.value)
        }

    override val settings: StateFlow<SettingsState> = appState.settings
    override val scanning: StateFlow<Boolean> = appState.scanning

    override val canRingPhone: Boolean get() = hub != null
    override val canLockPc: Boolean get() = false
    override val hasUsbTunnelControl: Boolean get() = hub != null
    override val hasDesktopIntegration: Boolean get() = true

    private val _smartConnectPairingQr: MutableStateFlow<SmartConnectPairingQr?> = MutableStateFlow(
        buildSmartConnectPairingQr(),
    )
    override val smartConnectPairingQr: StateFlow<SmartConnectPairingQr?> =
        _smartConnectPairingQr.asStateFlow()

    override val pairingQr: StateFlow<PairingQr?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(hub.pairingQrUri, hub.pairingQrMatrix) { uri, matrix ->
                matrix?.let { PairingQr(uri, it.size, it.toRowMajorList()) }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    override val trustedPeerCount: StateFlow<Int> =
        if (hub == null) {
            MutableStateFlow(0)
        } else {
            hub.pinnedPeers.map { it.size }.stateIn(bridgeScope, SharingStarted.Eagerly, 0)
        }

    override val selectedPeerDeviceId: StateFlow<String?> =
        hub?.selectedPeerDeviceId ?: MutableStateFlow(null)

    override fun selectActivePeer(deviceId: String) {
        hub?.selectActivePeer(deviceId)
    }

    override fun refreshPairingQr() {
        hub?.refreshPairingQr()
    }

    override val statusBanner: StateFlow<String?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            hub.statusBanner.map { it as String? }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    // ---- Connected Peers Hero summary + Paired Device Management ----

    override val connectedPeers: StateFlow<List<ConnectedPeerSummary>> =
        if (hub == null) {
            MutableStateFlow(emptyList())
        } else {
            combine(
                hub.pinnedPeers,
                hub.node.connectionStates,
                hub.peerPresence,
                hub.usbTunnelStatus,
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
                    val liveSession = hub.node.activeSessionFor(peer.deviceId)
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
                        batteryPct = beacon?.batteryPct,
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

    override val peerManagement: PeerManagementBridge? = hub?.let { h ->
        object : PeerManagementBridge {
            override val peers: StateFlow<List<PairedPeerInfo>> = combine(
                h.pinnedPeers,
                h.node.connectionStates,
                h.peerCapabilityGrants,
            ) { pinned, states, grants ->
                pinned.map { peer ->
                    val id = peer.deviceId.lowercase()
                    val fp = ec0.core.kdeconnect.Sha256.digest(peer.publicKeyRaw)
                        .joinToString("") { "%02x".format(it) }.take(16)
                    PairedPeerInfo(
                        deviceId = peer.deviceId,
                        alias = peer.alias,
                        fingerprintPrefix = fp,
                        pinnedAtMs = peer.pinnedAtMs,
                        trustLevel = peer.trustLevel.name,
                        connected = states[id] == EngineConnectionState.CONNECTED,
                        grantedCapabilities = grants[id] ?: setOf("remote_input"),
                    )
                }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList())

            override fun unpair(deviceId: String) {
                h.unpairPeer(deviceId)
            }

            override fun setCapability(deviceId: String, wireName: String, granted: Boolean) {
                h.setPeerCapability(deviceId, wireName, granted)
            }
        }
    }

    // ---- Dashboard (HOME tiles): live hub state, honest OFF defaults ----

    private fun mirrorPoll() = flow {
        while (true) {
            emit(
                runCatching {
                    hub?.node?.scrcpyCoordinator?.isMirroring == true ||
                        hub?.embeddedMirrorActive?.value == true
                }.getOrDefault(false),
            )
            delay(1_000L)
        }
    }

    override val mirrorRunning: StateFlow<Boolean> = mirrorPoll()
        .stateIn(bridgeScope, SharingStarted.Eagerly, false)

    override val cameraStateText: StateFlow<String?> =
        hub?.cameraStatus?.map { st ->
            val state = st.state.wireName.lowercase()
            if (state == "idle") "idle" else "$state → ${st.v4l2DevicePath}"
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    private val _cameraFront = MutableStateFlow(false)
    private val _cameraFlash = MutableStateFlow(false)
    private val _cameraZoom = MutableStateFlow(100)

    override val cameraControls: StateFlow<CameraControlsState?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(
                hub.cameraStatus,
                hub.virtualMicActive,
                _cameraFront,
                _cameraFlash,
                _cameraZoom,
            ) { st, mic, front, flash, zoom ->
                val stateWire = st.state.wireName.lowercase()
                CameraControlsState(
                    streaming = st.state == CameraStreamState.STREAMING,
                    stateLine = if (stateWire == "idle") "idle" else "$stateWire → ${st.v4l2DevicePath}",
                    resolution = st.resolution,
                    fps = st.fps,
                    frontCamera = front,
                    flashEnabled = flash,
                    zoomX100 = zoom,
                    virtualMicActive = mic,
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, CameraControlsState())
        }

    override val peerLink: StateFlow<PeerLinkState?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(hub.usbTunnelStatus, hub.node.connectionStates) { tunnel, states ->
                val engineConnected = states.values.any { it == EngineConnectionState.CONNECTED }
                when {
                    tunnel != null -> PeerLinkState(connected = true, transport = "USB-C Direct")
                    engineConnected -> PeerLinkState(connected = true, transport = "Wi-Fi TLS")
                    else -> PeerLinkState(connected = false, transport = "searching")
                }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    override val clipboardSummary: StateFlow<String> =
        hub?.lastSyncedClipSummary ?: MutableStateFlow("No clipboard items synced yet")

    override val autoSyncClipboard: StateFlow<Boolean> =
        hub?.autoSyncClipboard ?: MutableStateFlow(true)

    override val relayedNotifications: StateFlow<List<NotificationItem>> =
        hub?.notifications?.map { list ->
            list.map {
                NotificationItem(
                    id = it.notifId,
                    appName = it.appName,
                    title = it.title,
                    body = it.body,
                    canReply = it.canReply,
                    otpCode = OtpCodeExtractor.extractOtpCode(it.title, it.body),
                    timestampMs = it.timestampMs,
                    appIconB64 = it.appIconB64,
                    actions = it.actions,
                    appPackage = it.packageName,
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override val phoneApps: StateFlow<List<AndroidAppUi>> =
        hub?.peerApps?.map { byPeer ->
            val seenPkg = HashSet<String>()
            val seenLabel = HashSet<String>()
            byPeer.values.firstOrNull().orEmpty().mapNotNull { app ->
                val pkgKey = app.packageName.trim().lowercase()
                val lblKey = app.label.trim().lowercase()
                if (pkgKey.isNotEmpty() && lblKey.isNotEmpty() && seenPkg.add(pkgKey) && seenLabel.add(lblKey)) {
                    AndroidAppUi(packageName = app.packageName, label = app.label)
                } else {
                    null
                }
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override fun launchPhoneApp(packageName: String) {
        hub?.launchPhoneApp(packageName)
    }

    override val activeCalls: StateFlow<List<ActiveCallUi>> =
        hub?.activeCalls?.map { list ->
            list.map {
                ActiveCallUi(
                    callId = it.callId,
                    callerName = it.callerName,
                    phoneNumber = it.callerNumber,
                    state = it.state.wireName,
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override fun sendCallAction(callId: String, action: String, smsText: String?) {
        val cmd = runCatching {
            CallActionCommand(
                callId = callId,
                action = action,
                smsReplyText = smsText?.takeIf { it.isNotBlank() },
            )
        }.getOrNull() ?: return
        hub?.sendTelephonyCallAction(cmd)
    }

    override fun triggerNotificationAction(notifId: String, actionIndex: Int, label: String) {
        hub?.sendNotificationAction(notifId = notifId, actionIndex = actionIndex, actionLabel = label)
    }

    override fun openCompletedTransfer(localPath: String, revealInFolder: Boolean) {
        bridgeScope.launch(Dispatchers.IO) {
            hub?.openLocalDownloadedFile(localPath, revealInFolder = revealInFolder)
        }
    }

    override val linkTelemetry: StateFlow<LinkTelemetryUi> =
        if (hub == null) {
            MutableStateFlow(LinkTelemetryUi())
        } else {
            combine(
                hub.usbTunnelStatus,
                hub.node.connectionStates,
                hub.linkRttSamplesMs,
                hub.linkQuality,
            ) { tunnel, states, rtts, quality ->
                val connected = states.values.any { it == EngineConnectionState.CONNECTED }
                val label = when {
                    tunnel != null -> "USB-C Direct"
                    connected -> "Wi-Fi Encrypted"
                    else -> "Offline"
                }
                LinkTelemetryUi(
                    transportLabel = label,
                    rttSamplesMs = rtts.map { it.toInt() },
                    autoFailoverActive = tunnel != null && connected,
                    gradeLabel = quality.grade.label,
                    jitterMs = quality.jitterMs,
                    recommendedBitrateMbps = (quality.recommendedMirrorBitrateKbps / 1000).coerceAtLeast(2),
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, LinkTelemetryUi())
        }

    override val setupChecks: StateFlow<List<SetupCheckItem>> =
        if (hub == null) {
            MutableStateFlow(emptyList())
        } else {
            combine(hub.linuxCapabilities, hub.pinnedPeers, appState.settings) { caps, pinned, s ->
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
                        subtitle = if (caps.v4l2DeviceReady) "/dev/video10 writable for Continuity Camera" else "Load v4l2loopback kernel module for 1080p webcam",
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
                        subtitle = "Adds \"Send via ec0\" to Dolphin & Nautilus",
                        ready = File(System.getProperty("user.home", "."), ".local/share/kio/servicemenus/ec0-send.desktop").isFile ||
                            File(System.getProperty("user.home", "."), ".local/share/nautilus/scripts/Send via ec0").isFile,
                        actionLabel = "Install",
                    ),
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList())
        }

    override fun runSetupCheckAction(checkId: String) {
        when (checkId) {
            "v4l2" -> hub?.setupV4l2LoopbackWithPkexec()
            "uinput" -> hub?.setupUinputWithPkexec()
            "autostart" -> setAutostartOnLogin(true)
            "menus" -> installDesktopIntegration()
        }
    }

    override fun setAutostartOnLogin(enabled: Boolean) {
        val ok = hub?.setAutostartOnLogin(enabled) ?: false
        if (ok) {
            appState.updateSettings { it.copy(autostartOnLogin = enabled) }
        }
    }

    override fun setUniversalControlEdge(edge: String) {
        val normalized = edge.trim().lowercase().takeIf { it in setOf("off", "left", "right", "top", "bottom") } ?: "off"
        hub?.configureUniversalControlEdge(normalized)
        appState.updateSettings { it.copy(universalControlEdge = normalized) }
    }

    override fun setWalkAwayAutoLock(enabled: Boolean) {
        hub?.setWalkAwayAutoLock(enabled)
        appState.updateSettings { it.copy(walkAwayAutoLock = enabled) }
    }

    override val proximitySummary: StateFlow<String> =
        hub?.proximityStatus?.map { st ->
            when {
                !st.enabled -> "Off"
                st.smoothedRssiDbm != null -> "${st.zone.name.lowercase()} · ${st.smoothedRssiDbm} dBm"
                else -> "scanning BLE…"
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, "Off") ?: MutableStateFlow("Off")

    override val hotspotSsid: StateFlow<String?> =
        hub?.hotspotStatus?.map { st ->
            st.ssid?.takeIf { st.enabled && it.isNotBlank() }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    override fun joinPhoneHotspot() {
        val h = hub ?: return
        if (h.hotspotStatus.value.enabled && !h.hotspotStatus.value.ssid.isNullOrBlank()) {
            h.joinPhoneHotspotViaNmcli()
        } else {
            h.toggleInstantHotspot(true)
        }
    }

    private val _isDragOverWindow = MutableStateFlow(false)
    override val isDragOverWindow: StateFlow<Boolean> = _isDragOverWindow.asStateFlow()

    fun setDragOverWindow(active: Boolean) {
        _isDragOverWindow.value = active
    }

    fun handleDroppedFiles(files: List<File>) {
        val safeFiles = files
            .filter { it.exists() && !it.isHidden }
            .take(MAX_DROPPED_FILES)
        if (safeFiles.isEmpty()) return
        hub?.sendFilesToConnectedPeers(safeFiles)
    }

    companion object {
        const val MAX_DROPPED_FILES: Int = 64
    }

    override val mediaSession: StateFlow<MediaSessionUi?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(hub.remoteMediaSession, hub.localMediaSession) { remote, local ->
                val active = remote ?: local
                active?.let {
                    MediaSessionUi(
                        playerName = it.playerName,
                        title = it.title,
                        artist = it.artist,
                        album = it.album,
                        playing = it.state == MediaPlaybackState.PLAYING,
                        volumePct = it.volumePct,
                    )
                }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    override val findMyRinging: StateFlow<Boolean> =
        hub?.findMyRinging ?: MutableStateFlow(false)

    override val usbTunnelActive: StateFlow<Boolean> =
        hub?.usbTunnelStatus?.map { it != null }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, false) ?: MutableStateFlow(false)

    override val remoteHandoffUrl: StateFlow<String?> =
        hub?.remoteHandoffActivity?.map { it?.url }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    private fun mirrorHost(): String {
        val h = hub ?: return "127.0.0.1"
        if (h.usbTunnelStatus.value != null) return "127.0.0.1"
        val pinnedIds = h.pinnedPeers.value.map { it.deviceId }
        // 1. Live authenticated session peerRemoteIp (works even when mDNS multicast is filtered)
        for (id in pinnedIds) {
            val ip = h.node.activeSessionFor(id)?.peerRemoteIp
            if (!ip.isNullOrBlank()) return ip
        }
        // 2. mDNS discovered peer address
        val mdnsIp = h.node.mdnsDiscovery.peers.value
            .firstOrNull { it.deviceId in pinnedIds }
            ?.addresses?.firstOrNull { it.isNotBlank() }
        if (mdnsIp != null) return mdnsIp
        // 3. Endpoint resolver last-known IP
        for (id in pinnedIds) {
            val cached = h.node.endpointResolver.lastKnownFor(id)?.host
            if (!cached.isNullOrBlank()) return cached
        }
        return "127.0.0.1"
    }

    override fun startScreenMirror() {
        val s = appState.settings.value
        hub?.startScreenMirror(
            host = mirrorHost(),
            maxFps = s.mirrorMaxFps,
            bitrateKbps = s.mirrorBitrateMbps * 1_000,
            audioEnabled = s.mirrorAudio,
            turnScreenOff = s.mirrorTurnScreenOff,
        )
    }

    override fun stopScreenMirror() {
        hub?.stopScreenMirror()
    }

    override fun startCamera() {
        val s = appState.settings.value
        hub?.startContinuityCamera(
            host = mirrorHost(),
            resolution = s.cameraResolution,
            fps = s.cameraFps,
            codec = s.cameraCodec,
            frontCamera = _cameraFront.value,
        )
    }

    override fun stopCamera() {
        hub?.stopContinuityCamera()
    }

    override fun switchCameraLens() {
        val next = !_cameraFront.value
        _cameraFront.value = next
        hub?.sendCameraControl(CamDroidControlCommand.SwitchCamera)
    }

    override fun setCameraZoom(zoomX100: Int) {
        val clamped = zoomX100.coerceIn(100, 1000)
        _cameraZoom.value = clamped
        hub?.sendCameraControl(CamDroidControlCommand.SetZoom(clamped.toLong()))
    }

    override fun setCameraFlash(enabled: Boolean) {
        _cameraFlash.value = enabled
        hub?.sendCameraControl(CamDroidControlCommand.SetFlash(enabled))
    }

    override fun toggleVirtualMic() {
        hub?.toggleVirtualMic()
    }

    override fun setAutoSyncClipboard(enabled: Boolean) {
        hub?.setAutoSyncClipboard(enabled)
    }

    override fun pushClipboardNow() {
        hub?.syncLocalClipboardNow()
    }

    override fun sendNotificationReply(id: String, text: String) {
        hub?.sendNotificationReply(id, text = text)
    }

    override fun dismissNotification(id: String) {
        hub?.dismissNotification(id)
    }

    override fun copyOtpCode(code: String) {
        hub?.copyExtractedOtpCode(code)
    }

    override fun sendMediaControl(action: String, volumePct: Int?) {
        hub?.sendMediaControl(action, volumePct)
    }

    override fun triggerFindMyPhone(start: Boolean) {
        hub?.triggerFindMyPhone(start)
    }

    override fun toggleUsbTunnel() {
        val h = hub ?: return
        if (h.usbTunnelStatus.value != null) {
            h.tearDownUsbTunnel()
        } else {
            h.probeAndConnectUsbTunnel()
        }
    }

    override fun openRemoteHandoff() {
        hub?.openRemoteHandoffOnLinux()
    }

    override fun sendHandoffUrl(url: String) {
        hub?.sendUrlHandoffToPhone(url)
    }

    override fun installDesktopIntegration() {
        hub?.installLinuxAirDropIntegration()
    }

    private val _v4l2Preflight = MutableStateFlow<String?>(null)
    override val v4l2PreflightText: StateFlow<String?> = _v4l2Preflight.asStateFlow()

    private val localTileSupport: Set<EngineCapability> = setOf(
        EngineCapability.MIRROR,
        EngineCapability.CAMERA,
        EngineCapability.FILE,
        EngineCapability.CLIPBOARD,
        EngineCapability.NOTIFICATION,
        EngineCapability.INPUT,
        EngineCapability.MEDIA_CONTROL,
        EngineCapability.FIND_MY,
    )

    override val tiles: StateFlow<List<CapabilityTile>> =
        if (hub == null) {
            MutableStateFlow(emptyList())
        } else {
            hub.peerPresence.map { presence ->
                computeTileRegistry(
                    peerCapabilities = presence.mapValues { (_, beacon) ->
                        beacon.capabilities.map { it.wireName }.toSet()
                    },
                    localSupport = localTileSupport.map { it.wireName }.toSet(),
                    onlineByDevice = presence.keys.associateWith { true },
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList())
        }

    private fun mirrorHostFor(deviceId: String): String {
        val h = hub ?: return "127.0.0.1"
        if (h.usbTunnelStatus.value != null) return "127.0.0.1"
        val liveIp = h.node.activeSessionFor(deviceId)?.peerRemoteIp
        if (!liveIp.isNullOrBlank()) return liveIp
        val exact = h.node.mdnsDiscovery.peers.value
            .firstOrNull { it.deviceId.equals(deviceId, ignoreCase = true) }
            ?.addresses?.firstOrNull { it.isNotBlank() }
        if (exact != null) return exact
        val cached = h.node.endpointResolver.lastKnownFor(deviceId)?.host
        if (!cached.isNullOrBlank()) return cached
        return mirrorHost()
    }

    override fun startMirrorFor(deviceId: String) {
        if (deviceId.isNotBlank()) hub?.selectActivePeer(deviceId)
        val s = appState.settings.value
        hub?.startScreenMirror(
            host = mirrorHostFor(deviceId),
            maxFps = s.mirrorMaxFps,
            bitrateKbps = s.mirrorBitrateMbps * 1_000,
            audioEnabled = s.mirrorAudio,
            turnScreenOff = s.mirrorTurnScreenOff,
        )
    }

    override fun pairWirelessAdb(hostPort: String, pairingCode: String) {
        hub?.pairWirelessAdb(hostPort, pairingCode)
    }

    override fun startCameraFor(deviceId: String) {
        if (deviceId.isNotBlank()) hub?.selectActivePeer(deviceId)
        val s = appState.settings.value
        hub?.startContinuityCamera(
            host = mirrorHostFor(deviceId),
            resolution = s.cameraResolution,
            fps = s.cameraFps,
            codec = s.cameraCodec,
            frontCamera = _cameraFront.value,
        )
    }

    private val vfsDesktopService = ec0.core.engine.services.VfsDesktopService(
        destinationDir = java.nio.file.Path.of(
            appState.settings.value.downloadDir.takeIf { it.isNotBlank() }
                ?: (System.getProperty("user.home") + "/Downloads"),
        ),
    )

    init {
        val hubNode = hub?.node
        if (hubNode != null) {
            hubNode.controlEnvelopeInterceptor = { _, envelope ->
                vfsDesktopService.handleControlEnvelope(envelope)
            }
            hub?.webDavDataSourceProvider = { buildAwaitableWebDavDataSource() }
        }
    }

    override val vfsBrowseState: StateFlow<VfsBrowseState?> = combine(
        vfsDesktopService.browseState,
        vfsDesktopService.error,
        vfsDesktopService.lastDownloadedPath,
        vfsDesktopService.lastUploadedPath,
    ) { reply, err, savedPath, uploadedPath ->
        if (reply == null && err == null && savedPath == null && uploadedPath == null) {
            null
        } else {
            VfsBrowseState(
                path = reply?.path,
                entries = reply?.entries?.map { dto ->
                    VfsEntry(
                        name = dto.name,
                        isDir = dto.isDir,
                        size = dto.size,
                        thumbB64 = dto.thumbB64,
                        mimeHint = dto.mimeHint,
                    )
                }.orEmpty(),
                error = err,
                lastDownloadedPath = savedPath,
                lastUploadedPath = uploadedPath,
            )
        }
    }.stateIn(bridgeScope, SharingStarted.Eagerly, null)

    private fun resolveActiveVfsDeviceId(h: ContinuityHubController): String? {
        val selected = h.selectedPeerDeviceId.value
        if (selected != null && h.node.activeSessionFor(selected) != null) return selected
        return h.peerPresence.value.keys.firstOrNull { nodeId ->
            h.node.activeSessionFor(nodeId) != null
        } ?: h.pinnedPeers.value.firstOrNull { p ->
            h.node.activeSessionFor(p.deviceId) != null
        }?.deviceId
    }

    override fun vfsDownload(path: String) {
        val h = hub ?: return
        val deviceId = resolveActiveVfsDeviceId(h) ?: return
        val session = h.node.activeSessionFor(deviceId) ?: return
        vfsDesktopService.download(
            sender = { cmdType, body ->
                session.sendCmd(
                    cmdType = cmdType,
                    cmdBody = body,
                    category = ec0.core.engine.protocol.VfsProtocol.CATEGORY_VFS,
                )
            },
            path = path,
        )
    }

    override fun vfsUpload(remoteDirPath: String, fileRef: Any) {
        val files = extractFiles(fileRef).filter { it.isFile }
        if (files.isEmpty()) return
        val h = hub ?: return
        val deviceId = resolveActiveVfsDeviceId(h) ?: return
        val session = h.node.activeSessionFor(deviceId) ?: return
        bridgeScope.launch(Dispatchers.IO) {
            for (file in files) {
                vfsDesktopService.upload(
                    sender = { cmdType, body ->
                        session.sendCmd(
                            cmdType = cmdType,
                            cmdBody = body,
                            category = ec0.core.engine.protocol.VfsProtocol.CATEGORY_VFS,
                        )
                    },
                    remoteDirPath = remoteDirPath,
                    localFile = file,
                )
            }
            // Refresh listing after upload
            vfsBrowse(remoteDirPath)
        }
    }

    override fun vfsBrowse(path: String) {
        val h = hub ?: return
        val deviceId = resolveActiveVfsDeviceId(h) ?: return
        val session = h.node.activeSessionFor(deviceId) ?: return
        vfsDesktopService.browse(
            sender = { cmdType, body ->
                session.sendCmd(
                    cmdType = cmdType,
                    cmdBody = body,
                    category = ec0.core.engine.protocol.VfsProtocol.CATEGORY_VFS,
                )
            },
            path = path,
        )
    }

    override fun setupV4l2Loopback() {
        val coordinator = hub?.node?.cameraCoordinator ?: run {
            _v4l2Preflight.value = "Engine offline — start the hub first"
            return
        }
        bridgeScope.launch(Dispatchers.IO) {
            _v4l2Preflight.value = "Checking virtual camera driver…"
            val result = coordinator.v4l2Preflight()
            _v4l2Preflight.value = when (result.outcome) {
                ec0.core.engine.services.V4l2Outcome.READY ->
                    "Virtual camera ready (/dev/video10)"
                ec0.core.engine.services.V4l2Outcome.NEEDS_PASSWORD ->
                    "Run: ${result.remediationCommand}"
                ec0.core.engine.services.V4l2Outcome.MODPROBE_FAILED ->
                    "Driver load failed. Run: ${result.remediationCommand}"
                ec0.core.engine.services.V4l2Outcome.SCRCPY_UNSUPPORTED ->
                    "scrcpy ${result.scrcpyVersionText ?: "not found"} — need >= 2.2"
            }
        }
    }

    init {
        bridgeScope.launch {
            while (isActive) {
                delay(120_000L)
                runCatching {
                    hub?.node?.smartConnectCoordinator?.rotateNonceIdAndInviteToken()
                    _smartConnectPairingQr.value = buildSmartConnectPairingQr()
                }
            }
        }
    }

    private fun buildSmartConnectPairingQr(): SmartConnectPairingQr? {
        val coordinator = hub?.node?.smartConnectCoordinator ?: return null
        return runCatching {
            val nowMs = System.currentTimeMillis()
            val payload = coordinator.buildPairingQrPayload(nowMs)
            val matrix = coordinator.buildPairingQrMatrix(nowMs)
            SmartConnectPairingQr(
                payload = payload,
                size = matrix.size,
                modules = matrix.toRowMajorList(),
                wsPort = smartConnectWsPort ?: coordinator.boundPort,
                deviceName = coordinator.deviceName,
            )
        }.getOrNull()
    }

    override val capabilities: Capabilities
        get() = Capabilities(
            canReceive = true,
            clipboardSync = clipboardSyncEnabled.value,
            notifications = notificationRelayEnabled.value,
            photoSync = hub != null,
            remoteInput = true,
        )

    override val clipboardSyncEnabled: StateFlow<Boolean>
        get() = hub?.autoSyncClipboard ?: MutableStateFlow(true)

    override fun setClipboardSyncEnabled(enabled: Boolean) {
        hub?.setAutoSyncClipboard(enabled)
    }

    override val notificationRelayEnabled: StateFlow<Boolean>
        get() = hub?.forwardNotificationsToDesktop ?: MutableStateFlow(true)

    override fun setNotificationRelayEnabled(enabled: Boolean) {
        hub?.setForwardNotificationsToDesktop(enabled)
    }

    override fun startScan() = appState.startScan()

    override fun cancelTransfer(id: String) {
        if (id.startsWith("ec0:")) {
            hub?.cancelFileTransfer(id.removePrefix("ec0:"))
        } else {
            appState.cancelTransfer(id)
        }
    }

    override fun clearFinishedTransfers() {
        appState.clearFinished()
        hub?.clearFinishedTransfers()
    }

    override fun updateSettings(transform: (SettingsState) -> SettingsState) {
        appState.updateSettings(transform)
        hub?.node?.requirePostQuantum = appState.settings.value.requirePostQuantum
    }

    override val incomingRequest: StateFlow<ec0.ui.models.IncomingRequest?> = appState.incomingRequest

    override fun acceptIncoming(trust: Boolean) = appState.acceptIncoming(trust)

    override fun declineIncoming() = appState.declineIncoming()

    /**
     * Encrypted-first file routing: if [device] corresponds to a live paired ec0-engine
     * session (matching deviceId, peerRemoteIp, or alias), route through ChaCha20-Poly1305
     * resumable `FileTransferService`; otherwise fall back to direct LAN transfer.
     */
    override fun sendFile(fileRef: Any, device: UiDevice) {
        val files = extractFiles(fileRef)
        if (files.isEmpty()) return

        val pairedId = resolveLivePairedDeviceId(device)
        if (pairedId != null && hub != null) {
            hub.sendFilesToConnectedPeers(files, targetDeviceId = pairedId)
            return
        }
        for (file in files) {
            appState.sendFile(file, device)
        }
    }

    override fun sendFileToPairedPeer(fileRef: Any, deviceId: String) {
        val files = extractFiles(fileRef)
        if (files.isEmpty()) return
        hub?.sendFilesToConnectedPeers(files, targetDeviceId = deviceId)
    }

    private fun extractFiles(fileRef: Any): List<File> = when (fileRef) {
        is File -> listOf(fileRef)
        is List<*> -> fileRef.filterIsInstance<File>()
        else -> emptyList()
    }

    private fun resolveLivePairedDeviceId(device: UiDevice): String? {
        val h = hub ?: return null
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

    // ---- Ecosystem Pro Features (#1..#15) Desktop Bridge Implementation ----

    override val audioSinkActive: StateFlow<Boolean> =
        hub?.audioRouteStatus?.map { it.active && it.mode == "media_sink" }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, false) ?: MutableStateFlow(false)

    override val callAudioOnPc: StateFlow<Boolean> =
        hub?.audioRouteStatus?.map { it.active && it.mode == "call_duplex" }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, false) ?: MutableStateFlow(false)

    override fun togglePhoneAudioSink() {
        hub?.togglePhoneAudioSink()
    }

    override fun toggleCallAudioHandoff() {
        hub?.toggleCallAudioHandoff()
    }

    override fun requestPhoneCapture(mode: String) {
        hub?.requestPhoneCapture(mode)
    }

    override val webDavMountUrl: StateFlow<String?> =
        hub?.webDavMountUrl ?: MutableStateFlow(null)

    private fun buildAwaitableWebDavDataSource(): ec0.core.engine.services.VfsMountDataSource =
        object : ec0.core.engine.services.VfsMountDataSource {
            private fun activeVfsSession(): ec0.core.engine.transport.Ec0Session? {
                val h = hub ?: return null
                val deviceId = h.peerPresence.value.keys.firstOrNull { nodeId ->
                    h.node.activeSessionFor(nodeId) != null
                } ?: h.pinnedPeers.value.firstOrNull { p ->
                    h.node.activeSessionFor(p.deviceId) != null
                }?.deviceId ?: return null
                return h.node.activeSessionFor(deviceId)
            }

            override fun listDirectory(relativePath: String): List<ec0.core.engine.protocol.VfsEntryDto>? {
                val session = activeVfsSession() ?: return null
                val norm = if (relativePath.isBlank()) "/" else "/${relativePath.trimStart('/')}"
                val reply = vfsDesktopService.browseAndAwait(
                    sender = { cmdType, body ->
                        session.sendCmd(
                            cmdType = cmdType,
                            cmdBody = body,
                            category = ec0.core.engine.protocol.VfsProtocol.CATEGORY_VFS,
                        )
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
                        session.sendCmd(
                            cmdType = cmdType,
                            cmdBody = body,
                            category = ec0.core.engine.protocol.VfsProtocol.CATEGORY_VFS,
                        )
                    },
                    path = norm,
                    timeoutMs = 15_000L,
                ) ?: return null
                return if (bytes.size.toLong() <= 8L * 1024L * 1024L) bytes else null
            }
        }

    override fun toggleWebDavPhoneMount() {
        val h = hub ?: return
        if (h.webDavMountUrl.value != null) {
            h.stopWebDavPhoneMount()
        } else {
            h.startWebDavPhoneMount(buildAwaitableWebDavDataSource())
            // Immediately populate the in-app Phone Storage browser so files appear even
            // if the user's file manager lacks GVFS/KIO WebDAV plugins (V2).
            runCatching { vfsBrowse("/") }
        }
    }

    override val sidecarActive: StateFlow<Boolean> =
        hub?.sidecarActive ?: MutableStateFlow(false)

    override fun toggleSidecarDisplay() {
        hub?.toggleSidecarDisplay()
    }

    override val smsThreads: StateFlow<List<SmsThreadUi>> =
        hub?.smsThreads?.map { list ->
            list.map { t ->
                SmsThreadUi(
                    threadId = t.threadId,
                    address = t.address,
                    displayName = t.contactName.ifBlank { t.address },
                    lastBody = t.latestBody,
                    lastTimestampMs = t.latestTimestampMs,
                    messageCount = t.messages.size,
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override val pendingOtpCode: StateFlow<String?> =
        hub?.pendingOtpCode ?: MutableStateFlow(null)

    override fun requestSmsSync() {
        hub?.requestSmsSync()
    }

    override fun sendSmsMessage(address: String, body: String) {
        hub?.sendSmsMessage(address, body)
    }

    override fun autoTypeLatestOtp() {
        hub?.autoTypeLatestOtp()
    }

    override val focusMode: StateFlow<String> =
        hub?.focusState?.map { it.mode }?.stateIn(bridgeScope, SharingStarted.Eagerly, "off")
            ?: MutableStateFlow("off")

    override val meetingAutoFocusEnabled: StateFlow<Boolean> =
        hub?.meetingAutoFocusEnabled ?: MutableStateFlow(true)

    override fun setFocusMode(mode: String) {
        hub?.setFocusMode(mode)
    }

    override fun setMeetingAutoFocusEnabled(enabled: Boolean) {
        hub?.setMeetingAutoFocusEnabled(enabled)
    }

    override val activeBrowserTabHandoff: StateFlow<BrowserTabHandoffUi?> =
        hub?.activeRemoteBrowserTab?.map { tab ->
            tab?.let {
                BrowserTabHandoffUi(
                    url = it.url,
                    title = it.title,
                    resumeUrl = ec0.core.engine.services.BrowserTabHandoffService.buildResumeUrl(it),
                    mediaPositionSec = it.mediaPositionSec.toLong(),
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    override fun openActiveBrowserTabHandoff() {
        hub?.openActiveRemoteBrowserTab()
    }

    override val wifiDirectTurboActive: StateFlow<Boolean> =
        hub?.wifiDirectTurboActive ?: MutableStateFlow(false)

    override fun toggleWifiDirectTurbo() {
        hub?.toggleWifiDirectTurbo()
    }

    override val cameraEffects: StateFlow<CameraEffectsUi> =
        hub?.cameraStudioEffects?.map { fx ->
            CameraEffectsUi(
                centerStage = fx.centerStage,
                portraitBlur = fx.portraitBlur,
                deskView = fx.deskView,
                hwDecode = fx.hwDecodePreference,
                targetBitrateKbps = fx.targetBitrateKbps,
            )
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, CameraEffectsUi()) ?: MutableStateFlow(CameraEffectsUi())

    override fun toggleCameraCenterStage() {
        hub?.updateCameraStudioEffects { it.copy(centerStage = !it.centerStage) }
    }

    override fun toggleCameraPortraitBlur() {
        hub?.updateCameraStudioEffects { it.copy(portraitBlur = !it.portraitBlur) }
    }

    override fun toggleCameraDeskView() {
        hub?.updateCameraStudioEffects { it.copy(deskView = !it.deskView) }
    }

    override val clipboardShelf: StateFlow<List<ClipboardShelfItemUi>> =
        hub?.clipboardShelfEntries?.map { entries ->
            entries.map { e ->
                val detected = ClipboardSmartDetector.detect(
                    rawText = e.fullText ?: e.previewText,
                    isSensitive = e.isSensitive,
                )
                ClipboardShelfItemUi(
                    id = e.id,
                    preview = e.previewText,
                    mime = e.mime,
                    sourceDevice = e.sourceAlias,
                    pinned = e.pinned,
                    sensitive = e.isSensitive,
                    timestampMs = e.createdAtMs,
                    imageBytesB64 = e.imageBytesB64,
                    smartKind = detected.kind.name,
                    smartValue = detected.extractedValue.takeIf { it.isNotBlank() },
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override val clipboardToast: StateFlow<ClipboardToastUi?> =
        hub?.clipboardToast?.map { ev ->
            ev?.let { ClipboardToastUi(id = it.id, message = it.message, canUndo = it.canUndo) }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    override fun toggleClipboardPin(entryId: String) {
        hub?.toggleClipboardShelfPin(entryId)
    }

    override fun copyClipboardShelfEntry(entryId: String) {
        hub?.copyClipboardShelfEntry(entryId)
    }

    override fun undoLastRemoteClipboard() {
        hub?.undoLastRemoteClipboard()
    }

    override fun dismissClipboardToast() {
        hub?.dismissClipboardToast()
    }

    override val nativeEngineLabel: StateFlow<String> =
        MutableStateFlow(ec0.core.engine.nativebridge.RustCoreBridge.engineBackendLabel)

    override val keystoreBackendLabel: StateFlow<String> =
        hub?.keySealerBackend?.map { it.displayName }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, "Local 0600 Key File")
            ?: MutableStateFlow("Local 0600 Key File")

    override val diagnosticChecks: StateFlow<List<DiagnosticCheckUi>> =
        hub?.diagnosticChecks?.map { list ->
            list.map { c ->
                DiagnosticCheckUi(
                    id = c.id,
                    title = c.title,
                    severity = c.severity.name,
                    summary = c.summary,
                    fixHint = c.fixHint,
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override fun runHealthDiagnostics() {
        hub?.runHealthDiagnostics()
    }

    override fun exportRedactedSupportBundle() {
        hub?.exportRedactedSupportBundle()
    }

    override val embeddedMirrorFrame: StateFlow<ByteArray?> =
        hub?.embeddedMirrorFrame ?: MutableStateFlow(null)

    override val embeddedMirrorActive: StateFlow<Boolean> =
        hub?.embeddedMirrorActive ?: MutableStateFlow(false)

    override fun sendPhoneTouch(
        action: String,
        xPermille: Int,
        yPermille: Int,
        endXPermille: Int,
        endYPermille: Int,
        durationMs: Int,
        text: String?,
    ) {
        hub?.sendPhoneTouch(
            ec0.core.engine.protocol.PhoneTouchCommand(
                action = action,
                xPermille = xPermille,
                yPermille = yPermille,
                endXPermille = endXPermille,
                endYPermille = endYPermille,
                durationMs = durationMs,
                text = text,
            ),
        )
    }

    override fun saveMirrorScreenshot() {
        hub?.saveMirrorScreenshot()
    }

    override fun popOutMirrorWindow() {
        hub?.popOutMirrorWindow()
    }

    override val commandPaletteTrigger: StateFlow<Long> =
        hub?.commandPaletteTrigger ?: MutableStateFlow(0L)

    override val outboxPendingCount: StateFlow<Int> =
        hub?.outboxPendingCount ?: MutableStateFlow(0)

    override val universalControlBackend: StateFlow<String> =
        hub?.linuxCapabilities?.map { it.universalControlBackendLabel }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, "Pointer Edge Watcher")
            ?: MutableStateFlow("Pointer Edge Watcher")

    override val updateStatusText: StateFlow<String?> =
        hub?.updateStatusText ?: MutableStateFlow(null)

    override fun checkForUpdates() {
        hub?.checkForUpdates()
    }

    override val mutedNotificationApps: StateFlow<Set<String>> =
        hub?.mutedNotificationPackages ?: MutableStateFlow(emptySet())

    override fun muteNotificationApp(packageName: String) {
        hub?.muteNotificationPackage(packageName)
    }

    override fun snoozeNotificationApp(packageName: String, minutes: Int) {
        hub?.snoozeNotificationPackage(packageName, minutes)
    }

    override fun unmuteNotificationApp(packageName: String) {
        hub?.unmuteNotificationPackage(packageName)
    }

    override fun clearUnpinnedClipboard() {
        hub?.clearUnpinnedClipboard()
    }

    private val _rekeyTick = MutableStateFlow(0)
    private val _securityNotice = MutableStateFlow<String?>(null)

    override val sessionSecurity: StateFlow<ec0.ui.models.SessionSecurityUi> =
        if (hub == null) {
            settings.map { s ->
                ec0.ui.models.SessionSecurityUi(strictPostQuantumRequired = s.requirePostQuantum)
            }.stateIn(bridgeScope, SharingStarted.Eagerly, ec0.ui.models.SessionSecurityUi())
        } else {
            combine(hub.node.connectionStates, settings, _rekeyTick) { _, s, _ ->
                hub.node.requirePostQuantum = s.requirePostQuantum
                hub.node.blindRelayConfig = ec0.core.engine.transport.BlindRelayConfig(
                    host = s.blindRelayHost.trim(),
                    port = s.blindRelayPort.coerceIn(1, 65535),
                    authToken = s.blindRelayAuthToken.trim(),
                    enabled = s.blindRelayEnabled,
                )
                val session = hub.node.activeSessions().firstOrNull()
                if (session != null) {
                    ec0.ui.models.SessionSecurityUi(
                        connected = true,
                        postQuantumActive = session.isPostQuantum,
                        cipherSuite = session.cipherSuiteLabel,
                        safetyNumber = session.safetyNumber,
                        rekeyEpoch = session.rekeyEpoch,
                        strictPostQuantumRequired = s.requirePostQuantum,
                    )
                } else {
                    ec0.ui.models.SessionSecurityUi(
                        connected = false,
                        postQuantumActive = false,
                        cipherSuite = "ML-KEM-768 + X25519 · ChaCha20-Poly1305 (ready)",
                        safetyNumber = "",
                        rekeyEpoch = 0,
                        strictPostQuantumRequired = s.requirePostQuantum,
                    )
                }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, ec0.ui.models.SessionSecurityUi())
        }

    override fun rotateSessionKeysNow() {
        val h = hub ?: return
        bridgeScope.launch(Dispatchers.IO) {
            val epoch = h.node.rotateAllSessionKeys()
            _rekeyTick.value += 1
            if (epoch != null) {
                h.postStatusNotice("Session keys rotated cleanly — forward-secrecy epoch #$epoch active")
            } else {
                h.postStatusNotice("Connect a paired device first to rotate session keys")
            }
        }
    }

    override fun copySafetyNumber() {
        val sas = sessionSecurity.value.safetyNumber
        if (sas.isBlank()) return
        runCatching {
            val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
            cb.setContents(java.awt.datatransfer.StringSelection(sas), null)
        }
        hub?.postStatusNotice("Safety Number copied: $sas")
    }

    override val universalControlHud: StateFlow<ec0.ui.models.UniversalControlHudUi> =
        if (hub == null) {
            MutableStateFlow(ec0.ui.models.UniversalControlHudUi())
        } else {
            combine(
                hub.universalControlActivePeer,
                settings,
                universalControlBackend,
                connectedPeers,
            ) { peerId, s, backend, peers ->
                val alias = peers.firstOrNull { it.deviceId.equals(peerId, ignoreCase = true) }?.alias
                    ?: peers.firstOrNull { it.connected }?.alias
                    ?: "Paired Phone"
                ec0.ui.models.UniversalControlHudUi(
                    active = peerId != null,
                    peerAlias = alias,
                    edge = s.universalControlEdge,
                    backend = backend,
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, ec0.ui.models.UniversalControlHudUi())
        }

    override fun returnUniversalControlCursor() {
        hub?.returnCursorToLocalDesktop()
    }

    override val pendingOtpUi: StateFlow<ec0.ui.models.PendingOtpUi?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(hub.pendingOtpMeta, hub.pendingOtpExpiresAtMs) { meta, expiresAt ->
                meta?.let { (code, sender) ->
                    ec0.ui.models.PendingOtpUi(
                        code = code,
                        sender = sender.ifBlank { "Verification" },
                        expiresAtMs = expiresAt,
                    )
                }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    override fun dismissPendingOtp() {
        hub?.dismissPendingOtp()
    }

    override val pendingCaptureMode: StateFlow<String?> =
        hub?.pendingCaptureRequest?.map { it?.mode }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, null)
            ?: MutableStateFlow(null)

    override val audioBridgeUi: StateFlow<ec0.ui.models.AudioBridgeUi> =
        if (hub == null) {
            MutableStateFlow(ec0.ui.models.AudioBridgeUi())
        } else {
            combine(
                hub.audioRouteStatus,
                hub.virtualMicActive,
                hub.duckedPlayerName,
            ) { status, mic, ducked ->
                ec0.ui.models.AudioBridgeUi(
                    active = status.active,
                    mode = status.mode,
                    sampleRateHz = status.sampleRateHz,
                    channels = status.channels,
                    virtualMicActive = mic,
                    duckedPlayerName = ducked,
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, ec0.ui.models.AudioBridgeUi())
        }

    override fun dismissBrowserTabHandoff() {
        hub?.dismissBrowserTabHandoff()
    }

    override fun sendCurrentClipboardUrlToPhone() {
        hub?.sendCurrentClipboardUrlToPhone()
    }

    override val screenshotPreview: StateFlow<ec0.ui.models.ScreenshotPreviewUi?> =
        hub?.screenshotPreview?.map { prev ->
            prev?.let {
                ec0.ui.models.ScreenshotPreviewUi(
                    fileName = it.fileName,
                    mime = it.mime,
                    width = it.width,
                    height = it.height,
                    sizeBytes = it.sizeBytes,
                    sourceKind = it.sourceKind,
                    previewBytes = it.previewBytes,
                    savedLocalPath = it.savedLocalPath,
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, null)
            ?: MutableStateFlow(null)

    override fun copyScreenshotPreview() {
        hub?.copyScreenshotPreview()
    }

    override fun saveScreenshotPreview() {
        hub?.saveScreenshotPreview()
    }

    override fun dismissScreenshotPreview() {
        hub?.dismissScreenshotPreview()
    }

    override fun launchPhoneAppWithPreset(packageName: String, preset: String, turnScreenOff: Boolean) {
        val codec = settings.value.mirrorVideoCodec.takeIf { it != "auto" }
        hub?.launchPhoneAppWithPreset(
            packageName = packageName,
            preset = preset,
            turnScreenOff = turnScreenOff,
            videoCodec = codec,
        )
    }

    override val biometricUnlockUi: StateFlow<ec0.ui.models.BiometricUnlockUi> =
        if (hub == null) {
            MutableStateFlow(ec0.ui.models.BiometricUnlockUi())
        } else {
            combine(
                hub.node.biometricUnlockService.awaitingApproval,
                hub.node.biometricUnlockService.lastOutcome,
            ) { awaiting, outcome ->
                ec0.ui.models.BiometricUnlockUi(
                    awaitingPhoneApproval = awaiting != null,
                    pendingDesktopAlias = awaiting?.desktopAlias,
                    pendingAction = awaiting?.action,
                    lastOutcomeText = outcome?.detail,
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, ec0.ui.models.BiometricUnlockUi())
        }

    override fun requestBiometricDesktopUnlock() {
        hub?.requestBiometricDesktopUnlock()
    }

    override val phoneDriveSymlinkPath: StateFlow<String?> =
        hub?.phoneDriveSymlinkPath ?: MutableStateFlow(null)

    override fun openPhoneDriveInFileManager() {
        hub?.openPhoneDriveInFileManager()
    }

    // ---- AI Agent (MCP) Loopback Bridge ----

    private val agentBridgeServer: ec0.desktop.agent.LocalAgentBridgeServer? =
        if (hub == null) {
            null
        } else {
            ec0.desktop.agent.LocalAgentBridgeServer(
                uiBridge = this,
                pushClipboardText = { text ->
                    runCatching {
                        val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                        cb.setContents(java.awt.datatransfer.StringSelection(text), null)
                    }.isSuccess
                },
                reconnectDevices = { targetId ->
                    val targets = if (targetId.isNullOrBlank() || targetId.equals("all", ignoreCase = true)) {
                        hub.pinnedPeers.value.map { it.deviceId }
                    } else {
                        listOf(targetId)
                    }
                    targets.forEach { pid ->
                        bridgeScope.launch(Dispatchers.IO) {
                            runCatching { hub.node.connectToPeer(pid) }
                        }
                    }
                    targets.size
                },
                initialTier = ec0.desktop.agent.AgentPermissionTier.parse(settings.value.mcpPermissionTier),
            ).also { srv ->
                if (settings.value.mcpBridgeEnabled) {
                    runCatching { srv.start() }
                }
            }
        }

    override val mcpBridgeStatus: StateFlow<ec0.ui.models.McpBridgeStatusUi> =
        agentBridgeServer?.status ?: MutableStateFlow(ec0.ui.models.McpBridgeStatusUi())

    override fun setMcpBridgeEnabled(enabled: Boolean) {
        updateSettings { it.copy(mcpBridgeEnabled = enabled) }
        val srv = agentBridgeServer ?: return
        if (enabled) {
            runCatching { srv.start() }
            hub?.postStatusNotice("AI Agent (MCP) bridge listening on 127.0.0.1:${srv.boundPort}")
        } else {
            runCatching { srv.stop() }
            hub?.postStatusNotice("AI Agent (MCP) bridge stopped")
        }
    }

    override fun setMcpPermissionTier(tier: String) {
        val parsed = ec0.desktop.agent.AgentPermissionTier.parse(tier)
        updateSettings { it.copy(mcpPermissionTier = parsed.wireName) }
        agentBridgeServer?.updatePermissionTier(parsed.wireName)
        hub?.postStatusNotice("AI Agent permission tier set to ${parsed.wireName.replace('_', ' ')}")
    }

    override fun copyMcpConfig(client: String) {
        val bin = resolveMcpBinaryPath()
        val snippet = when (client.lowercase()) {
            "claude-code" -> "claude mcp add ec0 -- $bin"
            "codex" -> "[mcp_servers.ec0]\ncommand = \"$bin\"\nargs = []"
            "cursor", "windsurf" -> """
                {
                  "mcpServers": {
                    "ec0": {
                      "command": "$bin",
                      "args": [],
                      "env": {}
                    }
                  }
                }
            """.trimIndent()
            else -> """
                {
                  "mcpServers": {
                    "ec0": {
                      "command": "$bin",
                      "args": []
                    }
                  }
                }
            """.trimIndent()
        }
        copyTextToSystemClipboard(snippet)
        hub?.postStatusNotice("Copied $client MCP config to clipboard")
    }

    override fun copyAgentIntegrationGuide() {
        val guide = """
            # ec0 Ecosystem MCP Tools (Local Post-Quantum Continuity)
            You have access to the `ec0` MCP server controlling the user's paired Linux & Android devices.
            - Always call `ec0_list_devices` first to see which phones/tablets are online and their battery levels.
            - Use `ec0_send_clipboard`, `ec0_handoff_url`, `ec0_send_file`, `ec0_list_remote_files`, `ec0_read_remote_file`, `ec0_list_notifications`, `ec0_set_focus_mode`, `ec0_media_control`, `ec0_camera_control`, `ec0_screen_mirror_control`, and `ec0_ring_device`.
            - Pass `"target": "all"` (or `"device_id": "all"`) to fan out across all connected devices simultaneously.
            - Ask for user confirmation before sending SMS (`ec0_send_sms`), replying to notifications (`ec0_reply_notification`), injecting touch input (`ec0_remote_input`), or revoking a device (`ec0_revoke_device`).
        """.trimIndent()
        copyTextToSystemClipboard(guide)
        hub?.postStatusNotice("Copied AI Agent integration prompt to clipboard")
    }

    fun closeAgentBridge() {
        runCatching { agentBridgeServer?.close() }
    }

    private fun resolveMcpBinaryPath(): String {
        val candidates = listOf(
            File("/opt/ec0/lib/app/resources/ec0-mcp"),
            File("/usr/local/bin/ec0-mcp"),
            File(System.getProperty("user.home", "."), ".local/bin/ec0-mcp"),
        )
        return candidates.firstOrNull { it.exists() && it.canExecute() }?.absolutePath ?: "ec0-mcp"
    }

    private fun copyTextToSystemClipboard(text: String) {
        runCatching {
            val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
            cb.setContents(java.awt.datatransfer.StringSelection(text), null)
        }
    }
}
