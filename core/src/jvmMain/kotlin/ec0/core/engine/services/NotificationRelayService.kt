/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Notification Relay Service (`docs/engine/design.md` §6.4):
 *   - Phone -> Desktop: posts and dismisses Android notifications (`notif_post`, `notif_dismiss`).
 *   - Desktop -> Phone: dispatches inline quick-replies (`notif_reply`) and remote dismissals.
 *   - Bounded feed (`maxActiveNotifications = 128`) sorted newest-first.
 */
package ec0.core.engine.services

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.protocol.NotificationActionCommand
import ec0.core.engine.protocol.NotificationDismissCommand
import ec0.core.engine.protocol.NotificationPostInfo
import ec0.core.engine.protocol.NotificationProtocol
import ec0.core.engine.protocol.NotificationReplyCommand
import ec0.core.engine.transport.Ec0Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class NotificationRelayService(
    private val maxActiveNotifications: Int = 128,
    private val onInlineReplyReceived: (NotificationReplyCommand) -> Unit = {},
    private val onRemoteDismissReceived: (String) -> Unit = {},
    private val onActionButtonReceived: (NotificationActionCommand) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = ReentrantLock()
    private val byId = LinkedHashMap<String, NotificationPostInfo>()
    private val mutedPackagesSet = LinkedHashSet<String>()
    private val snoozedUntilByPackage = HashMap<String, Long>()

    private val _notifications = MutableStateFlow<List<NotificationPostInfo>>(emptyList())
    val notifications: StateFlow<List<NotificationPostInfo>> = _notifications.asStateFlow()

    private val _mutedPackages = MutableStateFlow<Set<String>>(emptySet())
    val mutedPackages: StateFlow<Set<String>> = _mutedPackages.asStateFlow()

    fun mutePackage(packageName: String) {
        val norm = packageName.trim().lowercase()
        if (norm.isEmpty()) return
        lock.withLock {
            mutedPackagesSet.add(norm)
            byId.entries.removeIf { it.value.packageName.equals(norm, ignoreCase = true) }
            _mutedPackages.value = mutedPackagesSet.toSet()
            publishLocked()
        }
    }

    fun unmutePackage(packageName: String) {
        val norm = packageName.trim().lowercase()
        if (norm.isEmpty()) return
        lock.withLock {
            mutedPackagesSet.remove(norm)
            snoozedUntilByPackage.remove(norm)
            _mutedPackages.value = mutedPackagesSet.toSet()
        }
    }

    fun setMutedPackages(packages: Set<String>) {
        lock.withLock {
            mutedPackagesSet.clear()
            packages.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.forEach { mutedPackagesSet.add(it) }
            byId.entries.removeIf { it.value.packageName.lowercase() in mutedPackagesSet }
            _mutedPackages.value = mutedPackagesSet.toSet()
            publishLocked()
        }
    }

    fun snoozePackage(packageName: String, durationMs: Long = 3_600_000L) {
        val norm = packageName.trim().lowercase()
        if (norm.isEmpty() || durationMs <= 0L) return
        lock.withLock {
            snoozedUntilByPackage[norm] = clockMs() + durationMs.coerceIn(60_000L, 24L * 3_600_000L)
            byId.entries.removeIf { it.value.packageName.equals(norm, ignoreCase = true) }
            publishLocked()
        }
    }

    fun isPackageSuppressed(packageName: String): Boolean = lock.withLock {
        val norm = packageName.trim().lowercase()
        if (norm.isEmpty()) return false
        if (norm in mutedPackagesSet) return true
        val until = snoozedUntilByPackage[norm] ?: return false
        if (clockMs() < until) {
            true
        } else {
            snoozedUntilByPackage.remove(norm)
            false
        }
    }

    fun postNotification(
        notif: NotificationPostInfo,
        session: Ec0Session,
    ) = postNotification(notif) { body ->
        session.sendInfo(
            infoType = NotificationProtocol.INFO_NOTIF_POST,
            infoBody = body,
            category = NotificationProtocol.CATEGORY_NOTIF,
            timestampMs = notif.timestampMs,
        )
    }

    fun postNotification(
        notif: NotificationPostInfo,
        sendInfo: (JsonObject) -> Unit,
    ) {
        sendInfo(notif.toJsonObject())
    }

    fun dismissNotification(
        notifId: String,
        session: Ec0Session,
        timestampMs: Long = clockMs(),
    ) = dismissNotification(notifId) { body ->
        session.sendCmd(
            cmdType = NotificationProtocol.CMD_NOTIF_DISMISS,
            cmdBody = body,
            category = NotificationProtocol.CATEGORY_NOTIF,
            timestampMs = timestampMs,
        )
    }

    fun dismissNotification(
        notifId: String,
        sendCmd: (JsonObject) -> Unit,
    ) {
        removeLocal(notifId)
        val cmd = NotificationDismissCommand(notifId)
        sendCmd(cmd.toJsonObject())
    }

    fun sendInlineReply(
        reply: NotificationReplyCommand,
        session: Ec0Session,
        timestampMs: Long = clockMs(),
    ) = sendInlineReply(reply) { body ->
        session.sendCmd(
            cmdType = NotificationProtocol.CMD_NOTIF_REPLY,
            cmdBody = body,
            category = NotificationProtocol.CATEGORY_NOTIF,
            timestampMs = timestampMs,
        )
    }

    fun sendInlineReply(
        reply: NotificationReplyCommand,
        sendCmd: (JsonObject) -> Unit,
    ) {
        sendCmd(reply.toJsonObject())
    }

    fun sendActionButton(
        action: NotificationActionCommand,
        session: Ec0Session,
        timestampMs: Long = clockMs(),
    ) = sendActionButton(action) { body ->
        session.sendCmd(
            cmdType = NotificationProtocol.CMD_NOTIF_ACTION,
            cmdBody = body,
            category = NotificationProtocol.CATEGORY_NOTIF,
            timestampMs = timestampMs,
        )
    }

    fun sendActionButton(
        action: NotificationActionCommand,
        sendCmd: (JsonObject) -> Unit,
    ) {
        sendCmd(action.toJsonObject())
    }

    /**
     * Handles an incoming verified `notif_post`, `notif_dismiss`, `notif_reply`, or `notif_action` [Ec0Envelope].
     * Returns `true` if handled by this service.
     */
    fun handleControlEnvelope(envelope: Ec0Envelope): Boolean {
        val body = envelope.innerBodyObject ?: return false
        return when (envelope.bodyType) {
            NotificationProtocol.INFO_NOTIF_POST -> {
                // Walled-garden content caps (audit M1): incoming relayed posts are
                // size-bounded before they touch the bounded feed.
                val post = NotificationPostInfo.fromJsonObject(body).sanitized()
                if (!isPackageSuppressed(post.packageName)) {
                    upsertLocal(post)
                }
                true
            }
            NotificationProtocol.CMD_NOTIF_DISMISS -> {
                val dismiss = NotificationDismissCommand.fromJsonObject(body)
                removeLocal(dismiss.notifId)
                onRemoteDismissReceived(dismiss.notifId)
                true
            }
            NotificationProtocol.CMD_NOTIF_REPLY -> {
                val reply = NotificationReplyCommand.fromJsonObject(body)
                onInlineReplyReceived(reply)
                true
            }
            NotificationProtocol.CMD_NOTIF_ACTION -> {
                val action = NotificationActionCommand.fromJsonObject(body)
                onActionButtonReceived(action)
                true
            }
            else -> false
        }
    }

    private fun upsertLocal(post: NotificationPostInfo) {
        lock.withLock {
            byId.remove(post.notifId)
            if (byId.size >= maxActiveNotifications) {
                val oldestKey = byId.keys.firstOrNull()
                if (oldestKey != null) byId.remove(oldestKey)
            }
            byId[post.notifId] = post
            publishLocked()
        }
    }

    private fun removeLocal(notifId: String) {
        lock.withLock {
            if (byId.remove(notifId) != null) {
                publishLocked()
            }
        }
    }

    private fun publishLocked() {
        _notifications.value = byId.values.sortedByDescending { it.timestampMs }
    }
}
