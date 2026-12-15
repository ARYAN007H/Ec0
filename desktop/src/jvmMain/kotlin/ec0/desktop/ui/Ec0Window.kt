/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Entry factory used by Main.kt. Renders the shared full-suite UI (:ui)
 * through the DesktopBridge, supporting silent background tray startup
 * (`ec0 --tray`) and single-instance window wake via authenticated IPC.
 */
package ec0.desktop.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import ec0.core.engine.crypto.EncryptedIdentityStore
import ec0.core.engine.services.NotificationRelayPolicy
import ec0.desktop.continuity.ContinuityHubController
import ec0.desktop.continuity.ContinuitySystemTray
import ec0.desktop.continuity.ContinuityTrayController
import ec0.desktop.state.AppState
import ec0.ui.Ec0App
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

fun runApp(startHiddenInTray: Boolean = false) {
    val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        writeStartupCrashLog("Unhandled coroutine error", throwable)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + exceptionHandler)
    val appState = AppState(scope)
    val hub = ContinuityHubController(
        scope = scope,
        desktopAlias = appState.settings.value.alias,
        desktopNotifRelayEnabledProvider = { appState.settings.value.notifRelayEnabled },
        desktopNotificationPolicyProvider = {
            val s = appState.settings.value
            NotificationRelayPolicy(
                disabledApps = s.notifRelayDisabledApps,
                quietHoursEnabled = s.notifQuietHoursEnabled,
                quietStartMinuteOfDay = s.notifQuietStartMin,
                quietEndMinuteOfDay = s.notifQuietEndMin,
                titleOnly = s.notifTitleOnly,
            )
        },
    )
    val smartConnectPort = runCatching {
        hub.node.startServer(startMdns = true)
        val port = hub.node.startSmartConnectServer(announceMdns = true)
        writePrivateStatusFile(
            "status=running\nwsPort=$port\ndeviceName=${hub.node.smartConnectCoordinator.deviceName}\n",
        )
        port
    }.getOrElse { err ->
        writePrivateStatusFile("status=error\nerror=${err.message ?: err.javaClass.simpleName}\n")
        hub.node.smartConnectCoordinator.boundPort
    }
    runCatching { appState.startScan() }
    runCatching { hub.start(startMdns = false) }
    // Restore persisted continuity policies on startup
    val initialSettings = appState.settings.value
    if (initialSettings.universalControlEdge != "off") {
        hub.configureUniversalControlEdge(initialSettings.universalControlEdge)
    }
    if (initialSettings.walkAwayAutoLock) {
        hub.setWalkAwayAutoLock(true)
    }

    val trayController = ContinuityTrayController(
        hubController = hub,
        initialWindowVisible = !startHiddenInTray,
    )
    val quitRef = java.util.concurrent.atomic.AtomicReference<() -> Unit>({})
    val vfsToggleRef = java.util.concurrent.atomic.AtomicReference<() -> Unit>({})
    val handoffOpenRef = java.util.concurrent.atomic.AtomicReference<() -> Unit>({})
    val systemTray = ContinuitySystemTray(
        controller = trayController,
        onQuit = {
            runCatching { hub.close() }
            quitRef.get().invoke()
        },
        onSendClipboard = { hub.syncLocalClipboardNow() },
        onOpenCommandPalette = { hub.triggerCommandPalette() },
        onToggleMirror = {
            if (hub.node.scrcpyCoordinator.isMirroring) {
                hub.stopScreenMirror()
            } else {
                val s = appState.settings.value
                hub.startScreenMirror(
                    maxFps = s.mirrorMaxFps,
                    bitrateKbps = s.mirrorBitrateMbps * 1_000,
                    audioEnabled = s.mirrorAudio,
                    turnScreenOff = s.mirrorTurnScreenOff,
                )
            }
        },
        onToggleWebcam = {
            if (hub.cameraStatus.value.state == ec0.core.engine.protocol.CameraStreamState.STREAMING) {
                hub.stopContinuityCamera()
            } else {
                val s = appState.settings.value
                hub.startContinuityCamera(
                    host = "",
                    resolution = s.cameraResolution,
                    fps = s.cameraFps,
                    codec = s.cameraCodec,
                )
            }
        },
        onRingPhone = { hub.triggerFindMyPhone(!hub.findMyRinging.value) },
        onAutoTypeOtp = { hub.autoTypeLatestOtp() },
        onToggleFocus = {
            val cur = hub.node.focusSyncService.focusState.value.mode
            hub.setFocusMode(if (cur == "off") "dnd" else "off")
        },
        onToggleVfsMount = { vfsToggleRef.get().invoke() },
        onOpenHandoffTab = { handoffOpenRef.get().invoke() },
    )
    val trayAttached = systemTray.attach()
    // If the user requested --tray on a desktop environment with no system tray support,
    // keep the window visible so the app is never unreachable.
    if (startHiddenInTray && !trayAttached) {
        trayController.setWindowVisible(true)
    }
    scope.launch {
        appState.settings.collect { trayController.setMinimizeToTrayOnClose(it.minimizeToTray) }
    }
    scope.launch {
        hub.commandPaletteTrigger.collect { trigger ->
            if (trigger > 0L) {
                trayController.setWindowVisible(true)
            }
        }
    }
    scope.launch {
        hub.windowVisibilityRequest.collect { req ->
            if (req != null) {
                trayController.setWindowVisible(req.second)
            }
        }
    }
    launchComposeApplicationWithSoftwareFallback {
        application {
        val windowState = rememberWindowState(width = 1120.dp, height = 760.dp)
        val bridge = remember { DesktopBridge(appState, hub, smartConnectPort, scope) }
        quitRef.set {
            runCatching { bridge.closeAgentBridge() }
            runCatching { hub.close() }
            exitApplication()
        }
        vfsToggleRef.set { bridge.toggleWebDavPhoneMount() }
        handoffOpenRef.set { bridge.openActiveBrowserTabHandoff() }

        val windowVisible by trayController.windowVisible.collectAsState()
        val connectedPeers by bridge.connectedPeers.collectAsState()
        val mirrorRunning by bridge.mirrorRunning.collectAsState()
        val cameraStateText by bridge.cameraStateText.collectAsState()
        val focusMode by bridge.focusMode.collectAsState()
        val webDavMountUrl by bridge.webDavMountUrl.collectAsState()
        val relayedNotifications by bridge.relayedNotifications.collectAsState()
        val activeHandoffTab by bridge.activeBrowserTabHandoff.collectAsState()
        val visibilityPulse by hub.windowVisibilityRequest.collectAsState()

        val peerSummary = connectedPeers.firstOrNull { it.connected }
        val trayTip = if (peerSummary != null) {
            val bat = peerSummary.batteryPct?.let {
                " · $it%" + if (peerSummary.isCharging) " ⚡" else ""
            }.orEmpty()
            "ec0 — ${peerSummary.alias} (${peerSummary.transport}$bat)"
        } else {
            "ec0 — unified ecosystem"
        }
        val latestOtp = relayedNotifications.firstNotNullOfOrNull { it.otpCode?.takeIf(String::isNotBlank) }
        val handoffLabel = activeHandoffTab?.let { tab ->
            tab.title.ifBlank { tab.url }
        }
        systemTray.updateTooltip(trayTip)
        systemTray.updateActionStates(
            mirrorRunning = mirrorRunning,
            webcamRunning = cameraStateText?.startsWith("streaming", ignoreCase = true) == true,
            focusMode = focusMode,
            vfsMounted = webDavMountUrl != null,
            latestOtpCode = latestOtp,
            handoffTabTitle = handoffLabel,
        )

        Window(
            onCloseRequest = {
                if (!trayController.onWindowCloseRequested()) {
                    runCatching { bridge.closeAgentBridge() }
                    runCatching { hub.close() }
                    exitApplication()
                }
            },
            visible = windowVisible,
            title = "ec0 — unified ecosystem",
            state = windowState,
        ) {
            LaunchedEffect(windowVisible, visibilityPulse) {
                if (windowVisible) {
                    runCatching {
                        window.toFront()
                        window.requestFocus()
                    }
                }
            }
            DisposableEffect(window) {
                val target = DropTarget(
                    window.contentPane,
                    DnDConstants.ACTION_COPY,
                    object : DropTargetAdapter() {
                        override fun dragEnter(dtde: DropTargetDragEvent) {
                            if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                                dtde.acceptDrag(DnDConstants.ACTION_COPY)
                                bridge.setDragOverWindow(true)
                            } else {
                                dtde.rejectDrag()
                            }
                        }

                        override fun dragExit(dte: DropTargetEvent) {
                            bridge.setDragOverWindow(false)
                        }

                        override fun drop(dtde: DropTargetDropEvent) {
                            bridge.setDragOverWindow(false)
                            if (!dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                                dtde.rejectDrop()
                                return
                            }
                            dtde.acceptDrop(DnDConstants.ACTION_COPY)
                            val dropped = runCatching {
                                @Suppress("UNCHECKED_CAST")
                                dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                            }.getOrNull().orEmpty()
                            if (dropped.isNotEmpty()) {
                                bridge.handleDroppedFiles(dropped)
                            }
                            dtde.dropComplete(dropped.isNotEmpty())
                        }
                    },
                    true,
                )
                window.contentPane.dropTarget = target
                onDispose {
                    window.contentPane.dropTarget = null
                    bridge.setDragOverWindow(false)
                }
            }
            Ec0App(
                bridge = bridge,
                pickFile = { onPicked -> pickFile(onPicked) },
                compact = false,
            )
        }

        val mirrorPoppedOut by bridge.mirrorPoppedOut.collectAsState()
        val embeddedMirrorActive by bridge.embeddedMirrorActive.collectAsState()
        val embeddedMirrorFrame by bridge.embeddedMirrorFrame.collectAsState()
        if (mirrorPoppedOut && (embeddedMirrorActive || embeddedMirrorFrame != null)) {
            val mirrorWindowState = rememberWindowState(width = 430.dp, height = 820.dp)
            Window(
                onCloseRequest = { bridge.setMirrorPoppedOut(false) },
                title = "ec0 · Live Phone Mirror",
                state = mirrorWindowState,
            ) {
                ec0.ui.theme.Ec0Theme(
                    dark = bridge.settings.collectAsState().value.darkTheme ?: true,
                    seed = ec0.ui.theme.Ec0Seed.fromId(bridge.settings.collectAsState().value.themeSeed),
                ) {
                    ec0.ui.widgets.MirrorViewportOverlay(
                        bridge = bridge,
                        onStop = bridge::stopScreenMirror,
                        isPoppedOut = true,
                    )
                }
            }
        }
        }
    }
}

