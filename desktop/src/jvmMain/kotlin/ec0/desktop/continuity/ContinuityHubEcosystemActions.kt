/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Continuity ecosystem actions: audio routing, remote capture, Sidecar second
 * display, SMS inbox, OTP auto-type, Focus sync, browser tab handoff, Wi-Fi
 * Direct turbo, Phone Drive WebDAV mount, screenshot continuity, biometric
 * unlock, health diagnostics, support bundle export, and file sends/opens.
 */
package ec0.desktop.continuity

import ec0.core.engine.crypto.EncryptedIdentityStore
import ec0.core.engine.protocol.BrowserTabHandoffInfo
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.HandoffProtocol
import ec0.core.engine.protocol.ScreenshotContinuityProtocol
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.VfsPathGuard
import ec0.core.engine.services.BrowserTabHandoffService
import ec0.core.engine.services.DiagnosticSeverity
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.SupportBundleExporter
import ec0.core.engine.services.SystemHealthDiagnosticsRunner
import ec0.core.engine.services.SystemProcessLauncher
import ec0.core.engine.services.VfsLoopbackWebDavServer
import ec0.core.engine.services.VfsMountDataSource
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal fun ContinuityHubController.sendFilesToConnectedPeersImpl(
    files: List<File>,
    targetDeviceId: String?,
) {
    val validFiles = files.filter { it.exists() }
    if (validFiles.isEmpty()) return
    scope.launch(Dispatchers.IO) {
        var sentCount = 0
        val targets = if (!targetDeviceId.isNullOrBlank()) {
            setOf(targetDeviceId.lowercase())
        } else {
            targetPeerDeviceIds()
        }
        val rttMs = _linkRttSamplesMs.value.lastOrNull() ?: 10L
        val softAp = hotspotStatus.value.enabled
        for (peerId in targets) {
            if (node.activeSessionFor(peerId) != null) {
                runCatching {
                    if (validFiles.size == 1) {
                        node.sendFileOrDirectory(peerId, validFiles.first(), rttMs = rttMs, isSoftApLink = softAp)
                    } else {
                        node.sendFiles(peerId, validFiles, rttMs = rttMs, isSoftApLink = softAp)
                    }
                    sentCount += validFiles.size
                }
            }
        }
        if (sentCount > 0) {
            _statusBanner.value = "Sending ${validFiles.size} file(s) over encrypted ec0 link"
        } else if (node.pinnedPeers.value.isNotEmpty()) {
            validFiles.forEach { file ->
                continuityOutbox.enqueueFile(file = file, targetDeviceId = targetDeviceId)
            }
            _statusBanner.value = "Offline — queued ${validFiles.size} file(s) in outbox for auto-delivery on reconnect"
        } else {
            _statusBanner.value = "Connect a paired device first to send ${validFiles.size} file(s)"
        }
    }
}

internal fun ContinuityHubController.openLocalDownloadedFileImpl(
    rawPath: String,
    revealInFolder: Boolean,
    launcher: ExternalProcessLauncher,
): Boolean {
    if (rawPath.isBlank() || rawPath.any { it.code < 32 || it == '\u0000' }) return false
    val rootCanonical = runCatching { downloadDir.canonicalFile }.getOrNull() ?: return false
    val target = File(rawPath)
    if (!target.exists()) return false
    val targetCanonical = runCatching { target.canonicalFile }.getOrNull() ?: return false
    if (!VfsPathGuard.isInsideRoot(rootCanonical.path, targetCanonical.path)) {
        _statusBanner.value = "Blocked opening path outside Downloads folder"
        return false
    }
    val toOpen = if (revealInFolder && targetCanonical.isFile) {
        val parent = targetCanonical.parentFile ?: rootCanonical
        if (VfsPathGuard.isInsideRoot(rootCanonical.path, parent.canonicalPath)) parent else rootCanonical
    } else {
        targetCanonical
    }
    val ok = runCatching {
        launcher.runBlockingCommand(listOf("xdg-open", toOpen.path), timeoutMs = 4_000L).exitCode == 0
    }.getOrDefault(false)
    if (!ok) {
        _statusBanner.value = "Saved at ${toOpen.path}"
    }
    return ok
}

