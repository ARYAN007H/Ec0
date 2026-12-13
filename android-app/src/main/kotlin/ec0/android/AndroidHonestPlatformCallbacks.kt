/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Honest Android platform callbacks wired into [AndroidCompanionRuntime]:
 * clipboard apply, notification inline replies/dismissals, accessibility input,
 * Continuity Camera, call actions, media keys, Find My, audio routing, SMS,
 * Focus sync, browser tab handoff, and live presence beacons.
 */
package ec0.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.view.KeyEvent
import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.android.AndroidPlatformCallbacks
import ec0.core.engine.protocol.AudioRouteCommand
import ec0.core.engine.protocol.AudioRouteStatusInfo
import ec0.core.engine.protocol.AudioRoutingProtocol
import ec0.core.engine.protocol.BrowserTabHandoffInfo
import ec0.core.engine.protocol.CallActionCommand
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.CameraStatusInfo
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.CaptureResultInfo
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.FindMyRingCommand
import ec0.core.engine.protocol.FocusStateInfo
import ec0.core.engine.protocol.HotspotControlCommand
import ec0.core.engine.protocol.HotspotStatusInfo
import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaSessionInfo
import ec0.core.engine.protocol.NotificationActionCommand
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.SmsMessageRecord
import ec0.core.engine.protocol.SmsSendCommand
import ec0.core.engine.services.BrowserTabHandoffService
import ec0.core.kdeconnect.Sha256
import java.io.File
import java.util.logging.Logger