private fun launchComposeApplicationWithSoftwareFallback(launch: () -> Unit) {
    try {
        launch()
    } catch (t: Throwable) {
        writeStartupCrashLog("Desktop UI render/startup failure", t)
        val currentApi = System.getProperty("skiko.renderApi")
            ?: System.getenv("SKIKO_RENDER_API")
        if (!currentApi.equals("SOFTWARE", ignoreCase = true) && isGraphicsOrSkikoFailure(t)) {
            System.err.println("ec0: GPU renderer initialization failed (${t.javaClass.simpleName}); retrying with SOFTWARE renderer...")
            System.setProperty("skiko.renderApi", "SOFTWARE")
            try {
                launch()
                return
            } catch (retryErr: Throwable) {
                writeStartupCrashLog("Desktop UI SOFTWARE renderer fallback also failed", retryErr)
                throw retryErr
            }
        }
        throw t
    }
}

internal fun isGraphicsOrSkikoFailure(t: Throwable): Boolean {
    var cur: Throwable? = t
    var depth = 0
    while (cur != null && depth < 12) {
        val name = cur.javaClass.name
        val msg = cur.message.orEmpty()
        if (name.contains("skiko", ignoreCase = true) ||
            name.contains("RenderException", ignoreCase = true) ||
            name.contains("AWTError", ignoreCase = true) ||
            cur is UnsatisfiedLinkError ||
            msg.contains("OpenGL", ignoreCase = true) ||
            msg.contains("Vulkan", ignoreCase = true) ||
            msg.contains("GLX", ignoreCase = true) ||
            msg.contains("skia", ignoreCase = true)
        ) {
            return true
        }
        cur = cur.cause
        depth++
    }
    return false
}

