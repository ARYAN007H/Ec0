/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Background supervision loops (pairing QR rotation, mDNS/backoff reconnect,
 * presence & battery alerts, MPRIS media sync, desktop notification relay,
 * clipboard watcher, call ducking, meeting auto-focus) and local daemon IPC.
 */
package ec0.desktop.continuity

import ec0.core.engine.EngineConnectionState
import ec0.core.engine.EngineEncoding.decodeBase64Url
import ec0.core.engine.protocol.BatteryAlertKind
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.protocol.ClipboardItem
import ec0.core.engine.protocol.ContinuityCaptureProtocol
import ec0.core.engine.protocol.FocusSyncProtocol
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaSessionInfo
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.OtpCodeExtractor
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.services.DesktopNotificationMonitor
import ec0.core.engine.services.SystemProcessLauncher
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ContinuityHubController.startPairingQrRefreshLoopImpl() {
    pairingQrRefreshJob?.cancel()
    pairingQrPeerObserverJob?.cancel()
    pairingQrRefreshJob = scope.launch {
        while (isActive) {
            delay(90_000L)
            runCatching { refreshPairingQr() }
        }
    }
    // Immediately rotate a fresh single-use pairing QR nonce whenever a phone pairs
    // or unpairs so a second phone can scan right away without waiting 90s.
    pairingQrPeerObserverJob = scope.launch {
        var lastPeerIds = node.pinnedPeers.value.map { it.deviceId.lowercase() }.toSet()
        node.pinnedPeers.collect { peers ->
            val nextIds = peers.map { it.deviceId.lowercase() }.toSet()
            if (nextIds != lastPeerIds) {
                lastPeerIds = nextIds
                runCatching { refreshPairingQr() }
            }
            val currentSel = _selectedPeerDeviceId.value
            if (currentSel != null && currentSel !in nextIds) {
                _selectedPeerDeviceId.value = peers.firstOrNull()?.deviceId?.lowercase()
            }
        }
    }
}

internal fun ContinuityHubController.startReconnectSupervisorImpl() {
    reconnectJob?.cancel()
    val pinnedIds = { pinStore.all().map { it.deviceId }.toSet() }
    val inFlight = ConcurrentHashMap.newKeySet<String>()
    val nextRetryAtMs = ConcurrentHashMap<String, Long>()
    val backoffMsByPeer = ConcurrentHashMap<String, Long>()

    fun launchPeerReconnect(deviceId: String, forceImmediate: Boolean) {
        val key = deviceId.lowercase()
        if (node.activeSessionFor(deviceId) != null) {
            backoffMsByPeer.remove(key)
            nextRetryAtMs.remove(key)
            return
        }
        val now = System.currentTimeMillis()
        if (!forceImmediate) {
            val allowedAt = nextRetryAtMs[key] ?: 0L
            if (now < allowedAt) return
        }
        if (!inFlight.add(key)) return
        scope.launch(Dispatchers.IO) {
            try {
                node.reconnectToPeer(deviceId)
                backoffMsByPeer.remove(key)
                nextRetryAtMs.remove(key)
                supervisorLog.info("Reconnected to trusted peer $deviceId")
            } catch (e: Exception) {
                val prev = backoffMsByPeer[key] ?: 0L
                val next = if (prev <= 0L) 1_500L else (prev * 2L).coerceAtMost(12_000L)
                backoffMsByPeer[key] = next
                nextRetryAtMs[key] = System.currentTimeMillis() + next
                supervisorLog.warning("Reconnect to $deviceId failed (retry in ${next}ms): ${e.message}")
            } finally {
                inFlight.remove(key)
            }
        }
    }

    node.mdnsDiscovery.addPeerListener { peer ->
        if (peer.deviceId in pinnedIds() && node.activeSessionFor(peer.deviceId) == null) {
            backoffMsByPeer.remove(peer.deviceId.lowercase())
            nextRetryAtMs.remove(peer.deviceId.lowercase())
            launchPeerReconnect(peer.deviceId, forceImmediate = true)
        }
    }
    reconnectJob = scope.launch(Dispatchers.IO) {
        while (isActive) {
            pinnedIds().forEach { deviceId ->
                launchPeerReconnect(deviceId, forceImmediate = false)
            }
            delay(1_500L)
        }
    }
}

