/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Android Companion Foreground Service (`Ec0CompanionService`):
 *   - Runs with `foregroundServiceType="connectedDevice"` and `START_STICKY`
 *     under notification channel `"ec0"` so ColorOS (`OplusQualityProtect` /
 *     `HansManager`) keeps the companion node alive across screen-off and
 *     Activity recreation (`docs/engine/coloros-resilience.md`, `docs/guides/coloros-setup.md`).
 *   - Hosts:
 *       1. [AndroidCompanionRuntime] backed by explicit `File(context.filesDir, "ec0")` stores.
 *       2. Engine server + `_ec0._tcp.local.` mDNS responder (`node.startServer(startMdns = true)`).
 *       3. Ktor CIO LocalSend receiver ([LocalsendReceiverKtor]) so incoming file transfers
 *          survive `MainActivity` destruction.
 *       4. Continuous `WifiManager.MulticastLock` + periodic UDP discovery ticker.
 *   - Exposes [CompanionServiceHost] as a pure-Kotlin, framework-decoupled coordinator
 *     so service lifecycle wiring and `ec0pair://` / `ec0://pair` URI pairing state
 *     transitions are 100% unit-testable on the JVM without Robolectric.
 */
package ec0.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Binder
import android.view.KeyEvent
import android.os.Build
import android.os.Environment
import java.io.ByteArrayOutputStream
import java.util.logging.Logger
import android.os.IBinder
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineConnectionState
import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.android.AndroidPlatformCallbacks
import ec0.core.engine.android.PairingStepState
import ec0.core.engine.crypto.PinnedPeer
import ec0.core.engine.protocol.AndroidAppInfo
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
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.protocol.ScrcpyMirrorStartCommand
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.SmsMessageRecord
import ec0.core.engine.protocol.SmsSendCommand
import ec0.core.engine.protocol.WorkstationLockCommand
import ec0.core.engine.services.BrowserTabHandoffService
import ec0.core.kdeconnect.Sha256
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
import ec0.ui.models.UiDevice
import java.io.Closeable
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Abstraction over Android's `WifiManager.MulticastLock` so [CompanionServiceHost]
 * can be verified in pure JVM unit tests.
 */
interface MulticastLockHandle {
    val isHeld: Boolean
    fun acquire()
    fun release()
}

/**
 * Abstraction over the Ktor LocalSend receiver lifecycle for [CompanionServiceHost].
 */
interface CompanionReceiverHandle {
    val transferQueue: StateFlow<List<TransferItem>>
    fun start()
    fun stop()
}

/**
 * Honest implementation of [AndroidPlatformCallbacks]:
 *   - Clipboard apply (`onApplyRemoteClipboard`) writes to Android's [ClipboardManager]
 *     (propagating `EXTRA_IS_SENSITIVE` on Android 13+).
 *   - Notification inline reply (`onExecuteInlineReply`) & dismiss (`onDismissSystemNotification`)
 *     route through [Ec0NotificationListener].
 *   - Input injection, camera, hotspot, telephony, and media controls return honest
 *     no-op values (`false` / `null`) until their respective slices land.
 */