class AndroidHonestPlatformCallbacks(
    private val appContext: Context,
    private val clipboardEchoGuard: ClipboardEchoGuard? = null,
    val ringController: FindMyRingController = FindMyRingController(appContext),
    private val clipboardSyncGate: ClipboardSyncSwitch? = null,
    val cameraStreamer: Ec0CameraStreamer? = null,
    val callStateMonitor: Ec0CallStateMonitor? = null,
    private val onClipboardShelfRecord: (ClipboardItem) -> Unit = {},
) : AndroidPlatformCallbacks {

    private val mediaLog = Logger.getLogger("ec0.android.media")
    private val proLog = Logger.getLogger("ec0.android.pro")

    private val audioCaptureStreamer = Ec0AudioCaptureStreamer(appContext)

    @Volatile
    private var currentAudioRoute: AudioRouteStatusInfo = AudioRouteStatusInfo(active = false, mode = "idle")

    override fun onApplyRemoteClipboard(item: ClipboardItem): Boolean {
        if (clipboardSyncGate?.enabled == false) return false
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        if (item.mime.startsWith("image/", ignoreCase = true)) {
            return runCatching {
                val ext = if (item.mime.contains("jpeg", ignoreCase = true)) "jpg" else "png"
                val dir = File(appContext.cacheDir, "shared_clipboard").apply { mkdirs() }
                val outFile = File(dir, "ec0_clip_${item.sha256Hex.take(12)}.$ext")
                outFile.writeBytes(item.bytes)
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    outFile,
                )
                val clip = ClipData.newUri(appContext.contentResolver, "ec0 image", uri)
                cm.setPrimaryClip(clip)
                clipboardEchoGuard?.lastAppliedFromDesktopSha256 = item.sha256Hex
                runCatching { onClipboardShelfRecord(item) }
                true
            }.getOrDefault(false)
        }
        if (!item.mime.startsWith("text/", ignoreCase = true)) return false
        val text = runCatching { item.asUtf8Text() }.getOrNull() ?: return false
        return runCatching {
            val clip = ClipData.newPlainText("ec0", text)
            if (item.isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            clipboardEchoGuard?.lastAppliedFromDesktopSha256 = item.sha256Hex
            runCatching { onClipboardShelfRecord(item) }
            true
        }.getOrDefault(false)
    }

    override fun onExecuteInlineReply(reply: NotificationReplyCommand): Boolean =
        Ec0NotificationListener.sendInlineReply(reply, appContext)

    override fun onNotificationActionButton(command: NotificationActionCommand): Boolean =
        Ec0NotificationListener.executeCachedAction(command, appContext)

    override fun onDismissSystemNotification(notifId: String): Boolean =
        Ec0NotificationListener.dismissSystemNotification(notifId)

    override fun onInjectKeyEvent(event: InputKeyEvent): Boolean {
        val text = event.text ?: return false
        return if (event.action == ec0.core.engine.protocol.InputProtocol.KEY_ACTION_COMMIT_TEXT) {
            Ec0UniversalControlAccessibilityService.commitText(text)
        } else {
            false
        }
    }

    override fun onInjectPointerEvent(event: InputPointerEvent): Boolean =
        Ec0UniversalControlAccessibilityService.onRemotePointerEvent(event)

    override fun onPhoneTouch(command: PhoneTouchCommand): Boolean =
        Ec0UniversalControlAccessibilityService.onPhoneTouchCommand(command)

    override fun onCursorHandoff(command: CursorHandoffCommand): Boolean {
        val handled = Ec0UniversalControlAccessibilityService.onCursorHandoff(command)
        if (!handled &&
            command.action == CursorHandoffCommand.ACTION_ENTER &&
            !Ec0UniversalControlAccessibilityService.isConnected()
        ) {
            val accessibilityIntent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            postProActionNotification(
                notifId = UNIVERSAL_CONTROL_ACCESSIBILITY_NOTIF_ID,
                title = "Enable ec0 Accessibility for Universal Control",
                text = "Your PC cursor crossed onto this phone. Tap to enable ec0 under Installed Apps in Accessibility settings.",
                launchIntent = accessibilityIntent,
            )
        }
        return handled
    }

    override fun onCameraControlCommand(command: CamDroidControlCommand): CameraStatusInfo? =
        cameraStreamer?.handleCommand(command)

    override fun onHotspotControlCommand(command: HotspotControlCommand): HotspotStatusInfo? = null

    override fun onCallActionCommand(command: CallActionCommand): Boolean =
        callStateMonitor?.handleCallAction(command) ?: false

    override fun onMediaControlCommand(command: MediaControlCommand): MediaSessionInfo? {
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio == null) {
            mediaLog.warning("media control: no AudioManager")
            return null
        }
        runCatching {
            when (command.action) {
                MediaControlCommand.ACTION_PLAY -> dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY)
                MediaControlCommand.ACTION_PAUSE -> dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PAUSE)
                MediaControlCommand.ACTION_PLAY_PAUSE -> dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                MediaControlCommand.ACTION_NEXT -> dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
                MediaControlCommand.ACTION_PREVIOUS -> dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                MediaControlCommand.ACTION_SET_VOLUME -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val target = ((command.volumePct ?: 100) * max) / 100
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, target.coerceIn(0, max), 0)
                }
                else -> mediaLog.warning("media control: unhandled action ${command.action}")
            }
        }.onFailure { mediaLog.warning("media control failed: $it") }
        return null
    }

    private fun dispatchMediaKey(audio: AudioManager, keyCode: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    override fun onFindMyRingCommand(command: FindMyRingCommand) {
        ringController.onFindMyRing(command)
    }

    override fun onAudioRouteCommand(command: AudioRouteCommand): AudioRouteStatusInfo {
        val next = when (command.action) {
            AudioRoutingProtocol.ACTION_START_CALL_AUDIO -> {
                val started = if (!command.streamHost.isNullOrBlank() && command.streamPort > 0 && !command.streamTokenHex.isNullOrBlank()) {
                    audioCaptureStreamer.start(
                        host = command.streamHost!!,
                        port = command.streamPort,
                        tokenHex = command.streamTokenHex!!,
                        sampleRateHz = command.sampleRateHz,
                        channels = command.channels,
                    )
                } else {
                    true
                }
                AudioRouteStatusInfo(
                    active = started,
                    mode = if (started) "call_duplex" else "idle",
                    codec = command.codec,
                    sampleRateHz = command.sampleRateHz,
                    channels = command.channels,
                )
            }
            AudioRoutingProtocol.ACTION_START_MEDIA_SINK -> {
                val started = if (!command.streamHost.isNullOrBlank() && command.streamPort > 0 && !command.streamTokenHex.isNullOrBlank()) {
                    audioCaptureStreamer.start(
                        host = command.streamHost!!,
                        port = command.streamPort,
                        tokenHex = command.streamTokenHex!!,
                        sampleRateHz = command.sampleRateHz,
                        channels = command.channels,
                    )
                } else {
                    true
                }
                AudioRouteStatusInfo(
                    active = started,
                    mode = if (started) "media_sink" else "idle",
                    codec = command.codec,
                    sampleRateHz = command.sampleRateHz,
                    channels = command.channels,
                )
            }
            AudioRoutingProtocol.ACTION_STOP_CALL_AUDIO,
            AudioRoutingProtocol.ACTION_STOP_MEDIA_SINK -> {
                audioCaptureStreamer.stop()
                AudioRouteStatusInfo(active = false, mode = "idle")
            }
            else -> currentAudioRoute
        }
        currentAudioRoute = next
        return next
    }

    override fun onCaptureRequest(command: CaptureRequestCommand): CaptureResultInfo? {
        if (!hasCameraPermission()) {
            proLog.warning("capture request ${command.requestId} ignored: CAMERA permission not granted")
            return null
        }
        val jpeg = cameraStreamer?.captureSingleJpegSnapshot(timeoutMs = 4_000L) ?: return null
        if (jpeg.isEmpty() || jpeg.size > MAX_INLINE_CAPTURE_BYTES) {
            proLog.warning("capture snapshot size out of bounds (${jpeg.size} bytes)")
            return null
        }
        val shaHex = Sha256.digest(jpeg).toHex()
        return CaptureResultInfo(
            requestId = command.requestId,
            mode = command.mode,
            mime = "image/jpeg",
            sizeBytes = jpeg.size.toLong(),
            sha256Hex = shaHex,
            inlineBase64Url = jpeg.toBase64UrlUnpadded(),
        )
    }

    override fun onSidecarStart(command: SidecarStartCommand) {
        Ec0CompanionService.onSidecarStartedFromDesktop(command)
        val displayIntent = Intent(appContext, SidecarDisplayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(displayIntent) }
        postProActionNotification(
            notifId = SIDECAR_NOTIF_ID,
            title = "Sidecar display active — tap to open",
            text = "Streaming ${command.width}x${command.height}@${command.fps}fps (${command.codec.uppercase()}) from paired PC",
            launchIntent = displayIntent,
        )
    }

    override fun onSidecarStop() {
        Ec0CompanionService.onSidecarStoppedFromDesktop()
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(SIDECAR_NOTIF_ID)
        }
    }

    private fun hasSmsReadPermission(): Boolean {
        if (!BuildConfig.ENABLE_SMS_CONTINUITY) return false
        return runCatching {
            androidx.core.content.ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.READ_SMS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private fun hasSmsSendPermission(): Boolean {
        if (!BuildConfig.ENABLE_SMS_CONTINUITY) return false
        return runCatching {
            androidx.core.content.ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.SEND_SMS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    override fun onSmsSyncRequested(): List<SmsMessageRecord> {
        if (!hasSmsReadPermission()) return emptyList()
        return runCatching {
            val resolver = appContext.contentResolver ?: return emptyList()
            val projection = arrayOf(
                android.provider.Telephony.Sms._ID,
                android.provider.Telephony.Sms.THREAD_ID,
                android.provider.Telephony.Sms.ADDRESS,
                android.provider.Telephony.Sms.BODY,
                android.provider.Telephony.Sms.DATE,
                android.provider.Telephony.Sms.TYPE,
                android.provider.Telephony.Sms.READ,
            )
            val records = mutableListOf<SmsMessageRecord>()
            resolver.query(
                android.provider.Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${android.provider.Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(android.provider.Telephony.Sms._ID)
                val threadIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.THREAD_ID)
                val addrIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.DATE)
                val typeIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.TYPE)
                val readIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.READ)
                while (cursor.moveToNext() && records.size < 120) {
                    val msgId = if (idIdx >= 0) cursor.getString(idIdx).orEmpty() else ""
                    val threadId = if (threadIdx >= 0) cursor.getString(threadIdx).orEmpty() else ""
                    val address = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty().trim() else ""
                    val body = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty().take(2_000) else ""
                    val dateMs = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else android.provider.Telephony.Sms.MESSAGE_TYPE_INBOX
                    val read = if (readIdx >= 0) cursor.getInt(readIdx) != 0 else true
                    if (msgId.isNotBlank() && threadId.isNotBlank() && address.isNotBlank()) {
                        records.add(
                            SmsMessageRecord(
                                messageId = msgId,
                                threadId = threadId,
                                address = address,
                                contactName = address,
                                body = body,
                                timestampMs = dateMs,
                                incoming = type == android.provider.Telephony.Sms.MESSAGE_TYPE_INBOX,
                                read = read,
                            ),
                        )
                    }
                }
            }
            records
        }.getOrDefault(emptyList())
    }

    override fun onSmsSendRequested(command: SmsSendCommand): Boolean {
        if (!hasSmsSendPermission()) return false
        return runCatching {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appContext.getSystemService(android.telephony.SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                android.telephony.SmsManager.getDefault()
            } ?: return false
            val parts = smsManager.divideMessage(command.body)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(command.recipientAddress, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(command.recipientAddress, null, command.body, null, null)
            }
            true
        }.getOrDefault(false)
    }

    override fun onFocusStateChanged(state: FocusStateInfo) {
        runCatching { AndroidFocusPolicyApplier.applyFocusMode(appContext, state.mode) }
    }

    override fun onBrowserTabReceived(info: BrowserTabHandoffInfo) {
        val resumeUrl = runCatching { BrowserTabHandoffService.buildResumeUrl(info) }.getOrNull() ?: return
        val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(resumeUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val label = info.title.ifBlank { resumeUrl }
        val subtitle = if (info.mediaPositionSec > 0) {
            "Tap to resume at ${info.mediaPositionSec}s on this device"
        } else {
            "Tap to continue browsing on this device"
        }
        postProActionNotification(
            notifId = BROWSER_HANDOFF_NOTIF_ID,
            title = "Continue from PC: $label",
            text = subtitle,
            launchIntent = openIntent,
        )
    }

    override fun onHandoffOpenUrl(url: String, title: String) {
        val safeUrl = runCatching { ec0.core.engine.protocol.HandoffProtocol.validateSafeHandoffUrl(url) }.getOrNull()
            ?: return
        val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        postProActionNotification(
            notifId = BROWSER_HANDOFF_NOTIF_ID + 1,
            title = title.ifBlank { "Link from PC" },
            text = "Tap to open $safeUrl",
            launchIntent = openIntent,
        )
    }

    override fun onCameraEffectsUpdated(command: CameraEffectsCommand) {
        val streamer = cameraStreamer ?: return
        if (streamer.isStreaming) {
            val zoomX100 = when {
                command.deskView -> 100L
                command.centerStage -> 118L
                else -> 100L
            }
            runCatching { streamer.handleCommand(CamDroidControlCommand.SetZoom(zoomX100)) }
        }
    }

    private fun postProActionNotification(
        notifId: Int,
        title: String,
        text: String,
        launchIntent: Intent,
    ) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                    appContext,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                PRO_HANDOFF_CHANNEL_ID,
                "Continuity Handoff",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Browser tab handoff and Sidecar display notifications from paired PC."
            }
            nm.createNotificationChannel(channel)
            val pi = PendingIntent.getActivity(
                appContext,
                notifId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val built = Notification.Builder(appContext, PRO_HANDOFF_CHANNEL_ID)
                .setContentTitle(title.take(120))
                .setContentText(text.take(240))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(notifId, built)
        }
    }

    private fun hasVfsReadAccess(): Boolean {
        if (!BuildConfig.ENABLE_ALL_FILES_STORAGE) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
        }
        return runCatching {
            androidx.core.content.ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private fun hasCameraPermission(): Boolean = runCatching {
        androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.CAMERA,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun queryPhonePresence(): PresenceBeaconInfo {
        val batteryPct = runCatching {
            val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.coerceIn(0, 100)
        }.getOrNull() ?: 100

        val isCharging = runCatching {
            val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.isCharging
        }.getOrNull() ?: false

        val screenOn = runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive
        }.getOrNull() ?: true

        val liveCapabilities = buildSet {
            add(EngineCapability.CLIPBOARD)
            add(EngineCapability.FILE)
            add(EngineCapability.BATTERY)
            if (NotificationAccessHelper.isNotificationListenerEnabled(appContext)) {
                add(EngineCapability.NOTIFICATION)
            }
            add(EngineCapability.MIRROR)
            if (hasCameraPermission()) {
                add(EngineCapability.CAMERA)
                add(EngineCapability.CAPTURE)
            }
            add(EngineCapability.REMOTE_INPUT)
            add(EngineCapability.MEDIA_CONTROL)
            add(EngineCapability.FIND_MY)
            add(EngineCapability.AUDIO_HANDOFF)
            add(EngineCapability.SIDECAR)
            add(EngineCapability.FOCUS)
            if (hasSmsReadPermission()) {
                add(EngineCapability.SMS)
            }
            if (hasVfsReadAccess()) {
                add(EngineCapability.VFS_READ)
            }
        }

        val (storageFreeMb, storageTotalMb) = runCatching {
            val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            val freeMb = (stat.availableBytes / (1024L * 1024L)).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val totalMb = (stat.totalBytes / (1024L * 1024L)).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            freeMb to totalMb
        }.getOrDefault(0 to 0)

        val batteryTempDeciC = runCatching {
            val intent = appContext.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.coerceAtLeast(0) ?: 0
        }.getOrDefault(0)

        val wifiSignalPct = runCatching {
            val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val rssi = wm?.connectionInfo?.rssi ?: -127
            if (rssi <= -120 || rssi >= 0) {
                -1
            } else {
                (((rssi + 95) * 100) / 50).coerceIn(0, 100)
            }
        }.getOrDefault(-1)

        return PresenceBeaconInfo(
            batteryPct = batteryPct,
            isCharging = isCharging,
            screenOn = screenOn,
            capabilities = liveCapabilities,
            storageFreeMb = storageFreeMb,
            storageTotalMb = storageTotalMb,
            batteryTempDeciC = batteryTempDeciC,
            wifiSignalPct = wifiSignalPct,
        )
    }

    companion object {
        private const val MAX_INLINE_CAPTURE_BYTES = 4 * 1024 * 1024
        private const val PRO_HANDOFF_CHANNEL_ID = "ec0_continuity_handoff"
        private const val SIDECAR_NOTIF_ID = 49892
        private const val BROWSER_HANDOFF_NOTIF_ID = 49893
        private const val UNIVERSAL_CONTROL_ACCESSIBILITY_NOTIF_ID = 49894
    }
}
