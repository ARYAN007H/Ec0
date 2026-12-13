/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * The full-suite app shell: five sections (Home, Transfers, Files, Continuity,
 * Settings) over one shared Monochrome Studio implementation.
 *   - Desktop: 224dp Linear/Raycast Studio Sidebar with persistent Ctrl+K search
 *     trigger, clean single-line navigation rows, and Live Paired Device Footer.
 *   - Android: edge-to-edge safe inset handling (`statusBarsPadding` + bottom
 *     `NavigationBar`) so headers never collide with the system status bar.
 *   - Global status toast feedback visible across every tab.
 */
package ec0.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import ec0.ui.models.ConnectedPeerSummary
import ec0.ui.models.PeerLinkState
import ec0.ui.models.TransferState
import ec0.ui.models.UiBridge
import ec0.ui.panels.HomePanel
import ec0.ui.panels.OnboardingPanel
import ec0.ui.panels.SettingsPanel
import ec0.ui.panels.SharePanel
import ec0.ui.panels.SyncPanel
import ec0.ui.panels.TransfersPanel
import ec0.ui.theme.Ec0Motion
import ec0.ui.theme.Ec0Seed
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.Ec0Theme
import ec0.ui.theme.LocalReducedMotion
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.ClipboardArrivalToast
import ec0.ui.widgets.CommandPaletteOverlay
import ec0.ui.widgets.FloatingHandoffDockPill
import ec0.ui.widgets.FloatingOtpSnifferPill
import ec0.ui.widgets.InstantScreenshotPreviewCard
import ec0.ui.widgets.LiveCallContinuityHud
import ec0.ui.widgets.MirrorViewportOverlay
import ec0.ui.widgets.PendingCaptureStatusPill
import ec0.ui.widgets.UniversalControlEdgeHud
import kotlinx.coroutines.delay

enum class Section(val label: String, val icon: ImageVector, val shortcutHint: String) {
    HOME("Home", Icons.Filled.Home, "1"),
    FILES("Files", Icons.Filled.Folder, "2"),
    MORE("More", Icons.Filled.Tune, "3"),
    SETTINGS("Settings", Icons.Filled.Settings, "4"),
}

