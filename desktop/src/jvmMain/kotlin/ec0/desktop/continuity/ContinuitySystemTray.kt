/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Real AWT SystemTray attach for [ContinuityTrayController] — the controller
 * owns the state (window visibility, minimize-to-tray policy, menu model);
 * this class owns the java.awt plumbing. All AWT mutations run through
 * EventQueue (XWayland-legal). When SystemTray is unsupported (headless,
 * exotic WMs) the attach fails silently with a log line — the app stays a
 * normal window.
 */
package ec0.desktop.continuity

import java.awt.EventQueue
import java.awt.Image
import java.awt.PopupMenu
import java.awt.MenuItem
import java.awt.SystemTray
import java.awt.TrayIcon
import java.util.logging.Logger
import javax.imageio.ImageIO

class ContinuitySystemTray(
    private val controller: ContinuityTrayController,
    private val onQuit: () -> Unit,
    private val onSendClipboard: () -> Unit,
    private val onOpenCommandPalette: () -> Unit = {},
    private val onToggleMirror: () -> Unit = {},
    private val onToggleWebcam: () -> Unit = {},
    private val onRingPhone: () -> Unit = {},
    private val iconResourcePath: String = "/ec0.png",
    private val logger: Logger = Logger.getLogger("ContinuitySystemTray"),
) {
    private var trayIcon: TrayIcon? = null
    private var statusMenuItem: MenuItem? = null
    private var mirrorMenuItem: MenuItem? = null
    private var webcamMenuItem: MenuItem? = null

    /**
     * Adds the tray icon. Returns `true` when attached, `false` when the
     * platform has no tray or the icon resource is missing (never throws).
     */
    fun attach(): Boolean {
        if (!SystemTray.isSupported()) {
            logger.info("SystemTray not supported on this platform — tray skipped")
            return false
        }
        val image = loadIcon() ?: run {
            logger.warning("Tray icon resource $iconResourcePath missing — tray skipped")
            return false
        }
        try {
            val statusItem = MenuItem("ec0 — waiting for paired phone").apply { isEnabled = false }
            val mirrorItem = MenuItem("Start Screen Mirror").apply {
                addActionListener { onToggleMirror() }
            }
            val webcamItem = MenuItem("Start Continuity Camera").apply {
                addActionListener { onToggleWebcam() }
            }
            statusMenuItem = statusItem
            mirrorMenuItem = mirrorItem
            webcamMenuItem = webcamItem

            val popup = PopupMenu().apply {
                add(statusItem)
                addSeparator()
                add(MenuItem("Open Command Palette").apply {
                    addActionListener {
                        controller.setWindowVisible(true)
                        onOpenCommandPalette()
                    }
                })
                add(MenuItem("Show / Hide Dashboard").apply {
                    addActionListener { controller.setWindowVisible(!controller.windowVisible.value) }
                })
                addSeparator()
                add(mirrorItem)
                add(webcamItem)
                add(MenuItem("Ring Phone").apply {
                    addActionListener { onRingPhone() }
                })
                add(MenuItem("Send Clipboard Now").apply {
                    addActionListener { onSendClipboard() }
                })
                addSeparator()
                add(MenuItem("Quit ec0").apply {
                    addActionListener { onQuit() }
                })
            }
            val icon = TrayIcon(image, "ec0 — unified ecosystem", popup).apply {
                isImageAutoSize = true
                // Left-click toggles the dashboard; the popup menu is the right-click.
                addActionListener {
                    controller.setWindowVisible(!controller.windowVisible.value)
                }
            }
            EventQueue.invokeLater {
                runCatching {
                    SystemTray.getSystemTray().add(icon)
                    trayIcon = icon
                    val sni = ec0.core.engine.linux.LinuxAutostartManager().isStatusNotifierWatcherAvailable()
                    logger.info("System tray icon attached (Wayland StatusNotifierWatcher=$sni)")
                }.onFailure { logger.warning("Tray attach failed: ${it.message}") }
            }
            trayIcon = icon // set optimistically so remove() works even before the EDT runs
            return true
        } catch (e: Exception) {
            logger.warning("Tray attach failed: ${e.message}")
            return false
        }
    }

    /** Dynamically refreshes the tray tooltip and status header (e.g. live peer name & battery %). */
    fun updateTooltip(text: String) {
        val icon = trayIcon ?: return
        val safe = text.take(128)
        EventQueue.invokeLater {
            runCatching {
                icon.toolTip = safe
                statusMenuItem?.label = safe
            }
        }
    }

    /** Updates dynamic toggle labels in the tray menu for active Mirror/Webcam state. */
    fun updateActionStates(mirrorRunning: Boolean, webcamRunning: Boolean) {
        EventQueue.invokeLater {
            runCatching {
                mirrorMenuItem?.label = if (mirrorRunning) "Stop Screen Mirror" else "Start Screen Mirror"
                webcamMenuItem?.label = if (webcamRunning) "Stop Continuity Camera" else "Start Continuity Camera"
            }
        }
    }

    fun remove() {
        val icon = trayIcon ?: return
        EventQueue.invokeLater {
            runCatching { SystemTray.getSystemTray().remove(icon) }
        }
        trayIcon = null
        statusMenuItem = null
        mirrorMenuItem = null
        webcamMenuItem = null
    }

    private fun loadIcon(): Image? = runCatching {
        val stream = javaClass.getResourceAsStream(iconResourcePath) ?: return null
        ImageIO.read(stream)?.getScaledInstance(24, 24, Image.SCALE_SMOOTH)
    }.getOrNull()
}
