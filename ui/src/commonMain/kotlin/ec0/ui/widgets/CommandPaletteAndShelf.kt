/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Feature #9: Spotlight-style Quick Command Palette (`Ctrl+K` / Search button).
 * Feature #12: Searchable 20-item Encrypted Clipboard Shelf + Arrival Undo Toast.
 */
package ec0.ui.widgets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.ClipboardToastUi
import ec0.ui.models.UiBridge
import ec0.ui.theme.Ec0Shapes

private fun fuzzyScoreCommand(query: String, title: String, subtitle: String, keywords: String): Int {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return 1
    fun scoreField(text: String, weight: Int): Int {
        if (text.isEmpty()) return -1
        if (text == q) return 500 * weight
        if (text.startsWith(q)) return (360 + q.length * 4) * weight
        val idx = text.indexOf(q)
        if (idx >= 0) {
            val boundary = if (idx == 0 || !text[idx - 1].isLetterOrDigit()) 60 else 20
            return (240 + boundary - idx.coerceAtMost(40)) * weight
        }
        var qi = 0
        var score = 0
        var consecutive = 0
        for (ti in text.indices) {
            if (qi >= q.length) break
            if (text[ti] == q[qi]) {
                consecutive++
                val isBoundary = ti == 0 || !text[ti - 1].isLetterOrDigit()
                score += 8 + (consecutive * 4) + if (isBoundary) 12 else 0
                qi++
            } else {
                consecutive = 0
            }
        }
        return if (qi == q.length) (score - (text.length / 4)).coerceIn(1, 180) * weight else -1
    }
    return maxOf(
        scoreField(title.lowercase(), 3),
        scoreField(keywords.lowercase(), 2),
        scoreField(subtitle.lowercase(), 1),
    )
}

private data class PaletteAction(
    val id: String,
    val title: String,
    val subtitle: String,
    val keywords: String,
    val shortcut: String = "",
    val run: () -> Unit,
)

