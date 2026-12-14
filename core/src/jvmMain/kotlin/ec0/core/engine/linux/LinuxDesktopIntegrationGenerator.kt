/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Linux AirDrop CLI argument parser (`ec0 --send <path>`, `ec0 --mirror`,
 * `ec0 --camera`, `ec0 --doctor`, `ec0 --install-desktop-integration`) and
 * Freedesktop / Dolphin / Nautilus / Nemo context-menu generator.
 */
package ec0.core.engine.linux

import ec0.core.engine.protocol.CamDroidConstants
import ec0.core.engine.protocol.CameraBackend
import java.io.File

sealed class Ec0CliCommand {
    /** Launch the default Compose Desktop GUI window. */
    data object LaunchGui : Ec0CliCommand()

    /** AirDrop-style file/folder send from Linux CLI or file manager context menu. */
    data class SendFiles(
        val paths: List<String>,
        val targetPeer: String? = null,
    ) : Ec0CliCommand()

    /** 1-click Phone Screen Mirroring (`scrcpy`). */
    data class StartMirror(
        val serialOrHost: String,
        val adbPort: Int = 5555,
        val maxFps: Int = 60,
        val bitrateKbps: Int = 8_000,
    ) : Ec0CliCommand()

    /** 1-click Continuity Camera (`CamDroid` native `:4747` or `scrcpy` V4L2 fallback). */
    data class StartCamera(
        val host: String,
        val port: Int = CamDroidConstants.DEFAULT_TCP_PORT,
        val backend: CameraBackend = CameraBackend.CAMDROID_NATIVE,
        val v4l2DevicePath: String = CamDroidConstants.DEFAULT_V4L2_DEVICE,
        val resolution: String = "1080p",
        val fps: Int = 30,
        val codec: String = "h264",
        val frontCamera: Boolean = false,
        val audio: Boolean = true,
    ) : Ec0CliCommand()

    /** Install Freedesktop `.desktop`, KDE Dolphin ServiceMenu, and GNOME Nautilus scripts. */
    data class InstallDesktopIntegration(
        val dataHomeDir: String? = null,
        val binaryExecPath: String = "ec0",
    ) : Ec0CliCommand()

    /** Run Linux system integration readiness diagnostics. */
    data class Doctor(val json: Boolean = false) : Ec0CliCommand()

    /** Print ec0 version and protocol info, then exit 0. */
    data object Version : Ec0CliCommand()

    /** Print CLI usage reference, then exit 0. */
    data object Help : Ec0CliCommand()

    /** Feature #10: Run headless background continuity daemon (no Compose window). */
    data object RunDaemon : Ec0CliCommand()

    /** Feature #9/#10: Query running ec0 daemon status JSON over authenticated loopback IPC. */
    data object DaemonStatus : Ec0CliCommand()

    /** Feature #5: Trigger global "Auto-Type 2FA OTP" hotkey action via running daemon IPC. */
    data object AutoTypeOtp : Ec0CliCommand()

    /** Feature #3: Mount or unmount ~/Phone via authenticated loopback WebDAV. */
    data class MountVfs(val unmount: Boolean = false) : Ec0CliCommand()

    /** Feature #6: Set Focus / Do Not Disturb mode across paired devices. */
    data class SetFocus(val mode: String) : Ec0CliCommand()

    /** Feature #7: Publish active browser tab + optional video timestamp via daemon IPC. */
    data class HandoffTab(
        val url: String,
        val title: String = "",
        val mediaPositionSec: Long = 0L,
    ) : Ec0CliCommand()

    /** Launch directly into the system tray without showing the main window (login autostart). */
    data object LaunchTray : Ec0CliCommand()

    /** Signal a running ec0 instance to bring its window to the foreground (or launch GUI). */
    data object ShowWindow : Ec0CliCommand()

    /** Signal a running ec0 instance to hide its window back to the system tray. */
    data object HideWindow : Ec0CliCommand()

    /** Signal a running ec0 instance to immediately push the current Linux clipboard to the phone. */
    data object SyncClipboard : Ec0CliCommand()

