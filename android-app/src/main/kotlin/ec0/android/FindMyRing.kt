/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Feature A2: find-my-phone executor. The desktop's `find_my_ring` quick command
 * (hub dashboard siren toggle) arrives over the engine's handoff/proximity service
 * and lands in [FindMyRingController.onFindMyRing] via
 * `AndroidHonestPlatformCallbacks.onFindMyRingCommand`:
 *   1. alarm stream to max volume (DND override semantics live on the ALARM stream —
 *      DND silences notifications, not alarms, unless total-silence mode is on),
 *   2. the wake activity lights the screen over the lock screen,
 *   3. the alarm loops for the command's duration (default 15 s, wire-capped 120 s),
 *   4. STOP_RING (or the user tapping the activity's stop button) ends it,
 *      restores the previous alarm volume, and notifies the paired desktop so its
 *      "Stop ringing" UI resets immediately.
 */

package ec0.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import ec0.core.engine.protocol.FindMyRingCommand
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger

/**
 * Owns the one-shot ring session. Instantiated by the platform callbacks (service
 * context — the foreground service outlives the Activity, so the controller lives
 * there and only the WAKE screen is Activity-scoped).
 */
class FindMyRingController(
    private val appContext: Context,
    private val log: Logger = Logger.getLogger("ec0.android.findmy"),
    var onStoppedLocally: () -> Unit = {},
) {
    private val handler = Handler(Looper.getMainLooper())
    private val active = AtomicReference<RingSession?>(null)

    @Volatile
    internal var onRingEndedUiCallback: (() -> Unit)? = null

    private class RingSession(
        val player: MediaPlayer?,
        val toneGenerator: ToneGenerator?,
        val previousAlarmVolume: Int,
        val volumeChanged: Boolean,
        val stopRunnable: Runnable,
    )

    /** Entry point for [AndroidHonestPlatformCallbacks.onFindMyRingCommand]. */
    fun onFindMyRing(command: FindMyRingCommand) {
        if (command.action == FindMyRingCommand.ACTION_START_RING) {
            start(command.durationSeconds)
        } else {
            // Remote peer already knows it stopped; do not echo ACTION_STOP_RING back.
            stop(notifyPeer = false)
        }
    }

    fun start(durationSeconds: Int) {
        stop(notifyPeer = false) // re-START restarts the window cleanly without spuriously clearing remote state
        val clampedDuration = durationSeconds.coerceIn(3, 120)
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val previous = runCatching { audio.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrDefault(5)
        val max = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) }.getOrDefault(7)

        // Isolate volume boost: on Android 14/15 + OnePlus OxygenOS/ColorOS under DND,
        // setStreamVolume can throw SecurityException — NEVER let that abort ringing!
        val volumeChanged = runCatching {
            audio.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
            true
        }.onFailure {
            log.warning("alarm volume boost skipped (DND/policy): ${it.message}")
        }.getOrDefault(false)

        var startedPlayer: MediaPlayer? = null
        var startedTone: ToneGenerator? = null

        val candidateUris = listOfNotNull(
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull(),
            runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }.getOrNull(),
        )
        for (uri in candidateUris) {
            val mp = MediaPlayer()
            val ok = runCatching {
                mp.setDataSource(appContext, uri)
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                mp.isLooping = true
                mp.prepare()
                mp.start()
                true
            }.onFailure {
                runCatching { mp.release() }
                log.warning("find-my MediaPlayer candidate failed ($uri): ${it.message}")
            }.getOrDefault(false)
            if (ok) {
                startedPlayer = mp
                break
            }
        }

        if (startedPlayer == null) {
            startedTone = runCatching {
                ToneGenerator(AudioManager.STREAM_ALARM, 100).also { tg ->
                    tg.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, clampedDuration * 1_000)
                }
            }.onFailure {
                log.warning("find-my ToneGenerator fallback failed: ${it.message}")
            }.getOrNull()
        }

        val stopRunnable = Runnable { stop(notifyPeer = true) }
        val session = RingSession(
            player = startedPlayer,
            toneGenerator = startedTone,
            previousAlarmVolume = previous,
            volumeChanged = volumeChanged,
            stopRunnable = stopRunnable,
        )
        if (!active.compareAndSet(null, session)) {
            runCatching { startedPlayer?.stop(); startedPlayer?.release() }
            runCatching { startedTone?.stopTone(); startedTone?.release() }
            return
        }

        startAlarmVibration()
        postFullScreenRingNotification()

        val wake = Intent(appContext, FindMyRingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("ringing", true)
        }
        runCatching { appContext.startActivity(wake) }
            .onFailure { log.info("direct wake activity deferred to full-screen notification: ${it.message}") }

        handler.postDelayed(stopRunnable, clampedDuration * 1_000L)
        log.info("find-my ring started for ${clampedDuration}s (player=${startedPlayer != null}, tone=${startedTone != null})")
    }

    fun stop(notifyPeer: Boolean = true) {
        val session = active.getAndSet(null) ?: return
        handler.removeCallbacks(session.stopRunnable)
        runCatching {
            session.player?.stop()
            session.player?.release()
        }
        runCatching {
            session.toneGenerator?.stopTone()
            session.toneGenerator?.release()
        }
        stopAlarmVibration()
        cancelRingNotification()
        if (session.volumeChanged) {
            val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            runCatching {
                audio?.setStreamVolume(AudioManager.STREAM_ALARM, session.previousAlarmVolume, 0)
            }
        }
        log.info("find-my ring stopped (notifyPeer=$notifyPeer)")
        handler.post { runCatching { onRingEndedUiCallback?.invoke() } }
        if (notifyPeer) {
            runCatching { onStoppedLocally() }
        }
    }

    private fun startAlarmVibration() {
        runCatching {
            val pattern = longArrayOf(0L, 600L, 350L, 600L, 350L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                val vib = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib?.vibrate(VibrationEffect.createWaveform(pattern, 0))
                } else {
                    @Suppress("DEPRECATION")
                    vib?.vibrate(pattern, 0)
                }
            }
        }
    }

    private fun stopAlarmVibration() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.cancel()
            } else {
                @Suppress("DEPRECATION")
                val vib = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                vib?.cancel()
            }
        }
    }

    private fun postFullScreenRingNotification() {
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                RING_CHANNEL_ID,
                "ec0 Find My Phone Alarm",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Rings and wakes your phone when you trigger Find My Phone from your paired PC."
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
            }
            nm.createNotificationChannel(channel)

            val wakeIntent = Intent(appContext, FindMyRingActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("ringing", true)
            }
            val wakePi = PendingIntent.getActivity(
                appContext,
                RING_NOTIF_ID,
                wakeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val stopIntent = Intent(appContext, FindMyRingActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(FindMyRingActivity.EXTRA_STOP_RING, true)
            }
            val stopPi = PendingIntent.getActivity(
                appContext,
                RING_NOTIF_ID + 1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notif = Notification.Builder(appContext, RING_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("ec0 · Find My Phone")
                .setContentText("Your paired PC is ringing this phone — tap to silence.")
                .setCategory(Notification.CATEGORY_ALARM)
                .setOngoing(true)
                .setContentIntent(wakePi)
                .setFullScreenIntent(wakePi, true)
                .addAction(Notification.Action.Builder(null, "Stop Ringing", stopPi).build())
                .build()
            nm.notify(RING_NOTIF_ID, notif)
        }
    }

    private fun cancelRingNotification() {
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(RING_NOTIF_ID)
        }
    }

    val isRinging: Boolean get() = active.get() != null

    companion object {
        private const val RING_CHANNEL_ID = "ec0_find_my_alarm"
        private const val RING_NOTIF_ID = 49899
    }
}