internal fun ContinuityHubController.togglePhoneAudioSinkImpl() {
    scope.launch(Dispatchers.IO) {
        val active = node.audioHandoffService.status.value.active
        val session = activeSessionOrNull()
        if (active) {
            node.audioHandoffService.stopDesktopAudioRoute(session)
            _statusBanner.value = "Stopped Phone-to-PC Audio Sink"
        } else {
            if (session == null) {
                _statusBanner.value = "Connect your paired phone to stream audio to this PC"
                return@launch
            }
            val st = node.audioHandoffService.startDesktopAudioRoute(
                mode = "media_sink",
                session = session,
            )
            _statusBanner.value = if (st.active) {
                "Phone Audio Sink active (PipeWire ${st.sampleRateHz} Hz)"
            } else {
                "Audio Sink requires PipeWire/PulseAudio (pactl)"
            }
        }
    }
}

internal fun ContinuityHubController.toggleCallAudioHandoffImpl() {
    scope.launch(Dispatchers.IO) {
        val st = node.audioHandoffService.status.value
        val session = activeSessionOrNull()
        if (st.active && st.mode == "call_duplex") {
            node.audioHandoffService.stopDesktopAudioRoute(session)
            _statusBanner.value = "Returned call audio to phone"
        } else {
            if (session == null) {
                _statusBanner.value = "Connect your paired phone to route call audio to PC"
                return@launch
            }
            val res = node.audioHandoffService.startDesktopAudioRoute(
                mode = "call_duplex",
                session = session,
            )
            _statusBanner.value = if (res.active) {
                "Full-duplex call audio routed to PC headset"
            } else {
                "Call audio routing requires PipeWire/PulseAudio"
            }
        }
    }
}

internal fun ContinuityHubController.requestPhoneCaptureImpl(mode: String, autoPaste: Boolean) {
    scope.launch(Dispatchers.IO) {
        val session = activeSessionOrNull()
        if (session == null) {
            _statusBanner.value = "Connect a paired phone to insert $mode"
            return@launch
        }
        val req = node.continuityCaptureService.requestCaptureFromPhone(
            mode = mode,
            autoPaste = autoPaste,
            session = session,
        )
        _statusBanner.value = "Requested $mode from paired phone (${req.requestId.take(6)})"
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(ec0.core.engine.services.ContinuityCaptureService.REQUEST_TTL_MS + 500L)
            node.continuityCaptureService.expirePendingIfTimedOut()
        }
    }
}

internal fun ContinuityHubController.cancelPhoneCaptureImpl() {
    node.continuityCaptureService.cancelActivePendingCapture(reason = "cancelled_by_desktop")
}

internal fun ContinuityHubController.resolveRoutedLocalIpForPeer(peerIp: String?): String {
    if (!peerIp.isNullOrBlank()) {
        runCatching {
            java.net.DatagramSocket().use { sock ->
                sock.connect(java.net.InetAddress.getByName(peerIp), 9)
                val addr = sock.localAddress?.hostAddress
                if (!addr.isNullOrBlank() && !addr.startsWith("127.") && addr != "0.0.0.0") {
                    return addr
                }
            }
        }
    }
    val all = ec0.core.engine.discovery.MulticastMdnsTransport.detectLocalIpv4Addresses()
    return all.firstOrNull { ip ->
        !ip.startsWith("127.") && !ip.startsWith("172.17.") && !ip.startsWith("172.18.") && !ip.startsWith("100.")
    } ?: all.firstOrNull { !it.startsWith("127.") } ?: "127.0.0.1"
}