    /** Signal a running ec0 instance to ring the paired phone via Find My. */
    data object RingPhone : Ec0CliCommand()

    /** Handle an OS-dispatched `ec0://` or `ec0pair://` deep link URI. */
    data class OpenUri(val uri: String) : Ec0CliCommand()

    /** Global Linux desktop shortcut trigger: pops open the Quick Command Palette in running ec0. */
    data object OpenCommandPalette : Ec0CliCommand()

    /** Toggle Focus / Do Not Disturb mode via running daemon IPC. */
    data object ToggleDnd : Ec0CliCommand()

    companion object {
        fun parse(args: Array<String>): Ec0CliCommand = parse(args.toList())

        fun parse(args: List<String>): Ec0CliCommand {
            if (args.isEmpty()) return LaunchGui
            val first = args[0].trim()
            if (first.startsWith("ec0://", ignoreCase = true) || first.startsWith("ec0pair://", ignoreCase = true)) {
                return OpenUri(first)
            }
            return when (first) {
                "--send", "-s" -> {
                    val paths = mutableListOf<String>()
                    var peer: String? = null
                    var i = 1
                    while (i < args.size) {
                        when (args[i]) {
                            "--peer", "-p" -> {
                                require(i + 1 < args.size) { "Missing value after ${args[i]}" }
                                peer = args[i + 1]
                                i += 2
                            }
                            else -> {
                                paths.add(args[i])
                                i += 1
                            }
                        }
                    }
                    require(paths.isNotEmpty()) { "Usage: ec0 --send <file-or-dir...> [--peer <deviceId>]" }
                    SendFiles(paths = paths, targetPeer = peer)
                }

                "--mirror", "-m" -> {
                    var host: String? = null
                    var adbPort = 5555
                    var fps = 60
                    var bitrateKbps = 8_000
                    var i = 1
                    while (i < args.size) {
                        when (args[i]) {
                            "--host", "--serial" -> {
                                require(i + 1 < args.size) { "Missing value after ${args[i]}" }
                                val raw = args[i + 1]
                                if (':' in raw) {
                                    host = raw.substringBeforeLast(':')
                                    adbPort = raw.substringAfterLast(':').toIntOrNull() ?: 5555
                                } else {
                                    host = raw
                                }
                                i += 2
                            }
                            "--port" -> {
                                require(i + 1 < args.size) { "Missing value after --port" }
                                adbPort = args[i + 1].toInt()
                                i += 2
                            }
                            "--fps" -> {
                                require(i + 1 < args.size) { "Missing value after --fps" }
                                fps = args[i + 1].toInt()
                                i += 2
                            }
                            "--bitrate-kbps" -> {
                                require(i + 1 < args.size) { "Missing value after --bitrate-kbps" }
                                bitrateKbps = args[i + 1].toInt()
                                i += 2
                            }
                            else -> throw IllegalArgumentException("Unknown --mirror option: ${args[i]}")
                        }
                    }
                    val resolvedHost = requireNotNull(host) { "Usage: ec0 --mirror --host <phone-ip> [--port 5555]" }
                    StartMirror(
                        serialOrHost = resolvedHost,
                        adbPort = adbPort,
                        maxFps = fps,
                        bitrateKbps = bitrateKbps,
                    )
                }

                "--camera", "-c" -> {
                    var host: String? = null
                    var port = CamDroidConstants.DEFAULT_TCP_PORT
                    var backend = CameraBackend.CAMDROID_NATIVE
                    var v4l2Device = CamDroidConstants.DEFAULT_V4L2_DEVICE
                    var resolution = "1080p"
                    var fps = 30
                    var codec = "h264"
                    var front = false
                    var audio = true
                    var i = 1
                    while (i < args.size) {
                        when (args[i]) {
                            "--host" -> {
                                require(i + 1 < args.size) { "Missing value after --host" }
                                host = args[i + 1]
                                i += 2
                            }
                            "--port" -> {
                                require(i + 1 < args.size) { "Missing value after --port" }
                                port = args[i + 1].toInt()
                                i += 2
                            }
                            "--backend" -> {
                                require(i + 1 < args.size) { "Missing value after --backend" }
                                backend = when (args[i + 1].lowercase()) {
                                    "camdroid", "camdroid_native" -> CameraBackend.CAMDROID_NATIVE
                                    "scrcpy", "scrcpy_v4l2" -> CameraBackend.SCRCPY_V4L2_FALLBACK
                                    else -> throw IllegalArgumentException("Unsupported camera backend: ${args[i + 1]}")
                                }
                                i += 2
                            }
                            "--v4l2-device" -> {
                                require(i + 1 < args.size) { "Missing value after --v4l2-device" }
                                v4l2Device = args[i + 1]
                                i += 2
                            }
                            "--res", "--resolution" -> {
                                require(i + 1 < args.size) { "Missing value after ${args[i]}" }
                                resolution = args[i + 1]
                                i += 2
                            }
                            "--fps" -> {
                                require(i + 1 < args.size) { "Missing value after --fps" }
                                fps = args[i + 1].toInt()
                                i += 2
                            }
                            "--codec" -> {
                                require(i + 1 < args.size) { "Missing value after --codec" }
                                codec = args[i + 1]
                                i += 2
                            }
                            "--front" -> {
                                front = true
                                i += 1
                            }
                            "--no-audio" -> {
                                audio = false
                                i += 1
                            }
                            else -> throw IllegalArgumentException("Unknown --camera option: ${args[i]}")
                        }
                    }
                    val resolvedHost = requireNotNull(host) { "Usage: ec0 --camera --host <phone-ip>" }
                    StartCamera(
                        host = resolvedHost,
                        port = port,
                        backend = backend,
                        v4l2DevicePath = v4l2Device,
                        resolution = resolution,
                        fps = fps,
                        codec = codec,
                        frontCamera = front,
                        audio = audio,
                    )
                }

                "--install-desktop-integration" -> {
                    var targetDir: String? = null
                    var binPath: String? = null
                    var i = 1
                    while (i < args.size) {
                        when (args[i]) {
                            "--target-dir" -> {
                                require(i + 1 < args.size) { "Missing value after --target-dir" }
                                targetDir = args[i + 1]
                                i += 2
                            }
                            "--exec" -> {
                                require(i + 1 < args.size) { "Missing value after --exec" }
                                binPath = args[i + 1]
                                i += 2
                            }
                            else -> throw IllegalArgumentException("Unknown option: ${args[i]}")
                        }
                    }
                    InstallDesktopIntegration(
                        dataHomeDir = targetDir,
                        binaryExecPath = binPath ?: LinuxAutostartManager.detectCurrentExecPath(),
                    )
                }

                "--doctor" -> {
                    var json = false
                    for (opt in args.drop(1)) {
                        when (opt) {
                            "--json", "-j" -> json = true
                            else -> throw IllegalArgumentException("Unknown --doctor option: $opt")
                        }
                    }
                    Doctor(json = json)
                }
                "--version", "-v", "-V" -> Version
                "--help", "-h", "help" -> Help
                "--daemon", "-d" -> RunDaemon
                "--tray", "--background" -> LaunchTray
                "--show" -> ShowWindow
                "--hide" -> HideWindow
                "--sync-clipboard" -> SyncClipboard
                "--ring-phone" -> RingPhone
                "--status" -> DaemonStatus
                "--toggle-dnd" -> ToggleDnd
                "--auto-type-otp" -> AutoTypeOtp
                "--command-palette", "--palette" -> OpenCommandPalette
                "--mount-vfs" -> MountVfs(unmount = args.getOrNull(1) == "--unmount")
                "--focus" -> {
                    val mode = args.getOrNull(1)?.trim()?.lowercase()
                        ?: throw IllegalArgumentException("Usage: ec0 --focus <off|dnd|work|meeting|sleep>")
                    SetFocus(mode = mode)
                }
                "--handoff-tab" -> {
                    val url = args.getOrNull(1)?.trim()
                        ?: throw IllegalArgumentException("Usage: ec0 --handoff-tab <https-url> [--title <t>] [--pos <n>]")
                    var title = ""
                    var posSec = 0L
                    var i = 2
                    while (i < args.size) {
                        when (args[i]) {
                            "--title" -> {
                                require(i + 1 < args.size) { "Missing value after --title" }
                                title = args[i + 1]
                                i += 2
                            }
                            "--position-sec", "--pos" -> {
                                require(i + 1 < args.size) { "Missing value after ${args[i]}" }
                                posSec = args[i + 1].toLong().coerceAtLeast(0L)
                                i += 2
                            }
                            else -> throw IllegalArgumentException("Unknown --handoff-tab option: ${args[i]}")
                        }
                    }
                    HandoffTab(url = url, title = title, mediaPositionSec = posSec)
                }
                else -> throw IllegalArgumentException("Unrecognized CLI flag: $first")
            }
        }
    }
}