/**
 * Wake screen for the find-my-phone siren: lights over the lock screen and shows
 * a high-contrast Monochrome Studio stop affordance. STOP_RING from the desktop
 * (or the duration elapsing) also stops the siren and auto-closes this screen.
 */
class FindMyRingActivity : Activity() {
    companion object {
        const val EXTRA_STOP_RING = "ec0.android.extra.STOP_RING"
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_STOP_RING, false) == true) {
            Ec0CompanionService.ringControllerRef?.stop(notifyPeer = true)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_STOP_RING, false) == true) {
            Ec0CompanionService.ringControllerRef?.stop(notifyPeer = true)
            finish()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        Ec0CompanionService.ringControllerRef?.onRingEndedUiCallback = {
            if (!isFinishing) finish()
        }

        val pad = (24 * resources.displayMetrics.density).toInt()
        val button = android.widget.Button(this).apply {
            text = "I'm here — stop ringing"
            textSize = 18f
            setTextColor(0xFF09090B.toInt())
            setBackgroundColor(0xFFFAFAFA.toInt())
            setPadding(pad, pad / 2, pad, pad / 2)
            setOnClickListener {
                Ec0CompanionService.ringControllerRef?.stop(notifyPeer = true)
                finish()
            }
        }
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xFF09090B.toInt())
            addView(
                android.widget.TextView(this@FindMyRingActivity).apply {
                    text = "ec0 · Find My Phone"
                    textSize = 24f
                    setTextColor(0xFFFAFAFA.toInt())
                    gravity = android.view.Gravity.CENTER
                    setPadding(pad, pad, pad, pad / 2)
                },
            )
            addView(
                android.widget.TextView(this@FindMyRingActivity).apply {
                    text = "Tap below to silence the alarm and notify your PC."
                    textSize = 14f
                    setTextColor(0xFFA1A1AA.toInt())
                    gravity = android.view.Gravity.CENTER
                    setPadding(pad, 0, pad, pad)
                },
            )
            val buttonParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            buttonParams.setMargins(pad, pad / 2, pad, pad)
            addView(button, buttonParams)
        }
        setContentView(layout)
    }

    override fun onDestroy() {
        Ec0CompanionService.ringControllerRef?.onRingEndedUiCallback = null
        super.onDestroy()
    }
}
