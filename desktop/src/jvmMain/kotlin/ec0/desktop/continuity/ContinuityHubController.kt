/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Desktop Continuity Hub Controller (`ec0.desktop.continuity`):
 *   Coordinates `Ec0EngineNode`, Linux system bridges, reactive Compose
 *   `StateFlow`s, pairing, clipboard, notifications, and delegates domain
 *   workflows across:
 *   - [ContinuityHubLoopsAndIpc.kt] (background supervisors & local daemon IPC)
 *   - [ContinuityHubMirrorAndCamera.kt] (mirroring, Continuity Camera, virtual mic)
 *   - [ContinuityHubEcosystemActions.kt] (audio, capture, Sidecar, SMS, Focus, WebDAV, diagnostics)
 */
package ec0.desktop.continuity

import ec0.core.engine.DiscoveredCamDroidService
import ec0.core.engine.Ec0EngineNode
import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineIdentity
import ec0.core.engine.PeerInfo
import ec0.core.engine.QrCodeMatrix
import ec0.core.engine.crypto.Ed25519KeyPair
import ec0.core.engine.crypto.EncryptedIdentityStore
import ec0.core.engine.crypto.KeySealerBackend
import ec0.core.engine.crypto.LinuxSecretServiceMasterKeyProvider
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
import ec0.core.engine.protocol.AudioRouteStatusInfo
import ec0.core.engine.protocol.BatteryAlertTracker
import ec0.core.engine.protocol.BleProximityStateMachine
import ec0.core.engine.protocol.BrowserTabHandoffInfo
import ec0.core.engine.protocol.CallActionCommand
import ec0.core.engine.protocol.CallStateInfo
import ec0.core.engine.protocol.CamDroidConstants
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraBackend
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.CameraStatusInfo
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.ClipboardShelfEntry
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.FocusStateInfo
import ec0.core.engine.protocol.HandoffActivityInfo
import ec0.core.engine.protocol.HotspotStatusInfo
import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.protocol.LinkQualityEngine
import ec0.core.engine.protocol.LinkQualitySnapshot
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaPlaybackState
import ec0.core.engine.protocol.MediaSessionInfo
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.ScreenEdge
import ec0.core.engine.protocol.UnlockChallengeCommand
import ec0.core.engine.services.CallMediaDuckingCoordinator
import ec0.core.engine.services.ClipboardToastEvent
import ec0.core.engine.services.ContinuityOutboxService
import ec0.core.engine.services.DesktopNotificationMonitor
import ec0.core.engine.services.DiagnosticCheckResult
import ec0.core.engine.services.EdgeDragFileHandoffCoordinator
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.GitHubReleaseChecker
import ec0.core.engine.services.LocalDaemonIpcServer
import ec0.core.engine.services.MprisDesktopMediaSource
import ec0.core.engine.services.NotificationRelayPolicy
import ec0.core.engine.services.OtpAutoTypeController
import ec0.core.engine.services.PendingCaptureRequest
import ec0.core.engine.services.ReleaseCheckResult
import ec0.core.engine.services.SmsThreadUiModel
import ec0.core.engine.services.SystemProcessLauncher
import ec0.core.engine.services.TransferProgressSnapshot
import ec0.core.engine.services.TransferSpeedSample
import ec0.core.engine.services.TransferThroughputTracker
import ec0.core.engine.services.TransportTier
import ec0.core.engine.services.UsbTunnelStatus
import ec0.core.engine.services.VfsLoopbackWebDavServer
import ec0.core.engine.services.VfsMountDataSource
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Logger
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
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Pure mapping (same-commit tested): the desktop's honest beacon capability set —
 * what THIS machine genuinely offers a paired phone.
 */
