/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Foreground Android [Service] (`connectedDevice`, `START_STICKY`) that keeps
 * [CompanionServiceHost] alive across Activity lifecycle transitions and
 * OEM background freezes.
 */
package ec0.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import ec0.core.engine.EngineConnectionState
import ec0.core.engine.EngineConstants
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.protocol.AndroidAppInfo
import ec0.core.engine.protocol.CameraStatusInfo
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.protocol.VfsProtocol
import ec0.core.engine.protocol.WorkstationLockCommand
import ec0.core.engine.services.ServiceCrashLoopWatchdog
import ec0.core.engine.services.VfsPhoneService
import ec0.core.localsend.DeviceType
import ec0.core.localsend.ProtocolType
import ec0.core.localsend.client.LocalsendUdpDiscovery
import ec0.core.localsend.dto.PrepareUploadRequestDtoV2
import ec0.core.localsend.server.AcceptPolicy
import ec0.core.localsend.server.LocalsendReceiverConfig
import ec0.core.localsend.server.LocalsendReceiverKtor
import ec0.core.localsend.server.ReceiverAcceptance
import ec0.ui.models.IncomingFileInfo
import ec0.ui.models.IncomingRequest
import ec0.ui.models.SettingsState
import ec0.ui.models.TransferItem
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class Ec0CompanionService : Service() {

    inner class LocalBinder : Binder() {
        val service: Ec0CompanionService get() = this@Ec0CompanionService
        val host: CompanionServiceHost? get() = activeHost
    }

    private val binder = LocalBinder()
    private val serviceUiScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, throwable ->
            android.util.Log.e("ec0.CompanionService", "Unhandled serviceUiScope error", throwable)
        },
    )
    private var lastNotificationPeer: String? = null
    private var connectionObserverStarted = false
    private var keepHostAliveOnSelfStop = false

    override fun onCreate() {
        super.onCreate()
        activeServiceInstance = this
        val promoted = promoteToForeground()
        runCatching {
            val host = ensureHostStarted(applicationContext, promoteHook = { runCatching { promoteToForeground() } })
            host.start()
            observeConnectionForQuietShade(host)
        }.onFailure { err ->
            android.util.Log.e("ec0.CompanionService", "Failed to start companion host in onCreate", err)
        }
        if (!promoted) {
            android.util.Log.w("ec0.CompanionService", "Could not promote foreground service in onCreate; stopping service to avoid Android FGS timeout crash")
            keepHostAliveOnSelfStop = true
            runCatching { stopSelf() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeServiceInstance = this
        val promoted = promoteToForeground()
        val host = runCatching {
            val started = ensureHostStarted(applicationContext, promoteHook = { runCatching { promoteToForeground() } })
            started.start()
            observeConnectionForQuietShade(started)
            started
        }.onFailure { err ->
            android.util.Log.e("ec0.CompanionService", "Failed to start companion host in onStartCommand", err)
        }.getOrNull()

        val pairUri = intent?.getStringExtra(EXTRA_PAIR_URI)?.takeIf { it.isNotBlank() }
        if (pairUri != null && host != null) {
            runCatching { host.pairWithUriAsync(pairUri) }
        }
        if (!promoted) {
            android.util.Log.w("ec0.CompanionService", "Could not promote foreground service in onStartCommand; stopping service gracefully")
            keepHostAliveOnSelfStop = true
            runCatching { stopSelf(startId) }
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        serviceUiScope.cancel()
        if (!keepHostAliveOnSelfStop) {
            shutdownActiveHost()
        }
        super.onDestroy()
    }

    private fun observeConnectionForQuietShade(host: CompanionServiceHost) {
        if (connectionObserverStarted) return
        connectionObserverStarted = true
        serviceUiScope.launch {
            host.runtime.node.connectionStates.collect {
                val peerName = connectedDesktopAlias()
                if (peerName != lastNotificationPeer) {
                    lastNotificationPeer = peerName
                    runCatching {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        nm?.notify(NOTIFICATION_ID, buildCompanionNotification(peerName))
                    }
                }
            }
        }
    }

    private fun buildCompanionNotification(peerName: String?): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val pushClipPi = PendingIntent.getActivity(
            this,
            1,
            Intent(this, Ec0QuickShareActivity::class.java).apply {
                action = Ec0QuickShareActivity.ACTION_QUICK_PUSH_CLIPBOARD
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val lockPcPi = PendingIntent.getActivity(
            this,
            2,
            Intent(this, Ec0QuickShareActivity::class.java).apply {
                action = Ec0QuickShareActivity.ACTION_QUICK_LOCK_PC
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (peerName != null) "Connected to $peerName" else "ec0 Continuity ready"
        val text = if (peerName != null) {
            "Post-quantum link active · Clipboard, AirDrop & Focus synced"
        } else {
            "Waiting quietly for paired PC on local network"
        }

        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pendingIntent)
            .addAction(Notification.Action.Builder(null, "Send Clipboard", pushClipPi).build())
            .addAction(Notification.Action.Builder(null, "Lock PC", lockPcPi).build())
            .setOngoing(true)
            .build()
    }

    private fun promoteToForeground(): Boolean {
        return runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "ec0 Companion Service",
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = "Quietly keeps your phone linked to your paired Linux PC without status-bar clutter."
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }

            val peerName = connectedDesktopAlias()
            lastNotificationPeer = peerName
            val notification = buildCompanionNotification(peerName)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cameraGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.CAMERA,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (cameraActiveFlag && cameraGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (mediaProjectionActiveFlag && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                fun tryTypedStart(type: Int): Boolean = runCatching {
                    startForeground(NOTIFICATION_ID, notification, type)
                    true
                }.onFailure { err ->
                    android.util.Log.w("ec0.CompanionService", "startForeground(type=$type) failed: ${err.message}")
                }.getOrDefault(false)

                val promoted = tryTypedStart(serviceType) ||
                    (serviceType != ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE &&
                        tryTypedStart(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)) ||
                    tryTypedStart(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) ||
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        runCatching {
                            startForeground(NOTIFICATION_ID, notification)
                            true
                        }.getOrDefault(false))
                promoted
            } else {
                startForeground(NOTIFICATION_ID, notification)
                true
            }
        }.onFailure { err ->
            android.util.Log.w("ec0.CompanionService", "promoteToForeground threw: ${err.message}")
        }.getOrDefault(false)
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "ec0"
        const val NOTIFICATION_ID = 49880
        const val EXTRA_PAIR_URI = "ec0.android.extra.PAIR_URI"

        @Volatile
        private var cachedOwnFingerprint: String? = null

        @Volatile
        private var appContextHolder: Context? = null

        val OWN_FINGERPRINT: String
            get() {
                cachedOwnFingerprint?.let { return it }
                val fp = _latestSettings.value.ownFingerprint.ifBlank {
                    java.util.UUID.randomUUID().toString()
                }
                cachedOwnFingerprint = fp
                if (_latestSettings.value.ownFingerprint.isBlank()) {
                    persistOwnFingerprint(fp)
                }
                return fp
            }

        private fun androidDefaultSettings(): SettingsState = SettingsState(
            alias = Build.MODEL.orEmpty().ifBlank { "Android" },
            deviceModel = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifBlank { "Android" },
            deviceType = DeviceType.MOBILE,
            protocol = ProtocolType.HTTP,
        )

        internal fun repairDesktopDefaultPollution(
            loaded: SettingsState,
            fallback: SettingsState,
        ): SettingsState {
            val isPollutedDesktopDefault =
                loaded.deviceType == DeviceType.DESKTOP ||
                    (loaded.alias.equals("ec0-desktop", ignoreCase = true) &&
                        loaded.deviceModel.equals("Linux", ignoreCase = true))
            if (!isPollutedDesktopDefault) return loaded
            return loaded.copy(
                alias = fallback.alias,
                deviceModel = fallback.deviceModel,
                deviceType = DeviceType.MOBILE,
            )
        }

        private fun persistOwnFingerprint(fp: String) {
            val context = appContextHolder ?: return
            val scope = activeServiceScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope.launch {
                runCatching {
                    val store = AndroidSettingsStore(context)
                    val fallback = androidDefaultSettings()
                    val current = repairDesktopDefaultPollution(store.load(fallback), fallback)
                    val updated = if (current.ownFingerprint.isBlank()) {
                        current.copy(ownFingerprint = fp)
                    } else {
                        current
                    }
                    if (updated != current || current.ownFingerprint.isBlank()) {
                        store.save(updated)
                        _latestSettings.value = updated
                    }
                }
            }
        }

        private val hostLock = Any()

        @Volatile
        private var activeHost: CompanionServiceHost? = null

        @Volatile
        private var activeClipboardWatcher: AndroidClipboardWatcher? = null

        @Volatile
        private var activeCameraStreamer: Ec0CameraStreamer? = null

        @Volatile
        private var activeScreenMirrorStreamer: Ec0ScreenMirrorStreamer? = null

        @Volatile
        private var activePromoteHook: (() -> Unit)? = null

        @Volatile
        private var activeServiceInstance: Ec0CompanionService? = null

        @Volatile
        internal var mediaProjectionActiveFlag: Boolean = false

        @Volatile
        internal var cameraActiveFlag: Boolean = false

        private val _pendingProjectionMirror = MutableStateFlow<PendingProjectionMirrorRequest?>(null)
        val pendingProjectionMirror: StateFlow<PendingProjectionMirrorRequest?> = _pendingProjectionMirror.asStateFlow()

        private val _activeSidecarCommand = MutableStateFlow<ec0.core.engine.protocol.SidecarStartCommand?>(null)
        val activeSidecarCommand: StateFlow<ec0.core.engine.protocol.SidecarStartCommand?> = _activeSidecarCommand.asStateFlow()

        fun onSidecarStartedFromDesktop(command: ec0.core.engine.protocol.SidecarStartCommand) {
            _activeSidecarCommand.value = command
        }

        fun onSidecarStoppedFromDesktop() {
            _activeSidecarCommand.value = null
            SidecarDisplayActivity.closeIfOpen()
        }

        fun connectedDesktopHost(): String? {
            val host = activeHost ?: return null
            val node = host.runtime.node
            val connectedId = node.connectionStates.value
                .entries.firstOrNull { it.value == EngineConnectionState.CONNECTED }?.key
                ?: return null
            return node.activeSessionFor(connectedId)?.peerRemoteIp
                ?: node.discoveredPeers.value
                    .firstOrNull { it.deviceId.equals(connectedId, ignoreCase = true) }
                    ?.addresses?.firstOrNull()
        }

        fun sendSidecarTouch(event: ec0.core.engine.protocol.SidecarTouchInputEvent) {
            val host = activeHost ?: return
            val scope = activeServiceScope ?: return
            scope.launch(Dispatchers.IO) {
                val node = host.runtime.node
                val session = node.pinnedPeers.value.firstNotNullOfOrNull { peer ->
                    node.activeSessionFor(peer.deviceId) ?: node.activeSessionFor(peer.deviceId.lowercase())
                } ?: node.connectionStates.value
                    .filterValues { it == EngineConnectionState.CONNECTED }
                    .keys
                    .firstNotNullOfOrNull { node.activeSessionFor(it) }
                    ?: return@launch
                runCatching { node.sidecarDisplayService.sendTouchInput(event, session) }
            }
        }

        fun stopSidecarFromPhone() {
            _activeSidecarCommand.value = null
            SidecarDisplayActivity.closeIfOpen()
            val host = activeHost ?: return
            val scope = activeServiceScope ?: return
            scope.launch(Dispatchers.IO) {
                val node = host.runtime.node
                val session = node.pinnedPeers.value.firstNotNullOfOrNull { peer ->
                    node.activeSessionFor(peer.deviceId) ?: node.activeSessionFor(peer.deviceId.lowercase())
                } ?: node.connectionStates.value
                    .filterValues { it == EngineConnectionState.CONNECTED }
                    .keys
                    .firstNotNullOfOrNull { node.activeSessionFor(it) }
                runCatching { node.sidecarDisplayService.stopSidecar(session) }
            }
        }

        fun startProjectionMirrorWithGrant(resultCode: Int, resultData: Intent): Boolean {
            val req = _pendingProjectionMirror.value ?: return false
            _pendingProjectionMirror.value = null
            Ec0CompanionServiceHelpers.cancelMirrorApprovalNotification(appContextHolder)
            mediaProjectionActiveFlag = true
            val promote = activePromoteHook ?: activeServiceInstance?.let { svc -> { svc.promoteToForeground() } }
            if (promote != null) {
                runCatching { promote.invoke() }
            } else {
                appContextHolder?.let { ctx ->
                    runCatching { ctx.startForegroundService(Intent(ctx, Ec0CompanionService::class.java)) }
                }
            }
            val streamer = activeScreenMirrorStreamer ?: return false
            val started = streamer.startWithProjectionGrant(resultCode, resultData, req)
            if (!started) {
                mediaProjectionActiveFlag = false
                runCatching { promote?.invoke() }
            }
            return started
        }

        fun dismissPendingProjectionMirror() {
            _pendingProjectionMirror.value = null
            Ec0CompanionServiceHelpers.cancelMirrorApprovalNotification(appContextHolder)
        }

        fun stopActiveScreenMirror() {
            mediaProjectionActiveFlag = false
            Ec0CompanionServiceHelpers.cancelMirrorApprovalNotification(appContextHolder)
            runCatching { activeScreenMirrorStreamer?.stop() }
            val promote = activePromoteHook ?: activeServiceInstance?.let { svc -> { svc.promoteToForeground() } }
            runCatching { promote?.invoke() }
        }

        fun activeCameraStatusFlow(): StateFlow<CameraStatusInfo>? = activeCameraStreamer?.liveStatus

        fun stopActiveCameraFromPhone() {
            cameraActiveFlag = false
            runCatching { activeCameraStreamer?.stopFromPhone() }
            val promote = activePromoteHook ?: activeServiceInstance?.let { svc -> { svc.promoteToForeground() } }
            runCatching { promote?.invoke() }
        }

        @Volatile
        private var activeCallStateMonitor: Ec0CallStateMonitor? = null

        @Volatile
        var ringControllerRef: FindMyRingController? = null

        @Volatile
        private var activeServiceScope: CoroutineScope? = null

        @Volatile
        private var pendingRequestRef: Pair<PrepareUploadRequestDtoV2, CompletableDeferred<ReceiverAcceptance>>? = null

        val crashLoopWatchdog = ServiceCrashLoopWatchdog()

        private val _incomingRequest = MutableStateFlow<IncomingRequest?>(null)
        val incomingRequest: StateFlow<IncomingRequest?> = _incomingRequest.asStateFlow()

        private val _latestSettings = MutableStateFlow(
            SettingsState(
                alias = Build.MODEL.orEmpty().ifBlank { "Android" },
                deviceModel = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim().ifBlank { "Android" },
                deviceType = DeviceType.MOBILE,
                protocol = ProtocolType.HTTP,
            ),
        )

        fun updateCachedSettings(settings: SettingsState) {
            _latestSettings.value = settings
        }

        fun acceptIncomingTransfer(
            trust: Boolean,
            onTrustFingerprint: (String) -> Unit,
        ) {
            pendingRequestRef?.let { (request, decision) ->
                if (trust) {
                    onTrustFingerprint(request.info.fingerprint)
                }
                decision.complete(ReceiverAcceptance.ACCEPT(request.files.keys))
            }
        }

        fun declineIncomingTransfer() {
            pendingRequestRef?.second?.complete(ReceiverAcceptance.DECLINE)
        }

        fun currentHost(): CompanionServiceHost? = activeHost

        fun startServiceAndGetHost(
            context: Context,
            initialSettings: SettingsState? = null,
            ec0StoreDir: File = File(context.applicationContext.filesDir, "ec0"),
        ): CompanionServiceHost {
            appContextHolder = context.applicationContext
            if (initialSettings != null) {
                _latestSettings.value = initialSettings
            }
            val appCtx = context.applicationContext
            val host = ensureHostStarted(appCtx, ec0StoreDir)
            val intent = Intent(appCtx, Ec0CompanionService::class.java)
            runCatching {
                appCtx.startForegroundService(intent)
            }.onFailure { err ->
                android.util.Log.w("ec0.CompanionService", "startForegroundService failed, host remains active in-process: ${err.message}")
                runCatching { appCtx.startService(intent) }
            }
            return host
        }

        internal fun ensureHostStarted(
            appContext: Context,
            ec0StoreDir: File = File(appContext.filesDir, "ec0"),
            promoteHook: (() -> Unit)? = null,
        ): CompanionServiceHost {
            synchronized(hostLock) {
                activeHost?.let { existing ->
                    if (promoteHook != null) {
                        activePromoteHook = promoteHook
                        activeCameraStreamer?.onArming = promoteHook
                    }
                    existing.start()
                    return existing
                }

                val serviceScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
                        android.util.Log.e("ec0.CompanionService", "Unhandled serviceScope error", throwable)
                    },
                )
                activeServiceScope = serviceScope
                crashLoopWatchdog.recordHealthyStart()

                val downloadDir = File(
                    appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir,
                    "ec0",
                ).also { it.mkdirs() }

                val clipboardSettingsStore = AndroidSettingsStore(
                    appContext.applicationContext.ec0SettingsDataStore,
                )
                val clipboardSyncSwitch = ClipboardSyncSwitch(clipboardSettingsStore.clipboardSyncEnabled())
                val clipboardEchoGuard = ClipboardEchoGuard()
                val findMyRingController = FindMyRingController(appContext)
                ringControllerRef = findMyRingController

                activePromoteHook = promoteHook
                val cameraStreamer = Ec0CameraStreamer(appContext)
                cameraStreamer.onArming = {
                    cameraActiveFlag = true
                    runCatching { (activePromoteHook ?: promoteHook)?.invoke() }
                }
                activeCameraStreamer = cameraStreamer
                val screenMirrorStreamer = Ec0ScreenMirrorStreamer(appContext)
                activeScreenMirrorStreamer = screenMirrorStreamer

                var runtimeHolder: AndroidCompanionRuntime? = null
                val callMonitor = Ec0CallStateMonitor(appContext) { callInfo ->
                    runtimeHolder?.publishPhoneCallState(callInfo)
                }
                activeCallStateMonitor = callMonitor

                val hardwareKeySealer = AndroidHardwareKeySealer(configDir = ec0StoreDir)
                val runtime = AndroidCompanionRuntime.createWithPersistentStores(
                    storeDir = ec0StoreDir,
                    phoneModelName = _latestSettings.value.alias.ifBlank { Build.MODEL.ifBlank { "Android" } },
                    callbacks = AndroidHonestPlatformCallbacks(
                        appContext,
                        clipboardEchoGuard,
                        findMyRingController,
                        clipboardSyncGate = clipboardSyncSwitch,
                        cameraStreamer = cameraStreamer,
                        callStateMonitor = callMonitor,
                        onClipboardShelfRecord = { clipItem ->
                            runtimeHolder?.node?.clipboardShelfManager?.recordItem(
                                item = clipItem,
                                sourceAlias = "Paired PC",
                                isRemote = true,
                            )
                        },
                    ),
                    listenPort = EngineConstants.PRIMARY_PORT,
                    downloadDir = downloadDir,
                    masterKeyProvider = hardwareKeySealer,
                )
                runtimeHolder = runtime
                findMyRingController.onStoppedLocally = {
                    serviceScope.launch(Dispatchers.IO) {
                        val sessions = runtime.node.pinnedPeers.value.mapNotNull { peer ->
                            runtime.node.activeSessionFor(peer.deviceId)
                                ?: runtime.node.activeSessionFor(peer.deviceId.lowercase())
                        }.ifEmpty {
                            runtime.node.connectionStates.value
                                .filterValues { it == EngineConnectionState.CONNECTED }
                                .keys
                                .mapNotNull { runtime.node.activeSessionFor(it) }
                        }
                        for (session in sessions) {
                            runCatching {
                                runtime.node.handoffAndProximityService.triggerFindMyPhoneRing(
                                    start = false,
                                    durationSeconds = 1,
                                    session = session,
                                )
                            }
                        }
                    }
                }
                callMonitor.start()
                Ec0UniversalControlAccessibilityService.onReturnToDesktopRequested = { leaveCmd ->
                    serviceScope.launch(Dispatchers.IO) {
                        val sessions = runtime.node.pinnedPeers.value.mapNotNull { peer ->
                            runtime.node.activeSessionFor(peer.deviceId)
                                ?: runtime.node.activeSessionFor(peer.deviceId.lowercase())
                        }.ifEmpty {
                            runtime.node.connectionStates.value
                                .filterValues { it == EngineConnectionState.CONNECTED }
                                .keys
                                .mapNotNull { runtime.node.activeSessionFor(it) }
                        }
                        for (session in sessions) {
                            runCatching {
                                session.sendCmd(
                                    cmdType = ec0.core.engine.protocol.UniversalControlProtocol.CMD_CURSOR_HANDOFF,
                                    cmdBody = leaveCmd.toJsonObject(),
                                    category = ec0.core.engine.protocol.UniversalControlProtocol.CATEGORY_INPUT,
                                    timestampMs = System.currentTimeMillis(),
                                )
                            }
                        }
                    }
                }

                val vfsPhoneService = VfsPhoneService(
                    rootsProvider = { Ec0CompanionServiceHelpers.buildAndroidVfsRoots(appContext) },
                    accessGranted = { true },
                    allowUploads = { _latestSettings.value.allowVfsUploads },
                    thumbnailProvider = { file -> Ec0CompanionServiceHelpers.buildSafeVfsThumbnail(file) },
                    asyncExecutor = { block -> serviceScope.launch(Dispatchers.IO) { runCatching(block) } },
                    deniedRootHint = {
                        if (Ec0CompanionServiceHelpers.hasExternalStorageAccess(appContext)) null
                        else "grant 'All files access' in ec0 on your phone to browse DCIM/Downloads"
                    },
                )
                runtime.node.controlEnvelopeInterceptor = { peerDeviceId, envelope ->
                    val bodyType = envelope.bodyType
                    if (bodyType == "mirror_projection_start") {
                        val body = envelope.innerBodyObject
                        val host = (body?.get("host") as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                        val port = (body?.get("port") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
                        val token = (body?.get("token") as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                        val fps = (body?.get("max_fps") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 60
                        val bitrate = (body?.get("bitrate_kbps") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 6_000
                        if (!host.isNullOrBlank() && port != null && port in 1..65535 && !token.isNullOrBlank()) {
                            _pendingProjectionMirror.value = PendingProjectionMirrorRequest(
                                host = host,
                                port = port,
                                tokenHex = token,
                                maxFps = fps,
                                bitrateKbps = bitrate,
                            )
                            Ec0CompanionServiceHelpers.showMirrorApprovalNotification(appContext)
                        }
                        true
                    } else if (bodyType == "mirror_projection_stop") {
                        _pendingProjectionMirror.value = null
                        Ec0CompanionServiceHelpers.cancelMirrorApprovalNotification(appContextHolder)
                        stopActiveScreenMirror()
                        true
                    } else {
                        val session = runtime.node.activeSessionFor(peerDeviceId)
                        if (session != null) {
                            vfsPhoneService.handleControlEnvelope(
                                peerDeviceId = peerDeviceId,
                                envelope = envelope,
                                sendInfo = { infoType, body ->
                                    session.sendInfo(
                                        infoType = infoType,
                                        infoBody = body,
                                        category = VfsProtocol.CATEGORY_VFS,
                                    )
                                },
                            )
                        } else {
                            false
                        }
                    }
                }

                val appsAdvertisedPeers = HashSet<String>()
                serviceScope.launch(Dispatchers.IO) {
                    runtime.node.connectionStates.collect { states ->
                        val connectedIds = states.filterValues { it == EngineConnectionState.CONNECTED }.keys
                        appsAdvertisedPeers.retainAll(connectedIds)
                        for (peerId in connectedIds) {
                            if (appsAdvertisedPeers.add(peerId)) {
                                runCatching {
                                    val apps = Ec0CompanionServiceHelpers.queryLaunchableAndroidApps(appContext)
                                    if (apps.isNotEmpty()) {
                                        runtime.node.sendAppList(peerId, apps)
                                    }
                                }
                            }
                        }
                    }
                }

                val seenDesktopNotifs = LinkedHashSet<String>()
                serviceScope.launch(Dispatchers.IO) {
                    runtime.node.notifications.collect { list ->
                        for (notif in list) {
                            val pkgLower = notif.packageName.lowercase()
                            val appLower = notif.appName.lowercase()
                            if (pkgLower == appContext.packageName.lowercase() || appLower == "ec0") continue
                            val dedupeKey = "${notif.notifId}:${notif.timestampMs}"
                            val isNew = synchronized(seenDesktopNotifs) {
                                val added = seenDesktopNotifs.add(dedupeKey)
                                while (seenDesktopNotifs.size > 512) {
                                    seenDesktopNotifs.iterator().let { it.next(); it.remove() }
                                }
                                added
                            }
                            if (isNew) {
                                Ec0CompanionServiceHelpers.postRelayedDesktopNotification(appContext, notif)
                            }
                        }
                    }
                }

                val clipboardWatcher = AndroidClipboardWatcher(
                    appContext = appContext,
                    runtime = runtime,
                    echoGuard = clipboardEchoGuard,
                    isAppFocused = { isAppFocusedForClipboard },
                    pushScope = serviceScope,
                    syncSwitch = clipboardSyncSwitch,
                    autoRelayImages = { _latestSettings.value.autoRelayScreenshots },
                )

                val decideCallback: suspend (PrepareUploadRequestDtoV2, String) -> ReceiverAcceptance =
                    { request, _ ->
                        val fingerprint = request.info.fingerprint
                        if (fingerprint in _latestSettings.value.trustedFingerprints) {
                            ReceiverAcceptance.ACCEPT(request.files.keys)
                        } else {
                            val decision = CompletableDeferred<ReceiverAcceptance>()
                            pendingRequestRef = request to decision
                            _incomingRequest.value = IncomingRequest(
                                senderAlias = request.info.alias,
                                senderFingerprint = fingerprint,
                                senderIp = "",
                                files = request.files.values.map { IncomingFileInfo(it.fileName, it.size) },
                            )
                            try {
                                decision.await()
                            } finally {
                                _incomingRequest.value = null
                                pendingRequestRef = null
                            }
                        }
                    }

                val ktorReceiver = LocalsendReceiverKtor(
                    config = LocalsendReceiverConfig(
                        alias = _latestSettings.value.alias,
                        deviceModel = _latestSettings.value.deviceModel,
                        deviceType = _latestSettings.value.deviceType,
                        requiredPin = _latestSettings.value.pin.takeIf { _latestSettings.value.requirePin },
                        destination = downloadDir.toPath(),
                        acceptPolicy = AcceptPolicy.ASK,
                        fingerprint = OWN_FINGERPRINT,
                    ),
                    decide = decideCallback,
                )

                val receiverHandle = object : CompanionReceiverHandle {
                    override val transferQueue: StateFlow<List<TransferItem>>
                        get() = ktorReceiver.transferQueue

                    override fun start() = ktorReceiver.start()
                    override fun stop() = ktorReceiver.stop()
                }

                val multicastHandle = object : MulticastLockHandle {
                    private var lock: WifiManager.MulticastLock? = null
                    override val isHeld: Boolean get() = lock?.isHeld == true

                    override fun acquire() {
                        if (lock?.isHeld == true) return
                        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                        lock = wifi.createMulticastLock("ec0-discovery").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }

                    override fun release() {
                        runCatching {
                            if (lock?.isHeld == true) lock?.release()
                        }
                        lock = null
                    }
                }

                val discovery = LocalsendUdpDiscovery(
                    settingsProvider = { _latestSettings.value },
                    ownFingerprint = { OWN_FINGERPRINT },
                )

                val wireCaptureHandler: () -> Unit = {
                    runtime.node.continuityCaptureService.onRemoteCaptureRequestHandler = { cmd, _ ->
                        _incomingCaptureRequest.value = cmd
                        if (!isAppFocusedForClipboard) {
                            Ec0CompanionServiceHelpers.showCaptureRequestNotification(appContext, cmd)
                        }
                    }
                }

                val host = CompanionServiceHost(
                    runtime = runtime,
                    multicastLock = multicastHandle,
                    receiver = receiverHandle,
                    discoverSweep = { discovery.discoverSweep() },
                    scope = serviceScope,
                    startAsyncOnIo = true,
                    onRuntimeStarted = wireCaptureHandler,
                )
                activeHost = host
                activeClipboardWatcher = clipboardWatcher
                clipboardWatcher.start()

                val screenshotObserver = Ec0ScreenshotObserver(
                    appContext = appContext,
                    scope = serviceScope,
                    isEnabled = { _latestSettings.value.autoRelayScreenshots },
                    onScreenshotReady = { info ->
                        runtime.node.activeSessions().forEach { session ->
                            runtime.node.sendScreenshotArrival(session.peerDeviceId, info)
                        }
                    },
                )
                activeScreenshotObserver = screenshotObserver
                screenshotObserver.start()
                host.start()

                wireQuickSettingsTileCallbacks(host, clipboardWatcher, clipboardSettingsStore, serviceScope)
                return host
            }
        }

        private fun wireQuickSettingsTileCallbacks(
            host: CompanionServiceHost,
            clipboardWatcher: AndroidClipboardWatcher,
            clipboardSettingsStore: AndroidSettingsStore,
            serviceScope: CoroutineScope,
        ) {
            Ec0TileState.clipboardSyncEnabled = { clipboardWatcher.isStarted() }
            Ec0TileState.setClipboardSyncEnabled = { enabled ->
                clipboardWatcher.setEnabled(enabled)
                serviceScope.launch(Dispatchers.IO) {
                    runCatching { clipboardSettingsStore.setClipboardSyncEnabled(enabled) }
                }
            }
            Ec0TileState.lockWorkstation = {
                val desktopId = host.pinnedPeers.value
                    .firstOrNull { host.runtime.node.activeSessionFor(it.deviceId) != null }
                    ?.deviceId
                val session = desktopId?.let { host.runtime.node.activeSessionFor(it) }
                if (session == null) {
                    false
                } else {
                    runCatching {
                        session.sendCmd(
                            cmdType = ProximitySecurityProtocol.CMD_WORKSTATION_LOCK,
                            cmdBody = WorkstationLockCommand(
                                action = WorkstationLockCommand.ACTION_LOCK,
                                reason = "qs_tile",
                            ).toJsonObject(),
                            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
                            timestampMs = System.currentTimeMillis(),
                        )
                        true
                    }.getOrDefault(false)
                }
            }
            Ec0TileState.focusMode = { host.runtime.node.focusSyncService.focusState.value.mode }
            Ec0TileState.toggleFocusMode = { toggleFocusModeFromSystem() }
            Ec0TileState.connectedPeerAlias = { connectedDesktopAlias() }
        }

        @Volatile
        var isAppFocusedForClipboard: Boolean = false
            private set

        fun onMainActivityFocusChanged(focused: Boolean) {
            isAppFocusedForClipboard = focused
            if (focused) activeClipboardWatcher?.onFocusGained()
        }

        fun pushClipboardFromActivity(
            text: String,
            isSensitive: Boolean = false,
            forcePush: Boolean = false,
        ) {
            activeClipboardWatcher?.pushText(text, isSensitive, forceFocused = true, forcePush = forcePush)
            val trimmed = text.trim()
            if (trimmed.isNotEmpty()) {
                activeHost?.runtime?.node?.clipboardShelfManager?.recordItem(
                    item = ClipboardItem.text(text = trimmed, isSensitive = isSensitive),
                    sourceAlias = "This Phone",
                    isRemote = false,
                )
            }
        }

        fun pushClipboardImageFromActivity(
            uri: Uri,
            mimeHint: String? = null,
            isSensitive: Boolean = false,
            forcePush: Boolean = false,
        ) {
            activeClipboardWatcher?.pushImageUri(
                uri = uri,
                mimeHint = mimeHint,
                isSensitive = isSensitive,
                forceFocused = true,
                forcePush = forcePush,
            )
        }

        fun hasAnyPairedPeer(context: Context): Boolean {
            val hostCount = activeHost?.pinnedPeers?.value?.size ?: 0
            if (hostCount > 0) return true
            return Ec0BootPolicy.shouldAutoStartOnBoot(File(context.applicationContext.filesDir, "ec0"))
        }

        fun connectedDesktopAlias(): String? {
            val host = activeHost ?: return null
            val node = host.runtime.node
            val peer = host.pinnedPeers.value.firstOrNull { node.activeSessionFor(it.deviceId) != null }
            return peer?.alias ?: node.activeSessions().firstOrNull()?.peerAlias
        }

        fun toggleFocusModeFromSystem(): String {
            val host = activeHost ?: return "off"
            val node = host.runtime.node
            val current = node.focusSyncService.focusState.value.mode
            val next = if (current == "off") "dnd" else "off"
            val session = node.activeSessions().firstOrNull()
            val updated = node.focusSyncService.setLocalFocusMode(
                mode = next,
                source = "quick_action",
                session = session,
            )
            return updated.mode
        }

        fun sendHandoffUrlToConnectedPc(url: String): Boolean {
            val host = activeHost ?: return false
            val session = host.runtime.node.activeSessions().firstOrNull() ?: return false
            val scope = activeServiceScope ?: return false
            scope.launch(Dispatchers.IO) {
                runCatching {
                    host.runtime.node.handoffAndProximityService.sendHandoffOpen(
                        url = url.trim(),
                        title = "Phone Share",
                        session = session,
                    )
                }
            }
            return true
        }

        fun sendSharedUrisToConnectedPc(context: Context, uris: List<Uri>): Boolean {
            val host = activeHost ?: return false
            val scope = activeServiceScope ?: return false
            return Ec0CompanionServiceHelpers.sendSharedUrisToConnectedPc(context, uris, host, scope)
        }

        @Volatile
        private var activeScreenshotObserver: Ec0ScreenshotObserver? = null

        private val _incomingCaptureRequest = MutableStateFlow<CaptureRequestCommand?>(null)
        val incomingCaptureRequest: StateFlow<CaptureRequestCommand?> = _incomingCaptureRequest.asStateFlow()

        fun dismissCaptureRequest() {
            _incomingCaptureRequest.value = null
        }

        fun cancelCaptureRequest(reason: String = "cancelled_on_phone") {
            val pending = _incomingCaptureRequest.value
            _incomingCaptureRequest.value = null
            if (pending == null) return
            val host = activeHost ?: return
            val session = host.runtime.node.activeSessions().firstOrNull() ?: return
            val scope = activeServiceScope
            if (scope != null) {
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        host.runtime.node.continuityCaptureService.sendCaptureCancelled(
                            requestId = pending.requestId,
                            reason = reason,
                            session = session,
                        )
                    }
                }
            }
        }

        fun deliverCaptureResultAsync(
            result: CaptureResultInfo,
            onComplete: (Boolean, String?) -> Unit,
        ) {
            val host = activeHost
            val session = host?.runtime?.node?.activeSessions()?.firstOrNull()
            val scope = activeServiceScope
            if (host == null || session == null || scope == null) {
                onComplete(false, "Disconnected from Linux PC — reconnect and tap Send again")
                return
            }
            scope.launch(Dispatchers.IO) {
                val res = runCatching {
                    host.runtime.node.continuityCaptureService.sendCaptureResult(result, session)
                }
                if (res.isSuccess) {
                    _incomingCaptureRequest.value = null
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onComplete(true, null)
                    }
                } else {
                    val err = res.exceptionOrNull()?.message ?: "Failed to deliver capture over encrypted link"
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onComplete(false, err)
                    }
                }
            }
        }

        fun deliverCaptureResult(result: CaptureResultInfo): Boolean {
            val host = activeHost ?: return false
            val session = host.runtime.node.activeSessions().firstOrNull() ?: return false
            val ok = runCatching {
                host.runtime.node.continuityCaptureService.sendCaptureResult(result, session)
                true
            }.getOrDefault(false)
            if (ok) {
                _incomingCaptureRequest.value = null
            }
            return ok
        }

        internal fun buildSafeVfsThumbnail(file: File): ByteArray? =
            Ec0CompanionServiceHelpers.buildSafeVfsThumbnail(file)

        internal fun queryLaunchableAndroidApps(context: Context): List<AndroidAppInfo> =
            Ec0CompanionServiceHelpers.queryLaunchableAndroidApps(context)

        internal fun shutdownActiveHost() {
            synchronized(hostLock) {
                activeCallStateMonitor?.stop()
                activeCallStateMonitor = null
                activeClipboardWatcher?.stop()
                activeClipboardWatcher = null
                activeCameraStreamer?.shutdown()
                activeCameraStreamer = null
                activeHost?.stop()
                activeHost = null
                activeServiceScope?.cancel()
                activeServiceScope = null
            }
        }
    }
}
