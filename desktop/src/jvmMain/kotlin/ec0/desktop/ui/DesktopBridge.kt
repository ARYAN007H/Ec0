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
import ec0.core.engine.protocol.ClipboardContentKind
import ec0.core.engine.protocol.ClipboardSmartDetector
import ec0.core.engine.protocol.MediaPlaybackState
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.desktop.continuity.ContinuityHubController
import ec0.desktop.state.AppState
import ec0.ui.models.ActiveCallUi
import ec0.ui.models.AndroidAppUi
import ec0.ui.models.AudioBridgeUi
import ec0.ui.models.BiometricUnlockUi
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
import ec0.ui.models.McpBridgeStatusUi
import ec0.ui.models.MediaSessionUi
import ec0.ui.models.NotificationItem
import ec0.ui.models.PairedPeerInfo
import ec0.ui.models.PairingQr
import ec0.ui.models.PeerLinkState
import ec0.ui.models.PeerManagementBridge
import ec0.ui.models.PendingOtpUi
import ec0.ui.models.ScreenshotPreviewUi
import ec0.ui.models.SessionSecurityUi
import ec0.ui.models.SettingsState
import ec0.ui.models.SetupCheckItem
import ec0.ui.models.SmartConnectPairingQr
import ec0.ui.models.SmsThreadUi
import ec0.ui.models.TransferItem
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import ec0.ui.models.UniversalControlHudUi
import ec0.ui.models.VfsBrowseState
import ec0.ui.models.VfsEntry
import ec0.ui.models.computeTileRegistry
import java.io.File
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