data class InstalledDesktopFiles(
    val freedesktopEntry: File,
    val dolphinServiceMenu: File,
    val nautilusScript: File,
    val nemoAction: File? = null,
)

/**
 * Generates and installs native Linux OS integrations so ec0 is always present
 * wherever you work without getting in the way:
 *   - Freedesktop `.desktop` with Dock/Dash right-click Desktop Actions & `ec0://` URL scheme
 *   - KDE Dolphin top-level ServiceMenu (AirDrop Send)
 *   - GNOME Files (Nautilus) AirDrop script
 *   - Cinnamon Nemo `.nemo_action`
 */
object LinuxDesktopIntegrationGenerator {
    fun buildFreedesktopEntry(binaryExecPath: String = "ec0"): String {
        val safeExec = LinuxAutostartManager.validateExecPath(binaryExecPath)
        return """
        [Desktop Entry]
        Type=Application
        Version=1.0
        Name=ec0 Continuity Hub
        GenericName=Cross-Device Continuity & AirDrop
        Comment=Invisible Android-Linux continuity: AirDrop, clipboard, OTP auto-type, webcam & focus sync
        Exec=$safeExec --send %F
        Icon=ec0
        Terminal=false
        Categories=Network;FileTransfer;Utility;
        MimeType=inode/directory;application/octet-stream;image/png;image/jpeg;video/mp4;text/plain;x-scheme-handler/ec0;x-scheme-handler/ec0pair;
        StartupNotify=true
        StartupWMClass=ec0
        Actions=CommandPalette;SyncClipboard;AutoTypeOtp;MountPhone;ToggleFocus;

        [Desktop Action CommandPalette]
        Name=Quick Command Palette
        Exec=$safeExec --command-palette

        [Desktop Action SyncClipboard]
        Name=Sync Clipboard Now
        Exec=$safeExec --sync-clipboard

        [Desktop Action AutoTypeOtp]
        Name=Auto-Type Latest 2FA Code
        Exec=$safeExec --auto-type-otp

        [Desktop Action MountPhone]
        Name=Mount Phone Storage (~/Ec0-Phone)
        Exec=$safeExec --mount-vfs

        [Desktop Action ToggleFocus]
        Name=Toggle Focus / Do Not Disturb
        Exec=$safeExec --toggle-dnd
        """.trimIndent() + "\n"
    }

