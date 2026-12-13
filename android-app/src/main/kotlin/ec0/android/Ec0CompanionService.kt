package ec0.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.telephony.SmsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Foreground service hosting the Rust `Ec0Runtime` (Tokio + ML-KEM-768 + AEAD + UDP beacon)
 * and translating Rust `RuntimeEvent`s into native Android OS actions.
 */
class Ec0CompanionService : Service() {
    companion object {
        const val CHANNEL_ID = "ec0_continuity_channel"
        const val NOTIF_ID = 1001
        const val ACTION_PUSH_CLIPBOARD = "ec0.action.PUSH_CLIPBOARD"
        const val ACTION_TOGGLE_FOCUS = "ec0.action.TOGGLE_FOCUS"
        const val ACTION_TOGGLE_CLIP_AUTO = "ec0.action.TOGGLE_CLIP_AUTO"
        const val ACTION_LOCK_PC = "ec0.action.LOCK_PC"

        fun ensureStarted(context: Context) {
            val intent = Intent(context, Ec0CompanionService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastAppliedClip: String? = null
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val initialNotif = buildNotification("Rust Hyper-Core Continuity active")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                initialNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIF_ID, initialNotif)
        }

        val dataDir = File(filesDir, "ec0-rust").apply { mkdirs() }
        val vfsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            .takeIf { it != null } ?: File(filesDir, "Ec0-Downloads").apply { mkdirs() }
        val alias = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "Android" }
        val seedHex = loadOrSealHardwareSeedHex(dataDir)

        scope.launch {
            Ec0NativeBridge.start(
                dataDir = dataDir.absolutePath,
                vfsRoot = vfsRoot.absolutePath,
                alias = alias,
                seedHex = seedHex,
            )
            // Poll Rust runtime events & state at low overhead (250ms)
            while (isActive) {
                val st = Ec0NativeBridge.refresh()
                val events = Ec0NativeBridge.pollEvents()
                for (ev in events) {
                    handleRustEvent(ev)
                }
                if (st.connected && st.peerAlias != null) {
                    updateNotification("Connected to ${st.peerAlias} · ${st.transportMode}")
                }
                delay(250)
            }
        }

        registerClipboardWatcher()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PUSH_CLIPBOARD -> pushCurrentClipboard()
            ACTION_TOGGLE_FOCUS -> scope.launch {
                val next = if (Ec0NativeBridge.state.value.focusMode == "off") "dnd" else "off"
                Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdSetFocus(next))
            }
            ACTION_TOGGLE_CLIP_AUTO -> scope.launch {
                val next = !Ec0NativeBridge.state.value.clipboardAuto
                Ec0NativeBridge.dispatch(
                    org.json.JSONObject().put("cmd", "set_clipboard_auto").put("enabled", next),
                )
            }
            ACTION_LOCK_PC -> scope.launch {
                Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdSimple("toggle_ring"))
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        clipboardListener?.let { l ->
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.removePrimaryClipChangedListener(l)
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun registerClipboardWatcher() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (!Ec0NativeBridge.state.value.clipboardAuto) return@OnPrimaryClipChangedListener
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: return@OnPrimaryClipChangedListener
            if (text.isEmpty() || text == lastAppliedClip) return@OnPrimaryClipChangedListener
            lastAppliedClip = text
            scope.launch {
                Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdPushClipboard(text))
            }
        }
        clipboardListener = listener
        cm.addPrimaryClipChangedListener(listener)
    }

    private fun pushCurrentClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: return
        if (text.isNotEmpty()) {
            lastAppliedClip = text
            scope.launch {
                Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdPushClipboard(text))
            }
        }
    }

    private fun handleRustEvent(ev: Ec0Event) {
        when (ev.type) {
            "set_clipboard" -> {
                val text = ev.payload.optString("text")
                if (text.isNotEmpty()) {
                    lastAppliedClip = text
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("ec0", text))
                }
            }
            "ring_phone" -> {
                val active = ev.payload.optBoolean("active")
                if (active) {
                    val i = Intent(this, FindMyRingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(i) }
                }
            }
            "sidecar_changed" -> {
                val active = ev.payload.optBoolean("active")
                if (active) {
                    val i = Intent(this, SidecarDisplayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(i) }
                }
            }
            "remote_input" -> {
                val action = ev.payload.optString("action")
                val x = ev.payload.optDouble("x", 0.5).toFloat()
                val y = ev.payload.optDouble("y", 0.5).toFloat()
                Ec0UniversalControlAccessibilityService.injectEvent(action, x, y)
            }
            "open_handoff_url" -> {
                val url = ev.payload.optString("url")
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { startActivity(i) }
                }
            }
            "send_sms" -> {
                if (BuildConfig.ENABLE_SMS_CONTINUITY) {
                    val recipient = ev.payload.optString("recipient")
                    val body = ev.payload.optString("body")
                    if (recipient.isNotBlank() && body.isNotBlank()) {
                        runCatching {
                            @Suppress("DEPRECATION")
                            SmsManager.getDefault().sendTextMessage(recipient, null, body, null, null)
                        }
                    }
                }
            }
        }
    }

    /**
     * Seals the 32-byte Ed25519 identity seed inside Android Keystore AES-256-GCM so raw seed
     * bytes never sit unencrypted on disk.
     */
    private fun loadOrSealHardwareSeedHex(dataDir: File): String? = runCatching {
        val alias = "ec0_identity_wrap_v2"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key: SecretKey = (ks.getKey(alias, null) as? SecretKey) ?: run {
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            kg.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            kg.generateKey()
        }
        val sealedFile = File(dataDir, "identity.ks.bin")
        val seed: ByteArray = if (sealedFile.exists()) {
            val raw = sealedFile.readBytes()
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        } else {
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ct = cipher.doFinal(fresh)
            sealedFile.writeBytes(cipher.iv + ct)
            fresh
        }
        seed.joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "ec0 Continuity", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ec0 Continuity")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
    }
}