internal fun ContinuityHubController.toggleSidecarDisplayImpl(width: Int, height: Int, fps: Int) {
    scope.launch(Dispatchers.IO) {
        val session = activeSessionOrNull()
        if (node.sidecarDisplayService.state.value.active) {
            node.sidecarDisplayService.stopSidecar(session)
            _statusBanner.value = "Stopped Sidecar wireless second display"
        } else {
            if (session == null) {
                _statusBanner.value = "Connect your paired Android tablet/phone first to start Sidecar"
                return@launch
            }
            val peerHost = session.peerRemoteIp
                ?: node.discoveredPeers.value
                    .firstOrNull { it.deviceId.equals(session.peerDeviceId, ignoreCase = true) }
                    ?.addresses?.firstOrNull()
            val localHost = resolveRoutedLocalIpForPeer(peerHost)
            val tokenBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val tokenHex = tokenBytes.joinToString("") { "%02x".format(it) }
            val state = node.sidecarDisplayService.startSidecar(
                cmd = SidecarStartCommand(
                    width = width,
                    height = height,
                    fps = fps,
                    streamHost = localHost,
                    streamTokenHex = tokenHex,
                ),
                session = session,
                launchEncoder = true,
            )
            _statusBanner.value = if (state.active) {
                val modeTag = when (state.virtualDisplayMode) {
                    "extended-hyprland" -> "Extended virtual display"
                    "desktop-capture" -> "Desktop display stream"
                    else -> "Second display"
                }
                "Sidecar $modeTag active (${width}x${height}@${fps}fps on $localHost:${state.streamPort})"
            } else {
                "Sidecar failed: ${state.errorDetail ?: "install ffmpeg + connect Android device"}"
            }
        }
    }
}

internal fun ContinuityHubController.requestSmsSyncImpl() {
    scope.launch(Dispatchers.IO) {
        val session = activeSessionOrNull()
        if (session == null) {
            _statusBanner.value = "Connect your paired phone to sync SMS threads"
            return@launch
        }
        node.smsInboxService.requestSync(session)
    }
}

internal fun ContinuityHubController.sendSmsMessageImpl(address: String, body: String): Boolean {
    val session = activeSessionOrNull()
    if (session == null) {
        _statusBanner.value = "Connect your paired phone before sending SMS"
        return false
    }
    val ok = runCatching {
        node.smsInboxService.sendSms(
            recipientAddress = address,
            body = body,
            session = session,
        )
        true
    }.getOrDefault(false)
    _statusBanner.value = if (ok) "Sent SMS to $address" else "Could not send SMS (check number/format)"
    return ok
}

internal fun ContinuityHubController.autoTypeLatestOtpImpl(): Boolean {
    val ok = otpAutoTypeController.consumeAndAutoType()
    _statusBanner.value = if (ok) {
        "Auto-typed 2FA OTP code (ephemeral)"
    } else {
        "No fresh 2FA OTP code waiting (expires after 60s)"
    }
    return ok
}

internal fun ContinuityHubController.setFocusModeImpl(mode: String) {
    scope.launch(Dispatchers.IO) {
        val (st, syncedCount) = node.broadcastFocusModeToAll(mode = mode, source = "manual")
        _statusBanner.value = when {
            syncedCount > 1 -> "Focus mode synced to $syncedCount devices: ${st.mode.uppercase()}"
            syncedCount == 1 -> "Focus mode synced: ${st.mode.uppercase()}"
            else -> "Focus mode set locally: ${st.mode.uppercase()}"
        }
    }
}

internal fun ContinuityHubController.publishLocalBrowserTabImpl(
    url: String,
    title: String,
    mediaPositionSec: Long,
) {
    scope.launch(Dispatchers.IO) {
        if (node.activeSessions().isEmpty()) {
            _statusBanner.value = "Connect a paired device to hand off browser tabs"
            return@launch
        }
        runCatching {
            val info = BrowserTabHandoffInfo(
                tabId = "tab-${System.currentTimeMillis()}",
                url = url,
                title = title,
                mediaPositionSec = mediaPositionSec.toInt().coerceAtLeast(0),
                timestampMs = System.currentTimeMillis(),
            )
            val sent = node.broadcastBrowserTabToAll(info)
            _statusBanner.value = if (sent > 1) {
                "Handed off browser tab to $sent devices"
            } else {
                "Handed off browser tab to paired device"
            }
        }.onFailure { e ->
            _statusBanner.value = "Rejected unsafe tab URL: ${e.message}"
        }
    }
}

internal fun ContinuityHubController.openActiveRemoteBrowserTabImpl() {
    val tab = node.browserTabHandoffService.activeRemoteTab.value ?: return
    val resumeUrl = BrowserTabHandoffService.buildResumeUrl(tab)
    scope.launch(Dispatchers.IO) {
        runCatching {
            SystemProcessLauncher.runBlockingCommand(listOf("xdg-open", resumeUrl), timeoutMs = 4_000L)
        }
        _statusBanner.value = "Resumed tab: ${tab.title.ifBlank { resumeUrl }}"
    }
}