/**
 * Root shell. [pickFile] delegates to the platform picker; the host calls
 * back into [UiBridge.sendFile] with an opaque handle.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Ec0App(
    bridge: UiBridge,
    pickFile: (onPicked: (Any?) -> Unit) -> Unit,
    compact: Boolean,
    dynamicColorScheme: ColorScheme? = null,
) {
    val settings by bridge.settings.collectAsState()
    val transfers by bridge.transfers.collectAsState()
    val peerLink by bridge.peerLink.collectAsState()
    val dragOver by bridge.isDragOverWindow.collectAsState()
    val connectedPeers by bridge.connectedPeers.collectAsState()
    val dark = settings.darkTheme
    val systemDark = isSystemInDarkTheme()
    val trustedPeerCount by bridge.trustedPeerCount.collectAsState()
    val pairingQrAvailable = bridge.pairingQr.collectAsState().value != null
    val clipboardToast by bridge.clipboardToast.collectAsState()
    val statusBanner by bridge.statusBanner.collectAsState()
    val embeddedMirrorFrame by bridge.embeddedMirrorFrame.collectAsState()
    val embeddedMirrorActive by bridge.embeddedMirrorActive.collectAsState()
    val mirrorPoppedOut by bridge.mirrorPoppedOut.collectAsState()
    val mirrorRunning by bridge.mirrorRunning.collectAsState()
    val activeCalls by bridge.activeCalls.collectAsState()
    val callAudioOnPc by bridge.callAudioOnPc.collectAsState()
    val commandPaletteTrigger by bridge.commandPaletteTrigger.collectAsState()
    val universalControlHud by bridge.universalControlHud.collectAsState()
    val pendingOtpUi by bridge.pendingOtpUi.collectAsState()
    val pendingCaptureMode by bridge.pendingCaptureMode.collectAsState()
    val activeBrowserTabHandoff by bridge.activeBrowserTabHandoff.collectAsState()
    val remoteHandoffUrl by bridge.remoteHandoffUrl.collectAsState()
    val screenshotPreview by bridge.screenshotPreview.collectAsState()
    var onboardingDismissed by remember { mutableStateOf(false) }
    var paletteOpen by remember { mutableStateOf(false) }

    // Global transient status toast visible across ALL sections (auto-dismisses after 4.5s
    // and clears backing StateFlow so stale notices never replay on Activity/window resume).
    var visibleStatusToast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(statusBanner) {
        val msg = statusBanner?.takeIf { it.isNotBlank() }
        visibleStatusToast = msg
        if (msg != null) {
            delay(4_500L)
            if (visibleStatusToast == msg) {
                visibleStatusToast = null
                bridge.clearStatusBanner()
            }
        }
    }

    LaunchedEffect(commandPaletteTrigger) {
        if (commandPaletteTrigger > 0L) {
            paletteOpen = true
        }
    }

    val activeTransferCount = transfers.count {
        it.state == TransferState.RUNNING || it.state == TransferState.PENDING
    }
    val showOnboarding = trustedPeerCount == 0 && pairingQrAvailable && !onboardingDismissed

    Ec0Theme(
        dark = dark ?: systemDark,
        seed = Ec0Seed.fromId(settings.themeSeed),
        dynamicColorScheme = if (settings.dynamicColor) dynamicColorScheme else null,
    ) {
        var section by remember { mutableStateOf(Section.HOME) }

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val mod = event.isCtrlPressed || event.isMetaPressed
                    when {
                        mod && event.key == Key.K -> {
                            paletteOpen = !paletteOpen
                            true
                        }
                        event.key == Key.Escape && universalControlHud.active -> {
                            bridge.returnUniversalControlCursor()
                            true
                        }
                        event.key == Key.Escape && paletteOpen -> {
                            paletteOpen = false
                            true
                        }
                        event.key == Key.Escape && (embeddedMirrorActive || embeddedMirrorFrame != null) -> {
                            bridge.stopScreenMirror()
                            true
                        }
                        mod && !event.isShiftPressed && event.key == Key.One -> {
                            section = Section.HOME; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Two -> {
                            section = Section.FILES; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Three -> {
                            section = Section.MORE; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Four -> {
                            section = Section.SETTINGS; true
                        }
                        mod && event.isShiftPressed && event.key == Key.M -> {
                            if (mirrorRunning || embeddedMirrorActive || embeddedMirrorFrame != null) bridge.stopScreenMirror() else bridge.startScreenMirror()
                            true
                        }
                        mod && event.isShiftPressed && event.key == Key.V -> {
                            bridge.pushClipboardNow()
                            true
                        }
                        mod && event.isShiftPressed && event.key == Key.P -> {
                            bridge.updateSettings { it.copy(powerUserMode = !it.powerUserMode) }
                            true
                        }
                        else -> false
                    }
                },
            color = MaterialTheme.colorScheme.surface,
        ) {
            Box(Modifier.fillMaxSize()) {
                if (compact) {
                    Column(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .statusBarsPadding(),
                        ) {
                            if (showOnboarding && section == Section.HOME) {
                                OnboardingPanel(
                                    bridge,
                                    onExploreUnpaired = { onboardingDismissed = true },
                                    compact = true,
                                )
                            } else {
                                SectionContent(section, bridge, pickFile, compact = true)
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 0.dp,
                        ) {
                            Section.entries.forEach { s ->
                                NavigationBarItem(
                                    selected = section == s,
                                    onClick = { section = s },
                                    icon = { SectionIcon(s, activeTransferCount) },
                                    label = {
                                        Text(
                                            s.label,
                                            maxLines = 1,
                                            softWrap = false,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    },
                                )
                            }
                        }
                    }
                } else {
                    Row(Modifier.fillMaxSize()) {
                        DesktopStudioSidebar(
                            section = section,
                            onSelect = { section = it },
                            activeTransferCount = activeTransferCount,
                            peerLink = peerLink,
                            primaryPeer = connectedPeers.firstOrNull { it.connected } ?: connectedPeers.firstOrNull(),
                            powerUserMode = settings.powerUserMode,
                            onOpenPalette = { paletteOpen = true },
                        )
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Box(Modifier.fillMaxSize().weight(1f)) {
                            if (showOnboarding && section == Section.HOME) {
                                OnboardingPanel(
                                    bridge,
                                    onExploreUnpaired = { onboardingDismissed = true },
                                    compact = false,
                                )
                            } else {
                                SectionContent(section, bridge, pickFile, compact = false)
                            }
                        }
                    }
                }

                // Full-window AirDrop drag-and-drop overlay (desktop)
                AnimatedVisibility(
                    visible = dragOver,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    val targetAlias = connectedPeers.firstOrNull { it.connected }?.alias ?: "your paired phone"
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
                            .padding(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = Ec0Shapes.hero,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 48.dp, vertical = 36.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    Icons.Filled.CloudUpload,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(48.dp),
                                )
                                Spacer(Modifier.height(14.dp))
                                Text(
                                    "Drop files to send to $targetAlias",
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    if (settings.powerUserMode) {
                                        "Encrypted ChaCha20-Poly1305 · SHA-256 verified · resumable"
                                    } else {
                                        "Private & encrypted · sends straight over your Wi-Fi"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // Pillar 1: Floating Universal Control Screen-Edge HUD
                AnimatedVisibility(
                    visible = universalControlHud.active,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .then(if (compact) Modifier.statusBarsPadding() else Modifier)
                        .padding(top = 14.dp, start = 16.dp, end = 16.dp),
                ) {
                    UniversalControlEdgeHud(
                        hud = universalControlHud,
                        onReturnCursor = bridge::returnUniversalControlCursor,
                    )
                }

                // Pillar 3: Awaiting Continuity Capture from Phone indicator
                AnimatedVisibility(
                    visible = pendingCaptureMode != null && !universalControlHud.active,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .then(if (compact) Modifier.statusBarsPadding() else Modifier)
                        .padding(top = 14.dp, start = 16.dp, end = 16.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    pendingCaptureMode?.let { mode ->
                        PendingCaptureStatusPill(
                            mode = mode,
                            onCancel = bridge::cancelPhoneCapture,
                        )
                    }
                }

                // Pillar 4: Floating Monochrome Studio Incoming / Active Call Continuity HUD
                val topCall = activeCalls.firstOrNull {
                    it.state.equals("ringing", ignoreCase = true) ||
                        it.state.equals("offhook", ignoreCase = true) ||
                        it.state.equals("active", ignoreCase = true)
                }
                AnimatedVisibility(
                    visible = topCall != null,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .then(if (compact) Modifier.statusBarsPadding() else Modifier)
                        .padding(top = 16.dp, start = 16.dp, end = 16.dp),
                ) {
                    topCall?.let { call ->
                        val isRinging = call.state.equals("ringing", ignoreCase = true)
                        LiveCallContinuityHud(
                            call = call,
                            callAudioOnPc = callAudioOnPc,
                            onAnswer = { bridge.sendCallAction(call.callId, "answer_speaker") },
                            onDeclineOrEnd = { bridge.sendCallAction(call.callId, if (isRinging) "decline" else "end") },
                            onSendQuickSms = { sms -> bridge.sendCallAction(call.callId, "reply_sms", sms) },
                            onToggleCallAudio = bridge::toggleCallAudioHandoff,
                        )
                    }
                }

                // Pillar 2: Floating 2FA / OTP Sniffer Pill (top-end with 60s auto-expiry countdown)
                AnimatedVisibility(
                    visible = pendingOtpUi != null,
                    enter = fadeIn() + slideInHorizontally { it / 2 },
                    exit = fadeOut() + slideOutHorizontally { it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .then(if (compact) Modifier.statusBarsPadding() else Modifier)
                        .padding(top = 16.dp, end = 16.dp, start = 16.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    pendingOtpUi?.let { otp ->
                        FloatingOtpSnifferPill(
                            otp = otp,
                            onCopy = { bridge.copyOtpCode(otp.code) },
                            onAutoType = bridge::autoTypeLatestOtp,
                            onDismiss = bridge::dismissPendingOtp,
                        )
                    }
                }

                // Pillar 6: Floating Browser Tab & Video Timestamp Handoff Pill
                val hasHandoff = activeBrowserTabHandoff != null || !remoteHandoffUrl.isNullOrBlank()
                AnimatedVisibility(
                    visible = hasHandoff && !compact,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 240.dp, bottom = 20.dp, end = 20.dp),
                ) {
                    FloatingHandoffDockPill(
                        tab = activeBrowserTabHandoff,
                        remoteUrl = remoteHandoffUrl,
                        onOpen = {
                            if (activeBrowserTabHandoff != null) bridge.openActiveBrowserTabHandoff()
                            else bridge.openRemoteHandoff()
                        },
                        onDismiss = bridge::dismissBrowserTabHandoff,
                    )
                }

                // Pillar 7: Instant Screenshot / Photo / Sketch Corner Preview Card
                AnimatedVisibility(
                    visible = screenshotPreview != null,
                    enter = fadeIn() + slideInHorizontally { it / 2 },
                    exit = fadeOut() + slideOutHorizontally { it / 2 },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            end = 20.dp,
                            bottom = if (compact) 88.dp else if (clipboardToast != null || visibleStatusToast != null) 76.dp else 20.dp,
                        ),
                ) {
                    screenshotPreview?.let { preview ->
                        InstantScreenshotPreviewCard(
                            preview = preview,
                            onCopy = bridge::copyScreenshotPreview,
                            onSave = bridge::saveScreenshotPreview,
                            onDismiss = bridge::dismissScreenshotPreview,
                        )
                    }
                }

                // Global transient status toast — guarantees immediate feedback on every tab
                AnimatedVisibility(
                    visible = visibleStatusToast != null && clipboardToast == null,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier
                        .align(if (compact) Alignment.BottomCenter else Alignment.BottomEnd)
                        .padding(
                            start = 20.dp,
                            end = 20.dp,
                            bottom = if (compact) 88.dp else 20.dp,
                        )
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    visibleStatusToast?.let { msg ->
                        Surface(
                            shape = Ec0Shapes.tile,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            shadowElevation = 8.dp,
                            modifier = Modifier.widthIn(max = 460.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            ) {
                                Icon(
                                    Icons.Filled.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                IconButton(
                                    onClick = {
                                        visibleStatusToast = null
                                        bridge.clearStatusBanner()
                                    },
                                    modifier = Modifier.size(if (compact) 44.dp else 32.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "Dismiss",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Feature #12: Non-intrusive Clipboard Arrival Toast with 1-click Undo
                AnimatedVisibility(
                    visible = clipboardToast != null,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier
                        .align(if (compact) Alignment.BottomCenter else Alignment.BottomEnd)
                        .padding(
                            start = 20.dp,
                            end = 20.dp,
                            bottom = if (compact) 88.dp else 20.dp,
                        )
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    clipboardToast?.let { toast ->
                        ClipboardArrivalToast(
                            toast = toast,
                            onUndo = bridge::undoLastRemoteClipboard,
                            onDismiss = bridge::dismissClipboardToast,
                        )
                    }
                }

                // Embedded Zero-ADB interactive Mirror Viewport (docked unless popped out into standalone Window)
                if ((embeddedMirrorActive || embeddedMirrorFrame != null) && !mirrorPoppedOut) {
                    MirrorViewportOverlay(
                        bridge = bridge,
                        onStop = bridge::stopScreenMirror,
                    )
                }

                // Feature #9: Spotlight-style Quick Command Palette
                if (paletteOpen) {
                    CommandPaletteOverlay(
                        bridge = bridge,
                        onDismiss = { paletteOpen = false },
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopStudioSidebar(
    section: Section,
    onSelect: (Section) -> Unit,
    activeTransferCount: Int,
    peerLink: PeerLinkState?,
    primaryPeer: ConnectedPeerSummary?,
    powerUserMode: Boolean,
    onOpenPalette: () -> Unit,
) {
    val connected = peerLink?.connected == true
    Column(
        modifier = Modifier
            .width(240.dp)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 14.dp, vertical = 18.dp),
    ) {
        // Single-element architectural wordmark + real connection state
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        ) {
            Text(
                "ec0",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(
                            if (connected) ec0Colors().success else MaterialTheme.colorScheme.outline,
                            CircleShape,
                        ),
                )
                Text(
                    if (connected) (peerLink?.transport ?: "Connected") else "Ready to connect",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Quick Command trigger (hairline surface, unboxed shortcut text)
        Surface(
            onClick = onOpenPalette,
            shape = Ec0Shapes.tile,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = "Command Palette",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Search actions…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    "Ctrl+K",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Clean single-line navigation items — zero decorative dots
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Section.entries.forEach { item ->
                val selected = section == item
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(Ec0Shapes.tile)
                        .background(
                            if (selected) MaterialTheme.colorScheme.surfaceContainerHigh
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                        )
                        .clickable { onSelect(item) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Icon(
                        item.icon,
                        contentDescription = item.label,
                        tint = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        item.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.weight(1f),
                    )
                    if (item == Section.FILES && activeTransferCount > 0) {
                        Text(
                            activeTransferCount.toString(),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))

        // Live Paired Device Status Footer
        if (primaryPeer != null) {
            Surface(
                shape = Ec0Shapes.tile,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, Ec0Shapes.chip),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.PhoneAndroid,
                            contentDescription = null,
                            tint = if (primaryPeer.connected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            primaryPeer.alias,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .background(
                                        if (primaryPeer.connected) ec0Colors().success else MaterialTheme.colorScheme.outline,
                                        CircleShape,
                                    ),
                            )
                            Text(
                                buildString {
                                    append(if (primaryPeer.connected) "Connected" else "Offline")
                                    if (powerUserMode && primaryPeer.connected && primaryPeer.postQuantumActive) append(" · PQ")
                                    primaryPeer.batteryPct?.let { append(" · $it%") }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (primaryPeer.batteryPct != null) {
                                Icon(
                                    if (primaryPeer.isCharging) Icons.Filled.BatteryChargingFull else Icons.Filled.BatteryStd,
                                    contentDescription = null,
                                    tint = if (primaryPeer.isCharging) ec0Colors().success else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionIcon(section: Section, activeTransferCount: Int) {
    if (section == Section.FILES && activeTransferCount > 0) {
        BadgedBox(badge = { Badge { Text(activeTransferCount.toString()) } }) {
            Icon(section.icon, contentDescription = section.label)
        }
    } else {
        Icon(section.icon, contentDescription = section.label)
    }
}

@Composable
private fun SectionContent(
    section: Section,
    bridge: UiBridge,
    pickFile: (onPicked: (Any?) -> Unit) -> Unit,
    compact: Boolean,
) {
    val reducedMotion = LocalReducedMotion.current
    AnimatedContent(
        targetState = section,
        transitionSpec = {
            if (reducedMotion) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                // Non-overlapping fade-out then fade-in prevents double-exposure ghosting on tab switches.
                fadeIn(animationSpec = tween(durationMillis = 120, delayMillis = 60))
                    .togetherWith(fadeOut(animationSpec = tween(durationMillis = 60)))
            }
        },
        label = "section",
    ) { s ->
        when (s) {
            Section.HOME -> HomePanel(bridge, pickFile, compact)
            Section.FILES -> SharePanel(bridge, pickFile, compact)
            Section.MORE -> SyncPanel(bridge)
            Section.SETTINGS -> SettingsPanel(bridge)
        }
    }
}
