/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Desktop Continuity Hub Controller (`ec0.desktop.continuity`):
 *   - Connects `Ec0EngineNode` + `EncryptedIdentityStore` + `PersistentPinStore`
 *     + `QrCodeMatrix` + `LinuxClipboardBridge` (with 30s ephemeral secret auto-scrub)
 *     + `LinuxNotificationBridge` + `DesktopNotificationMonitor` (bidirectional notifications)
 *     + `LinuxEnvironmentProbe` + `AdaptiveLinuxInputSink` (persistent uinput daemon + fallback)
 *     + `ContinuityCameraCoordinator` (V4L2 webcam) + `ContinuityVirtualMicBridge`
 *     + `UsbAdbTunnelCoordinator` (Tier-0 USB-C zero-Wi-Fi transport)
 *     + `HandoffAndProximityService` (`xdg-open`, `loginctl lock-session`, `find_my_ring`)
 *     + `LocalDaemonIpcServer` (Dolphin/Nautilus CLI file handoff)
 *     + `TransferThroughputTracker` (EMA `MB/s` + `ETA mm:ss`)
 *     + `ScrcpyMirrorCoordinator` + `UniversalControlService`
 *     + `HotspotAndTelephonyService` + `MediaSessionBridgeService` + `MprisDesktopMediaSource`
 *     + `LinuxDesktopIntegrationGenerator` into reactive Compose `StateFlow`s.
 */
package ec0.desktop.continuity

import ec0.core.engine.DiscoveredCamDroidService
import ec0.core.engine.Ec0EngineNode
import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineConnectionState
import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineIdentity
import ec0.core.engine.PeerInfo
import ec0.core.engine.QrCodeMatrix
import ec0.core.engine.crypto.Ed25519KeyPair
import ec0.core.engine.crypto.EncryptedIdentityStore
import ec0.core.engine.crypto.PersistentPinStore
import ec0.core.engine.crypto.PinStore
import ec0.core.engine.crypto.PinnedPeer
import ec0.core.engine.discovery.MulticastMdnsTransport
import ec0.core.engine.linux.AdaptiveLinuxInputSink
import ec0.core.engine.linux.InstalledDesktopFiles
import ec0.core.engine.linux.LinuxAutostartManager
import ec0.core.engine.linux.LinuxBleProximityScanner
import ec0.core.engine.linux.LinuxClipboardBridge
import ec0.core.engine.linux.LinuxDesktopIntegrationGenerator
import ec0.core.engine.linux.LinuxEnvironmentProbe
import ec0.core.engine.linux.LinuxInputInjectionBridge
import ec0.core.engine.linux.LinuxNetworkManagerBridge
import ec0.core.engine.linux.LinuxNotificationBridge
import ec0.core.engine.linux.LinuxScreenEdgeWatcher
import ec0.core.engine.linux.LinuxSystemCapabilities
import ec0.core.engine.linux.ProximityStatusSnapshot
import ec0.core.engine.protocol.AndroidAppInfo
import ec0.core.engine.protocol.BatteryAlertKind
import ec0.core.engine.protocol.BatteryAlertTracker
import ec0.core.engine.protocol.CallActionCommand
import ec0.core.engine.protocol.CallStateInfo
import ec0.core.engine.protocol.LinkQualityEngine
import ec0.core.engine.protocol.LinkQualitySnapshot
import ec0.core.engine.protocol.CamDroidConstants
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraBackend
import ec0.core.engine.protocol.CameraStatusInfo
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.HandoffActivityInfo
import ec0.core.engine.protocol.HotspotStatusInfo
import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaSessionInfo
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.ScreenEdge
import ec0.core.engine.protocol.ScrcpyMirrorStartCommand
import ec0.core.engine.EngineEncoding.decodeBase64Url
import ec0.core.engine.crypto.KeySealerBackend
import ec0.core.engine.crypto.LinuxSecretServiceMasterKeyProvider
import ec0.core.engine.protocol.AudioRouteStatusInfo
import ec0.core.engine.protocol.AudioRoutingProtocol
import ec0.core.engine.protocol.BrowserTabHandoffInfo
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ClipboardShelfEntry
import ec0.core.engine.protocol.ContinuityCaptureProtocol
import ec0.core.engine.protocol.FocusStateInfo
import ec0.core.engine.protocol.FocusSyncProtocol
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.VfsPathGuard
import ec0.core.engine.services.BrowserTabHandoffService
import ec0.core.engine.services.CallMediaDuckingCoordinator
import ec0.core.engine.services.ClipboardToastEvent
import ec0.core.engine.services.ContinuityCameraCoordinator
import ec0.core.engine.services.ContinuityOutboxService
import ec0.core.engine.services.DesktopNotificationMonitor
import ec0.core.engine.services.DiagnosticCheckResult
import ec0.core.engine.services.GitHubReleaseChecker
import ec0.core.engine.services.LocalDaemonIpcServer
import ec0.core.engine.services.MprisDesktopMediaSource
import ec0.core.engine.services.NotificationRelayPolicy
import ec0.core.engine.services.OtpAutoTypeController
import ec0.core.engine.services.ReleaseCheckResult
import ec0.core.engine.services.SmsThreadUiModel
import ec0.core.engine.services.SupportBundleExporter
import ec0.core.engine.services.SystemHealthDiagnosticsRunner
import ec0.core.engine.services.SystemProcessLauncher
import ec0.core.engine.services.TransferProgressSnapshot
import ec0.core.engine.services.TransferSpeedSample
import ec0.core.engine.services.TransferThroughputTracker
import ec0.core.engine.services.TransportTier
import ec0.core.engine.services.UsbTunnelStatus
import ec0.core.engine.services.VfsLoopbackWebDavServer
import ec0.core.engine.services.VfsMountDataSource
import ec0.core.engine.services.resolveMirrorSerial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure mapping (same-commit tested): the desktop's honest beacon capability
 * set — what THIS machine genuinely offers a paired phone. FILE (encrypted
 * sender + receiver), CLIPBOARD (bidirectional sync + 30s sensitive scrub),
 * NOTIFICATION (bidirectional notification relay), INPUT (uinput receiver for
 * remote pointer/keyboard), and MEDIA_CONTROL only when the MPRIS/playerctl
 * transport-control path can actually target a player.
 */
fun desktopBeaconCapabilities(mediaControlSupported: Boolean): Set<EngineCapability> = buildSet {
    add(EngineCapability.FILE)
    add(EngineCapability.CLIPBOARD)
    add(EngineCapability.NOTIFICATION)
    add(EngineCapability.INPUT)
    add(EngineCapability.AUDIO_HANDOFF)
    add(EngineCapability.CAPTURE)
    add(EngineCapability.SIDECAR)
    add(EngineCapability.SMS)
    add(EngineCapability.FOCUS)
    if (mediaControlSupported) {
        add(EngineCapability.MEDIA_CONTROL)
    }
}