internal fun ContinuityHubController.toggleWifiDirectTurboImpl() {
    scope.launch(Dispatchers.IO) {
        val session = activeSessionOrNull()
        node.transportFailoverCoordinator.requestWifiDirectTurbo(session)
        _statusBanner.value = if (session != null) {
            "Requested Wi-Fi Direct 5 GHz Turbo channel upgrade"
        } else {
            "Connect a paired device to enable Wi-Fi Direct Turbo"
        }
    }
}

internal fun ContinuityHubController.startWebDavPhoneMountBlockingImpl(dataSource: VfsMountDataSource): String? {
    webDavLock.lock()
    try {
        webDavMountServer?.let { existing ->
            val url = _webDavMountUrl.value
            if (!url.isNullOrBlank()) return url
            runCatching { existing.close() }
            webDavMountServer = null
        }
        val srv = VfsLoopbackWebDavServer(dataSource = dataSource)
        srv.start()
        webDavMountServer = srv
        _webDavMountUrl.value = srv.mountUrl
        val gvfsDir = runCatching { srv.mountViaGio(timeoutMs = 3_000L) }.getOrNull()
        val symlink = srv.syncPhoneDriveSymlink(targetDir = gvfsDir ?: srv.resolveGvfsMountDirectory())
        _phoneDriveSymlinkPath.value = symlink?.toString()
        _statusBanner.value = if (symlink != null) {
            "Phone Drive mounted at $symlink (${srv.mountUrl})"
        } else {
            val errDetail = srv.lastMountError?.let { " — $it" }.orEmpty()
            "Phone Drive WebDAV live at ${srv.mountUrl} (~/Ec0-Phone GVFS mount unavailable$errDetail; browse in-app below)"
        }
        return srv.mountUrl
    } catch (e: Exception) {
        _statusBanner.value = "WebDAV mount failed: ${e.message}"
        return null
    } finally {
        webDavLock.unlock()
    }
}

internal fun ContinuityHubController.openPhoneDriveInFileManagerImpl() {
    scope.launch(Dispatchers.IO) {
        val srv = webDavLock.let { lock ->
            lock.lock()
            try { webDavMountServer } finally { lock.unlock() }
        }
        if (srv == null) {
            _statusBanner.value = "Mount Phone Drive first to open it in Files / Dolphin"
            return@launch
        }
        var gvfsDir = srv.resolveGvfsMountDirectory()
        if (gvfsDir == null) {
            gvfsDir = runCatching { srv.mountViaGio(timeoutMs = 2_500L) }.getOrNull()
        }
        val commands = srv.buildOpenInFileManagerCommands().filter { argv ->
            // When GVFS is not mounted, skip passwordless dav:// URI launches (which trigger
            // a broken auth dialog in Nautilus/Thunar) while keeping authenticated dolphin webdav://.
            gvfsDir != null || argv.none { arg -> arg.startsWith("dav://") }
        }
        var launchedCmd: String? = null
        for (argv in commands) {
            val ok = runCatching {
                val proc = ProcessBuilder(argv)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                val exited = proc.waitFor(500L, TimeUnit.MILLISECONDS)
                if (exited) proc.exitValue() == 0 else proc.isAlive
            }.getOrDefault(false)
            if (ok) {
                launchedCmd = argv.firstOrNull()
                break
            }
        }
        val symlink = srv.syncPhoneDriveSymlink(targetDir = gvfsDir)
        _phoneDriveSymlinkPath.value = symlink?.toString()
        _statusBanner.value = when {
            launchedCmd != null && symlink != null ->
                "Opened Phone Drive ($symlink) in $launchedCmd"
            launchedCmd != null ->
                "Opened Phone Drive in $launchedCmd (${srv.mountUrl})"
            else -> {
                val hint = srv.lastMountError ?: "install gvfs-dav / gvfs-backends or dolphin"
                "Could not open Phone Drive in file manager ($hint) — browse files in-app below"
            }
        }
    }
}

