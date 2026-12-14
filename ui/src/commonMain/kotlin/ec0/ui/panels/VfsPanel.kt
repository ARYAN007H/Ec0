/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Phone file browser (VFS): scoped directory explorer with instant loading
 * feedback, real photo thumbnails (`thumbB64`), search/filter, sort selector,
 * 1-tap download & upload, and authenticated WebDAV mount integration.
 *
 * Layout note: renders inside an intrinsic-height Column (never a nested
 * fillMaxSize LazyColumn) so embedding inside SharePanel's vertical scroll
 * never hits Compose infinite-height constraint crashes.
 */
package ec0.ui.panels

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ec0.ui.models.UiBridge
import ec0.ui.models.VfsEntry
import ec0.ui.theme.Ec0Shapes
import ec0.ui.theme.ec0Colors
import ec0.ui.widgets.decodeBase64ImageBitmap
import ec0.ui.widgets.formatByteSize
import ec0.ui.widgets.isPreviewableImageName
import kotlinx.coroutines.delay

enum class VfsSortMode(val label: String) {
    NAME("Name"),
    SIZE("Largest"),
    PHOTOS_FIRST("Photos"),
}

/** Pure filter + sort helper for VFS listings (directories always stay grouped first unless Photos sort). */
fun filterAndSortVfsEntries(
    entries: List<VfsEntry>,
    query: String,
    sortMode: VfsSortMode,
): List<VfsEntry> {
    val q = query.trim().lowercase()
    val filtered = if (q.isEmpty()) {
        entries
    } else {
        entries.filter { it.name.lowercase().contains(q) }
    }
    return when (sortMode) {
        VfsSortMode.NAME -> filtered.sortedWith(
            compareByDescending<VfsEntry> { it.isDir }.thenBy { it.name.lowercase() },
        )
        VfsSortMode.SIZE -> filtered.sortedWith(
            compareByDescending<VfsEntry> { it.isDir }.thenByDescending { it.size }.thenBy { it.name.lowercase() },
        )
        VfsSortMode.PHOTOS_FIRST -> filtered.sortedWith(
            compareByDescending<VfsEntry> {
                !it.isDir && (it.thumbB64 != null || it.mimeHint?.startsWith("image/") == true || isPreviewableImageName(it.name))
            }.thenByDescending { it.isDir }.thenBy { it.name.lowercase() },
        )
    }
}

