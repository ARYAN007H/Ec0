/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * The seam between the shared UI and the platform hosts (desktop AppState /
 * Android app state). Everything the full-suite UI renders flows through
 * here; no panel knows which platform it is on.
 */
package ec0.ui.models

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One offered file of a pending incoming transfer, UI-safe view. */
data class IncomingFileInfo(val fileName: String, val size: Long)

/** An incoming transfer awaiting the user's decision (accept / decline / trust). */
data class IncomingRequest(
    val senderAlias: String,
    val senderFingerprint: String,
    val senderIp: String,
    val files: List<IncomingFileInfo>,
)

/** Which full-suite features are live on this platform — panels render REAL states only. */
data class Capabilities(
    /** Receiver server accepting incoming connections. */
    val canReceive: Boolean,
    /** Live clipboard sync attached to an engine/OS bridge. */
    val clipboardSync: Boolean,
    /** Notification relay listener active. */
    val notifications: Boolean,
    /** Photo auto-sync job running. */
    val photoSync: Boolean,
    /** Remote input / mirror host available. */
    val remoteInput: Boolean,
)

/**
 * Smart Connect pairing QR code (`motorolardpconnection{...}`) for stock
 * Motorola Smart Connect Android clients to scan.
 */
data class SmartConnectPairingQr(
    val payload: String,
    val size: Int,
    val modules: List<Boolean>,
    val wsPort: Int,
    val deviceName: String,
)

/**
 * ec0↔ec0 pairing QR (`ec0://pair?...`, engine PairingCoordinator) — rendered
 * by the onboarding screen for the phone's in-app scanner to capture.
 */
data class PairingQr(
    val uri: String,
    val size: Int,
    val modules: List<Boolean>,
)

/**
 * A pinned peer for the device-management surface on BOTH desktop and phone.
 */
data class PairedPeerInfo(
    val deviceId: String,
    val alias: String,
    /** First 16 hex chars of SHA-256(publicKeyRaw) — human verification on BOTH screens. */
    val fingerprintPrefix: String,
    val pinnedAtMs: Long,
    val trustLevel: String,
    val connected: Boolean,
    /** Granted capability wire names ("remote_input", "vfs") — per-device grants. */
    val grantedCapabilities: Set<String>,
)

/** Unpair + per-device capability grants (supported on both desktop and Android). */
interface PeerManagementBridge {
    val peers: StateFlow<List<PairedPeerInfo>>
    /** Sends best-effort wire unpair notice, then revokes pin + session. */
    fun unpair(deviceId: String)
    /** Grant/revoke a per-device capability (wire name, e.g. "remote_input"). */
    fun setCapability(deviceId: String, wireName: String, granted: Boolean)
}

/** Remote-input senders — available over a live negotiated session. */
interface RemoteInputBridge {
    val available: StateFlow<Boolean>
    /** Platform opens the full-screen touchpad/keyboard/media controller. */
    fun openTouchpad()
}

/** Phone-camera runtime-permission state for the phone's Settings row. */
data class PhoneCameraGrant(
    val granted: Boolean,
    /** true → the system dialog auto-denies; Enable must bounce to app settings. */
    val needsSystemSettings: Boolean,
    val stateLine: String,
    val detailLine: String,
)

/** Enable action for the phone-camera Settings row (see [PhoneCameraGrant]). */
interface PhoneCameraBridge {
    val grant: StateFlow<PhoneCameraGrant>
    /** Asks Android for the grant, or opens app settings when [PhoneCameraGrant.needsSystemSettings]. */
    fun requestGrant()
}

/** Live link state to the trusted peer — drives the dashboard header and Hero Card. */
data class PeerLinkState(
    val connected: Boolean,
    /** e.g. "USB-C Direct", "Wi-Fi TLS", "searching". */
    val transport: String,
)

/** One notification relayed by the engine, shown on the dashboard tile. */
data class NotificationItem(
    val id: String,
    val appName: String,
    val title: String,
    val body: String,
    val canReply: Boolean,
    val otpCode: String? = null,
    val timestampMs: Long = 0L,
    val appIconB64: String? = null,
    val actions: List<String> = emptyList(),
    val appPackage: String = "",
)

