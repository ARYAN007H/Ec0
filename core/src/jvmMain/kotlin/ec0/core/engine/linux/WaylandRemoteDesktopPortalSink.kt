/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Wayland FreeDesktop RemoteDesktop Portal input sink:
 *   - Uses `org.freedesktop.portal.RemoteDesktop` over the session D-Bus via strict
 *     discrete argv `gdbus` calls (zero shell interpolation).
 *   - Validates the returned D-Bus session object path against an allowlist regex
 *     before dispatching pointer/keyboard events.
 *   - Clamps pointer deltas/scroll and evdev keycodes identically to [LinuxInputInjectionBridge].
 */
package ec0.core.engine.linux

import ec0.core.engine.protocol.InputKeyEvent
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.services.InputEventSink
import java.util.concurrent.atomic.AtomicReference

class WaylandRemoteDesktopPortalSink(
    private val executor: BinaryCommandExecutor = SystemBinaryCommandExecutor,
    private val envProvider: (String) -> String? = { System.getenv(it) },
    initialSessionHandle: String? = null,
) : InputEventSink, AutoCloseable {

    private val sessionHandleRef = AtomicReference<String?>(
        initialSessionHandle?.takeIf { isValidSessionHandle(it) },
    )

    val activeSessionHandle: String?
        get() = sessionHandleRef.get()

    val isReady: Boolean
        get() = sessionHandleRef.get() != null

    /** Probes whether Wayland is active and the RemoteDesktop portal D-Bus interface responds. */
    fun isPortalAvailable(): Boolean {
        if (envProvider("WAYLAND_DISPLAY").isNullOrBlank()) return false
        val res = runCatching {
            executor.execute(
                listOf(
                    "gdbus", "introspect", "--session",
                    "--dest", PORTAL_DEST,
                    "--object-path", PORTAL_OBJECT_PATH,
                ),
                timeoutMs = 1_500L,
            )
        }.getOrNull() ?: return false
        return res.exitCode == 0 && res.stdoutUtf8.contains(REMOTE_DESKTOP_IFACE)
    }

    /**
     * Activates an already-negotiated RemoteDesktop portal session path after
     * strict allowlist validation.
     */
    fun attachSessionHandle(handle: String): Boolean {
        val clean = handle.trim()
        if (!isValidSessionHandle(clean)) return false
        sessionHandleRef.set(clean)
        return true
    }

    /** Builds the argv for `org.freedesktop.portal.RemoteDesktop.CreateSession`. */
    fun buildCreateSessionCommand(sessionToken: String): List<String> {
        val cleanToken = sanitizeToken(sessionToken)
        return listOf(
            "gdbus", "call", "--session",
            "--dest", PORTAL_DEST,
            "--object-path", PORTAL_OBJECT_PATH,
            "--method", "$REMOTE_DESKTOP_IFACE.CreateSession",
            "{'handle_token': <'ec0_req_$cleanToken'>, 'session_handle_token': <'ec0_sess_$cleanToken'>}",
        )
    }

    /** Builds discrete argv for pointer motion, button, or discrete axis events. */
    fun buildPointerCommands(sessionHandle: String, event: InputPointerEvent): List<List<String>> {
        if (!isValidSessionHandle(sessionHandle)) return emptyList()
        val dx = event.dx.coerceIn(LinuxInputInjectionBridge.MIN_AXIS_DELTA, LinuxInputInjectionBridge.MAX_AXIS_DELTA)
        val dy = event.dy.coerceIn(LinuxInputInjectionBridge.MIN_AXIS_DELTA, LinuxInputInjectionBridge.MAX_AXIS_DELTA)
        val scrollY = event.scrollY.coerceIn(LinuxInputInjectionBridge.MIN_AXIS_DELTA, LinuxInputInjectionBridge.MAX_AXIS_DELTA)
        return when (event.action) {
            InputProtocol.POINTER_ACTION_MOVE -> listOf(
                portalMethodCall(
                    method = "NotifyPointerMotion",
                    args = listOf(sessionHandle, "{}", dx.toDouble().toString(), dy.toDouble().toString()),
                ),
            )
            InputProtocol.POINTER_ACTION_DOWN -> listOf(
                portalMethodCall(
                    method = "NotifyPointerButton",
                    args = listOf(sessionHandle, "{}", mapEvdevButton(event.buttonsMask).toString(), "1"),
                ),
            )
            InputProtocol.POINTER_ACTION_UP -> listOf(
                portalMethodCall(
                    method = "NotifyPointerButton",
                    args = listOf(sessionHandle, "{}", mapEvdevButton(event.buttonsMask).toString(), "0"),
                ),
            )
            InputProtocol.POINTER_ACTION_CLICK -> {
                val btn = mapEvdevButton(event.buttonsMask).toString()
                listOf(
                    portalMethodCall("NotifyPointerButton", listOf(sessionHandle, "{}", btn, "1")),
                    portalMethodCall("NotifyPointerButton", listOf(sessionHandle, "{}", btn, "0")),
                )
            }
            InputProtocol.POINTER_ACTION_SCROLL -> {
                if (scrollY == 0) {
                    emptyList()
                } else {
                    listOf(
                        portalMethodCall(
                            method = "NotifyPointerAxisDiscrete",
                            args = listOf(sessionHandle, "{}", "0", (-scrollY).toString()),
                        ),
                    )
                }
            }
            else -> emptyList()
        }
    }

    /** Builds discrete argv for evdev keyboard keycode or ASCII commit-text events. */
    fun buildKeyCommands(sessionHandle: String, event: InputKeyEvent): List<List<String>> {
        if (!isValidSessionHandle(sessionHandle)) return emptyList()
        return when (event.action) {
            InputProtocol.KEY_ACTION_DOWN -> {
                val code = event.keyCode.coerceIn(LinuxInputInjectionBridge.MIN_KEY_CODE, LinuxInputInjectionBridge.MAX_KEY_CODE)
                listOf(portalMethodCall("NotifyKeyboardKeycode", listOf(sessionHandle, "{}", code.toString(), "1")))
            }
            InputProtocol.KEY_ACTION_UP -> {
                val code = event.keyCode.coerceIn(LinuxInputInjectionBridge.MIN_KEY_CODE, LinuxInputInjectionBridge.MAX_KEY_CODE)
                listOf(portalMethodCall("NotifyKeyboardKeycode", listOf(sessionHandle, "{}", code.toString(), "0")))
            }
            InputProtocol.KEY_ACTION_COMMIT_TEXT -> {
                val text = event.text?.takeIf { it.isNotEmpty() } ?: return emptyList()
                buildList {
                    for (ch in text.take(MAX_COMMIT_TEXT_CHARS)) {
                        val (code, shifted) = UinputEvdevCodec.asciiToKey(ch) ?: continue
                        val shiftCode = UinputEvdevCodec.KEY_LEFT_SHIFT.toInt().toString()
                        if (shifted) {
                            add(portalMethodCall("NotifyKeyboardKeycode", listOf(sessionHandle, "{}", shiftCode, "1")))
                        }
                        add(portalMethodCall("NotifyKeyboardKeycode", listOf(sessionHandle, "{}", code.toInt().toString(), "1")))
                        add(portalMethodCall("NotifyKeyboardKeycode", listOf(sessionHandle, "{}", code.toInt().toString(), "0")))
                        if (shifted) {
                            add(portalMethodCall("NotifyKeyboardKeycode", listOf(sessionHandle, "{}", shiftCode, "0")))
                        }
                    }
                }
            }
            else -> emptyList()
        }
    }

    override fun onPointerEvent(event: InputPointerEvent) {
        val handle = sessionHandleRef.get() ?: return
        for (cmd in buildPointerCommands(handle, event)) {
            val res = runCatching { executor.execute(cmd, timeoutMs = 800L) }.getOrNull()
            if (res == null || res.exitCode != 0) {
                sessionHandleRef.set(null)
                break
            }
        }
    }

    override fun onKeyEvent(event: InputKeyEvent) {
        val handle = sessionHandleRef.get() ?: return
        for (cmd in buildKeyCommands(handle, event)) {
            val res = runCatching { executor.execute(cmd, timeoutMs = 800L) }.getOrNull()
            if (res == null || res.exitCode != 0) {
                sessionHandleRef.set(null)
                break
            }
        }
    }

    override fun close() {
        val handle = sessionHandleRef.getAndSet(null) ?: return
        runCatching {
            executor.execute(
                listOf(
                    "gdbus", "call", "--session",
                    "--dest", PORTAL_DEST,
                    "--object-path", handle,
                    "--method", "org.freedesktop.portal.Session.Close",
                ),
                timeoutMs = 1_000L,
            )
        }
    }

    private fun portalMethodCall(method: String, args: List<String>): List<String> = buildList {
        add("gdbus")
        add("call")
        add("--session")
        add("--dest")
        add(PORTAL_DEST)
        add("--object-path")
        add(PORTAL_OBJECT_PATH)
        add("--method")
        add("$REMOTE_DESKTOP_IFACE.$method")
        addAll(args)
    }

    private fun mapEvdevButton(buttonsMask: Int): Int = when (buttonsMask) {
        2 -> UinputEvdevCodec.BTN_RIGHT.toInt()
        3, 4 -> UinputEvdevCodec.BTN_MIDDLE.toInt()
        else -> UinputEvdevCodec.BTN_LEFT.toInt()
    }

    companion object {
        const val PORTAL_DEST: String = "org.freedesktop.portal.Desktop"
        const val PORTAL_OBJECT_PATH: String = "/org/freedesktop/portal/desktop"
        const val REMOTE_DESKTOP_IFACE: String = "org.freedesktop.portal.RemoteDesktop"
        private const val MAX_COMMIT_TEXT_CHARS: Int = 256
        private val VALID_SESSION_HANDLE = Regex("^/org/freedesktop/portal/desktop/session/[A-Za-z0-9_/]{1,128}$")
        private val TOKEN_CLEAN = Regex("[^A-Za-z0-9_]")

        fun isValidSessionHandle(path: String): Boolean =
            VALID_SESSION_HANDLE.matches(path) && !path.contains("..")

        fun sanitizeToken(raw: String): String =
            TOKEN_CLEAN.replace(raw, "").take(32).ifEmpty { "default" }
    }
}
