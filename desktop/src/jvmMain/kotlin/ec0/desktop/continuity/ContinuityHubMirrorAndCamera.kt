/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Screen mirroring (scrcpy + Zero-ADB MediaProjection), Continuity Camera
 * (v4l2loopback + CamDroid + Studio Effects), virtual microphone, and
 * privilege-elevated pkexec setup helpers (v4l2loopback / uinput).
 */
package ec0.desktop.continuity

import ec0.core.engine.EngineCapability
import ec0.core.engine.discovery.MulticastMdnsTransport
import ec0.core.engine.linux.UinputSetupHelper
import ec0.core.engine.protocol.CamDroidConstants
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraBackend
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.PresenceProtocol
import ec0.core.engine.protocol.ScrcpyMirrorStartCommand
import ec0.core.engine.services.ContinuityCameraCoordinator
import ec0.core.engine.services.SystemProcessLauncher
import ec0.core.engine.services.resolveMirrorSerial
import java.io.File
import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

internal fun ContinuityHubController.launchPhoneAppWithPresetImpl(
    packageName: String,
    preset: String,
    turnScreenOff: Boolean,
    videoCodec: String?,
) {
    val cleanPkg = packageName.trim()
    if (!ScrcpyMirrorStartCommand.isValidPackageName(cleanPkg)) {
        _statusBanner.value = "Invalid Android package name"
        return
    }
    val geometry = when (preset.lowercase()) {
        "tablet" -> "1920x1200/240"
        "compact" -> "720x1560/320"
        else -> "1080x2340/420"
    }
    startScreenMirror(
        startApp = cleanPkg,
        newDisplay = geometry,
        turnScreenOff = turnScreenOff,
        videoCodec = videoCodec,
    )
}