class ContinuityHubController(
    private val scope: CoroutineScope,
    val localIdentity: Ed25519KeyPair = loadDefaultDesktopIdentity(),
    val pinStore: PinStore = PersistentPinStore(allowAutoTofuOnUnknownPeer = false),
    val desktopAlias: String = ec0.ui.models.SettingsState().alias,
    val downloadDir: File = File(System.getProperty("user.home", "."), "Downloads"),
    private val clipboardBridge: LinuxClipboardBridge = LinuxClipboardBridge(),
    private val notificationBridge: LinuxNotificationBridge = LinuxNotificationBridge(),
    private val environmentProbe: LinuxEnvironmentProbe = LinuxEnvironmentProbe(),
    inputInjectionBridge: LinuxInputInjectionBridge = LinuxInputInjectionBridge(),
    private val desktopNotifRelayEnabledProvider: () -> Boolean = { false },
    private val desktopNotificationPolicyProvider: () -> NotificationRelayPolicy = { NotificationRelayPolicy.DEFAULT },
    private val peerGrantsFile: File? = File(EncryptedIdentityStore.defaultConfigDir(), "peer_grants.json"),
) : Closeable {

    companion object {
        @Volatile
        private var lastLoadedKeySealerBackend: KeySealerBackend = KeySealerBackend.FILE_0600

        private fun loadDefaultDesktopIdentity(): Ed25519KeyPair {
            val store = EncryptedIdentityStore(
                masterKeyProvider = LinuxSecretServiceMasterKeyProvider(),
            )
            val kp = store.loadOrCreateIdentity()
            lastLoadedKeySealerBackend = store.activeKeySealerBackend
            return kp
        }
    }

    private val adaptiveInputSink = AdaptiveLinuxInputSink(fallbackBridge = inputInjectionBridge)

    /** MPRIS probe + active-player transport bridge (injected launcher, CI-safe). */
    private val mprisMediaSource = MprisDesktopMediaSource()

    /** Active `dbus-monitor` subprocess ref so `close()` terminates it cleanly. */
    private val dbusMonitorProcessRef = AtomicReference<Process?>(null)

    private val _peerCapabilityGrants = MutableStateFlow<Map<String, Set<String>>>(loadPersistedPeerGrants())
    val peerCapabilityGrants: StateFlow<Map<String, Set<String>>> = _peerCapabilityGrants.asStateFlow()

    fun isPeerCapabilityGranted(deviceId: String, wireName: String): Boolean {
        val grants = _peerCapabilityGrants.value[deviceId.lowercase()]
        // Default: paired peers start with remote_input enabled unless explicitly revoked.
        return if (grants == null) wireName == "remote_input" else wireName in grants
    }

    val node: Ec0EngineNode = Ec0EngineNode(
        localIdentity = localIdentity,
        displayName = desktopAlias,
        role = EngineConstants.ROLE_DESKTOP,
        listenPort = EngineConstants.PRIMARY_PORT,
        downloadDir = downloadDir,
        pinStore = pinStore,
        inputEventSink = adaptiveInputSink,
        onRemoteClipboardApplied = { item ->
            val previousLocal = runCatching { clipboardBridge.pollLocalClipboardForChange() }.getOrNull()
            clipboardBridge.applyRemoteClipboardToSystem(item)
            node.clipboardShelfManager.recordItem(
                item = item,
                sourceAlias = "Paired Phone",
                isRemote = true,
                previousLocalClip = previousLocal,
            )
            val sensTag = if (item.isSensitive) " · sensitive (30s auto-scrub)" else ""
            _lastSyncedClipSummary.value =
                "Incoming ${item.mime} · ${item.bytes.size} B$sensTag"
            if (item.isSensitive) {
                scheduleSensitiveClipboardScrub(item.sha256Hex, ttlMs = 30_000L)
            }
        },
        onRemoteMediaControl = { command ->
            handleRemoteMediaControlCommand(command)
        },
        localInputGrantGate = { peerId -> isPeerCapabilityGranted(peerId, "remote_input") },
    )

    val callMediaDuckingCoordinator = CallMediaDuckingCoordinator(
        isMediaPlayingProvider = {
            val session = mprisMediaSource.mediaSession.value
            if (session?.state == ec0.core.engine.protocol.MediaPlaybackState.PLAYING) {
                session.playerName.ifBlank { "default" }
            } else {
                null
            }
        },
        pausePlayer = { _ ->
            handleRemoteMediaControlCommand(MediaControlCommand(action = "pause")) != null
        },
        resumePlayer = { _ ->
            handleRemoteMediaControlCommand(MediaControlCommand(action = "play")) != null
        },
    )

    val otpAutoTypeController = OtpAutoTypeController(
        typeDigits = { digits ->
            val typedViaInput = runCatching {
                adaptiveInputSink.onKeyEvent(
                    InputKeyEvent(action = InputProtocol.KEY_ACTION_COMMIT_TEXT, text = digits),
                )
                true
            }.getOrDefault(false)
            // Always also stage briefly in clipboard so Wayland apps that restrict injection can paste.
            val otpItem = ClipboardItem.text(digits, isSensitive = true)
            clipboardBridge.applyRemoteClipboardToSystem(otpItem, allowSensitive = true)
            scheduleSensitiveClipboardScrub(otpItem.sha256Hex, ttlMs = 15_000L)
            typedViaInput
        },
    )

    private val _keySealerBackend = MutableStateFlow(lastLoadedKeySealerBackend)
    val keySealerBackend: StateFlow<KeySealerBackend> = _keySealerBackend.asStateFlow()

    private val _meetingAutoFocusEnabled = MutableStateFlow(true)
    val meetingAutoFocusEnabled: StateFlow<Boolean> = _meetingAutoFocusEnabled.asStateFlow()

    private val _webDavMountUrl = MutableStateFlow<String?>(null)
    val webDavMountUrl: StateFlow<String?> = _webDavMountUrl.asStateFlow()

    private val _diagnosticChecks = MutableStateFlow<List<DiagnosticCheckResult>>(emptyList())
    val diagnosticChecks: StateFlow<List<DiagnosticCheckResult>> = _diagnosticChecks.asStateFlow()

    private val cameraToggleLock = java.util.concurrent.locks.ReentrantLock()
    private val virtualMicLock = java.util.concurrent.locks.ReentrantLock()
    private val webDavLock = java.util.concurrent.locks.ReentrantLock()

    /** Optional WebDAV data source factory registered by DesktopBridge so CLI `--mount-vfs` works end-to-end. */
    @Volatile
    var webDavDataSourceProvider: (() -> VfsMountDataSource)? = null

    private var webDavMountServer: VfsLoopbackWebDavServer? = null
    private var callDuckingJob: Job? = null
    private var meetingFocusJob: Job? = null
    private var captureWatcherJob: Job? = null

    val throughputTracker = TransferThroughputTracker()
    val autostartManager = LinuxAutostartManager()

    val edgeDragFileHandoff = ec0.core.engine.services.EdgeDragFileHandoffCoordinator(
        activePeerIdProvider = { targetPeerDeviceIds().firstOrNull { node.activeSessionFor(it) != null } },
        onDispatchFiles = { peerId, edge, files ->
            _statusBanner.value = "Edge-drop (${edge.wireName}) sending ${files.size} file(s) to paired phone"
            runCatching { sendFilesToConnectedPeers(files, targetDeviceId = peerId) }
        },
    )

    val screenEdgeWatcher = LinuxScreenEdgeWatcher(
        universalControlService = node.universalControlService,
        activePeerProvider = {
            val peerId = targetPeerDeviceIds().firstOrNull { node.activeSessionFor(it) != null }
                ?: return@LinuxScreenEdgeWatcher null
            peerId to node.activeSessionFor(peerId)
        },
        onRemotePointerDelta = { dx, dy ->
            sendRemotePointerEvent(
                action = InputProtocol.POINTER_ACTION_MOVE,
                dx = dx,
                dy = dy,
                buttonsMask = 0,
            )
        },
        onHandoffChanged = { cmd ->
            _statusBanner.value = if (cmd.action == CursorHandoffCommand.ACTION_ENTER) {
                "Universal Control active on paired phone (${cmd.edge.wireName} edge)"
            } else {
                "Cursor returned to local desktop"
            }
        },
    )

    val bleProximityScanner = LinuxBleProximityScanner(
        stateMachine = ec0.core.engine.protocol.BleProximityStateMachine(
            nearThresholdDbm = -68.0,
            farThresholdDbm = -82.0,
            lockGraceMs = 15_000L,
            emaAlpha = 0.35,
            medianWindowSize = 5,
        ),
        onWalkAwayLock = {
            _statusBanner.value = "Phone moved out of range — locking workstation"
            lockLocalWorkstation()
        },
        onApproachWake = {
            _statusBanner.value = "Paired phone nearby — reconnecting continuity session"
            if (node.activeSessionFor(pinnedPeers.value.firstOrNull()?.deviceId.orEmpty()) == null &&
                pinnedPeers.value.isNotEmpty()
            ) {
                runCatching { startReconnectSupervisor() }
            }
        },
        targetDeviceNameProvider = { pinnedPeers.value.firstOrNull()?.alias },
    )

    private var daemonIpcServer: LocalDaemonIpcServer? = null
    private var desktopNotificationMonitor: DesktopNotificationMonitor? = null
    private var desktopNotifMonitorJob: Job? = null
    private var pairingQrRefreshJob: Job? = null
    private var reconnectJob: Job? = null
    private var presenceBeaconJob: Job? = null
    private var presenceAuthJob: Job? = null
    private var mprisPollJob: Job? = null
    private var clipboardWatchJob: Job? = null
    private var notifForwardJob: Job? = null
    private var scrubJob: Job? = null
    private val forwardedNotifIds = LinkedHashSet<String>()

    private val _linuxCapabilities = MutableStateFlow(
        environmentProbe.probe(CamDroidConstants.DEFAULT_V4L2_DEVICE),
    )
    val linuxCapabilities: StateFlow<LinuxSystemCapabilities> = _linuxCapabilities.asStateFlow()

    private val _pairingQrUri = MutableStateFlow("")
    val pairingQrUri: StateFlow<String> = _pairingQrUri.asStateFlow()

    private val _pairingQrMatrix = MutableStateFlow<QrCodeMatrix?>(null)
    val pairingQrMatrix: StateFlow<QrCodeMatrix?> = _pairingQrMatrix.asStateFlow()

    private val _lastVerifiedSasBadge = MutableStateFlow<String?>(null)
    val lastVerifiedSasBadge: StateFlow<String?> = _lastVerifiedSasBadge.asStateFlow()

    private val _lastSyncedClipSummary = MutableStateFlow("No clipboard items synced yet")
    val lastSyncedClipSummary: StateFlow<String> = _lastSyncedClipSummary.asStateFlow()

    private val _statusBanner = MutableStateFlow("Ready — ec0 Continuity active")
    val statusBanner: StateFlow<String> = _statusBanner.asStateFlow()

    private val _windowVisibilityRequest = MutableStateFlow<Pair<Long, Boolean>?>(null)
    val windowVisibilityRequest: StateFlow<Pair<Long, Boolean>?> = _windowVisibilityRequest.asStateFlow()

    fun requestWindowVisibility(visible: Boolean) {
        _windowVisibilityRequest.value = System.nanoTime() to visible
    }

    fun postStatusNotice(message: String) {
        _statusBanner.value = message
    }

    private val _autoSyncClipboard = MutableStateFlow(true)
    val autoSyncClipboard: StateFlow<Boolean> = _autoSyncClipboard.asStateFlow()

    private val _forwardNotificationsToDesktop = MutableStateFlow(true)
    val forwardNotificationsToDesktop: StateFlow<Boolean> = _forwardNotificationsToDesktop.asStateFlow()

    private val _rekeyEpoch = MutableStateFlow(0)
    val rekeyEpoch: StateFlow<Int> = _rekeyEpoch.asStateFlow()

    private val _linkRttSamplesMs = MutableStateFlow(listOf(4L, 3L, 4L, 3L, 2L, 3L))
    val linkRttSamplesMs: StateFlow<List<Long>> = _linkRttSamplesMs.asStateFlow()

    private val linkQualityEngine = LinkQualityEngine()
    private val _linkQuality = MutableStateFlow(LinkQualitySnapshot())
    val linkQuality: StateFlow<LinkQualitySnapshot> = _linkQuality.asStateFlow()

    private val batteryAlertTracker = BatteryAlertTracker()
    private var batteryAlertJob: Job? = null

    val mutedNotificationPackages: StateFlow<Set<String>> get() = node.notificationRelayService.mutedPackages

    val continuityOutbox: ContinuityOutboxService = ContinuityOutboxService()
    val outboxPendingCount: StateFlow<Int> get() = continuityOutbox.pendingCount

    private val _embeddedMirrorFrame = MutableStateFlow<ByteArray?>(null)
    val embeddedMirrorFrame: StateFlow<ByteArray?> = _embeddedMirrorFrame.asStateFlow()

    private val _embeddedMirrorActive = MutableStateFlow(false)
    val embeddedMirrorActive: StateFlow<Boolean> = _embeddedMirrorActive.asStateFlow()

    private val embeddedMirrorGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    private val _selectedPeerDeviceId = MutableStateFlow<String?>(null)
    val selectedPeerDeviceId: StateFlow<String?> = _selectedPeerDeviceId.asStateFlow()

    fun selectActivePeer(deviceId: String) {
        val clean = deviceId.trim().lowercase().takeIf { it.isNotEmpty() }
        _selectedPeerDeviceId.value = clean
    }

    private val _commandPaletteTrigger = MutableStateFlow(0L)
    val commandPaletteTrigger: StateFlow<Long> = _commandPaletteTrigger.asStateFlow()

    private val _updateStatusText = MutableStateFlow<String?>(null)
    val updateStatusText: StateFlow<String?> = _updateStatusText.asStateFlow()

    @Volatile
    private var lastMirrorFps: Int = 60
    @Volatile
    private var lastMirrorBitrateKbps: Int = 8_000

    val discoveredPeers: StateFlow<List<PeerInfo>> get() = node.discoveredPeers
    val discoveredCamDroidServices: StateFlow<List<DiscoveredCamDroidService>> get() = node.discoveredCamDroidServices
    val pinnedPeers: StateFlow<List<PinnedPeer>> get() = node.pinnedPeers
    val transfers: StateFlow<Map<String, TransferProgressSnapshot>> get() = node.transfers
    val notifications: StateFlow<List<NotificationPostInfo>> get() = node.notifications
    val peerPresence: StateFlow<Map<String, PresenceBeaconInfo>> get() = node.peerPresence
    val peerApps: StateFlow<Map<String, List<AndroidAppInfo>>> get() = node.peerApps
    val proximityStatus: StateFlow<ProximityStatusSnapshot> get() = bleProximityScanner.status
    val cameraStatus: StateFlow<CameraStatusInfo> get() = node.cameraStatus
    val hotspotStatus: StateFlow<HotspotStatusInfo> get() = node.hotspotStatus
    val activeCalls: StateFlow<List<CallStateInfo>> get() = node.activeCalls
    val remoteMediaSession: StateFlow<MediaSessionInfo?> get() = node.remoteMediaSession
    val localMediaSession: StateFlow<MediaSessionInfo?> get() = mprisMediaSource.mediaSession
    val universalControlEdge: StateFlow<ScreenEdge> get() = node.universalControlService.configuredEdge
    val lastCursorHandoff: StateFlow<CursorHandoffCommand?> get() = node.universalControlService.lastHandoffEvent
    val usbTunnelStatus: StateFlow<UsbTunnelStatus?> get() = node.usbTunnelStatus
    val virtualMicActive: StateFlow<Boolean> get() = node.virtualMicBridge.virtualMicActive
    val avDriftMs: StateFlow<Long> get() = node.virtualMicBridge.avDriftMs
    val remoteHandoffActivity: StateFlow<HandoffActivityInfo?> get() = node.remoteHandoffActivity
    val findMyRinging: StateFlow<Boolean> get() = node.handoffAndProximityService.findMyRinging
    val audioRouteStatus: StateFlow<AudioRouteStatusInfo> get() = node.audioHandoffService.status
    val lastPhoneCapture: StateFlow<CaptureResultInfo?> get() = node.continuityCaptureService.lastDeliveredCapture
    val sidecarActive: StateFlow<Boolean> =
        node.sidecarDisplayService.state.map { it.active }.stateIn(scope, SharingStarted.Eagerly, false)
    val smsThreads: StateFlow<List<SmsThreadUiModel>> get() = node.smsInboxService.threads
    val focusState: StateFlow<FocusStateInfo> get() = node.focusSyncService.focusState
    val activeRemoteBrowserTab: StateFlow<BrowserTabHandoffInfo?> get() = node.browserTabHandoffService.activeRemoteTab
    val transportTier: StateFlow<TransportTier> get() = node.transportFailoverCoordinator.activeTier
    val wifiDirectTurboActive: StateFlow<Boolean> get() = node.transportFailoverCoordinator.turboActive
    val clipboardShelfEntries: StateFlow<List<ClipboardShelfEntry>> get() = node.clipboardShelfManager.entries
    val clipboardToast: StateFlow<ClipboardToastEvent?> get() = node.clipboardShelfManager.toastEvent
    val cameraStudioEffects: StateFlow<CameraEffectsCommand> get() = node.cameraStudioEffectsController.effects
    val pendingOtpCode: StateFlow<String?> =
        otpAutoTypeController.pendingOtp.map { it?.first }.stateIn(scope, SharingStarted.Eagerly, null)
    val pendingOtpMeta: StateFlow<Pair<String, String>?> get() = otpAutoTypeController.pendingOtp
    val pendingOtpExpiresAtMs: StateFlow<Long> get() = otpAutoTypeController.pendingOtpExpiresAtMs
    val universalControlActivePeer: StateFlow<String?> get() = node.universalControlService.activeRemotePeerId
    val pendingCaptureRequest: StateFlow<ec0.core.engine.services.PendingCaptureRequest?>
        get() = node.continuityCaptureService.activePendingRequest

    private val _duckedPlayerName = MutableStateFlow<String?>(null)
    val duckedPlayerName: StateFlow<String?> = _duckedPlayerName.asStateFlow()

    private val _phoneDriveSymlinkPath = MutableStateFlow<String?>(null)
    val phoneDriveSymlinkPath: StateFlow<String?> = _phoneDriveSymlinkPath.asStateFlow()

    data class DesktopScreenshotPreview(
        val fileName: String,
        val mime: String,
        val width: Int,
        val height: Int,
        val sizeBytes: Long,
        val sourceKind: String,
        val previewBytes: ByteArray,
        val savedLocalPath: String? = null,
    )

    private val _screenshotPreview = MutableStateFlow<DesktopScreenshotPreview?>(null)
    val screenshotPreview: StateFlow<DesktopScreenshotPreview?> = _screenshotPreview.asStateFlow()

    fun start(startMdns: Boolean = true) {
        node.startServer(startMdns = startMdns)
        node.diagnosticRingBuffer.record("INFO", "hub", "Continuity hub started on port ${node.boundServerPort}")
        runCatching {
            val ipc = LocalDaemonIpcServer(
                onSendFilesRequested = { files -> sendFilesToConnectedPeers(files) },
                onCommandRequested = { cmd, payload -> handleDaemonIpcCommand(cmd, payload) },
            )
            ipc.start()
            daemonIpcServer = ipc
        }
        refreshPairingQr()
        refreshLinuxCapabilities()
        startClipboardWatchLoop()
        startNotificationForwardLoop()
        startDesktopNotificationRelayMonitor()
        startPairingQrRefreshLoop()
        startReconnectSupervisor()
        startPresenceBeaconLoop()
        startMprisBroadcastLoop()
        startCallDuckingAndCaptureLoops()
        startMeetingAutoFocusLoop()
    }

    fun refreshLinuxCapabilities() {
        _linuxCapabilities.value = environmentProbe.probe(CamDroidConstants.DEFAULT_V4L2_DEVICE)
    }

    fun refreshPairingQr() {
        val qr = node.generatePairingQr(
            ips = MulticastMdnsTransport.detectLocalIpv4Addresses().ifEmpty { listOf("127.0.0.1") },
        )
        val uri = qr.toUri()
        _pairingQrUri.value = uri
        _pairingQrMatrix.value = runCatching { QrCodeMatrix.encodeText(uri) }.getOrNull()
    }

    private var pairingQrPeerObserverJob: Job? = null

    private fun startPairingQrRefreshLoop() {
        pairingQrRefreshJob?.cancel()
        pairingQrPeerObserverJob?.cancel()
        pairingQrRefreshJob = scope.launch {
            while (isActive) {
                delay(90_000L)
                runCatching { refreshPairingQr() }
            }
        }
        // Immediately rotate a fresh single-use pairing QR nonce whenever a phone pairs
        // or unpairs so a second phone can scan right away without waiting 90s (L3).
        pairingQrPeerObserverJob = scope.launch {
            var lastPeerIds = node.pinnedPeers.value.map { it.deviceId.lowercase() }.toSet()
            node.pinnedPeers.collect { peers ->
                val nextIds = peers.map { it.deviceId.lowercase() }.toSet()
                if (nextIds != lastPeerIds) {
                    lastPeerIds = nextIds
                    runCatching { refreshPairingQr() }
                }
                val currentSel = _selectedPeerDeviceId.value
                if (currentSel != null && currentSel !in nextIds) {
                    _selectedPeerDeviceId.value = peers.firstOrNull()?.deviceId?.lowercase()
                }
            }
        }
    }

    private fun startReconnectSupervisor() {
        reconnectJob?.cancel()
        val pinnedIds = { pinStore.all().map { it.deviceId }.toSet() }
        val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val nextRetryAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val backoffMsByPeer = java.util.concurrent.ConcurrentHashMap<String, Long>()

        fun launchPeerReconnect(deviceId: String, forceImmediate: Boolean) {
            val key = deviceId.lowercase()
            if (node.activeSessionFor(deviceId) != null) {
                backoffMsByPeer.remove(key)
                nextRetryAtMs.remove(key)
                return
            }
            val now = System.currentTimeMillis()
            if (!forceImmediate) {
                val allowedAt = nextRetryAtMs[key] ?: 0L
                if (now < allowedAt) return
            }
            if (!inFlight.add(key)) return
            scope.launch(Dispatchers.IO) {
                try {
                    node.reconnectToPeer(deviceId)
                    backoffMsByPeer.remove(key)
                    nextRetryAtMs.remove(key)
                    supervisorLog.info("Reconnected to trusted peer $deviceId")
                } catch (e: Exception) {
                    val prev = backoffMsByPeer[key] ?: 0L
                    val next = if (prev <= 0L) 1_500L else (prev * 2L).coerceAtMost(12_000L)
                    backoffMsByPeer[key] = next
                    nextRetryAtMs[key] = System.currentTimeMillis() + next
                    supervisorLog.warning("Reconnect to $deviceId failed (retry in ${next}ms): ${e.message}")
                } finally {
                    inFlight.remove(key)
                }
            }
        }

        node.mdnsDiscovery.addPeerListener { peer ->
            if (peer.deviceId in pinnedIds() && node.activeSessionFor(peer.deviceId) == null) {
                backoffMsByPeer.remove(peer.deviceId.lowercase())
                nextRetryAtMs.remove(peer.deviceId.lowercase())
                launchPeerReconnect(peer.deviceId, forceImmediate = true)
            }
        }
        reconnectJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                pinnedIds().forEach { deviceId ->
                    launchPeerReconnect(deviceId, forceImmediate = false)
                }
                delay(1_500L)
            }
        }
    }

    private val supervisorLog = java.util.logging.Logger.getLogger("ec0.hub.reconnect")

    private fun startPresenceBeaconLoop() {
        presenceBeaconJob?.cancel()
        presenceAuthJob?.cancel()
        presenceBeaconJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                broadcastPresenceBeacons()
                val activePeerId = targetPeerDeviceIds().firstOrNull()
                val activeSession = activePeerId?.let { node.activeSessionFor(it) }
                val measuredRtt = activeSession?.lastMeasuredRttMs
                if (measuredRtt != null) {
                    val clamped = measuredRtt.coerceIn(1L, 999L)
                    _linkRttSamplesMs.value = (_linkRttSamplesMs.value + clamped).takeLast(16)
                    linkQualityEngine.recordRtt(clamped.toInt())
                }
                _linkQuality.value = linkQualityEngine.evaluate(
                    connected = activeSession != null || usbTunnelStatus.value != null,
                    usbTunnelActive = usbTunnelStatus.value != null,
                )
                delay(15_000L)
            }
        }
        presenceAuthJob = scope.launch(Dispatchers.IO) {
            node.connectionStates.collect { states ->
                var anyConnected = false
                for ((deviceId, state) in states) {
                    if (state == EngineConnectionState.CONNECTED) {
                        anyConnected = true
                        broadcastPresenceBeaconTo(deviceId)
                        drainContinuityOutbox(deviceId)
                    }
                }
                _linkQuality.value = linkQualityEngine.evaluate(
                    connected = anyConnected || usbTunnelStatus.value != null,
                    usbTunnelActive = usbTunnelStatus.value != null,
                )
            }
        }
        batteryAlertJob?.cancel()
        batteryAlertJob = scope.launch(Dispatchers.IO) {
            node.peerPresence.collect { presenceMap ->
                val pinnedAliases = node.pinnedPeers.value.associate { it.deviceId.lowercase() to it.alias }
                for ((peerId, beacon) in presenceMap) {
                    val alias = pinnedAliases[peerId.lowercase()] ?: "Paired Phone"
                    val alert = batteryAlertTracker.onBeacon(
                        peerId = peerId,
                        peerAlias = alias,
                        batteryPct = beacon.batteryPct,
                        isCharging = beacon.isCharging,
                    ) ?: continue
                    val title = when (alert.kind) {
                        BatteryAlertKind.LOW_BATTERY -> "${alert.peerAlias} battery low (${alert.batteryPct}%)"
                        BatteryAlertKind.FULLY_CHARGED -> "${alert.peerAlias} fully charged (100%)"
                    }
                    val body = when (alert.kind) {
                        BatteryAlertKind.LOW_BATTERY -> "Plug in your phone soon to keep Continuity active."
                        BatteryAlertKind.FULLY_CHARGED -> "Safe to unplug your phone."
                    }
                    _statusBanner.value = title
                    runCatching {
                        notificationBridge.showDesktopNotification(
                            NotificationPostInfo(
                                notifId = "ec0-battery-${alert.kind.name.lowercase()}-${alert.peerId}",
                                packageName = "ec0.system.battery",
                                appName = "ec0 Continuity",
                                title = title,
                                body = body,
                                timestampMs = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun drainContinuityOutbox(deviceId: String) {
        val session = node.activeSessionFor(deviceId) ?: return
        val rttMs = _linkRttSamplesMs.value.lastOrNull() ?: 10L
        val softAp = hotspotStatus.value.enabled
        val delivered = continuityOutbox.drain(
            onFile = { file, targetId ->
                if (targetId != null && targetId != deviceId.lowercase()) {
                    false
                } else {
                    runCatching {
                        node.sendFileOrDirectory(deviceId, file, rttMs = rttMs, isSoftApLink = softAp)
                        true
                    }.getOrDefault(false)
                }
            },
            onUrl = { url, title ->
                runCatching {
                    node.handoffAndProximityService.sendHandoffOpen(url = url, title = title, session = session)
                    true
                }.getOrDefault(false)
            },
            onClipboard = { item ->
                runCatching {
                    node.sendOrQueueClipboard(deviceId, item)
                    true
                }.getOrDefault(false)
            },
        )
        if (delivered > 0) {
            _statusBanner.value = "Delivered $delivered offline-queued item(s) on reconnect"
        }
    }

    private fun broadcastPresenceBeacons() {
        val peerIds = node.pinnedPeers.value.map { it.deviceId } + node.connectionStates.value.keys
        for (deviceId in peerIds.toSet()) {
            broadcastPresenceBeaconTo(deviceId)
        }
    }

    private fun broadcastPresenceBeaconTo(deviceId: String) {
        val session = node.activeSessionFor(deviceId) ?: return
        val beacon = PresenceBeaconInfo(
            batteryPct = 100,
            isCharging = true,
            screenOn = true,
            capabilities = desktopBeaconCapabilities(mediaControlSupported = hasMprisMediaSupport()),
        )
        runCatching { node.presenceService.broadcastBeacon(beacon, session) }
    }

    private fun hasMprisMediaSupport(): Boolean = runCatching {
        val player = mprisMediaSource.firstPlayerOrNull()
        if (player != null) {
            mprisMediaSource.setActivePlayer(player)
            true
        } else {
            false
        }
    }.getOrDefault(false)

    /**
     * Executes a remote `MediaControlCommand` from a paired phone against the
     * active MPRIS player via `playerctl --player=...` (never raw shell).
     */
    private fun handleRemoteMediaControlCommand(command: MediaControlCommand): MediaSessionInfo? {
        return runCatching {
            val player = mprisMediaSource.firstPlayerOrNull() ?: return null
            mprisMediaSource.setActivePlayer(player)
            val argv = mprisMediaSource.buildTargetedCommand(command)
            if (argv != null) {
                SystemProcessLauncher.runBlockingCommand(argv, timeoutMs = 4_000L)
            }
            val updated = mprisMediaSource.poll()
            if (updated != null) {
                for (peerId in targetPeerDeviceIds()) {
                    node.activeSessionFor(peerId)?.let { s ->
                        runCatching { node.mediaSessionBridgeService.broadcastMediaSession(updated, s) }
                    }
                }
            }
            updated
        }.getOrNull()
    }

    /**
     * Polls MPRIS playback metadata every 3 s while at least one peer session is
     * connected and pushes changes to paired phones so their Now Playing card stays live.
     */
    private fun startMprisBroadcastLoop() {
        mprisPollJob?.cancel()
        mprisPollJob = scope.launch(Dispatchers.IO) {
            var lastBroadcastKey = ""
            while (isActive) {
                delay(3_000L)
                val activeSessions = targetPeerDeviceIds().mapNotNull { node.activeSessionFor(it) }
                if (activeSessions.isEmpty()) continue
                val info = runCatching {
                    val player = mprisMediaSource.firstPlayerOrNull()
                    mprisMediaSource.setActivePlayer(player)
                    if (player != null) mprisMediaSource.poll() else null
                }.getOrNull() ?: continue

                val key = "${info.playerName}|${info.title}|${info.artist}|${info.state}|${info.volumePct}"
                if (key != lastBroadcastKey) {
                    lastBroadcastKey = key
                    for (session in activeSessions) {
                        runCatching { node.mediaSessionBridgeService.broadcastMediaSession(info, session) }
                    }
                }
            }
        }
    }

    /**
     * Starts `DesktopNotificationMonitor` (dbus-monitor --session) to relay Linux
     * desktop alerts to connected phones whenever the user enables it in Continuity
     * settings. Skips `ec0`-originated notifications to prevent echo loops.
     */
    private fun startDesktopNotificationRelayMonitor() {
        desktopNotifMonitorJob?.cancel()
        val monitor = DesktopNotificationMonitor(
            policyProvider = desktopNotificationPolicyProvider,
            monitorRunner = { argv, onLine ->
                runCatching {
                    val proc = ProcessBuilder(argv)
                        .redirectErrorStream(true)
                        .start()
                    dbusMonitorProcessRef.getAndSet(proc)?.destroyForcibly()
                    proc.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (!scope.isActive) break
                            onLine(line)
                        }
                    }
                }
            },
            sender = { info ->
                if (!desktopNotifRelayEnabledProvider()) return@DesktopNotificationMonitor
                // Echo-loop guard: never relay notifications posted by ec0 itself.
                val appLower = info.appName.lowercase()
                if (appLower == "ec0" || appLower.startsWith("ec0 ")) return@DesktopNotificationMonitor
                for (peerId in targetPeerDeviceIds()) {
                    val session = node.activeSessionFor(peerId) ?: continue
                    runCatching { node.notificationRelayService.postNotification(info, session) }
                }
            },
        )
        desktopNotificationMonitor = monitor
        desktopNotifMonitorJob = scope.launch(Dispatchers.IO) {
            runCatching { monitor.start() }
        }
    }

    fun setAutoSyncClipboard(enabled: Boolean) {
        _autoSyncClipboard.value = enabled
    }

    fun setForwardNotificationsToDesktop(enabled: Boolean) {
        _forwardNotificationsToDesktop.value = enabled
    }

    fun setPeerCapability(deviceId: String, wireName: String, granted: Boolean) {
        val id = deviceId.lowercase()
        val current = _peerCapabilityGrants.value.toMutableMap()
        val existing = current[id] ?: setOf("remote_input")
        current[id] = if (granted) existing + wireName else existing - wireName
        _peerCapabilityGrants.value = current
        persistPeerGrants(current)
    }

    private fun loadPersistedPeerGrants(): Map<String, Set<String>> {
        val f = peerGrantsFile ?: return emptyMap()
        if (!f.exists()) return emptyMap()
        return runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(f.readText())
                as? kotlinx.serialization.json.JsonObject ?: return emptyMap()
            buildMap {
                for ((peerId, elem) in root) {
                    val arr = elem as? kotlinx.serialization.json.JsonArray ?: continue
                    val caps = arr.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
                    put(peerId.lowercase(), caps)
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun persistPeerGrants(grants: Map<String, Set<String>>) {
        val f = peerGrantsFile ?: return
        runCatching {
            f.parentFile?.let { EncryptedIdentityStore.ensureDirectoryPermissions(it) }
            val json = buildJsonObject {
                for ((peerId, caps) in grants) {
                    put(
                        peerId.lowercase(),
                        kotlinx.serialization.json.buildJsonArray {
                            for (c in caps.sorted()) add(JsonPrimitive(c))
                        },
                    )
                }
            }
            EncryptedIdentityStore.atomicWriteText(f, json.toString())
        }
    }

    fun probeAndConnectUsbTunnel() {
        scope.launch(Dispatchers.IO) {
            val status = node.usbAdbTunnelCoordinator.probeAndEstablishUsbTunnel()
            if (status != null) {
                _linkRttSamplesMs.value = (_linkRttSamplesMs.value + 1L).takeLast(16)
                _statusBanner.value =
                    "USB-C Direct Link active: ${status.model} (${status.serial})"
            } else {
                _statusBanner.value = "No USB-C Android device detected — using encrypted Wi-Fi link"
            }
        }
    }

    fun tearDownUsbTunnel() {
        scope.launch(Dispatchers.IO) {
            node.usbAdbTunnelCoordinator.tearDownUsbTunnel()
            _statusBanner.value = "USB-C Direct Link disconnected — returned to Wi-Fi"
        }
    }

    fun toggleVirtualMic() {
        scope.launch(Dispatchers.IO) {
            virtualMicLock.lock()
            try {
                val currentlyActive = node.virtualMicBridge.virtualMicActive.value
                val ok = if (currentlyActive) {
                    node.virtualMicBridge.disableVirtualMic()
                } else {
                    node.virtualMicBridge.enableVirtualMic()
                }
                _statusBanner.value = if (!currentlyActive && ok) {
                    "Loaded virtual microphone (PipeWire/PulseAudio 48 kHz)"
                } else if (currentlyActive) {
                    "Unloaded virtual microphone"
                } else {
                    "Virtual mic requires pactl (PipeWire-Pulse or PulseAudio)"
                }
            } finally {
                virtualMicLock.unlock()
            }
        }
    }

    fun openRemoteHandoffOnLinux() {
        scope.launch(Dispatchers.IO) {
            val activity = node.remoteHandoffActivity.value ?: return@launch
            val opened = node.handoffAndProximityService.openActiveRemoteHandoffLocally()
            _statusBanner.value = if (opened) {
                "Opened handoff link: ${activity.url}"
            } else {
                "Validated link ready: ${activity.url}"
            }
        }
    }

    fun sendUrlHandoffToPhone(rawUrl: String, title: String = "Desktop Tab") {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            try {
                val session = activeSessionOrNull()
                if (session == null) {
                    // Validate URL safety before queueing offline
                    node.handoffAndProximityService.buildXdgOpenCommand(trimmed)
                    continuityOutbox.enqueueUrl(trimmed, title)
                    _statusBanner.value = "Offline — queued link in outbox for auto-delivery on reconnect"
                    return@launch
                }
                node.handoffAndProximityService.sendHandoffOpen(
                    url = trimmed,
                    title = title,
                    session = session,
                )
                _statusBanner.value = "Sent link to paired device: $trimmed"
            } catch (e: Exception) {
                _statusBanner.value = "Rejected unsafe link: ${e.message}"
            }
        }
    }

    fun copyExtractedOtpCode(otpCode: String) {
        if (otpCode.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val item = ClipboardItem.text(otpCode.trim(), isSensitive = true)
            val copiedLocally = clipboardBridge.applyRemoteClipboardToSystem(item, allowSensitive = true)
            broadcastClipboardItem(item)
            _statusBanner.value = if (copiedLocally) {
                "Copied 2FA code '$otpCode' — auto-scrubbing clipboard in 30s"
            } else {
                "2FA code '$otpCode' ready (install wl-clipboard/xclip for automatic clipboard copy)"
            }
            scheduleSensitiveClipboardScrub(item.sha256Hex, ttlMs = 30_000L)
        }
    }

    private fun scheduleSensitiveClipboardScrub(expectedSha256Hex: String, ttlMs: Long) {
        scrubJob?.cancel()
        scrubJob = scope.launch(Dispatchers.IO) {
            delay(ttlMs)
            val scrubbed = clipboardBridge.scrubIfUnchanged(expectedSha256Hex)
            if (scrubbed) {
                _lastSyncedClipSummary.value = "Scrubbed expired sensitive clipboard item"
                _statusBanner.value = "Auto-scrubbed sensitive 2FA code from clipboard"
            }
        }
    }

    fun triggerFindMyPhone(start: Boolean = true) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (start && session == null) {
                _statusBanner.value = "Connect your paired phone first to ring it"
                return@launch
            }
            node.handoffAndProximityService.triggerFindMyPhoneRing(
                start = start,
                durationSeconds = 15,
                session = session,
            )
            _statusBanner.value = if (start) {
                "Ringing paired phone at max alarm volume"
            } else {
                "Stopped Find My Phone ring"
            }
        }
    }

    fun lockLocalWorkstation() {
        scope.launch(Dispatchers.IO) {
            val ok = node.handoffAndProximityService.lockLocalWorkstation()
            _statusBanner.value = if (ok) {
                "Locked workstation session"
            } else {
                "Requested workstation lock"
            }
        }
    }

    fun rotateActiveSessionKeys() {
        val nextEpoch = _rekeyEpoch.value + 1
        _rekeyEpoch.value = nextEpoch
        _statusBanner.value = "Rotated session keys to epoch #$nextEpoch"
    }

    fun formatTransferThroughput(snap: TransferProgressSnapshot): TransferSpeedSample =
        throughputTracker.recordProgress(
            transferId = snap.transferId,
            transferredBytes = snap.transferredBytes,
            totalBytes = snap.totalBytes,
        )

    fun pairWithQrUri(uri: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val session = node.pairAndConnectWithQrUri(uri.trim())
                val sas = EngineIdentity.verificationBadge(localIdentity.publicKeyRaw, session.peerPublicKeyRaw)
                _lastVerifiedSasBadge.value = sas
                _statusBanner.value = "Paired & verified ${session.peerDeviceId.take(12)}… (SAS: $sas)"
            } catch (e: Exception) {
                _statusBanner.value = "Pairing failed: ${e.message}"
            }
        }
    }

    /**
     * Two-way unpair: sends `CMD_UNPAIR` over the active authenticated session FIRST
     * while the socket is still alive so the remote device immediately revokes our pin too,
     * then drops the local pin and closes the session.
     */
    fun unpairPeer(deviceId: String) {
        val normalized = deviceId.lowercase()
        node.activeSessionFor(normalized)?.let { session ->
            runCatching {
                session.sendCmd(
                    cmdType = EngineConstants.CMD_UNPAIR,
                    cmdBody = buildJsonObject {
                        put("reason", JsonPrimitive("user_unpair"))
                        put("device_id", JsonPrimitive(localIdentity.deviceId))
                    },
                    category = EngineConstants.CATEGORY_SYSTEM,
                    timestampMs = System.currentTimeMillis(),
                )
            }
        }
        val removed = node.unpairPeer(normalized)
        val remainingGrants = _peerCapabilityGrants.value - normalized
        if (remainingGrants.size != _peerCapabilityGrants.value.size) {
            _peerCapabilityGrants.value = remainingGrants
            persistPeerGrants(remainingGrants)
        }
        if (removed) {
            _statusBanner.value = "Unpaired device ${normalized.take(12)}…"
        }
    }

    fun syncLocalClipboardNow() {
        scope.launch(Dispatchers.IO) {
            val item = clipboardBridge.pollLocalClipboardForChange() ?: return@launch
            broadcastClipboardItem(item)
        }
    }

    fun sendCopiedFilesFromClipboard() {
        scope.launch(Dispatchers.IO) {
            val files = clipboardBridge.pollCopiedFilesFromClipboard()
            if (files.isEmpty()) {
                _statusBanner.value = "No copied files found in clipboard"
                return@launch
            }
            sendFilesToConnectedPeers(files)
        }
    }

    fun sendFilesToConnectedPeers(files: List<File>, targetDeviceId: String? = null) {
        val validFiles = files.filter { it.exists() }
        if (validFiles.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            var sentCount = 0
            val targets = if (!targetDeviceId.isNullOrBlank()) {
                setOf(targetDeviceId.lowercase())
            } else {
                targetPeerDeviceIds()
            }
            val rttMs = _linkRttSamplesMs.value.lastOrNull() ?: 10L
            val softAp = hotspotStatus.value.enabled
            for (peerId in targets) {
                if (node.activeSessionFor(peerId) != null) {
                    runCatching {
                        if (validFiles.size == 1) {
                            node.sendFileOrDirectory(peerId, validFiles.first(), rttMs = rttMs, isSoftApLink = softAp)
                        } else {
                            node.sendFiles(peerId, validFiles, rttMs = rttMs, isSoftApLink = softAp)
                        }
                        sentCount += validFiles.size
                    }
                }
            }
            if (sentCount > 0) {
                _statusBanner.value = "Sending ${validFiles.size} file(s) over encrypted ec0 link"
            } else if (node.pinnedPeers.value.isNotEmpty()) {
                validFiles.forEach { file ->
                    continuityOutbox.enqueueFile(file = file, targetDeviceId = targetDeviceId)
                }
                _statusBanner.value = "Offline — queued ${validFiles.size} file(s) in outbox for auto-delivery on reconnect"
            } else {
                _statusBanner.value = "Connect a paired device first to send ${validFiles.size} file(s)"
            }
        }
    }

    /**
     * Safely opens a completed incoming transfer (or reveals its containing folder)
     * via argv-only `xdg-open`, strictly verifying canonical containment inside
     * [downloadDir] to prevent arbitrary file/URL execution from untrusted paths.
     */
    fun openLocalDownloadedFile(
        rawPath: String,
        revealInFolder: Boolean = false,
        launcher: ec0.core.engine.services.ExternalProcessLauncher = SystemProcessLauncher,
    ): Boolean {
        if (rawPath.isBlank() || rawPath.any { it.code < 32 || it == '\u0000' }) return false
        val rootCanonical = runCatching { downloadDir.canonicalFile }.getOrNull() ?: return false
        val target = File(rawPath)
        if (!target.exists()) return false
        val targetCanonical = runCatching { target.canonicalFile }.getOrNull() ?: return false
        if (!VfsPathGuard.isInsideRoot(rootCanonical.path, targetCanonical.path)) {
            _statusBanner.value = "Blocked opening path outside Downloads folder"
            return false
        }
        val toOpen = if (revealInFolder && targetCanonical.isFile) {
            val parent = targetCanonical.parentFile ?: rootCanonical
            if (VfsPathGuard.isInsideRoot(rootCanonical.path, parent.canonicalPath)) parent else rootCanonical
        } else {
            targetCanonical
        }
        val ok = runCatching {
            launcher.runBlockingCommand(listOf("xdg-open", toOpen.path), timeoutMs = 4_000L).exitCode == 0
        }.getOrDefault(false)
        if (!ok) {
            _statusBanner.value = "Saved at ${toOpen.path}"
        }
        return ok
    }

    fun sendFilePath(rawPath: String) {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return
        val file = File(trimmed)
        if (!file.exists()) {
            _statusBanner.value = "Path does not exist: $trimmed"
            return
        }
        sendFilesToConnectedPeers(listOf(file))
    }

    fun cancelFileTransfer(transferId: String) {
        scope.launch(Dispatchers.IO) {
            val cancelled = node.fileTransferService.cancelTransfer(transferId)
            if (cancelled) {
                throughputTracker.remove(transferId)
                _statusBanner.value = "Cancelled transfer"
            }
        }
    }

    fun clearFinishedTransfers() {
        node.fileTransferService.clearFinishedTransfers()
    }

    fun sendRemotePointerEvent(
        action: String,
        dx: Int = 0,
        dy: Int = 0,
        scrollY: Int = 0,
        buttonsMask: Int = 1,
    ) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull() ?: return@launch
            val event = InputPointerEvent(
                action = action,
                dx = dx,
                dy = dy,
                scrollY = scrollY,
                buttonsMask = buttonsMask,
            )
            node.inputShareService.sendPointerEvent(event, session)
        }
    }

    fun sendRemoteTextCommit(text: String) {
        if (text.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            val event = InputKeyEvent(
                action = InputProtocol.KEY_ACTION_COMMIT_TEXT,
                text = text,
            )
            if (session != null) {
                node.inputShareService.sendKeyEvent(event, session)
                _statusBanner.value = "Typed ${text.length} char(s) on paired device"
            } else {
                _statusBanner.value = "Connect a paired device to forward keyboard input"
            }
        }
    }

    fun pushTextClipboard(text: String, isSensitive: Boolean = false) {
        if (text.isBlank()) return
        scope.launch(Dispatchers.IO) {
            val item = ClipboardItem.text(text, isSensitive = isSensitive)
            clipboardBridge.applyRemoteClipboardToSystem(item, allowSensitive = isSensitive)
            broadcastClipboardItem(item)
            if (isSensitive) {
                scheduleSensitiveClipboardScrub(item.sha256Hex, ttlMs = 30_000L)
            }
        }
    }

    private fun broadcastClipboardItem(item: ClipboardItem) {
        node.clipboardShelfManager.recordItem(
            item = item,
            sourceAlias = desktopAlias,
            isRemote = false,
        )
        val targets = targetPeerDeviceIds()
        for (peerId in targets) {
            node.sendOrQueueClipboard(peerId, item)
        }
        val sensTag = if (item.isSensitive) " · sensitive (30s TTL)" else ""
        _lastSyncedClipSummary.value =
            "Synced ${item.bytes.size} B to paired device$sensTag"
    }

    fun setUniversalControlEdge(edge: ScreenEdge) {
        node.universalControlService.setConfiguredEdge(edge)
        screenEdgeWatcher.configureEdge(edge)
        _statusBanner.value = "Universal Control screen edge set to ${edge.wireName.uppercase()}"
    }

    fun configureUniversalControlEdge(edgeWire: String) {
        val normalized = edgeWire.trim().lowercase()
        if (normalized == "off" || normalized.isEmpty()) {
            screenEdgeWatcher.configureEdge(null)
            _statusBanner.value = "Universal Control screen-edge barrier disabled"
        } else {
            val edge = runCatching { ScreenEdge.fromWireName(normalized) }.getOrNull() ?: return
            setUniversalControlEdge(edge)
        }
    }

    fun setWalkAwayAutoLock(enabled: Boolean) {
        bleProximityScanner.setEnabled(enabled)
        _statusBanner.value = if (enabled) {
            "Walk-Away Auto-Lock enabled (BLE proximity monitoring)"
        } else {
            "Walk-Away Auto-Lock disabled"
        }
    }

    fun setAutostartOnLogin(enabled: Boolean): Boolean {
        val ok = runCatching { autostartManager.setAutostartEnabled(enabled) }.getOrDefault(false)
        _statusBanner.value = when {
            enabled && ok -> "Enabled silent background launch at login"
            !enabled && ok -> "Disabled background launch at login"
            else -> "Could not update login autostart entry"
        }
        return ok
    }

    fun triggerEdgeCursorHandoff(positionPermille: Int = 500) {
        scope.launch(Dispatchers.IO) {
            val peerId = targetPeerDeviceIds().firstOrNull() ?: "paired-peer"
            val session = node.activeSessionFor(peerId)
            val edge = node.universalControlService.configuredEdge.value
            val (x, y) = when (edge) {
                ScreenEdge.LEFT -> 0 to (positionPermille * 1080 / 1000)
                ScreenEdge.RIGHT -> 1919 to (positionPermille * 1080 / 1000)
                ScreenEdge.TOP -> (positionPermille * 1920 / 1000) to 0
                ScreenEdge.BOTTOM -> (positionPermille * 1920 / 1000) to 1079
            }
            val cmd = node.universalControlService.evaluateLocalPointerAtEdge(
                x = x,
                y = y,
                screenWidth = 1920,
                screenHeight = 1080,
                peerDeviceId = peerId,
                session = session,
            )
            if (cmd != null) {
                _statusBanner.value = "Cursor handoff (${cmd.action}) across ${cmd.edge.wireName} edge"
            }
        }
    }

    fun returnCursorToLocalDesktop() {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            node.universalControlService.returnCursorToLocal(session = session)
            _statusBanner.value = "Returned cursor focus to local desktop"
        }
    }

    fun toggleInstantHotspot(enable: Boolean) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect your paired phone to toggle Instant Hotspot"
                return@launch
            }
            node.hotspotAndTelephonyService.requestHotspotToggle(enable = enable, session = session)
            _statusBanner.value = if (enable) {
                "Requested Instant Hotspot from phone"
            } else {
                "Requested Instant Hotspot shutdown"
            }
        }
    }

    fun joinPhoneHotspotViaNmcli() {
        scope.launch(Dispatchers.IO) {
            val res = LinuxNetworkManagerBridge.joinHotspot(hotspotStatus.value)
            _statusBanner.value = res.detail
        }
    }

    fun sendTelephonyCallAction(command: CallActionCommand) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            node.hotspotAndTelephonyService.sendCallAction(command, session)
            _statusBanner.value = "Sent call action '${command.action}'"
        }
    }

    fun sendMediaControl(action: String, volumePct: Int? = null) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            val cmd = MediaControlCommand(action = action, volumePct = volumePct)
            node.mediaSessionBridgeService.sendMediaControl(cmd, session)
            _statusBanner.value = "Sent media control '${cmd.action}'"
        }
    }

    fun sendNotificationReply(notifId: String, action: String = "reply", text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val cmd = NotificationReplyCommand(
                notifId = notifId,
                action = action,
                replyText = trimmed,
            )
            var sent = false
            for (peerId in targetPeerDeviceIds()) {
                val session = node.activeSessionFor(peerId)
                if (session != null) {
                    node.notificationRelayService.sendInlineReply(cmd, session)
                    sent = true
                }
            }
            _statusBanner.value = if (sent) {
                "Sent quick reply"
            } else {
                "No active peer session to deliver reply"
            }
        }
    }

    fun dismissNotification(notifId: String) {
        scope.launch(Dispatchers.IO) {
            for (peerId in targetPeerDeviceIds()) {
                val session = node.activeSessionFor(peerId)
                if (session != null) {
                    node.notificationRelayService.dismissNotification(notifId, session)
                }
            }
        }
    }

    fun sendNotificationAction(notifId: String, actionIndex: Int, actionLabel: String = "") {
        scope.launch(Dispatchers.IO) {
            var delivered = false
            for (peerId in targetPeerDeviceIds()) {
                if (node.sendNotificationAction(peerId, notifId, actionIndex, actionLabel)) {
                    delivered = true
                }
            }
            if (delivered) {
                _statusBanner.value = "Triggered notification action '${actionLabel.ifBlank { "#$actionIndex" }}'"
            }
        }
    }

    fun muteNotificationPackage(packageName: String) {
        if (packageName.isBlank()) return
        node.notificationRelayService.mutePackage(packageName)
        _statusBanner.value = "Muted relayed notifications from $packageName"
    }

    fun snoozeNotificationPackage(packageName: String, minutes: Int = 60) {
        if (packageName.isBlank()) return
        val clamped = minutes.coerceIn(5, 1440)
        node.notificationRelayService.snoozePackage(packageName, durationMs = clamped * 60_000L)
        _statusBanner.value = "Snoozed $packageName notifications for ${clamped}m"
    }

    fun unmuteNotificationPackage(packageName: String) {
        if (packageName.isBlank()) return
        node.notificationRelayService.unmutePackage(packageName)
        _statusBanner.value = "Unmuted relayed notifications from $packageName"
    }

    fun launchPhoneApp(packageName: String) {
        launchPhoneAppWithPreset(packageName = packageName, preset = "phone", turnScreenOff = false)
    }

    fun launchPhoneAppWithPreset(
        packageName: String,
        preset: String = "phone",
        turnScreenOff: Boolean = true,
        videoCodec: String? = null,
    ) {
        val cleanPkg = packageName.trim()
        if (!ScrcpyMirrorStartCommand.isValidPackageName(cleanPkg)) {
            _statusBanner.value = "Invalid Android package name"
            return
        }
        val geometry = when (preset.lowercase()) {
            "tablet" -> "1920x1200/240"
            "compact" -> "720x1560/320"
            else -> "1080x2340/420"
        }
        startScreenMirror(
            startApp = cleanPkg,
            newDisplay = geometry,
            turnScreenOff = turnScreenOff,
            videoCodec = videoCodec,
        )
    }

    fun startScreenMirror(
        host: String = "",
        adbPort: Int = 5555,
        maxFps: Int = 60,
        bitrateKbps: Int = 8_000,
        audioEnabled: Boolean = true,
        turnScreenOff: Boolean = false,
        startApp: String? = null,
        newDisplay: String? = null,
        popOutExternal: Boolean = false,
        videoCodec: String? = null,
    ) {
        val mirrorLog = java.util.logging.Logger.getLogger("ec0.hub.mirror")
        lastMirrorFps = maxFps
        lastMirrorBitrateKbps = bitrateKbps
        val cleanCodec = videoCodec?.lowercase()?.takeIf { it in ScrcpyMirrorStartCommand.VALID_VIDEO_CODECS }
        scope.launch(Dispatchers.IO) {
            try {
                mirrorLog.info("Mirror: requested (host hint='$host', fps=$maxFps, audio=$audioEnabled, screenOff=$turnScreenOff, app=$startApp, codec=$cleanCodec, popOut=$popOutExternal)")
                val preferredId = _selectedPeerDeviceId.value
                val peer = preferredId?.let { sel ->
                    node.pinnedPeers.value.firstOrNull { it.deviceId.equals(sel, ignoreCase = true) }
                } ?: node.pinnedPeers.value
                    .firstOrNull { node.activeSessionFor(it.deviceId) != null }
                    ?: node.pinnedPeers.value.firstOrNull()
                    ?: throw IOException("No paired phone — pair first, then mirror")
                val activeSession = node.activeSessionFor(peer.deviceId)
                val peerIp = activeSession?.peerRemoteIp

                // Tier 1: Active USB-C or already-connected Wireless ADB device
                val adbDevices = runCatching { node.scrcpyCoordinator.adbDevicesList() }.getOrDefault("")
                var serial = resolveMirrorSerial(adbDevices, peer.alias, peerIp)

                // Tier 2: Automatic Android 11+ Wireless ADB mDNS discovery (_adb-tls-connect._tcp)
                if (serial == null && _linuxCapabilities.value.hasAdb) {
                    val discovered = node.scrcpyCoordinator.autoDiscoverAndConnectWirelessAdb(peerIp)
                    if (discovered != null) {
                        serial = discovered
                        mirrorLog.info("Mirror: auto-upgraded via Wireless ADB mDNS ($discovered)")
                    }
                }

                val title = if (startApp != null) "ec0 App · $startApp" else "ec0 Mirror (${peer.alias})"

                // Tier 1 & 2 path: Full interactive scrcpy (supports per-app virtual displays + audio + touch/keyboard)
                if (serial != null) {
                    embeddedMirrorGeneration.incrementAndGet()
                    _embeddedMirrorActive.value = false
                    _embeddedMirrorFrame.value = null
                    val cmd = ScrcpyMirrorStartCommand(
                        host = host.ifBlank { peerIp ?: "127.0.0.1" },
                        adbPort = adbPort,
                        maxFps = maxFps,
                        bitrateKbps = bitrateKbps,
                        windowTitle = title,
                        audioEnabled = audioEnabled,
                        turnScreenOff = turnScreenOff,
                        startApp = startApp,
                        newDisplay = newDisplay,
                        videoCodec = cleanCodec,
                    )
                    node.scrcpyCoordinator.launchMirrorSession(cmd, directSerial = serial)
                    _statusBanner.value = when {
                        startApp != null -> "Streaming $startApp in isolated virtual display (${newDisplay ?: "1080p"})"
                        else -> "Mirroring ${peer.alias} via scrcpy (${maxFps} fps${if (cleanCodec != null) " · ${cleanCodec.uppercase()}" else ""}${if (audioEnabled) ", audio" else ", muted"})"
                    }
                    return@launch
                }

                // Tier 3: Zero-ADB MediaProjection + hardware H.264 instant stream (no USB or ADB required!)
                val caps = _linuxCapabilities.value
                val useEmbedded = !popOutExternal && caps.hasFfmpeg
                if (startApp == null && activeSession != null && (useEmbedded || caps.hasFfplay)) {
                    val mirrorGen = embeddedMirrorGeneration.incrementAndGet()
                    val (listenPort, tokenHex) = if (useEmbedded) {
                        _embeddedMirrorFrame.value = null
                        val started = node.scrcpyCoordinator.startEmbeddedZeroAdbMirrorReceiver(
                            onFrame = { jpeg ->
                                if (embeddedMirrorGeneration.get() == mirrorGen) {
                                    _embeddedMirrorFrame.value = jpeg
                                }
                            },
                            onEnded = {
                                // Only clear UI overlay if this exact session is still the active generation!
                                // Prevents a replaced receiver's async teardown from hiding the new MirrorViewportOverlay (V1).
                                if (embeddedMirrorGeneration.get() == mirrorGen) {
                                    _embeddedMirrorActive.value = false
                                    _embeddedMirrorFrame.value = null
                                }
                            },
                            onError = { detail ->
                                if (embeddedMirrorGeneration.get() == mirrorGen) {
                                    mirrorLog.warning("Embedded mirror decoder: $detail")
                                    _statusBanner.value = "Mirror decoder: $detail"
                                }
                            },
                        )
                        _embeddedMirrorActive.value = true
                        started
                    } else {
                        _embeddedMirrorActive.value = false
                        _embeddedMirrorFrame.value = null
                        node.scrcpyCoordinator.startZeroAdbMirrorReceiver(windowTitle = title)
                    }
                    val localHost = ec0.core.engine.discovery.MulticastMdnsTransport.detectLocalIpv4Addresses()
                        .firstOrNull { ip ->
                            peerIp != null && ip.substringBeforeLast('.') == peerIp.substringBeforeLast('.')
                        }
                        ?: ec0.core.engine.discovery.MulticastMdnsTransport.detectLocalIpv4Addresses().firstOrNull()
                        ?: "127.0.0.1"
                    activeSession.sendCmd(
                        cmdType = "mirror_projection_start",
                        cmdBody = kotlinx.serialization.json.buildJsonObject {
                            put("host", kotlinx.serialization.json.JsonPrimitive(localHost))
                            put("port", kotlinx.serialization.json.JsonPrimitive(listenPort))
                            put("token", kotlinx.serialization.json.JsonPrimitive(tokenHex))
                            put("max_fps", kotlinx.serialization.json.JsonPrimitive(maxFps))
                            put("bitrate_kbps", kotlinx.serialization.json.JsonPrimitive(bitrateKbps))
                        },
                        category = ec0.core.engine.protocol.PresenceProtocol.CATEGORY_MIRROR,
                        timestampMs = System.currentTimeMillis(),
                    )
                    _statusBanner.value = if (useEmbedded) {
                        "Interactive Zero-ADB Mirror requested — approve screen cast on ${peer.alias}"
                    } else {
                        "Zero-ADB Mirror (external window) requested — approve screen cast on ${peer.alias}"
                    }
                    return@launch
                }

                throw IOException(
                    if (startApp != null) {
                        "Per-app Virtual Display requires USB-C or Wireless ADB — pair Wireless ADB in Mirror settings"
                    } else {
                        "Connect USB-C, enable Wireless Debugging, or install ffmpeg for Zero-ADB mirroring"
                    },
                )
            } catch (e: Exception) {
                _embeddedMirrorActive.value = false
                _embeddedMirrorFrame.value = null
                mirrorLog.warning("Mirror failed: ${e.javaClass.simpleName}: ${e.message}")
                _statusBanner.value = "Screen mirror failed: ${e.message}"
            }
        }
    }

    fun sendPhoneTouch(command: PhoneTouchCommand) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull() ?: return@launch
            runCatching { node.inputShareService.sendPhoneTouch(command, session) }
        }
    }

    fun saveMirrorScreenshot() {
        val frame = _embeddedMirrorFrame.value ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                downloadDir.mkdirs()
                val out = File(downloadDir, "ec0-mirror-${System.currentTimeMillis()}.jpg")
                out.writeBytes(frame)
                _statusBanner.value = "Saved mirror screenshot: ${out.name}"
            }.onFailure { err ->
                _statusBanner.value = "Screenshot failed: ${err.message}"
            }
        }
    }

    fun popOutMirrorWindow() {
        startScreenMirror(
            maxFps = lastMirrorFps,
            bitrateKbps = lastMirrorBitrateKbps,
            popOutExternal = true,
        )
    }

    fun triggerCommandPalette() {
        _commandPaletteTrigger.value = _commandPaletteTrigger.value + 1L
    }

    fun checkForUpdates() {
        scope.launch(Dispatchers.IO) {
            _updateStatusText.value = "Checking GitHub Releases…"
            val result = GitHubReleaseChecker.checkLatestRelease()
            _updateStatusText.value = when (result) {
                is ReleaseCheckResult.UpdateAvailable ->
                    "Update available: ${result.release.tagName} (${result.release.htmlUrl})"
                is ReleaseCheckResult.UpToDate ->
                    "Up to date (v${result.currentVersion})"
                is ReleaseCheckResult.Error ->
                    "Update check unavailable: ${result.reason}"
            }
        }
    }

    fun pairWirelessAdb(hostPort: String, pairingCode: String) {
        scope.launch(Dispatchers.IO) {
            val (ok, msg) = node.scrcpyCoordinator.pairWirelessAdb(hostPort, pairingCode)
            if (ok) {
                val peerIp = activeSessionOrNull()?.peerRemoteIp ?: hostPort.substringBefore(':')
                val connected = node.scrcpyCoordinator.autoDiscoverAndConnectWirelessAdb(peerIp)
                _statusBanner.value = if (connected != null) {
                    "Wireless ADB paired & connected ($connected) — interactive Mirror ready"
                } else {
                    "Wireless ADB paired ($msg) — ready for Mirror"
                }
            } else {
                _statusBanner.value = msg
            }
        }
    }

    fun stopScreenMirror() {
        embeddedMirrorGeneration.incrementAndGet()
        _embeddedMirrorActive.value = false
        _embeddedMirrorFrame.value = null
        node.scrcpyCoordinator.stopLocalMirror()
        activeSessionOrNull()?.let { session ->
            runCatching {
                session.sendCmd(
                    cmdType = "mirror_projection_stop",
                    cmdBody = kotlinx.serialization.json.buildJsonObject {},
                    category = ec0.core.engine.protocol.PresenceProtocol.CATEGORY_MIRROR,
                    timestampMs = System.currentTimeMillis(),
                )
            }
        }
        _statusBanner.value = "Screen mirror stopped"
    }

    fun startContinuityCamera(
        host: String,
        port: Int = CamDroidConstants.DEFAULT_TCP_PORT,
        backend: CameraBackend = CameraBackend.CAMDROID_NATIVE,
        resolution: String = "1080p",
        fps: Int = 30,
        codec: String = "h264",
        frontCamera: Boolean = false,
        audio: Boolean = false,
    ) {
        scope.launch(Dispatchers.IO) {
            cameraToggleLock.lock()
            try {
                val session = activeSessionOrNull()
                val camAdvertised = node.peerPresence.value.values.any { beacon ->
                    EngineCapability.CAMERA in beacon.capabilities
                }
                val preflight = node.cameraCoordinator.streamPreflight(
                    sessionConnected = session != null,
                    phoneCameraAdvertised = camAdvertised,
                    v4l2DevicePath = CamDroidConstants.DEFAULT_V4L2_DEVICE,
                )
                if (!preflight.allClear) {
                    _statusBanner.value = preflight.bannerText()
                    return@launch
                }

                val wireFps = if (fps >= 45) 60 else 30
                val wireResolution = if (resolution.lowercase() in CamDroidConstants.SUPPORTED_RESOLUTIONS) {
                    resolution.lowercase()
                } else {
                    "1080p"
                }
                val safeCodec = if (codec.equals("h264", ignoreCase = true)) "h264" else "mjpeg"

                // Idempotency guard: if already streaming with the exact same configuration,
                // keep the active OBS v4l2loopback feed undisturbed instead of resetting it.
                // Normalize both "1920x1080" (phone status) and "1080p" (wire label) so we never
                // falsely tear down & re-arm CameraX on repeated Start clicks (fixes L5 churn).
                val currentStatus = node.cameraStatus.value
                val normalizedCurrentRes = normalizeCameraResolutionLabel(currentStatus.resolution)
                val normalizedRequestedRes = normalizeCameraResolutionLabel(wireResolution)
                if (currentStatus.state == CameraStreamState.STREAMING &&
                    normalizedCurrentRes == normalizedRequestedRes &&
                    currentStatus.fps == wireFps &&
                    currentStatus.codec.equals(safeCodec, ignoreCase = true)
                ) {
                    _statusBanner.value =
                        "Continuity Camera already live: ${currentStatus.resolution}@${currentStatus.fps}fps → ${currentStatus.v4l2DevicePath}"
                    return@launch
                }

                // Resolve real peer host: USB-C ADB forward uses 127.0.0.1; otherwise prefer
                // explicit non-loopback host, then the live authenticated session's peerRemoteIp.
                val effectiveHost = when {
                    usbTunnelStatus.value != null -> "127.0.0.1"
                    host.isNotBlank() && host != "127.0.0.1" && host != "::1" -> host
                    !session?.peerRemoteIp.isNullOrBlank() -> session!!.peerRemoteIp!!
                    else -> host.ifBlank { "127.0.0.1" }
                }

                val streamToken = ContinuityCameraCoordinator.newStreamToken()
                val armCommand = CamDroidControlCommand.Start(
                    codec = safeCodec,
                    resolution = wireResolution,
                    fps = wireFps,
                    audio = audio,
                    token = streamToken,
                )
                try {
                    session?.sendCmd(
                        cmdType = ContinuityCameraCoordinator.CMD_CAMERA_CONTROL,
                        cmdBody = armCommand.toJsonObject(),
                        category = ContinuityCameraCoordinator.CATEGORY_CAMERA,
                    )
                } catch (e: Exception) {
                    _statusBanner.value = "Camera arm command failed: ${e.message}"
                    return@launch
                }

                val status = node.cameraCoordinator.startCameraStream(
                    host = effectiveHost,
                    port = port,
                    backend = backend,
                    v4l2DevicePath = CamDroidConstants.DEFAULT_V4L2_DEVICE,
                    codec = safeCodec,
                    resolution = wireResolution,
                    fps = wireFps,
                    audio = audio,
                    frontCamera = frontCamera,
                    streamToken = streamToken,
                )
                _statusBanner.value = when (status.state) {
                    CameraStreamState.STREAMING ->
                        "Continuity Camera live (${safeCodec.uppercase()}): ${status.resolution}@${status.fps}fps → ${status.v4l2DevicePath}"
                    else -> status.reason
                        ?: "Continuity Camera ${status.state.wireName} → ${status.v4l2DevicePath}"
                }
            } finally {
                cameraToggleLock.unlock()
            }
        }
    }

    fun setupV4l2LoopbackWithPkexec() {
        scope.launch(Dispatchers.IO) {
            val ok = node.cameraCoordinator.setupV4l2WithPkexec()
            refreshLinuxCapabilities()
            _statusBanner.value = if (ok) {
                "Loaded v4l2loopback kernel module (/dev/video10 ready)"
            } else {
                "v4l2loopback setup cancelled or failed. Run: ${node.cameraCoordinator.v4l2SetupCommand()}"
            }
        }
    }

    fun setupUinputWithPkexec() {
        scope.launch(Dispatchers.IO) {
            val cmd = ec0.core.engine.linux.UinputSetupHelper.buildPkexecSetupCommand()
            if (cmd == null) {
                _statusBanner.value = "Unable to determine local Linux username for uinput setup"
                return@launch
            }
            val result = runCatching {
                ec0.core.engine.services.SystemProcessLauncher.runBlockingCommand(cmd, timeoutMs = 30_000L)
            }.getOrNull()
            val upgraded = if (result != null && result.exitCode == 0) {
                adaptiveInputSink.tryUpgradeToUinput()
            } else {
                false
            }
            refreshLinuxCapabilities()
            _statusBanner.value = if (result != null && result.exitCode == 0 && (upgraded || _linuxCapabilities.value.uinputWritable)) {
                "Remote Trackpad enabled via direct /dev/uinput (zero-latency kernel input)"
            } else if (result != null && result.exitCode == 0) {
                "Installed /dev/uinput udev rule — log out and back in to activate input group"
            } else {
                "uinput setup cancelled or failed (exit=${result?.exitCode ?: -1})"
            }
        }
    }

    fun sendCameraControl(command: CamDroidControlCommand) {
        scope.launch(Dispatchers.IO) {
            val activeSession = activeSessionOrNull()
            node.cameraCoordinator.sendControlCommand(command, activeSession)
        }
    }

    fun stopContinuityCamera() {
        scope.launch(Dispatchers.IO) {
            cameraToggleLock.lock()
            try {
                val activeSession = activeSessionOrNull()
                node.cameraCoordinator.stopCameraStream(activeSession)
                _statusBanner.value = "Continuity Camera stopped"
            } finally {
                cameraToggleLock.unlock()
            }
        }
    }

    fun installLinuxAirDropIntegration(): InstalledDesktopFiles? {
        return try {
            val installed = LinuxDesktopIntegrationGenerator.install()
            _statusBanner.value =
                "Installed file manager menus: ${installed.dolphinServiceMenu.name}, ${installed.nautilusScript.name}"
            installed
        } catch (e: Exception) {
            _statusBanner.value = "Failed to install desktop integration: ${e.message}"
            null
        }
    }

    private fun startClipboardWatchLoop() {
        clipboardWatchJob?.cancel()
        clipboardWatchJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1_200L)
                if (_autoSyncClipboard.value) {
                    val changed = clipboardBridge.pollLocalClipboardForChange()
                    if (changed != null) {
                        broadcastClipboardItem(changed)
                    }
                }
            }
        }
    }

    private fun startNotificationForwardLoop() {
        notifForwardJob?.cancel()
        notifForwardJob = scope.launch(Dispatchers.IO) {
            node.notifications.collect { list ->
                if (!_forwardNotificationsToDesktop.value) return@collect
                for (notif in list) {
                    val dedupeKey = "${notif.notifId}:${notif.timestampMs}"
                    val isNew = synchronized(forwardedNotifIds) {
                        val added = forwardedNotifIds.add(dedupeKey)
                        while (forwardedNotifIds.size > 512) {
                            forwardedNotifIds.iterator().let { it.next(); it.remove() }
                        }
                        added
                    }
                    if (isNew) {
                        notificationBridge.showDesktopNotification(notif)
                        val otp = OtpCodeExtractor.extractOtpCode(notif.title, notif.body)
                        if (otp != null) {
                            otpAutoTypeController.recordOtp(otp, notif.appName)
                        }
                    }
                }
            }
        }
    }

    // ---- Features #1..#15 Continuity Pro Actions & Background Monitors ----

    private fun startCallDuckingAndCaptureLoops() {
        callDuckingJob?.cancel()
        callDuckingJob = scope.launch(Dispatchers.IO) {
            var previouslyDucked: String? = null
            node.activeCalls.collect { calls ->
                for (call in calls) {
                    val nowDucked = callMediaDuckingCoordinator.onCallStateUpdate(call)
                    _duckedPlayerName.value = nowDucked
                    if (previouslyDucked == null && nowDucked != null) {
                        _statusBanner.value = "Auto-paused desktop media ($nowDucked) for incoming call (${call.callerName})"
                    } else if (previouslyDucked != null && nowDucked == null) {
                        _statusBanner.value = "Call ended — resumed desktop media"
                    }
                    previouslyDucked = nowDucked
                }
                if (calls.isEmpty()) {
                    _duckedPlayerName.value = null
                }
            }
        }
        captureWatcherJob?.cancel()
        captureWatcherJob = scope.launch(Dispatchers.IO) {
            launch {
                node.continuityCaptureService.lastDeliveredCapture.collect { capture ->
                    val rawBytes = capture?.inlineBase64Url?.let { runCatching { it.decodeBase64Url() }.getOrNull() }
                    if (capture != null && rawBytes != null) {
                        val ext = when (capture.mime) {
                            "application/pdf" -> "pdf"
                            "image/png" -> "png"
                            else -> "jpg"
                        }
                        val outDir = File(downloadDir, "ec0-captures").apply { mkdirs() }
                        val outFile = File(outDir, "capture-${capture.requestId.take(8)}.$ext")
                        runCatching { outFile.writeBytes(rawBytes) }
                        if (capture.mime.startsWith("image/")) {
                            runCatching {
                                clipboardBridge.applyRemoteClipboardToSystem(
                                    ClipboardItem(mime = capture.mime, bytes = rawBytes),
                                    allowSensitive = false,
                                )
                            }
                            _screenshotPreview.value = DesktopScreenshotPreview(
                                fileName = outFile.name,
                                mime = capture.mime,
                                width = capture.width,
                                height = capture.height,
                                sizeBytes = rawBytes.size.toLong(),
                                sourceKind = capture.mode,
                                previewBytes = rawBytes,
                                savedLocalPath = outFile.absolutePath,
                            )
                        }
                        _statusBanner.value = "Captured ${capture.mode} from phone — copied & saved (${outFile.name})"
                    }
                }
            }
            launch {
                node.latestScreenshotArrival.collect { arrival ->
                    if (arrival != null) {
                        val decoded = runCatching { arrival.previewBase64Url.decodeBase64Url() }.getOrNull()
                        if (decoded != null) {
                            _screenshotPreview.value = DesktopScreenshotPreview(
                                fileName = arrival.fileName,
                                mime = arrival.mime,
                                width = arrival.width,
                                height = arrival.height,
                                sizeBytes = arrival.sizeBytes,
                                sourceKind = arrival.sourceKind,
                                previewBytes = decoded,
                            )
                        }
                    }
                }
            }
            launch {
                node.biometricUnlockService.lastOutcome.collect { outcome ->
                    if (outcome != null) {
                        _statusBanner.value = outcome.detail
                    }
                }
            }
        }
    }

    private fun startMeetingAutoFocusLoop() {
        meetingFocusJob?.cancel()
        meetingFocusJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(5_000L)
                if (_meetingAutoFocusEnabled.value) {
                    runCatching { node.focusSyncService.pollMeetingAutoFocus(activeSessionOrNull()) }
                }
                val latestRtt = _linkRttSamplesMs.value.lastOrNull()
                if (latestRtt != null && node.cameraStatus.value.state == CameraStreamState.STREAMING) {
                    node.cameraStudioEffectsController.recordLinkRtt(latestRtt)
                }
                node.clipboardShelfManager.pruneExpired()
            }
        }
    }

    fun togglePhoneAudioSink() {
        scope.launch(Dispatchers.IO) {
            val active = node.audioHandoffService.status.value.active
            val session = activeSessionOrNull()
            if (active) {
                node.audioHandoffService.stopDesktopAudioRoute(session)
                _statusBanner.value = "Stopped Phone-to-PC Audio Sink"
            } else {
                if (session == null) {
                    _statusBanner.value = "Connect your paired phone to stream audio to this PC"
                    return@launch
                }
                val st = node.audioHandoffService.startDesktopAudioRoute(
                    mode = "media_sink",
                    session = session,
                )
                _statusBanner.value = if (st.active) {
                    "Phone Audio Sink active (PipeWire ${st.sampleRateHz} Hz)"
                } else {
                    "Audio Sink requires PipeWire/PulseAudio (pactl)"
                }
            }
        }
    }

    fun toggleCallAudioHandoff() {
        scope.launch(Dispatchers.IO) {
            val st = node.audioHandoffService.status.value
            val session = activeSessionOrNull()
            if (st.active && st.mode == "call_duplex") {
                node.audioHandoffService.stopDesktopAudioRoute(session)
                _statusBanner.value = "Returned call audio to phone"
            } else {
                if (session == null) {
                    _statusBanner.value = "Connect your paired phone to route call audio to PC"
                    return@launch
                }
                val res = node.audioHandoffService.startDesktopAudioRoute(
                    mode = "call_duplex",
                    session = session,
                )
                _statusBanner.value = if (res.active) {
                    "Full-duplex call audio routed to PC headset"
                } else {
                    "Call audio routing requires PipeWire/PulseAudio"
                }
            }
        }
    }

    fun requestPhoneCapture(mode: String, autoPaste: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect a paired phone to insert $mode"
                return@launch
            }
            val req = node.continuityCaptureService.requestCaptureFromPhone(
                mode = mode,
                autoPaste = autoPaste,
                session = session,
            )
            _statusBanner.value = "Requested $mode from paired phone (${req.requestId.take(6)})"
        }
    }

    fun toggleSidecarDisplay(width: Int = 1920, height: Int = 1080, fps: Int = 60) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (node.sidecarDisplayService.state.value.active) {
                node.sidecarDisplayService.stopSidecar(session)
                _statusBanner.value = "Stopped Sidecar wireless second display"
            } else {
                if (session == null) {
                    _statusBanner.value = "Connect your paired Android tablet/phone first to start Sidecar"
                    return@launch
                }
                val state = node.sidecarDisplayService.startSidecar(
                    cmd = SidecarStartCommand(width = width, height = height, fps = fps),
                    session = session,
                )
                _statusBanner.value = if (state.active) {
                    "Sidecar second display active (${width}x${height}@${fps}fps)"
                } else {
                    "Sidecar requires ffmpeg + connected Android tablet/phone"
                }
            }
        }
    }

    fun requestSmsSync() {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect your paired phone to sync SMS threads"
                return@launch
            }
            node.smsInboxService.requestSync(session)
        }
    }

    fun sendSmsMessage(address: String, body: String): Boolean {
        val session = activeSessionOrNull()
        if (session == null) {
            _statusBanner.value = "Connect your paired phone before sending SMS"
            return false
        }
        val ok = runCatching {
            node.smsInboxService.sendSms(
                recipientAddress = address,
                body = body,
                session = session,
            )
            true
        }.getOrDefault(false)
        _statusBanner.value = if (ok) "Sent SMS to $address" else "Could not send SMS (check number/format)"
        return ok
    }

    fun autoTypeLatestOtp(): Boolean {
        val ok = otpAutoTypeController.consumeAndAutoType()
        _statusBanner.value = if (ok) {
            "Auto-typed 2FA OTP code (ephemeral)"
        } else {
            "No fresh 2FA OTP code waiting (expires after 60s)"
        }
        return ok
    }

    fun setFocusMode(mode: String) {
        scope.launch(Dispatchers.IO) {
            val (st, syncedCount) = node.broadcastFocusModeToAll(mode = mode, source = "manual")
            _statusBanner.value = when {
                syncedCount > 1 -> "Focus mode synced to $syncedCount devices: ${st.mode.uppercase()}"
                syncedCount == 1 -> "Focus mode synced: ${st.mode.uppercase()}"
                else -> "Focus mode set locally: ${st.mode.uppercase()}"
            }
        }
    }

    fun setMeetingAutoFocusEnabled(enabled: Boolean) {
        _meetingAutoFocusEnabled.value = enabled
        _statusBanner.value = if (enabled) {
            "Meeting Auto-Focus enabled (monitors active PipeWire mic streams)"
        } else {
            "Meeting Auto-Focus disabled"
        }
    }

    fun publishLocalBrowserTab(url: String, title: String = "", mediaPositionSec: Long = 0L) {
        scope.launch(Dispatchers.IO) {
            if (node.activeSessions().isEmpty()) {
                _statusBanner.value = "Connect a paired device to hand off browser tabs"
                return@launch
            }
            runCatching {
                val info = BrowserTabHandoffInfo(
                    tabId = "tab-${System.currentTimeMillis()}",
                    url = url,
                    title = title,
                    mediaPositionSec = mediaPositionSec.toInt().coerceAtLeast(0),
                    timestampMs = System.currentTimeMillis(),
                )
                val sent = node.broadcastBrowserTabToAll(info)
                _statusBanner.value = if (sent > 1) {
                    "Handed off browser tab to $sent devices"
                } else {
                    "Handed off browser tab to paired device"
                }
            }.onFailure { e ->
                _statusBanner.value = "Rejected unsafe tab URL: ${e.message}"
            }
        }
    }

    fun openActiveRemoteBrowserTab() {
        val tab = node.browserTabHandoffService.activeRemoteTab.value ?: return
        val resumeUrl = BrowserTabHandoffService.buildResumeUrl(tab)
        scope.launch(Dispatchers.IO) {
            runCatching {
                SystemProcessLauncher.runBlockingCommand(listOf("xdg-open", resumeUrl), timeoutMs = 4_000L)
            }
            _statusBanner.value = "Resumed tab: ${tab.title.ifBlank { resumeUrl }}"
        }
    }

    fun toggleWifiDirectTurbo() {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            node.transportFailoverCoordinator.requestWifiDirectTurbo(session)
            _statusBanner.value = if (session != null) {
                "Requested Wi-Fi Direct 5 GHz Turbo channel upgrade"
            } else {
                "Connect a paired device to enable Wi-Fi Direct Turbo"
            }
        }
    }

    fun updateCameraStudioEffects(transform: (CameraEffectsCommand) -> CameraEffectsCommand) {
        scope.launch(Dispatchers.IO) {
            val updated = node.cameraStudioEffectsController.updateEffects(transform)
            activeSessionOrNull()?.let { s ->
                runCatching { node.cameraStudioEffectsController.sendEffects(updated, s) }
            }
            // Live-reload the desktop ffmpeg v4l2loopback filter graph when streaming
            // so Center Stage / Portrait Blur / Desk View take effect immediately in OBS!
            if (node.cameraStatus.value.state == CameraStreamState.STREAMING) {
                node.cameraCoordinator.reconfigureActiveSinkForEffects()
            }
            _statusBanner.value = "Updated Continuity Camera Studio Effects"
        }
    }

    fun toggleClipboardShelfPin(entryId: String) {
        node.clipboardShelfManager.togglePin(entryId)
    }

    fun copyClipboardShelfEntry(entryId: String) {
        val entry = node.clipboardShelfManager.entries.value.firstOrNull { it.id == entryId } ?: return
        pushTextClipboard(entry.fullText ?: entry.previewText, isSensitive = entry.isSensitive)
    }

    fun undoLastRemoteClipboard() {
        val restored = node.clipboardShelfManager.consumeUndoSnapshot() ?: return
        scope.launch(Dispatchers.IO) {
            clipboardBridge.applyRemoteClipboardToSystem(restored, allowSensitive = restored.isSensitive)
            _statusBanner.value = "Restored previous desktop clipboard"
        }
    }

    fun dismissClipboardToast() {
        node.clipboardShelfManager.dismissToast()
    }

    fun clearUnpinnedClipboard() {
        node.clipboardShelfManager.clearUnpinned()
        _statusBanner.value = "Cleared unpinned items from clipboard shelf"
    }

    fun startWebDavPhoneMount(dataSource: VfsMountDataSource) {
        scope.launch(Dispatchers.IO) {
            startWebDavPhoneMountBlocking(dataSource)
        }
    }

    fun startWebDavPhoneMountBlocking(dataSource: VfsMountDataSource): String? {
        webDavLock.lock()
        try {
            webDavMountServer?.let { existing ->
                val url = _webDavMountUrl.value
                if (!url.isNullOrBlank()) return url
                runCatching { existing.close() }
                webDavMountServer = null
            }
            val srv = VfsLoopbackWebDavServer(dataSource = dataSource)
            srv.start()
            webDavMountServer = srv
            _webDavMountUrl.value = srv.mountUrl
            // Attempt GVFS mount in a bounded window so ~/Ec0-Phone opens directly in Files/Dolphin (V2).
            val gvfsDir = runCatching { srv.mountViaGio(timeoutMs = 2_500L) }.getOrNull()
            val symlink = srv.syncPhoneDriveSymlink(targetDir = gvfsDir ?: srv.resolveGvfsMountDirectory())
            _phoneDriveSymlinkPath.value = symlink?.toString()
            _statusBanner.value = if (symlink != null) {
                "Phone Drive mounted at $symlink (${srv.mountUrl})"
            } else {
                "Phone Drive WebDAV live at ${srv.mountUrl} (browse below or open in Files)"
            }
            return srv.mountUrl
        } catch (e: Exception) {
            _statusBanner.value = "WebDAV mount failed: ${e.message}"
            return null
        } finally {
            webDavLock.unlock()
        }
    }

    fun openPhoneDriveInFileManager() {
        scope.launch(Dispatchers.IO) {
            val srv = webDavLock.let { lock ->
                lock.lock()
                try { webDavMountServer } finally { lock.unlock() }
            }
            if (srv == null) {
                _statusBanner.value = "Mount Phone Drive first to open it in Files / Dolphin"
                return@launch
            }
            val commands = srv.buildOpenInFileManagerCommands()
            var launchedCmd: String? = null
            for (argv in commands) {
                val ok = runCatching {
                    val proc = ProcessBuilder(argv)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                    // Wait briefly so failing launchers (e.g. `gio open dav://` without gvfs-dav)
                    // report non-zero exit instead of falsely succeeding.
                    val exited = proc.waitFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (exited) proc.exitValue() == 0 else proc.isAlive
                }.getOrDefault(false)
                if (ok) {
                    launchedCmd = argv.firstOrNull()
                    break
                }
            }
            srv.syncPhoneDriveSymlink()?.let { _phoneDriveSymlinkPath.value = it.toString() }
            _statusBanner.value = if (launchedCmd != null) {
                "Opened Phone Drive in $launchedCmd (${srv.mountUrl})"
            } else {
                "Connect file manager to webdav://ec0@127.0.0.1:${srv.boundPort}/ (install dolphin or gvfs-dav)"
            }
        }
    }

    fun stopWebDavPhoneMount() {
        webDavLock.lock()
        try {
            runCatching { webDavMountServer?.close() }
            webDavMountServer = null
            _webDavMountUrl.value = null
            _phoneDriveSymlinkPath.value = null
            _statusBanner.value = "Unmounted Phone Drive loopback WebDAV"
        } finally {
            webDavLock.unlock()
        }
    }

    fun dismissPendingOtp() {
        otpAutoTypeController.clear()
    }

    fun dismissBrowserTabHandoff() {
        node.browserTabHandoffService.dismissActiveRemoteTab()
    }

    fun sendCurrentClipboardUrlToPhone() {
        scope.launch(Dispatchers.IO) {
            // Wayland/X11 native clipboard bridge first (AWT Toolkit.systemClipboard often returns
            // empty or stale text under Wayland compositors like Hyprland/Sway).
            val raw = clipboardBridge.readCurrentText()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: runCatching {
                    val cb = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                    cb.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
                }.getOrNull()?.trim().orEmpty()
            val safeUrl = runCatching {
                ec0.core.engine.protocol.HandoffProtocol.validateSafeHandoffUrl(raw)
            }.getOrNull()
            if (safeUrl == null) {
                _statusBanner.value = "Copy an http:// or https:// link first to hand it off to your phone"
                return@launch
            }
            sendUrlHandoffToPhone(safeUrl)
        }
    }

    fun copyScreenshotPreview() {
        val preview = _screenshotPreview.value ?: return
        scope.launch(Dispatchers.IO) {
            val ok = clipboardBridge.applyRemoteClipboardToSystem(
                ClipboardItem(mime = preview.mime, bytes = preview.previewBytes),
                allowSensitive = false,
            )
            _statusBanner.value = if (ok) {
                "Copied ${preview.fileName} to Linux clipboard"
            } else {
                "Install wl-clipboard or xclip to copy images automatically"
            }
        }
    }

    fun saveScreenshotPreview() {
        val preview = _screenshotPreview.value ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val outDir = File(downloadDir, "ec0-screenshots").apply { mkdirs() }
                val safeName = ec0.core.engine.protocol.ScreenshotContinuityProtocol.sanitizeFileName(preview.fileName)
                val outFile = File(outDir, safeName)
                outFile.writeBytes(preview.previewBytes)
                _screenshotPreview.value = preview.copy(savedLocalPath = outFile.absolutePath)
                _statusBanner.value = "Saved ${outFile.name} to ${outDir.absolutePath}"
            }.onFailure { err ->
                _statusBanner.value = "Could not save screenshot: ${err.message}"
            }
        }
    }

    fun dismissScreenshotPreview() {
        _screenshotPreview.value = null
        node.dismissLatestScreenshotArrival()
    }

    fun requestBiometricDesktopUnlock(action: String = ec0.core.engine.protocol.UnlockChallengeCommand.ACTION_UNLOCK_SESSION) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect your paired phone first to request biometric unlock"
                return@launch
            }
            node.biometricUnlockService.issueDesktopUnlockChallenge(session = session, action = action)
            _statusBanner.value = "Sent biometric unlock challenge to ${session.peerAlias} — tap fingerprint on phone"
        }
    }

    fun runHealthDiagnostics() {
        scope.launch(Dispatchers.IO) {
            val runner = SystemHealthDiagnosticsRunner(
                keystoreBackendProvider = { _keySealerBackend.value },
                blindRelayProvider = { node.blindRelayConfig },
            )
            val results = runner.runAllChecks()
            _diagnosticChecks.value = results
            val warns = results.count { it.severity != ec0.core.engine.services.DiagnosticSeverity.OK }
            _statusBanner.value = if (warns == 0) {
                "All ${results.size} system health checks passed"
            } else {
                "Health diagnostics: ${results.size - warns}/${results.size} ready ($warns action items)"
            }
        }
    }

    fun exportRedactedSupportBundle(): File? {
        return runCatching {
            val checks = _diagnosticChecks.value.ifEmpty {
                SystemHealthDiagnosticsRunner(
                    keystoreBackendProvider = { _keySealerBackend.value },
                    blindRelayProvider = { node.blindRelayConfig },
                ).runAllChecks()
            }
            val file = SupportBundleExporter.exportRedactedBundle(
                configDir = EncryptedIdentityStore.defaultConfigDir(),
                appVersion = "1.0.0",
                checks = checks,
                logs = node.diagnosticRingBuffer.snapshot(),
            )
            _statusBanner.value = "Exported PII-redacted support bundle: ${file.name}"
            file
        }.getOrNull()
    }

    private fun handleDaemonIpcCommand(cmd: String, payload: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject {
        return when (cmd) {
            "status" -> buildJsonObject {
                put("ok", true)
                put("alias", desktopAlias)
                put("port", node.boundServerPort)
                put("paired_count", node.pinnedPeers.value.size)
                put("connected_count", node.connectionStates.value.values.count { it == EngineConnectionState.CONNECTED })
                put("focus_mode", node.focusSyncService.focusState.value.mode)
                put("audio_sink_active", node.audioHandoffService.status.value.active)
                put("sidecar_active", node.sidecarDisplayService.state.value.active)
                put("webdav_url", _webDavMountUrl.value ?: "")
            }
            "auto_type_otp" -> {
                val ok = autoTypeLatestOtp()
                buildJsonObject { put("ok", ok); put("message", _statusBanner.value) }
            }
            "open_command_palette" -> {
                requestWindowVisibility(true)
                triggerCommandPalette()
                buildJsonObject { put("ok", true) }
            }
            "show_window" -> {
                requestWindowVisibility(true)
                buildJsonObject { put("ok", true) }
            }
            "hide_window" -> {
                requestWindowVisibility(false)
                buildJsonObject { put("ok", true) }
            }
            "sync_clipboard" -> {
                syncLocalClipboardNow()
                buildJsonObject { put("ok", true); put("message", _statusBanner.value) }
            }
            "open_uri" -> {
                val uri = (payload["uri"] as? JsonPrimitive)?.content?.trim().orEmpty()
                requestWindowVisibility(true)
                if (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)) {
                    publishLocalBrowserTab(uri, title = "Handoff Link", mediaPositionSec = 0L)
                } else if (uri.isNotBlank()) {
                    _statusBanner.value = "Opened continuity link: ${uri.take(64)}"
                }
                buildJsonObject { put("ok", true); put("uri", uri) }
            }
            "set_focus" -> {
                val mode = (payload["mode"] as? JsonPrimitive)?.content ?: FocusSyncProtocol.MODE_DND
                setFocusMode(mode)
                buildJsonObject { put("ok", true); put("mode", mode) }
            }
            "handoff_tab" -> {
                val url = (payload["url"] as? JsonPrimitive)?.content ?: ""
                val title = (payload["title"] as? JsonPrimitive)?.content ?: ""
                val pos = (payload["media_position_sec"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                publishLocalBrowserTab(url, title, pos)
                buildJsonObject { put("ok", true); put("url", url) }
            }
            "ring_phone" -> {
                triggerFindMyPhone(true)
                buildJsonObject { put("ok", true) }
            }
            "capture_photo" -> {
                requestPhoneCapture(ContinuityCaptureProtocol.MODE_PHOTO)
                buildJsonObject { put("ok", true) }
            }
            "capture_scan" -> {
                requestPhoneCapture(ContinuityCaptureProtocol.MODE_DOCUMENT_SCAN)
                buildJsonObject { put("ok", true) }
            }
            "diagnose" -> {
                runHealthDiagnostics()
                buildJsonObject { put("ok", true) }
            }
            "mount_vfs" -> {
                val ds = webDavDataSourceProvider?.invoke()
                if (ds == null) {
                    buildJsonObject { put("ok", false); put("error", "vfs_bridge_not_ready") }
                } else {
                    val url = startWebDavPhoneMountBlocking(ds)
                    if (url != null) {
                        buildJsonObject { put("ok", true); put("webdav_url", url) }
                    } else {
                        buildJsonObject { put("ok", false); put("error", "mount_failed") }
                    }
                }
            }
            "unmount_vfs" -> {
                stopWebDavPhoneMount()
                buildJsonObject { put("ok", true) }
            }
            else -> buildJsonObject { put("ok", false); put("error", "unknown_command") }
        }
    }

    private fun normalizeCameraResolutionLabel(raw: String): String = when (raw.trim().lowercase()) {
        "1920x1080", "1080p", "fhd" -> "1080p"
        "1280x720", "720p", "hd" -> "720p"
        "3840x2160", "2160p", "4k" -> "2160p"
        else -> raw.trim().lowercase()
    }

    private fun activeSessionOrNull() =
        _selectedPeerDeviceId.value?.let { node.activeSessionFor(it) }
            ?: targetPeerDeviceIds().firstNotNullOfOrNull { node.activeSessionFor(it) }

    private fun targetPeerDeviceIds(): Set<String> {
        val selected = _selectedPeerDeviceId.value
        val pinned = node.pinnedPeers.value.map { it.deviceId.lowercase() }
        val connected = node.connectionStates.value.keys
        return linkedSetOf<String>().apply {
            if (selected != null) add(selected)
            addAll(pinned)
            addAll(connected)
        }
    }

    override fun close() {
        pairingQrRefreshJob?.cancel()
        pairingQrPeerObserverJob?.cancel()
        reconnectJob?.cancel()
        presenceBeaconJob?.cancel()
        presenceAuthJob?.cancel()
        batteryAlertJob?.cancel()
        mprisPollJob?.cancel()
        clipboardWatchJob?.cancel()
        notifForwardJob?.cancel()
        desktopNotifMonitorJob?.cancel()
        callDuckingJob?.cancel()
        meetingFocusJob?.cancel()
        captureWatcherJob?.cancel()
        scrubJob?.cancel()
        runCatching { webDavMountServer?.close() }
        runCatching { desktopNotificationMonitor?.stop() }
        runCatching { dbusMonitorProcessRef.getAndSet(null)?.destroyForcibly() }
        runCatching { screenEdgeWatcher.close() }
        runCatching { bleProximityScanner.close() }
        runCatching { adaptiveInputSink.close() }
        runCatching { daemonIpcServer?.close() }
        node.close()
    }
}
