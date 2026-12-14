/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Android-side app state implementing the shared [UiBridge] seam over
 * [Ec0CompanionService] and [CompanionServiceHost].
 */
package ec0.android

import android.Manifest
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineConnectionState
import ec0.core.engine.EngineConstants
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.android.PairingStepState
import ec0.core.engine.crypto.PinnedPeer
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaPlaybackState
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.protocol.WorkstationLockCommand
import ec0.core.engine.services.BrowserTabHandoffService
import ec0.core.localsend.DeviceType
import ec0.core.localsend.ProtocolType
import ec0.core.localsend.client.LocalsendHttp
import ec0.ui.models.BrowserTabHandoffUi
import ec0.ui.models.Capabilities
import ec0.ui.models.CapabilityTile
import ec0.ui.models.ClipboardShelfItemUi
import ec0.ui.models.ClipboardToastUi
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.IncomingRequest
import ec0.ui.models.LinkTelemetryUi
import ec0.ui.models.MediaSessionUi
import ec0.ui.models.NotificationItem
import ec0.ui.models.PairedPeerInfo
import ec0.ui.models.PeerLinkState
import ec0.ui.models.PeerManagementBridge
import ec0.ui.models.PhoneCameraBridge
import ec0.ui.models.PhoneCameraGrant
import ec0.ui.models.RemoteInputBridge
import ec0.ui.models.SettingsState
import ec0.ui.models.SetupCheckItem
import ec0.ui.models.TransferDirection
import ec0.ui.models.TransferItem
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.models.UiDevice
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Android-side app state — implements the shared [UiBridge] seam over [Ec0CompanionService]. */
class AndroidAppState(
    context: Context,
    scope: CoroutineScope,
    private val settingsStore: AndroidSettingsStore = AndroidSettingsStore(context.applicationContext),
    private val ec0StoreDir: File = File(context.filesDir, "ec0"),
    serviceHostOverride: CompanionServiceHost? = null,
) : UiBridge {

    internal val appContext: Context = context
    internal val appScope: CoroutineScope = scope

    init {
        ec0.engine.api.Ec0EngineRegistry.register(ec0.core.engine.CoreHybridEngineProvider)
    }

    private val defaultSettings = SettingsState(
        alias = Build.MODEL.ifBlank { "Android" },
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        deviceType = DeviceType.MOBILE,
        protocol = ProtocolType.HTTP,
    )

    private val _settings = MutableStateFlow(
        kotlinx.coroutines.runBlocking(Dispatchers.IO) {
            val raw = runCatching { settingsStore.load(defaultSettings) }.getOrDefault(defaultSettings)
            val repaired = Ec0CompanionService.repairDesktopDefaultPollution(raw, defaultSettings)
            if (repaired != raw) {
                runCatching { settingsStore.save(repaired) }
            }
            repaired
        },
    )
    override val settings: StateFlow<SettingsState> = _settings.asStateFlow()

    val serviceHost: CompanionServiceHost = serviceHostOverride
        ?: Ec0CompanionService.startServiceAndGetHost(
            context = appContext.applicationContext,
            initialSettings = _settings.value,
            ec0StoreDir = ec0StoreDir,
        )

    val companionRuntime: AndroidCompanionRuntime
        get() = serviceHost.runtime

    val pinnedPeers: StateFlow<List<PinnedPeer>>
        get() = serviceHost.pinnedPeers

    override val trustedPeerCount: StateFlow<Int>
        get() = serviceHost.trustedPeerCount

    val pairingState: StateFlow<PairingStepState>
        get() = serviceHost.pairingState

    internal val httpClient = LocalsendHttp()

    override val devices: StateFlow<List<UiDevice>>
        get() = serviceHost.devices

    internal val _outgoingTransfers = MutableStateFlow<List<TransferItem>>(emptyList())

    internal val _statusBanner = MutableStateFlow<String?>(null)
    override val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    override val scanning: StateFlow<Boolean>
        get() = serviceHost.scanning

    override val canRingPhone: Boolean get() = false
    override val canLockPc: Boolean get() = true
    override val hasUsbTunnelControl: Boolean get() = false
    override val hasDesktopIntegration: Boolean get() = false
    override val supportsDynamicColor: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private val _cameraStateText = MutableStateFlow<String?>(null)
    override val cameraStateText: StateFlow<String?> = _cameraStateText.asStateFlow()

    private val _cameraControls = MutableStateFlow<ec0.ui.models.CameraControlsState?>(null)
    override val cameraControls: StateFlow<ec0.ui.models.CameraControlsState?> = _cameraControls.asStateFlow()

    override fun stopCamera() {
        Ec0CompanionService.stopActiveCameraFromPhone()
        _statusBanner.value = "Stopped Continuity Camera stream"
    }

    override fun clearStatusBanner() {
        _statusBanner.value = null
    }

    init {
        appScope.launch {
            Ec0CompanionService.activeCameraStatusFlow()?.collect { st ->
                val text = when (st.state) {
                    ec0.core.engine.protocol.CameraStreamState.STREAMING ->
                        "streaming · ${st.resolution} @ ${st.fps} fps"
                    ec0.core.engine.protocol.CameraStreamState.STARTING -> "starting…"
                    ec0.core.engine.protocol.CameraStreamState.ERROR ->
                        st.reason?.let { "error: $it" } ?: "error"
                    else -> null
                }
                _cameraStateText.value = text
                _cameraControls.value = ec0.ui.models.CameraControlsState(
                    streaming = st.state == ec0.core.engine.protocol.CameraStreamState.STREAMING,
                    stateLine = text ?: "idle",
                    resolution = st.resolution.ifBlank { _settings.value.cameraResolution },
                    fps = st.fps.takeIf { it > 0 } ?: _settings.value.cameraFps,
                )
            }
        }
        // Clear any stale disconnect/unpair status toast as soon as a peer connects.
        appScope.launch {
            serviceHost.runtime.node.connectionStates.collect { states ->
                if (states.values.any { it == EngineConnectionState.CONNECTED }) {
                    val cur = _statusBanner.value
                    if (cur != null && (cur.contains("unpair", ignoreCase = true) || cur.contains("disconnect", ignoreCase = true))) {
                        _statusBanner.value = null
                    }
                }
            }
        }
    }

    private val _notificationRelayGranted = MutableStateFlow(false)

    private val sessionLive: StateFlow<Boolean> =
        serviceHost.runtime.node.connectionStates
            .map { states -> states.values.any { it == EngineConnectionState.CONNECTED } }
            .stateIn(appScope, SharingStarted.Eagerly, false)

    override val capabilities: Capabilities
        get() = Capabilities(
            canReceive = true,
            clipboardSync = clipboardSyncEnabled.value && sessionLive.value,
            notifications = _notificationRelayGranted.value,
            photoSync = sessionLive.value,
            remoteInput = sessionLive.value,
        )

    override val clipboardSyncEnabled: StateFlow<Boolean> =
        settingsStore.clipboardSyncEnabledFlow().stateIn(appScope, SharingStarted.Eagerly, true)

    override fun setClipboardSyncEnabled(enabled: Boolean) {
        appScope.launch(Dispatchers.IO) {
            runCatching { settingsStore.setClipboardSyncEnabled(enabled) }
        }
        Ec0TileState.setClipboardSyncEnabled(enabled)
    }

    override val autoSyncClipboard: StateFlow<Boolean> get() = clipboardSyncEnabled
    override fun setAutoSyncClipboard(enabled: Boolean) = setClipboardSyncEnabled(enabled)

    override fun pushClipboardNow() {
        val clip = runCatching {
            (appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
        }.getOrNull() ?: return
        if (clip.itemCount == 0) return
        val sensitive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null) {
            val mime = (0 until clip.description.mimeTypeCount)
                .map { clip.description.getMimeType(it) }
                .firstNotNullOfOrNull { ClipboardImagePolicy.normalizeSupportedImageMime(it) }
                ?: runCatching { appContext.contentResolver.getType(uri) }
                    .getOrNull()
                    ?.let { ClipboardImagePolicy.normalizeSupportedImageMime(it) }
            if (mime != null) {
                Ec0CompanionService.pushClipboardImageFromActivity(uri, mime, sensitive, forcePush = true)
                _statusBanner.value = "Pushed image clipboard to paired PC"
                return
            }
        }
        val text = runCatching { item.coerceToText(appContext)?.toString() }.getOrNull().orEmpty()
        if (text.isNotBlank()) {
            Ec0CompanionService.pushClipboardFromActivity(text, sensitive, forcePush = true)
            _statusBanner.value = "Pushed clipboard to paired PC"
        }
    }

    override val notificationRelayEnabled: StateFlow<Boolean> = _notificationRelayGranted.asStateFlow()

    override fun setNotificationRelayEnabled(enabled: Boolean) {
        val granted = isNotificationListenerAccessGranted()
        when {
            enabled && !granted -> requestNotificationListenerAccess()
            !enabled && granted -> requestNotificationListenerAccess()
        }
    }

    private fun refreshNotificationRelayState() {
        _notificationRelayGranted.value = isNotificationListenerAccessGranted()
    }

    override val peerLink: StateFlow<PeerLinkState?> = combine(
        serviceHost.pairingState,
        serviceHost.pinnedPeers,
        serviceHost.runtime.node.connectionStates,
    ) { pairing, pinned, states ->
        mapPeerLinkState(pairing, pinned.isNotEmpty(), states)
    }.stateIn(appScope, SharingStarted.Eagerly, null)

    override val connectedPeers: StateFlow<List<ConnectedPeerSummary>> = combine(
        serviceHost.pinnedPeers,
        serviceHost.runtime.node.connectionStates,
        serviceHost.runtime.node.peerPresence,
    ) { pinned, states, presence ->
        pinned.map { peer ->
            val id = peer.deviceId.lowercase()
            val connected = states[id] == EngineConnectionState.CONNECTED ||
                states[peer.deviceId] == EngineConnectionState.CONNECTED
            val beacon = presence[id] ?: presence[peer.deviceId]
            val fp = ec0.core.kdeconnect.Sha256.digest(peer.publicKeyRaw)
                .joinToString("") { "%02x".format(it) }.take(16)
            val liveSession = serviceHost.runtime.node.activeSessionFor(peer.deviceId)
            val pqActive = liveSession?.isPostQuantum == true
            ConnectedPeerSummary(
                deviceId = peer.deviceId,
                alias = peer.alias,
                transport = when {
                    connected && pqActive -> "Wi-Fi PQ-Encrypted"
                    connected -> "Wi-Fi Encrypted"
                    else -> "Offline"
                },
                connected = connected,
                batteryPct = beacon?.batteryPct?.takeIf { it in 0..100 },
                isCharging = beacon?.isCharging == true,
                screenOn = beacon?.screenOn ?: true,
                fingerprintPrefix = fp,
                usbActive = false,
                postQuantumActive = pqActive,
                cipherSuite = liveSession?.cipherSuiteLabel ?: "",
            )
        }.sortedByDescending { it.connected }
    }.stateIn(appScope, SharingStarted.Eagerly, emptyList())

    override val mediaSession: StateFlow<MediaSessionUi?> =
        serviceHost.runtime.node.remoteMediaSession.map { info ->
            info?.let {
                MediaSessionUi(
                    playerName = it.playerName,
                    title = it.title,
                    artist = it.artist,
                    album = it.album,
                    playing = it.state == MediaPlaybackState.PLAYING,
                    volumePct = it.volumePct,
                )
            }
        }.stateIn(appScope, SharingStarted.Eagerly, null)

    override val relayedNotifications: StateFlow<List<NotificationItem>> =
        serviceHost.runtime.node.notifications.map { list ->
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
                )
            }
        }.stateIn(appScope, SharingStarted.Eagerly, emptyList())

    private val _linkTelemetry = MutableStateFlow(LinkTelemetryUi())
    override val linkTelemetry: StateFlow<LinkTelemetryUi> = _linkTelemetry.asStateFlow()

    private val _setupChecks = MutableStateFlow<List<SetupCheckItem>>(emptyList())
    override val setupChecks: StateFlow<List<SetupCheckItem>> = _setupChecks.asStateFlow()

    override fun runSetupCheckAction(checkId: String) {
        when (checkId) {
            "camera" -> phoneCamera.requestGrant()
            "notifications" -> requestNotificationListenerAccess()
            "battery" -> requestBatteryOptimizationExemption()
            "storage" -> openAllFilesAccessSettingsImpl()
            "accessibility" -> Ec0UniversalControlAccessibilityService.openAccessibilitySettings(appContext)
        }
    }

    override val remoteHandoffUrl: StateFlow<String?> =
        serviceHost.runtime.node.remoteHandoffActivity.map { it?.url }
            .stateIn(appScope, SharingStarted.Eagerly, null)

    override fun sendMediaControl(action: String, volumePct: Int?) {
        appScope.launch(Dispatchers.IO) {
            val session = activeDesktopSessionOrNull() ?: return@launch
            runCatching {
                serviceHost.runtime.node.mediaSessionBridgeService.sendMediaControl(
                    MediaControlCommand(action = action, volumePct = volumePct),
                    session,
                )
            }
        }
    }

    override fun lockRemoteWorkstation() {
        appScope.launch(Dispatchers.IO) {
            val session = activeDesktopSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect to your paired PC to lock it"
                return@launch
            }
            val ok = runCatching {
                session.sendCmd(
                    cmdType = ProximitySecurityProtocol.CMD_WORKSTATION_LOCK,
                    cmdBody = WorkstationLockCommand(
                        action = WorkstationLockCommand.ACTION_LOCK,
                        reason = "phone_dashboard",
                    ).toJsonObject(),
                    category = ProximitySecurityProtocol.CATEGORY_SECURITY,
                    timestampMs = System.currentTimeMillis(),
                )
                true
            }.getOrDefault(false)
            _statusBanner.value = if (ok) "Locked paired workstation" else "Failed to send lock command"
        }
    }

    override fun dismissRemoteHandoff() {
        serviceHost.runtime.node.handoffAndProximityService.clearRemoteHandoff()
    }

    override fun openRemoteHandoff() {
        val url = remoteHandoffUrl.value?.trim() ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            serviceHost.runtime.node.handoffAndProximityService.clearRemoteHandoff()
        }
    }

    override fun sendHandoffUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            val session = activeDesktopSessionOrNull()
            if (session == null) {
                _statusBanner.value = "Connect to your paired PC to hand off links"
                return@launch
            }
            try {
                serviceHost.runtime.node.handoffAndProximityService.sendHandoffOpen(
                    url = trimmed,
                    title = "Phone Link",
                    session = session,
                )
                _statusBanner.value = "Opened link on paired PC"
            } catch (e: Exception) {
                val detail = e.message?.trim().orEmpty()
                _statusBanner.value = if (detail.startsWith("Rejected", ignoreCase = true)) {
                    detail
                } else {
                    "Rejected unsafe link: $detail"
                }
            }
        }
    }

    override fun copyOtpCode(code: String) {
        if (code.isBlank()) return
        runCatching {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = android.content.ClipData.newPlainText("ec0-otp", code.trim())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            _statusBanner.value = "Copied 2FA code '$code'"
        }
    }

    override fun dismissNotification(id: String) {
        appScope.launch(Dispatchers.IO) {
            val session = activeDesktopSessionOrNull() ?: return@launch
            runCatching {
                serviceHost.runtime.node.notificationRelayService.dismissNotification(id, session)
            }
        }
    }

    override val sidecarActive: StateFlow<Boolean> =
        serviceHost.runtime.node.sidecarDisplayService.state
            .map { it.active }
            .stateIn(appScope, SharingStarted.Eagerly, false)

    override val focusMode: StateFlow<String> =
        serviceHost.runtime.node.focusSyncService.focusState
            .map { it.mode }
            .stateIn(appScope, SharingStarted.Eagerly, "off")

    override fun setFocusMode(mode: String) {
        appScope.launch(Dispatchers.IO) {
            val session = activeDesktopSessionOrNull()
            val updated = serviceHost.runtime.node.focusSyncService.setLocalFocusMode(
                mode = mode,
                source = "manual",
                session = session,
            )
            _statusBanner.value = if (session != null) {
                "Focus mode synced: ${updated.mode.uppercase()}"
            } else {
                "Focus mode set locally: ${updated.mode.uppercase()}"
            }
        }
    }

    override val activeBrowserTabHandoff: StateFlow<BrowserTabHandoffUi?> =
        serviceHost.runtime.node.browserTabHandoffService.activeRemoteTab
            .map { tab ->
                tab?.let {
                    BrowserTabHandoffUi(
                        url = it.url,
                        title = it.title,
                        resumeUrl = BrowserTabHandoffService.buildResumeUrl(it),
                        mediaPositionSec = it.mediaPositionSec.toLong(),
                    )
                }
            }.stateIn(appScope, SharingStarted.Eagerly, null)

    override fun openActiveBrowserTabHandoff() {
        val resumeUrl = activeBrowserTabHandoff.value?.resumeUrl?.trim() ?: return
        if (!resumeUrl.startsWith("http://") && !resumeUrl.startsWith("https://")) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(resumeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }
    }

    override val clipboardShelf: StateFlow<List<ClipboardShelfItemUi>> =
        serviceHost.runtime.node.clipboardShelfManager.entries
            .map { entries ->
                entries.map { e ->
                    val smart = if (!e.isSensitive) {
                        ec0.core.engine.protocol.ClipboardSmartDetector.detect(
                            rawText = e.fullText ?: e.previewText,
                            isSensitive = false,
                            mime = e.mime,
                        )
                    } else {
                        null
                    }
                    ClipboardShelfItemUi(
                        id = e.id,
                        preview = e.previewText,
                        mime = e.mime,
                        sourceDevice = e.sourceAlias,
                        pinned = e.pinned,
                        sensitive = e.isSensitive,
                        timestampMs = e.createdAtMs,
                        smartKind = smart?.kind?.name ?: "PLAIN",
                        smartValue = smart?.extractedValue,
                        imageBytesB64 = e.imageBytesB64,
                    )
                }
            }.stateIn(appScope, SharingStarted.Eagerly, emptyList())

    override val clipboardSummary: StateFlow<String> =
        clipboardShelf.map { list ->
            val top = list.firstOrNull()
            when {
                top == null -> "No clipboard items synced yet"
                top.sensitive -> "${top.sourceDevice} · •••••••• (sensitive)"
                else -> "${top.sourceDevice}: ${top.preview.take(56)}"
            }
        }.stateIn(appScope, SharingStarted.Eagerly, "No clipboard items synced yet")

    override val clipboardToast: StateFlow<ClipboardToastUi?> =
        serviceHost.runtime.node.clipboardShelfManager.toastEvent
            .map { ev ->
                ev?.let { ClipboardToastUi(id = it.id, message = it.message, canUndo = it.canUndo) }
            }.stateIn(appScope, SharingStarted.Eagerly, null)

    override fun toggleClipboardPin(entryId: String) {
        serviceHost.runtime.node.clipboardShelfManager.togglePin(entryId)
    }

    override fun copyClipboardShelfEntry(entryId: String) {
        val entry = serviceHost.runtime.node.clipboardShelfManager.entries.value
            .firstOrNull { it.id == entryId } ?: return
        val text = entry.fullText ?: entry.previewText
        if (text.isBlank()) return
        Ec0CompanionService.pushClipboardFromActivity(text, isSensitive = entry.isSensitive)
        _statusBanner.value = "Copied shelf entry & synced to paired PC"
    }

    override fun dismissClipboardToast() {
        serviceHost.runtime.node.clipboardShelfManager.dismissToast()
    }

    override val nativeEngineLabel: StateFlow<String> =
        MutableStateFlow(ec0.core.engine.nativebridge.RustCoreBridge.engineBackendLabel)

    override val keystoreBackendLabel: StateFlow<String> =
        MutableStateFlow(serviceHost.runtime.activeKeySealerBackend.displayName)

    private val _rekeyTick = MutableStateFlow(0)

    override val sessionSecurity: StateFlow<ec0.ui.models.SessionSecurityUi> =
        combine(serviceHost.runtime.node.connectionStates, _settings, _rekeyTick) { _, s, _ ->
            serviceHost.runtime.node.requirePostQuantum = s.requirePostQuantum
            serviceHost.runtime.node.blindRelayConfig = ec0.core.engine.transport.BlindRelayConfig(
                host = s.blindRelayHost.trim(),
                port = s.blindRelayPort.coerceIn(1, 65535),
                authToken = s.blindRelayAuthToken.trim(),
                enabled = s.blindRelayEnabled,
            )
            val session = serviceHost.runtime.node.activeSessions().firstOrNull()
            if (session != null) {
                ec0.ui.models.SessionSecurityUi(
                    connected = true,
                    postQuantumActive = session.isPostQuantum,
                    cipherSuite = session.cipherSuiteLabel,
                    safetyNumber = ec0.core.engine.HkdfSha256.computeIdentitySafetyNumber(
                        localPubRaw32 = serviceHost.runtime.node.localIdentity.publicKeyRaw,
                        peerPubRaw32 = session.peerPublicKeyRaw,
                    ),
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
        }.stateIn(appScope, SharingStarted.Eagerly, ec0.ui.models.SessionSecurityUi())

    override fun rotateSessionKeysNow() {
        appScope.launch(Dispatchers.IO) {
            val epoch = serviceHost.runtime.node.rotateAllSessionKeys()
            _rekeyTick.value += 1
            _statusBanner.value = if (epoch != null) {
                "Session keys rotated cleanly — forward-secrecy epoch #$epoch active"
            } else {
                "Connect to your paired PC first to rotate session keys"
            }
        }
    }

    override fun copySafetyNumber() {
        val sas = sessionSecurity.value.safetyNumber
        if (sas.isBlank()) return
        runCatching {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("ec0 Safety Number", sas))
        }
        _statusBanner.value = "Safety Number copied: $sas"
    }

    override val biometricUnlockUi: StateFlow<ec0.ui.models.BiometricUnlockUi> =
        combine(
            serviceHost.runtime.node.biometricUnlockService.incomingChallenge,
            serviceHost.runtime.node.biometricUnlockService.lastOutcome,
        ) { incoming, outcome ->
            ec0.ui.models.BiometricUnlockUi(
                awaitingPhoneApproval = incoming != null,
                pendingDesktopAlias = incoming?.desktopAlias,
                pendingAction = incoming?.action,
                lastOutcomeText = outcome?.detail,
            )
        }.stateIn(appScope, SharingStarted.Eagerly, ec0.ui.models.BiometricUnlockUi())

    var biometricActivityProvider: () -> android.app.Activity? = { null }

    override fun respondBiometricUnlock(approved: Boolean) {
        val challenge = serviceHost.runtime.node.biometricUnlockService.incomingChallenge.value ?: return
        val session = serviceHost.runtime.node.activeSessions().firstOrNull()
        if (!approved) {
            appScope.launch(Dispatchers.IO) {
                serviceHost.runtime.node.biometricUnlockService.sendBiometricResponse(
                    challenge = challenge,
                    approved = false,
                    session = session,
                    reason = "user_declined",
                )
            }
            _statusBanner.value = "Declined unlock request from ${challenge.desktopAlias}"
            return
        }
        val promptContext: Context = biometricActivityProvider() ?: appContext
        Ec0BiometricUnlockHandler.promptAndAuthenticate(
            context = promptContext,
            challenge = challenge,
        ) { ok, reason ->
            appScope.launch(Dispatchers.IO) {
                serviceHost.runtime.node.biometricUnlockService.sendBiometricResponse(
                    challenge = challenge,
                    approved = ok,
                    session = session,
                    reason = reason,
                )
            }
            _statusBanner.value = if (ok) {
                "Verified fingerprint — unlocked ${challenge.desktopAlias}"
            } else {
                "Biometric unlock cancelled ($reason)"
            }
        }
    }

    val showRemoteInput = MutableStateFlow(false)
    val showDeviceManagement = MutableStateFlow(false)

    val connectedDesktopDeviceId: StateFlow<String?> =
        combine(serviceHost.runtime.node.connectionStates, serviceHost.runtime.pinnedPeers) { states, pinned ->
            val live = states.entries.firstOrNull { it.value == EngineConnectionState.CONNECTED }?.key
            live ?: pinned.firstOrNull()?.deviceId.takeIf { states.isNotEmpty() }
        }.stateIn(appScope, SharingStarted.Eagerly, null)

    val desktopCapabilities: StateFlow<Set<EngineCapability>> =
        combine(connectedDesktopDeviceId, serviceHost.runtime.node.peerPresence) { id, presence ->
            id?.let { presence[it]?.capabilities } ?: emptySet()
        }.stateIn(appScope, SharingStarted.Eagerly, emptySet())

    override val tiles: StateFlow<List<CapabilityTile>> = combine(
        serviceHost.runtime.node.peerPresence,
        serviceHost.runtime.node.connectionStates,
    ) { presence, states ->
        mapPhoneTileRegistry(presence, states)
    }.stateIn(appScope, SharingStarted.Eagerly, emptyList())

    private val grantsFlow = settingsStore.deviceCapabilityGrantsFlow()

    private inner class PeerManagementBridgeImpl : PeerManagementBridge {
        override val peers: StateFlow<List<PairedPeerInfo>> = combine(
            serviceHost.pinnedPeers,
            serviceHost.runtime.node.connectionStates,
            grantsFlow,
        ) { pinned, states, grants ->
            pinned.map { peer ->
                PairedPeerInfo(
                    deviceId = peer.deviceId,
                    alias = peer.alias,
                    fingerprintPrefix = ec0.core.kdeconnect.Sha256.digest(peer.publicKeyRaw)
                        .joinToString("") { "%02x".format(it) }.take(16),
                    pinnedAtMs = peer.pinnedAtMs,
                    trustLevel = peer.trustLevel.name,
                    connected = states[peer.deviceId] == EngineConnectionState.CONNECTED ||
                        states[peer.deviceId.lowercase()] == EngineConnectionState.CONNECTED,
                    grantedCapabilities = grants[peer.deviceId] ?: setOf("remote_input"),
                )
            }
        }.stateIn(appScope, SharingStarted.Eagerly, emptyList())

        override fun unpair(deviceId: String) {
            val normalized = deviceId.lowercase()
            appScope.launch(Dispatchers.IO) {
                val liveSession = serviceHost.runtime.node.activeSessionFor(normalized)
                    ?: serviceHost.runtime.node.activeSessionFor(deviceId)
                liveSession?.let { session ->
                    runCatching {
                        session.sendCmd(
                            cmdType = EngineConstants.CMD_UNPAIR,
                            cmdBody = kotlinx.serialization.json.buildJsonObject {
                                put("reason", kotlinx.serialization.json.JsonPrimitive("user_unpair"))
                                put(
                                    "device_id",
                                    kotlinx.serialization.json.JsonPrimitive(
                                        serviceHost.runtime.node.localIdentity.deviceId,
                                    ),
                                )
                            },
                            category = EngineConstants.CATEGORY_SYSTEM,
                            timestampMs = System.currentTimeMillis(),
                        )
                    }
                }
                serviceHost.runtime.node.unpairPeer(normalized)
                serviceHost.runtime.refreshPinnedPeers()
                serviceHost.resetPairingState()
                _statusBanner.value = "Device unpaired"
            }
        }

        override fun setCapability(deviceId: String, wireName: String, granted: Boolean) {
            appScope.launch(Dispatchers.IO) {
                runCatching { settingsStore.setDeviceCapability(deviceId, wireName, granted) }
            }
        }
    }

    private inner class RemoteInputBridgeImpl : RemoteInputBridge {
        override val available: StateFlow<Boolean> = sessionLive

        override fun openTouchpad() {
            showRemoteInput.value = true
        }
    }

    override val peerManagement: PeerManagementBridge = PeerManagementBridgeImpl()
    override val remoteInput: RemoteInputBridge = RemoteInputBridgeImpl()

    private val cameraGrantInputs = MutableStateFlow(
        CameraGrantInputs(granted = hasCameraPermissionImpl(), shouldShowRationale = false, deniedAtLeastOnce = false),
    )

    var cameraRequestHandler: (() -> Unit)? = null

    internal fun hasCameraPermissionImpl(): Boolean = runCatching {
        androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    internal fun openAppPermissionSettingsImpl(): Boolean = runCatching {
        appContext.startActivity(
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${appContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        true
    }.getOrDefault(false)

    private inner class PhoneCameraBridgeImpl : PhoneCameraBridge {
        override val grant: StateFlow<PhoneCameraGrant> =
            cameraGrantInputs.map { mapPhoneCameraGrant(it) }.stateIn(
                appScope,
                SharingStarted.Eagerly,
                mapPhoneCameraGrant(cameraGrantInputs.value),
            )

        override fun requestGrant() {
            val current = grant.value
            when {
                current.granted -> Unit
                current.needsSystemSettings -> openAppPermissionSettingsImpl()
                else -> cameraRequestHandler?.invoke()
            }
        }
    }

    override val phoneCamera: PhoneCameraBridge = PhoneCameraBridgeImpl()

    fun onCameraPermissionResult(granted: Boolean, shouldShowRationale: Boolean) {
        cameraGrantInputs.value = CameraGrantInputs(
            granted = granted,
            shouldShowRationale = shouldShowRationale,
            deniedAtLeastOnce = !granted,
        )
        appScope.launch(Dispatchers.IO) {
            runCatching { settingsStore.setCameraDeniedOnce(!granted) }
            if (granted) {
                runCatching { serviceHost.runtime.onDeviceWakeOrNetworkValidated() }
            }
        }
    }

    fun refreshCameraGrant(shouldShowRationale: Boolean = false) {
        val wasGranted = cameraGrantInputs.value.granted
        val nowGranted = hasCameraPermissionImpl()
        cameraGrantInputs.value = cameraGrantInputs.value.copy(
            granted = nowGranted,
            shouldShowRationale = shouldShowRationale,
        )
        if (!wasGranted && nowGranted) {
            appScope.launch(Dispatchers.IO) {
                runCatching { serviceHost.runtime.onDeviceWakeOrNetworkValidated() }
            }
        }
    }

    fun refreshSetupChecksNow() {
        refreshNotificationRelayState()
        _setupChecks.value = buildAndroidSetupChecksImpl()
    }

    fun isNotificationListenerAccessGranted(): Boolean =
        NotificationAccessHelper.isNotificationListenerEnabled(appContext)

    fun requestNotificationListenerAccess(): Boolean =
        NotificationAccessHelper.openNotificationAccessSettings(appContext)

    fun isBatteryOptimizationIgnored(): Boolean =
        ColorOsBatteryHelper.isIgnoringBatteryOptimizations(appContext)

    fun requestBatteryOptimizationExemption(): Boolean =
        ColorOsBatteryHelper.openBatteryExemptionSettings(appContext)

    fun openColorOsAutoLaunchSettings(): Boolean =
        ColorOsBatteryHelper.openAutoLaunchSettings(appContext)

    fun pairWithUri(
        rawUri: String,
        onStep: (PairingStepState) -> Unit = {},
    ): Job = serviceHost.pairWithUriAsync(rawUri, onStep = onStep)

    fun resetPairingState() {
        serviceHost.resetPairingState()
    }

    override fun isDarkTheme(): Boolean = _settings.value.darkTheme ?: false

    internal val cancelledTransfers = mutableSetOf<String>()

    override fun acceptIncoming(trust: Boolean) {
        Ec0CompanionService.acceptIncomingTransfer(trust) { trustedFingerprint ->
            updateSettings { s ->
                s.copy(trustedFingerprints = s.trustedFingerprints + trustedFingerprint)
            }
        }
    }

    override fun declineIncoming() {
        Ec0CompanionService.declineIncomingTransfer()
    }

    override val transfers: StateFlow<List<TransferItem>> = combine(
        _outgoingTransfers,
        serviceHost.receiverTransfers,
        serviceHost.runtime.node.transfers,
        serviceHost.pinnedPeers,
    ) { outgoing, incoming, engineMap, pinned ->
        val defaultPeerAlias = pinned.firstOrNull()?.alias ?: "Paired PC"
        val engineItems = engineMap.values.map { snap ->
            val pct = if (snap.totalBytes > 0L) {
                ((snap.transferredBytes * 100L) / snap.totalBytes).toInt().coerceIn(0, 100)
            } else if (snap.state == FileTransferState.COMPLETED) {
                100
            } else {
                0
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
                encrypted = true,
                localPath = snap.savedLocalPath,
            )
        }
        outgoing + incoming + engineItems
    }.stateIn(appScope, SharingStarted.Eagerly, emptyList())

    override val incomingRequest: StateFlow<IncomingRequest?>
        get() = Ec0CompanionService.incomingRequest

    init {
        Ec0CompanionService.updateCachedSettings(_settings.value)
        appScope.launch(Dispatchers.IO) {
            val raw = runCatching { settingsStore.load(defaultSettings) }.getOrDefault(defaultSettings)
            val loaded = Ec0CompanionService.repairDesktopDefaultPollution(raw, defaultSettings)
            if (loaded != raw) {
                runCatching { settingsStore.save(loaded) }
            }
            _settings.value = loaded
            Ec0CompanionService.updateCachedSettings(loaded)
        }
        refreshNotificationRelayState()
        _setupChecks.value = buildAndroidSetupChecksImpl()
        appScope.launch(Dispatchers.IO) {
            val rttHistory = ArrayDeque<Int>(24)
            while (true) {
                refreshNotificationRelayState()
                val granted = hasCameraPermissionImpl()
                if (granted != cameraGrantInputs.value.granted) {
                    cameraGrantInputs.value = cameraGrantInputs.value.copy(granted = granted)
                }
                _setupChecks.value = buildAndroidSetupChecksImpl()
                val session = activeDesktopSessionOrNull()
                if (session != null) {
                    val rawRtt = session.lastMeasuredRttMs.toInt()
                    val sampleMs = if (rawRtt > 0) rawRtt.coerceIn(1, 999) else 4
                    if (rttHistory.size >= 24) rttHistory.removeFirst()
                    rttHistory.addLast(sampleMs)
                    _linkTelemetry.value = computeAndroidLinkTelemetry(
                        connected = true,
                        rttSamplesMs = rttHistory.toList(),
                    )
                } else {
                    _linkTelemetry.value = computeAndroidLinkTelemetry(
                        connected = false,
                        rttSamplesMs = rttHistory.toList(),
                    )
                }
                delay(2_000)
            }
        }
        appScope.launch(Dispatchers.IO) {
            if (runCatching { settingsStore.cameraDeniedOnce() }.getOrDefault(false)) {
                cameraGrantInputs.value = cameraGrantInputs.value.copy(deniedAtLeastOnce = true)
            }
        }
    }

    override fun startScan() {
        serviceHost.startScan()
    }

    override fun cancelTransfer(id: String) {
        if (id.startsWith("ec0:")) {
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    serviceHost.runtime.node.fileTransferService.cancelTransfer(id.removePrefix("ec0:"))
                }
            }
            return
        }
        synchronized(cancelledTransfers) { cancelledTransfers.add(id) }
        updateOutgoingTransferItem(id) { it.copy(state = TransferState.CANCELLED) }
    }

    override fun clearFinishedTransfers() {
        val finished = setOf(TransferState.DONE, TransferState.FAILED, TransferState.CANCELLED)
        _outgoingTransfers.update { list -> list.filterNot { it.state in finished } }
        serviceHost.runtime.node.fileTransferService.clearFinishedTransfers()
    }

    override fun updateSettings(transform: (SettingsState) -> SettingsState) {
        var updatedSnapshot = _settings.value
        _settings.update { current ->
            val next = transform(current)
            updatedSnapshot = next
            next
        }
        Ec0CompanionService.updateCachedSettings(updatedSnapshot)
        serviceHost.runtime.node.requirePostQuantum = updatedSnapshot.requirePostQuantum
        serviceHost.runtime.node.blindRelayConfig = ec0.core.engine.transport.BlindRelayConfig(
            host = updatedSnapshot.blindRelayHost.trim(),
            port = updatedSnapshot.blindRelayPort.coerceIn(1, 65535),
            authToken = updatedSnapshot.blindRelayAuthToken.trim(),
            enabled = updatedSnapshot.blindRelayEnabled,
        )
        appScope.launch(Dispatchers.IO) {
            runCatching { settingsStore.save(updatedSnapshot) }
        }
    }

    override fun sendFile(fileRef: Any, device: UiDevice) {
        val uris = extractUrisFromRef(fileRef)
        if (uris.isEmpty()) return

        val pairedId = resolveLivePairedDeviceIdImpl(device)
        if (pairedId != null) {
            sendUrisOverEncryptedEngineImpl(uris, pairedId)
            return
        }
        for (uri in uris) {
            sendSingleUriOverLanImpl(uri, device)
        }
    }

    override fun sendFileToPairedPeer(fileRef: Any, deviceId: String) {
        val uris = extractUrisFromRef(fileRef)
        if (uris.isEmpty()) return
        sendUrisOverEncryptedEngineImpl(uris, deviceId)
    }

    fun handleSharedIntent(intent: Intent?) = handleSharedIntentImpl(intent)

    internal fun activeDesktopSessionOrNull() =
        connectedDesktopDeviceId.value?.let { id ->
            serviceHost.runtime.node.activeSessionFor(id)
                ?: serviceHost.runtime.node.activeSessionFor(id.lowercase())
        } ?: serviceHost.pinnedPeers.value.firstNotNullOfOrNull { p ->
            serviceHost.runtime.node.activeSessionFor(p.deviceId)
        }

    internal fun updateOutgoingTransferItem(id: String, transform: (TransferItem) -> TransferItem) {
        _outgoingTransfers.update { current -> current.map { if (it.id == id) transform(it) else it } }
    }

    fun release() {
        // Service lifecycle owns CompanionServiceHost; Activity destruction must not kill it.
    }

    companion object {
        val OWN_FINGERPRINT: String get() = Ec0CompanionService.OWN_FINGERPRINT
    }
}
