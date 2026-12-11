/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Offline-Queued Continuity Outbox (`ContinuityOutboxService`):
 *   - Queues outgoing files, URL handoffs, and clipboard items when the paired
 *     peer is temporarily unreachable (sleep, Wi-Fi switch, USB unplug).
 *   - Deduplicates identical pending entries, enforces bounded FIFO capacity +
 *     TTL expiration, and drains automatically the moment `CONNECTED` fires.
 */
package ec0.core.engine.services

import ec0.core.engine.protocol.ClipboardItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

sealed interface OutboxAction {
    val queuedAtMs: Long
    val dedupKey: String

    data class SendFile(
        val file: File,
        val targetDeviceId: String?,
        override val queuedAtMs: Long,
    ) : OutboxAction {
        override val dedupKey: String get() = "file:${targetDeviceId.orEmpty()}:${file.absolutePath}"
    }

    data class SendUrlHandoff(
        val url: String,
        val title: String,
        override val queuedAtMs: Long,
    ) : OutboxAction {
        override val dedupKey: String get() = "url:$url"
    }

    data class SendClipboard(
        val item: ClipboardItem,
        override val queuedAtMs: Long,
    ) : OutboxAction {
        override val dedupKey: String get() = "clip:${item.sha256Hex.lowercase()}"
    }
}

class ContinuityOutboxService(
    private val maxItems: Int = 64,
    private val ttlMs: Long = 3_600_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = ReentrantLock()
    private val queue = ArrayDeque<OutboxAction>()

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    fun enqueueFile(file: File, targetDeviceId: String? = null): Boolean = enqueue(
        OutboxAction.SendFile(
            file = file,
            targetDeviceId = targetDeviceId?.lowercase(),
            queuedAtMs = clockMs(),
        ),
    )

    fun enqueueUrl(url: String, title: String = "Desktop Tab"): Boolean = enqueue(
        OutboxAction.SendUrlHandoff(
            url = url.trim(),
            title = title,
            queuedAtMs = clockMs(),
        ),
    )

    fun enqueueClipboard(item: ClipboardItem): Boolean = enqueue(
        OutboxAction.SendClipboard(
            item = item,
            queuedAtMs = clockMs(),
        ),
    )

    private fun enqueue(action: OutboxAction): Boolean = lock.withLock {
        pruneExpiredLocked()
        if (queue.any { it.dedupKey == action.dedupKey }) {
            return false
        }
        while (queue.size >= maxItems) {
            queue.removeFirst()
        }
        queue.addLast(action)
        _pendingCount.value = queue.size
        true
    }

    /**
     * Drains all fresh pending actions, keeping any action whose callback returns
     * `false` (still unable to deliver) at the front for the next reconnect.
     */
    fun drain(
        onFile: (File, String?) -> Boolean,
        onUrl: (String, String) -> Boolean,
        onClipboard: (ClipboardItem) -> Boolean,
    ): Int = lock.withLock {
        pruneExpiredLocked()
        if (queue.isEmpty()) return 0
        val snapshot = queue.toList()
        queue.clear()
        var delivered = 0
        val retry = mutableListOf<OutboxAction>()
        for (action in snapshot) {
            val ok = when (action) {
                is OutboxAction.SendFile -> if (action.file.exists()) runCatching { onFile(action.file, action.targetDeviceId) }.getOrDefault(false) else true
                is OutboxAction.SendUrlHandoff -> runCatching { onUrl(action.url, action.title) }.getOrDefault(false)
                is OutboxAction.SendClipboard -> runCatching { onClipboard(action.item) }.getOrDefault(false)
            }
            if (ok) delivered++ else retry.add(action)
        }
        for (item in retry) {
            queue.addLast(item)
        }
        _pendingCount.value = queue.size
        delivered
    }

    fun clear() = lock.withLock {
        queue.clear()
        _pendingCount.value = 0
    }

    private fun pruneExpiredLocked() {
        val now = clockMs()
        val iter = queue.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            val age = if (now >= item.queuedAtMs) now - item.queuedAtMs else item.queuedAtMs - now
            if (age > ttlMs) {
                iter.remove()
            }
        }
        _pendingCount.value = queue.size
    }
}
