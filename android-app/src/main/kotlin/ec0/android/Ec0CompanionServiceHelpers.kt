/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Notification builders, pixel-bomb-safe VFS thumbnails, Android VFS roots,
 * launchable app enumeration, and quick-share file staging extracted from Ec0CompanionService.
 */
package ec0.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import ec0.core.engine.protocol.AndroidAppInfo
import ec0.core.engine.protocol.CaptureRequestCommand
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.ScrcpyMirrorStartCommand
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal object Ec0CompanionServiceHelpers {

    private const val MIRROR_PROMPT_CHANNEL_ID = "ec0_mirror_prompt"
    private const val MIRROR_PROMPT_NOTIF_ID = 4102
    private const val DESKTOP_RELAY_CHANNEL_ID = "ec0_desktop_relays"
    private const val CAPTURE_REQ_CHANNEL_ID = "ec0_capture_req"
    private const val CAPTURE_REQ_NOTIF_ID = 49895

    private const val MAX_VFS_THUMB_SOURCE_BYTES = 32L * 1024L * 1024L
    private const val MAX_VFS_THUMB_DIMENSION = 8192
    private const val TARGET_VFS_THUMB_PX = 96
    private const val MAX_VFS_THUMB_OUT_BYTES = 10 * 1024

    fun showMirrorApprovalNotification(ctx: Context) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                nm.getNotificationChannel(MIRROR_PROMPT_CHANNEL_ID) == null
            ) {
                val ch = NotificationChannel(
                    MIRROR_PROMPT_CHANNEL_ID,
                    "Screen Mirror Requests",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "Prompts to approve desktop Zero-ADB screen mirroring"
                }
                nm.createNotificationChannel(ch)
            }
            val launchIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("ec0_approve_mirror", true)
            }
            val pi = PendingIntent.getActivity(
                ctx,
                MIRROR_PROMPT_NOTIF_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(ctx, MIRROR_PROMPT_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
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

    fun cancelMirrorApprovalNotification(ctx: Context?) {
        runCatching {
            val nm = ctx?.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(MIRROR_PROMPT_NOTIF_ID)
        }
    }

    fun showCaptureRequestNotification(ctx: Context, cmd: CaptureRequestCommand) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CAPTURE_REQ_CHANNEL_ID,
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
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            }
            val pi = PendingIntent.getActivity(
                ctx,
                CAPTURE_REQ_NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = Notification.Builder(ctx, CAPTURE_REQ_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("PC requested: $label")
                .setContentText("Tap to open ec0 and capture right into your PC")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(CAPTURE_REQ_NOTIF_ID, notif)
        }
    }

    fun sendSharedUrisToConnectedPc(
        context: Context,
        uris: List<Uri>,
        host: CompanionServiceHost,
        scope: CoroutineScope,
    ): Boolean {
        val node = host.runtime.node
        val desktopId = host.pinnedPeers.value
            .firstOrNull { node.activeSessionFor(it.deviceId) != null }
            ?.deviceId
            ?: node.activeSessions().firstOrNull()?.peerDeviceId
            ?: return false
        val appCtx = context.applicationContext
        val safeUris = uris
            .filter { ShareIntentSanitizer.isAllowedShareUri(it.toString(), appCtx.packageName) }
            .take(ShareIntentSanitizer.MAX_SHARE_BATCH_FILES)
        if (safeUris.isEmpty()) return false

        scope.launch(Dispatchers.IO) {
            val resolver = appCtx.contentResolver
            val terminalStates = setOf(
                FileTransferState.COMPLETED,
                FileTransferState.CANCELLED,
                FileTransferState.FAILED,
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
                            withTimeoutOrNull(30 * 60_000L) {
                                node.transfers.collect { map ->
                                    val snap = map[activeId]
                                    if (snap == null || snap.state in terminalStates) {
                                        throw CancellationException("terminal")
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

    /**
     * Pixel-bomb-safe thumbnail generator for Photo-First VFS:
     * checks extension + 32 MiB file cap, decodes bounds first (rejecting > 8192x8192),
     * subsamples down to ~96px in RGB_565, and outputs <= 10 KiB JPEG.
     */
    fun buildSafeVfsThumbnail(file: File): ByteArray? {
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

    fun queryLaunchableAndroidApps(context: Context): List<AndroidAppInfo> {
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

    fun hasExternalStorageAccess(context: Context): Boolean {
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

    fun buildAndroidVfsRoots(context: Context): Map<String, File> {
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

    fun postRelayedDesktopNotification(
        context: Context,
        notif: NotificationPostInfo,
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
}
