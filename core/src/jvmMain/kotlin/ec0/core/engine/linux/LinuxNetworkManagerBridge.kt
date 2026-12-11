/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Linux Instant Hotspot NetworkManager bridge (argv-only, injection-safe `nmcli`
 * + USB tethering interface detector) and crash-safe AtomicFileWriter (`0600`).
 */
package ec0.core.engine.linux

import ec0.core.engine.protocol.HotspotStatusInfo
import ec0.core.engine.protocol.TransportFailoverProtocol
import ec0.core.engine.services.ExternalProcessLauncher
import ec0.core.engine.services.SystemProcessLauncher
import java.io.File
import java.io.FileOutputStream
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

data class HotspotConnectResult(
    val connected: Boolean,
    val method: String,
    val detail: String,
)

/**
 * Connects Linux desktops to an Android Instant Hotspot via argv-only `nmcli`
 * (never a shell) and detects active USB tethering interfaces (`usb0`, `rndis0`, `enp*u*`).
 */
object LinuxNetworkManagerBridge {
    private val USB_TETHER_REGEX = Regex("^(usb\\d+|rndis\\d+|enp\\d+s\\d+f?\\d*u\\d+.*|enx[0-9a-f]{12})$", RegexOption.IGNORE_CASE)

    fun detectUsbTetheringInterfaces(interfaceNames: Collection<String>): List<String> =
        interfaceNames.filter { USB_TETHER_REGEX.matches(it.trim()) }.sorted()

    fun detectActiveUsbTetheringInterfaces(): List<String> = runCatching {
        val names = mutableListOf<String>()
        val en = NetworkInterface.getNetworkInterfaces()
        while (en != null && en.hasMoreElements()) {
            val nic = en.nextElement()
            if (nic.isUp && !nic.isLoopback) {
                names.add(nic.name)
            }
        }
        detectUsbTetheringInterfaces(names)
    }.getOrDefault(emptyList())

    private val UNSAFE_SSID_CHARS = setOf(';', '|', '&', '$', '`', '<', '>', '(', ')', '\n', '\r', '\u0000')

    /**
     * Strictly validates SSID & passphrase via [TransportFailoverProtocol] before
     * constructing an argv-only `nmcli` invocation.
     */
    fun buildHotspotConnectCommand(ssid: String, passphrase: String?): List<String> {
        require(
            TransportFailoverProtocol.isValidSafeSsid(ssid) &&
                ssid.none { it in UNSAFE_SSID_CHARS || it.code < 32 },
        ) {
            "Refusing unsafe hotspot SSID"
        }
        return if (!passphrase.isNullOrBlank()) {
            require(
                TransportFailoverProtocol.isValidSafePassphrase(passphrase) &&
                    passphrase.none { it.code < 32 || it == '\u0000' },
            ) {
                "Refusing unsafe hotspot passphrase"
            }
            listOf("nmcli", "device", "wifi", "connect", ssid, "password", passphrase)
        } else {
            listOf("nmcli", "device", "wifi", "connect", ssid)
        }
    }

    fun joinHotspot(
        status: HotspotStatusInfo,
        launcher: ExternalProcessLauncher = SystemProcessLauncher,
        usbInterfaces: List<String> = detectActiveUsbTetheringInterfaces(),
    ): HotspotConnectResult {
        if (usbInterfaces.isNotEmpty()) {
            return HotspotConnectResult(
                connected = true,
                method = "usb_tether",
                detail = "USB tethering interface active (${usbInterfaces.first()})",
            )
        }
        val ssid = status.ssid?.trim()
        if (ssid.isNullOrEmpty()) {
            return HotspotConnectResult(
                connected = false,
                method = "none",
                detail = "Phone has not advertised an active hotspot SSID yet",
            )
        }
        val argv = runCatching { buildHotspotConnectCommand(ssid, status.passphrase) }
            .getOrElse { e ->
                return HotspotConnectResult(
                    connected = false,
                    method = "nmcli",
                    detail = e.message ?: "Invalid hotspot credentials",
                )
            }
        val result = runCatching {
            launcher.runBlockingCommand(argv, timeoutMs = 12_000L)
        }.getOrElse { e ->
            return HotspotConnectResult(
                connected = false,
                method = "nmcli",
                detail = "NetworkManager (nmcli) unavailable: ${e.message}",
            )
        }
        return if (result.exitCode == 0) {
            HotspotConnectResult(
                connected = true,
                method = "nmcli",
                detail = "Connected to phone hotspot '$ssid'",
            )
        } else {
            HotspotConnectResult(
                connected = false,
                method = "nmcli",
                detail = "nmcli failed (exit ${result.exitCode}): ${result.stderr.ifBlank { result.stdout }.take(180)}",
            )
        }
    }
}

/**
 * Crash-safe atomic file writer with `fsync` and strict POSIX `0600` permissions.
 * Prevents settings/pin/outbox corruption during sudden power loss or SIGKILL.
 */
object AtomicFileWriter {
    private val OWNER_RW = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
    )

    fun writeUtf8Atomically(target: File, content: String, ownerOnlyPermissions: Boolean = true) {
        writeBytesAtomically(target, content.encodeToByteArray(), ownerOnlyPermissions)
    }

    fun writeBytesAtomically(target: File, bytes: ByteArray, ownerOnlyPermissions: Boolean = true) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: File("."), ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (ownerOnlyPermissions) {
                runCatching { Files.setPosixFilePermissions(tmp.toPath(), OWNER_RW) }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }
}