/**
 * Everything the shared UI needs from the host platform. Implementations are
 * thin: desktop wraps [ec0.desktop.state.AppState] + [ec0.desktop.continuity.ContinuityHubController],
 * Android wraps [ec0.android.AndroidAppState]. File refs are opaque (`File` / `List<File>` / `Uri` / `List<Uri>`).
 */
interface UiBridge {
    val devices: StateFlow<List<UiDevice>>
    val transfers: StateFlow<List<TransferItem>>
    val settings: StateFlow<SettingsState>
    val scanning: StateFlow<Boolean>
    val capabilities: Capabilities

    val clipboardSyncEnabled: StateFlow<Boolean> get() = MutableStateFlow(true)
    fun setClipboardSyncEnabled(enabled: Boolean) = Unit

    val notificationRelayEnabled: StateFlow<Boolean> get() = MutableStateFlow(true)
    fun setNotificationRelayEnabled(enabled: Boolean) = Unit

    fun startScan()
    fun cancelTransfer(id: String)
    fun clearFinishedTransfers() {}
    fun updateSettings(transform: (SettingsState) -> SettingsState)

    /** Send an opaque platform file handle (single file or list of files) to the device. */
    fun sendFile(fileRef: Any, device: UiDevice)

    /** Send a file directly to a paired engine peer by deviceId (Hero Card quick action). */
    fun sendFileToPairedPeer(fileRef: Any, deviceId: String) {}

    fun isDarkTheme(): Boolean = false

    val peerManagement: PeerManagementBridge? get() = null
    val remoteInput: RemoteInputBridge? get() = null
    val phoneCamera: PhoneCameraBridge? get() = null

    val smartConnectPairingQr: StateFlow<SmartConnectPairingQr?>
        get() = MutableStateFlow<SmartConnectPairingQr?>(null)

    val pairingQr: StateFlow<PairingQr?> get() = MutableStateFlow<PairingQr?>(null)
    val trustedPeerCount: StateFlow<Int> get() = MutableStateFlow(0)

    /** Currently selected active peer for single-device actions (Mirror, Camera, VFS, Ring). */
    val selectedPeerDeviceId: StateFlow<String?> get() = MutableStateFlow(null)

    /** Selects which paired phone receives single-target Continuity actions. */
    fun selectActivePeer(deviceId: String) {}

    /** Immediately rotates a fresh single-use pairing QR nonce so another phone can pair now. */
    fun refreshPairingQr() {}

    // ---- Ecosystem Hero & Dashboard flows ----

    /** Connected/pinned peers with live battery, transport, and verification metadata. */
    val connectedPeers: StateFlow<List<ConnectedPeerSummary>> get() = MutableStateFlow(emptyList())

    /** Live link state to the trusted peer; null when no peer has ever paired. */
    val peerLink: StateFlow<PeerLinkState?> get() = MutableStateFlow(null)

    /** Transient status/honest-error strip (mirror failures, scan results, …). */
    val statusBanner: StateFlow<String?> get() = MutableStateFlow(null)

    /** Clears the transient status banner once dismissed or auto-expired so it never replays on remount. */
    fun clearStatusBanner() {}

    /** Screen mirror running? */
    val mirrorRunning: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** Camera pipeline state line (e.g. "idle" / "streaming → /dev/video10"), or null if unavailable. */
    val cameraStateText: StateFlow<String?> get() = MutableStateFlow(null)

    /** Live camera studio controls (lens, torch, zoom, resolution, virtual mic). */
    val cameraControls: StateFlow<CameraControlsState?> get() = MutableStateFlow(null)

    /** Last clipboard sync summary line. */
    val clipboardSummary: StateFlow<String> get() = MutableStateFlow("No clipboard items synced yet")

    /** Whether local clipboard changes auto-sync to the trusted peer. */
    val autoSyncClipboard: StateFlow<Boolean> get() = MutableStateFlow(true)