    fun buildDolphinServiceMenu(binaryExecPath: String = "ec0"): String {
        val safeExec = LinuxAutostartManager.validateExecPath(binaryExecPath)
        return """
        [Desktop Entry]
        Type=Service
        X-KDE-ServiceTypes=KonqPopupMenu/Plugin
        MimeType=all/all;
        Actions=Ec0AirDropSend;
        X-KDE-Priority=TopLevel

        [Desktop Action Ec0AirDropSend]
        Name=Send to Android via ec0 AirDrop
        Icon=document-send
        Exec=$safeExec --send %F
        """.trimIndent() + "\n"
    }

    fun buildNautilusScript(binaryExecPath: String = "ec0"): String {
        val safeExec = LinuxAutostartManager.validateExecPath(binaryExecPath)
        return """
        #!/usr/bin/env sh
        # GNOME Files (Nautilus) AirDrop integration for ec0
        set -eu
        if [ -n "${'$'}{NAUTILUS_SCRIPT_SELECTED_FILE_PATHS:-}" ]; then
            set -f
            IFS='
        '
            set -- ${'$'}NAUTILUS_SCRIPT_SELECTED_FILE_PATHS
            set +f
            exec "$safeExec" --send "${'$'}@"
        else
            exec "$safeExec" --send "${'$'}@"
        fi
        """.trimIndent() + "\n"
    }