class AndroidHonestPlatformCallbacks(
    private val appContext: Context,
    private val clipboardEchoGuard: ClipboardEchoGuard? = null,
    /** Service-owned: lives as long as the runtime so the wake activity can stop it. */
    val ringController: FindMyRingController = FindMyRingController(appContext),
    /**
     * Shared clipboard-sync toggle — PC→phone applies honor the SAME switch the
     * SyncPanel card / HOME Auto-sync tile / QS tile flip for phone→PC pushes.
     * The QS-tile doc always claimed the apply path honors it; this parameter is
     * what actually makes that true (before, the toggle only paused pushes).
     */
    private val clipboardSyncGate: ClipboardSyncSwitch? = null,
    /**
     * Continuity Camera streamer (token-gated CamDroid-compatible server).
     * Null in tests / non-camera builds: `onCameraControlCommand` stays honest
     * (`null`) when absent.
     */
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
            // The apply fires the system clipboard listener — record the sha so
            // [AndroidClipboardWatcher] suppresses the echo instead of pushing back.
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

    override fun onCursorHandoff(command: CursorHandoffCommand): Boolean =
        Ec0UniversalControlAccessibilityService.onCursorHandoff(command)

    /**
     * Continuity Camera: delegates to [Ec0CameraStreamer] when the service owns
     * one. The Start command carries the one-shot arm token delivered over the
     * AEAD-encrypted engine session; without it the camera never arms.
     */
    override fun onCameraControlCommand(command: CamDroidControlCommand): CameraStatusInfo? =
        cameraStreamer?.handleCommand(command)

    override fun onHotspotControlCommand(command: HotspotControlCommand): HotspotStatusInfo? = null

    override fun onCallActionCommand(command: CallActionCommand): Boolean =
        callStateMonitor?.handleCallAction(command) ?: false

    /**
     * Feature A2: real media executor. Play/pause/next/previous dispatch
     * `KEYCODE_MEDIA_*` through [AudioManager.dispatchMediaKeyEvent] — they act on
     * whatever the active MediaSession is (any player, no per-app integration).
     * Volume uses the music stream. Returns a best-effort MediaSessionInfo so the
     * desktop's media tile can render the outcome; null when the player state can't
     * be observed (MediaSessionManager listing needs the listener grant we already
     * hold, but a synthesis from the command alone adds no information — null is
     * honest).
     */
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

    /**
     * Feature A2: find-my-phone executor — drives [FindMyRingController]. The
     * desktop's `find_my_ring` quick command (hub dashboard siren toggle) lands
     * here via the engine's handoff/proximity service.
     */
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
                AudioRouteStatusInfo(
                    active = false,
                    mode = "idle",
                )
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
        postProActionNotification(
            notifId = SIDECAR_NOTIF_ID,
            title = "Sidecar display connected",
            text = "Receiving ${command.width}x${command.height}@${command.fps}fps (${command.codec.uppercase()}) from paired PC",
            launchIntent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }

    override fun onSidecarStop() {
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

    override fun onCameraEffectsUpdated(command: CameraEffectsCommand) {
        val streamer = cameraStreamer ?: return
        // Apply Center Stage subtle zoom hint when active and reset to 1.0x when disabled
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

    companion object {
        private const val MAX_INLINE_CAPTURE_BYTES = 4 * 1024 * 1024
        private const val PRO_HANDOFF_CHANNEL_ID = "ec0_continuity_handoff"
        private const val SIDECAR_NOTIF_ID = 49892
        private const val BROWSER_HANDOFF_NOTIF_ID = 49893
    }

    /**
     * Scoped-storage reality: on Android 11+ (API 30+) MediaStore gives access to
     * the phone's own media without any grant; full-directory browsing (VFS roots)
     * needs MANAGE_EXTERNAL_STORAGE. Below 11 the legacy READ_EXTERNAL_STORAGE
     * grant is the gate. Kept as one predicate so the capability flag and the
     * future VFS executor agree.
     */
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

    /**
     * CAMERA gate for the presence beacon's `cam` capability — the permission
     * is declared in the manifest but only a runtime grant means CamDroid
     * can actually stream, so the desktop's camera tile stays honest.
     */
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
            // The desktop's mirror/camera tiles negotiate against THIS beacon:
            // scrcpy mirroring runs from the desktop today (serial resolution
            // ships with the hub), so the phone is honestly mirror-capable.
            add(EngineCapability.MIRROR)
            if (hasCameraPermission()) {
                add(EngineCapability.CAMERA)
                add(EngineCapability.CAPTURE)
            }
            // Deep-integration capabilities (plan §P2/P4) — declared only when the
            // phone genuinely supports them:
            add(EngineCapability.REMOTE_INPUT) // sender UI ships with the app (A1)
            add(EngineCapability.MEDIA_CONTROL) // AudioManager media-key dispatch (A2)
            add(EngineCapability.FIND_MY) // ring executor ships with the app (A2)
            add(EngineCapability.AUDIO_HANDOFF)
            add(EngineCapability.SIDECAR)
            add(EngineCapability.FOCUS)
            if (hasSmsReadPermission()) {
                add(EngineCapability.SMS)
            }
            // VFS_READ requires storage access (scoped MediaStore on 11+ or the
            // legacy grant below 11) — the desktop file browser only lights up
            // when files are actually listable.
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
}

/**
 * Helper for ColorOS / OEM background battery exemption and Auto-launch settings
 * (`docs/guides/coloros-setup.md` §1–§2).
 */
object ColorOsBatteryHelper {

    private val COLOROS_AUTO_LAUNCH_COMPONENTS = listOf(
        "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
    )

    /**
     * Returns `true` if the app is currently on Android's Doze / battery-optimization whitelist.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }.getOrDefault(false)
    }

    /**
     * Builds the direct `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` intent for [packageName].
     */
    fun buildRequestIgnoreBatteryOptimizationsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${packageName.trim()}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * Opens the system battery-optimization exemption prompt (or falls back to the
     * battery optimization list / app details screen on restricted OEM builds).
     */
    fun openBatteryExemptionSettings(context: Context): Boolean {
        val pkg = runCatching { context.packageName }.getOrNull().orEmpty().ifBlank { "ec0.android" }
        val directIntent = buildRequestIgnoreBatteryOptimizationsIntent(pkg)
        if (runCatching { context.startActivity(directIntent); true }.getOrDefault(false)) {
            return true
        }
        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(listIntent); true }.getOrDefault(false)) {
            return true
        }
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(appDetailsIntent); true }.getOrDefault(false)
    }

    /**
     * Opens ColorOS Auto-launch / Associate-start management (`OplusQualityProtect`),
     * falling back to the app's system details page on non-ColorOS devices.
     */
    fun openAutoLaunchSettings(context: Context): Boolean {
        for ((pkg, cls) in COLOROS_AUTO_LAUNCH_COMPONENTS) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
                return true
            }
        }
        val appPkg = runCatching { context.packageName }.getOrNull().orEmpty().ifBlank { "ec0.android" }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$appPkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(fallback); true }.getOrDefault(false)
    }
}

/**
 * Pure-Kotlin coordinator that owns the lifecycle of:
 *   - [AndroidCompanionRuntime] + engine server (`node.startServer(startMdns = true)`)
 *   - [CompanionReceiverHandle] (Ktor LocalSend receiver)
 *   - [MulticastLockHandle] + periodic discovery sweep
 *   - Non-blocking `ec0pair://` / `ec0://pair` URI pairing flow and `trustedPeerCount` state.
 */