internal fun ContinuityHubController.stopWebDavPhoneMountImpl() {
    webDavLock.lock()
    try {
        runCatching { webDavMountServer?.close() }
        webDavMountServer = null
        _webDavMountUrl.value = null
        _phoneDriveSymlinkPath.value = null
        _statusBanner.value = "Unmounted Phone Drive loopback WebDAV"
    } finally {
        webDavLock.unlock()
    }
}

internal fun ContinuityHubController.sendCurrentClipboardUrlToPhoneImpl() {
    scope.launch(Dispatchers.IO) {
        val raw = clipboardBridge.readCurrentText()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: runCatching {
                val cb = Toolkit.getDefaultToolkit().systemClipboard
                cb.getData(DataFlavor.stringFlavor) as? String
            }.getOrNull()?.trim().orEmpty()
        val safeUrl = runCatching {
            HandoffProtocol.validateSafeHandoffUrl(raw)
        }.getOrNull()
        if (safeUrl == null) {
            _statusBanner.value = "Copy an http:// or https:// link first to hand it off to your phone"
            return@launch
        }
        sendUrlHandoffToPhone(safeUrl)
    }
}

internal fun ContinuityHubController.copyScreenshotPreviewImpl() {
    val preview = _screenshotPreview.value ?: return
    scope.launch(Dispatchers.IO) {
        val ok = clipboardBridge.applyRemoteClipboardToSystem(
            ClipboardItem(mime = preview.mime, bytes = preview.previewBytes),
            allowSensitive = false,
        )
        _statusBanner.value = if (ok) {
            "Copied ${preview.fileName} to Linux clipboard"
        } else {
            "Install wl-clipboard or xclip to copy images automatically"
        }
    }
}

internal fun ContinuityHubController.saveScreenshotPreviewImpl() {
    val preview = _screenshotPreview.value ?: return
    scope.launch(Dispatchers.IO) {
        runCatching {
            val outDir = File(downloadDir, "ec0-screenshots").apply { mkdirs() }
            val safeName = ScreenshotContinuityProtocol.sanitizeFileName(preview.fileName)
            val outFile = File(outDir, safeName)
            outFile.writeBytes(preview.previewBytes)
            _screenshotPreview.value = preview.copy(savedLocalPath = outFile.absolutePath)
            _statusBanner.value = "Saved ${outFile.name} to ${outDir.absolutePath}"
        }.onFailure { err ->
            _statusBanner.value = "Could not save screenshot: ${err.message}"
        }
    }
}

internal fun ContinuityHubController.requestBiometricDesktopUnlockImpl(action: String) {
    scope.launch(Dispatchers.IO) {
        val session = activeSessionOrNull()
        if (session == null) {
            _statusBanner.value = "Connect your paired phone first to request biometric unlock"
            return@launch
        }
        node.biometricUnlockService.issueDesktopUnlockChallenge(session = session, action = action)
        _statusBanner.value = "Sent biometric unlock challenge to ${session.peerAlias} — tap fingerprint on phone"
    }
}

internal fun ContinuityHubController.runHealthDiagnosticsImpl() {
    scope.launch(Dispatchers.IO) {
        val runner = SystemHealthDiagnosticsRunner(
            keystoreBackendProvider = { _keySealerBackend.value },
            blindRelayProvider = { node.blindRelayConfig },
        )
        val results = runner.runAllChecks()
        _diagnosticChecks.value = results
        val warns = results.count { it.severity != DiagnosticSeverity.OK }
        _statusBanner.value = if (warns == 0) {
            "All ${results.size} system health checks passed"
        } else {
            "Health diagnostics: ${results.size - warns}/${results.size} ready ($warns action items)"
        }
    }
}

internal fun ContinuityHubController.exportRedactedSupportBundleImpl(): File? {
    return runCatching {
        val checks = _diagnosticChecks.value.ifEmpty {
            SystemHealthDiagnosticsRunner(
                keystoreBackendProvider = { _keySealerBackend.value },
                blindRelayProvider = { node.blindRelayConfig },
            ).runAllChecks()
        }
        val file = SupportBundleExporter.exportRedactedBundle(
            configDir = EncryptedIdentityStore.defaultConfigDir(),
            appVersion = "1.0.0",
            checks = checks,
            logs = node.diagnosticRingBuffer.snapshot(),
        )
        _statusBanner.value = "Exported PII-redacted support bundle: ${file.name}"
        file
    }.getOrNull()
}
