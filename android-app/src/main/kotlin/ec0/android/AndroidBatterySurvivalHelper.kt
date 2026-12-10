/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Android Doze & OEM background-killer survival helper.
 * Provides pure-logic OEM battery guidance (OnePlus/Oppo/Realme, Samsung,
 * Xiaomi/Redmi/Poco, Huawei/Honor, and stock/Pixel Android) plus runtime
 * battery-optimization exemption checks and intents.
 */
package ec0.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

data class OemBatteryGuidance(
    val vendorFamily: String,
    val title: String,
    val steps: List<String>,
    val aggressiveKillerRisk: Boolean,
)

object OemSurvivalGuide {
    fun guidanceFor(manufacturer: String): OemBatteryGuidance {
        val m = manufacturer.trim().lowercase()
        return when {
            m.contains("oneplus") || m.contains("oppo") || m.contains("realme") || m.contains("oplus") -> {
                OemBatteryGuidance(
                    vendorFamily = "ColorOS / OxygenOS",
                    title = "Allow background activity on OxygenOS / ColorOS",
                    steps = listOf(
                        "Settings -> Apps -> App management -> ec0 -> Battery usage -> Allow background activity.",
                        "Enable Auto-launch so ec0 resumes automatically after reboot.",
                        "In Recents, tap the three dots on ec0 and choose Lock to prevent swipe-kill.",
                    ),
                    aggressiveKillerRisk = true,
                )
            }
            m.contains("samsung") -> {
                OemBatteryGuidance(
                    vendorFamily = "Samsung One UI",
                    title = "Exempt ec0 from Samsung Sleeping Apps",
                    steps = listOf(
                        "Settings -> Apps -> ec0 -> Battery -> select Unrestricted.",
                        "Settings -> Battery -> Background usage limits -> Never auto sleeping apps -> add ec0.",
                    ),
                    aggressiveKillerRisk = true,
                )
            }
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> {
                OemBatteryGuidance(
                    vendorFamily = "Xiaomi HyperOS / MIUI",
                    title = "Disable MIUI / HyperOS battery saver for ec0",
                    steps = listOf(
                        "Settings -> Apps -> Manage apps -> ec0 -> Battery saver -> select No restrictions.",
                        "Enable Autostart in the same App Info screen.",
                        "Lock ec0 in the Recents switcher so the system cleaner keeps the tunnel alive.",
                    ),
                    aggressiveKillerRisk = true,
                )
            }
            m.contains("huawei") || m.contains("honor") -> {
                OemBatteryGuidance(
                    vendorFamily = "EMUI / MagicOS",
                    title = "Enable manual App Launch for ec0",
                    steps = listOf(
                        "Settings -> Battery -> App launch -> ec0 -> switch off Manage automatically.",
                        "Enable Auto-launch, Secondary launch, and Run in background.",
                    ),
                    aggressiveKillerRisk = true,
                )
            }
            else -> {
                OemBatteryGuidance(
                    vendorFamily = "Stock / Pixel Android",
                    title = "Exempt ec0 from Android Doze",
                    steps = listOf(
                        "Settings -> Apps -> ec0 -> App battery usage -> Allow background usage -> Unrestricted.",
                    ),
                    aggressiveKillerRisk = false,
                )
            }
        }
    }
}

object DistributionCapabilities {
    val channel: String get() = BuildConfig.DISTRIBUTION_CHANNEL
    val smsContinuityEnabled: Boolean get() = BuildConfig.ENABLE_SMS_CONTINUITY
    val allFilesVfsEnabled: Boolean get() = BuildConfig.ENABLE_ALL_FILES_STORAGE
}

object AndroidBatterySurvivalHelper {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    fun createIgnoreBatteryOptimizationsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun createAppDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun currentDeviceGuidance(): OemBatteryGuidance =
        OemSurvivalGuide.guidanceFor(Build.MANUFACTURER ?: "Android")
}
