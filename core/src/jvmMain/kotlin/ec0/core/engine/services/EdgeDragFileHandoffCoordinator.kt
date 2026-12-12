/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Edge-Drag File Drop Coordinator (Universal Control + AirDrop Fusion):
 *   - Detects when the user drags local file(s) into the configured Universal Control
 *     monitor edge barrier (with a short dwell window and cooldown debounce) or drops
 *     files directly onto the active screen-edge zone.
 *   - Strictly validates every candidate path (canonical regular file, rejects `/proc`,
 *     `/sys`, `/dev`, and enforces batch size caps) before dispatching encrypted file
 *     transfers to the active paired Android peer.
 */
package ec0.core.engine.services

import ec0.core.engine.linux.ScreenPointerSample
import ec0.core.engine.protocol.ScreenEdge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class EdgeDragHandoffEvent(
    val peerDeviceId: String,
    val edge: ScreenEdge,
    val files: List<File>,
    val totalBytes: Long,
    val timestampMs: Long,
)

class EdgeDragFileHandoffCoordinator(
    private val activePeerIdProvider: () -> String?,
    private val onDispatchFiles: (peerDeviceId: String, edge: ScreenEdge, files: List<File>) -> Unit,
    private val dwellMs: Long = 180L,
    private val cooldownMs: Long = 1_500L,
    private val edgeMarginPx: Int = 4,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = ReentrantLock()
    private var configuredEdge: ScreenEdge? = null
    private var stagedFiles: List<File> = emptyList()
    private var edgeEnteredAtMs: Long? = null
    private var lastDispatchAtMs: Long = 0L

    private val _lastEvent = MutableStateFlow<EdgeDragHandoffEvent?>(null)
    val lastEvent: StateFlow<EdgeDragHandoffEvent?> = _lastEvent.asStateFlow()

    fun setConfiguredEdge(edge: ScreenEdge?) = lock.withLock {
        configuredEdge = edge
        edgeEnteredAtMs = null
    }

    /**
     * Stages local files currently being dragged across the desktop so pushing
     * the pointer against the configured monitor edge hands them off automatically.
     */
    fun stageDraggedFiles(paths: List<File>): List<File> = lock.withLock {
        val valid = validateTransferableFiles(paths)
        stagedFiles = valid
        edgeEnteredAtMs = null
        valid
    }

    fun clearStagedFiles() = lock.withLock {
        stagedFiles = emptyList()
        edgeEnteredAtMs = null
    }

    /**
     * Evaluates a pointer sample while files are staged; returns the dispatched
     * [EdgeDragHandoffEvent] once dwell + edge-contact criteria are met.
     */
    fun onPointerSample(sample: ScreenPointerSample): EdgeDragHandoffEvent? = lock.withLock {
        val edge = configuredEdge ?: return null
        if (stagedFiles.isEmpty()) return null
        val peerId = activePeerIdProvider()?.takeIf { it.isNotBlank() } ?: return null
        val now = clockMs()
        if (now - lastDispatchAtMs < cooldownMs) return null

        val atEdge = isPointerAtEdge(sample, edge, edgeMarginPx)
        if (!atEdge) {
            edgeEnteredAtMs = null
            return null
        }

        val entered = edgeEnteredAtMs
        if (entered == null) {
            edgeEnteredAtMs = now
            if (dwellMs > 0L) return null
        } else if (now - entered < dwellMs) {
            return null
        }

        val filesToSend = stagedFiles
        stagedFiles = emptyList()
        edgeEnteredAtMs = null
        lastDispatchAtMs = now
        return dispatchLocked(peerId, edge, filesToSend, now)
    }

    /** Direct OS drag-and-drop onto the active screen-edge drop barrier zone. */
    fun dropFilesOnEdge(edge: ScreenEdge, files: List<File>): EdgeDragHandoffEvent? = lock.withLock {
        val peerId = activePeerIdProvider()?.takeIf { it.isNotBlank() } ?: return null
        val valid = validateTransferableFiles(files)
        if (valid.isEmpty()) return null
        val now = clockMs()
        lastDispatchAtMs = now
        return dispatchLocked(peerId, edge, valid, now)
    }

    private fun dispatchLocked(
        peerId: String,
        edge: ScreenEdge,
        files: List<File>,
        nowMs: Long,
    ): EdgeDragHandoffEvent {
        val event = EdgeDragHandoffEvent(
            peerDeviceId = peerId,
            edge = edge,
            files = files,
            totalBytes = files.sumOf { it.length().coerceAtLeast(0L) },
            timestampMs = nowMs,
        )
        _lastEvent.value = event
        onDispatchFiles(peerId, edge, files)
        return event
    }

    companion object {
        const val MAX_BATCH_FILES: Int = 32

        fun isPointerAtEdge(sample: ScreenPointerSample, edge: ScreenEdge, marginPx: Int = 4): Boolean {
            if (sample.screenWidth <= 0 || sample.screenHeight <= 0) return false
            val m = marginPx.coerceIn(0, 32)
            return when (edge) {
                ScreenEdge.LEFT -> sample.x <= m
                ScreenEdge.RIGHT -> sample.x >= sample.screenWidth - 1 - m
                ScreenEdge.TOP -> sample.y <= m
                ScreenEdge.BOTTOM -> sample.y >= sample.screenHeight - 1 - m
            }
        }

        /** Filters candidate files to canonical regular readable files outside system pseudo-FS paths. */
        fun validateTransferableFiles(candidates: List<File>): List<File> {
            val out = mutableListOf<File>()
            for (candidate in candidates) {
                if (out.size >= MAX_BATCH_FILES) break
                val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
                val path = canonical.path
                if (path.startsWith("/proc/") || path.startsWith("/sys/") || path.startsWith("/dev/")) continue
                if (!canonical.exists() || !canonical.isFile || !canonical.canRead()) continue
                out.add(canonical)
            }
            return out
        }
    }
}
