/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Wireless Second Display ("Extended Sidecar") receiver for Android:
 *   - [AnnexBNalSplitter]: pure-Kotlin streaming Annex-B H.264/HEVC NAL unit
 *     parser (100% JVM unit-testable, zero Android framework dependency).
 *   - [Ec0SidecarStreamReceiver]: connects over LAN TCP to the paired desktop's
 *     authenticated `SidecarStreamServer` (`EC0S` + 16-byte one-shot token) and
 *     feeds Annex-B frames directly into a hardware `MediaCodec` bound to a
 *     zero-copy [Surface].
 *   - [SidecarDisplayActivity]: immersive landscape fullscreen secondary display
 *     that renders the desktop stream and forwards finger & stylus touch events
 *     (`SidecarTouchInputEvent`) back to the paired Linux workstation.
 */
package ec0.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import ec0.core.engine.protocol.SidecarStartCommand
import ec0.core.engine.protocol.SidecarTouchInputEvent
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Pure-Kotlin incremental Annex-B NAL unit splitter handling both 3-byte (`00 00 01`)
 * and 4-byte (`00 00 00 01`) start codes across arbitrary TCP chunk boundaries.
 */
class AnnexBNalSplitter(
    private val isHevc: Boolean = false,
) {
    private val buffer = ByteArrayOutputStream(65_536)

    data class NalUnit(
        val bytesWithStartCode: ByteArray,
        val nalType: Int,
        val isConfig: Boolean,
    )

    fun feed(chunk: ByteArray, length: Int = chunk.size): List<NalUnit> {
        if (length <= 0) return emptyList()
        buffer.write(chunk, 0, length)
        val data = buffer.toByteArray()
        val positions = findStartCodes(data)
        if (positions.size < 2) {
            if (data.size > MAX_BUFFER_BYTES) {
                buffer.reset()
            }
            return emptyList()
        }

        val out = ArrayList<NalUnit>(positions.size - 1)
        for (i in 0 until positions.size - 1) {
            val start = positions[i].first
            val startLen = positions[i].second
            val end = positions[i + 1].first
            if (end > start + startLen) {
                val nal = data.copyOfRange(start, end)
                val headerByte = data[start + startLen].toInt() and 0xFF
                val nalType = if (isHevc) (headerByte ushr 1) and 0x3F else headerByte and 0x1F
                val isConfig = if (isHevc) {
                    nalType == 32 || nalType == 33 || nalType == 34
                } else {
                    nalType == 7 || nalType == 8
                }
                out.add(NalUnit(nal, nalType, isConfig))
            }
        }

        val tailStart = positions.last().first
        buffer.reset()
        buffer.write(data, tailStart, data.size - tailStart)
        return out
    }

    fun reset() {
        buffer.reset()
    }

    companion object {
        private const val MAX_BUFFER_BYTES = 4 * 1024 * 1024

        internal fun findStartCodes(data: ByteArray): List<Pair<Int, Int>> {
            val found = ArrayList<Pair<Int, Int>>(8)
            var i = 0
            while (i + 3 <= data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (data[i + 2] == 1.toByte()) {
                        found.add(i to 3)
                        i += 3
                        continue
                    } else if (i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                        found.add(i to 4)
                        i += 4
                        continue
                    }
                }
                i++
            }
            return found
        }
    }
}

/**
 * Hardware-accelerated TCP -> MediaCodec -> Surface receiver for Extended Sidecar.
 */