internal fun ContinuityHubController.startScreenMirrorImpl(
    host: String,
    adbPort: Int,
    maxFps: Int,
    bitrateKbps: Int,
    audioEnabled: Boolean,
    turnScreenOff: Boolean,
    startApp: String?,
    newDisplay: String?,
    popOutExternal: Boolean,
    videoCodec: String?,
) {
    val mirrorLog = Logger.getLogger("ec0.hub.mirror")
    lastMirrorFps = maxFps
    lastMirrorBitrateKbps = bitrateKbps
    val cleanCodec = videoCodec?.lowercase()?.takeIf { it in ScrcpyMirrorStartCommand.VALID_VIDEO_CODECS }
    scope.launch(Dispatchers.IO) {
        try {
            mirrorLog.info("Mirror: requested (host hint='$host', fps=$maxFps, audio=$audioEnabled, screenOff=$turnScreenOff, app=$startApp, codec=$cleanCodec, popOut=$popOutExternal)")
            val preferredId = _selectedPeerDeviceId.value
            val peer = preferredId?.let { sel ->
                node.pinnedPeers.value.firstOrNull { it.deviceId.equals(sel, ignoreCase = true) }
            } ?: node.pinnedPeers.value
                .firstOrNull { node.activeSessionFor(it.deviceId) != null }
                ?: node.pinnedPeers.value.firstOrNull()
                ?: throw IOException("No paired phone — pair first, then mirror")
            val activeSession = node.activeSessionFor(peer.deviceId)
            val peerIp = activeSession?.peerRemoteIp

            // Tier 1: Active USB-C or already-connected Wireless ADB device
            val adbDevices = runCatching { node.scrcpyCoordinator.adbDevicesList() }.getOrDefault("")
            var serial = resolveMirrorSerial(adbDevices, peer.alias, peerIp)

            // Tier 2: Automatic Android 11+ Wireless ADB mDNS discovery (_adb-tls-connect._tcp)
            if (serial == null && _linuxCapabilities.value.hasAdb) {
                val discovered = node.scrcpyCoordinator.autoDiscoverAndConnectWirelessAdb(peerIp)
                if (discovered != null) {
                    serial = discovered
                    mirrorLog.info("Mirror: auto-upgraded via Wireless ADB mDNS ($discovered)")
                }
            }

            val title = if (startApp != null) "ec0 App · $startApp" else "ec0 Mirror (${peer.alias})"

            // Tier 1 & 2 path: Full interactive scrcpy
            if (serial != null) {
                embeddedMirrorGeneration.incrementAndGet()
                _embeddedMirrorActive.value = false
                _embeddedMirrorFrame.value = null
                val cmd = ScrcpyMirrorStartCommand(
                    host = host.ifBlank { peerIp ?: "127.0.0.1" },
                    adbPort = adbPort,
                    maxFps = maxFps,
                    bitrateKbps = bitrateKbps,
                    windowTitle = title,
                    audioEnabled = audioEnabled,
                    turnScreenOff = turnScreenOff,
                    startApp = startApp,
                    newDisplay = newDisplay,
                    videoCodec = cleanCodec,
                )
                node.scrcpyCoordinator.launchMirrorSession(cmd, directSerial = serial)
                _statusBanner.value = when {
                    startApp != null -> "Streaming $startApp in isolated virtual display (${newDisplay ?: "1080p"})"
                    else -> "Mirroring ${peer.alias} via scrcpy (${maxFps} fps${if (cleanCodec != null) " · ${cleanCodec.uppercase()}" else ""}${if (audioEnabled) ", audio" else ", muted"})"
                }
                return@launch
            }

            // Tier 3: Zero-ADB MediaProjection + hardware H.264 instant stream
            val caps = _linuxCapabilities.value
            val useEmbedded = !popOutExternal && caps.hasFfmpeg
            if (startApp == null && activeSession != null && (useEmbedded || caps.hasFfplay)) {
                val mirrorGen = embeddedMirrorGeneration.incrementAndGet()
                val (listenPort, tokenHex) = if (useEmbedded) {
                    _embeddedMirrorFrame.value = null
                    val started = node.scrcpyCoordinator.startEmbeddedZeroAdbMirrorReceiver(
                        onFrame = { jpeg ->
                            if (embeddedMirrorGeneration.get() == mirrorGen) {
                                _embeddedMirrorFrame.value = jpeg
                            }
                        },
                        onEnded = {
                            if (embeddedMirrorGeneration.get() == mirrorGen) {
                                _embeddedMirrorActive.value = false
                                _embeddedMirrorFrame.value = null
                            }
                        },
                        onError = { detail ->
                            if (embeddedMirrorGeneration.get() == mirrorGen) {
                                mirrorLog.warning("Embedded mirror decoder: $detail")
                                _statusBanner.value = "Mirror decoder: $detail"
                            }
                        },
                    )
                    _embeddedMirrorActive.value = true
                    started
                } else {
                    _embeddedMirrorActive.value = false
                    _embeddedMirrorFrame.value = null
                    node.scrcpyCoordinator.startZeroAdbMirrorReceiver(windowTitle = title)
                }
                val localHost = resolveRoutedLocalIpForPeer(peerIp)
                activeSession.sendCmd(
                    cmdType = "mirror_projection_start",
                    cmdBody = buildJsonObject {
                        put("host", JsonPrimitive(localHost))
                        put("port", JsonPrimitive(listenPort))
                        put("token", JsonPrimitive(tokenHex))
                        put("max_fps", JsonPrimitive(maxFps))
                        put("bitrate_kbps", JsonPrimitive(bitrateKbps))
                    },
                    category = PresenceProtocol.CATEGORY_MIRROR,
                    timestampMs = System.currentTimeMillis(),
                )
                _statusBanner.value = if (useEmbedded) {
                    "Interactive Zero-ADB Mirror requested — approve screen cast on ${peer.alias}"
                } else {
                    "Zero-ADB Mirror (external window) requested — approve screen cast on ${peer.alias}"
                }
                return@launch
            }

            throw IOException(
                if (startApp != null) {
                    "Per-app Virtual Display requires USB-C or Wireless ADB — pair Wireless ADB in Mirror settings"
                } else {
                    "Connect USB-C, enable Wireless Debugging, or install ffmpeg for Zero-ADB mirroring"
                },
            )
        } catch (e: Exception) {
            _embeddedMirrorActive.value = false
            _embeddedMirrorFrame.value = null
            mirrorLog.warning("Mirror failed: ${e.javaClass.simpleName}: ${e.message}")
            _statusBanner.value = "Screen mirror failed: ${e.message}"
        }
    }
}