class DesktopBridge(
    private val appState: AppState,
    private val hub: ContinuityHubController? = null,
    private val smartConnectWsPort: Int? = null,
    uiScope: CoroutineScope? = null,
) : UiBridge {
    internal val appStateRef: AppState get() = appState
    internal val hubRef: ContinuityHubController? get() = hub
    internal val smartConnectWsPortRef: Int? get() = smartConnectWsPort

    internal val bridgeScope: CoroutineScope =
        uiScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val devices: StateFlow<List<UiDevice>> = appState.devices
    override val transfers: StateFlow<List<TransferItem>> = buildTransferQueueFlow()
    override val settings: StateFlow<SettingsState> = appState.settings
    override val scanning: StateFlow<Boolean> = appState.scanning

    override val canRingPhone: Boolean get() = hub != null
    override val canLockPc: Boolean get() = false
    override val hasUsbTunnelControl: Boolean get() = hub != null
    override val hasDesktopIntegration: Boolean get() = true

    private val _smartConnectPairingQr: MutableStateFlow<SmartConnectPairingQr?> = MutableStateFlow(
        buildSmartConnectPairingQrImpl(),
    )
    override val smartConnectPairingQr: StateFlow<SmartConnectPairingQr?> = _smartConnectPairingQr.asStateFlow()

    override val pairingQr: StateFlow<PairingQr?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(hub.pairingQrUri, hub.pairingQrMatrix) { uri, matrix ->
                matrix?.let { PairingQr(uri, it.size, it.toRowMajorList()) }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    override val trustedPeerCount: StateFlow<Int> =
        hub?.pinnedPeers?.map { it.size }?.stateIn(bridgeScope, SharingStarted.Eagerly, 0)
            ?: MutableStateFlow(0)

    override val selectedPeerDeviceId: StateFlow<String?> =
        hub?.selectedPeerDeviceId ?: MutableStateFlow(null)

    override fun selectActivePeer(deviceId: String) {
        hub?.selectActivePeer(deviceId)
    }

    override fun refreshPairingQr() {
        hub?.refreshPairingQr()
    }

    override val statusBanner: StateFlow<String?> =
        hub?.statusBanner?.map { it.takeIf { s -> s.isNotBlank() } }?.stateIn(bridgeScope, SharingStarted.Eagerly, null)
            ?: MutableStateFlow(null)

    override fun clearStatusBanner() {
        hub?.clearStatusBanner()
    }

    override val connectedPeers: StateFlow<List<ConnectedPeerSummary>> = buildConnectedPeersFlow()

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

            override fun unpair(deviceId: String) = h.unpairPeer(deviceId)
            override fun setCapability(deviceId: String, wireName: String, granted: Boolean) =
                h.setPeerCapability(deviceId, wireName, granted)
        }
    }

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
            CallActionCommand(callId = callId, action = action, smsReplyText = smsText?.takeIf { it.isNotBlank() })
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

    override val setupChecks: StateFlow<List<SetupCheckItem>> = buildDesktopSetupChecksFlow()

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
        if (ok) appState.updateSettings { it.copy(autostartOnLogin = enabled) }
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
        hub?.hotspotStatus?.map { st -> st.ssid?.takeIf { st.enabled && it.isNotBlank() } }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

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
        val safeFiles = files.filter { it.exists() && !it.isHidden }.take(MAX_DROPPED_FILES)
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
                (remote ?: local)?.let {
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

    override val findMyRinging: StateFlow<Boolean> = hub?.findMyRinging ?: MutableStateFlow(false)

    override val usbTunnelActive: StateFlow<Boolean> =
        hub?.usbTunnelStatus?.map { it != null }?.stateIn(bridgeScope, SharingStarted.Eagerly, false)
            ?: MutableStateFlow(false)

    override val remoteHandoffUrl: StateFlow<String?> =
        hub?.remoteHandoffActivity?.map { it?.url }?.stateIn(bridgeScope, SharingStarted.Eagerly, null)
            ?: MutableStateFlow(null)

    override fun startScreenMirror() {
        val s = appState.settings.value
        hub?.startScreenMirror(
            host = mirrorHostImpl(),
            maxFps = s.mirrorMaxFps,
            bitrateKbps = s.mirrorBitrateMbps * 1_000,
            audioEnabled = s.mirrorAudio,
            turnScreenOff = s.mirrorTurnScreenOff,
        )
    }

    override fun stopScreenMirror() { hub?.stopScreenMirror() }

    override fun startCamera() {
        val s = appState.settings.value
        hub?.startContinuityCamera(
            host = mirrorHostImpl(),
            resolution = s.cameraResolution,
            fps = s.cameraFps,
            codec = s.cameraCodec,
            frontCamera = _cameraFront.value,
        )
    }

    override fun stopCamera() { hub?.stopContinuityCamera() }

    override fun switchCameraLens() {
        _cameraFront.value = !_cameraFront.value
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

    override fun setCameraExposure(ev: Int) {
        hub?.sendCameraControl(CamDroidControlCommand.SetExposure(ev.coerceIn(-4, 4)))
    }

    override fun setCameraTargetFps(fps: Int) {
        val clamped = if (fps in setOf(15, 24, 30, 60)) fps else appState.settings.value.cameraFps
        updateSettings { it.copy(cameraFps = clamped) }
    }

    override fun toggleVirtualMic() { hub?.toggleVirtualMic() }
    override fun setAutoSyncClipboard(enabled: Boolean) { hub?.setAutoSyncClipboard(enabled) }
    override fun pushClipboardNow() { hub?.syncLocalClipboardNow() }
    override fun sendNotificationReply(id: String, text: String) { hub?.sendNotificationReply(id, text = text) }
    override fun dismissNotification(id: String) { hub?.dismissNotification(id) }
    override fun copyOtpCode(code: String) { hub?.copyExtractedOtpCode(code) }
    override fun sendMediaControl(action: String, volumePct: Int?) { hub?.sendMediaControl(action, volumePct) }
    override fun triggerFindMyPhone(start: Boolean) { hub?.triggerFindMyPhone(start) }

    override fun toggleUsbTunnel() {
        val h = hub ?: return
        if (h.usbTunnelStatus.value != null) h.tearDownUsbTunnel() else h.probeAndConnectUsbTunnel()
    }

    override fun openRemoteHandoff() { hub?.openRemoteHandoffOnLinux() }
    override fun dismissRemoteHandoff() { hub?.dismissRemoteHandoff() }
    override fun sendHandoffUrl(url: String) { hub?.sendUrlHandoffToPhone(url) }
    override fun installDesktopIntegration() { hub?.installLinuxAirDropIntegration() }

    internal val _v4l2Preflight = MutableStateFlow<String?>(null)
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
        hub?.peerPresence?.map { presence ->
            computeTileRegistry(
                peerCapabilities = presence.mapValues { (_, beacon) -> beacon.capabilities.map { it.wireName }.toSet() },
                localSupport = localTileSupport.map { it.wireName }.toSet(),
                onlineByDevice = presence.keys.associateWith { true },
            )
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override fun startMirrorFor(deviceId: String) {
        if (deviceId.isNotBlank()) hub?.selectActivePeer(deviceId)
        val s = appState.settings.value
        hub?.startScreenMirror(
            host = mirrorHostForImpl(deviceId),
            maxFps = s.mirrorMaxFps,
            bitrateKbps = s.mirrorBitrateMbps * 1_000,
            audioEnabled = s.mirrorAudio,
            turnScreenOff = s.mirrorTurnScreenOff,
        )
    }

    override fun pairWirelessAdb(hostPort: String, pairingCode: String) { hub?.pairWirelessAdb(hostPort, pairingCode) }

    override fun startCameraFor(deviceId: String) {
        if (deviceId.isNotBlank()) hub?.selectActivePeer(deviceId)
        val s = appState.settings.value
        hub?.startContinuityCamera(
            host = mirrorHostForImpl(deviceId),
            resolution = s.cameraResolution,
            fps = s.cameraFps,
            codec = s.cameraCodec,
            frontCamera = _cameraFront.value,
        )
    }

    internal val vfsDesktopService = ec0.core.engine.services.VfsDesktopService(
        destinationDir = java.nio.file.Path.of(
            appState.settings.value.downloadDir.takeIf { it.isNotBlank() }
                ?: (System.getProperty("user.home") + "/Downloads"),
        ),
    )

    init {
        ec0.engine.api.Ec0EngineRegistry.register(ec0.core.engine.CoreHybridEngineProvider)
        val hubNode = hub?.node
        if (hubNode != null) {
            hubNode.controlEnvelopeInterceptor = { _, envelope -> vfsDesktopService.handleControlEnvelope(envelope) }
            hub.webDavDataSourceProvider = { buildAwaitableWebDavDataSourceImpl() }
        }
        bridgeScope.launch {
            while (isActive) {
                delay(120_000L)
                runCatching {
                    hub?.node?.smartConnectCoordinator?.rotateNonceIdAndInviteToken()
                    _smartConnectPairingQr.value = buildSmartConnectPairingQrImpl()
                }
            }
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
                    VfsEntry(dto.name, dto.isDir, dto.size, dto.thumbB64, dto.mimeHint)
                }.orEmpty(),
                error = err,
                lastDownloadedPath = savedPath,
                lastUploadedPath = uploadedPath,
            )
        }
    }.stateIn(bridgeScope, SharingStarted.Eagerly, null)

    override fun vfsDownload(path: String) = vfsDownloadImpl(path)
    override fun vfsUpload(remoteDirPath: String, fileRef: Any) = vfsUploadImpl(remoteDirPath, fileRef)
    override fun vfsBrowse(path: String) = vfsBrowseImpl(path)
    override fun setupV4l2Loopback() = setupV4l2LoopbackImpl()

    override val capabilities: Capabilities
        get() = Capabilities(
            canReceive = true,
            clipboardSync = clipboardSyncEnabled.value,
            notifications = notificationRelayEnabled.value,
            photoSync = hub != null,
            remoteInput = true,
        )

    override val clipboardSyncEnabled: StateFlow<Boolean> get() = hub?.autoSyncClipboard ?: MutableStateFlow(true)
    override fun setClipboardSyncEnabled(enabled: Boolean) { hub?.setAutoSyncClipboard(enabled) }
    override val notificationRelayEnabled: StateFlow<Boolean> get() = hub?.forwardNotificationsToDesktop ?: MutableStateFlow(true)
    override fun setNotificationRelayEnabled(enabled: Boolean) { hub?.setForwardNotificationsToDesktop(enabled) }
    override fun startScan() = appState.startScan()

    override fun cancelTransfer(id: String) {
        if (id.startsWith("ec0:")) hub?.cancelFileTransfer(id.removePrefix("ec0:")) else appState.cancelTransfer(id)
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

    override fun sendFile(fileRef: Any, device: UiDevice) {
        val files = extractFilesFromRef(fileRef)
        if (files.isEmpty()) return
        val pairedId = resolveLivePairedDeviceIdImpl(device)
        if (pairedId != null && hub != null) {
            hub.sendFilesToConnectedPeers(files, targetDeviceId = pairedId)
            return
        }
        for (file in files) appState.sendFile(file, device)
    }

    override fun sendFileToPairedPeer(fileRef: Any, deviceId: String) {
        val files = extractFilesFromRef(fileRef)
        if (files.isEmpty()) return
        hub?.sendFilesToConnectedPeers(files, targetDeviceId = deviceId)
    }

    override val audioSinkActive: StateFlow<Boolean> =
        hub?.audioRouteStatus?.map { it.active && it.mode == "media_sink" }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, false) ?: MutableStateFlow(false)

    override val callAudioOnPc: StateFlow<Boolean> =
        hub?.audioRouteStatus?.map { it.active && it.mode == "call_duplex" }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, false) ?: MutableStateFlow(false)

    override fun togglePhoneAudioSink() { hub?.togglePhoneAudioSink() }
    override fun toggleCallAudioHandoff() { hub?.toggleCallAudioHandoff() }
    override fun requestPhoneCapture(mode: String) { hub?.requestPhoneCapture(mode) }
    override fun cancelPhoneCapture() { hub?.cancelPhoneCapture() }

    override val webDavMountUrl: StateFlow<String?> = hub?.webDavMountUrl ?: MutableStateFlow(null)

    override fun toggleWebDavPhoneMount() {
        val h = hub ?: return
        if (h.webDavMountUrl.value != null) {
            h.stopWebDavPhoneMount()
        } else {
            h.startWebDavPhoneMount(buildAwaitableWebDavDataSourceImpl())
            runCatching { vfsBrowse("/") }
        }
    }

    override val sidecarActive: StateFlow<Boolean> = hub?.sidecarActive ?: MutableStateFlow(false)
    override fun toggleSidecarDisplay() { hub?.toggleSidecarDisplay() }

    override val smsThreads: StateFlow<List<SmsThreadUi>> =
        hub?.smsThreads?.map { list ->
            list.map { t ->
                SmsThreadUi(t.threadId, t.address, t.contactName.ifBlank { t.address }, t.latestBody, t.latestTimestampMs, t.messages.size)
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override val pendingOtpCode: StateFlow<String?> = hub?.pendingOtpCode ?: MutableStateFlow(null)
    override fun requestSmsSync() { hub?.requestSmsSync() }
    override fun sendSmsMessage(address: String, body: String) { hub?.sendSmsMessage(address, body) }
    override fun autoTypeLatestOtp() { hub?.autoTypeLatestOtp() }

    override val focusMode: StateFlow<String> =
        hub?.focusState?.map { it.mode }?.stateIn(bridgeScope, SharingStarted.Eagerly, "off")
            ?: MutableStateFlow("off")

    override val meetingAutoFocusEnabled: StateFlow<Boolean> = hub?.meetingAutoFocusEnabled ?: MutableStateFlow(true)
    override fun setFocusMode(mode: String) { hub?.setFocusMode(mode) }
    override fun setMeetingAutoFocusEnabled(enabled: Boolean) { hub?.setMeetingAutoFocusEnabled(enabled) }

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

    override fun openActiveBrowserTabHandoff() { hub?.openActiveRemoteBrowserTab() }

    override val wifiDirectTurboActive: StateFlow<Boolean> = hub?.wifiDirectTurboActive ?: MutableStateFlow(false)
    override fun toggleWifiDirectTurbo() { hub?.toggleWifiDirectTurbo() }

    override val cameraEffects: StateFlow<CameraEffectsUi> =
        hub?.cameraStudioEffects?.map { fx ->
            CameraEffectsUi(fx.centerStage, fx.portraitBlur, fx.deskView, fx.hwDecodePreference, fx.targetBitrateKbps)
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, CameraEffectsUi()) ?: MutableStateFlow(CameraEffectsUi())

    override fun toggleCameraCenterStage() { hub?.updateCameraStudioEffects { it.copy(centerStage = !it.centerStage) } }
    override fun toggleCameraPortraitBlur() { hub?.updateCameraStudioEffects { it.copy(portraitBlur = !it.portraitBlur) } }
    override fun toggleCameraDeskView() { hub?.updateCameraStudioEffects { it.copy(deskView = !it.deskView) } }

    override val clipboardShelf: StateFlow<List<ClipboardShelfItemUi>> =
        hub?.clipboardShelfEntries?.map { entries ->
            entries.map { e ->
                val rawText = e.fullText ?: e.previewText
                val nativeClass = ec0.core.engine.nativebridge.RustCoreBridge.classifyClipboard(rawText, e.mime)
                val effectiveSensitive = e.isSensitive || (nativeClass?.second == true)
                val detected = ClipboardSmartDetector.detect(
                    rawText = rawText,
                    isSensitive = effectiveSensitive,
                    mime = e.mime,
                )
                val effectiveKind = resolveClipboardSmartKind(detected.kind, nativeClass)
                ClipboardShelfItemUi(
                    id = e.id,
                    preview = e.previewText,
                    mime = e.mime,
                    sourceDevice = e.sourceAlias,
                    pinned = e.pinned,
                    sensitive = effectiveSensitive,
                    timestampMs = e.createdAtMs,
                    imageBytesB64 = e.imageBytesB64,
                    smartKind = effectiveKind,
                    smartValue = detected.extractedValue.takeIf { it.isNotBlank() },
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override val clipboardToast: StateFlow<ClipboardToastUi?> =
        hub?.clipboardToast?.map { ev -> ev?.let { ClipboardToastUi(it.id, it.message, it.canUndo) } }
            ?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    override fun toggleClipboardPin(entryId: String) { hub?.toggleClipboardShelfPin(entryId) }
    override fun removeClipboardEntry(entryId: String): Boolean = hub?.removeClipboardShelfEntry(entryId) ?: false
    override fun purgeExpiredClipboard(): Int = hub?.purgeExpiredClipboardEntries() ?: 0
    override fun copyClipboardShelfEntry(entryId: String) { hub?.copyClipboardShelfEntry(entryId) }
    override fun undoLastRemoteClipboard() { hub?.undoLastRemoteClipboard() }
    override fun dismissClipboardToast() { hub?.dismissClipboardToast() }

    override val nativeEngineLabel: StateFlow<String> =
        MutableStateFlow(ec0.core.engine.nativebridge.RustCoreBridge.engineBackendLabel)

    override val keystoreBackendLabel: StateFlow<String> =
        hub?.keySealerBackend?.map { it.displayName }?.stateIn(bridgeScope, SharingStarted.Eagerly, "Local 0600 Key File")
            ?: MutableStateFlow("Local 0600 Key File")

    override val diagnosticChecks: StateFlow<List<DiagnosticCheckUi>> =
        hub?.diagnosticChecks?.map { list ->
            list.map { c -> DiagnosticCheckUi(c.id, c.title, c.severity.name, c.summary, c.fixHint) }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, emptyList()) ?: MutableStateFlow(emptyList())

    override fun runHealthDiagnostics() { hub?.runHealthDiagnostics() }
    override fun exportRedactedSupportBundle() { hub?.exportRedactedSupportBundle() }

    override val embeddedMirrorFrame: StateFlow<ByteArray?> = hub?.embeddedMirrorFrame ?: MutableStateFlow(null)
    override val embeddedMirrorActive: StateFlow<Boolean> = hub?.embeddedMirrorActive ?: MutableStateFlow(false)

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
            ec0.core.engine.protocol.PhoneTouchCommand(action, xPermille, yPermille, endXPermille, endYPermille, durationMs, text),
        )
    }

    override fun saveMirrorScreenshot() { hub?.saveMirrorScreenshot() }
    override val mirrorPoppedOut: StateFlow<Boolean> = hub?.mirrorPoppedOut ?: MutableStateFlow(false)
    override fun setMirrorPoppedOut(poppedOut: Boolean) { hub?.setMirrorPoppedOut(poppedOut) }
    override fun popOutMirrorWindow() { hub?.popOutMirrorWindow() }

    override val adbReadyForAppStreaming: StateFlow<Boolean> =
        hub?.let { h ->
            combine(h.usbTunnelStatus, h.linuxCapabilities) { tunnel, caps ->
                tunnel != null || (caps.hasAdb && runCatching {
                    h.node.scrcpyCoordinator.adbDevicesList().lineSequence().any { line ->
                        line.endsWith("\tdevice") || line.contains("\tdevice")
                    }
                }.getOrDefault(false))
            }.stateIn(bridgeScope, SharingStarted.Eagerly, false)
        } ?: MutableStateFlow(false)

    // Linux desktop does not currently join Android Wi-Fi Direct P2P groups (BUG-12);
    // keep hidden/gated until native Linux P2P GO/client support is implemented.
    override val peerSupportsWifiDirect: StateFlow<Boolean> = MutableStateFlow(false)

    override val commandPaletteTrigger: StateFlow<Long> = hub?.commandPaletteTrigger ?: MutableStateFlow(0L)
    override val outboxPendingCount: StateFlow<Int> = hub?.outboxPendingCount ?: MutableStateFlow(0)

    override val universalControlBackend: StateFlow<String> =
        hub?.linuxCapabilities?.map { caps ->
            if (!System.getenv("HYPRLAND_INSTANCE_SIGNATURE").isNullOrBlank()) {
                "Hyprland Edge Polling"
            } else {
                caps.universalControlBackendLabel
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, "Pointer Edge Watcher")
            ?: MutableStateFlow("Pointer Edge Watcher")

    override val updateStatusText: StateFlow<String?> = hub?.updateStatusText ?: MutableStateFlow(null)
    override fun checkForUpdates() { hub?.checkForUpdates() }

    override val mutedNotificationApps: StateFlow<Set<String>> = hub?.mutedNotificationPackages ?: MutableStateFlow(emptySet())
    override fun muteNotificationApp(packageName: String) { hub?.muteNotificationPackage(packageName) }
    override fun snoozeNotificationApp(packageName: String, minutes: Int) { hub?.snoozeNotificationPackage(packageName, minutes) }
    override fun unmuteNotificationApp(packageName: String) { hub?.unmuteNotificationPackage(packageName) }
    override fun clearUnpinnedClipboard() { hub?.clearUnpinnedClipboard() }

    private val _rekeyTick = MutableStateFlow(0)

    override val sessionSecurity: StateFlow<SessionSecurityUi> =
        if (hub == null) {
            settings.map { s -> SessionSecurityUi(strictPostQuantumRequired = s.requirePostQuantum) }
                .stateIn(bridgeScope, SharingStarted.Eagerly, SessionSecurityUi())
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
                    SessionSecurityUi(
                        connected = true,
                        postQuantumActive = session.isPostQuantum,
                        cipherSuite = session.cipherSuiteLabel,
                        safetyNumber = ec0.core.engine.HkdfSha256.computeIdentitySafetyNumber(
                            localPubRaw32 = hub.localIdentity.publicKeyRaw,
                            peerPubRaw32 = session.peerPublicKeyRaw,
                        ),
                        rekeyEpoch = session.rekeyEpoch,
                        strictPostQuantumRequired = s.requirePostQuantum,
                    )
                } else {
                    SessionSecurityUi(
                        connected = false,
                        postQuantumActive = false,
                        cipherSuite = "ML-KEM-768 + X25519 · ChaCha20-Poly1305 (ready)",
                        safetyNumber = "",
                        rekeyEpoch = 0,
                        strictPostQuantumRequired = s.requirePostQuantum,
                    )
                }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, SessionSecurityUi())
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
        DesktopMcpHelper.copyTextToSystemClipboard(sas)
        hub?.postStatusNotice("Safety Number copied: $sas")
    }

    override val universalControlHud: StateFlow<UniversalControlHudUi> =
        if (hub == null) {
            MutableStateFlow(UniversalControlHudUi())
        } else {
            combine(hub.universalControlActivePeer, settings, universalControlBackend, connectedPeers) { peerId, s, backend, peers ->
                val alias = peers.firstOrNull { it.deviceId.equals(peerId, ignoreCase = true) }?.alias
                    ?: peers.firstOrNull { it.connected }?.alias
                    ?: "Paired Phone"
                UniversalControlHudUi(active = peerId != null, peerAlias = alias, edge = s.universalControlEdge, backend = backend)
            }.stateIn(bridgeScope, SharingStarted.Eagerly, UniversalControlHudUi())
        }

    override fun returnUniversalControlCursor() { hub?.returnCursorToLocalDesktop() }

    override val pendingOtpUi: StateFlow<PendingOtpUi?> =
        if (hub == null) {
            MutableStateFlow(null)
        } else {
            combine(hub.pendingOtpMeta, hub.pendingOtpExpiresAtMs) { meta, expiresAt ->
                meta?.let { (code, sender) -> PendingOtpUi(code, sender.ifBlank { "Verification" }, expiresAt) }
            }.stateIn(bridgeScope, SharingStarted.Eagerly, null)
        }

    override fun dismissPendingOtp() { hub?.dismissPendingOtp() }

    override val pendingCaptureMode: StateFlow<String?> =
        hub?.pendingCaptureRequest?.map { it?.mode }?.stateIn(bridgeScope, SharingStarted.Eagerly, null)
            ?: MutableStateFlow(null)

    override val audioBridgeUi: StateFlow<AudioBridgeUi> =
        if (hub == null) {
            MutableStateFlow(AudioBridgeUi())
        } else {
            combine(hub.audioRouteStatus, hub.virtualMicActive, hub.duckedPlayerName) { status, mic, ducked ->
                AudioBridgeUi(status.active, status.mode, status.sampleRateHz, status.channels, mic, ducked)
            }.stateIn(bridgeScope, SharingStarted.Eagerly, AudioBridgeUi())
        }

    override fun dismissBrowserTabHandoff() { hub?.dismissBrowserTabHandoff() }
    override fun sendCurrentClipboardUrlToPhone() { hub?.sendCurrentClipboardUrlToPhone() }

    override val screenshotPreview: StateFlow<ScreenshotPreviewUi?> =
        hub?.screenshotPreview?.map { prev ->
            prev?.let {
                ScreenshotPreviewUi(
                    it.fileName,
                    it.mime,
                    it.width,
                    it.height,
                    it.sizeBytes,
                    it.sourceKind,
                    it.previewBytes,
                    it.savedLocalPath,
                )
            }
        }?.stateIn(bridgeScope, SharingStarted.Eagerly, null) ?: MutableStateFlow(null)

    override fun copyScreenshotPreview() { hub?.copyScreenshotPreview() }
    override fun saveScreenshotPreview() { hub?.saveScreenshotPreview() }
    override fun dismissScreenshotPreview() { hub?.dismissScreenshotPreview() }

    override fun launchPhoneAppWithPreset(packageName: String, preset: String, turnScreenOff: Boolean) {
        val codec = settings.value.mirrorVideoCodec.takeIf { it != "auto" }
        hub?.launchPhoneAppWithPreset(packageName, preset, turnScreenOff, videoCodec = codec)
    }

    override val biometricUnlockUi: StateFlow<BiometricUnlockUi> =
        if (hub == null) {
            MutableStateFlow(BiometricUnlockUi())
        } else {
            combine(
                hub.node.biometricUnlockService.awaitingApproval,
                hub.node.biometricUnlockService.lastOutcome,
            ) { awaiting, outcome ->
                BiometricUnlockUi(
                    awaitingPhoneApproval = awaiting != null,
                    pendingDesktopAlias = awaiting?.desktopAlias,
                    pendingAction = awaiting?.action,
                    lastOutcomeText = outcome?.detail,
                )
            }.stateIn(bridgeScope, SharingStarted.Eagerly, BiometricUnlockUi())
        }

    override fun requestBiometricDesktopUnlock() { hub?.requestBiometricDesktopUnlock() }
    override val phoneDriveSymlinkPath: StateFlow<String?> = hub?.phoneDriveSymlinkPath ?: MutableStateFlow(null)
    override fun openPhoneDriveInFileManager() { hub?.openPhoneDriveInFileManager() }

    private val agentBridgeServer = createAgentBridgeServerImpl()

    override val mcpBridgeStatus: StateFlow<McpBridgeStatusUi> =
        agentBridgeServer?.status ?: MutableStateFlow(McpBridgeStatusUi())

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
        DesktopMcpHelper.copyTextToSystemClipboard(DesktopMcpHelper.buildMcpConfigSnippet(client))
        hub?.postStatusNotice("Copied $client MCP config to clipboard")
    }

    override fun copyAgentIntegrationGuide() {
        DesktopMcpHelper.copyTextToSystemClipboard(DesktopMcpHelper.AGENT_INTEGRATION_GUIDE)
        hub?.postStatusNotice("Copied AI Agent integration prompt to clipboard")
    }

    fun closeAgentBridge() {
        runCatching { agentBridgeServer?.close() }
    }
}

/**
 * Resolves the display smart-kind badge using Kotlin detection with Rust classification refinement
 * whenever Kotlin falls back to generic [ClipboardContentKind.TEXT].
 */
internal fun resolveClipboardSmartKind(
    detectedKind: ClipboardContentKind,
    nativeClass: Pair<String, Boolean>?,
): String = if (detectedKind == ClipboardContentKind.TEXT && nativeClass != null && nativeClass.first != "text") {
    nativeClass.first.uppercase()
} else {
    detectedKind.name
}