class Ec0SidecarStreamReceiver(
    private val host: String,
    private val port: Int,
    private val tokenHex: String?,
    private val width: Int,
    private val height: Int,
    private val codecName: String,
    private val surface: Surface,
    private val onStatus: (String) -> Unit = {},
    private val onUnreachable: (String) -> Unit = {},
) : Closeable {

    private val log = Logger.getLogger("ec0.android.sidecar")
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeDecoder: MediaCodec? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({ runLoop() }, "ec0-sidecar-decoder").apply {
            isDaemon = true
            start()
        }
    }

    private fun runLoop() {
        val isHevc = codecName.equals("hevc", ignoreCase = true)
        val mime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        var attempt = 0
        var consecutiveFailures = 0
        while (running.get()) {
            attempt++
            onStatus(if (attempt == 1) "Connecting to $host:$port…" else "Reconnecting ($attempt/$MAX_AUTO_RETRIES)…")
            var sock: Socket? = null
            var decoder: MediaCodec? = null
            var receivedAnyFrame = false
            try {
                sock = Socket().apply {
                    tcpNoDelay = true
                    soTimeout = 10_000
                    connect(InetSocketAddress(host, port), 4_000)
                }
                activeSocket = sock

                // Authenticate with `EC0S` + 16-byte one-shot token if provided.
                if (!tokenHex.isNullOrBlank() && tokenHex.length == 32) {
                    val header = ByteArray(20)
                    header[0] = 'E'.code.toByte()
                    header[1] = 'C'.code.toByte()
                    header[2] = '0'.code.toByte()
                    header[3] = 'S'.code.toByte()
                    for (i in 0 until 16) {
                        header[4 + i] = tokenHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                    }
                    sock.getOutputStream().write(header)
                    sock.getOutputStream().flush()
                }

                decoder = MediaCodec.createDecoderByType(mime).apply {
                    val format = MediaFormat.createVideoFormat(mime, width, height)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
                    }
                    configure(format, surface, null, 0)
                    start()
                }
                activeDecoder = decoder
                onStatus("Connected · ${width}x${height} ${codecName.uppercase()}")

                val splitter = AnnexBNalSplitter(isHevc = isHevc)
                val input = sock.getInputStream()
                val readBuf = ByteArray(32 * 1024)
                val outInfo = MediaCodec.BufferInfo()
                var ptsUs = 0L

                while (running.get()) {
                    val n = input.read(readBuf)
                    if (n <= 0) break
                    receivedAnyFrame = true
                    consecutiveFailures = 0
                    val nals = splitter.feed(readBuf, n)
                    for (nal in nals) {
                        if (!running.get()) break
                        val inIdx = decoder.dequeueInputBuffer(15_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)
                            if (inBuf != null && inBuf.capacity() >= nal.bytesWithStartCode.size) {
                                inBuf.clear()
                                inBuf.put(nal.bytesWithStartCode)
                                val flags = if (nal.isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                                decoder.queueInputBuffer(inIdx, 0, nal.bytesWithStartCode.size, ptsUs, flags)
                                if (!nal.isConfig) ptsUs += 16_666L
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                            }
                        }
                        var outIdx = decoder.dequeueOutputBuffer(outInfo, 0L)
                        while (outIdx >= 0) {
                            decoder.releaseOutputBuffer(outIdx, true)
                            outIdx = decoder.dequeueOutputBuffer(outInfo, 0L)
                        }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    log.fine("Sidecar stream interrupted: ${e.message}")
                    if (!receivedAnyFrame) {
                        consecutiveFailures++
                    }
                    if (consecutiveFailures >= MAX_AUTO_RETRIES) {
                        running.set(false)
                        val msg = "Desktop stream unreachable ($host:$port). Check Linux firewall or Wayland screen recorder (wf-recorder)."
                        onStatus("Stream unreachable")
                        onUnreachable(msg)
                        break
                    } else {
                        onStatus("Waiting for desktop stream ($consecutiveFailures/$MAX_AUTO_RETRIES)…")
                    }
                }
            } finally {
                runCatching { decoder?.stop() }
                runCatching { decoder?.release() }
                if (activeDecoder === decoder) activeDecoder = null
                runCatching { sock?.close() }
                if (activeSocket === sock) activeSocket = null
            }

            if (running.get() && !receivedAnyFrame) {
                consecutiveFailures++
                if (consecutiveFailures >= MAX_AUTO_RETRIES) {
                    running.set(false)
                    val msg = "Desktop Sidecar stream closed without video ($host:$port). Verify wf-recorder or X11 display on PC."
                    onStatus("Stream closed")
                    onUnreachable(msg)
                    break
                }
            }

            if (running.get()) {
                runCatching { Thread.sleep(800L) }
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { activeSocket?.close() }
        activeSocket = null
        runCatching { workerThread?.interrupt() }
        workerThread = null
    }

    companion object {
        internal const val MAX_AUTO_RETRIES: Int = 6
    }
}

/**
 * Fullscreen landscape secondary display Activity for Extended Sidecar.
 * Renders the hardware-decoded desktop stream on a full-bleed [SurfaceView] and
 * streams normalized finger/stylus touch events back to the Linux workstation.
 */
class SidecarDisplayActivity : Activity() {

    private var surfaceView: SurfaceView? = null
    private var statusPill: TextView? = null
    private var errorOverlay: LinearLayout? = null
    private var errorDetailText: TextView? = null
    private var receiver: Ec0SidecarStreamReceiver? = null
    private var currentCommand: SidecarStartCommand? = null
    private var controlsVisible: Boolean = true
    private var toolbarContainer: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeInstance = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        currentCommand = Ec0CompanionService.activeSidecarCommand.value
        if (currentCommand == null) {
            finish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val sv = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            setOnTouchListener { view, event ->
                handleTouchEvent(view, event)
                true
            }
        }
        surfaceView = sv
        root.addView(sv)
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            applyAspectFitLayout(v.width, v.height)
        }

        val statusView = TextView(this).apply {
            text = "Connecting Sidecar display…"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(24, 12, 24, 12)
        }
        statusPill = statusView

        val disconnectBtn = TextView(this).apply {
            text = "Disconnect"
            setTextColor(Color.WHITE)
            textSize = 12f
            setBackgroundColor(0xCCDC2626.toInt())
            setPadding(28, 12, 28, 12)
            setOnClickListener {
                Ec0CompanionService.stopSidecarFromPhone()
                finish()
            }
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x9909090B.toInt())
            setPadding(8, 8, 8, 8)
            addView(statusView)
            addView(disconnectBtn)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = 20
                marginEnd = 20
            }
        }
        toolbarContainer = toolbar
        root.addView(toolbar)

        val errMsgView = TextView(this).apply {
            setTextColor(0xFFE4E4E7.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(32, 16, 32, 24)
        }
        errorDetailText = errMsgView

        val retryBtn = TextView(this).apply {
            text = "Retry Connection"
            setTextColor(Color.BLACK)
            textSize = 13f
            setBackgroundColor(0xFFFAFAFA.toInt())
            setPadding(36, 18, 36, 18)
            setOnClickListener {
                errorOverlay?.visibility = View.GONE
                surfaceView?.holder?.surface?.takeIf { it.isValid }?.let { startReceiverForSurface(it) }
            }
        }

        val errPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xE609090B.toInt())
            setPadding(48, 36, 48, 36)
            visibility = View.GONE
            addView(errMsgView)
            addView(retryBtn)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        errorOverlay = errPanel
        root.addView(errPanel)

        setContentView(root)
        enterImmersiveMode()

        sv.holder.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    startReceiverForSurface(holder.surface)
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    stopReceiver()
                }
            },
        )
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val updated = Ec0CompanionService.activeSidecarCommand.value
        if (updated == null) {
            finish()
        } else if (updated != currentCommand) {
            currentCommand = updated
            (surfaceView?.parent as? View)?.let { applyAspectFitLayout(it.width, it.height) }
            surfaceView?.holder?.surface?.takeIf { it.isValid }?.let { startReceiverForSurface(it) }
        }
    }

    private fun applyAspectFitLayout(containerW: Int, containerH: Int) {
        val sv = surfaceView ?: return
        val cmd = currentCommand ?: return
        val (fitW, fitH) = computeFittedSurfaceSize(containerW, containerH, cmd.width, cmd.height)
        val lp = sv.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != fitW || lp.height != fitH) {
            lp.width = fitW
            lp.height = fitH
            lp.gravity = Gravity.CENTER
            sv.layoutParams = lp
        }
    }

    override fun onDestroy() {
        stopReceiver()
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    private fun startReceiverForSurface(surface: Surface) {
        stopReceiver()
        val cmd = currentCommand ?: return
        val host = cmd.streamHost ?: Ec0CompanionService.connectedDesktopHost()
        if (host.isNullOrBlank()) {
            runOnUiThread {
                statusPill?.text = "No desktop host IP available"
                errorDetailText?.text = "No desktop host IP available for Sidecar display."
                errorOverlay?.visibility = View.VISIBLE
            }
            return
        }
        runOnUiThread { errorOverlay?.visibility = View.GONE }
        val rx = Ec0SidecarStreamReceiver(
            host = host,
            port = cmd.streamPort,
            tokenHex = cmd.streamTokenHex,
            width = cmd.width,
            height = cmd.height,
            codecName = cmd.codec,
            surface = surface,
            onStatus = { msg ->
                runOnUiThread {
                    statusPill?.text = msg
                    if (msg.startsWith("Connected") && controlsVisible) {
                        errorOverlay?.visibility = View.GONE
                        toolbarContainer?.postDelayed({
                            toolbarContainer?.alpha = 0.35f
                        }, 3_000L)
                    }
                }
            },
            onUnreachable = { errMsg ->
                runOnUiThread {
                    toolbarContainer?.alpha = 1f
                    errorDetailText?.text = errMsg
                    errorOverlay?.visibility = View.VISIBLE
                }
            },
        )
        receiver = rx
        rx.start()
    }

    private fun stopReceiver() {
        runCatching { receiver?.close() }
        receiver = null
    }

    private fun handleTouchEvent(view: View, event: MotionEvent) {
        val w = view.width.coerceAtLeast(1)
        val h = view.height.coerceAtLeast(1)
        val actionStr = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> "down"
            MotionEvent.ACTION_MOVE -> "move"
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> "up"
            MotionEvent.ACTION_CANCEL -> "cancel"
            MotionEvent.ACTION_HOVER_MOVE -> "hover"
            else -> return
        }
        val idx = event.actionIndex.coerceIn(0, (event.pointerCount - 1).coerceAtLeast(0))
        val pointerId = event.getPointerId(idx).coerceIn(0, 9)
        val x10k = ((event.getX(idx) / w.toFloat()) * 10_000f).toInt().coerceIn(0, 10_000)
        val y10k = ((event.getY(idx) / h.toFloat()) * 10_000f).toInt().coerceIn(0, 10_000)
        val pressure = (event.getPressure(idx) * 1000f).toInt().coerceIn(0, 1000)
        val tool = if (event.getToolType(idx) == MotionEvent.TOOL_TYPE_STYLUS) "stylus" else "finger"
        Ec0CompanionService.sendSidecarTouch(
            SidecarTouchInputEvent(
                action = actionStr,
                pointerId = pointerId,
                xPermille10k = x10k,
                yPermille10k = y10k,
                pressurePermille = pressure,
                toolType = tool,
            ),
        )
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    companion object {
        @Volatile
        private var activeInstance: SidecarDisplayActivity? = null

        fun closeIfOpen() {
            activeInstance?.let { act ->
                act.runOnUiThread { runCatching { act.finish() } }
            }
        }

        fun computeFittedSurfaceSize(
            containerW: Int,
            containerH: Int,
            videoW: Int,
            videoH: Int,
        ): Pair<Int, Int> {
            if (containerW <= 0 || containerH <= 0 || videoW <= 0 || videoH <= 0) {
                return containerW.coerceAtLeast(1) to containerH.coerceAtLeast(1)
            }
            val scale = minOf(containerW.toFloat() / videoW.toFloat(), containerH.toFloat() / videoH.toFloat())
            val fitW = (videoW * scale).toInt().coerceIn(1, containerW)
            val fitH = (videoH * scale).toInt().coerceIn(1, containerH)
            return fitW to fitH
        }
    }
}