internal fun ContinuityHubController.sendPhoneTouchImpl(command: PhoneTouchCommand) {
    scope.launch(Dispatchers.IO) {
        val session = activeSessionOrNull() ?: return@launch
        runCatching { node.inputShareService.sendPhoneTouch(command, session) }
    }
}

internal fun ContinuityHubController.saveMirrorScreenshotImpl() {
    val frame = _embeddedMirrorFrame.value ?: return
    scope.launch(Dispatchers.IO) {
        runCatching {
            downloadDir.mkdirs()
            val out = File(downloadDir, "ec0-mirror-${System.currentTimeMillis()}.jpg")
            out.writeBytes(frame)
            _statusBanner.value = "Saved mirror screenshot: ${out.name}"
        }.onFailure { err ->
            _statusBanner.value = "Screenshot failed: ${err.message}"
        }
    }
}

internal fun ContinuityHubController.popOutMirrorWindowImpl() {
    if (_embeddedMirrorActive.value || _embeddedMirrorFrame.value != null) {
        _mirrorPoppedOut.value = true
        _statusBanner.value = "Popped out live interactive Phone Mirror window"
        return
    }
    startScreenMirror(
        maxFps = lastMirrorFps,
        bitrateKbps = lastMirrorBitrateKbps,
        popOutExternal = true,
    )
}

internal fun ContinuityHubController.pairWirelessAdbImpl(hostPort: String, pairingCode: String) {
    scope.launch(Dispatchers.IO) {
        val (ok, msg) = node.scrcpyCoordinator.pairWirelessAdb(hostPort, pairingCode)
        if (ok) {
            val peerIp = activeSessionOrNull()?.peerRemoteIp ?: hostPort.substringBefore(':')
            val connected = node.scrcpyCoordinator.autoDiscoverAndConnectWirelessAdb(peerIp)
            _statusBanner.value = if (connected != null) {
                "Wireless ADB paired & connected ($connected) — interactive Mirror ready"
            } else {
                "Wireless ADB paired ($msg) — ready for Mirror"
            }
        } else {
            _statusBanner.value = msg
        }
    }
}

internal fun ContinuityHubController.stopScreenMirrorImpl() {
    embeddedMirrorGeneration.incrementAndGet()
    _mirrorPoppedOut.value = false
    _embeddedMirrorActive.value = false
    _embeddedMirrorFrame.value = null
    node.scrcpyCoordinator.stopLocalMirror()
    activeSessionOrNull()?.let { session ->
        runCatching {
            session.sendCmd(
                cmdType = "mirror_projection_stop",
                cmdBody = buildJsonObject {},
                category = PresenceProtocol.CATEGORY_MIRROR,
                timestampMs = System.currentTimeMillis(),
            )
        }
    }
    _statusBanner.value = "Screen mirror stopped"
}