    /** Relayed notifications (bounded, newest-first). */
    val relayedNotifications: StateFlow<List<NotificationItem>> get() = MutableStateFlow(emptyList())

    /** Live remote media session (Now Playing) mirrored across devices. */
    val mediaSession: StateFlow<MediaSessionUi?> get() = MutableStateFlow(null)

    /** True while Find My Phone siren is actively ringing. */
    val findMyRinging: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** True when USB-C adb tunnel is active (desktop). */
    val usbTunnelActive: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** Active URL handoff received from peer, if any. */
    val remoteHandoffUrl: StateFlow<String?> get() = MutableStateFlow(null)

    /** Platform capability hints for Hero / Settings actions. */
    val canRingPhone: Boolean get() = false
    val canLockPc: Boolean get() = false
    val hasUsbTunnelControl: Boolean get() = false
    val hasDesktopIntegration: Boolean get() = false

    fun startScreenMirror() {}
    fun stopScreenMirror() {}
    fun pairWirelessAdb(hostPort: String, pairingCode: String) {}
    fun startCamera() {}
    fun stopCamera() {}
    fun switchCameraLens() {}
    fun setCameraZoom(zoomX100: Int) {}
    fun setCameraFlash(enabled: Boolean) {}
    fun setCameraExposure(ev: Int) {}
    fun setCameraTargetFps(fps: Int) {
        updateSettings { it.copy(cameraFps = fps) }
    }
    fun toggleVirtualMic() {}
    fun setAutoSyncClipboard(enabled: Boolean) {}
    fun pushClipboardNow() {}
    fun sendNotificationReply(id: String, text: String) {}
    fun dismissNotification(id: String) {}
    fun copyOtpCode(code: String) {}
    fun sendMediaControl(action: String, volumePct: Int? = null) {}
    fun triggerFindMyPhone(start: Boolean) {}
    fun lockRemoteWorkstation() {}
    fun toggleUsbTunnel() {}
    fun openRemoteHandoff() {}
    fun dismissRemoteHandoff() {}
    fun sendHandoffUrl(url: String) {}
    fun installDesktopIntegration() {}
    fun setupV4l2Loopback() {}

    /** Dynamic tile registry — peer capabilities ∩ local support. */
    val tiles: StateFlow<List<CapabilityTile>> get() = MutableStateFlow(emptyList())

    fun startMirrorFor(deviceId: String) {}
    fun startCameraFor(deviceId: String) {}

    /** Honest outcome of the last v4l2 pre-flight (null = never run). */
    val v4l2PreflightText: StateFlow<String?> get() = MutableStateFlow(null)

    /** Phone file browser (VFS): current listing (null = nothing browsed yet). */
    val vfsBrowseState: StateFlow<VfsBrowseState?> get() = MutableStateFlow(null)

    fun vfsBrowse(path: String) {}
    fun vfsDownload(path: String) {}
    fun vfsUpload(remoteDirPath: String, fileRef: Any) {}

    /** Launchable Android apps advertised by the connected phone for Virtual Display streaming. */
    val phoneApps: StateFlow<List<AndroidAppUi>> get() = MutableStateFlow(emptyList())
    fun launchPhoneApp(packageName: String) {}

    /** Active/ringing calls relayed from the paired phone. */
    val activeCalls: StateFlow<List<ActiveCallUi>> get() = MutableStateFlow(emptyList())
    fun sendCallAction(callId: String, action: String, smsText: String? = null) {}

    /** Triggers a cached non-reply action button (e.g. Mark as Read / Archive) on the phone. */
    fun triggerNotificationAction(notifId: String, actionIndex: Int, label: String) {}

    /** Safely opens or reveals a completed downloaded transfer inside the app's download folder. */
    fun openCompletedTransfer(localPath: String, revealInFolder: Boolean = false) {}

    /** Real-time link RTT telemetry for the Continuity sparkline card. */
    val linkTelemetry: StateFlow<LinkTelemetryUi> get() = MutableStateFlow(LinkTelemetryUi())