    fun buildNemoAction(binaryExecPath: String = "ec0"): String {
        val safeExec = LinuxAutostartManager.validateExecPath(binaryExecPath)
        return """
        [Nemo Action]
        Name=Send to Android via ec0 AirDrop
        Comment=Transfer selected files or folders over encrypted ec0 link
        Exec=$safeExec --send %F
        Icon-Name=document-send
        Selection=any
        Extensions=any;
        Quote=double
        """.trimIndent() + "\n"
    }

    fun buildSystemdUserUnit(binaryExecPath: String = "/usr/bin/ec0"): String {
        val safeExec = LinuxAutostartManager.validateExecPath(binaryExecPath)
        return """
        [Unit]
        Description=ec0 Continuity Background Daemon
        After=network-online.target graphical-session.target
        Wants=network-online.target

        [Service]
        Type=simple
        ExecStart=$safeExec --daemon
        Restart=on-failure
        RestartSec=3s
        NoNewPrivileges=true
        PrivateTmp=true
        ProtectSystem=strict
        ReadWritePaths=%h/.config/ec0 %h/Downloads %t/ec0

        [Install]
        WantedBy=default.target
        """.trimIndent() + "\n"
    }

    /**
     * Writes all desktop integration files under [xdgDataHome] (defaults
     * to `$XDG_DATA_HOME` or `~/.local/share`) and marks the Nautilus script executable.
     */
    fun install(
        xdgDataHome: File = defaultXdgDataHome(),
        binaryExecPath: String = LinuxAutostartManager.detectCurrentExecPath(),
    ): InstalledDesktopFiles {
        val appsDir = File(xdgDataHome, "applications").apply { mkdirs() }
        val dolphinDir = File(xdgDataHome, "kio/servicemenus").apply { mkdirs() }
        val nautilusDir = File(xdgDataHome, "nautilus/scripts").apply { mkdirs() }
        val nemoDir = File(xdgDataHome, "nemo/actions").apply { mkdirs() }

        val desktopFile = File(appsDir, "ec0-airdrop.desktop")
        desktopFile.writeText(buildFreedesktopEntry(binaryExecPath))

        val dolphinFile = File(dolphinDir, "ec0-airdrop.desktop")
        dolphinFile.writeText(buildDolphinServiceMenu(binaryExecPath))

        val nautilusFile = File(nautilusDir, "Send via ec0 AirDrop")
        nautilusFile.writeText(buildNautilusScript(binaryExecPath))
        nautilusFile.setExecutable(true, false)
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(
                nautilusFile.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        }

        val nemoFile = File(nemoDir, "ec0-airdrop.nemo_action")
        nemoFile.writeText(buildNemoAction(binaryExecPath))

        return InstalledDesktopFiles(
            freedesktopEntry = desktopFile,
            dolphinServiceMenu = dolphinFile,
            nautilusScript = nautilusFile,
            nemoAction = nemoFile,
        )
    }

    fun defaultXdgDataHome(): File {
        val xdg = System.getenv("XDG_DATA_HOME")?.trim().orEmpty()
        return if (xdg.isNotEmpty()) {
            File(xdg)
        } else {
            File(System.getProperty("user.home", "."), ".local/share")
        }
    }
}