class CompanionServiceHost(
    val runtime: AndroidCompanionRuntime,
    private val multicastLock: MulticastLockHandle,
    private val receiver: CompanionReceiverHandle,
    private val discoverSweep: suspend () -> List<UiDevice>,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discoveryPeriodMs: Long = 5_000L,
    private val startMdnsOnServerStart: Boolean = true,
    private val beaconPeriodMs: Long = 15_000L,
) : Closeable {

    private val started = AtomicBoolean(false)
    private var discoveryTickerJob: Job? = null
    private var manualScanJob: Job? = null
    private var pairingJob: Job? = null
    private var presenceBeaconJob: Job? = null
    private var presenceBeaconConnectedJob: Job? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _devices = MutableStateFlow<List<UiDevice>>(emptyList())
    val devices: StateFlow<List<UiDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    val receiverTransfers: StateFlow<List<TransferItem>>
        get() = receiver.transferQueue

    val pairingState: StateFlow<PairingStepState>
        get() = runtime.pairingState

    /**
     * Reactive list of pinned (trusted) engine peers sourced directly from
     * [ec0.core.engine.Ec0EngineNode.pinnedPeers] so local & wire unpairs clear UI immediately (L4).
     */
    val pinnedPeers: StateFlow<List<PinnedPeer>> = runtime.node.pinnedPeers

    /**
     * Reactive count of trusted peers (`0` on first run or after unpairing all devices).
     */
    val trustedPeerCount: StateFlow<Int> = runtime.node.pinnedPeers
        .map { it.size }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = runtime.refreshPinnedPeers().size,
        )

    /**
     * Starts the companion runtime engine server (`startMdns = true`), acquires the
     * Wi-Fi `MulticastLock`, starts the Ktor LocalSend receiver, and begins the
     * periodic discovery sweep. Idempotent if already running.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        _isRunning.value = true

        Ec0NotificationListener.attachRuntime(runtime)
        runCatching { multicastLock.acquire() }
        runCatching { runtime.start(startMdns = startMdnsOnServerStart) }
        runCatching { receiver.start() }

        if (discoveryPeriodMs > 0L) {
            discoveryTickerJob = scope.launch(ioDispatcher) {
                while (isActive) {
                    runCatching { _devices.value = discoverSweep() }
                    delay(discoveryPeriodMs)
                }
            }
        }

        // Presence-beacon leg (the phone-side mirror of the hub's beacon loop):
        // the desktop's tile registry renders from the beacons IT RECEIVES, so the
        // phone must broadcast its own — otherwise the desktop's registry renders
        // empty even with a live session. Two triggers, matching the hub:
        //   - reactive: fires the moment a session reaches CONNECTED (StateFlow
        //     replay covers sessions already live at start — no dead window), and
        //   - a [beaconPeriodMs] ticker refreshing battery/screen/caps so a
        //     reconnected session heals within one period.
        // [AndroidCompanionRuntime.onDeviceWakeOrNetworkValidated] targets every
        // peer with CONNECTED state AND a live session — no firstOrNull targeting.
        if (beaconPeriodMs > 0L) {
            presenceBeaconJob = scope.launch(ioDispatcher) {
                while (isActive) {
                    runCatching { runtime.onDeviceWakeOrNetworkValidated() }
                    delay(beaconPeriodMs)
                }
            }
            presenceBeaconConnectedJob = scope.launch(ioDispatcher) {
                runtime.node.connectionStates.collect { states ->
                    if (states.values.any { it == EngineConnectionState.CONNECTED }) {
                        runCatching { runtime.onDeviceWakeOrNetworkValidated() }
                    }
                }
            }
        }
    }

    /**
     * Triggers an immediate on-demand UDP discovery sweep on [ioDispatcher].
     */
    fun startScan() {
        if (_scanning.value) return
        if (!multicastLock.isHeld) {
            runCatching { multicastLock.acquire() }
        }
        manualScanJob = scope.launch(ioDispatcher) {
            _scanning.value = true
            try {
                _devices.value = discoverSweep()
            } catch (_: Throwable) {
                // Keep existing devices list on transient socket errors
            } finally {
                _scanning.value = false
            }
        }
    }

    /**
     * Launches the `ec0pair://...` / `ec0://pair?...` pairing pipeline asynchronously on
     * [ioDispatcher] so the endpoint walk never blocks the main UI thread.
     */
    fun pairWithUriAsync(
        rawUri: String,
        onStep: (PairingStepState) -> Unit = {},
    ): Job {
        pairingJob?.cancel()
        val job = scope.launch(ioDispatcher) {
            runtime.pairWithDesktopUriDetailed(rawUri, onStep = onStep)
        }
        pairingJob = job
        return job
    }

    /**
     * Synchronous entry point for background callers and deterministic unit tests.
     */
    fun pairWithUriBlocking(
        rawUri: String,
        onStep: (PairingStepState) -> Unit = {},
    ): PairingStepState = runtime.pairWithDesktopUriDetailed(rawUri, onStep = onStep)

    fun resetPairingState() {
        runtime.resetPairingState()
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        _isRunning.value = false
        discoveryTickerJob?.cancel()
        discoveryTickerJob = null
        manualScanJob?.cancel()
        manualScanJob = null
        pairingJob?.cancel()
        pairingJob = null
        presenceBeaconJob?.cancel()
        presenceBeaconJob = null
        presenceBeaconConnectedJob?.cancel()
        presenceBeaconConnectedJob = null

        if (Ec0NotificationListener.currentRuntime() === runtime) {
            Ec0NotificationListener.attachRuntime(null)
        }
        runCatching { receiver.stop() }
        runCatching { multicastLock.release() }
        runCatching { runtime.close() }
    }

    override fun close() {
        stop()
    }
}

