/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * End-to-End Universal Control receiver on Android (`AccessibilityService`):
 *   - Protected by `android.permission.BIND_ACCESSIBILITY_SERVICE` with
 *     `android:exported="false"` in AndroidManifest.xml.
 *   - Accepts ONLY events forwarded in-process from `Ec0CompanionService` over
 *     an authenticated Ed25519 + X25519 + AES-256-GCM desktop session.
 *   - Maintains a clamped virtual pointer `(x, y)` in [VirtualCursorState] and
 *     dispatches taps / drags / scrolls via Android's `dispatchGesture` API.
 */
package ec0.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import ec0.core.engine.protocol.CursorHandoffCommand
import ec0.core.engine.protocol.InputPointerEvent
import ec0.core.engine.protocol.InputProtocol
import ec0.core.engine.protocol.PhoneTouchCommand
import ec0.core.engine.protocol.ScreenEdge
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Pure-Kotlin coordinate converter for Zero-ADB touch injection (100% JVM unit-testable).
 */
object PhoneTouchMapper {
    fun permilleToPixel(permille: Int, dimensionPx: Int): Float {
        val safeDim = dimensionPx.coerceIn(1, 8192)
        val clamped = permille.coerceIn(0, 1000)
        return ((clamped / 1000f) * (safeDim - 1)).coerceIn(0f, (safeDim - 1).toFloat())
    }
}

/**
 * Pure-Kotlin virtual cursor coordinate state machine (100% JVM unit-testable).
 * Keeps coordinates strictly clamped to `[0, width-1] x [0, height-1]` and prevents
 * pathological negative/overflow gesture durations or off-screen coordinates.
 */
