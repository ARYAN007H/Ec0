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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.logging.Logger

object Ec0BootPolicy {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Returns `true` only when `pinned_peers.json` inside [ec0StoreDir] exists
     * and contains at least one valid pinned peer record written by
     * `PersistentPinStore` (`{"version":1,"peers":[{"device_id":"..."}]}`)
     * or a legacy flat JSON array of peer objects.
     */
    fun shouldAutoStartOnBoot(ec0StoreDir: File): Boolean {
        val peersFile = File(ec0StoreDir, "pinned_peers.json")
        if (!peersFile.isFile || peersFile.length() <= 2L) return false
        val raw = runCatching { peersFile.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return false
        if (raw.isEmpty()) return false
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return false
        val peerArray: JsonArray = when (root) {
            is JsonObject -> root["peers"] as? JsonArray ?: return false
            is JsonArray -> root
            else -> return false
        }
        return peerArray.any { element ->
            val obj = element as? JsonObject ?: return@any false
            val id = ((obj["device_id"] ?: obj["deviceId"]) as? JsonPrimitive)?.content?.trim()
            !id.isNullOrEmpty()
        }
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