/**
 * Foreground Android [Service] (`foregroundServiceType="connectedDevice"`, `START_STICKY`,
 * notification channel `"ec0"`) that keeps [CompanionServiceHost] alive across Activity
 * lifecycle transitions and ColorOS background freezes.
 */
class Ec0CompanionService : Service() {

    inner class LocalBinder : Binder() {
        val service: Ec0CompanionService get() = this@Ec0CompanionService
        val host: CompanionServiceHost? get() = activeHost
    }

    private val binder = LocalBinder()
    private val serviceUiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastNotificationPeer: String? = null
    private var connectionObserverStarted = false

    override fun onCreate() {
        super.onCreate()
        activeServiceInstance = this
        promoteToForeground()
        val host = ensureHostStarted(applicationContext, promoteHook = { runCatching { promoteToForeground() } })
        host.start()
        observeConnectionForQuietShade(host)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeServiceInstance = this
        promoteToForeground()
        val host = ensureHostStarted(applicationContext, promoteHook = { runCatching { promoteToForeground() } })
        host.start()
        observeConnectionForQuietShade(host)

        val pairUri = intent?.getStringExtra(EXTRA_PAIR_URI)?.takeIf { it.isNotBlank() }
        if (pairUri != null) {
            host.pairWithUriAsync(pairUri)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        serviceUiScope.cancel()
        shutdownActiveHost()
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
            .addAction(
                Notification.Action.Builder(null, "Send Clipboard", pushClipPi).build(),
            )
            .addAction(
                Notification.Action.Builder(null, "Lock PC", lockPcPi).build(),
            )
            .setOngoing(true)
            .build()
    }

    private fun promoteToForeground() {
        runCatching {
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
                // Android 11+ (R): background camera capture requires the
                // `camera` FGS type AND the CAMERA grant at promotion time —
                // include it only when actually granted, otherwise starting the
                // service would throw. The grant flow re-promotes via
                // [onArming] / the next onStartCommand.
                val cameraGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.CAMERA,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (cameraGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (mediaProjectionActiveFlag && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    serviceType,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "ec0"
        const val NOTIFICATION_ID = 49880
        const val EXTRA_PAIR_URI = "ec0.android.extra.PAIR_URI"
        /**
         * THIS device's LocalSend fingerprint. LocalSend peers trust THIS id — it is
         * PERSISTED in the settings DataStore (regenerated only if blank). A per-boot
         * random value made every peer's stored trust stale on the next service start,
         * silently breaking phone→PC auto-accept.
         */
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

        /** Continuity Camera streamer — torn down with the service host. */
        @Volatile
        private var activeCameraStreamer: Ec0CameraStreamer? = null

        /** Zero-ADB MediaProjection screen mirror streamer. */
        @Volatile
        private var activeScreenMirrorStreamer: Ec0ScreenMirrorStreamer? = null

        @Volatile
        private var activePromoteHook: (() -> Unit)? = null

        @Volatile
        private var activeServiceInstance: Ec0CompanionService? = null

        @Volatile
        internal var mediaProjectionActiveFlag: Boolean = false

        private val _pendingProjectionMirror = MutableStateFlow<PendingProjectionMirrorRequest?>(null)
        val pendingProjectionMirror: StateFlow<PendingProjectionMirrorRequest?> = _pendingProjectionMirror.asStateFlow()

        private const val MIRROR_PROMPT_CHANNEL_ID = "ec0_mirror_prompt"
        private const val MIRROR_PROMPT_NOTIF_ID = 4102

        private fun showMirrorApprovalNotification(ctx: Context) {
            runCatching {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    nm.getNotificationChannel(MIRROR_PROMPT_CHANNEL_ID) == null
                ) {
                    val ch = android.app.NotificationChannel(
                        MIRROR_PROMPT_CHANNEL_ID,
                        "Screen Mirror Requests",
                        android.app.NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "Prompts to approve desktop Zero-ADB screen mirroring"
                    }
                    nm.createNotificationChannel(ch)
                }
                val launchIntent = Intent(ctx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("ec0_approve_mirror", true)
                }
                val pi = android.app.PendingIntent.getActivity(
                    ctx,
                    MIRROR_PROMPT_NOTIF_ID,
                    launchIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                )
                val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    android.app.Notification.Builder(ctx, MIRROR_PROMPT_CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    android.app.Notification.Builder(ctx)
                }
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentTitle("Approve Screen Mirror")
                    .setContentText("Tap to share your phone screen with your paired desktop")
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build()
                nm.notify(MIRROR_PROMPT_NOTIF_ID, notif)
            }
        }

        private fun cancelMirrorApprovalNotification() {
            runCatching {
                val ctx = appContextHolder ?: return
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
                nm.cancel(MIRROR_PROMPT_NOTIF_ID)
            }
        }

        fun startProjectionMirrorWithGrant(resultCode: Int, resultData: Intent): Boolean {
            val req = _pendingProjectionMirror.value ?: return false
            _pendingProjectionMirror.value = null
            cancelMirrorApprovalNotification()
            mediaProjectionActiveFlag = true
            // Android 14/15 requires startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            // BEFORE calling MediaProjectionManager.getMediaProjection().
            val promote = activePromoteHook ?: activeServiceInstance?.let { svc -> { svc.promoteToForeground() } }
            if (promote != null) {
                runCatching { promote.invoke() }
            } else {
                appContextHolder?.let { ctx ->
                    runCatching {
                        ctx.startForegroundService(Intent(ctx, Ec0CompanionService::class.java))
                    }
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
            cancelMirrorApprovalNotification()
        }

        fun stopActiveScreenMirror() {
            mediaProjectionActiveFlag = false
            cancelMirrorApprovalNotification()
            runCatching { activeScreenMirrorStreamer?.stop() }
            val promote = activePromoteHook ?: activeServiceInstance?.let { svc -> { svc.promoteToForeground() } }
            runCatching { promote?.invoke() }
        }

        fun activeCameraStatusFlow(): StateFlow<ec0.core.engine.protocol.CameraStatusInfo>? =
            activeCameraStreamer?.liveStatus

        fun stopActiveCameraFromPhone() {
            runCatching { activeCameraStreamer?.stopFromPhone() }
        }

        /** Incoming call monitor — torn down with the service host. */
        @Volatile
        private var activeCallStateMonitor: Ec0CallStateMonitor? = null

        /** Shared with [FindMyRingActivity]'s stop button — set when the runtime
         *  callbacks (and their ring controller) are constructed. */
        @Volatile
        var ringControllerRef: FindMyRingController? = null

        @Volatile
        private var activeServiceScope: CoroutineScope? = null

        @Volatile
        private var pendingRequestRef: Pair<PrepareUploadRequestDtoV2, CompletableDeferred<ReceiverAcceptance>>? = null

        /** Feature #14: Sliding-window watchdog protecting Android foreground service from restart storms. */
        val crashLoopWatchdog = ec0.core.engine.services.ServiceCrashLoopWatchdog()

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

        /**
         * Starts [Ec0CompanionService] as a foreground service and returns the
         * shared [CompanionServiceHost] instance.
         */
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
            runCatching {
                val intent = Intent(appCtx, Ec0CompanionService::class.java)
                appCtx.startForegroundService(intent)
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

                val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                activeServiceScope = serviceScope
                crashLoopWatchdog.recordHealthyStart()

                val downloadDir = File(
                    appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir,
                    "ec0",
                ).also { it.mkdirs() }

                // Clipboard-sync toggle: seed the shared switch from the persisted
                // pref BEFORE the runtime exists, so neither push nor apply direction
                // ever runs against a window where the persisted "paused" is ignored.
                val clipboardSettingsStore = AndroidSettingsStore(
                    appContext.applicationContext.ec0SettingsDataStore,
                )
                val clipboardSyncSwitch = ClipboardSyncSwitch(clipboardSettingsStore.clipboardSyncEnabled())

                val clipboardEchoGuard = ClipboardEchoGuard()
                val findMyRingController = FindMyRingController(appContext)
                ringControllerRef = findMyRingController

                // Continuity Camera streamer: armed ONLY by a Start command with
                // a one-shot token delivered over the encrypted engine session.
                activePromoteHook = promoteHook
                val cameraStreamer = Ec0CameraStreamer(appContext)
                cameraStreamer.onArming = promoteHook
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

                // Wire hardened phone-side VFS responder (with bounded photo thumbnails, opt-in uploads, and non-blocking async downloads).
                // App-scoped `ec0-Transfers` root is always readable without MANAGE_EXTERNAL_STORAGE;
                // public roots (`Downloads`, `DCIM`, `Pictures`, `Documents`) unlock automatically once
                // All Files Access is granted.
                val vfsPhoneService = ec0.core.engine.services.VfsPhoneService(
                    rootsProvider = { buildAndroidVfsRoots(appContext) },
                    accessGranted = { true },
                    allowUploads = { _latestSettings.value.allowVfsUploads },
                    thumbnailProvider = { file -> buildSafeVfsThumbnail(file) },
                    asyncExecutor = { block -> serviceScope.launch(Dispatchers.IO) { runCatching(block) } },
                    deniedRootHint = {
                        if (hasExternalStorageAccess(appContext)) null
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
                            // Surface a tappable heads-up prompt when app is backgrounded so
                            // the user can approve MediaProjection immediately (V1).
                            showMirrorApprovalNotification(appContext)
                        }
                        true
                    } else if (bodyType == "mirror_projection_stop") {
                        _pendingProjectionMirror.value = null
                        cancelMirrorApprovalNotification()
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
                                        category = ec0.core.engine.protocol.VfsProtocol.CATEGORY_VFS,
                                    )
                                },
                            )
                        } else {
                            false
                        }
                    }
                }

                // Advertise launchable Android apps for Desktop Virtual Display App Streaming whenever a desktop connects.
                val appsAdvertisedPeers = HashSet<String>()
                serviceScope.launch(Dispatchers.IO) {
                    runtime.node.connectionStates.collect { states ->
                        val connectedIds = states.filterValues { it == EngineConnectionState.CONNECTED }.keys
                        appsAdvertisedPeers.retainAll(connectedIds)
                        for (peerId in connectedIds) {
                            if (appsAdvertisedPeers.add(peerId)) {
                                runCatching {
                                    val apps = queryLaunchableAndroidApps(appContext)
                                    if (apps.isNotEmpty()) {
                                        runtime.node.sendAppList(peerId, apps)
                                    }
                                }
                            }
                        }
                    }
                }

                // Wire incoming desktop → phone relayed notifications into a dedicated local channel.
                val seenDesktopNotifs = LinkedHashSet<String>()
                serviceScope.launch(Dispatchers.IO) {
                    runtime.node.notifications.collect { list ->
                        for (notif in list) {
                            val pkgLower = notif.packageName.lowercase()
                            val appLower = notif.appName.lowercase()
                            // Echo-loop guard: never re-post notifications originating from ec0 itself.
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
                                postRelayedDesktopNotification(appContext, notif)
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
                                files = request.files.values.map {
                                    IncomingFileInfo(it.fileName, it.size)
                                },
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
                        destination = Path.of(downloadDir.absolutePath),
                        acceptPolicy = AcceptPolicy.ASK,
                        fingerprint = OWN_FINGERPRINT,
                    ),
                    decide = decideCallback,
                )

                val receiverHandle = object : CompanionReceiverHandle {
                    override val transferQueue: StateFlow<List<TransferItem>>
                        get() = ktorReceiver.transferQueue

                    override fun start() {
                        ktorReceiver.start()
                    }

                    override fun stop() {
                        ktorReceiver.stop()
                    }
                }

                val multicastHandle = object : MulticastLockHandle {
                    private var lock: WifiManager.MulticastLock? = null

                    override val isHeld: Boolean
                        get() = lock?.isHeld == true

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
                            if (lock?.isHeld == true) {
                                lock?.release()
                            }
                        }
                        lock = null
                    }
                }

                val discovery = LocalsendUdpDiscovery(
                    settingsProvider = { _latestSettings.value },
                    ownFingerprint = { OWN_FINGERPRINT },
                )

                val host = CompanionServiceHost(
                    runtime = runtime,
                    multicastLock = multicastHandle,
                    receiver = receiverHandle,
                    discoverSweep = { discovery.discoverSweep() },
                    scope = serviceScope,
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
                // Wire Continuity Capture AFTER host.start() so AndroidCompanionRuntime.start()
                // does not overwrite the interactive sheet handler with the silent headless path.
                runtime.node.continuityCaptureService.onRemoteCaptureRequestHandler = { cmd, _ ->
                    _incomingCaptureRequest.value = cmd
                    if (!isAppFocusedForClipboard) {
                        runCatching {
                            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            if (nm != null) {
                                val chId = "ec0_capture_req"
                                nm.createNotificationChannel(
                                    NotificationChannel(
                                        chId,
                                        "ec0 Continuity Capture",
                                        NotificationManager.IMPORTANCE_HIGH,
                                    ).apply {
                                        description = "Prompts to take a photo, scan a document, or draw a sketch requested by your PC."
                                    },
                                )
                                val label = when (cmd.mode) {
                                    "document_scan" -> "Scan Document"
                                    "sketch" -> "Insert Sketch"
                                    else -> "Take Photo"
                                }
                                val openIntent = Intent(appContext, MainActivity::class.java).apply {
                                    addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                                    )
                                }
                                val pi = PendingIntent.getActivity(
                                    appContext,
                                    49895,
                                    openIntent,
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                )
                                val notif = Notification.Builder(appContext, chId)
                                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                                    .setContentTitle("PC requested: $label")
                                    .setContentText("Tap to open ec0 and capture right into your PC")
                                    .setContentIntent(pi)
                                    .setAutoCancel(true)
                                    .build()
                                nm.notify(49895, notif)
                            }
                        }
                    }
                }

                // A4: QS tile seams — the tiles read/write the live setting and
                // send the lock command through the active host. The clipboard
                // toggle ALSO persists (same pref the SyncPanel card and HOME
                // Auto-sync tile read) so a QS flip survives process death.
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
                Ec0TileState.focusMode = {
                    host.runtime.node.focusSyncService.focusState.value.mode
                }
                Ec0TileState.toggleFocusMode = {
                    toggleFocusModeFromSystem()
                }
                Ec0TileState.connectedPeerAlias = {
                    connectedDesktopAlias()
                }
                return host
            }
        }

        /**
         * Android 10+ clipboard contract: phone→PC pushes only while ec0's Activity is
         * resumed (clipboard read access is granted to the focused app's UID, which the
         * foreground service shares). Called from [MainActivity] lifecycle callbacks.
         */
        @Volatile
        var isAppFocusedForClipboard: Boolean = false
            private set

        fun onMainActivityFocusChanged(focused: Boolean) {
            isAppFocusedForClipboard = focused
            if (focused) activeClipboardWatcher?.onFocusGained()
        }

        /**
         * ColorOS clipboard workaround: the foreground service's clipboard READ can be
         * denied even while ec0 is focused, but the Activity's own read succeeds (the
         * focused-app UID grant covers the Activity). MainActivity reads the clip on
         * focus and hands non-blank text here; the watcher runs the exact same
         * policy/echo/dedupe tail as the listener path.
         */
        fun pushClipboardFromActivity(text: String, isSensitive: Boolean = false) {
            activeClipboardWatcher?.pushText(text, isSensitive, forceFocused = true)
            val trimmed = text.trim()
            if (trimmed.isNotEmpty()) {
                activeHost?.runtime?.node?.clipboardShelfManager?.recordItem(
                    item = ec0.core.engine.protocol.ClipboardItem.text(
                        text = trimmed,
                        isSensitive = isSensitive,
                    ),
                    sourceAlias = "This Phone",
                    isRemote = false,
                )
            }
        }

        fun pushClipboardImageFromActivity(uri: Uri, mimeHint: String? = null, isSensitive: Boolean = false) {
            activeClipboardWatcher?.pushImageUri(uri, mimeHint, isSensitive)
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
            val node = host.runtime.node
            val desktopId = host.pinnedPeers.value
                .firstOrNull { node.activeSessionFor(it.deviceId) != null }
                ?.deviceId
                ?: node.activeSessions().firstOrNull()?.peerDeviceId
                ?: return false
            val scope = activeServiceScope ?: return false
            val appCtx = context.applicationContext
            val safeUris = uris
                .filter { ShareIntentSanitizer.isAllowedShareUri(it.toString(), appCtx.packageName) }
                .take(ShareIntentSanitizer.MAX_SHARE_BATCH_FILES)
            if (safeUris.isEmpty()) return false

            scope.launch(Dispatchers.IO) {
                val resolver = appCtx.contentResolver
                val terminalStates = setOf(
                    ec0.core.engine.protocol.FileTransferState.COMPLETED,
                    ec0.core.engine.protocol.FileTransferState.CANCELLED,
                    ec0.core.engine.protocol.FileTransferState.FAILED,
                )
                for (uri in safeUris) {
                    val rawName = runCatching {
                        resolver.query(uri, null, null, null, null)?.use { c ->
                            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
                        }
                    }.getOrNull()
                    val displayName = ShareIntentSanitizer.sanitizeShareFileName(
                        rawName,
                        fallback = "shared-${System.currentTimeMillis()}",
                    )
                    val stageDir = File(appCtx.cacheDir, "ec0-quickshare-${System.nanoTime()}").apply { mkdirs() }
                    val staged = File(stageDir, displayName)
                    var transferId: String? = null
                    try {
                        val input = resolver.openInputStream(uri) ?: continue
                        input.use { src -> staged.outputStream().use { dst -> src.copyTo(dst) } }
                        if (staged.length() <= 0L) continue
                        val offer = node.sendFileOrDirectory(desktopId, staged)
                        transferId = offer.transferId
                    } catch (_: Throwable) {
                        // Best-effort per file in share batch
                    } finally {
                        val activeId = transferId
                        if (activeId == null) {
                            runCatching { stageDir.deleteRecursively() }
                        } else {
                            scope.launch(Dispatchers.IO) {
                                kotlinx.coroutines.withTimeoutOrNull(30 * 60_000L) {
                                    node.transfers.collect { map ->
                                        val snap = map[activeId]
                                        if (snap == null || snap.state in terminalStates) {
                                            throw kotlinx.coroutines.CancellationException("terminal")
                                        }
                                    }
                                }
                                runCatching { stageDir.deleteRecursively() }
                            }
                        }
                    }
                }
            }
            return true
        }

        @Volatile
        private var activeScreenshotObserver: Ec0ScreenshotObserver? = null

        private val _incomingCaptureRequest =
            MutableStateFlow<ec0.core.engine.protocol.CaptureRequestCommand?>(null)
        val incomingCaptureRequest: StateFlow<ec0.core.engine.protocol.CaptureRequestCommand?> =
            _incomingCaptureRequest.asStateFlow()

        fun dismissCaptureRequest() {
            _incomingCaptureRequest.value = null
        }

        fun deliverCaptureResult(result: ec0.core.engine.protocol.CaptureResultInfo): Boolean {
            val host = activeHost ?: return false
            val session = host.runtime.node.activeSessions().firstOrNull() ?: return false
            _incomingCaptureRequest.value = null
            return runCatching {
                host.runtime.node.continuityCaptureService.sendCaptureResult(result, session)
                true
            }.getOrDefault(false)
        }

        private const val DESKTOP_RELAY_CHANNEL_ID = "ec0_desktop_relays"
        private const val MAX_VFS_THUMB_SOURCE_BYTES = 32L * 1024L * 1024L
        private const val MAX_VFS_THUMB_DIMENSION = 8192
        private const val TARGET_VFS_THUMB_PX = 96
        private const val MAX_VFS_THUMB_OUT_BYTES = 10 * 1024

        /**
         * Pixel-bomb-safe thumbnail generator for Photo-First VFS:
         * checks extension + 32 MiB file cap, decodes bounds first (rejecting > 8192x8192),
         * subsamples down to ~96px in RGB_565, and outputs <= 10 KiB JPEG.
         */
        internal fun buildSafeVfsThumbnail(file: File): ByteArray? {
            if (!file.isFile || !file.canRead()) return null
            val ext = file.extension.lowercase()
            if (ext !in setOf("jpg", "jpeg", "png", "webp")) return null
            val len = file.length()
            if (len <= 0L || len > MAX_VFS_THUMB_SOURCE_BYTES) return null
            return runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w <= 0 || h <= 0 || w > MAX_VFS_THUMB_DIMENSION || h > MAX_VFS_THUMB_DIMENSION) {
                    return null
                }
                var sample = 1
                while ((w / sample) > TARGET_VFS_THUMB_PX * 2 && (h / sample) > TARGET_VFS_THUMB_PX * 2) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
                try {
                    val scale = TARGET_VFS_THUMB_PX.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1)
                    val outW = (bmp.width * scale).toInt().coerceIn(1, TARGET_VFS_THUMB_PX)
                    val outH = (bmp.height * scale).toInt().coerceIn(1, TARGET_VFS_THUMB_PX)
                    val scaled = if (bmp.width > TARGET_VFS_THUMB_PX || bmp.height > TARGET_VFS_THUMB_PX) {
                        Bitmap.createScaledBitmap(bmp, outW, outH, true)
                    } else {
                        bmp
                    }
                    try {
                        val out = ByteArrayOutputStream(4096)
                        scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                        val bytes = out.toByteArray()
                        if (bytes.isNotEmpty() && bytes.size <= MAX_VFS_THUMB_OUT_BYTES) bytes else null
                    } finally {
                        if (scaled !== bmp) scaled.recycle()
                    }
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
        }

        /**
         * Queries launchable Android apps (scoped via `<queries>` in AndroidManifest.xml)
         * and returns up to 80 strictly validated [AndroidAppInfo] entries sorted by label.
         */
        internal fun queryLaunchableAndroidApps(context: Context): List<AndroidAppInfo> {
            return runCatching {
                val pm = context.packageManager ?: return emptyList()
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = pm.queryIntentActivities(intent, 0)
                val ownPkg = context.packageName
                val seen = HashSet<String>()
                resolved.mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty() || pkg == ownPkg || !seen.add(pkg)) return@mapNotNull null
                    if (!ScrcpyMirrorStartCommand.isValidPackageName(pkg)) return@mapNotNull null
                    val label = runCatching { info.loadLabel(pm)?.toString()?.trim() }
                        .getOrNull()
                        ?.filter { it >= ' ' && it != '\u007f' }
                        ?.take(64)
                        .orEmpty()
                        .ifBlank { pkg.substringAfterLast('.') }
                    AndroidAppInfo(packageName = pkg, label = label)
                }.sortedBy { it.label.lowercase() }.take(80)
            }.getOrDefault(emptyList())
        }

        private fun hasExternalStorageAccess(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            }
            return runCatching {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }

        private fun buildAndroidVfsRoots(context: Context): Map<String, File> {
            val roots = LinkedHashMap<String, File>()
            if (hasExternalStorageAccess(context)) {
                val publicCandidates = listOf(
                    "Downloads" to Environment.DIRECTORY_DOWNLOADS,
                    "DCIM" to Environment.DIRECTORY_DCIM,
                    "Pictures" to Environment.DIRECTORY_PICTURES,
                    "Documents" to Environment.DIRECTORY_DOCUMENTS,
                )
                for ((name, dirType) in publicCandidates) {
                    runCatching {
                        val dir = Environment.getExternalStoragePublicDirectory(dirType)
                        if (dir != null && dir.isDirectory && dir.canRead()) {
                            roots[name] = dir
                        }
                    }
                }
            }
            // Always expose the app-owned transfers directory so Phone Storage & WebDAV
            // work immediately even before MANAGE_EXTERNAL_STORAGE is granted (and on Play builds).
            runCatching {
                val appDownloads = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                    "ec0",
                ).apply { mkdirs() }
                if (appDownloads.isDirectory) {
                    roots["ec0-Transfers"] = appDownloads
                }
            }
            return roots
        }

        private fun postRelayedDesktopNotification(
            context: Context,
            notif: ec0.core.engine.protocol.NotificationPostInfo,
        ) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.POST_NOTIFICATIONS,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!granted) return
                }
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val channel = NotificationChannel(
                    DESKTOP_RELAY_CHANNEL_ID,
                    "Desktop Notifications",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Notifications mirrored from your paired Linux workstation."
                }
                nm.createNotificationChannel(channel)
                val title = buildString {
                    if (notif.appName.isNotBlank()) {
                        append(notif.appName)
                        if (notif.title.isNotBlank()) append(" · ")
                    }
                    append(notif.title)
                }.ifBlank { "Desktop notification" }

                val built = Notification.Builder(context, DESKTOP_RELAY_CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(notif.body)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setAutoCancel(true)
                    .build()
                val androidId = (notif.notifId.hashCode() and 0x7fffffff).coerceAtLeast(10_000)
                nm.notify(androidId, built)
            }
        }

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