class VirtualCursorState(
    initialWidth: Int = 1080,
    initialHeight: Int = 2400,
) {
    @Volatile
    var screenWidth: Int = initialWidth.coerceIn(1, 8192)
        private set

    @Volatile
    var screenHeight: Int = initialHeight.coerceIn(1, 8192)
        private set

    @Volatile
    var x: Float = screenWidth / 2f
        private set

    @Volatile
    var y: Float = screenHeight / 2f
        private set

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    var entryEdge: ScreenEdge? = null
        private set

    fun updateDisplaySize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            screenWidth = width.coerceIn(1, 8192)
            screenHeight = height.coerceIn(1, 8192)
            x = x.coerceIn(0f, (screenWidth - 1).toFloat())
            y = y.coerceIn(0f, (screenHeight - 1).toFloat())
        }
    }

    fun onHandoff(command: CursorHandoffCommand) {
        when (command.action) {
            CursorHandoffCommand.ACTION_ENTER -> {
                active = true
                entryEdge = command.edge
                val ratio = (command.positionPermille.coerceIn(0, 1000) / 1000f)
                when (command.edge) {
                    ScreenEdge.LEFT -> {
                        x = 4f.coerceAtMost((screenWidth - 1).toFloat())
                        y = (ratio * (screenHeight - 1)).coerceIn(0f, (screenHeight - 1).toFloat())
                    }
                    ScreenEdge.RIGHT -> {
                        x = (screenWidth - 5).coerceAtLeast(0).toFloat()
                        y = (ratio * (screenHeight - 1)).coerceIn(0f, (screenHeight - 1).toFloat())
                    }
                    ScreenEdge.TOP -> {
                        x = (ratio * (screenWidth - 1)).coerceIn(0f, (screenWidth - 1).toFloat())
                        y = 4f.coerceAtMost((screenHeight - 1).toFloat())
                    }
                    ScreenEdge.BOTTOM -> {
                        x = (ratio * (screenWidth - 1)).coerceIn(0f, (screenWidth - 1).toFloat())
                        y = (screenHeight - 5).coerceAtLeast(0).toFloat()
                    }
                }
            }
            CursorHandoffCommand.ACTION_LEAVE -> {
                active = false
                entryEdge = null
            }
        }
    }

    /**
     * Applies relative pointer motion and checks whether the pointer pushed back
     * past the edge from which it entered (signaling return to the desktop).
     */
    fun applyMoveWithReturnCheck(dx: Int, dy: Int): CursorMoveOutcome {
        val clampedDx = dx.coerceIn(-4000, 4000)
        val clampedDy = dy.coerceIn(-4000, 4000)
        val rawX = x + clampedDx
        val rawY = y + clampedDy
        val maxX = (screenWidth - 1).toFloat()
        val maxY = (screenHeight - 1).toFloat()
        val returnEdge = entryEdge
        val crossedReturnEdge = active && returnEdge != null && when (returnEdge) {
            ScreenEdge.LEFT -> rawX < -RETURN_OVERSHOOT_PX && clampedDx < 0
            ScreenEdge.RIGHT -> rawX > maxX + RETURN_OVERSHOOT_PX && clampedDx > 0
            ScreenEdge.TOP -> rawY < -RETURN_OVERSHOOT_PX && clampedDy < 0
            ScreenEdge.BOTTOM -> rawY > maxY + RETURN_OVERSHOOT_PX && clampedDy > 0
        }
        x = rawX.coerceIn(0f, maxX)
        y = rawY.coerceIn(0f, maxY)
        val permille = when (returnEdge) {
            ScreenEdge.LEFT, ScreenEdge.RIGHT, null ->
                ((y / maxY.coerceAtLeast(1f)) * 1000f).toInt().coerceIn(0, 1000)
            ScreenEdge.TOP, ScreenEdge.BOTTOM ->
                ((x / maxX.coerceAtLeast(1f)) * 1000f).toInt().coerceIn(0, 1000)
        }
        return CursorMoveOutcome(
            x = x,
            y = y,
            crossedReturnEdge = crossedReturnEdge,
            returnEdge = returnEdge,
            positionPermille = permille,
        )
    }

    fun applyMove(dx: Int, dy: Int): Pair<Float, Float> {
        val clampedDx = dx.coerceIn(-4000, 4000)
        val clampedDy = dy.coerceIn(-4000, 4000)
        x = (x + clampedDx).coerceIn(0f, (screenWidth - 1).toFloat())
        y = (y + clampedDy).coerceIn(0f, (screenHeight - 1).toFloat())
        return x to y
    }

    fun computeScrollStroke(scrollY: Int): Pair<Pair<Float, Float>, Pair<Float, Float>> {
        val clamped = scrollY.coerceIn(-20, 20)
        val deltaPx = clamped * 45f
        val startX = x.coerceIn(1f, (screenWidth - 2).coerceAtLeast(1).toFloat())
        val startY = y.coerceIn(1f, (screenHeight - 2).coerceAtLeast(1).toFloat())
        val endY = (startY + deltaPx).coerceIn(1f, (screenHeight - 2).coerceAtLeast(1).toFloat())
        return (startX to startY) to (startX to endY)
    }

    companion object {
        private const val RETURN_OVERSHOOT_PX = 14f
    }
}

data class CursorMoveOutcome(
    val x: Float,
    val y: Float,
    val crossedReturnEdge: Boolean,
    val returnEdge: ScreenEdge?,
    val positionPermille: Int,
)

class Ec0UniversalControlAccessibilityService : AccessibilityService() {

    private val log = Logger.getLogger("ec0.android.uc")
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cursorView: View? = null
    private var cursorLayoutParams: WindowManager.LayoutParams? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        refreshDisplayMetrics()
        log.info("Universal Control accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // ec0 never reads screen text or inspects other apps' UI hierarchy.
        // This service is strictly gesture-injection-only for Universal Control.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        hideCursorOverlay()
        if (activeInstance === this) {
            activeInstance = null
        }
        cursorState.onHandoff(
            CursorHandoffCommand(
                action = CursorHandoffCommand.ACTION_LEAVE,
                edge = ScreenEdge.RIGHT,
            ),
        )
        super.onDestroy()
    }