    /** Guided system setup & health checklist items with 1-click fixes. */
    val setupChecks: StateFlow<List<SetupCheckItem>> get() = MutableStateFlow(emptyList())
    fun runSetupCheckAction(checkId: String) {}

    /** Desktop autostart, Universal Control screen-edge barrier, BLE proximity, and Instant Hotspot. */
    fun setAutostartOnLogin(enabled: Boolean) {}
    fun setUniversalControlEdge(edge: String) {}
    fun setWalkAwayAutoLock(enabled: Boolean) {}
    val proximitySummary: StateFlow<String> get() = MutableStateFlow("Off")
    val hotspotSsid: StateFlow<String?> get() = MutableStateFlow(null)
    fun joinPhoneHotspot() {}

    /** True while files are being dragged over the desktop window (AirDrop overlay). */
    val isDragOverWindow: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** Platform capability flag: true on Android 12+ where Material You wallpaper colors are supported. */
    val supportsDynamicColor: Boolean get() = false

    /** Incoming transfer awaiting accept/decline decision. */
    val incomingRequest: StateFlow<IncomingRequest?> get() = MutableStateFlow<IncomingRequest?>(null)

    fun acceptIncoming(trust: Boolean = false) {}
    fun declineIncoming() {}

    // ---- Ecosystem Pro Features (#1..#15) — safe defaults for all platform hosts ----

    /** Feature #1: Phone-to-PC Audio Sink & Full-Duplex Call Audio active state. */
    val audioSinkActive: StateFlow<Boolean> get() = MutableStateFlow(false)
    val callAudioOnPc: StateFlow<Boolean> get() = MutableStateFlow(false)
    fun togglePhoneAudioSink() {}
    fun toggleCallAudioHandoff() {}

    /** Feature #2: Insert from Phone (photo / document_scan / sketch). */
    fun requestPhoneCapture(mode: String) {}
    fun cancelPhoneCapture() {}

    /** Feature #3: Loopback authenticated WebDAV mount URL (null if unmounted). */
    val webDavMountUrl: StateFlow<String?> get() = MutableStateFlow(null)
    fun toggleWebDavPhoneMount() {}

    /** Feature #4: Wireless Second Display ("Sidecar") active state. */
    val sidecarActive: StateFlow<Boolean> get() = MutableStateFlow(false)
    fun toggleSidecarDisplay() {}

    /** Feature #5: Persistent SMS inbox + Global 2FA OTP Auto-Type. */
    val smsThreads: StateFlow<List<SmsThreadUi>> get() = MutableStateFlow(emptyList())
    val pendingOtpCode: StateFlow<String?> get() = MutableStateFlow(null)
    fun requestSmsSync() {}
    fun sendSmsMessage(address: String, body: String) {}
    fun autoTypeLatestOtp() {}

    /** Feature #6: Bidirectional Focus / DND & PipeWire Meeting Auto-Focus. */
    val focusMode: StateFlow<String> get() = MutableStateFlow("off")
    val meetingAutoFocusEnabled: StateFlow<Boolean> get() = MutableStateFlow(true)
    fun setFocusMode(mode: String) {}
    fun setMeetingAutoFocusEnabled(enabled: Boolean) {}

    /** Feature #7: Passive Browser Tab & Video Timestamp Handoff. */
    val activeBrowserTabHandoff: StateFlow<BrowserTabHandoffUi?> get() = MutableStateFlow(null)
    fun openActiveBrowserTabHandoff() {}

    /** Feature #8: Wi-Fi Direct Turbo upgrade toggle. */
    val wifiDirectTurboActive: StateFlow<Boolean> get() = MutableStateFlow(false)
    fun toggleWifiDirectTurbo() {}

    /** Feature #11: Continuity Camera Studio Effects + Adaptive Bitrate. */
    val cameraEffects: StateFlow<CameraEffectsUi> get() = MutableStateFlow(CameraEffectsUi())
    fun toggleCameraCenterStage() {}
    fun toggleCameraPortraitBlur() {}
    fun toggleCameraDeskView() {}