private fun writeStartupCrashLog(context: String, throwable: Throwable) {
    runCatching {
        val sw = java.io.StringWriter()
        throwable.printStackTrace(java.io.PrintWriter(sw))
        val entry = "[${java.time.Instant.now()}] $context: ${throwable.javaClass.name}: ${throwable.message}\n$sw\n"
        System.err.println(entry)
        val dir = EncryptedIdentityStore.defaultConfigDir()
        EncryptedIdentityStore.ensureDirectoryPermissions(dir)
        val logFile = File(dir, "crash.log")
        EncryptedIdentityStore.atomicWriteText(logFile, entry)
    }
}

/**
 * Audit M5: never write diagnostics or device identifiers to world-writable `/tmp`.
 * Status is written atomically with 0600 permissions inside the 0700 user config dir.
 */
private fun writePrivateStatusFile(content: String) {
    runCatching {
        val dir = EncryptedIdentityStore.defaultConfigDir()
        EncryptedIdentityStore.ensureDirectoryPermissions(dir)
        EncryptedIdentityStore.atomicWriteText(File(dir, "smartconnect-status.txt"), content)
    }
}

/** AWT multi-file chooser → opaque handle (`File` or `List<File>`) for the shared UI. */
private fun pickFile(onPicked: (Any?) -> Unit) {
    val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Send files", java.awt.FileDialog.LOAD)
    dialog.isMultipleMode = true
    dialog.isVisible = true
    val selected = dialog.files?.toList().orEmpty()
    dialog.dispose()
    val payload: Any? = when (selected.size) {
        0 -> null
        1 -> selected.first()
        else -> selected
    }
    onPicked(payload)
}