    private fun refreshDisplayMetrics() {
        runCatching {
            val dm = resources.displayMetrics
            cursorState.updateDisplaySize(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun updateCursorOverlay(x: Float, y: Float, visible: Boolean) {
        mainHandler.post {
            runCatching {
                val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                if (!visible) {
                    cursorView?.let { v -> runCatching { wm.removeView(v) } }
                    cursorView = null
                    cursorLayoutParams = null
                    return@post
                }
                val density = resources.displayMetrics.density
                val sizePx = (22f * density).toInt().coerceAtLeast(18)
                val half = sizePx / 2
                if (cursorView == null) {
                    val dot = View(this).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(0xE6FFFFFF.toInt())
                            setStroke((2f * density).toInt().coerceAtLeast(2), 0xFF09090B.toInt())
                        }
                    }
                    val params = WindowManager.LayoutParams(
                        sizePx,
                        sizePx,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        this.x = (x - half).toInt()
                        this.y = (y - half).toInt()
                    }
                    wm.addView(dot, params)
                    cursorView = dot
                    cursorLayoutParams = params
                } else {
                    val params = cursorLayoutParams ?: return@post
                    params.x = (x - half).toInt()
                    params.y = (y - half).toInt()
                    wm.updateViewLayout(cursorView, params)
                }
            }
        }
    }

    private fun hideCursorOverlay() {
        updateCursorOverlay(0f, 0f, visible = false)
    }

    private fun dispatchTap(tapX: Float, tapY: Float): Boolean {
        val path = Path().apply { moveTo(tapX, tapY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun dispatchSwipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 120L): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 500L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    companion object {
        private const val MASK_RIGHT_BUTTON = 1 shl 1
        private const val MASK_MIDDLE_BUTTON = 1 shl 2
        private const val DRAG_THRESHOLD_PX = 18f

        private val cursorState = VirtualCursorState()
        private val gestureInFlight = AtomicBoolean(false)

        @Volatile
        private var pointerDownAnchor: Pair<Float, Float>? = null

        @Volatile
        private var pointerDownButtonsMask: Int = 0

        @Volatile
        var onReturnToDesktopRequested: ((CursorHandoffCommand) -> Unit)? = null

        @Volatile
        private var activeInstance: Ec0UniversalControlAccessibilityService? = null

        fun isConnected(): Boolean = activeInstance != null

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            if (activeInstance != null) return true
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )
            }.getOrNull().orEmpty()
            val pkg = runCatching { context.packageName }.getOrDefault("ec0.android")
            val full = "$pkg/${Ec0UniversalControlAccessibilityService::class.java.name}"
            val short = "$pkg/.Ec0UniversalControlAccessibilityService"
            return enabled.split(':').any { token ->
                val t = token.trim()
                t == full || t == short
            }
        }

        fun openAccessibilitySettings(context: Context): Boolean = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        }.getOrDefault(false)

        fun onCursorHandoff(command: CursorHandoffCommand): Boolean {
            val service = activeInstance ?: return false
            service.refreshDisplayMetrics()
            pointerDownAnchor = null
            cursorState.onHandoff(command)
            service.updateCursorOverlay(cursorState.x, cursorState.y, visible = cursorState.active)
            return true
        }