    /** 20-item clipboard history shelf and undo arrival toast. */
    val clipboardShelf: StateFlow<List<ClipboardShelfItemUi>> get() = MutableStateFlow(emptyList())
    val clipboardToast: StateFlow<ClipboardToastUi?> get() = MutableStateFlow(null)
    fun toggleClipboardPin(entryId: String) {}
    fun copyClipboardShelfEntry(entryId: String) {}
    fun undoLastRemoteClipboard() {}
    fun dismissClipboardToast() {}

    /** Native crypto engine backend, keystore sealing backend, and system diagnostics. */
    val nativeEngineLabel: StateFlow<String> get() = MutableStateFlow("JVM fallback")
    val keystoreBackendLabel: StateFlow<String> get() = MutableStateFlow("Local 0600 Key File")
    val diagnosticChecks: StateFlow<List<DiagnosticCheckUi>> get() = MutableStateFlow(emptyList())
    fun runHealthDiagnostics() {}
    fun exportRedactedSupportBundle() {}

    // ---- Embedded Screen Mirror & Touch Injection ----

    /** Live JPEG frame stream for the embedded Zero-ADB interactive Mirror Viewport. */
    val embeddedMirrorFrame: StateFlow<ByteArray?> get() = MutableStateFlow(null)

    /** True while an embedded Zero-ADB mirror session is starting or actively streaming. */
    val embeddedMirrorActive: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** Injects normalized permille (0..1000) touch/swipe/navigation/text into the mirrored phone. */
    fun sendPhoneTouch(
        action: String,
        xPermille: Int = 500,
        yPermille: Int = 500,
        endXPermille: Int = 500,
        endYPermille: Int = 500,
        durationMs: Int = 60,
        text: String? = null,
    ) {}

    /** Saves the current embedded mirror frame as a JPEG screenshot in Downloads. */
    fun saveMirrorScreenshot() {}

    /** True when the live Zero-ADB mirror viewport is popped out into a dedicated desktop window. */
    val mirrorPoppedOut: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** Toggles the native interactive pop-out mirror window without restarting MediaProjection. */
    fun setMirrorPoppedOut(poppedOut: Boolean) {}

    /** Pops the active Zero-ADB mirror stream out into a dedicated interactive window. */
    fun popOutMirrorWindow() {}

    /** True when a USB or Wireless ADB device is connected (required for per-app virtual display streaming). */
    val adbReadyForAppStreaming: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** True when the paired phone advertises Wi-Fi Direct Turbo support. */
    val peerSupportsWifiDirect: StateFlow<Boolean> get() = MutableStateFlow(false)

    /** Monotonic trigger incremented when tray or `--command-palette` requests the Quick Command Palette. */
    val commandPaletteTrigger: StateFlow<Long> get() = MutableStateFlow(0L)

    /** Pending offline-queued actions waiting to auto-deliver on reconnect. */
    val outboxPendingCount: StateFlow<Int> get() = MutableStateFlow(0)

    /** Active Linux Universal Control backend label (e.g. XDG InputCapture Portal / Pointer Edge Watcher). */
    val universalControlBackend: StateFlow<String> get() = MutableStateFlow("Pointer Edge Watcher")

    /** Opt-in GitHub Releases update check result text (null until checked). */
    val updateStatusText: StateFlow<String?> get() = MutableStateFlow(null)
    fun checkForUpdates() {}

    // ---- Notification Mute & Clipboard Controls ----

    /** Per-app notification mute/snooze controls. */
    val mutedNotificationApps: StateFlow<Set<String>> get() = MutableStateFlow(emptySet())
    fun muteNotificationApp(packageName: String) {}
    fun snoozeNotificationApp(packageName: String, minutes: Int = 60) {}
    fun unmuteNotificationApp(packageName: String) {}

    /** Clears all non-pinned items from the cross-device clipboard shelf. */
    fun clearUnpinnedClipboard() {}