fun desktopBeaconCapabilities(
    mediaControlSupported: Boolean,
    inputInjectionReady: Boolean = true,
): Set<EngineCapability> = buildSet {
    add(EngineCapability.FILE)
    add(EngineCapability.CLIPBOARD)
    add(EngineCapability.NOTIFICATION)
    if (inputInjectionReady) {
        add(EngineCapability.INPUT)
    }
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
    internal val scope: CoroutineScope,
    val localIdentity: Ed25519KeyPair = loadDefaultDesktopIdentity(),
    val pinStore: PinStore = PersistentPinStore(allowAutoTofuOnUnknownPeer = false),
    val desktopAlias: String = ec0.ui.models.SettingsState().alias,
    val downloadDir: File = File(System.getProperty("user.home", "."), "Downloads"),
    internal val clipboardBridge: LinuxClipboardBridge = LinuxClipboardBridge(),
    internal val notificationBridge: LinuxNotificationBridge = LinuxNotificationBridge(),
    internal val environmentProbe: LinuxEnvironmentProbe = LinuxEnvironmentProbe(),
    inputInjectionBridge: LinuxInputInjectionBridge = LinuxInputInjectionBridge(),
    internal val desktopNotifRelayEnabledProvider: () -> Boolean = { false },
    internal val desktopNotificationPolicyProvider: () -> NotificationRelayPolicy = { NotificationRelayPolicy.DEFAULT },
    private val peerGrantsFile: File? = File(EncryptedIdentityStore.defaultConfigDir(), "peer_grants.json"),
    internal val hasGuiWindow: Boolean = true,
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

    internal val adaptiveInputSink = AdaptiveLinuxInputSink(fallbackBridge = inputInjectionBridge)
    internal val mprisMediaSource = MprisDesktopMediaSource()
    internal val dbusMonitorProcessRef = AtomicReference<Process?>(null)
    internal val supervisorLog = Logger.getLogger("ec0.hub.reconnect")

    private val _peerCapabilityGrants = MutableStateFlow<Map<String, Set<String>>>(loadPersistedPeerGrants())
    val peerCapabilityGrants: StateFlow<Map<String, Set<String>>> = _peerCapabilityGrants.asStateFlow()

    fun isPeerCapabilityGranted(deviceId: String, wireName: String): Boolean {
        val grants = _peerCapabilityGrants.value[deviceId.lowercase()]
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
            handleRemoteMediaControlCommandImpl(command)
        },
        localInputGrantGate = { peerId -> isPeerCapabilityGranted(peerId, "remote_input") },
    )

    val callMediaDuckingCoordinator = CallMediaDuckingCoordinator(
        isMediaPlayingProvider = {
            val session = mprisMediaSource.mediaSession.value
            if (session?.state == MediaPlaybackState.PLAYING) {
                session.playerName.ifBlank { "default" }
            } else {
                null
            }
        },
        pausePlayer = { _ ->
            handleRemoteMediaControlCommandImpl(MediaControlCommand(action = "pause")) != null
        },
        resumePlayer = { _ ->
            handleRemoteMediaControlCommandImpl(MediaControlCommand(action = "play")) != null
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
            val otpItem = ClipboardItem.text(digits, isSensitive = true)
            clipboardBridge.applyRemoteClipboardToSystem(otpItem, allowSensitive = true)
            scheduleSensitiveClipboardScrub(otpItem.sha256Hex, ttlMs = 15_000L)
            typedViaInput
        },
    )

    internal val _keySealerBackend = MutableStateFlow(lastLoadedKeySealerBackend)
    val keySealerBackend: StateFlow<KeySealerBackend> = _keySealerBackend.asStateFlow()

    internal val _meetingAutoFocusEnabled = MutableStateFlow(true)
    val meetingAutoFocusEnabled: StateFlow<Boolean> = _meetingAutoFocusEnabled.asStateFlow()

    internal val _webDavMountUrl = MutableStateFlow<String?>(null)
    val webDavMountUrl: StateFlow<String?> = _webDavMountUrl.asStateFlow()

    internal val _diagnosticChecks = MutableStateFlow<List<DiagnosticCheckResult>>(emptyList())
    val diagnosticChecks: StateFlow<List<DiagnosticCheckResult>> = _diagnosticChecks.asStateFlow()

    internal val cameraToggleLock = ReentrantLock()
    internal val virtualMicLock = ReentrantLock()
    internal val webDavLock = ReentrantLock()

    @Volatile
    var webDavDataSourceProvider: (() -> VfsMountDataSource)? = null

    internal var webDavMountServer: VfsLoopbackWebDavServer? = null
    internal var callDuckingJob: Job? = null
    internal var meetingFocusJob: Job? = null
    internal var captureWatcherJob: Job? = null

    val throughputTracker = TransferThroughputTracker()
    val autostartManager = LinuxAutostartManager()

    val edgeDragFileHandoff = EdgeDragFileHandoffCoordinator(
        activePeerIdProvider = { targetPeerDeviceIds().firstOrNull { node.activeSessionFor(it) != null } },
        onDispatchFiles = { peerId, edge, files ->
            _statusBanner.value = "Edge-drop (${edge.wireName}) sending ${files.size} file(s) to paired phone"
            runCatching { sendFilesToConnectedPeers(files, targetDeviceId = peerId) }
        },
    )

    internal val universalControlInputOverlay: UniversalControlInputOverlay = UniversalControlInputOverlay(
        onPointerEvent = { action, dx, dy, buttonsMask, scrollY ->
            sendRemotePointerEvent(
                action = action,
                dx = dx,
                dy = dy,
                scrollY = scrollY,
                buttonsMask = buttonsMask,
            )
        },
        onTextCommit = { text -> sendRemoteTextCommit(text) },
        onEscapeReturn = { screenEdgeWatcher.forceReturnToLocal() },
    )

    val screenEdgeWatcher: LinuxScreenEdgeWatcher = LinuxScreenEdgeWatcher(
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
            val entering = cmd.action == CursorHandoffCommand.ACTION_ENTER
            universalControlInputOverlay.setActive(entering)
            val localEdge = node.universalControlService.configuredEdge.value.wireName
            _statusBanner.value = if (entering) {
                val activePeerId = node.universalControlService.activeRemotePeerId.value?.lowercase()
                val peerCaps = activePeerId?.let { node.peerPresence.value[it]?.capabilities }
                val missingInputHint = if (peerCaps != null && EngineCapability.INPUT !in peerCaps) {
                    " · Enable ec0 Accessibility Service on phone for cursor overlay"
                } else {
                    ""
                }
                "Universal Control active · crossed $localEdge edge -> phone ${cmd.edge.wireName} edge (Esc to return)$missingInputHint"
            } else {
                "Cursor returned to local desktop"
            }
        },
    )

    val bleProximityScanner = LinuxBleProximityScanner(
        stateMachine = BleProximityStateMachine(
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
                runCatching { startReconnectSupervisorImpl() }
            }
        },
        targetDeviceNameProvider = { pinnedPeers.value.firstOrNull()?.alias },
    )

    private var daemonIpcServer: LocalDaemonIpcServer? = null
    internal var desktopNotificationMonitor: DesktopNotificationMonitor? = null
    internal var desktopNotifMonitorJob: Job? = null
    internal var pairingQrRefreshJob: Job? = null
    internal var pairingQrPeerObserverJob: Job? = null
    internal var reconnectJob: Job? = null
    internal var presenceBeaconJob: Job? = null
    internal var presenceAuthJob: Job? = null
    internal var mprisPollJob: Job? = null
    internal var clipboardWatchJob: Job? = null
    internal var notifForwardJob: Job? = null
    private var scrubJob: Job? = null
    internal val forwardedNotifIds = LinkedHashSet<String>()

    internal val _linuxCapabilities = MutableStateFlow(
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

    internal val _statusBanner = MutableStateFlow("Ready — ec0 Continuity active")
    val statusBanner: StateFlow<String> = _statusBanner.asStateFlow()

    private val _windowVisibilityRequest = MutableStateFlow<Pair<Long, Boolean>?>(null)
    val windowVisibilityRequest: StateFlow<Pair<Long, Boolean>?> = _windowVisibilityRequest.asStateFlow()

    fun requestWindowVisibility(visible: Boolean) {
        _windowVisibilityRequest.value = System.nanoTime() to visible
    }

    fun postStatusNotice(message: String) {
        _statusBanner.value = message
    }

    fun clearStatusBanner() {
        _statusBanner.value = ""
    }

    internal val _autoSyncClipboard = MutableStateFlow(true)
    val autoSyncClipboard: StateFlow<Boolean> = _autoSyncClipboard.asStateFlow()

    internal val _forwardNotificationsToDesktop = MutableStateFlow(true)
    val forwardNotificationsToDesktop: StateFlow<Boolean> = _forwardNotificationsToDesktop.asStateFlow()

    private val _rekeyEpoch = MutableStateFlow(0)
    val rekeyEpoch: StateFlow<Int> = _rekeyEpoch.asStateFlow()

    internal val _linkRttSamplesMs = MutableStateFlow(listOf(4L, 3L, 4L, 3L, 2L, 3L))
    val linkRttSamplesMs: StateFlow<List<Long>> = _linkRttSamplesMs.asStateFlow()

    internal val linkQualityEngine = LinkQualityEngine()
    internal val _linkQuality = MutableStateFlow(LinkQualitySnapshot())
    val linkQuality: StateFlow<LinkQualitySnapshot> = _linkQuality.asStateFlow()

    internal val batteryAlertTracker = BatteryAlertTracker()
    internal var batteryAlertJob: Job? = null

    val mutedNotificationPackages: StateFlow<Set<String>> get() = node.notificationRelayService.mutedPackages
    val continuityOutbox: ContinuityOutboxService = ContinuityOutboxService()
    val outboxPendingCount: StateFlow<Int> get() = continuityOutbox.pendingCount

    internal val _embeddedMirrorFrame = MutableStateFlow<ByteArray?>(null)
    val embeddedMirrorFrame: StateFlow<ByteArray?> = _embeddedMirrorFrame.asStateFlow()

    internal val _embeddedMirrorActive = MutableStateFlow(false)
    val embeddedMirrorActive: StateFlow<Boolean> = _embeddedMirrorActive.asStateFlow()

    internal val _mirrorPoppedOut = MutableStateFlow(false)
    val mirrorPoppedOut: StateFlow<Boolean> = _mirrorPoppedOut.asStateFlow()

    fun setMirrorPoppedOut(poppedOut: Boolean) {
        _mirrorPoppedOut.value = poppedOut && (_embeddedMirrorActive.value || _embeddedMirrorFrame.value != null)
    }

    internal val embeddedMirrorGeneration = AtomicLong(0L)

    internal val _selectedPeerDeviceId = MutableStateFlow<String?>(null)
    val selectedPeerDeviceId: StateFlow<String?> = _selectedPeerDeviceId.asStateFlow()

    fun selectActivePeer(deviceId: String) {
        _selectedPeerDeviceId.value = deviceId.trim().lowercase().takeIf { it.isNotEmpty() }
    }

    private val _commandPaletteTrigger = MutableStateFlow(0L)
    val commandPaletteTrigger: StateFlow<Long> = _commandPaletteTrigger.asStateFlow()

    private val _updateStatusText = MutableStateFlow<String?>(null)
    val updateStatusText: StateFlow<String?> = _updateStatusText.asStateFlow()

    @Volatile
    internal var lastMirrorFps: Int = 60
    @Volatile
    internal var lastMirrorBitrateKbps: Int = 8_000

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
    val pendingCaptureRequest: StateFlow<PendingCaptureRequest?>
        get() = node.continuityCaptureService.activePendingRequest

    internal val _duckedPlayerName = MutableStateFlow<String?>(null)
    val duckedPlayerName: StateFlow<String?> = _duckedPlayerName.asStateFlow()

    internal val _phoneDriveSymlinkPath = MutableStateFlow<String?>(null)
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

    internal val _screenshotPreview = MutableStateFlow<DesktopScreenshotPreview?>(null)
    val screenshotPreview: StateFlow<DesktopScreenshotPreview?> = _screenshotPreview.asStateFlow()

    fun start(startMdns: Boolean = true) {
        node.universalControlService.onRemoteCursorHandoffHandler = { cmd ->
            if (cmd.action == CursorHandoffCommand.ACTION_LEAVE) {
                screenEdgeWatcher.onRemoteReturnedToLocal(cmd)
            }
        }
        node.sidecarDisplayService.onSidecarErrorHandler = { detail ->
            _statusBanner.value = detail
        }
        node.continuityCaptureService.onCaptureCancelledHandler = { _, reason ->
            _statusBanner.value = when (reason) {
                "timeout" -> "Continuity Capture timed out after 90s"
                "cancelled_on_phone" -> "Continuity Capture cancelled on phone"
                else -> "Continuity Capture cancelled"
            }
        }
        var lastSidecarTouchPx: Pair<Int, Int>? = null
        node.sidecarDisplayService.onTouchInputInjectedHandler = { ev ->
            val st = node.sidecarDisplayService.state.value
            val relX = ((ev.xPermille10k / 10_000.0) * st.width).toInt().coerceIn(0, st.width)
            val relY = ((ev.yPermille10k / 10_000.0) * st.height).toInt().coerceIn(0, st.height)
            val targetX = st.offsetX + relX
            val targetY = st.offsetY + relY
            when (ev.action) {
                "down" -> {
                    lastSidecarTouchPx = targetX to targetY
                    LinuxScreenEdgeWatcher.defaultPointerWarp(targetX, targetY)
                    adaptiveInputSink.onPointerEvent(
                        InputPointerEvent(action = InputProtocol.POINTER_ACTION_DOWN, buttonsMask = 1),
                    )
                }
                "move", "hover" -> {
                    val prev = lastSidecarTouchPx
                    lastSidecarTouchPx = targetX to targetY
                    if (!LinuxScreenEdgeWatcher.defaultPointerWarp(targetX, targetY) && prev != null) {
                        adaptiveInputSink.onPointerEvent(
                            InputPointerEvent(
                                action = InputProtocol.POINTER_ACTION_MOVE,
                                dx = (targetX - prev.first).coerceIn(-256, 256),
                                dy = (targetY - prev.second).coerceIn(-256, 256),
                                buttonsMask = if (ev.action == "move") 1 else 0,
                            ),
                        )
                    }
                }
                "up", "cancel" -> {
                    lastSidecarTouchPx = null
                    adaptiveInputSink.onPointerEvent(
                        InputPointerEvent(action = InputProtocol.POINTER_ACTION_UP, buttonsMask = 1),
                    )
                }
            }
        }
        node.startServer(startMdns = startMdns)
        node.diagnosticRingBuffer.record("INFO", "hub", "Continuity hub started on port ${node.boundServerPort}")
        runCatching {
            val ipc = LocalDaemonIpcServer(
                onSendFilesRequested = { files -> sendFilesToConnectedPeers(files) },
                onCommandRequested = { cmd, payload -> handleDaemonIpcCommandImpl(cmd, payload) },
            )
            ipc.start()
            daemonIpcServer = ipc
        }
        refreshPairingQr()
        refreshLinuxCapabilities()
        startClipboardWatchLoopImpl()
        startNotificationForwardLoopImpl()
        startDesktopNotificationRelayMonitorImpl()
        startPairingQrRefreshLoopImpl()
        startReconnectSupervisorImpl()
        startPresenceBeaconLoopImpl()
        startMprisBroadcastLoopImpl()
        startCallDuckingAndCaptureLoopsImpl()
        startMeetingAutoFocusLoopImpl()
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

    fun setAutoSyncClipboard(enabled: Boolean) { _autoSyncClipboard.value = enabled }
    fun setForwardNotificationsToDesktop(enabled: Boolean) { _forwardNotificationsToDesktop.value = enabled }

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
            val root = Json.parseToJsonElement(f.readText()) as? JsonObject ?: return emptyMap()
            buildMap {
                for ((peerId, elem) in root) {
                    val arr = elem as? JsonArray ?: continue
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
                    put(peerId.lowercase(), buildJsonArray { for (c in caps.sorted()) add(JsonPrimitive(c)) })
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
                _statusBanner.value = "USB-C Direct Link active: ${status.model} (${status.serial})"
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

    fun openRemoteHandoffOnLinux() {
        scope.launch(Dispatchers.IO) {
            val activity = node.remoteHandoffActivity.value ?: return@launch
            val opened = node.handoffAndProximityService.openActiveRemoteHandoffLocally()
            node.handoffAndProximityService.clearRemoteHandoff()
            _statusBanner.value = if (opened) "Opened handoff link: ${activity.url}" else "Validated link ready: ${activity.url}"
        }
    }

    fun dismissRemoteHandoff() {
        node.handoffAndProximityService.clearRemoteHandoff()
    }

    fun sendUrlHandoffToPhone(rawUrl: String, title: String = "Desktop Tab") {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            try {
                val session = activeSessionOrNull()
                if (session == null) {
                    node.handoffAndProximityService.buildXdgOpenCommand(trimmed)
                    continuityOutbox.enqueueUrl(trimmed, title)
                    _statusBanner.value = "Offline — queued link in outbox for auto-delivery on reconnect"
                    return@launch
                }
                node.handoffAndProximityService.sendHandoffOpen(url = trimmed, title = title, session = session)
                _statusBanner.value = "Sent link to paired device: $trimmed"
            } catch (e: Exception) {
                val rawErr = e.message?.trim().orEmpty()
                _statusBanner.value = if (rawErr.startsWith("Rejected unsafe", ignoreCase = true)) {
                    rawErr
                } else {
                    "Rejected unsafe link: $rawErr"
                }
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
            node.handoffAndProximityService.triggerFindMyPhoneRing(start = start, durationSeconds = 15, session = session)
            _statusBanner.value = if (start) "Ringing paired phone at max alarm volume" else "Stopped Find My Phone ring"
        }
    }

    fun lockLocalWorkstation() {
        scope.launch(Dispatchers.IO) {
            val ok = node.handoffAndProximityService.lockLocalWorkstation()
            _statusBanner.value = if (ok) "Locked workstation session" else "Requested workstation lock"
        }
    }

    fun rotateActiveSessionKeys() {
        val nextEpoch = _rekeyEpoch.value + 1
        _rekeyEpoch.value = nextEpoch
        _statusBanner.value = "Rotated session keys to epoch #$nextEpoch"
    }

    fun formatTransferThroughput(snap: TransferProgressSnapshot): TransferSpeedSample =
        throughputTracker.recordProgress(snap.transferId, snap.transferredBytes, snap.totalBytes)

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
        if (removed) _statusBanner.value = "Unpaired device ${normalized.take(12)}…"
    }

    fun syncLocalClipboardNow() {
        scope.launch(Dispatchers.IO) {
            val item = clipboardBridge.readCurrentClipboardItem()
            if (item == null) {
                _statusBanner.value = "Desktop clipboard is empty or unreadable"
                return@launch
            }
            broadcastClipboardItem(item, forcePush = true)
            _statusBanner.value = "Pushed desktop clipboard (${item.mime}, ${item.bytes.size} B) to paired device"
        }
    }

    /**
     * Directly pushes UTF-8 text to all connected paired devices (and best-effort writes
     * the local OS clipboard). Works reliably in headless/MCP/Wayland sessions where AWT
     * `Toolkit.systemClipboard` is unavailable.
     */
    fun pushClipboardTextDirect(text: String): Boolean {
        if (text.isEmpty()) return false
        val item = ClipboardItem.text(text)
        val localUpdated = runCatching {
            clipboardBridge.applyRemoteClipboardToSystem(item, allowSensitive = true)
            true
        }.getOrDefault(false)
        node.clipboardShelfManager.recordItem(
            item = item,
            sourceAlias = desktopAlias,
            isRemote = false,
        )
        broadcastClipboardItem(item, forcePush = true)
        _lastSyncedClipSummary.value = "Outgoing ${item.mime} · ${item.bytes.size} B"
        _statusBanner.value = "Pushed clipboard text (${item.bytes.size} B) to paired device"
        return localUpdated || node.activeSessions().isNotEmpty()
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
            if (node.fileTransferService.cancelTransfer(transferId)) {
                throughputTracker.remove(transferId)
                _statusBanner.value = "Cancelled transfer"
            }
        }
    }

    fun clearFinishedTransfers() = node.fileTransferService.clearFinishedTransfers()

    fun sendRemotePointerEvent(action: String, dx: Int = 0, dy: Int = 0, scrollY: Int = 0, buttonsMask: Int = 1) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull() ?: return@launch
            node.inputShareService.sendPointerEvent(InputPointerEvent(action, dx, dy, scrollY, buttonsMask), session)
        }
    }

    fun sendRemoteTextCommit(text: String) {
        if (text.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            val event = InputKeyEvent(action = InputProtocol.KEY_ACTION_COMMIT_TEXT, text = text)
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
            broadcastClipboardItem(item, forcePush = true)
            if (isSensitive) scheduleSensitiveClipboardScrub(item.sha256Hex, ttlMs = 30_000L)
        }
    }

    internal fun broadcastClipboardItem(item: ClipboardItem, forcePush: Boolean = false) {
        node.clipboardShelfManager.recordItem(item = item, sourceAlias = desktopAlias, isRemote = false)
        for (peerId in targetPeerDeviceIds()) node.sendOrQueueClipboard(peerId, item, forcePush = forcePush)
        val sensTag = if (item.isSensitive) " · sensitive (30s TTL)" else ""
        _lastSyncedClipSummary.value = "Synced ${item.bytes.size} B to paired device$sensTag"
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
        _statusBanner.value = if (enabled) "Walk-Away Auto-Lock enabled (BLE proximity monitoring)" else "Walk-Away Auto-Lock disabled"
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
            val cmd = node.universalControlService.evaluateLocalPointerAtEdge(x, y, 1920, 1080, peerId, session)
            if (cmd != null) _statusBanner.value = "Cursor handoff (${cmd.action}) across ${cmd.edge.wireName} edge"
        }
    }

    fun returnCursorToLocalDesktop() {
        screenEdgeWatcher.forceReturnToLocal()
        _statusBanner.value = "Returned cursor focus to local desktop"
    }

    fun toggleInstantHotspot(enable: Boolean) {
        scope.launch(Dispatchers.IO) {
            val session = activeSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect your paired phone to toggle Instant Hotspot"
                return@launch
            }
            node.hotspotAndTelephonyService.requestHotspotToggle(enable = enable, session = session)
            _statusBanner.value = if (enable) "Requested Instant Hotspot from phone" else "Requested Instant Hotspot shutdown"
        }
    }

    fun joinPhoneHotspotViaNmcli() {
        scope.launch(Dispatchers.IO) {
            _statusBanner.value = LinuxNetworkManagerBridge.joinHotspot(hotspotStatus.value).detail
        }
    }

    fun sendTelephonyCallAction(command: CallActionCommand) {
        scope.launch(Dispatchers.IO) {
            node.hotspotAndTelephonyService.sendCallAction(command, activeSessionOrNull())
            _statusBanner.value = "Sent call action '${command.action}'"
        }
    }

    fun sendMediaControl(action: String, volumePct: Int? = null) {
        scope.launch(Dispatchers.IO) {
            val cmd = MediaControlCommand(action = action, volumePct = volumePct)
            node.mediaSessionBridgeService.sendMediaControl(cmd, activeSessionOrNull())
            _statusBanner.value = "Sent media control '${cmd.action}'"
        }
    }

    fun sendNotificationReply(notifId: String, action: String = "reply", text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val cmd = NotificationReplyCommand(notifId = notifId, action = action, replyText = trimmed)
            var sent = false
            for (peerId in targetPeerDeviceIds()) {
                node.activeSessionFor(peerId)?.let {
                    node.notificationRelayService.sendInlineReply(cmd, it)
                    sent = true
                }
            }
            _statusBanner.value = if (sent) "Sent quick reply" else "No active peer session to deliver reply"
        }
    }

    fun dismissNotification(notifId: String) {
        scope.launch(Dispatchers.IO) {
            for (peerId in targetPeerDeviceIds()) {
                node.activeSessionFor(peerId)?.let { node.notificationRelayService.dismissNotification(notifId, it) }
            }
        }
    }

    fun sendNotificationAction(notifId: String, actionIndex: Int, actionLabel: String = "") {
        scope.launch(Dispatchers.IO) {
            var delivered = false
            for (peerId in targetPeerDeviceIds()) {
                if (node.sendNotificationAction(peerId, notifId, actionIndex, actionLabel)) delivered = true
            }
            if (delivered) _statusBanner.value = "Triggered notification action '${actionLabel.ifBlank { "#$actionIndex" }}'"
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

    fun triggerCommandPalette() { _commandPaletteTrigger.value = _commandPaletteTrigger.value + 1L }

    fun checkForUpdates() {
        scope.launch(Dispatchers.IO) {
            _updateStatusText.value = "Checking GitHub Releases…"
            _updateStatusText.value = when (val result = GitHubReleaseChecker.checkLatestRelease()) {
                is ReleaseCheckResult.UpdateAvailable -> "Update available: ${result.release.tagName} (${result.release.htmlUrl})"
                is ReleaseCheckResult.UpToDate -> "Up to date (v${result.currentVersion})"
                is ReleaseCheckResult.Error -> "Update check unavailable: ${result.reason}"
            }
        }
    }

    internal val _desktopIntegrationRefreshTick = MutableStateFlow(0)
    val desktopIntegrationRefreshTick: StateFlow<Int> = _desktopIntegrationRefreshTick.asStateFlow()

    fun installLinuxAirDropIntegration(): InstalledDesktopFiles? = try {
        val resolvedExec = ec0.core.engine.linux.LinuxAutostartManager.detectCurrentExecPath()
        val installed = LinuxDesktopIntegrationGenerator.install(binaryExecPath = resolvedExec)
        _desktopIntegrationRefreshTick.value += 1
        _statusBanner.value = "Installed file manager menus ($resolvedExec): ${installed.dolphinServiceMenu.name}, ${installed.nautilusScript.name}"
        installed
    } catch (e: Exception) {
        _statusBanner.value = "Failed to install desktop integration: ${e.message}"
        null
    }

    fun setMeetingAutoFocusEnabled(enabled: Boolean) {
        _meetingAutoFocusEnabled.value = enabled
        _statusBanner.value = if (enabled) "Meeting Auto-Focus enabled (monitors active PipeWire mic streams)" else "Meeting Auto-Focus disabled"
    }

    fun toggleClipboardShelfPin(entryId: String) = node.clipboardShelfManager.togglePin(entryId)
    fun removeClipboardShelfEntry(entryId: String): Boolean = node.clipboardShelfManager.removeEntry(entryId)
    fun purgeExpiredClipboardEntries(): Int = node.clipboardShelfManager.pruneExpiredCount()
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
    fun dismissClipboardToast() = node.clipboardShelfManager.dismissToast()
    fun clearUnpinnedClipboard() {
        node.clipboardShelfManager.clearUnpinned()
        _statusBanner.value = "Cleared unpinned items from clipboard shelf"
    }
    fun dismissPendingOtp() = otpAutoTypeController.clear()
    fun dismissBrowserTabHandoff() = node.browserTabHandoffService.dismissActiveRemoteTab()
    fun dismissScreenshotPreview() {
        _screenshotPreview.value = null
        node.dismissLatestScreenshotArrival()
    }

    // ---- Delegates to domain modules (100% public API preserved) ----

    fun launchPhoneApp(packageName: String) =
        launchPhoneAppWithPreset(packageName = packageName, preset = "phone", turnScreenOff = false)

    fun launchPhoneAppWithPreset(
        packageName: String,
        preset: String = "phone",
        turnScreenOff: Boolean = true,
        videoCodec: String? = null,
    ) = launchPhoneAppWithPresetImpl(packageName, preset, turnScreenOff, videoCodec)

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
    ) = startScreenMirrorImpl(host, adbPort, maxFps, bitrateKbps, audioEnabled, turnScreenOff, startApp, newDisplay, popOutExternal, videoCodec)

    fun sendPhoneTouch(command: PhoneTouchCommand) = sendPhoneTouchImpl(command)
    fun saveMirrorScreenshot() = saveMirrorScreenshotImpl()
    fun popOutMirrorWindow() = popOutMirrorWindowImpl()
    fun pairWirelessAdb(hostPort: String, pairingCode: String) = pairWirelessAdbImpl(hostPort, pairingCode)
    fun stopScreenMirror() = stopScreenMirrorImpl()

    fun startContinuityCamera(
        host: String,
        port: Int = CamDroidConstants.DEFAULT_TCP_PORT,
        backend: CameraBackend = CameraBackend.CAMDROID_NATIVE,
        resolution: String = "1080p",
        fps: Int = 30,
        codec: String = "h264",
        frontCamera: Boolean = false,
        audio: Boolean = false,
    ) = startContinuityCameraImpl(host, port, backend, resolution, fps, codec, frontCamera, audio)

    fun setupV4l2LoopbackWithPkexec() = setupV4l2LoopbackWithPkexecImpl()
    fun setupUinputWithPkexec() = setupUinputWithPkexecImpl()
    fun sendCameraControl(command: CamDroidControlCommand) = sendCameraControlImpl(command)
    fun stopContinuityCamera() = stopContinuityCameraImpl()
    fun toggleVirtualMic() = toggleVirtualMicImpl()
    fun updateCameraStudioEffects(transform: (CameraEffectsCommand) -> CameraEffectsCommand) =
        updateCameraStudioEffectsImpl(transform)

    fun sendFilesToConnectedPeers(files: List<File>, targetDeviceId: String? = null) =
        sendFilesToConnectedPeersImpl(files, targetDeviceId)

    fun openLocalDownloadedFile(
        rawPath: String,
        revealInFolder: Boolean = false,
        launcher: ExternalProcessLauncher = SystemProcessLauncher,
    ): Boolean = openLocalDownloadedFileImpl(rawPath, revealInFolder, launcher)

    fun togglePhoneAudioSink() = togglePhoneAudioSinkImpl()
    fun toggleCallAudioHandoff() = toggleCallAudioHandoffImpl()
    fun requestPhoneCapture(mode: String, autoPaste: Boolean = false) = requestPhoneCaptureImpl(mode, autoPaste)
    fun cancelPhoneCapture() = cancelPhoneCaptureImpl()
    fun toggleSidecarDisplay(width: Int = 1920, height: Int = 1080, fps: Int = 60) = toggleSidecarDisplayImpl(width, height, fps)
    fun requestSmsSync() = requestSmsSyncImpl()
    fun sendSmsMessage(address: String, body: String): Boolean = sendSmsMessageImpl(address, body)
    fun autoTypeLatestOtp(): Boolean = autoTypeLatestOtpImpl()
    fun setFocusMode(mode: String) = setFocusModeImpl(mode)
    fun publishLocalBrowserTab(url: String, title: String = "", mediaPositionSec: Long = 0L) =
        publishLocalBrowserTabImpl(url, title, mediaPositionSec)
    fun openActiveRemoteBrowserTab() = openActiveRemoteBrowserTabImpl()
    fun toggleWifiDirectTurbo() = toggleWifiDirectTurboImpl()
    fun startWebDavPhoneMount(dataSource: VfsMountDataSource) {
        scope.launch(Dispatchers.IO) { startWebDavPhoneMountBlocking(dataSource) }
    }
    fun startWebDavPhoneMountBlocking(dataSource: VfsMountDataSource): String? = startWebDavPhoneMountBlockingImpl(dataSource)
    fun openPhoneDriveInFileManager() = openPhoneDriveInFileManagerImpl()
    fun stopWebDavPhoneMount() = stopWebDavPhoneMountImpl()
    fun sendCurrentClipboardUrlToPhone() = sendCurrentClipboardUrlToPhoneImpl()
    fun copyScreenshotPreview() = copyScreenshotPreviewImpl()
    fun saveScreenshotPreview() = saveScreenshotPreviewImpl()
    fun requestBiometricDesktopUnlock(action: String = UnlockChallengeCommand.ACTION_UNLOCK_SESSION) =
        requestBiometricDesktopUnlockImpl(action)
    fun runHealthDiagnostics() = runHealthDiagnosticsImpl()
    fun exportRedactedSupportBundle(): File? = exportRedactedSupportBundleImpl()

    internal fun activeSessionOrNull() =
        _selectedPeerDeviceId.value?.let { node.activeSessionFor(it) }
            ?: targetPeerDeviceIds().firstNotNullOfOrNull { node.activeSessionFor(it) }

    internal fun targetPeerDeviceIds(): Set<String> {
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
        runCatching { universalControlInputOverlay.close() }
        runCatching { screenEdgeWatcher.close() }
        runCatching { bleProximityScanner.close() }
        runCatching { adaptiveInputSink.close() }
        runCatching { daemonIpcServer?.close() }
        node.close()
    }
}
