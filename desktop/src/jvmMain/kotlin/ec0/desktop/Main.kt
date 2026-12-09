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
        Ec0CliCommand.LaunchGui -> runApp()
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
                  (no args)                     Launch desktop UI
                  --daemon                      Run headless continuity daemon (ec0d)
                  --status                      Print JSON status from running daemon
                  --doctor [--json]             Run system health diagnostics
                  --send <file...>              Send files via running ec0 daemon
                  --focus <off|dnd|work|sleep>  Sync bidirectional Focus / Do Not Disturb mode
                  --handoff-tab <url> [--title T] [--pos S]  Hand off browser tab to phone
                  --auto-type-otp               Auto-type the latest extracted 2FA OTP code
                  --mount-vfs [--unmount]       Mount/unmount phone storage via WebDAV
                  --command-palette             Open the Quick Command Palette
                  --install-desktop-integration Install Dolphin/Nautilus context menus
                  --version, -v                 Show version and protocol details
                  --help, -h                    Show this help message
                """.trimIndent(),
            )
            exitProcess(0)
        }
        is Ec0CliCommand.Doctor -> Ec0HeadlessDaemon.runDoctorCli(json = cmd.json)
        Ec0CliCommand.DaemonStatus -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("status"))
        Ec0CliCommand.AutoTypeOtp -> exitProcess(Ec0HeadlessDaemon.sendIpcCommandAndPrint("auto_type_otp"))
        Ec0CliCommand.OpenCommandPalette -> {
            val code = Ec0HeadlessDaemon.sendIpcCommandAndPrint("open_command_palette")
            if (code == 0) exitProcess(0) else runApp()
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
                runApp()
            }
        }
        is Ec0CliCommand.InstallDesktopIntegration -> {
            val target = cmd.dataHomeDir?.let(::File) ?: LinuxDesktopIntegrationGenerator.defaultXdgDataHome()
            val installed = LinuxDesktopIntegrationGenerator.install(
                xdgDataHome = target,
                binaryExecPath = cmd.binaryExecPath,
            )
            println("Installed: ${installed.freedesktopEntry.path}, ${installed.dolphinServiceMenu.path}, ${installed.nautilusScript.path}")
        }
        is Ec0CliCommand.StartMirror,
        is Ec0CliCommand.StartCamera -> {
            // Route into interactive GUI session
            runApp()
        }
    }
}