internal fun ContinuityHubController.startContinuityCameraImpl(
    host: String,
    port: Int,
    backend: CameraBackend,
    resolution: String,
    fps: Int,
    codec: String,
    frontCamera: Boolean,
    audio: Boolean,
) {
    scope.launch(Dispatchers.IO) {
        cameraToggleLock.lock()
        try {
            val session = activeSessionOrNull()
            val selectedPresence = session?.let { node.peerPresence.value[it.peerDeviceId.lowercase()] }
            // Check the selected peer's presence beacon; if the peer just connected and hasn't sent a
            // beacon yet, allow arming rather than falsely blocking a valid camera start.
            val camAdvertised = selectedPresence == null || EngineCapability.CAMERA in selectedPresence.capabilities
            val preflight = node.cameraCoordinator.streamPreflight(
                sessionConnected = session != null,
                phoneCameraAdvertised = camAdvertised,
                v4l2DevicePath = CamDroidConstants.DEFAULT_V4L2_DEVICE,
            )
            if (!preflight.allClear) {
                _statusBanner.value = preflight.bannerText()
                return@launch
            }

            val wireFps = if (fps >= 45) 60 else 30
            val wireResolution = if (resolution.lowercase() in CamDroidConstants.SUPPORTED_RESOLUTIONS) {
                resolution.lowercase()
            } else {
                "1080p"
            }
            val safeCodec = if (codec.equals("h264", ignoreCase = true)) "h264" else "mjpeg"

            val currentStatus = node.cameraStatus.value
            val normalizedCurrentRes = normalizeCameraResolutionLabelImpl(currentStatus.resolution)
            val normalizedRequestedRes = normalizeCameraResolutionLabelImpl(wireResolution)
            if (currentStatus.state == CameraStreamState.STREAMING &&
                normalizedCurrentRes == normalizedRequestedRes &&
                currentStatus.fps == wireFps &&
                currentStatus.codec.equals(safeCodec, ignoreCase = true)
            ) {
                _statusBanner.value =
                    "Continuity Camera already live: ${currentStatus.resolution}@${currentStatus.fps}fps → ${currentStatus.v4l2DevicePath}"
                return@launch
            }

            val effectiveHost = when {
                usbTunnelStatus.value != null -> "127.0.0.1"
                host.isNotBlank() && host != "127.0.0.1" && host != "::1" -> host
                !session?.peerRemoteIp.isNullOrBlank() -> session!!.peerRemoteIp!!
                else -> host.ifBlank { "127.0.0.1" }
            }

            val streamToken = ContinuityCameraCoordinator.newStreamToken()
            val armCommand = CamDroidControlCommand.Start(
                codec = safeCodec,
                resolution = wireResolution,
                fps = wireFps,
                audio = audio,
                token = streamToken,
            )
            try {
                session?.sendCmd(
                    cmdType = ContinuityCameraCoordinator.CMD_CAMERA_CONTROL,
                    cmdBody = armCommand.toJsonObject(),
                    category = ContinuityCameraCoordinator.CATEGORY_CAMERA,
                )
            } catch (e: Exception) {
                _statusBanner.value = "Camera arm command failed: ${e.message}"
                return@launch
            }

            val status = node.cameraCoordinator.startCameraStream(
                host = effectiveHost,
                port = port,
                backend = backend,
                v4l2DevicePath = CamDroidConstants.DEFAULT_V4L2_DEVICE,
                codec = safeCodec,
                resolution = wireResolution,
                fps = wireFps,
                audio = audio,
                frontCamera = frontCamera,
                streamToken = streamToken,
            )
            _statusBanner.value = when (status.state) {
                CameraStreamState.STREAMING ->
                    "Continuity Camera live (${safeCodec.uppercase()}): ${status.resolution}@${status.fps}fps → ${status.v4l2DevicePath}"
                else -> status.reason
                    ?: "Continuity Camera ${status.state.wireName} → ${status.v4l2DevicePath}"
            }
        } finally {
            cameraToggleLock.unlock()
        }
    }
}

internal fun ContinuityHubController.setupV4l2LoopbackWithPkexecImpl() {
    scope.launch(Dispatchers.IO) {
        val ok = node.cameraCoordinator.setupV4l2WithPkexec()
        refreshLinuxCapabilities()
        _statusBanner.value = if (ok) {
            "Loaded v4l2loopback kernel module (/dev/video10 ready)"
        } else {
            "v4l2loopback setup cancelled or failed. Run: ${node.cameraCoordinator.v4l2SetupCommand()}"
        }
    }
}

