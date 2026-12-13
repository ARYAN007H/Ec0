/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Linux screen-edge barrier watcher for Universal Control.
 *
 * Samples local desktop pointer coordinates at ~60 Hz when enabled, detects
 * when the cursor hits the configured monitor edge (`LEFT`, `RIGHT`, `TOP`,
 * `BOTTOM`), triggers [UniversalControlService.evaluateLocalPointerAtEdge],
 * and streams relative pointer deltas to the connected Android peer until the
 * cursor returns across the opposite edge or the user triggers [forceReturnToLocal].
 *
 * Safe on headless environments (e.g. CI runners): gracefully falls back when
 * `GraphicsEnvironment.isHeadless()` is true.
 */
package ec0.core.engine.linux

import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.ScreenEdge
import ec0.core.engine.services.UniversalControlService
import ec0.core.engine.transport.Ec0Session
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Robot
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class ScreenPointerSample(
    val x: Int,
    val y: Int,
    val screenWidth: Int,
    val screenHeight: Int,
)

class LinuxScreenEdgeWatcher(
    private val universalControlService: UniversalControlService,
    private val activePeerProvider: () -> Pair<String, Ec0Session?>?,
    private val onRemotePointerDelta: (dx: Int, dy: Int) -> Unit = { _, _ -> },
    private val onHandoffChanged: (CursorHandoffCommand) -> Unit = {},
    private val pointerSampler: () -> ScreenPointerSample? = { defaultPointerSample() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val pollIntervalMs: Long = 16L,
    private val pointerWarper: ((x: Int, y: Int) -> Boolean)? = { x, y -> defaultPointerWarp(x, y) },
) : Closeable {

    private val running = AtomicBoolean(false)
    private val enabledEdge = AtomicReference<ScreenEdge?>(null)
    private var scheduler: ScheduledExecutorService? = null
    private var lastX: Int? = null
    private var lastY: Int? = null

    // Anchor-warp state (active on real desktops where pointerWarper succeeds).
    private var warpCaptureActive: Boolean = false
    private var anchorX: Int = 0
    private var anchorY: Int = 0
    private var lastScreenWidth: Int = 1920
    private var lastScreenHeight: Int = 1080
    private var entryReturnX: Int = 0
    private var entryReturnY: Int = 0
    private var virtualRemoteX: Float = 0f
    private var virtualRemoteY: Float = 0f
    private var virtualRemoteEdge: ScreenEdge = ScreenEdge.LEFT

    val currentEdge: ScreenEdge?
        get() = enabledEdge.get()

    val isRemoteActive: Boolean
        get() = universalControlService.activeRemotePeerId.value != null

    /**
     * Enables or disables the screen-edge watcher. Passing `null` disables
     * Universal Control and immediately returns pointer focus to local desktop.
     */
    fun configureEdge(edge: ScreenEdge?) {
        enabledEdge.set(edge)
        if (edge == null) {
            forceReturnToLocal()
            stopLoop()
        } else {
            universalControlService.setConfiguredEdge(edge)
            startLoopIfNeeded()
        }
    }

    /** Explicit escape hatch (e.g. Escape key or UI button) returning cursor to local desktop. */
    fun forceReturnToLocal() {
        val peer = activePeerProvider()
        if (universalControlService.activeRemotePeerId.value != null) {
            val cmd = universalControlService.returnCursorToLocal(
                session = peer?.second,
                positionPermille = computeReturnPermille(),
                nowMs = clockMs(),
            )
            restoreLocalCursorOnReturn(cmd.positionPermille)
            onHandoffChanged(cmd)
        }
        clearTrackingState()
    }

    /**
     * Called when the remote phone explicitly hands the cursor back (`ACTION_LEAVE`)
     * after the user pushes back across the phone's entry edge.
     */
    fun onRemoteReturnedToLocal(command: CursorHandoffCommand) {
        if (command.action != CursorHandoffCommand.ACTION_LEAVE) return
        restoreLocalCursorOnReturn(command.positionPermille)
        clearTrackingState()
        onHandoffChanged(command)
    }

    private fun clearTrackingState() {
        lastX = null
        lastY = null
        warpCaptureActive = false
    }

    private fun computeReturnPermille(): Int {
        val edge = enabledEdge.get() ?: ScreenEdge.RIGHT
        return when (edge) {
            ScreenEdge.LEFT, ScreenEdge.RIGHT ->
                ((virtualRemoteY / VIRTUAL_REMOTE_HEIGHT) * 1000f).toInt().coerceIn(0, 1000)
            ScreenEdge.TOP, ScreenEdge.BOTTOM ->
                ((virtualRemoteX / VIRTUAL_REMOTE_WIDTH) * 1000f).toInt().coerceIn(0, 1000)
        }
    }

    private fun restoreLocalCursorOnReturn(positionPermille: Int) {
        if (!warpCaptureActive) return
        val edge = enabledEdge.get() ?: return
        val ratio = positionPermille.coerceIn(0, 1000) / 1000f
        val w = lastScreenWidth.coerceAtLeast(100)
        val h = lastScreenHeight.coerceAtLeast(100)
        val margin = 36
        val targetX = when (edge) {
            ScreenEdge.LEFT -> margin.coerceAtMost(w - 1)
            ScreenEdge.RIGHT -> (w - 1 - margin).coerceAtLeast(0)
            ScreenEdge.TOP, ScreenEdge.BOTTOM -> (ratio * (w - 1)).toInt().coerceIn(margin, (w - 1 - margin).coerceAtLeast(margin))
        }
        val targetY = when (edge) {
            ScreenEdge.TOP -> margin.coerceAtMost(h - 1)
            ScreenEdge.BOTTOM -> (h - 1 - margin).coerceAtLeast(0)
            ScreenEdge.LEFT, ScreenEdge.RIGHT -> (ratio * (h - 1)).toInt().coerceIn(margin, (h - 1 - margin).coerceAtLeast(margin))
        }
        runCatching { pointerWarper?.invoke(targetX, targetY) }
    }

    /** Single deterministic tick — exposed as `internal` for unit testing without AWT threads. */
    internal fun pollOnce() {
        val edge = enabledEdge.get() ?: return
        val peer = activePeerProvider() ?: run {
            if (isRemoteActive) {
                universalControlService.returnCursorToLocal(session = null, nowMs = clockMs())
                clearTrackingState()
            }
            return
        }
        val sample = pointerSampler() ?: return
        lastScreenWidth = sample.screenWidth
        lastScreenHeight = sample.screenHeight
        val now = clockMs()

        if (universalControlService.activeRemotePeerId.value == null) {
            warpCaptureActive = false
            val entered = universalControlService.evaluateLocalPointerAtEdge(
                x = sample.x,
                y = sample.y,
                screenWidth = sample.screenWidth,
                screenHeight = sample.screenHeight,
                peerDeviceId = peer.first,
                session = peer.second,
                nowMs = now,
            )
            if (entered != null) {
                lastX = sample.x
                lastY = sample.y
                entryReturnX = sample.x
                entryReturnY = sample.y
                virtualRemoteEdge = entered.edge
                val ratio = entered.positionPermille.coerceIn(0, 1000) / 1000f
                when (entered.edge) {
                    ScreenEdge.LEFT -> {
                        virtualRemoteX = 8f
                        virtualRemoteY = ratio * VIRTUAL_REMOTE_HEIGHT
                    }
                    ScreenEdge.RIGHT -> {
                        virtualRemoteX = VIRTUAL_REMOTE_WIDTH - 8f
                        virtualRemoteY = ratio * VIRTUAL_REMOTE_HEIGHT
                    }
                    ScreenEdge.TOP -> {
                        virtualRemoteX = ratio * VIRTUAL_REMOTE_WIDTH
                        virtualRemoteY = 8f
                    }
                    ScreenEdge.BOTTOM -> {
                        virtualRemoteX = ratio * VIRTUAL_REMOTE_WIDTH
                        virtualRemoteY = VIRTUAL_REMOTE_HEIGHT - 8f
                    }
                }
                val cx = (sample.screenWidth / 2).coerceAtLeast(1)
                val cy = (sample.screenHeight / 2).coerceAtLeast(1)
                val warped = runCatching { pointerWarper?.invoke(cx, cy) == true }.getOrDefault(false)
                if (warped) {
                    warpCaptureActive = true
                    anchorX = cx
                    anchorY = cy
                    lastX = cx
                    lastY = cy
                }
                onHandoffChanged(entered)
            }
        } else if (warpCaptureActive) {
            // Anchor-warp mode: measure relative delta from center anchor so the desktop edge
            // never clamps mouse movement into the phone screen!
            val rawDx = sample.x - anchorX
            val rawDy = sample.y - anchorY
            if (rawDx == 0 && rawDy == 0) return

            val dx = rawDx.coerceIn(-256, 256)
            val dy = rawDy.coerceIn(-256, 256)

            // Re-center local pointer so subsequent mouse travel never hits desktop borders.
            runCatching { pointerWarper?.invoke(anchorX, anchorY) }

            val nextX = virtualRemoteX + dx
            val nextY = virtualRemoteY + dy
            val crossedBackToDesktop = when (virtualRemoteEdge) {
                ScreenEdge.LEFT -> nextX < -RETURN_EDGE_OVERSHOOT_PX && dx < 0
                ScreenEdge.RIGHT -> nextX > VIRTUAL_REMOTE_WIDTH + RETURN_EDGE_OVERSHOOT_PX && dx > 0
                ScreenEdge.TOP -> nextY < -RETURN_EDGE_OVERSHOOT_PX && dy < 0
                ScreenEdge.BOTTOM -> nextY > VIRTUAL_REMOTE_HEIGHT + RETURN_EDGE_OVERSHOOT_PX && dy > 0
            }

            if (crossedBackToDesktop) {
                val returnPermille = computeReturnPermille()
                val leftCmd = universalControlService.returnCursorToLocal(
                    session = peer.second,
                    positionPermille = returnPermille,
                    nowMs = now,
                )
                restoreLocalCursorOnReturn(returnPermille)
                clearTrackingState()
                onHandoffChanged(leftCmd)
            } else {
                virtualRemoteX = nextX.coerceIn(0f, VIRTUAL_REMOTE_WIDTH)
                virtualRemoteY = nextY.coerceIn(0f, VIRTUAL_REMOTE_HEIGHT)
                onRemotePointerDelta(dx, dy)
            }
        } else {
            // Non-warping fallback (headless / Wayland without warp permission).
            val prevX = lastX ?: sample.x
            val prevY = lastY ?: sample.y
            val dx = (sample.x - prevX).coerceIn(-256, 256)
            val dy = (sample.y - prevY).coerceIn(-256, 256)
            lastX = sample.x
            lastY = sample.y

            val pulledBack = when (edge) {
                ScreenEdge.LEFT -> sample.x > 24
                ScreenEdge.RIGHT -> sample.x < sample.screenWidth - 25
                ScreenEdge.TOP -> sample.y > 24
                ScreenEdge.BOTTOM -> sample.y < sample.screenHeight - 25
            }
            if (pulledBack) {
                val leftCmd = universalControlService.returnCursorToLocal(
                    session = peer.second,
                    nowMs = now,
                )
                onHandoffChanged(leftCmd)
                clearTrackingState()
            } else if (dx != 0 || dy != 0) {
                onRemotePointerDelta(dx, dy)
            }
        }
    }

    private fun startLoopIfNeeded() {
        if (!running.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ec0-edge-watcher").apply { isDaemon = true }
        }
        scheduler = exec
        exec.scheduleAtFixedRate(
            { runCatching { pollOnce() } },
            pollIntervalMs,
            pollIntervalMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun stopLoop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { scheduler?.shutdownNow() }
        scheduler = null
    }

    override fun close() {
        enabledEdge.set(null)
        stopLoop()
    }

    companion object {
        private const val VIRTUAL_REMOTE_WIDTH = 1080f
        private const val VIRTUAL_REMOTE_HEIGHT = 2400f
        private const val RETURN_EDGE_OVERSHOOT_PX = 18f

        @Volatile
        private var cachedHyprMonitorBounds: Pair<Int, Int>? = null
        @Volatile
        private var cachedHyprMonitorAtMs: Long = 0L
        @Volatile
        private var cachedRobot: Robot? = null

        fun defaultPointerSample(): ScreenPointerSample? {
            if (!System.getenv("HYPRLAND_INSTANCE_SIGNATURE").isNullOrBlank()) {
                hyprlandPointerSample()?.let { return it }
            }
            return defaultAwtPointerSample()
        }

        fun defaultPointerWarp(x: Int, y: Int): Boolean {
            if (!System.getenv("HYPRLAND_INSTANCE_SIGNATURE").isNullOrBlank()) {
                val res = runCatching {
                    SystemBinaryCommandExecutor.execute(
                        listOf("hyprctl", "dispatch", "movecursor", x.toString(), y.toString()),
                        timeoutMs = 250L,
                    )
                }.getOrNull()
                if (res != null && res.exitCode == 0) return true
            }
            if (GraphicsEnvironment.isHeadless()) return false
            return runCatching {
                val pointer = MouseInfo.getPointerInfo() ?: return false
                val bounds = pointer.device.defaultConfiguration.bounds
                val robot = cachedRobot ?: Robot().also { cachedRobot = it }
                robot.mouseMove(bounds.x + x, bounds.y + y)
                true
            }.getOrDefault(false)
        }

        internal fun parseHyprlandCursorPos(output: String, screenWidth: Int, screenHeight: Int): ScreenPointerSample? {
            val parts = output.trim().split(',')
            if (parts.size != 2) return null
            val x = parts[0].trim().toIntOrNull() ?: return null
            val y = parts[1].trim().toIntOrNull() ?: return null
            if (screenWidth <= 0 || screenHeight <= 0) return null
            return ScreenPointerSample(x = x, y = y, screenWidth = screenWidth, screenHeight = screenHeight)
        }

        private fun hyprlandPointerSample(): ScreenPointerSample? = runCatching {
            val now = System.currentTimeMillis()
            val bounds = cachedHyprMonitorBounds?.takeIf { now - cachedHyprMonitorAtMs < 5_000L }
                ?: run {
                    val mon = SystemBinaryCommandExecutor.execute(listOf("hyprctl", "monitors"), timeoutMs = 600L)
                    val match = Regex("(\\d{3,5})x(\\d{3,5})@").find(mon.stdoutUtf8)
                    val w = match?.groupValues?.get(1)?.toIntOrNull() ?: 1920
                    val h = match?.groupValues?.get(2)?.toIntOrNull() ?: 1080
                    (w to h).also {
                        cachedHyprMonitorBounds = it
                        cachedHyprMonitorAtMs = now
                    }
                }
            val pos = SystemBinaryCommandExecutor.execute(listOf("hyprctl", "cursorpos"), timeoutMs = 400L)
            if (pos.exitCode != 0) return null
            parseHyprlandCursorPos(pos.stdoutUtf8, bounds.first, bounds.second)
        }.getOrNull()

        fun defaultAwtPointerSample(): ScreenPointerSample? {
            if (GraphicsEnvironment.isHeadless()) return null
            return runCatching {
                val pointer = MouseInfo.getPointerInfo() ?: return null
                val loc = pointer.location
                val bounds = pointer.device.defaultConfiguration.bounds
                ScreenPointerSample(
                    x = loc.x - bounds.x,
                    y = loc.y - bounds.y,
                    screenWidth = bounds.width,
                    screenHeight = bounds.height,
                )
            }.getOrNull()
        }
    }
}
