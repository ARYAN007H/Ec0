/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression test suite verifying fixes from the v1.0.0 release verification audit:
 *   - BUG-01: PersistentPinStore reloads TRUSTED_QR / TOFU_PINNED cleanly across restarts
 *   - BUG-02: Wayland Sidecar wf-recorder argv includes -y and -D to prevent silent hangs
 *   - BUG-03: Ec0CliCommand parses --toggle-dnd cleanly
 *   - BUG-05: VfsLoopbackWebDavServer prefers system /usr/bin/gio over Homebrew shims
 *   - BUG-06: LinuxDesktopIntegrationGenerator writes resolved exec path and chmod 0755 Nautilus script
 *   - BUG-08: SystemHealthDiagnosticsRunner default command runner avoids SIGPIPE false warnings
 *   - BUG-11: ClipboardSmartDetector classifies image MIME payloads as IMAGE instead of TEXT
 */
package ec0.core.engine

import ec0.core.engine.crypto.PersistentPinStore
import ec0.core.engine.crypto.TrustLevel
import ec0.core.engine.linux.Ec0CliCommand
import ec0.core.engine.linux.LinuxDesktopIntegrationGenerator
import ec0.core.engine.protocol.ClipboardContentKind
import ec0.core.engine.protocol.ClipboardSmartDetector
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.services.SidecarDisplayService
import ec0.core.engine.services.SystemHealthDiagnosticsRunner
import ec0.core.engine.services.VfsLoopbackWebDavServer
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReleaseAuditFixesTest {

    @Test
    fun bug01_persistentPinStoreReloadsTrustedQrAndTofuPinsFromDisk() {
        val dir = Files.createTempDirectory("ec0-pin-store-test").toFile()
        try {
            val file = File(dir, "pinned_peers.json")
            val keyA = ByteArray(32) { (it + 1).toByte() }
            val keyB = ByteArray(32) { (it + 40).toByte() }
            val idA = EngineIdentity.computeDeviceId(keyA)
            val idB = EngineIdentity.computeDeviceId(keyB)

            val writer = PersistentPinStore(storeFile = file, allowAutoTofuOnUnknownPeer = true)
            writer.verifyOrPin(idA, keyA, "Pixel 9", TrustLevel.TRUSTED_QR, nowMs = 1_700_000_000_000L)
            writer.verifyOrPin(idB, keyB, "Galaxy S25", TrustLevel.TOFU_PINNED, nowMs = 1_700_000_000_001L)

            val strictReader = PersistentPinStore(storeFile = file)
            val strictA = strictReader.get(idA)
            assertNotNull(strictA)
            assertEquals(TrustLevel.TRUSTED_QR, strictA.trustLevel)
            assertEquals("Pixel 9", strictA.alias)

            val tofuReader = PersistentPinStore(storeFile = file, allowAutoTofuOnUnknownPeer = true)
            val b = tofuReader.get(idB)
            assertNotNull(b)
            assertEquals(TrustLevel.TOFU_PINNED, b.trustLevel)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug02_sidecarWaylandWfRecorderArgvIncludesNonInteractiveAndNoDamageFlags() {
        val cmd = SidecarStartCommand(
            width = 1920,
            height = 1080,
            fps = 60,
            bitrateKbps = 8000,
            codec = "h264",
        )
        SidecarDisplayService().use { service ->
            val argv = service.buildSidecarWaylandEncoderArgv(
                cmd = cmd,
                outputName = "HEADLESS-2",
                tool = "wf-recorder",
            )
            assertEquals("wf-recorder", argv.first())
            assertTrue("-y" in argv, "wf-recorder argv must include -y to overwrite /dev/stdout non-interactively")
            assertTrue("-D" in argv, "wf-recorder argv must include -D (--no-damage) to prevent static headless stalls")
            assertTrue(argv.containsAll(listOf("-o", "HEADLESS-2")))
        }
    }

    @Test
    fun bug03_cliParserSupportsToggleDndFlag() {
        assertEquals(Ec0CliCommand.ToggleDnd, Ec0CliCommand.parse(arrayOf("--toggle-dnd")))
        assertEquals(Ec0CliCommand.SetFocus("sleep"), Ec0CliCommand.parse(arrayOf("--focus", "sleep")))
    }

    @Test
    fun bug05_resolveSystemGioExecutablePrefersSystemBinary() {
        val dir = Files.createTempDirectory("ec0-gio-test").toFile()
        try {
            val fakeSystemGio = File(dir, "gio").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
            val resolved = VfsLoopbackWebDavServer.resolveSystemGioExecutable(
                candidates = listOf(fakeSystemGio.absolutePath),
            )
            assertEquals(fakeSystemGio.absolutePath, resolved)
            assertEquals(
                "gio",
                VfsLoopbackWebDavServer.resolveSystemGioExecutable(candidates = listOf("/nonexistent/gio")),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug06_desktopIntegrationWritesAbsoluteBinaryPathAndExecutableNautilusScript() {
        val dir = Files.createTempDirectory("ec0-desktop-int-test").toFile()
        try {
            val binaryPath = "/opt/ec0/bin/ec0"
            val result = LinuxDesktopIntegrationGenerator.install(
                xdgDataHome = dir,
                binaryExecPath = binaryPath,
            )
            val nautilusScript = result.nautilusScript
            assertTrue(nautilusScript.isFile, "Nautilus script must be created")
            val content = nautilusScript.readText()
            assertTrue(content.contains(binaryPath), "Nautilus script must reference resolved binary path")
            val perms = Files.getPosixFilePermissions(nautilusScript.toPath())
            assertTrue(PosixFilePermission.OWNER_EXECUTE in perms, "Nautilus script must have +x owner permission")
            assertTrue(PosixFilePermission.GROUP_EXECUTE in perms, "Nautilus script must have +x group permission")
            assertTrue(PosixFilePermission.OTHERS_EXECUTE in perms, "Nautilus script must have +x others permission")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bug08_doctorDefaultCommandRunnerAvoidsSigpipeOnLargeOutput() {
        val exitCode = SystemHealthDiagnosticsRunner.defaultCommandRunner(
            listOf("sh", "-c", "yes ec0-doctor-line | head -n 4000"),
        )
        assertEquals(0, exitCode, "Command emitting multi-KB output must exit 0 without SIGPIPE (-13)")
    }

    @Test
    fun bug11_clipboardSmartDetectorClassifiesImageMimeCorrectly() {
        val png = ClipboardSmartDetector.detect("Screenshot (240 KB)", mime = "image/png")
        assertEquals(ClipboardContentKind.IMAGE, png.kind)

        val jpg = ClipboardSmartDetector.detect("IMG_2026.jpg", mime = "image/jpeg")
        assertEquals(ClipboardContentKind.IMAGE, jpg.kind)

        val text = ClipboardSmartDetector.detect("https://github.com/ARYAN007H/Ec0", mime = "text/plain")
        assertEquals(ClipboardContentKind.URL, text.kind)
    }
}
