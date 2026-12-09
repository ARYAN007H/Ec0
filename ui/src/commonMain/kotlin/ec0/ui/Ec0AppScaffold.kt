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
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.HeadsetMic
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.ClipboardArrivalToast
import ec0.ui.widgets.CommandPaletteOverlay
import ec0.ui.widgets.MirrorViewportOverlay
import kotlinx.coroutines.delay

enum class Section(val label: String, val icon: ImageVector, val shortcutHint: String) {
    HOME("Home", Icons.Filled.Home, "1"),
    TRANSFERS("Transfers", Icons.Filled.SwapHoriz, "2"),
    SHARE("Files", Icons.Filled.Folder, "3"),
    SYNC("Continuity", Icons.Filled.Sync, "4"),
    SETTINGS("Settings", Icons.Filled.Settings, "5"),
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
    val mirrorRunning by bridge.mirrorRunning.collectAsState()
    val activeCalls by bridge.activeCalls.collectAsState()
    val callAudioOnPc by bridge.callAudioOnPc.collectAsState()
    val commandPaletteTrigger by bridge.commandPaletteTrigger.collectAsState()
    var onboardingDismissed by remember { mutableStateOf(false) }
    var paletteOpen by remember { mutableStateOf(false) }

    // Global transient status toast visible across ALL sections (auto-dismisses after 4.5s)
    var visibleStatusToast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(statusBanner) {
        val msg = statusBanner?.takeIf { it.isNotBlank() }
        visibleStatusToast = msg
        if (msg != null) {
            delay(4_500L)
            if (visibleStatusToast == msg) {
                visibleStatusToast = null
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
                        event.key == Key.Escape && paletteOpen -> {
                            paletteOpen = false
                            true
                        }
                        event.key == Key.Escape && embeddedMirrorFrame != null -> {
                            bridge.stopScreenMirror()
                            true
                        }
                        mod && !event.isShiftPressed && event.key == Key.One -> {
                            section = Section.HOME; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Two -> {
                            section = Section.TRANSFERS; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Three -> {
                            section = Section.SHARE; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Four -> {
                            section = Section.SYNC; true
                        }
                        mod && !event.isShiftPressed && event.key == Key.Five -> {
                            section = Section.SETTINGS; true
                        }
                        mod && event.isShiftPressed && event.key == Key.M -> {
                            if (mirrorRunning || embeddedMirrorFrame != null) bridge.stopScreenMirror() else bridge.startScreenMirror()
                            true
                        }
                        mod && event.isShiftPressed && event.key == Key.V -> {
                            bridge.pushClipboardNow()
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
                                    "Encrypted ChaCha20-Poly1305 · SHA-256 verified · resumable",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // Floating Apple-style Incoming / Active Call Banner Overlay
                val topCall = activeCalls.firstOrNull {
                    it.state.equals("ringing", ignoreCase = true) ||
                        it.state.equals("offhook", ignoreCase = true) ||
                        it.state.equals("active", ignoreCase = true)
                }
                if (topCall != null) {
                    val isRinging = topCall.state.equals("ringing", ignoreCase = true)
                    Surface(
                        shape = Ec0Shapes.card,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        border = BorderStroke(1.dp, if (isRinging) ec0Colors().success else MaterialTheme.colorScheme.outline),
                        shadowElevation = 10.dp,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .then(if (compact) Modifier.statusBarsPadding() else Modifier)
                            .padding(top = 16.dp, start = 16.dp, end = 16.dp)
                            .widthIn(max = 540.dp)
                            .fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .background(ec0Colors().success.copy(alpha = 0.16f), CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.Filled.Call,
                                        contentDescription = null,
                                        tint = ec0Colors().success,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        topCall.callerName.ifBlank { topCall.phoneNumber.ifBlank { "Incoming Call" } },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        buildString {
                                            append(if (isRinging) "Incoming phone call" else "Call active on phone")
                                            if (topCall.phoneNumber.isNotBlank()) append(" · ${topCall.phoneNumber}")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isRinging) {
                                    Button(
                                        onClick = { bridge.sendCallAction(topCall.callId, "answer_speaker") },
                                        colors = ButtonDefaults.buttonColors(containerColor = ec0Colors().success),
                                        shape = Ec0Shapes.pill,
                                    ) {
                                        Icon(Icons.Filled.Call, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Answer", maxLines = 1, softWrap = false)
                                    }
                                    FilledTonalButton(
                                        onClick = {
                                            bridge.sendCallAction(
                                                topCall.callId,
                                                "reply_sms",
                                                "I'll call you right back.",
                                            )
                                        },
                                        shape = Ec0Shapes.pill,
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.Message, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("SMS Reply", maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    FilledTonalButton(
                                        onClick = bridge::toggleCallAudioHandoff,
                                        shape = Ec0Shapes.pill,
                                    ) {
                                        Icon(Icons.Filled.HeadsetMic, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(if (callAudioOnPc) "Audio: PC" else "Route to PC", maxLines = 1, softWrap = false)
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = { bridge.sendCallAction(topCall.callId, if (isRinging) "decline" else "end") },
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                ) {
                                    Icon(Icons.Filled.CallEnd, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (isRinging) "Decline" else "End", maxLines = 1, softWrap = false)
                                }
                            }
                        }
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
                        ),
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
                                    onClick = { visibleStatusToast = null },
                                    modifier = Modifier.size(26.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "Dismiss",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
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
                        ),
                ) {
                    clipboardToast?.let { toast ->
                        ClipboardArrivalToast(
                            toast = toast,
                            onUndo = bridge::undoLastRemoteClipboard,
                            onDismiss = bridge::dismissClipboardToast,
                        )
                    }
                }

                // Embedded Zero-ADB interactive Mirror Viewport
                if (embeddedMirrorFrame != null) {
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
    onOpenPalette: () -> Unit,
) {
    val connected = peerLink?.connected == true
    Column(
        modifier = Modifier
            .width(224.dp)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 12.dp, vertical = 16.dp),
    ) {
        // Wordmark + live status dot
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        ) {
            Surface(
                shape = Ec0Shapes.chip,
                color = MaterialTheme.colorScheme.primary,
            ) {
                Text(
                    "ec0",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Continuity",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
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
                        if (connected) (peerLink?.transport ?: "Connected") else "Searching…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Raycast / Linear Quick Command trigger bar
        Surface(
            onClick = onOpenPalette,
            shape = Ec0Shapes.chip,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = "Command Palette",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Commands…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Surface(
                    shape = Ec0Shapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        "Ctrl+K",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Clean Linear-style single-line navigation items
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Section.entries.forEach { item ->
                val selected = section == item
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(Ec0Shapes.chip)
                        .background(
                            if (selected) MaterialTheme.colorScheme.surfaceContainerHigh
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                        )
                        .clickable { onSelect(item) }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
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
                    if (item == Section.TRANSFERS && activeTransferCount > 0) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                        ) {
                            Text(
                                activeTransferCount.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                            )
                        }
                    } else if (selected) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape),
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
                                    append(if (primaryPeer.connected) "Online" else "Offline")
                                    if (primaryPeer.connected && primaryPeer.postQuantumActive) append(" · PQ")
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
    if (section == Section.TRANSFERS && activeTransferCount > 0) {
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
    AnimatedContent(
        targetState = section,
        transitionSpec = {
            val forward = targetState.ordinal >= initialState.ordinal
            val slideSpec = Ec0Motion.snappy<IntOffset>()
            val fadeSpec = Ec0Motion.snappy<Float>()
            (slideInHorizontally(slideSpec) { if (forward) it / 8 else -it / 8 } + fadeIn(fadeSpec))
                .togetherWith(
                    slideOutHorizontally(slideSpec) { if (forward) -it / 8 else it / 8 } + fadeOut(fadeSpec),
                )
        },
        label = "section",
    ) { s ->
        when (s) {
            Section.HOME -> HomePanel(bridge, pickFile, compact)
            Section.TRANSFERS -> TransfersPanel(bridge)
            Section.SHARE -> SharePanel(bridge, pickFile, compact)
            Section.SYNC -> SyncPanel(bridge)
            Section.SETTINGS -> SettingsPanel(bridge)
        }
    }
}