        fun onRemotePointerEvent(event: InputPointerEvent): Boolean {
            val service = activeInstance ?: return false
            if (!cursorState.active) return false
            service.refreshDisplayMetrics()
            return when (event.action) {
                InputProtocol.POINTER_ACTION_MOVE -> {
                    val outcome = cursorState.applyMoveWithReturnCheck(event.dx, event.dy)
                    if (outcome.crossedReturnEdge && pointerDownAnchor == null) {
                        val leaveCmd = CursorHandoffCommand(
                            action = CursorHandoffCommand.ACTION_LEAVE,
                            edge = outcome.returnEdge ?: ScreenEdge.LEFT,
                            positionPermille = outcome.positionPermille,
                        )
                        cursorState.onHandoff(leaveCmd)
                        service.updateCursorOverlay(outcome.x, outcome.y, visible = false)
                        onReturnToDesktopRequested?.invoke(leaveCmd)
                    } else {
                        service.updateCursorOverlay(outcome.x, outcome.y, visible = true)
                    }
                    true
                }
                InputProtocol.POINTER_ACTION_DOWN -> {
                    when {
                        (event.buttonsMask and MASK_RIGHT_BUTTON) != 0 ->
                            service.performGlobalAction(GLOBAL_ACTION_BACK)
                        (event.buttonsMask and MASK_MIDDLE_BUTTON) != 0 ->
                            service.performGlobalAction(GLOBAL_ACTION_HOME)
                        else -> {
                            pointerDownAnchor = cursorState.x to cursorState.y
                            pointerDownButtonsMask = event.buttonsMask
                            true
                        }
                    }
                }
                InputProtocol.POINTER_ACTION_UP -> {
                    val down = pointerDownAnchor ?: return true
                    pointerDownAnchor = null
                    if ((pointerDownButtonsMask and (MASK_RIGHT_BUTTON or MASK_MIDDLE_BUTTON)) != 0) {
                        return true
                    }
                    if (!gestureInFlight.compareAndSet(false, true)) return false
                    try {
                        val dist = kotlin.math.hypot(
                            (cursorState.x - down.first).toDouble(),
                            (cursorState.y - down.second).toDouble(),
                        ).toFloat()
                        if (dist >= DRAG_THRESHOLD_PX) {
                            service.dispatchSwipe(down.first, down.second, cursorState.x, cursorState.y, durationMs = 160L)
                        } else {
                            service.dispatchTap(cursorState.x, cursorState.y)
                        }
                    } finally {
                        gestureInFlight.set(false)
                    }
                }
                InputProtocol.POINTER_ACTION_CLICK -> {
                    if (!gestureInFlight.compareAndSet(false, true)) return false
                    try {
                        when {
                            (event.buttonsMask and MASK_RIGHT_BUTTON) != 0 ->
                                service.performGlobalAction(GLOBAL_ACTION_BACK)
                            (event.buttonsMask and MASK_MIDDLE_BUTTON) != 0 ->
                                service.performGlobalAction(GLOBAL_ACTION_HOME)
                            else -> service.dispatchTap(cursorState.x, cursorState.y)
                        }
                    } finally {
                        gestureInFlight.set(false)
                    }
                }
                InputProtocol.POINTER_ACTION_SCROLL -> {
                    if (event.scrollY == 0) return true
                    val (start, end) = cursorState.computeScrollStroke(event.scrollY)
                    service.dispatchSwipe(start.first, start.second, end.first, end.second)
                }
                else -> true
            }
        }

        /**
         * Dispatches a Zero-ADB [PhoneTouchCommand] (normalized permille tap/swipe/scroll,
         * global Back/Home/Recents/Notifications/Lock, or focused text commit) via
         * Android's `AccessibilityService` without requiring USB or Wireless ADB.
         */
        fun onPhoneTouchCommand(command: PhoneTouchCommand): Boolean {
            val service = activeInstance ?: return false
            service.refreshDisplayMetrics()
            val w = cursorState.screenWidth
            val h = cursorState.screenHeight
            return when (command.action) {
                InputProtocol.TOUCH_ACTION_TAP -> {
                    val x = PhoneTouchMapper.permilleToPixel(command.xPermille, w)
                    val y = PhoneTouchMapper.permilleToPixel(command.yPermille, h)
                    service.dispatchTap(x, y)
                }
                InputProtocol.TOUCH_ACTION_SWIPE,
                InputProtocol.TOUCH_ACTION_SCROLL,
                -> {
                    val sx = PhoneTouchMapper.permilleToPixel(command.xPermille, w)
                    val sy = PhoneTouchMapper.permilleToPixel(command.yPermille, h)
                    val ex = PhoneTouchMapper.permilleToPixel(command.endXPermille, w)
                    val ey = PhoneTouchMapper.permilleToPixel(command.endYPermille, h)
                    service.dispatchSwipe(sx, sy, ex, ey, command.durationMs.toLong())
                }
                InputProtocol.TOUCH_ACTION_BACK -> service.performGlobalAction(GLOBAL_ACTION_BACK)
                InputProtocol.TOUCH_ACTION_HOME -> service.performGlobalAction(GLOBAL_ACTION_HOME)
                InputProtocol.TOUCH_ACTION_RECENTS -> service.performGlobalAction(GLOBAL_ACTION_RECENTS)
                InputProtocol.TOUCH_ACTION_NOTIFICATIONS -> service.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                InputProtocol.TOUCH_ACTION_LOCK -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        service.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                    } else {
                        false
                    }
                }
                InputProtocol.TOUCH_ACTION_TEXT -> {
                    val text = command.text ?: return false
                    commitText(text)
                }
                else -> false
            }
        }

        fun commitText(text: String): Boolean {
            val service = activeInstance ?: return false
            return runCatching {
                val root = service.rootInActiveWindow ?: return false
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
                val existing = focused.text?.toString().orEmpty()
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
                }
                focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
        }
    }
}