internal fun ContinuityHubController.startPresenceBeaconLoopImpl() {
    presenceBeaconJob?.cancel()
    presenceAuthJob?.cancel()
    presenceBeaconJob = scope.launch(Dispatchers.IO) {
        while (isActive) {
            broadcastPresenceBeaconsImpl()
            val activePeerId = targetPeerDeviceIds().firstOrNull()
            val activeSession = activePeerId?.let { node.activeSessionFor(it) }
            val measuredRtt = activeSession?.lastMeasuredRttMs
            if (measuredRtt != null) {
                val clamped = measuredRtt.coerceIn(1L, 999L)
                _linkRttSamplesMs.value = (_linkRttSamplesMs.value + clamped).takeLast(16)
                linkQualityEngine.recordRtt(clamped.toInt())
            }
            _linkQuality.value = linkQualityEngine.evaluate(
                connected = activeSession != null || usbTunnelStatus.value != null,
                usbTunnelActive = usbTunnelStatus.value != null,
            )
            delay(15_000L)
        }
    }
    presenceAuthJob = scope.launch(Dispatchers.IO) {
        node.connectionStates.collect { states ->
            var anyConnected = false
            for ((deviceId, state) in states) {
                if (state == EngineConnectionState.CONNECTED) {
                    anyConnected = true
                    broadcastPresenceBeaconToImpl(deviceId)
                    drainContinuityOutboxImpl(deviceId)
                }
            }
            _linkQuality.value = linkQualityEngine.evaluate(
                connected = anyConnected || usbTunnelStatus.value != null,
                usbTunnelActive = usbTunnelStatus.value != null,
            )
        }
    }
    batteryAlertJob?.cancel()
    batteryAlertJob = scope.launch(Dispatchers.IO) {
        node.peerPresence.collect { presenceMap ->
            val pinnedAliases = node.pinnedPeers.value.associate { it.deviceId.lowercase() to it.alias }
            for ((peerId, beacon) in presenceMap) {
                val alias = pinnedAliases[peerId.lowercase()] ?: "Paired Phone"
                val alert = batteryAlertTracker.onBeacon(
                    peerId = peerId,
                    peerAlias = alias,
                    batteryPct = beacon.batteryPct,
                    isCharging = beacon.isCharging,
                ) ?: continue
                val title = when (alert.kind) {
                    BatteryAlertKind.LOW_BATTERY -> "${alert.peerAlias} battery low (${alert.batteryPct}%)"
                    BatteryAlertKind.FULLY_CHARGED -> "${alert.peerAlias} fully charged (100%)"
                }
                val body = when (alert.kind) {
                    BatteryAlertKind.LOW_BATTERY -> "Plug in your phone soon to keep Continuity active."
                    BatteryAlertKind.FULLY_CHARGED -> "Safe to unplug your phone."
                }
                _statusBanner.value = title
                runCatching {
                    notificationBridge.showDesktopNotification(
                        NotificationPostInfo(
                            notifId = "ec0-battery-${alert.kind.name.lowercase()}-${alert.peerId}",
                            packageName = "ec0.system.battery",
                            appName = "ec0 Continuity",
                            title = title,
                            body = body,
                            timestampMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }
    }
}

internal fun ContinuityHubController.drainContinuityOutboxImpl(deviceId: String) {
    val session = node.activeSessionFor(deviceId) ?: return
    val rttMs = _linkRttSamplesMs.value.lastOrNull() ?: 10L
    val softAp = hotspotStatus.value.enabled
    val delivered = continuityOutbox.drain(
        onFile = { file, targetId ->
            if (targetId != null && targetId != deviceId.lowercase()) {
                false
            } else {
                runCatching {
                    node.sendFileOrDirectory(deviceId, file, rttMs = rttMs, isSoftApLink = softAp)
                    true
                }.getOrDefault(false)
            }
        },
        onUrl = { url, title ->
            runCatching {
                node.handoffAndProximityService.sendHandoffOpen(url = url, title = title, session = session)
                true
            }.getOrDefault(false)
        },
        onClipboard = { item ->
            runCatching {
                node.sendOrQueueClipboard(deviceId, item)
                true
            }.getOrDefault(false)
        },
    )
    if (delivered > 0) {
        _statusBanner.value = "Delivered $delivered offline-queued item(s) on reconnect"
    }
}

internal fun ContinuityHubController.broadcastPresenceBeaconsImpl() {
    val peerIds = node.pinnedPeers.value.map { it.deviceId } + node.connectionStates.value.keys
    for (deviceId in peerIds.toSet()) {
        broadcastPresenceBeaconToImpl(deviceId)
    }
}

internal fun ContinuityHubController.broadcastPresenceBeaconToImpl(deviceId: String) {
    val session = node.activeSessionFor(deviceId) ?: return
    val battery = ec0.core.engine.linux.LinuxEnvironmentProbe.readLinuxBatteryState()
    val caps = _linuxCapabilities.value
    val inputReady = caps.uinputWritable ||
        (caps.hasYdotool && ec0.core.engine.linux.LinuxEnvironmentProbe.isYdotoolDaemonReady()) ||
        (caps.displayServer == ec0.core.engine.linux.LinuxDisplayServer.X11 && caps.hasXdotool)
    val beacon = PresenceBeaconInfo(
        batteryPct = battery?.first ?: -1,
        isCharging = battery?.second ?: false,
        screenOn = true,
        capabilities = desktopBeaconCapabilities(
            mediaControlSupported = hasMprisMediaSupportImpl(),
            inputInjectionReady = inputReady,
        ),
    )
    runCatching { node.presenceService.broadcastBeacon(beacon, session) }
}

internal fun ContinuityHubController.hasMprisMediaSupportImpl(): Boolean = runCatching {
    val player = mprisMediaSource.firstPlayerOrNull()
    if (player != null) {
        mprisMediaSource.setActivePlayer(player)
        true
    } else {
        false
    }
}.getOrDefault(false)

internal fun ContinuityHubController.handleRemoteMediaControlCommandImpl(
    command: MediaControlCommand,
): MediaSessionInfo? {
    return runCatching {
        val player = mprisMediaSource.firstPlayerOrNull() ?: return null
        mprisMediaSource.setActivePlayer(player)
        val argv = mprisMediaSource.buildTargetedCommand(command)
        if (argv != null) {
            SystemProcessLauncher.runBlockingCommand(argv, timeoutMs = 4_000L)
        }
        val updated = mprisMediaSource.poll()
        if (updated != null) {
            for (peerId in targetPeerDeviceIds()) {
                node.activeSessionFor(peerId)?.let { s ->
                    runCatching { node.mediaSessionBridgeService.broadcastMediaSession(updated, s) }
                }
            }
        }
        updated
    }.getOrNull()
}

internal fun ContinuityHubController.startMprisBroadcastLoopImpl() {
    mprisPollJob?.cancel()
    mprisPollJob = scope.launch(Dispatchers.IO) {
        var lastBroadcastKey = ""
        while (isActive) {
            delay(3_000L)
            val activeSessions = targetPeerDeviceIds().mapNotNull { node.activeSessionFor(it) }
            if (activeSessions.isEmpty()) continue
            val info = runCatching {
                val player = mprisMediaSource.firstPlayerOrNull()
                mprisMediaSource.setActivePlayer(player)
                if (player != null) mprisMediaSource.poll() else null
            }.getOrNull() ?: continue

            val key = "${info.playerName}|${info.title}|${info.artist}|${info.state}|${info.volumePct}"
            if (key != lastBroadcastKey) {
                lastBroadcastKey = key
                for (session in activeSessions) {
                    runCatching { node.mediaSessionBridgeService.broadcastMediaSession(info, session) }
                }
            }
        }
    }
}

internal fun ContinuityHubController.startDesktopNotificationRelayMonitorImpl() {
    desktopNotifMonitorJob?.cancel()
    val monitor = DesktopNotificationMonitor(
        policyProvider = desktopNotificationPolicyProvider,
        monitorRunner = { argv, onLine ->
            runCatching {
                val proc = ProcessBuilder(argv)
                    .redirectErrorStream(true)
                    .start()
                dbusMonitorProcessRef.getAndSet(proc)?.destroyForcibly()
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!scope.isActive) break
                        onLine(line)
                    }
                }
            }
        },
        sender = { info ->
            if (!desktopNotifRelayEnabledProvider()) return@DesktopNotificationMonitor
            val appLower = info.appName.lowercase()
            if (appLower == "ec0" || appLower.startsWith("ec0 ")) return@DesktopNotificationMonitor
            for (peerId in targetPeerDeviceIds()) {
                val session = node.activeSessionFor(peerId) ?: continue
                runCatching { node.notificationRelayService.postNotification(info, session) }
            }
        },
    )
    desktopNotificationMonitor = monitor
    desktopNotifMonitorJob = scope.launch(Dispatchers.IO) {
        runCatching { monitor.start() }
    }
}

internal fun ContinuityHubController.startClipboardWatchLoopImpl() {
    clipboardWatchJob?.cancel()
    clipboardWatchJob = scope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(400L)
            if (_autoSyncClipboard.value) {
                val changed = clipboardBridge.pollLocalClipboardForChange()
                if (changed != null) {
                    broadcastClipboardItem(changed)
                }
            }
        }
    }
}

