/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Lightweight, nearly-invisible full-screen AWT input trap active ONLY while
 * Universal Control has handed the cursor over to the paired phone.
 *
 * Captures:
 *   - Left / Right / Middle mouse button presses & releases (supporting both clicks and drags)
 *   - Mouse wheel scroll events
 *   - Keyboard typing (forwarded as remote text commit) & Escape (immediate return to desktop)
 *
 * Completely no-ops on headless environments (e.g., CI runners).
 */
package ec0.desktop.continuity

import ec0.core.engine.protocol.InputProtocol
import java.awt.Color
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Toolkit
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFrame
import javax.swing.SwingUtilities

class UniversalControlInputOverlay(
    private val onPointerEvent: (action: String, dx: Int, dy: Int, buttonsMask: Int, scrollY: Int) -> Unit,
    private val onTextCommit: (String) -> Unit,
    private val onEscapeReturn: () -> Unit,
) : Closeable {

    private val active = AtomicBoolean(false)

    @Volatile
    private var trapFrame: JFrame? = null

    fun setActive(enabled: Boolean) {
        if (GraphicsEnvironment.isHeadless()) return
        // On Wayland compositors (Hyprland, Sway, GNOME, KDE), creating an AWT JFrame
        // opens an XWayland window that tiling compositors split 50/50 and apply blur to.
        // Native Wayland edge polling (hyprctl / portal) handles cursor handoff cleanly without a trap JFrame.
        if (isWaylandSession()) {
            if (!enabled) active.set(false)
            return
        }
        if (enabled) {
            if (!active.compareAndSet(false, true)) return
            SwingUtilities.invokeLater { showOverlay() }
        } else {
            if (!active.compareAndSet(true, false)) return
            SwingUtilities.invokeLater { hideOverlay() }
        }
    }

    companion object {
        internal fun isWaylandSession(
            waylandDisplay: String? = System.getenv("WAYLAND_DISPLAY"),
            xdgSessionType: String? = System.getenv("XDG_SESSION_TYPE"),
        ): Boolean =
            !waylandDisplay.isNullOrBlank() ||
                xdgSessionType?.trim().equals("wayland", ignoreCase = true)
    }

    private fun showOverlay() {
        runCatching {
            val frame = trapFrame ?: createTrapFrame().also { trapFrame = it }
            val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
            val bounds = ge.defaultScreenDevice.defaultConfiguration.bounds
            frame.bounds = bounds
            frame.isVisible = true
            frame.toFront()
            frame.requestFocus()
        }
    }

    private fun hideOverlay() {
        runCatching {
            trapFrame?.isVisible = false
        }
    }

    private fun createTrapFrame(): JFrame {
        val frame = JFrame("ec0-universal-control-trap").apply {
            isUndecorated = true
            isAlwaysOnTop = true
            focusableWindowState = true
            type = java.awt.Window.Type.UTILITY
            // Nearly transparent (alpha = 1/255) so X11/XWayland still delivers pointer events
            // while remaining completely invisible to the user.
            runCatching { background = Color(0, 0, 0, 1) }
            runCatching {
                val blank = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
                cursor = Toolkit.getDefaultToolkit().createCustomCursor(blank, Point(0, 0), "ec0-hidden-cursor")
            }
        }

        val mouseListener = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val mask = buttonMaskFor(e)
                onPointerEvent(InputProtocol.POINTER_ACTION_DOWN, 0, 0, mask, 0)
            }

            override fun mouseReleased(e: MouseEvent) {
                val mask = buttonMaskFor(e)
                onPointerEvent(InputProtocol.POINTER_ACTION_UP, 0, 0, mask, 0)
            }

            override fun mouseWheelMoved(e: java.awt.event.MouseWheelEvent) {
                val scroll = (-e.wheelRotation).coerceIn(-10, 10)
                if (scroll != 0) {
                    onPointerEvent(InputProtocol.POINTER_ACTION_SCROLL, 0, 0, 0, scroll)
                }
            }
        }

        frame.addMouseListener(mouseListener)
        frame.addMouseWheelListener(mouseListener)
        frame.addKeyListener(
            object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode == KeyEvent.VK_ESCAPE) {
                        onEscapeReturn()
                    }
                }

                override fun keyTyped(e: KeyEvent) {
                    val ch = e.keyChar
                    if (ch != KeyEvent.CHAR_UNDEFINED && ch.code >= 32 && ch.code != 127) {
                        onTextCommit(ch.toString())
                    }
                }
            },
        )
        return frame
    }

    private fun buttonMaskFor(e: MouseEvent): Int = when (e.button) {
        MouseEvent.BUTTON3 -> 1 shl 1 // Right click -> Android Back
        MouseEvent.BUTTON2 -> 1 shl 2 // Middle click -> Android Home
        else -> 1 // Left click -> Tap / Drag
    }

    override fun close() {
        active.set(false)
        if (!GraphicsEnvironment.isHeadless()) {
            SwingUtilities.invokeLater {
                runCatching {
                    trapFrame?.isVisible = false
                    trapFrame?.dispose()
                    trapFrame = null
                }
            }
        }
    }
}