@Composable
fun CommandPaletteOverlay(
    bridge: UiBridge,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selectedIdx by remember { mutableIntStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    val focusMode by bridge.focusMode.collectAsState()
    val phoneApps by bridge.phoneApps.collectAsState()
    val settings by bridge.settings.collectAsState()
    val ucHud by bridge.universalControlHud.collectAsState()

    val actions = remember(bridge, focusMode, phoneApps, settings.virtualDisplayPreset, settings.mirrorTurnScreenOff, settings.powerUserMode, ucHud.active) {
        buildList {
            if (ucHud.active) {
                add(
                    PaletteAction(
                        id = "uc_return",
                        title = "Return Universal Control Cursor to Desktop",
                        subtitle = "Release remote phone pointer immediately",
                        keywords = "universal control cursor mouse return escape",
                        shortcut = "Esc",
                        run = { bridge.returnUniversalControlCursor() },
                    ),
                )
            }
            add(
                PaletteAction(
                    id = "mirror",
                    title = "Start Phone Screen Mirror",
                    subtitle = "Zero-ADB instant mirror or automatic Wireless/USB ADB interactive stream",
                    keywords = "mirror scrcpy screen phone display cast",
                    shortcut = "Ctrl+Shift+M",
                    run = { bridge.startScreenMirror() },
                ),
            )
            add(
                PaletteAction(
                    id = "webcam",
                    title = "Start Continuity Camera",
                    subtitle = "Stream paired phone camera as 1080p Linux webcam & virtual mic",
                    keywords = "camera webcam video mic continuity obs",
                    run = { bridge.startCamera() },
                ),
            )
            add(
                PaletteAction(
                    id = "biometric_unlock",
                    title = "Unlock Desktop with Phone Biometrics",
                    subtitle = "Verify fingerprint on paired phone over post-quantum signed challenge",
                    keywords = "unlock biometric fingerprint security lock hardware key",
                    run = { bridge.requestBiometricDesktopUnlock() },
                ),
            )
            add(
                PaletteAction(
                    id = "capture_photo",
                    title = "Take Photo from Phone",
                    subtitle = "Open phone camera and copy captured photo straight to desktop",
                    keywords = "photo camera capture insert phone",
                    run = { bridge.requestPhoneCapture("photo") },
                ),
            )
            add(
                PaletteAction(
                    id = "capture_scan",
                    title = "Scan Document from Phone",
                    subtitle = "High-contrast document capture from paired Android phone",
                    keywords = "scan document pdf paper capture insert phone",
                    run = { bridge.requestPhoneCapture("document_scan") },
                ),
            )
            add(
                PaletteAction(
                    id = "capture_sketch",
                    title = "Insert Sketch from Phone",
                    subtitle = "Draw with finger or stylus on phone and insert PNG onto desktop",
                    keywords = "sketch draw pad stylus whiteboard capture insert",
                    run = { bridge.requestPhoneCapture("sketch") },
                ),
            )
            add(
                PaletteAction(
                    id = "open_phone_drive",
                    title = "Open Phone Drive in File Manager",
                    subtitle = "Mount ~/Ec0-Phone and open natively in Nautilus or Dolphin",
                    keywords = "phone drive files folder nautilus dolphin webdav mount",
                    run = { bridge.openPhoneDriveInFileManager() },
                ),
            )
            add(
                PaletteAction(
                    id = "send_clip_url",
                    title = "Send Clipboard URL to Phone",
                    subtitle = "Hand off the https:// link currently in your clipboard to phone browser",
                    keywords = "handoff url link browser tab send clipboard",
                    run = { bridge.sendCurrentClipboardUrlToPhone() },
                ),
            )
            add(
                PaletteAction(
                    id = "clipboard",
                    title = "Push Clipboard to Paired Device",
                    subtitle = "Sync current clipboard content over encrypted session immediately",
                    keywords = "clipboard copy paste sync push",
                    shortcut = "Ctrl+Shift+V",
                    run = { bridge.pushClipboardNow() },
                ),
            )
            add(
                PaletteAction(
                    id = "toggle_power_mode",
                    title = if (settings.powerUserMode) "Switch to Simple Mode" else "Enable Power Mode",
                    subtitle = if (settings.powerUserMode) "Hide technical codecs, crypto details, ADB & MCP panels" else "Unlock AI Agents (MCP), crypto inspector, Blind Relay, codecs & ADB",
                    keywords = "power mode simple developer advanced pro normie toggle",
                    shortcut = "Ctrl+Shift+P",
                    run = { bridge.updateSettings { it.copy(powerUserMode = !it.powerUserMode) } },
                ),
            )
            if (bridge.hasDesktopIntegration) {
                add(
                    PaletteAction(
                        id = "copy_mcp_claude",
                        title = "Copy Claude Desktop / Cursor MCP Config",
                        subtitle = "Paste into Claude Desktop or Cursor to control ec0 via Rust ec0-mcp",
                        keywords = "mcp ai agent claude cursor windsurf automation rust config",
                        run = { bridge.copyMcpConfig("claude") },
                    ),
                )
                add(
                    PaletteAction(
                        id = "copy_agent_guide",
                        title = "Copy AI Agent Integration Prompt (AGENTS.md)",
                        subtitle = "Give any AI agent full multi-device continuity instructions",
                        keywords = "mcp ai agent prompt guide instructions claude codex",
                        run = { bridge.copyAgentIntegrationGuide() },
                    ),
                )
            }
            add(
                PaletteAction(
                    id = "audio_sink",
                    title = "Toggle Phone-to-PC Audio Sink",
                    subtitle = "Stream 48 kHz phone audio into Linux PipeWire speakers",
                    keywords = "audio sound speaker pipewire sink media",
                    run = { bridge.togglePhoneAudioSink() },
                ),
            )
            add(
                PaletteAction(
                    id = "wireless_mic",
                    title = "Toggle Wireless PipeWire Virtual Mic",
                    subtitle = "Route paired phone microphone into Linux PipeWire",
                    keywords = "mic microphone wireless audio pipewire voice",
                    run = { bridge.toggleVirtualMic() },
                ),
            )
            add(
                PaletteAction(
                    id = "hotspot",
                    title = "Connect Phone Instant Hotspot",
                    subtitle = "Join paired phone hotspot via NetworkManager or USB tethering",
                    keywords = "hotspot wifi tether internet network nmcli",
                    run = { bridge.joinPhoneHotspot() },
                ),
            )
            add(
                PaletteAction(
                    id = "focus",
                    title = if (focusMode == "dnd") "Disable Focus / Do Not Disturb" else "Enable Focus / Do Not Disturb",
                    subtitle = "Sync Focus mode across desktop and paired Android phone",
                    keywords = "focus dnd quiet silent notifications",
                    run = { bridge.setFocusMode(if (focusMode == "dnd") "off" else "dnd") },
                ),
            )
            add(
                PaletteAction(
                    id = "pqc_rekey",
                    title = "Rotate Session Keys Now (Forward Secrecy)",
                    subtitle = "Advance AEAD encryption ratchet epoch over active ML-KEM-768 link",
                    keywords = "rotate rekey security quantum pqc encryption key forward secrecy",
                    run = { bridge.rotateSessionKeysNow() },
                ),
            )
            add(
                PaletteAction(
                    id = "copy_sas",
                    title = "Copy Post-Quantum Safety Number",
                    subtitle = "Copy 16-digit session verification code to confirm zero-MITM link",
                    keywords = "safety number sas verify quantum pqc fingerprint security",
                    run = { bridge.copySafetyNumber() },
                ),
            )
            add(
                PaletteAction(
                    id = "usb",
                    title = "Toggle USB-C Direct Link",
                    subtitle = "Establish zero-Wi-Fi gigabit ADB tunnel over USB-C",
                    keywords = "usb cable tunnel direct adb gigabit",
                    run = { bridge.toggleUsbTunnel() },
                ),
            )
            add(
                PaletteAction(
                    id = "webdav",
                    title = "Mount / Unmount Phone Storage (WebDAV)",
                    subtitle = "Loopback authenticated WebDAV mount for Dolphin and Nautilus",
                    keywords = "mount vfs webdav phone storage files",
                    run = { bridge.toggleWebDavPhoneMount() },
                ),
            )
            add(
                PaletteAction(
                    id = "ring",
                    title = "Find My Phone (Ring Siren)",
                    subtitle = "Play full-volume chime on paired Android device even in DND",
                    keywords = "find ring locate siren alarm",
                    run = { bridge.triggerFindMyPhone(true) },
                ),
            )
            add(
                PaletteAction(
                    id = "clear_transfers",
                    title = "Clear Finished Transfers",
                    subtitle = "Remove completed, failed, and cancelled items from transfer history",
                    keywords = "clear clean transfers history queue",
                    run = { bridge.clearFinishedTransfers() },
                ),
            )
            add(
                PaletteAction(
                    id = "diagnose",
                    title = "Run System Health Diagnostics",
                    subtitle = "Check mDNS, uinput, PipeWire, v4l2loopback, keystore",
                    keywords = "doctor health diagnose fix bundle",
                    run = { bridge.runHealthDiagnostics() },
                ),
            )
            add(
                PaletteAction(
                    id = "bundle",
                    title = "Export PII-Redacted Support Bundle",
                    subtitle = "Write scrubbed diagnostics JSON to ~/.config/ec0/diagnostics",
                    keywords = "export support logs redact privacy",
                    run = { bridge.exportRedactedSupportBundle() },
                ),
            )
            // Dynamically surface advertised phone apps for 1-keystroke Single-App Virtual Display launch
            phoneApps.distinctBy { it.packageName }.take(40).forEach { app ->
                add(
                    PaletteAction(
                        id = "app_${app.packageName}",
                        title = "Launch ${app.label}",
                        subtitle = "Single-App Virtual Display (${settings.virtualDisplayPreset}) · ${app.packageName}",
                        keywords = "app launch phone virtual display ${app.label} ${app.packageName}",
                        run = {
                            bridge.launchPhoneAppWithPreset(
                                packageName = app.packageName,
                                preset = settings.virtualDisplayPreset,
                                turnScreenOff = settings.mirrorTurnScreenOff,
                            )
                        },
                    ),
                )
            }
        }
    }

    val filtered = remember(query, actions) {
        val q = query.trim()
        if (q.isEmpty()) {
            actions
        } else {
            actions.mapNotNull { action ->
                val s = fuzzyScoreCommand(q, action.title, action.subtitle, action.keywords)
                if (s > 0) action to s else null
            }.sortedByDescending { it.second }.map { it.first }
        }
    }
    val visible = filtered.take(8)

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    LaunchedEffect(query) {
        selectedIdx = 0
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f))
            .clickable { onDismiss() }
            .padding(24.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            shape = Ec0Shapes.card,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 12.dp,
            modifier = Modifier
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .padding(top = 36.dp)
                .clickable(enabled = false) {},
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Search, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Quick Command Palette",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "↑↓ Navigate · Enter Run · Esc",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Close command palette")
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Fuzzy search (e.g. 'mir', 'cam', 'hot', 'dnd', 'webdav')…") },
                    singleLine = true,
                    shape = Ec0Shapes.chip,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.Escape -> {
                                    onDismiss(); true
                                }
                                Key.DirectionDown -> {
                                    if (visible.isNotEmpty()) selectedIdx = (selectedIdx + 1) % visible.size
                                    true
                                }
                                Key.DirectionUp -> {
                                    if (visible.isNotEmpty()) selectedIdx = (selectedIdx - 1 + visible.size) % visible.size
                                    true
                                }
                                Key.Enter -> {
                                    visible.getOrNull(selectedIdx)?.let {
                                        it.run()
                                        onDismiss()
                                    }
                                    true
                                }
                                else -> false
                            }
                        },
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    visible.forEachIndexed { idx, action ->
                        val isSelected = idx == selectedIdx
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(Ec0Shapes.tile)
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.surfaceContainerHighest
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                )
                                .clickable {
                                    action.run()
                                    onDismiss()
                                }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    action.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    action.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (action.shortcut.isNotBlank()) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    action.shortcut,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (idx < visible.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        }
                    }
                    if (visible.isEmpty()) {
                        Text(
                            "No matching continuity commands.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ClipboardArrivalToast(
    toast: ClipboardToastUi,
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = Ec0Shapes.tile,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 10.dp,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Icon(
                Icons.Filled.ContentCopy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
            Text(
                toast.message,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (toast.canUndo) {
                TextButton(onClick = onUndo) {
                    Icon(
                        Icons.AutoMirrored.Filled.Undo,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Undo", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Dismiss",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
fun ClipboardShelfCard(bridge: UiBridge) {
    val entries by bridge.clipboardShelf.collectAsState()
    var search by remember { mutableStateOf("") }
    val filtered = remember(entries, search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) entries else entries.filter {
            it.preview.lowercase().contains(q) ||
                it.sourceDevice.lowercase().contains(q) ||
                it.smartKind.lowercase().contains(q)
        }
    }
    val hasUnpinned = entries.any { !it.pinned }

    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Clipboard Shelf", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "20-item encrypted history · auto-detects links & 2FA codes",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hasUnpinned) {
                    IconButton(onClick = { bridge.clearUnpinnedClipboard() }) {
                        Icon(
                            Icons.Filled.DeleteSweep,
                            contentDescription = "Clear unpinned clipboard items",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                FilledTonalButton(onClick = { bridge.pushClipboardNow() }, shape = Ec0Shapes.pill) {
                    Text("Sync Now", maxLines = 1, softWrap = false)
                }
            }

            if (entries.isNotEmpty()) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search clipboard shelf (text, URL, OTP)…") },
                    singleLine = true,
                    shape = Ec0Shapes.chip,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (filtered.isEmpty()) {
                Text(
                    "Copy text on either device to populate your cross-device shelf.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                filtered.take(8).forEachIndexed { idx, entry ->
                    val thumb = remember(entry.id, entry.imageBytesB64) {
                        entry.imageBytesB64?.let { decodeBase64ImageBitmap(it) }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        if (thumb != null && !entry.sensitive) {
                            Image(
                                bitmap = thumb,
                                contentDescription = "Clipboard image preview",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(Ec0Shapes.tile)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (entry.sensitive) "•••••••• (sensitive · 30s TTL)" else entry.preview,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val smartBadge = when (entry.smartKind) {
                                "URL" -> " · Link"
                                "OTP" -> " · 2FA Code"
                                "EMAIL" -> " · Email"
                                "PHONE" -> " · Phone"
                                "JSON" -> " · JSON"
                                else -> ""
                            }
                            Text(
                                "${entry.sourceDevice}$smartBadge${if (entry.pinned) " · Pinned" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (entry.smartKind == "URL" && !entry.smartValue.isNullOrBlank() && !entry.sensitive) {
                            IconButton(onClick = { bridge.sendHandoffUrl(entry.smartValue) }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Hand off link to phone",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else if (entry.smartKind == "OTP" && !entry.smartValue.isNullOrBlank()) {
                            IconButton(onClick = { bridge.copyOtpCode(entry.smartValue) }) {
                                Icon(
                                    Icons.Filled.Key,
                                    contentDescription = "Copy 2FA OTP code",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        IconButton(onClick = { bridge.toggleClipboardPin(entry.id) }) {
                            Icon(
                                Icons.Filled.PushPin,
                                contentDescription = "Pin",
                                tint = if (entry.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(onClick = { bridge.copyClipboardShelfEntry(entry.id) }) {
                            Icon(
                                Icons.Filled.ContentCopy,
                                contentDescription = "Copy",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (idx < filtered.take(8).lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                    }
                }
            }
        }
    }
}