    /** Removes a single clipboard shelf item by ID; returns true if removed. */
    fun removeClipboardEntry(entryId: String): Boolean = false

    /** Purges expired sensitive clipboard shelf entries; returns number removed. */
    fun purgeExpiredClipboard(): Int = 0

    // ---- Session Encryption & Verification ----

    /** Live cryptographic suite, ML-KEM-768 status, Safety Number, and rekey epoch. */
    val sessionSecurity: StateFlow<SessionSecurityUi> get() = MutableStateFlow(SessionSecurityUi())

    /** Rotates forward-secret AEAD session keys immediately over the active encrypted link. */
    fun rotateSessionKeysNow() {}

    /** Copies the current session's 16-digit Safety Number (SAS) to the local clipboard. */
    fun copySafetyNumber() {}

    // ---- Continuity Overlays & Hardware Bridges ----

    /** Floating Universal Control screen-edge HUD and instant cursor return. */
    val universalControlHud: StateFlow<UniversalControlHudUi> get() = MutableStateFlow(UniversalControlHudUi())
    fun returnUniversalControlCursor() {}

    /** Floating 2FA OTP pill with live 60-second countdown. */
    val pendingOtpUi: StateFlow<PendingOtpUi?> get() = MutableStateFlow(null)
    fun dismissPendingOtp() {}

    /** Active Continuity Capture request mode ("photo" / "document_scan" / "sketch") while awaiting phone. */
    val pendingCaptureMode: StateFlow<String?> get() = MutableStateFlow(null)

    /** Live two-way PipeWire audio sink, call audio, and wireless mic state. */
    val audioBridgeUi: StateFlow<AudioBridgeUi> get() = MutableStateFlow(AudioBridgeUi())

    /** Dismiss active floating Handoff pill or send current clipboard URL to phone. */
    fun dismissBrowserTabHandoff() {}
    fun sendCurrentClipboardUrlToPhone() {}

    /** Instant screenshot / photo / capture corner preview card. */
    val screenshotPreview: StateFlow<ScreenshotPreviewUi?> get() = MutableStateFlow(null)
    fun copyScreenshotPreview() {}
    fun saveScreenshotPreview() {}
    fun dismissScreenshotPreview() {}

    /** Launches an Android app inside an isolated virtual display with preset & screen-off toggle. */
    fun launchPhoneAppWithPreset(packageName: String, preset: String = "phone", turnScreenOff: Boolean = true) {
        launchPhoneApp(packageName)
    }

    /** Challenge-response biometric desktop unlock state. */
    val biometricUnlockUi: StateFlow<BiometricUnlockUi> get() = MutableStateFlow(BiometricUnlockUi())
    fun requestBiometricDesktopUnlock() {}
    fun respondBiometricUnlock(approved: Boolean) {}

    /** Native Linux file-manager Phone Drive mount path & opener. */
    val phoneDriveSymlinkPath: StateFlow<String?> get() = MutableStateFlow(null)
    fun openPhoneDriveInFileManager() {}

    // ---- AI Agent (MCP) Loopback Bridge & Progressive Disclosure ----

    /** Live status of the local loopback bridge for the Rust `ec0-mcp` server. */
    val mcpBridgeStatus: StateFlow<McpBridgeStatusUi> get() = MutableStateFlow(McpBridgeStatusUi())

    /** Enables or disables the local AI Agent (MCP) bridge immediately. */
    fun setMcpBridgeEnabled(enabled: Boolean) {
        updateSettings { it.copy(mcpBridgeEnabled = enabled) }
    }

    /** Updates the AI Agent permission tier ("read_only", "standard", "full_control"). */
    fun setMcpPermissionTier(tier: String) {
        updateSettings { it.copy(mcpPermissionTier = tier) }
    }

    /** Copies a ready-to-paste MCP client configuration snippet ("claude", "cursor", "claude-code", "codex") to clipboard. */
    fun copyMcpConfig(client: String) {}

    /** Copies the agent integration instructions (AGENTS.md / system prompt) to clipboard. */
    fun copyAgentIntegrationGuide() {}
}