@Composable
fun VfsPanel(
    bridge: UiBridge,
    pickFile: ((onPicked: (Any?) -> Unit) -> Unit)? = null,
) {
    val browseState by bridge.vfsBrowseState.collectAsState()
    val webDavMountUrl by bridge.webDavMountUrl.collectAsState()
    val phoneDriveSymlinkPath by bridge.phoneDriveSymlinkPath.collectAsState()
    var pathInput by remember { mutableStateOf("/") }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(VfsSortMode.NAME) }
    var loadingPath by remember { mutableStateOf<String?>(null) }
    var requestNonce by remember { mutableStateOf(0L) }
    var requestTimedOut by remember { mutableStateOf(false) }

    // Clear loading indicator as soon as a fresh listing or error arrives from the phone
    LaunchedEffect(browseState) {
        if (browseState != null) {
            loadingPath = null
            requestTimedOut = false
            browseState?.path?.let { remotePath ->
                if (remotePath.isNotBlank()) pathInput = remotePath
            }
        }
    }

    // Safety timeout: never leave the spinner stuck forever if phone is offline or returns an identical error
    LaunchedEffect(requestNonce) {
        if (requestNonce > 0L && loadingPath != null) {
            delay(8_000L)
            if (loadingPath != null) {
                loadingPath = null
                requestTimedOut = true
            }
        }
    }

    val navigateTo: (String) -> Unit = { next ->
        val normalized = next.trim().ifEmpty { "/" }
        pathInput = normalized
        searchQuery = ""
        requestTimedOut = false
        loadingPath = normalized
        requestNonce += 1L
        bridge.vfsBrowse(normalized)
    }

    val visibleEntries = remember(browseState?.entries, searchQuery, sortMode) {
        filterAndSortVfsEntries(browseState?.entries.orEmpty(), searchQuery, sortMode)
    }

    Card(
        shape = Ec0Shapes.card,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val stackHeader = maxWidth < 460.dp
                if (stackHeader) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text("Phone storage", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "Browse, preview photos & pull files over your encrypted link",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (bridge.hasDesktopIntegration) {
                                FilledTonalButton(
                                    onClick = bridge::toggleWebDavPhoneMount,
                                    shape = Ec0Shapes.pill,
                                ) {
                                    Text(
                                        when {
                                            phoneDriveSymlinkPath != null -> "Unmount ~/Ec0-Phone"
                                            webDavMountUrl != null -> "Stop WebDAV"
                                            else -> "Mount ~/Ec0-Phone"
                                        },
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                            browseState?.entries?.let { entries ->
                                Surface(shape = Ec0Shapes.pill, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                    Text(
                                        "${visibleEntries.size} / ${entries.size}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text("Phone storage", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "Browse, preview photos & pull files over your encrypted link",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (bridge.hasDesktopIntegration) {
                            FilledTonalButton(
                                onClick = bridge::toggleWebDavPhoneMount,
                                shape = Ec0Shapes.pill,
                            ) {
                                Text(
                                    when {
                                        phoneDriveSymlinkPath != null -> "Unmount ~/Ec0-Phone"
                                        webDavMountUrl != null -> "Stop WebDAV"
                                        else -> "Mount ~/Ec0-Phone"
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                        browseState?.entries?.let { entries ->
                            Surface(shape = Ec0Shapes.pill, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text(
                                    "${visibleEntries.size} / ${entries.size}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            webDavMountUrl?.let { mountUrl ->
                val activeSymlink = phoneDriveSymlinkPath
                Surface(
                    shape = Ec0Shapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, ec0Colors().success.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (activeSymlink != null) {
                            "Phone Drive mounted: $activeSymlink ($mountUrl)"
                        } else {
                            "WebDAV loopback ready (auth-protected): $mountUrl — GVFS mount unavailable, browse in-app below"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            // Quick root & photo-first pills
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            ) {
                listOf(
                    "/" to "Roots",
                    "/DCIM/Camera" to "Recent Photos",
                    "/Pictures/Screenshots" to "Screenshots",
                    "/Downloads" to "Downloads",
                    "/Documents" to "Documents",
                    "/Pictures" to "Pictures",
                ).forEach { (rootPath, label) ->
                    val active = browseState?.path == rootPath
                    Surface(
                        onClick = { navigateTo(rootPath) },
                        shape = Ec0Shapes.pill,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = pathInput,
                    onValueChange = { pathInput = it },
                    label = { Text("Path") },
                    singleLine = true,
                    shape = Ec0Shapes.chip,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                FilledTonalButton(onClick = { navigateTo(pathInput) }, shape = Ec0Shapes.pill) {
                    Text("Browse", maxLines = 1, softWrap = false)
                }
                val activeDir = browseState?.path
                if (pickFile != null && activeDir != null && activeDir != "/") {
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = {
                            pickFile { ref -> ref?.let { bridge.vfsUpload(activeDir, it) } }
                        },
                        shape = Ec0Shapes.pill,
                    ) {
                        Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Upload", maxLines = 1, softWrap = false)
                    }
                }
            }

            // Immediate visual loading feedback when navigating slow media directories
            loadingPath?.let { pending ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(3.dp))
                    Text(
                        "Loading $pending from phone…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Search & Sort controls once a directory is loaded
            if ((browseState?.entries?.size ?: 0) > 1) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val stackControls = maxWidth < 460.dp
                    val sortChips: @Composable () -> Unit = {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            VfsSortMode.entries.forEach { mode ->
                                val selected = sortMode == mode
                                Surface(
                                    onClick = { sortMode = mode },
                                    shape = Ec0Shapes.chip,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Text(
                                        mode.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (stackControls) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("Filter files in folder…", style = MaterialTheme.typography.bodySmall) },
                                leadingIcon = {
                                    Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                                },
                                singleLine = true,
                                shape = Ec0Shapes.chip,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            sortChips()
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("Filter files in folder…", style = MaterialTheme.typography.bodySmall) },
                                leadingIcon = {
                                    Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                                },
                                singleLine = true,
                                shape = Ec0Shapes.chip,
                                modifier = Modifier.weight(1f),
                            )
                            sortChips()
                        }
                    }
                }
            }

            val displayError = browseState?.error
                ?: if (requestTimedOut) "Phone did not respond to browse request — verify ec0 is connected on your phone and tap Browse to retry." else null
            displayError?.let { error ->
                Surface(
                    shape = Ec0Shapes.chip,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            browseState?.lastDownloadedPath?.let { saved ->
                Surface(
                    shape = Ec0Shapes.chip,
                    color = ec0Colors().success.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = ec0Colors().success, modifier = Modifier.size(16.dp))
                        Text(
                            "Saved to $saved",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { bridge.openCompletedTransfer(saved, revealInFolder = true) }) {
                            Text("Show", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            browseState?.lastUploadedPath?.let { uploaded ->
                Surface(
                    shape = Ec0Shapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = ec0Colors().success, modifier = Modifier.size(16.dp))
                        Text(
                            "Uploaded to phone: $uploaded",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            val currentPath = browseState?.path
            if (currentPath != null && currentPath != "/") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                ) {
                    TextButton(
                        onClick = {
                            val parent = currentPath.trimEnd('/').substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { "/" }
                            navigateTo(parent)
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Up")
                    }
                    val crumbs = currentPath.trim('/').split('/').filter { it.isNotEmpty() }
                    var accum = ""
                    crumbs.forEach { segment ->
                        accum = "$accum/$segment"
                        val target = accum
                        Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(16.dp))
                        TextButton(onClick = { navigateTo(target) }) {
                            Text(segment, maxLines = 1)
                        }
                    }
                }
            }

            val state = browseState
            if (state == null) {
                Surface(
                    shape = Ec0Shapes.tile,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Tap a folder above (like Recent Photos, Screenshots, or Downloads) to explore your paired phone's files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            } else if (visibleEntries.isEmpty()) {
                Surface(
                    shape = Ec0Shapes.tile,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (searchQuery.isNotBlank()) "No files match \"$searchQuery\"." else "This folder is empty.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    visibleEntries.forEachIndexed { idx, entry ->
                        val childPath = if (currentPath == null || currentPath == "/") {
                            "/${entry.name}"
                        } else {
                            "${currentPath.trimEnd('/')}/${entry.name}"
                        }
                        val thumbBitmap = remember(entry.name, entry.thumbB64) {
                            entry.thumbB64?.let { decodeBase64ImageBitmap(it) }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = entry.isDir) { navigateTo(childPath) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                        ) {
                            val isImage = entry.mimeHint?.startsWith("image/") == true ||
                                entry.thumbB64 != null ||
                                isPreviewableImageName(entry.name)
                            if (thumbBitmap != null) {
                                Image(
                                    bitmap = thumbBitmap,
                                    contentDescription = entry.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(Ec0Shapes.chip)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                )
                            } else {
                                Icon(
                                    when {
                                        entry.isDir -> Icons.Filled.Folder
                                        isImage -> Icons.Filled.Image
                                        else -> Icons.Filled.Description
                                    },
                                    contentDescription = null,
                                    tint = when {
                                        entry.isDir -> MaterialTheme.colorScheme.primary
                                        isImage -> MaterialTheme.colorScheme.tertiary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                entry.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (entry.isDir) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (entry.isDir) {
                                Icon(Icons.Filled.ChevronRight, contentDescription = "Open folder", tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(18.dp))
                            } else {
                                Text(
                                    formatByteSize(entry.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(8.dp))
                                TextButton(onClick = { bridge.vfsDownload(childPath) }) {
                                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Pull", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                        if (idx < visibleEntries.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        }
                    }
                }
            }
        }
    }
}