internal fun ContinuityHubController.setupUinputWithPkexecImpl() {
    scope.launch(Dispatchers.IO) {
        val cmd = UinputSetupHelper.buildPkexecSetupCommand()
        if (cmd == null) {
            _statusBanner.value = "Unable to determine local Linux username for uinput setup"
            return@launch
        }
        val result = runCatching {
            SystemProcessLauncher.runBlockingCommand(cmd, timeoutMs = 30_000L)
        }.getOrNull()
        val upgraded = if (result != null && result.exitCode == 0) {
            adaptiveInputSink.tryUpgradeToUinput()
        } else {
            false
        }
        refreshLinuxCapabilities()
        _statusBanner.value = if (result != null && result.exitCode == 0 && (upgraded || _linuxCapabilities.value.uinputWritable)) {
            "Remote Trackpad enabled via direct /dev/uinput (zero-latency kernel input)"
        } else if (result != null && result.exitCode == 0) {
            "Installed /dev/uinput udev rule — log out and back in to activate input group"
        } else {
            "uinput setup cancelled or failed (exit=${result?.exitCode ?: -1})"
        }
    }
}

internal fun ContinuityHubController.sendCameraControlImpl(command: CamDroidControlCommand) {
    scope.launch(Dispatchers.IO) {
        val activeSession = activeSessionOrNull()
        node.cameraCoordinator.sendControlCommand(command, activeSession)
    }
}

internal fun ContinuityHubController.stopContinuityCameraImpl() {
    scope.launch(Dispatchers.IO) {
        cameraToggleLock.lock()
        try {
            val activeSession = activeSessionOrNull()
            node.cameraCoordinator.stopCameraStream(activeSession)
            _statusBanner.value = "Continuity Camera stopped"
        } finally {
            cameraToggleLock.unlock()
        }
    }
}

internal fun ContinuityHubController.toggleVirtualMicImpl() {
    scope.launch(Dispatchers.IO) {
        virtualMicLock.lock()
        try {
            val currentlyActive = node.virtualMicBridge.virtualMicActive.value
            val ok = if (currentlyActive) {
                node.virtualMicBridge.disableVirtualMic()
            } else {
                node.virtualMicBridge.enableVirtualMic()
            }
            _statusBanner.value = if (!currentlyActive && ok) {
                "Loaded virtual microphone (PipeWire/PulseAudio 48 kHz)"
            } else if (currentlyActive) {
                "Unloaded virtual microphone"
            } else {
                "Virtual mic requires pactl (PipeWire-Pulse or PulseAudio)"
            }
        } finally {
            virtualMicLock.unlock()
        }
    }
}

internal fun ContinuityHubController.updateCameraStudioEffectsImpl(
    transform: (CameraEffectsCommand) -> CameraEffectsCommand,
) {
    scope.launch(Dispatchers.IO) {
        val updated = node.cameraStudioEffectsController.updateEffects(transform)
        activeSessionOrNull()?.let { s ->
            runCatching { node.cameraStudioEffectsController.sendEffects(updated, s) }
        }
        if (node.cameraStatus.value.state == CameraStreamState.STREAMING) {
            node.cameraCoordinator.reconfigureActiveSinkForEffects()
        }
        _statusBanner.value = "Updated Continuity Camera Studio Effects"
    }
}

internal fun normalizeCameraResolutionLabelImpl(raw: String): String = when (raw.trim().lowercase()) {
    "1920x1080", "1080p", "fhd" -> "1080p"
    "1280x720", "720p", "hd" -> "720p"
    "3840x2160", "2160p", "4k" -> "2160p"
    else -> raw.trim().lowercase()
}
