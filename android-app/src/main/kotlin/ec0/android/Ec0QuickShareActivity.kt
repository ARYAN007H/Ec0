/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Zero-Interruption Translucent Continuity Trampoline (`Ec0QuickShareActivity`):
 *   - Handles Android Share Sheet (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`)
 *   - Handles Android Native Text Selection Menu (`ACTION_PROCESS_TEXT` — "Send to PC")
 *   - Handles silent Quick Settings / App Shortcut / Notification Shade actions:
 *       * `ACTION_QUICK_PUSH_CLIPBOARD` (brief invisible focus read on Android 10–15)
 *       * `ACTION_QUICK_LOCK_PC`
 *       * `ACTION_QUICK_TOGGLE_FOCUS`
 *
 * Runs with `Theme.Translucent.NoTitleBar`, `excludeFromRecents="true"`, and
 * `noHistory="true"` so users NEVER get ripped out of Chrome, Gallery, or Notes
 * when sending links, text, or files to their paired Linux PC.
 */
package ec0.android

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast

sealed class QuickShareDecision {
    data class HandOffUrl(val url: String) : QuickShareDecision()
    data class PushClipboardText(val text: String) : QuickShareDecision()
    data class SendFiles(val safeUriStrings: List<String>) : QuickShareDecision()
    data object BlockedUnsafeUri : QuickShareDecision()
    data object OpenMainApp : QuickShareDecision()
    data object Ignore : QuickShareDecision()
}

/**
 * Pure decision router for [Ec0QuickShareActivity] — 100% unit-testable on JVM.
 */
object QuickShareRouter {
    fun decide(
        action: String?,
        rawUriStrings: List<String>,
        sharedText: String?,
        processText: String?,
        hasPairedPeers: Boolean,
        appPackageName: String = "ec0.android",
    ): QuickShareDecision {
        if (!hasPairedPeers) return QuickShareDecision.OpenMainApp

        if (action == Intent.ACTION_PROCESS_TEXT) {
            val selected = processText?.trim().orEmpty()
            if (selected.isEmpty()) return QuickShareDecision.Ignore
            return classifyTextPayload(selected)
        }

        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            return QuickShareDecision.Ignore
        }

        if (rawUriStrings.isNotEmpty()) {
            val safe = rawUriStrings
                .filter { ShareIntentSanitizer.isAllowedShareUri(it, appPackageName) }
                .take(ShareIntentSanitizer.MAX_SHARE_BATCH_FILES)
            return if (safe.isEmpty()) {
                QuickShareDecision.BlockedUnsafeUri
            } else {
                QuickShareDecision.SendFiles(safe)
            }
        }

        val text = sharedText?.trim().orEmpty()
        if (text.isEmpty()) return QuickShareDecision.Ignore
        return classifyTextPayload(text)
    }

    private fun classifyTextPayload(raw: String): QuickShareDecision {
        val singleToken = raw.lineSequence().firstOrNull()?.trim().orEmpty()
        if ((singleToken.startsWith("http://", ignoreCase = true) ||
                singleToken.startsWith("https://", ignoreCase = true)) &&
            !singleToken.any { it.isWhitespace() } &&
            raw.lines().size <= 2
        ) {
            return QuickShareDecision.HandOffUrl(singleToken)
        }
        return QuickShareDecision.PushClipboardText(raw)
    }
}

class Ec0QuickShareActivity : Activity() {
    private var pendingClipboardPush = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val act = intent?.action

        // Ensure companion service host is running before dispatching any silent action.
        runCatching {
            val svcIntent = Intent(applicationContext, Ec0CompanionService::class.java)
            applicationContext.startForegroundService(svcIntent)
        }

        when (act) {
            ACTION_QUICK_PUSH_CLIPBOARD -> {
                // On Android 10–15, reading system clipboard requires window focus;
                // wait for onWindowFocusChanged(true) then read, push, toast, and finish.
                pendingClipboardPush = true
                return
            }
            ACTION_QUICK_LOCK_PC -> {
                val ok = runCatching { Ec0TileState.lockWorkstation() }.getOrDefault(false)
                showSubtleToast(if (ok) "Locked paired PC" else "No paired PC connected")
                finish()
                return
            }
            ACTION_QUICK_TOGGLE_FOCUS -> {
                val nextMode = Ec0CompanionService.toggleFocusModeFromSystem()
                val label = if (nextMode == "off") "Focus mode off" else "Focus mode synced (${nextMode.uppercase()})"
                showSubtleToast(label)
                finish()
                return
            }
        }

        handleShareOrProcessText(intent)
        finish()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !pendingClipboardPush) return
        pendingClipboardPush = false
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = runCatching { cm?.primaryClip }.getOrNull()
        if (clip == null || clip.itemCount == 0) {
            showSubtleToast("Clipboard is empty")
            finish()
            return
        }
        val sensitive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null) {
            val mime = (0 until clip.description.mimeTypeCount)
                .map { clip.description.getMimeType(it) }
                .firstNotNullOfOrNull { ClipboardImagePolicy.normalizeSupportedImageMime(it) }
                ?: runCatching { contentResolver.getType(uri) }
                    .getOrNull()
                    ?.let { ClipboardImagePolicy.normalizeSupportedImageMime(it) }
            if (mime != null) {
                Ec0CompanionService.pushClipboardImageFromActivity(uri, mime, sensitive)
                showSubtleToast("Sent image clipboard to ${peerLabel()}")
                finish()
                return
            }
        }
        val text = runCatching { item.coerceToText(this)?.toString() }.getOrNull().orEmpty().trim()
        if (text.isNotEmpty()) {
            Ec0CompanionService.pushClipboardFromActivity(text, sensitive)
            showSubtleToast("Sent clipboard to ${peerLabel()}")
        } else {
            showSubtleToast("Nothing copyable on clipboard")
        }
        finish()
    }

    private fun handleShareOrProcessText(incoming: Intent?) {
        val action = incoming?.action
        val rawUris: List<Uri> = when (action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list?.filterNotNull().orEmpty()
            }
            else -> emptyList()
        }

        val processText = incoming?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        val sharedText = incoming?.getStringExtra(Intent.EXTRA_TEXT)
        val hasPeers = Ec0CompanionService.hasAnyPairedPeer(applicationContext)

        when (
            val decision = QuickShareRouter.decide(
                action = action,
                rawUriStrings = rawUris.map { it.toString() },
                sharedText = sharedText,
                processText = processText,
                hasPairedPeers = hasPeers,
                appPackageName = packageName,
            )
        ) {
            is QuickShareDecision.HandOffUrl -> {
                val ok = Ec0CompanionService.sendHandoffUrlToConnectedPc(decision.url)
                if (ok) {
                    showSubtleToast("Opened link on ${peerLabel()}")
                } else {
                    Ec0CompanionService.pushClipboardFromActivity(decision.url, isSensitive = false)
                    showSubtleToast("Queued link for ${peerLabel()}")
                }
            }
            is QuickShareDecision.PushClipboardText -> {
                Ec0CompanionService.pushClipboardFromActivity(decision.text, isSensitive = false)
                showSubtleToast("Sent to ${peerLabel()} clipboard")
            }
            is QuickShareDecision.SendFiles -> {
                val uris = decision.safeUriStrings.map(Uri::parse)
                val started = Ec0CompanionService.sendSharedUrisToConnectedPc(applicationContext, uris)
                if (started) {
                    val label = if (uris.size == 1) "1 file" else "${uris.size} files"
                    showSubtleToast("Sending $label to ${peerLabel()}…")
                } else {
                    showSubtleToast("PC offline — open ec0 when connected")
                }
            }
            QuickShareDecision.BlockedUnsafeUri -> {
                showSubtleToast("Blocked unsafe share URI")
            }
            QuickShareDecision.OpenMainApp -> {
                val launch = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(launch)
            }
            QuickShareDecision.Ignore -> Unit
        }
    }

    private fun peerLabel(): String = Ec0CompanionService.connectedDesktopAlias() ?: "paired PC"

    private fun showSubtleToast(msg: String) {
        runCatching { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
    }

    companion object {
        const val ACTION_QUICK_PUSH_CLIPBOARD = "ec0.android.action.QUICK_PUSH_CLIPBOARD"
        const val ACTION_QUICK_LOCK_PC = "ec0.android.action.QUICK_LOCK_PC"
        const val ACTION_QUICK_TOGGLE_FOCUS = "ec0.android.action.QUICK_TOGGLE_FOCUS"
        const val ACTION_OPEN_TOUCHPAD = "ec0.android.action.OPEN_TOUCHPAD"
    }
}
