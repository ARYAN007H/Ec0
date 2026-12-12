/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.core.engine.linux

import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.services.EmbeddedMirrorFrameReceiver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WaylandPortalAndHwDecodeTest {

    @Test
    fun waylandPortalValidatesSessionHandlesAndFormatsSafeArgv() {
        val commands = mutableListOf<List<String>>()
        val fakeExec = object : BinaryCommandExecutor {
            override fun execute(command: List<String>, stdin: ByteArray, timeoutMs: Long): BinaryCommandResult {
                commands += command
                return BinaryCommandResult(exitCode = 0, stdout = ByteArray(0), stderr = "")
            }
        }

        val sink = WaylandRemoteDesktopPortalSink(
            executor = fakeExec,
            envProvider = { key -> if (key == "WAYLAND_DISPLAY") "wayland-0" else null },
        )

        // Rejects unsafe / traversal / injection handles
        assertFalse(sink.attachSessionHandle("/org/freedesktop/portal/desktop/session/../evil"))
        assertFalse(sink.attachSessionHandle("/tmp/evil;rm -rf /"))

        // Accepts canonical RemoteDesktop session handle
        val handle = "/org/freedesktop/portal/desktop/session/1_42/ec0_sess_abc"
        assertTrue(sink.attachSessionHandle(handle))
        assertTrue(sink.isReady)

        sink.onPointerEvent(InputPointerEvent(action = InputProtocol.POINTER_ACTION_MOVE, dx = 99999, dy = -42))
        sink.onPointerEvent(InputPointerEvent(action = InputProtocol.POINTER_ACTION_CLICK, buttonsMask = 2))
        sink.onKeyEvent(InputKeyEvent(action = InputProtocol.KEY_ACTION_DOWN, keyCode = 28))

        assertEquals(4, commands.size) // 1 move + 2 click (down+up) + 1 key down
        assertTrue(commands[0].contains("org.freedesktop.portal.RemoteDesktop.NotifyPointerMotion"))
        assertTrue(commands[0].contains("10000.0")) // clamped!
        assertTrue(commands[1].contains("org.freedesktop.portal.RemoteDesktop.NotifyPointerButton"))
        assertTrue(commands[1].contains(UinputEvdevCodec.BTN_RIGHT.toInt().toString()))
        assertTrue(commands[3].contains("org.freedesktop.portal.RemoteDesktop.NotifyKeyboardKeycode"))

        // AdaptiveLinuxInputSink prefers active Wayland portal before fallback bridge
        val fallbackCalls = mutableListOf<List<String>>()
        val fallbackExec = object : BinaryCommandExecutor {
            override fun execute(command: List<String>, stdin: ByteArray, timeoutMs: Long): BinaryCommandResult {
                fallbackCalls += command
                return BinaryCommandResult(0, ByteArray(0), "")
            }
        }
        val adaptive = AdaptiveLinuxInputSink(
            uinputSink = null,
            fallbackBridge = LinuxInputInjectionBridge(
                executor = fallbackExec,
                backendProvider = { LinuxInputBackend.YDOTOOL_WAYLAND },
            ),
            waylandPortalSink = sink,
        )
        assertTrue(adaptive.usingWaylandPortal)
        adaptive.onPointerEvent(InputPointerEvent(action = InputProtocol.POINTER_ACTION_MOVE, dx = 5, dy = 5))
        assertEquals(0, fallbackCalls.size)
        assertEquals(5, commands.size)
    }

    @Test
    fun hardwareVideoDecoderProbeSelectsBestBackendAndFallsBackCleanly() {
        val parsed = LinuxHardwareVideoDecoderProbe.parseFfmpegHwaccels(
            """
            Hardware acceleration methods:
            vaapi
            cuda
            vulkan
            """.trimIndent(),
        )
        assertEquals(setOf("vaapi", "cuda", "vulkan"), parsed)

        // NVIDIA NVDEC wins when /dev/nvidiactl + cuda available
        val nvReport = LinuxHardwareVideoDecoderProbe.selectBestDecoder(
            ffmpegHwaccels = parsed,
            renderDevicePath = "/dev/dri/renderD128",
            nvidiaPresent = true,
        )
        assertEquals(HardwareVideoAccel.NVDEC, nvReport.selected)
        assertEquals(listOf("-hwaccel", "cuda"), LinuxHardwareVideoDecoderProbe.buildFfmpegHwDecodeArgs(nvReport))

        // Intel/AMD VA-API wins when no NVIDIA GPU
        val vaapiReport = LinuxHardwareVideoDecoderProbe.selectBestDecoder(
            ffmpegHwaccels = parsed,
            renderDevicePath = "/dev/dri/renderD128",
            nvidiaPresent = false,
        )
        assertEquals(HardwareVideoAccel.VAAPI, vaapiReport.selected)
        val ffmpegArgs = EmbeddedMirrorFrameReceiver.buildLowLatencyFfmpegArgs("ffmpeg", vaapiReport)
        assertTrue(ffmpegArgs.contains("-hwaccel"))
        assertTrue(ffmpegArgs.contains("vaapi"))
        assertTrue(ffmpegArgs.contains("/dev/dri/renderD128"))

        // Rejects unsafe render device path and falls back to software cleanly
        val badPathReport = LinuxHardwareVideoDecoderProbe.selectBestDecoder(
            ffmpegHwaccels = setOf("vaapi"),
            renderDevicePath = "/dev/dri/renderD128;evil",
            nvidiaPresent = false,
        )
        assertEquals(HardwareVideoAccel.SOFTWARE, badPathReport.selected)
        assertTrue(LinuxHardwareVideoDecoderProbe.buildFfmpegHwDecodeArgs(badPathReport).isEmpty())
    }
}
