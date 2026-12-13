package ec0.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Auto-starts Ec0CompanionService on boot or APK upgrade. */
class Ec0BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED ||
            intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            Ec0CompanionService.ensureStarted(context)
        }
    }
}

/** Relays incoming Android notifications & 2FA OTPs straight into the Rust engine. */
class Ec0NotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notif = sbn?.notification ?: return
        if (sbn.packageName == packageName) return
        val extras = notif.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val body = extras.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isBlank() && body.isBlank()) return
        val id = sbn.key ?: sbn.id.toString()
        val app = sbn.packageName.substringAfterLast('.')
        CoroutineScope(Dispatchers.IO).launch {
            Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdPushNotification(id, app, title, body))
        }
    }
}

/**
 * Gesture-only AccessibilityService executing Opposite-Edge Universal Control taps/swipes
 * forwarded from the Linux GPUI desktop over the encrypted Rust AEAD channel.
 */
class Ec0UniversalControlAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        private var instance: Ec0UniversalControlAccessibilityService? = null

        fun injectEvent(action: String, normX: Float, normY: Float) {
            val svc = instance ?: return
            val dm = svc.resources.displayMetrics
            val px = (normX.coerceIn(0f, 1f) * dm.widthPixels).coerceAtLeast(1f)
            val py = (normY.coerceIn(0f, 1f) * dm.heightPixels).coerceAtLeast(1f)
            val path = Path().apply {
                moveTo(px, py)
                if (action == "scroll_down") lineTo(px, (py - 240f).coerceAtLeast(1f))
                else if (action == "scroll_up") lineTo(px, (py + 240f).coerceAtMost(dm.heightPixels - 1f))
            }
            val duration = if (action.startsWith("scroll")) 140L else 40L
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
                .build()
            svc.dispatchGesture(gesture, null, null)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}

/** Zero-interruption Share Sheet, PROCESS_TEXT, and App Shortcut trampoline into the Rust engine. */
class Ec0QuickShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ec0CompanionService.ensureStarted(this)
        when (intent?.action) {
            "ec0.android.action.QUICK_PUSH_CLIPBOARD" -> {
                startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_PUSH_CLIPBOARD))
            }
            "ec0.android.action.QUICK_LOCK_PC" -> {
                startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_LOCK_PC))
            }
            "ec0.android.action.QUICK_TOGGLE_FOCUS" -> {
                startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_TOGGLE_FOCUS))
            }
            else -> {
                val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)
                    ?: intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                if (!sharedText.isNullOrBlank()) {
                    CoroutineScope(Dispatchers.IO).launch {
                        if (sharedText.trim().startsWith("http://") || sharedText.trim().startsWith("https://")) {
                            Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdSendHandoffUrl(sharedText.trim()))
                        } else {
                            Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdPushClipboard(sharedText))
                        }
                    }
                }
            }
        }
        finish()
    }
}

/** Full-screen Find My Phone alarm screen over lock screen. */
class FindMyRingActivity : Activity() {
    private var ringtone: Ringtone? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B213B"))
            setPadding(48, 48, 48, 48)
        }
        root.addView(
            TextView(this).apply {
                text = "ec0 · Find My Phone"
                textSize = 24f
                setTextColor(Color.parseColor("#EDF5FF"))
                gravity = Gravity.CENTER
            },
        )
        root.addView(
            Button(this).apply {
                text = "Stop Ring"
                setOnClickListener {
                    CoroutineScope(Dispatchers.IO).launch {
                        Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdSimple("toggle_ring"))
                    }
                    finish()
                }
            },
        )
        setContentView(root)
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, uri)?.also { it.play() }
        }
        runCatching {
            @Suppress("DEPRECATION")
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(1500, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }

    override fun onDestroy() {
        runCatching { ringtone?.stop() }
        super.onDestroy()
    }
}

/** Fullscreen landscape Extended Sidecar receiver forwarding touch coordinates to Linux desktop. */
class SidecarDisplayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B213B"))
            setPadding(36, 36, 36, 36)
        }
        root.addView(
            TextView(this).apply {
                text = "ec0 Extended Sidecar Display · Touch Active"
                textSize = 18f
                setTextColor(Color.parseColor("#34D399"))
                gravity = Gravity.CENTER
            },
        )
        root.addView(
            Button(this).apply {
                text = "Exit Sidecar"
                setOnClickListener {
                    CoroutineScope(Dispatchers.IO).launch {
                        Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdSimple("toggle_sidecar"))
                    }
                    finish()
                }
            },
        )
        root.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                val nx = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                val ny = (ev.y / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                val kind = if (ev.action == MotionEvent.ACTION_DOWN) "tap" else "move"
                CoroutineScope(Dispatchers.IO).launch {
                    Ec0NativeBridge.dispatch(Ec0NativeBridge.cmdRemoteInput(kind, nx, ny))
                }
            }
            true
        }
        setContentView(root)
    }
}

// 4 Quick Settings Tiles for zero-friction Continuity controls
class ClipboardSyncTileService : TileService() {
    override fun onStartListening() {
        qsTile?.state = if (Ec0NativeBridge.state.value.clipboardAuto) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile?.updateTile()
    }

    override fun onClick() {
        startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_TOGGLE_CLIP_AUTO))
        onStartListening()
    }
}

class FindMyPcTileService : TileService() {
    override fun onClick() {
        startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_LOCK_PC))
    }
}

class FocusSyncTileService : TileService() {
    override fun onStartListening() {
        qsTile?.state = if (Ec0NativeBridge.state.value.focusMode != "off") Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile?.updateTile()
    }

    override fun onClick() {
        startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_TOGGLE_FOCUS))
        onStartListening()
    }
}

class PushClipboardTileService : TileService() {
    override fun onClick() {
        startService(Intent(this, Ec0CompanionService::class.java).setAction(Ec0CompanionService.ACTION_PUSH_CLIPBOARD))
    }
}
