/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Invisible Continuity auto-start on Android reboot and app update.
 * Starts [Ec0CompanionService] silently ONLY when at least one paired PC
 * already exists on disk — zero background wakeups for unpaired installs,
 * always-on seamless Continuity after every reboot for paired users.
 */
package ec0.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File
import java.util.logging.Logger

object Ec0BootPolicy {
    /**
     * Returns `true` only when `pinned_peers.json` inside [ec0StoreDir] exists
     * and contains at least one non-empty peer record.
     */
    fun shouldAutoStartOnBoot(ec0StoreDir: File): Boolean {
        val peersFile = File(ec0StoreDir, "pinned_peers.json")
        if (!peersFile.isFile || peersFile.length() <= 4L) return false
        val raw = runCatching { peersFile.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return false
        return raw.length > 2 && raw != "[]" && raw != "{}" && raw.contains("\"deviceId\"")
    }
}

class Ec0BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appCtx = context.applicationContext ?: context
        val storeDir = File(appCtx.filesDir, "ec0")
        if (!Ec0BootPolicy.shouldAutoStartOnBoot(storeDir)) {
            return
        }
        runCatching {
            val svcIntent = Intent(appCtx, Ec0CompanionService::class.java)
            appCtx.startForegroundService(svcIntent)
        }.onFailure { err ->
            Logger.getLogger("Ec0BootReceiver").warning("Boot auto-start skipped: ${err.message}")
        }
    }
}
