/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.desktop

import ec0.core.engine.linux.Ec0CliCommand
import ec0.core.engine.linux.LinuxDesktopIntegrationGenerator
import ec0.core.engine.services.LocalDaemonIpcClient
import ec0.desktop.daemon.Ec0HeadlessDaemon
import ec0.desktop.ui.runApp
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val cmd = try {
        Ec0CliCommand.parse(args)
    } catch (e: Exception) {
        System.err.println("ec0: ${e.message}")
        exitProcess(2)
    }

    when (cmd) {
        Ec0CliCommand.LaunchGui -> {
            // Single-instance guard: wake an already-running GUI/tray instance via authenticated
            // loopback IPC. If only the headless daemon (`ec0 --daemon`) is running, it reports
            // `has_window: false`, so we MUST proceed to open the GUI window instead of exiting.
            val existing = LocalDaemonIpcClient.sendCommandToRunningDaemon("show_window")
            if (didGuiInstanceAcceptWindowCommand(existing)) {
                exitProcess(0)
            }
            runApp(startHiddenInTray = false)
        }
        Ec0CliCommand.LaunchTray -> {
            // If a GUI/tray instance is already running in background, stay silent and exit 0 cleanly.
            val existing = LocalDaemonIpcClient.sendCommandToRunningDaemon("status")
            if (didGuiInstanceAcceptWindowCommand(existing)) {
                exitProcess(0)
            }
            runApp(startHiddenInTray = true)
        }
        Ec0CliCommand.ShowWindow -> {
            val reply = LocalDaemonIpcClient.sendCommandToRunningDaemon("show_window")
            if (didGuiInstanceAcceptWindowCommand(reply)) {
                println(reply)
                exitProcess(0)
            } else {
                runApp(startHiddenInTray = false)
            }
        }
        Ec0CliCommand.HideWindow -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("hide_window"))
        Ec0CliCommand.SyncClipboard -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("sync_clipboard"))
        Ec0CliCommand.RingPhone -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("ring_phone"))
        is Ec0CliCommand.OpenUri -> {
            val reply = LocalDaemonIpcClient.sendCommandToRunningDaemon(
                cmd = "open_uri",
                extraFields = mapOf("uri" to kotlinx.serialization.json.JsonPrimitive(cmd.uri)),
            )
            if (didGuiInstanceAcceptWindowCommand(reply)) exitProcess(0) else runApp(startHiddenInTray = false)
        }
        Ec0CliCommand.RunDaemon -> Ec0HeadlessDaemon.runHeadless()
        Ec0CliCommand.Version -> {
            println("ec0 1.0.0 (protocol v2, ML-KEM-768+X25519+Ed25519, ChaCha20-Poly1305)")
            exitProcess(0)
        }
        Ec0CliCommand.Help -> {
            println(
                """
                ec0 — Apple-grade Continuity Ecosystem for Android + Linux
                Usage: ec0 [command]
                  (no args)                     Launch desktop UI (or wake existing tray instance)
                  --tray, --background          Start silently in system tray (ideal for login autostart)
                  --daemon                      Run headless continuity daemon (Ec0HeadlessDaemon)
                  --show / --hide               Show or hide the running ec0 window
                  --status                      Print JSON status from running daemon
                  --doctor [--json]             Run system health diagnostics
                  --send <file...>              Send files via running ec0 daemon
                  --sync-clipboard              Push current Linux clipboard to paired phone immediately
                  --ring-phone                  Ring paired phone via Find My
                  --toggle-dnd                  Toggle Do Not Disturb focus mode across paired devices
                  --focus <off|dnd|work|meeting|sleep>  Sync bidirectional Focus / Do Not Disturb mode
                  --handoff-tab <url> [--title T] [--pos S]  Hand off browser tab to phone
                  --auto-type-otp               Auto-type the latest extracted 2FA OTP code
                  --mount-vfs [--unmount]       Mount/unmount phone storage via WebDAV
                  --command-palette             Open the Quick Command Palette
                  --install-desktop-integration Install Dolphin/Nautilus/Nemo menus & launcher actions
                  --version, -v                 Show version and protocol details
                  --help, -h                    Show this help message
                """.trimIndent(),
            )
            exitProcess(0)
        }
        is Ec0CliCommand.Doctor -> Ec0HeadlessDaemon.runDoctorCli(json = cmd.json)
        Ec0CliCommand.DaemonStatus -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("status"))
        Ec0CliCommand.ToggleDnd -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("toggle_dnd"))
        Ec0CliCommand.AutoTypeOtp -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("auto_type_otp"))
        Ec0CliCommand.OpenCommandPalette -> {
            val reply = LocalDaemonIpcClient.sendCommandToRunningDaemon("open_command_palette")
            if (didGuiInstanceAcceptWindowCommand(reply)) {
                println(reply)
                exitProcess(0)
            } else {
                runApp(startHiddenInTray = false)
            }
        }
        is Ec0CliCommand.MountVfs -> exitProcess(
            Ec0HeadlessDaemon.sendIpcCommandAndPrint(
                command = if (cmd.unmount) "unmount_vfs" else "mount_vfs",
            ),
        )
        is Ec0CliCommand.SetFocus -> exitProcess(
            Ec0HeadlessDaemon.sendIpcCommandAndPrint(
                command = "set_focus",
                payload = buildJsonObject { put("mode", cmd.mode) },
            ),
        )
        is Ec0CliCommand.HandoffTab -> exitProcess(
            Ec0HeadlessDaemon.sendHandoffTabViaIpc(
                url = cmd.url,
                title = cmd.title,
                mediaPositionSec = cmd.mediaPositionSec,
            ),
        )
        is Ec0CliCommand.SendFiles -> {
            val files = cmd.paths.map(::File).filter { it.exists() }
            if (files.isEmpty()) {
                System.err.println("ec0: no existing files provided to --send")
                exitProcess(1)
            }
            val handedOff = LocalDaemonIpcClient.trySendFilesToRunningDaemon(files.map { it.absolutePath })
            if (handedOff) {
                println("Sent ${files.size} item(s) to running ec0 daemon.")
                exitProcess(0)
            } else {
                // Launch GUI if daemon isn't running yet
                runApp(startHiddenInTray = false)
            }
        }
        is Ec0CliCommand.InstallDesktopIntegration -> {
            val target = cmd.dataHomeDir?.let(::File) ?: LinuxDesktopIntegrationGenerator.defaultXdgDataHome()
            val installed = LinuxDesktopIntegrationGenerator.install(
                xdgDataHome = target,
                binaryExecPath = cmd.binaryExecPath,
            )
            println(
                "Installed: ${installed.freedesktopEntry.path}, ${installed.dolphinServiceMenu.path}, " +
                    "${installed.nautilusScript.path}, ${installed.nemoAction?.path ?: ""}",
            )
        }
        is Ec0CliCommand.StartMirror,
        is Ec0CliCommand.StartCamera -> {
            // Route into interactive GUI session
            runApp(startHiddenInTray = false)
        }
    }
}

internal fun didGuiInstanceAcceptWindowCommand(reply: String?): Boolean {
    if (reply.isNullOrBlank()) return false
    return runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(reply)
            as? kotlinx.serialization.json.JsonObject ?: return false
        val ok = (obj["ok"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true
        val hasWindow = (obj["has_window"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()
        val headless = (obj["headless"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        ok && !headless && (hasWindow != false)
    }.getOrDefault(false)
}
