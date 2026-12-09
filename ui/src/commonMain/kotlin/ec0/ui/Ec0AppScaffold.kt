/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * The full-suite app shell: five sections (Home, Transfers, Share, Sync,
 * Settings) over one shared M3 Expressive implementation. Rail on wide screens,
 * bottom bar on phones — same components, same spring motion, same product.
 */
package ec0.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Sync
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.HeadsetMic
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

enum class Section(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Filled.Home),
    TRANSFERS("Transfers", Icons.Filled.SwapHoriz),
    SHARE("Files", Icons.Filled.Share),
    SYNC("Continuity", Icons.Filled.Sync),
    SETTINGS("Settings", Icons.Filled.Settings),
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
    val embeddedMirrorFrame by bridge.embeddedMirrorFrame.collectAsState()
    val mirrorRunning by bridge.mirrorRunning.collectAsState()
    val activeCalls by bridge.activeCalls.collectAsState()
    val callAudioOnPc by bridge.callAudioOnPc.collectAsState()
    val commandPaletteTrigger by bridge.commandPaletteTrigger.collectAsState()
    var onboardingDismissed by remember { mutableStateOf(false) }
    var paletteOpen by remember { mutableStateOf(false) }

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
                    Column {
                        Box(Modifier.fillMaxWidth().weight(1f)) {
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
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                            Section.entries.forEach { s ->
                                NavigationBarItem(
                                    selected = section == s,
                                    onClick = { section = s },
                                    icon = { SectionIcon(s, activeTransferCount) },
                                    label = { Text(s.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                    }
                } else {
                    Row {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            header = {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    RailBrand(connected = peerLink?.connected == true)
                                    FloatingActionButton(
                                        onClick = { paletteOpen = true },
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                        shape = Ec0Shapes.tile,
                                        modifier = Modifier.size(38.dp),
                                    ) {
                                        Icon(Icons.Filled.Search, contentDescription = "Command Palette (Ctrl+K)", modifier = Modifier.size(18.dp))
                                    }
                                }
                            },
                        ) {
                            Spacer(Modifier.height(8.dp))
                            Section.entries.forEach { s ->
                                NavigationRailItem(
                                    selected = section == s,
                                    onClick = { section = s },
                                    icon = { SectionIcon(s, activeTransferCount) },
                                    label = { Text(s.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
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

                // Full-window M3 Expressive AirDrop drag-and-drop overlay (desktop)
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
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.86f))
                            .padding(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = Ec0Shapes.hero,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 48.dp, vertical = 36.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    Icons.Filled.CloudUpload,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(56.dp),
                                )
                                Spacer(Modifier.height(14.dp))
                                Text(
                                    "Drop files to send to $targetAlias",
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "Encrypted ChaCha20-Poly1305 · SHA-256 verified · resumable",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.82f),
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

                // Feature #12: Non-intrusive Clipboard Arrival Toast with 1-click Undo
                clipboardToast?.let { toast ->
                    ClipboardArrivalToast(
                        toast = toast,
                        onUndo = bridge::undoLastRemoteClipboard,
                        onDismiss = bridge::dismissClipboardToast,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(20.dp),
                    )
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
private fun RailBrand(connected: Boolean) {
    Column(
        modifier = Modifier.padding(top = 18.dp, bottom = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = Ec0Shapes.tile,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "ec0",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(
                    if (connected) ec0Colors().success else MaterialTheme.colorScheme.outlineVariant,
                    CircleShape,
                ),
        )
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
            Section.SHARE -> SharePanel(bridge, pickFile)
            Section.SYNC -> SyncPanel(bridge)
            Section.SETTINGS -> SettingsPanel(bridge)
        }
    }
}
