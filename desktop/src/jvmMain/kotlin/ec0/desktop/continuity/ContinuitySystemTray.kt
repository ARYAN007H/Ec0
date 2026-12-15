/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * macOS Menu Bar–grade Linux System Tray attach for [ContinuityTrayController].
 * All AWT mutations run through EventQueue (XWayland-legal). Exposes live
 * Continuity controls right in the OS tray — Auto-Type OTP, Handoff Tab resume,
 * bidirectional Focus/DND, Phone Storage (~/Phone) WebDAV mount, Mirror,
 * Continuity Camera, Ring Phone, and Clipboard Sync — so the user rarely needs
 * to open the main dashboard window at all.
 */
package ec0.desktop.continuity

import java.awt.EventQueue
import java.awt.Image
import java.awt.MenuItem
import java.awt.PopupMenu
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
    private val onAutoTypeOtp: () -> Unit = {},
    private val onToggleFocus: () -> Unit = {},
    private val onToggleVfsMount: () -> Unit = {},
    private val onOpenHandoffTab: () -> Unit = {},
    private val iconResourcePath: String = "/ec0.png",
    private val logger: Logger = Logger.getLogger("ContinuitySystemTray"),
) {
    private var trayIcon: TrayIcon? = null
    private var statusMenuItem: MenuItem? = null
    private var otpMenuItem: MenuItem? = null
    private var handoffMenuItem: MenuItem? = null
    private var focusMenuItem: MenuItem? = null
    private var vfsMenuItem: MenuItem? = null
    private var mirrorMenuItem: MenuItem? = null
    private var webcamMenuItem: MenuItem? = null

    /**
     * Adds the tray icon. Returns `true` when attached, `false` when the
     * platform has no tray or the icon resource is missing (never throws).
     */
    fun attach(): Boolean {
        return try {
            if (!SystemTray.isSupported()) {
                logger.info("SystemTray not supported on this platform — tray skipped")
                return false
            }
            val image = loadIcon() ?: run {
                logger.warning("Tray icon resource $iconResourcePath missing — tray skipped")
                return false
            }
            val statusItem = MenuItem("ec0 — waiting for paired phone").apply { isEnabled = false }
            val otpItem = MenuItem("Auto-Type Latest 2FA Code").apply {
                isEnabled = false
                addActionListener { onAutoTypeOtp() }
            }
            val handoffItem = MenuItem("No Phone Handoff Tab").apply {
                isEnabled = false
                addActionListener { onOpenHandoffTab() }
            }
            val focusItem = MenuItem("Enable Focus (Do Not Disturb)").apply {
                addActionListener { onToggleFocus() }
            }
            val vfsItem = MenuItem("Mount Phone Storage (~/Phone)").apply {
                addActionListener { onToggleVfsMount() }
            }
            val mirrorItem = MenuItem("Start Screen Mirror").apply {
                addActionListener { onToggleMirror() }
            }
            val webcamItem = MenuItem("Start Continuity Camera").apply {
                addActionListener { onToggleWebcam() }
            }
            statusMenuItem = statusItem
            otpMenuItem = otpItem
            handoffMenuItem = handoffItem
            focusMenuItem = focusItem
            vfsMenuItem = vfsItem
            mirrorMenuItem = mirrorItem
            webcamMenuItem = webcamItem

            val popup = PopupMenu().apply {
                add(statusItem)
                addSeparator()
                add(otpItem)
                add(handoffItem)
                add(MenuItem("Send Clipboard Now").apply {
                    addActionListener { onSendClipboard() }
                })
                addSeparator()
                add(focusItem)
                add(vfsItem)
                add(mirrorItem)
                add(webcamItem)
                add(MenuItem("Ring Phone").apply {
                    addActionListener { onRingPhone() }
                })
                addSeparator()
                add(MenuItem("Quick Command Palette").apply {
                    addActionListener {
                        controller.setWindowVisible(true)
                        onOpenCommandPalette()
                    }
                })
                add(MenuItem("Show / Hide Dashboard").apply {
                    addActionListener { controller.setWindowVisible(!controller.windowVisible.value) }
                })
                addSeparator()
                add(MenuItem("Quit ec0").apply {
                    addActionListener { onQuit() }
                })
            }
            val icon = TrayIcon(image, "ec0 — unified ecosystem", popup).apply {
                isImageAutoSize = true
                // Left-click toggles the dashboard; right-click opens the full Continuity menu.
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
            true
        } catch (t: Throwable) {
            logger.warning("Tray attach failed: ${t.message ?: t.javaClass.simpleName}")
            false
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

    /** Updates dynamic labels in the tray menu for active Mirror, Webcam, Focus, VFS, OTP, and Handoff state. */
    fun updateActionStates(
        mirrorRunning: Boolean,
        webcamRunning: Boolean,
        focusMode: String = "off",
        vfsMounted: Boolean = false,
        latestOtpCode: String? = null,
        handoffTabTitle: String? = null,
    ) {
        EventQueue.invokeLater {
            runCatching {
                mirrorMenuItem?.label = if (mirrorRunning) "Stop Screen Mirror" else "Start Screen Mirror"
                webcamMenuItem?.label = if (webcamRunning) "Stop Continuity Camera" else "Start Continuity Camera"
                focusMenuItem?.label = if (focusMode != "off") {
                    "Focus: ${focusMode.uppercase()} (Turn Off)"
                } else {
                    "Enable Focus (Do Not Disturb)"
                }
                vfsMenuItem?.label = if (vfsMounted) {
                    "Unmount Phone Storage (~/Phone)"
                } else {
                    "Mount Phone Storage (~/Phone)"
                }
                val otp = latestOtpCode?.trim()?.takeIf { it.isNotEmpty() }
                otpMenuItem?.isEnabled = otp != null
                otpMenuItem?.label = if (otp != null) {
                    "Auto-Type 2FA Code ($otp)"
                } else {
                    "Auto-Type 2FA Code (none)"
                }
                val tab = handoffTabTitle?.trim()?.takeIf { it.isNotEmpty() }
                handoffMenuItem?.isEnabled = tab != null
                handoffMenuItem?.label = if (tab != null) {
                    "Resume: ${tab.take(40)}"
                } else {
                    "No Phone Handoff Tab"
                }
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
        otpMenuItem = null
        handoffMenuItem = null
        focusMenuItem = null
        vfsMenuItem = null
        mirrorMenuItem = null
        webcamMenuItem = null
    }

    private fun loadIcon(): Image? = runCatching {
        val stream = javaClass.getResourceAsStream(iconResourcePath) ?: return null
        ImageIO.read(stream)?.getScaledInstance(24, 24, Image.SCALE_SMOOTH)
    }.getOrNull()
}
