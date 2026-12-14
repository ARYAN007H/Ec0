/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Regression suite covering real-world Linux Wayland/Hyprland, v4l2loopback
 * Continuity Camera, Zero-ADB Mirror, VFS WebDAV, and Remote Input fixes.
 */
package ec0.core.engine

import ec0.core.engine.linux.AdaptiveLinuxInputSink
import ec0.core.engine.linux.BinaryCommandExecutor
import ec0.core.engine.linux.BinaryCommandResult
import ec0.core.engine.linux.LinuxClipboardBridge
import ec0.core.engine.linux.LinuxDisplayServer
import ec0.core.engine.linux.LinuxInputBackend
import ec0.core.engine.linux.LinuxInputInjectionBridge
import ec0.core.engine.linux.LinuxScreenEdgeWatcher
import ec0.core.engine.linux.UinputEventSink
import ec0.core.engine.protocol.CameraEffectsCommand
import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.protocol.VfsEntryDto
import ec0.core.engine.protocol.VfsProtocol
import ec0.core.engine.services.CamDroidStreamConfig
import ec0.core.engine.services.CamDroidStreamReceiver
import ec0.core.engine.services.CameraStudioEffectsController
import ec0.core.engine.services.VfsLoopbackWebDavServer
import ec0.core.engine.services.VfsMountDataSource
import ec0.core.engine.services.VfsPhoneService
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopIntegrationRegressionTest {

    private class RecordingExecutor(
        private val responder: (List<String>, ByteArray) -> BinaryCommandResult,
    ) : BinaryCommandExecutor {
        val calls = mutableListOf<List<String>>()
        override fun execute(
            command: List<String>,
            stdin: ByteArray,
            timeoutMs: Long,
        ): BinaryCommandResult {
            calls.add(command)
            return responder(command, stdin)
        }
    }

    @Test
    fun waylandClipboardFallsBackToUntypedWlPasteForBrowserMimeTypes() {
        val exec = RecordingExecutor { argv, _ ->
            when (argv) {
                listOf("wl-paste", "--no-newline", "--type", "text/plain") ->
                    BinaryCommandResult(exitCode = 1, stdout = ByteArray(0), stderr = "No selection of type text/plain")
                listOf("wl-paste", "--no-newline") ->
                    BinaryCommandResult(exitCode = 0, stdout = "https://example.com/handoff".encodeToByteArray(), stderr = "")
                else -> BinaryCommandResult(exitCode = 1, stdout = ByteArray(0), stderr = "unexpected")
            }
        }
        val bridge = LinuxClipboardBridge(
            executor = exec,
            displayServerProvider = { LinuxDisplayServer.WAYLAND },
        )

        assertEquals("https://example.com/handoff", bridge.readCurrentText())
        assertTrue(exec.calls.contains(listOf("wl-paste", "--no-newline", "--type", "text/plain")))
        assertTrue(exec.calls.contains(listOf("wl-paste", "--no-newline")))
    }

    @Test
    fun continuityCameraLocksConstantOutputDimensionsAcrossAllStudioEffects() {
        val config = CamDroidStreamConfig(width = 1280, height = 720, fps = 30, codec = "h264")
        val effectSets = listOf(
            CameraEffectsCommand(),
            CameraEffectsCommand(centerStage = true),
            CameraEffectsCommand(portraitBlur = true),
            CameraEffectsCommand(deskView = true),
            CameraEffectsCommand(centerStage = true, portraitBlur = true),
        )

        for (fx in effectSets) {
            val receiver = CamDroidStreamReceiver(
                v4l2DevicePath = "/dev/video10",
                effectsProvider = { fx },
            )
            val argv = receiver.buildFfmpegArgv(config)
            assertTrue(argv.contains("-probesize") && argv.contains("32768"), "h264 must probe SPS/PPS reliably without stall: $argv")
            assertTrue(argv.contains("-analyzeduration") && argv.contains("100000"), "h264 must bound analyze duration: $argv")
            val vfIdx = argv.indexOf("-vf")
            assertTrue(vfIdx > 0 && vfIdx + 1 < argv.size, "must emit -vf filter chain for $fx")
            val vf = argv[vfIdx + 1]
            assertTrue(vf.contains("1280:720"), "output dimensions must stay locked at 1280x720 for $fx, got: $vf")
            assertTrue(vf.contains("format=yuyv422"), "v4l2 pixel format must be locked to yuyv422 for $fx, got: $vf")
        }

        // Studio effects helper also respects explicit target dimensions
        val chain = CameraStudioEffectsController().buildStudioVideoFilterChain(
            CameraEffectsCommand(deskView = true),
            targetWidth = 1920,
            targetHeight = 1080,
        )
        assertTrue(chain.any { it.contains("scale=1920:1080") }, "expected scale=1920:1080 in $chain")
    }

    @Test
    fun waylandInputBridgeFallsBackToWtypeAndHyprctlWhenYdotoolFails() {
        val exec = RecordingExecutor { argv, _ ->
            when (argv.firstOrNull()) {
                "ydotool" -> BinaryCommandResult(exitCode = 1, stdout = ByteArray(0), stderr = "ydotoold not running")
                "wtype" -> BinaryCommandResult(exitCode = 0, stdout = ByteArray(0), stderr = "")
                "hyprctl" -> if (argv.getOrNull(1) == "cursorpos") {
                    BinaryCommandResult(exitCode = 0, stdout = "500, 300\n".encodeToByteArray(), stderr = "")
                } else {
                    BinaryCommandResult(exitCode = 0, stdout = "ok".encodeToByteArray(), stderr = "")
                }
                else -> BinaryCommandResult(exitCode = 1, stdout = ByteArray(0), stderr = "")
            }
        }
        val bridge = LinuxInputInjectionBridge(
            executor = exec,
            backendProvider = { LinuxInputBackend.YDOTOOL_WAYLAND },
            envProvider = { key -> if (key == "HYPRLAND_INSTANCE_SIGNATURE") "test-sig" else null },
        )

        bridge.onKeyEvent(InputKeyEvent(action = InputProtocol.KEY_ACTION_COMMIT_TEXT, keyCode = 0, text = "hello"))
        assertTrue(exec.calls.contains(listOf("wtype", "--", "hello")))

        bridge.onPointerEvent(InputPointerEvent(action = InputProtocol.POINTER_ACTION_MOVE, dx = 25, dy = -15))
        assertTrue(exec.calls.contains(listOf("hyprctl", "cursorpos")))
        assertTrue(exec.calls.contains(listOf("hyprctl", "dispatch", "movecursor", "525", "285")))
    }

    @Test
    fun adaptiveInputSinkFallsBackImmediatelyWhenUinputHelperDies() {
        var helperAlive = true
        val fakeOut = ByteArrayOutputStream()
        val uinput = UinputEventSink(
            devicePath = "/dev/null",
            forceChannel = true,
            openChannel = { Channels.newChannel(fakeOut) },
            isAliveProvider = { helperAlive },
        )
        val exec = RecordingExecutor { argv, _ ->
            if (argv.firstOrNull() == "xdotool") {
                BinaryCommandResult(exitCode = 0, stdout = ByteArray(0), stderr = "")
            } else {
                BinaryCommandResult(exitCode = 1, stdout = ByteArray(0), stderr = "")
            }
        }
        val fallback = LinuxInputInjectionBridge(
            executor = exec,
            backendProvider = { LinuxInputBackend.XDOTOOL_X11 },
        )
        val adaptive = AdaptiveLinuxInputSink(uinputSink = uinput, fallbackBridge = fallback)
        try {
            assertTrue(adaptive.usingDirectUinput)
            helperAlive = false
            assertFalse(adaptive.usingDirectUinput)

            adaptive.onPointerEvent(InputPointerEvent(action = InputProtocol.POINTER_ACTION_MOVE, dx = 10, dy = 20))
            assertTrue(
                exec.calls.contains(listOf("xdotool", "mousemove_relative", "--", "10", "20")),
                "dead uinput helper must fall back to LinuxInputInjectionBridge, calls=${exec.calls}",
            )
        } finally {
            adaptive.close()
        }
    }

    @Test
    fun hyprlandCursorPosParserHandlesValidAndMalformedOutput() {
        val sample = LinuxScreenEdgeWatcher.parseHyprlandCursorPos("1919, 540\n", 1920, 1080)
        assertNotNull(sample)
        assertEquals(1919, sample.x)
        assertEquals(540, sample.y)
        assertEquals(1920, sample.screenWidth)
        assertEquals(1080, sample.screenHeight)

        assertNull(LinuxScreenEdgeWatcher.parseHyprlandCursorPos("invalid", 1920, 1080))
        assertNull(LinuxScreenEdgeWatcher.parseHyprlandCursorPos("10, 20", 0, 1080))
    }

    @Test
    fun webDavOpenCommandsIncludeAuthenticatedDolphinAndPreserveLegacyFallbacks() {
        val server = VfsLoopbackWebDavServer(
            dataSource = object : VfsMountDataSource {
                override fun listDirectory(relativePath: String): List<VfsEntryDto> = emptyList()
                override fun readFileBytes(relativePath: String): ByteArray? = null
            },
        )
        val port = server.start()
        try {
            val cmds = server.buildOpenInFileManagerCommands()
            assertTrue(
                cmds.any { it == listOf("dolphin", "webdav://ec0:${server.authToken}@127.0.0.1:$port/") },
                "should include authenticated loopback dolphin URI",
            )
            val expectedGio = VfsLoopbackWebDavServer.resolveSystemGioExecutable()
            assertTrue(cmds.any { it == listOf(expectedGio, "open", "dav://ec0@127.0.0.1:$port/") })
            assertTrue(cmds.any { it == listOf("kioclient", "exec", "webdav://ec0@127.0.0.1:$port/") })
        } finally {
            server.close()
        }
    }

    private fun wrapVfsList(path: String, seq: Long): Ec0Envelope = Ec0Envelope(
        msgType = Ec0EnvelopeCodec.TYPE_CMD,
        msgBody = buildJsonObject {
            put("cmd_type", VfsProtocol.CMD_VFS_LIST)
            put("cmd_body", buildJsonObject { put("path", path) })
        },
        timestamp = 1_700_000_000_000L,
        seq = seq,
        nonce = seq * 19L,
        sig = "test-sig",
    )

    @Test
    fun vfsPhoneServiceListsAppTransfersRootAndProvidesActionableHintForUngrantedRoots() {
        val tmpRoot = Files.createTempDirectory("ec0-vfs-transfers").toFile()
        try {
            val vfs = VfsPhoneService(
                rootsProvider = { mapOf("ec0-Transfers" to tmpRoot) },
                accessGranted = { true },
                deniedRootHint = { "grant 'All files access' in ec0 on your phone" },
            )
            val replies = mutableListOf<Pair<String, JsonObject>>()
            val rootEnv = wrapVfsList("/", seq = 1L)
            assertTrue(vfs.handleControlEnvelope("peer-1", rootEnv) { t, b -> replies.add(t to b) })
            assertEquals(VfsProtocol.INFO_VFS_DIR, replies.last().first)

            val dcimEnv = wrapVfsList("/DCIM/Camera", seq = 2L)
            assertTrue(vfs.handleControlEnvelope("peer-1", dcimEnv) { t, b -> replies.add(t to b) })
            assertEquals(VfsProtocol.INFO_VFS_ERROR, replies.last().first)
            val msg = (replies.last().second["message"] as? JsonPrimitive)?.content.orEmpty()
            assertTrue(msg.contains("All files access"), "expected actionable hint, got: $msg")
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