internal fun ContinuityHubController.startNotificationForwardLoopImpl() {
    notifForwardJob?.cancel()
    notifForwardJob = scope.launch(Dispatchers.IO) {
        node.notifications.collect { list ->
            if (!_forwardNotificationsToDesktop.value) return@collect
            for (notif in list) {
                val dedupeKey = "${notif.notifId}:${notif.timestampMs}"
                val isNew = synchronized(forwardedNotifIds) {
                    val added = forwardedNotifIds.add(dedupeKey)
                    while (forwardedNotifIds.size > 512) {
                        forwardedNotifIds.iterator().let { it.next(); it.remove() }
                    }
                    added
                }
                if (isNew) {
                    notificationBridge.showDesktopNotification(notif)
                    val otp = OtpCodeExtractor.extractOtpCode(notif.title, notif.body)
                    if (otp != null) {
                        otpAutoTypeController.recordOtp(otp, notif.appName)
                    }
                }
            }
        }
    }
}

internal fun ContinuityHubController.startCallDuckingAndCaptureLoopsImpl() {
    callDuckingJob?.cancel()
    callDuckingJob = scope.launch(Dispatchers.IO) {
        var previouslyDucked: String? = null
        node.activeCalls.collect { calls ->
            for (call in calls) {
                val nowDucked = callMediaDuckingCoordinator.onCallStateUpdate(call)
                _duckedPlayerName.value = nowDucked
                if (previouslyDucked == null && nowDucked != null) {
                    _statusBanner.value = "Auto-paused desktop media ($nowDucked) for incoming call (${call.callerName})"
                } else if (previouslyDucked != null && nowDucked == null) {
                    _statusBanner.value = "Call ended — resumed desktop media"
                }
                previouslyDucked = nowDucked
            }
            if (calls.isEmpty()) {
                _duckedPlayerName.value = null
            }
        }
    }
    captureWatcherJob?.cancel()
    captureWatcherJob = scope.launch(Dispatchers.IO) {
        launch {
            node.continuityCaptureService.lastDeliveredCapture.collect { capture ->
                val rawBytes = capture?.inlineBase64Url?.let { runCatching { it.decodeBase64Url() }.getOrNull() }
                if (capture != null && rawBytes != null) {
                    val ext = when (capture.mime) {
                        "application/pdf" -> "pdf"
                        "image/png" -> "png"
                        else -> "jpg"
                    }
                    val outDir = File(downloadDir, "ec0-captures").apply { mkdirs() }
                    val outFile = File(outDir, "capture-${capture.requestId.take(8)}.$ext")
                    runCatching { outFile.writeBytes(rawBytes) }
                    if (capture.mime.startsWith("image/")) {
                        runCatching {
                            clipboardBridge.applyRemoteClipboardToSystem(
                                ClipboardItem(mime = capture.mime, bytes = rawBytes),
                                allowSensitive = false,
                            )
                        }
                        _screenshotPreview.value = ContinuityHubController.DesktopScreenshotPreview(
                            fileName = outFile.name,
                            mime = capture.mime,
                            width = capture.width,
                            height = capture.height,
                            sizeBytes = rawBytes.size.toLong(),
                            sourceKind = capture.mode,
                            previewBytes = rawBytes,
                            savedLocalPath = outFile.absolutePath,
                        )
                    }
                    _statusBanner.value = "Captured ${capture.mode} from phone — copied & saved (${outFile.name})"
                }
            }
        }
        launch {
            node.latestScreenshotArrival.collect { arrival ->
                if (arrival != null) {
                    val decoded = runCatching { arrival.previewBase64Url.decodeBase64Url() }.getOrNull()
                    if (decoded != null) {
                        _screenshotPreview.value = ContinuityHubController.DesktopScreenshotPreview(
                            fileName = arrival.fileName,
                            mime = arrival.mime,
                            width = arrival.width,
                            height = arrival.height,
                            sizeBytes = arrival.sizeBytes,
                            sourceKind = arrival.sourceKind,
                            previewBytes = decoded,
                        )
                    }
                }
            }
        }
        launch {
            node.biometricUnlockService.lastOutcome.collect { outcome ->
                if (outcome != null) {
                    _statusBanner.value = outcome.detail
                }
            }
        }
    }
}

