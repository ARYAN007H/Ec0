/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * File transfers, Share Sheet intent handling, and Android setup checks
 * extracted from AndroidAppState so state definitions stay concise.
 */
package ec0.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import ec0.core.engine.protocol.FileTransferState
import ec0.core.localsend.LocalsendV2
import ec0.core.localsend.ProtocolType
import ec0.core.localsend.dto.FileDto
import ec0.core.localsend.dto.RegisterDtoV2
import ec0.ui.models.SetupCheckItem
import ec0.ui.models.TransferDirection
import ec0.ui.models.TransferItem
import ec0.ui.models.TransferState
import ec0.ui.models.UiDevice
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun AndroidAppState.hasStorageAccessImpl(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        return runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
    }
    return runCatching {
        androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
}

internal fun AndroidAppState.buildAndroidSetupChecksImpl(): List<SetupCheckItem> {
    val cameraOk = hasCameraPermissionImpl()
    val notifOk = isNotificationListenerAccessGranted()
    val batteryOk = isBatteryOptimizationIgnored()
    val storageOk = hasStorageAccessImpl()
    val accessibilityOk = Ec0UniversalControlAccessibilityService.isAccessibilityServiceEnabled(appContext)
    return listOf(
        SetupCheckItem(
            id = "camera",
            title = "Phone Webcam",
            subtitle = if (cameraOk) "Camera permission granted (1080p/4K ready)" else "Grant camera permission to stream as PC webcam",
            ready = cameraOk,
            actionLabel = if (cameraOk) null else "Grant",
        ),
        SetupCheckItem(
            id = "notifications",
            title = "Notification Relay",
            subtitle = if (notifOk) "Live notification sync & inline reply enabled" else "Enable Notification Access to mirror phone alerts to PC",
            ready = notifOk,
            actionLabel = if (notifOk) null else "Enable",
        ),
        SetupCheckItem(
            id = "battery",
            title = "Background Resilience",
            subtitle = if (batteryOk) "Exempt from battery optimization / Doze kills" else "Allow unrestricted background running for instant wake",
            ready = batteryOk,
            actionLabel = if (batteryOk) null else "Exempt",
        ),
        SetupCheckItem(
            id = "storage",
            title = "Phone Files (VFS)",
            subtitle = if (storageOk) "Photos & Downloads accessible from paired PC" else "Grant All Files Access so your PC can browse phone folders",
            ready = storageOk,
            actionLabel = if (storageOk) null else "Allow",
        ),
        SetupCheckItem(
            id = "accessibility",
            title = "Touch & Universal Control",
            subtitle = if (accessibilityOk) "Active for Zero-ADB Mirror touch control & PC cursor handoff" else "Enable gesture service for Zero-ADB Mirror touch control & Universal Control",
            ready = accessibilityOk,
            actionLabel = if (accessibilityOk) null else "Configure",
        ),
    )
}

internal fun AndroidAppState.openAllFilesAccessSettingsImpl() {
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${appContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        } else {
            openAppPermissionSettingsImpl()
        }
    }.onFailure { openAppPermissionSettingsImpl() }
}

internal fun AndroidAppState.handleSharedIntentImpl(intent: Intent?) {
    val action = intent?.action ?: return
    if (action == Ec0QuickShareActivity.ACTION_OPEN_TOUCHPAD) {
        showRemoteInput.value = true
        return
    }
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

    val pkg = runCatching { appContext.packageName }.getOrDefault("ec0.android")
    val desktopId = connectedDesktopDeviceId.value

    val rawUris: List<Uri> = when (action) {
        Intent.ACTION_SEND -> {
            val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            listOfNotNull(u)
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            list?.filterNotNull().orEmpty()
        }
        else -> emptyList()
    }

    if (rawUris.isNotEmpty()) {
        val safeUris = rawUris
            .filter { ShareIntentSanitizer.isAllowedShareUri(it.toString(), pkg) }
            .take(ShareIntentSanitizer.MAX_SHARE_BATCH_FILES)
        if (safeUris.isEmpty()) {
            _statusBanner.value = "Blocked unsafe share URI (only content:// streams are accepted)"
            return
        }
        if (desktopId != null && serviceHost.runtime.node.activeSessionFor(desktopId) != null) {
            sendUrisOverEncryptedEngineImpl(safeUris, desktopId)
        } else {
            _statusBanner.value = "Connect to your paired PC to send ${safeUris.size} shared file(s)"
        }
        return
    }

    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
    if (!sharedText.isNullOrBlank()) {
        if (sharedText.startsWith("http://") || sharedText.startsWith("https://")) {
            sendHandoffUrl(sharedText)
        } else {
            Ec0CompanionService.pushClipboardFromActivity(sharedText, isSensitive = false)
            _statusBanner.value = "Synced shared text to paired PC clipboard"
        }
    }
}

