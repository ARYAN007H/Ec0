/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.core.engine

import ec0.core.engine.linux.Ec0CliCommand
import ec0.core.engine.linux.LinuxAutostartManager
import ec0.core.engine.linux.LinuxDesktopIntegrationGenerator
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InvisibleContinuityIntegrationTest {

    @Test
    fun cliParsesInvisibleTrayAndQuickIpcCommands() {
        assertEquals(Ec0CliCommand.LaunchTray, Ec0CliCommand.parse(arrayOf("--tray")))
        assertEquals(Ec0CliCommand.LaunchTray, Ec0CliCommand.parse(arrayOf("--background")))
        assertEquals(Ec0CliCommand.ShowWindow, Ec0CliCommand.parse(arrayOf("--show")))
        assertEquals(Ec0CliCommand.HideWindow, Ec0CliCommand.parse(arrayOf("--hide")))
        assertEquals(Ec0CliCommand.SyncClipboard, Ec0CliCommand.parse(arrayOf("--sync-clipboard")))
        assertEquals(Ec0CliCommand.RingPhone, Ec0CliCommand.parse(arrayOf("--ring-phone")))
        assertEquals(
            Ec0CliCommand.OpenUri("ec0://handoff?url=https://example.com"),
            Ec0CliCommand.parse(arrayOf("ec0://handoff?url=https://example.com")),
        )
        assertEquals(
            Ec0CliCommand.OpenUri("ec0pair://pair?id=abc"),
            Ec0CliCommand.parse(arrayOf("ec0pair://pair?id=abc")),
        )
    }

    @Test
    fun autostartDesktopEntryUsesSupportedTrayFlag() {
        val entry = LinuxAutostartManager.buildDesktopEntry("/usr/bin/ec0")
        assertTrue(entry.contains("Exec=/usr/bin/ec0 --tray"))
        // Verify the generated flag parses cleanly in Ec0CliCommand (no startup crash).
        val parsed = Ec0CliCommand.parse(arrayOf("--tray"))
        assertEquals(Ec0CliCommand.LaunchTray, parsed)
    }

    @Test
    fun desktopIntegrationGeneratesDockActionsUrlSchemesAndNemoAction() {
        val tmpDir = createTempDirectory("ec0-xdg-test").toFile()
        try {
            val installed = LinuxDesktopIntegrationGenerator.install(
                xdgDataHome = tmpDir,
                binaryExecPath = "/usr/bin/ec0",
            )
            assertTrue(installed.freedesktopEntry.isFile)
            assertTrue(installed.dolphinServiceMenu.isFile)
            assertTrue(installed.nautilusScript.isFile)
            assertTrue(installed.nautilusScript.canExecute())
            val nemo = assertNotNull(installed.nemoAction)
            assertTrue(nemo.isFile)

            val desktopText = installed.freedesktopEntry.readText()
            assertTrue(desktopText.contains("x-scheme-handler/ec0;"))
            assertTrue(desktopText.contains("x-scheme-handler/ec0pair;"))
            assertTrue(desktopText.contains("Actions=CommandPalette;SyncClipboard;AutoTypeOtp;MountPhone;ToggleFocus;"))
            assertTrue(desktopText.contains("Exec=/usr/bin/ec0 --sync-clipboard"))
            assertTrue(desktopText.contains("Exec=/usr/bin/ec0 --auto-type-otp"))

            val nemoText = nemo.readText()
            assertTrue(nemoText.contains("[Nemo Action]"))
            assertTrue(nemoText.contains("Exec=/usr/bin/ec0 --send %F"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun desktopIntegrationRejectsShellMetacharacterInjectionInExecPath() {
        assertFailsWith<IllegalArgumentException> {
            LinuxDesktopIntegrationGenerator.buildFreedesktopEntry("/usr/bin/ec0; rm -rf /")
        }
        assertFailsWith<IllegalArgumentException> {
            LinuxDesktopIntegrationGenerator.buildNemoAction("/usr/bin/ec0\nExec=evil")
        }
        assertFailsWith<IllegalArgumentException> {
            LinuxDesktopIntegrationGenerator.buildDolphinServiceMenu("$(whoami)")
        }
    }
}
