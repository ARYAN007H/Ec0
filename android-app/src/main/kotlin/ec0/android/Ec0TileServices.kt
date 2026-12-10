/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Android Quick Settings Tiles — Control Center–grade invisible access:
 *  - [ClipboardSyncTileService]: toggles phone ⇄ PC clipboard sync on/off.
 *  - [FindMyPcTileService]: 1-tap workstation lock (`loginctl lock-session` on Linux).
 *  - [FocusSyncTileService]: 1-tap bidirectional Focus / Do Not Disturb toggle.
 *  - [PushClipboardTileService]: 1-tap silent clipboard push via transparent focus trampoline.
 */

package ec0.android

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Shared state read/write helpers for Quick Settings tiles. */
object Ec0TileState {
    @Volatile
    var clipboardSyncEnabled: () -> Boolean = { true }

    @Volatile
    var setClipboardSyncEnabled: (Boolean) -> Unit = {}

    /** Sends CMD_WORKSTATION_LOCK to any live desktop session; true when sent. */
    @Volatile
    var lockWorkstation: () -> Boolean = { false }

    /** Reads the current synced Focus mode ("off", "dnd", "work", etc.). */
    @Volatile
    var focusMode: () -> String = { "off" }

    /** Toggles Focus / Do Not Disturb bidirectionally and returns the new mode. */
    @Volatile
    var toggleFocusMode: () -> String = { "off" }

    /** Connected Linux workstation alias (null when offline). */
    @Volatile
    var connectedPeerAlias: () -> String? = { null }
}

/**
 * QS tile 1 — clipboard sync on/off. Mirrors the dashboard tile.
 */
class ClipboardSyncTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val next = !Ec0TileState.clipboardSyncEnabled()
        Ec0TileState.setClipboardSyncEnabled(next)
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val enabled = runCatching { Ec0TileState.clipboardSyncEnabled() }.getOrDefault(true)
        val peer = runCatching { Ec0TileState.connectedPeerAlias() }.getOrNull()
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Clipboard sync"
        tile.subtitle = when {
            !enabled -> "Paused"
            peer != null -> "Synced · $peer"
            else -> "Phone ⇄ PC on"
        }
        tile.updateTile()
    }
}

/**
 * QS tile 2 — lock the paired PC (`workstation_lock` → `loginctl lock-session`).
 */
class FindMyPcTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val peer = runCatching { Ec0TileState.connectedPeerAlias() }.getOrNull()
        tile.label = "Lock my PC"
        tile.subtitle = peer ?: "Offline"
        tile.state = if (peer != null) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            val sent = runCatching { Ec0TileState.lockWorkstation() }.getOrDefault(false)
            qsTile?.let { tile ->
                tile.label = "Lock my PC"
                tile.subtitle = if (sent) "Locked" else "No live session"
                tile.state = Tile.STATE_INACTIVE
                tile.updateTile()
            }
        }
    }
}

/**
 * QS tile 3 — 1-tap bidirectional Focus / Do Not Disturb toggle across Phone & Linux PC.
 */
class FocusSyncTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            runCatching { Ec0TileState.toggleFocusMode() }
            updateTile()
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val mode = runCatching { Ec0TileState.focusMode() }.getOrDefault("off")
        val active = mode != "off"
        tile.label = "Focus sync"
        tile.subtitle = if (active) "${mode.uppercase()} active" else "Off"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}

/**
 * QS tile 4 — 1-tap silent clipboard push to paired Linux PC via transparent focus trampoline.
 */
class PushClipboardTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val peer = runCatching { Ec0TileState.connectedPeerAlias() }.getOrNull()
        tile.label = "Send to PC"
        tile.subtitle = peer?.let { "Clipboard → $it" } ?: "Tap to push clip"
        tile.state = if (peer != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, Ec0QuickShareActivity::class.java).apply {
            action = Ec0QuickShareActivity.ACTION_QUICK_PUSH_CLIPBOARD
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    49884,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }
}