internal fun AndroidAppState.sendUrisOverEncryptedEngineImpl(uris: List<Uri>, deviceId: String) {
    appScope.launch(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        val node = serviceHost.runtime.node
        if (node.activeSessionFor(deviceId) == null) {
            _statusBanner.value = "Paired PC is offline — reconnect to send files"
            return@launch
        }
        val terminalStates = setOf(
            FileTransferState.COMPLETED,
            FileTransferState.CANCELLED,
            FileTransferState.FAILED,
        )
        var started = 0
        for (uri in uris.take(ShareIntentSanitizer.MAX_SHARE_BATCH_FILES)) {
            if (!ShareIntentSanitizer.isAllowedShareUri(uri.toString(), appContext.packageName)) continue
            val displayName = resolveDisplayNameImpl(uri)
            val stageDir = File(appContext.cacheDir, "ec0-stage-${System.nanoTime()}").apply { mkdirs() }
            val staged = File(stageDir, displayName)
            var transferId: String? = null
            try {
                val input = resolver.openInputStream(uri) ?: continue
                input.use { src -> staged.outputStream().use { dst -> src.copyTo(dst) } }
                if (staged.length() <= 0L) continue
                val offer = node.sendFileOrDirectory(deviceId, staged)
                transferId = offer.transferId
                started++
            } catch (e: Throwable) {
                _statusBanner.value = "Send failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                val activeId = transferId
                if (activeId == null) {
                    runCatching { stageDir.deleteRecursively() }
                } else {
                    appScope.launch(Dispatchers.IO) {
                        withTimeoutOrNull(30 * 60_000L) {
                            node.transfers.first { map ->
                                val snap = map[activeId]
                                snap == null || snap.state in terminalStates
                            }
                        }
                        runCatching { stageDir.deleteRecursively() }
                    }
                }
            }
        }
        if (started > 0) {
            _statusBanner.value = "Sending $started file(s) over encrypted ec0 link"
        }
    }
}

internal fun AndroidAppState.sendSingleUriOverLanImpl(uri: Uri, device: UiDevice) {
    appScope.launch(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        val displayName = resolveDisplayNameImpl(uri)

        val item = TransferItem(
            id = "out-${System.nanoTime()}",
            fileName = displayName,
            direction = TransferDirection.OUTGOING,
            peerAlias = device.alias,
            sizeBytes = 0,
            state = TransferState.RUNNING,
        )
        _outgoingTransfers.update { it + item }
        val staged = File(appContext.cacheDir, "ec0-out-${System.nanoTime()}-$displayName")
        try {
            val size = resolver.openInputStream(uri)!!.use { input ->
                staged.outputStream().use { output -> input.copyTo(output) }
                staged.length()
            }
            if (size == 0L) throw IllegalStateException("Empty file or unreadable URI")

            val s = settings.value
            val response = httpClient.prepareUpload(
                peer = device,
                info = RegisterDtoV2(
                    alias = s.alias,
                    version = LocalsendV2.PROTOCOL_VERSION,
                    deviceModel = s.deviceModel,
                    deviceType = s.deviceType,
                    fingerprint = AndroidAppState.OWN_FINGERPRINT,
                    port = s.port,
                    protocol = ProtocolType.HTTP,
                    download = false,
                ),
                files = mapOf(
                    item.id to FileDto(
                        id = item.id,
                        fileName = displayName,
                        size = size,
                        fileType = resolver.getType(uri) ?: "application/octet-stream",
                        sha256 = null,
                    ),
                ),
                pin = s.pin.takeIf { it.isNotEmpty() },
            )
            val token = response.files[item.id]
                ?: throw IllegalStateException("Recipient accepted no files (204)")
            staged.inputStream().use { input ->
                httpClient.uploadFile(
                    peer = device,
                    sessionId = response.sessionId,
                    fileId = item.id,
                    token = token,
                    fileName = displayName,
                    bytes = input,
                    size = size,
                    cancelSignal = { synchronized(cancelledTransfers) { item.id in cancelledTransfers } },
                ) { pct -> updateOutgoingTransferItem(item.id) { it.copy(progressPct = pct) } }
            }
            updateOutgoingTransferItem(item.id) { it.copy(progressPct = 100, state = TransferState.DONE) }
        } catch (t: Throwable) {
            updateOutgoingTransferItem(item.id) {
                if (it.state == TransferState.CANCELLED) it
                else it.copy(state = TransferState.FAILED, error = t.message ?: t.javaClass.simpleName)
            }
        } finally {
            runCatching { staged.delete() }
        }
    }
}

internal fun AndroidAppState.resolveDisplayNameImpl(uri: Uri): String {
    val raw = runCatching {
        appContext.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
        }
    }.getOrNull()
    return ShareIntentSanitizer.sanitizeShareFileName(raw, fallback = "file-${System.currentTimeMillis()}")
}

internal fun extractUrisFromRef(fileRef: Any): List<Uri> = when (fileRef) {
    is Uri -> listOf(fileRef)
    is List<*> -> fileRef.filterIsInstance<Uri>()
    else -> emptyList()
}

internal fun AndroidAppState.resolveLivePairedDeviceIdImpl(device: UiDevice): String? {
    val node = serviceHost.runtime.node
    val pinned = serviceHost.pinnedPeers.value
    val byId = pinned.firstOrNull {
        it.deviceId.equals(device.id, ignoreCase = true) && node.activeSessionFor(it.deviceId) != null
    }
    if (byId != null) return byId.deviceId

    val byIp = device.hostAddress.takeIf { it.isNotBlank() }?.let { host ->
        pinned.firstOrNull { peer ->
            val session = node.activeSessionFor(peer.deviceId)
            session != null && session.peerRemoteIp == host
        }
    }
    if (byIp != null) return byIp.deviceId

    val byAlias = pinned.firstOrNull {
        it.alias.equals(device.alias, ignoreCase = true) && node.activeSessionFor(it.deviceId) != null
    }
    return byAlias?.deviceId
}
