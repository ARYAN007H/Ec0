/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Helper for ColorOS / OEM background battery exemption and Auto-launch settings.
 */
package ec0.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

object ColorOsBatteryHelper {

    private val COLOROS_AUTO_LAUNCH_COMPONENTS = listOf(
        "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
    )

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }.getOrDefault(false)
    }

    fun buildRequestIgnoreBatteryOptimizationsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${packageName.trim()}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun openBatteryExemptionSettings(context: Context): Boolean {
        val pkg = runCatching { context.packageName }.getOrNull().orEmpty().ifBlank { "ec0.android" }
        val directIntent = buildRequestIgnoreBatteryOptimizationsIntent(pkg)
        if (runCatching { context.startActivity(directIntent); true }.getOrDefault(false)) {
            return true
        }
        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(listIntent); true }.getOrDefault(false)) {
            return true
        }
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(appDetailsIntent); true }.getOrDefault(false)
    }

    fun openAutoLaunchSettings(context: Context): Boolean {
        for ((pkg, cls) in COLOROS_AUTO_LAUNCH_COMPONENTS) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
                return true
            }
        }
        val appPkg = runCatching { context.packageName }.getOrNull().orEmpty().ifBlank { "ec0.android" }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$appPkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(fallback); true }.getOrDefault(false)
    }
}