internal fun ContinuityHubController.startMeetingAutoFocusLoopImpl() {
    meetingFocusJob?.cancel()
    meetingFocusJob = scope.launch(Dispatchers.IO) {
        while (isActive) {
            delay(5_000L)
            if (_meetingAutoFocusEnabled.value) {
                runCatching { node.focusSyncService.pollMeetingAutoFocus(activeSessionOrNull()) }
            }
            val latestRtt = _linkRttSamplesMs.value.lastOrNull()
            if (latestRtt != null && node.cameraStatus.value.state == CameraStreamState.STREAMING) {
                node.cameraStudioEffectsController.recordLinkRtt(latestRtt)
            }
            node.clipboardShelfManager.pruneExpired()
        }
    }
}

internal fun ContinuityHubController.handleDaemonIpcCommandImpl(
    cmd: String,
    payload: JsonObject,
): JsonObject {
    return when (cmd) {
        "status" -> buildJsonObject {
            put("ok", true)
            put("has_window", hasGuiWindow)
            put("headless", !hasGuiWindow)
            put("alias", desktopAlias)
            put("port", node.boundServerPort)
            put("paired_count", node.pinnedPeers.value.size)
            put("connected_count", node.connectionStates.value.values.count { it == EngineConnectionState.CONNECTED })
            put("focus_mode", node.focusSyncService.focusState.value.mode)
            put("audio_sink_active", node.audioHandoffService.status.value.active)
            put("sidecar_active", node.sidecarDisplayService.state.value.active)
            put("webdav_url", _webDavMountUrl.value ?: "")
        }
        "auto_type_otp" -> {
            val ok = autoTypeLatestOtp()
            buildJsonObject { put("ok", ok); put("message", _statusBanner.value) }
        }
        "open_command_palette" -> {
            if (hasGuiWindow) {
                requestWindowVisibility(true)
                triggerCommandPalette()
            }
            buildJsonObject {
                put("ok", hasGuiWindow)
                put("has_window", hasGuiWindow)
                put("headless", !hasGuiWindow)
            }
        }
        "show_window" -> {
            if (hasGuiWindow) {
                requestWindowVisibility(true)
            }
            buildJsonObject {
                put("ok", hasGuiWindow)
                put("has_window", hasGuiWindow)
                put("headless", !hasGuiWindow)
            }
        }
        "hide_window" -> {
            if (hasGuiWindow) {
                requestWindowVisibility(false)
            }
            buildJsonObject {
                put("ok", hasGuiWindow)
                put("has_window", hasGuiWindow)
            }
        }
        "sync_clipboard" -> {
            syncLocalClipboardNow()
            buildJsonObject { put("ok", true); put("message", _statusBanner.value) }
        }
        "open_uri" -> {
            val uri = (payload["uri"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (hasGuiWindow) {
                requestWindowVisibility(true)
            }
            if (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)) {
                publishLocalBrowserTab(uri, title = "Handoff Link", mediaPositionSec = 0L)
            } else if (uri.isNotBlank()) {
                _statusBanner.value = "Opened continuity link: ${uri.take(64)}"
            }
            buildJsonObject {
                put("ok", true)
                put("has_window", hasGuiWindow)
                put("headless", !hasGuiWindow)
                put("uri", uri)
            }
        }
        "set_focus" -> {
            val mode = (payload["mode"] as? JsonPrimitive)?.content ?: FocusSyncProtocol.MODE_DND
            setFocusMode(mode)
            buildJsonObject { put("ok", true); put("mode", mode) }
        }
        "toggle_dnd" -> {
            val current = node.focusSyncService.focusState.value.mode
            val next = if (current == FocusSyncProtocol.MODE_OFF) {
                FocusSyncProtocol.MODE_DND
            } else {
                FocusSyncProtocol.MODE_OFF
            }
            setFocusMode(next)
            buildJsonObject {
                put("ok", true)
                put("mode", next)
                put("dnd", next != FocusSyncProtocol.MODE_OFF)
            }
        }
        "handoff_tab" -> {
            val url = (payload["url"] as? JsonPrimitive)?.content ?: ""
            val title = (payload["title"] as? JsonPrimitive)?.content ?: ""
            val pos = (payload["media_position_sec"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
            publishLocalBrowserTab(url, title, pos)
            buildJsonObject { put("ok", true); put("url", url) }
        }
        "ring_phone" -> {
            triggerFindMyPhone(true)
            buildJsonObject { put("ok", true) }
        }
        "capture_photo" -> {
            requestPhoneCapture(ContinuityCaptureProtocol.MODE_PHOTO)
            buildJsonObject { put("ok", true) }
        }
        "capture_scan" -> {
            requestPhoneCapture(ContinuityCaptureProtocol.MODE_DOCUMENT_SCAN)
            buildJsonObject { put("ok", true) }
        }
        "diagnose" -> {
            runHealthDiagnostics()
            buildJsonObject { put("ok", true) }
        }
        "mount_vfs" -> {
            val ds = webDavDataSourceProvider?.invoke()
            if (ds == null) {
                buildJsonObject { put("ok", false); put("error", "vfs_bridge_not_ready") }
            } else {
                val url = startWebDavPhoneMountBlocking(ds)
                if (url != null) {
                    buildJsonObject { put("ok", true); put("webdav_url", url) }
                } else {
                    buildJsonObject { put("ok", false); put("error", "mount_failed") }
                }
            }
        }
        "unmount_vfs" -> {
            stopWebDavPhoneMount()
            buildJsonObject { put("ok", true) }
        }
        else -> buildJsonObject { put("ok", false); put("error", "unknown_command") }
    }
}
