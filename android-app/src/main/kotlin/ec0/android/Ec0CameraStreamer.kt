/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * ec0's phone-side Continuity Camera streamer: turns any CameraX-capable Android
 * phone into a 1080p30/60 token-gated virtual webcam for the paired desktop.
 *
 * Key properties:
 *   - Honors desktop-requested profile (`720p`, `1080p`, `1440p`/`2k`, `4k` @ 30/60 fps)
 *     via [parseCameraProfile], defaulting to crisp 1080p30 MJPEG (quality 80).
 *   - Row-slice bulk `ByteBuffer.get` copies + reusable frame buffers on the
 *     single-threaded analyzer executor to keep GC pressure minimal at 1080p.
 *   - Two-stage latest-wins frame drop policy (analyzer throttle + single-slot
 *     server) so latency stays low even over congested Wi-Fi.
 *   - Token-gated arming ONLY via signed `cam.control.cmd` Start over the
 *     AEAD-encrypted engine session.
 */
package ec0.android

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import ec0.core.engine.protocol.CamDroidConstants
import ec0.core.engine.protocol.CamDroidControlCommand
import ec0.core.engine.protocol.CameraBackend
import ec0.core.engine.protocol.CameraStatusInfo
import ec0.core.engine.protocol.CameraStreamState
import ec0.core.engine.services.CamDroidArmResult
import ec0.core.engine.services.CamDroidFrameSource
import ec0.core.engine.services.CamDroidStreamServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Parsed camera capture profile (pure Kotlin, unit-testable without android.jar). */
data class CameraCaptureProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val label: String,
)

/**
 * Maps physical accelerometer orientation degrees (from [OrientationEventListener])
 * to a CameraX [Surface] rotation constant, honoring landscape phone mounting even
 * when Android auto-rotate is locked or the service runs headless in the background.
 */
fun resolveCameraTargetRotation(
    sensorOrientationDeg: Int,
    fallbackDisplayRotation: Int = Surface.ROTATION_0,
): Int {
    if (sensorOrientationDeg < 0) return fallbackDisplayRotation
    val norm = ((sensorOrientationDeg % 360) + 360) % 360
    return when {
        norm in 45 until 135 -> Surface.ROTATION_270
        norm in 135 until 225 -> Surface.ROTATION_180
        norm in 225 until 315 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }
}

/**
 * Resolves a wire resolution string (`"720p"`, `"1080p"`, `"1440p"`, `"2k"`, `"4k"`,
 * `"1920x1080"`, etc.) and requested FPS into concrete dimensions clamped by [maxFpsCeiling].
 */
fun parseCameraProfile(
    resolution: String,
    requestedFps: Int,
    maxFpsCeiling: Int = 60,
): CameraCaptureProfile {
    val norm = resolution.trim().lowercase()
    val (w, h, label) = when (norm) {
        "480p", "640x480" -> Triple(640, 480, "480p")
        "720p", "1280x720" -> Triple(1280, 720, "720p")
        "1080p", "1920x1080" -> Triple(1920, 1080, "1080p")
        "1440p", "2k", "2560x1440" -> Triple(2560, 1440, "1440p")
        "4k", "2160p", "3840x2160" -> Triple(3840, 2160, "4k")
        else -> {
            val match = Regex("^(\\d{3,4})x(\\d{3,4})$").matchEntire(norm)
            if (match != null) {
                val pw = match.groupValues[1].toInt().coerceIn(320, 3840)
                val ph = match.groupValues[2].toInt().coerceIn(240, 2160)
                Triple(pw, ph, "${pw}x${ph}")
            } else {
                Triple(1920, 1080, "1080p")
            }
        }
    }
    val fps = requestedFps.coerceIn(15, maxFpsCeiling.coerceIn(15, 60))
    return CameraCaptureProfile(width = w, height = h, fps = fps, label = label)
}

/** Pure-Kotlin H.264 hardware encoder config & bitrate planner (unit-testable without android.jar). */
data class HardwareH264Config(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val iFrameIntervalSec: Int = 1,
) {
    companion object {
        fun forProfile(width: Int, height: Int, fps: Int): HardwareH264Config {
            // H.264 requires even dimensions; clamp to safe macroblock-aligned bounds.
            val w = (width.coerceIn(320, 3840) and 1.inv()).coerceAtLeast(320)
            val h = (height.coerceIn(240, 2160) and 1.inv()).coerceAtLeast(240)
            val clampedFps = fps.coerceIn(15, 60)
            val pixels = w.toLong() * h.toLong()
            val baseBitrate = when {
                pixels >= 3840L * 2160L -> 14_000_000
                pixels >= 2560L * 1440L -> 9_000_000
                pixels >= 1920L * 1080L -> 5_500_000
                else -> 3_000_000
            }
            val fpsScaled = if (clampedFps >= 50) (baseBitrate * 4) / 3 else baseBitrate
            return HardwareH264Config(
                width = w,
                height = h,
                fps = clampedFps,
                bitrateBps = fpsScaled.coerceIn(1_000_000, 20_000_000),
            )
        }

        fun selectEffectiveCodec(requestedCodec: String, hardwareEncoderAvailable: Boolean): String {
            val norm = requestedCodec.trim().lowercase()
            return if (norm == "h264" && hardwareEncoderAvailable) "h264" else "mjpeg"
        }

        /**
         * Prepends cached Annex-B SPS/PPS [configData] ahead of IDR keyframes so a
         * freshly-connected desktop `ffmpeg` pipeline decodes frame 1 immediately.
         */
        fun assembleAnnexBAccessUnit(
            frameData: ByteArray,
            isKeyFrame: Boolean,
            cachedSpsPps: ByteArray?,
        ): ByteArray {
            if (!isKeyFrame || cachedSpsPps == null || cachedSpsPps.isEmpty()) return frameData
            val combined = ByteArray(cachedSpsPps.size + frameData.size)
            cachedSpsPps.copyInto(combined, destinationOffset = 0)
            frameData.copyInto(combined, destinationOffset = cachedSpsPps.size)
            return combined
        }
    }
}

/**
 * Low-latency `MediaCodec` (`video/avc`) hardware encoder emitting Annex-B NALUs.
 * Reconfigures transparently if sensor rotation swaps portrait/landscape dimensions.
 */
internal class HardwareH264Encoder(
    initialWidth: Int,
    initialHeight: Int,
    private val fps: Int,
) : java.io.Closeable {
    private var codec: MediaCodec? = null
    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0
    private var spsPpsHeader: ByteArray? = null
    private var frameIndex: Long = 0L
    private var uRowScratch = ByteArray(0)
    private var vRowScratch = ByteArray(0)
    private var uvInterleavedScratch = ByteArray(0)
    private val bufferInfo = MediaCodec.BufferInfo()

    val isAvailable: Boolean get() = codec != null

    init {
        configure(initialWidth, initialHeight)
    }

    private fun configure(width: Int, height: Int): Boolean {
        releaseCodec()
        val cfg = HardwareH264Config.forProfile(width, height, fps)

        fun tryConfigure(strictLowLatency: Boolean): MediaCodec {
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, cfg.width, cfg.height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, cfg.iFrameIntervalSec)
                    if (strictLowLatency) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                        )
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                        }
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LATENCY, 0)
                        }
                    }
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                return encoder
            } catch (e: Exception) {
                runCatching { encoder.release() }
                throw e
            }
        }

        val encoder = runCatching { tryConfigure(strictLowLatency = true) }
            .recoverCatching { firstErr ->
                android.util.Log.w(
                    "ec0.camera",
                    "Retrying H.264 encoder without CBR/latency flags (${cfg.width}x${cfg.height}): ${firstErr.message}",
                )
                tryConfigure(strictLowLatency = false)
            }
            .getOrElse {
                android.util.Log.w("ec0.camera", "Hardware H.264 encoder unavailable (${cfg.width}x${cfg.height}): ${it.message}")
                releaseCodec()
                return false
            }

        codec = encoder
        configuredWidth = cfg.width
        configuredHeight = cfg.height
        spsPpsHeader = null
        frameIndex = 0L
        return true
    }

    /**
     * Encodes one rotated NV21 frame into an Annex-B H.264 access unit (or returns
     * `null` if the encoder buffered the frame).
     *
     * Uses `activeCodec.getInputImage(inputIdx)` with bulk row copies honoring each
     * plane's exact `rowStride` and `pixelStride`, and queues with `required` bytes
     * directly without calling `getInputBuffer(inputIdx)` (which invalidates the InputImage).
     */
    private val codecLock = Any()

    fun encodeNv21(nv21: ByteArray, width: Int, height: Int): ByteArray? {
        return synchronized(codecLock) {
            val targetW = width and 1.inv()
        val targetH = height and 1.inv()
        if (targetW < 320 || targetH < 240) return null
        if (codec == null || configuredWidth != targetW || configuredHeight != targetH) {
            if (!configure(targetW, targetH)) return null
        }
        val activeCodec = codec ?: return null

        val ySize = targetW * targetH
        val required = ySize + (ySize / 2)
        if (nv21.size < required) return null

        val inputIdx = activeCodec.dequeueInputBuffer(5_000L)
        if (inputIdx >= 0) {
            val inputImage = runCatching { activeCodec.getInputImage(inputIdx) }.getOrNull()
            if (inputImage != null && inputImage.planes.size >= 3) {
                try {
                    writeNv21ToInputImage(nv21, targetW, targetH, inputImage)
                } finally {
                    runCatching { inputImage.close() }
                }
                val ptsUs = (frameIndex++ * 1_000_000L) / fps.coerceAtLeast(1)
                activeCodec.queueInputBuffer(inputIdx, 0, required, ptsUs, 0)
            } else {
                // Device encoder doesn't expose InputImage — release cleanly and disable H.264 so caller falls back to MJPEG.
                runCatching { activeCodec.queueInputBuffer(inputIdx, 0, 0, 0L, 0) }
                android.util.Log.w("ec0.camera", "MediaCodec.getInputImage() returned null — falling back to MJPEG")
                releaseCodec()
                return null
            }
        }

        val emittedOut = ByteArrayOutputStream(32 * 1024)
        while (true) {
            val outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIdx < 0) break
            try {
                val outBuf = activeCodec.getOutputBuffer(outIdx)
                if (outBuf != null && bufferInfo.size > 0) {
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    val chunk = ByteArray(bufferInfo.size)
                    outBuf.get(chunk)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    if (isConfig) {
                        spsPpsHeader = chunk
                    } else {
                        val assembled = HardwareH264Config.assembleAnnexBAccessUnit(
                            frameData = chunk,
                            isKeyFrame = isKey,
                            cachedSpsPps = spsPpsHeader,
                        )
                        emittedOut.write(assembled)
                    }
                }
            } finally {
                activeCodec.releaseOutputBuffer(outIdx, false)
            }
        }
        if (emittedOut.size() > 0) emittedOut.toByteArray() else null
        }
    }

    /** Copies NV21 (Y + interleaved VU) into MediaCodec's planar/semi-planar YUV_420_888 InputImage. */
    private fun writeNv21ToInputImage(nv21: ByteArray, width: Int, height: Int, image: android.media.Image) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.position(0)
            yBuf.put(nv21, 0, width * height)
        } else if (yPixelStride == 1) {
            for (row in 0 until height) {
                yBuf.position(row * yRowStride)
                yBuf.put(nv21, row * width, width)
            }
        } else {
            for (row in 0 until height) {
                val dstBase = row * yRowStride
                val srcBase = row * width
                for (col in 0 until width) {
                    yBuf.put(dstBase + col * yPixelStride, nv21[srcBase + col])
                }
            }
        }

        val ySize = width * height
        val chromaW = width / 2
        val chromaH = height / 2
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        if (uPixelStride == 1 && vPixelStride == 1) {
            // Planar I420: de-interleave each NV21 row in Kotlin arrays, then bulk-put per row (1000x faster than per-pixel JNI)
            if (uRowScratch.size < chromaW) uRowScratch = ByteArray(chromaW)
            if (vRowScratch.size < chromaW) vRowScratch = ByteArray(chromaW)
            for (row in 0 until chromaH) {
                val srcRow = ySize + row * chromaW * 2
                for (col in 0 until chromaW) {
                    vRowScratch[col] = nv21[srcRow + col * 2]
                    uRowScratch[col] = nv21[srcRow + col * 2 + 1]
                }
                val uBase = row * uRowStride
                val vBase = row * vRowStride
                if (uBase + chromaW <= uBuf.limit()) {
                    uBuf.position(uBase)
                    uBuf.put(uRowScratch, 0, chromaW)
                }
                if (vBase + chromaW <= vBuf.limit()) {
                    vBuf.position(vBase)
                    vBuf.put(vRowScratch, 0, chromaW)
                }
            }
        } else if (uPixelStride == 2 && vPixelStride == 2) {
            // Semi-planar NV12 vs NV21: in Android MediaCodec InputImage, the leading chroma
            // plane has capacity == trailing plane capacity + 1 (offset 0 vs offset 1).
            val rowBytes = chromaW * 2
            val isNv12 = uBuf.capacity() > vBuf.capacity()
            val isNv21 = vBuf.capacity() > uBuf.capacity()
            if (isNv12) {
                if (uvInterleavedScratch.size < rowBytes) uvInterleavedScratch = ByteArray(rowBytes)
                for (row in 0 until chromaH) {
                    val srcRow = ySize + row * rowBytes
                    val uBase = row * uRowStride
                    if (uBase + rowBytes <= uBuf.limit()) {
                        var i = 0
                        while (i < rowBytes) {
                            uvInterleavedScratch[i] = nv21[srcRow + i + 1] // U
                            uvInterleavedScratch[i + 1] = nv21[srcRow + i] // V
                            i += 2
                        }
                        uBuf.position(uBase)
                        uBuf.put(uvInterleavedScratch, 0, rowBytes)
                    } else {
                        val vBase = row * vRowStride
                        for (col in 0 until chromaW) {
                            val uPos = uBase + col * 2
                            val vPos = vBase + col * 2
                            if (uPos < uBuf.limit()) uBuf.put(uPos, nv21[srcRow + col * 2 + 1])
                            if (vPos < vBuf.limit()) vBuf.put(vPos, nv21[srcRow + col * 2])
                        }
                    }
                }
            } else if (isNv21) {
                // Direct bulk copy: NV21 -> NV21 needs zero byte swapping
                for (row in 0 until chromaH) {
                    val srcRow = ySize + row * rowBytes
                    val vBase = row * vRowStride
                    if (vBase + rowBytes <= vBuf.limit()) {
                        vBuf.position(vBase)
                        vBuf.put(nv21, srcRow, rowBytes)
                    } else {
                        val uBase = row * uRowStride
                        for (col in 0 until chromaW) {
                            val uPos = uBase + col * 2
                            val vPos = vBase + col * 2
                            if (uPos < uBuf.limit()) uBuf.put(uPos, nv21[srcRow + col * 2 + 1])
                            if (vPos < vBuf.limit()) vBuf.put(vPos, nv21[srcRow + col * 2])
                        }
                    }
                }
            } else {
                for (row in 0 until chromaH) {
                    val srcRow = ySize + row * rowBytes
                    val uBase = row * uRowStride
                    val vBase = row * vRowStride
                    for (col in 0 until chromaW) {
                        val uPos = uBase + col * 2
                        val vPos = vBase + col * 2
                        if (uPos < uBuf.limit()) uBuf.put(uPos, nv21[srcRow + col * 2 + 1])
                        if (vPos < vBuf.limit()) vBuf.put(vPos, nv21[srcRow + col * 2])
                    }
                }
            }
        } else {
            for (row in 0 until chromaH) {
                val srcRow = ySize + row * chromaW * 2
                val uRowBase = row * uRowStride
                val vRowBase = row * vRowStride
                for (col in 0 until chromaW) {
                    val vVal = nv21[srcRow + col * 2]
                    val uVal = nv21[srcRow + col * 2 + 1]
                    val uPos = uRowBase + col * uPixelStride
                    val vPos = vRowBase + col * vPixelStride
                    if (uPos < uBuf.limit()) uBuf.put(uPos, uVal)
                    if (vPos < vBuf.limit()) vBuf.put(vPos, vVal)
                }
            }
        }
    }

    fun requestKeyFrame() {
        synchronized(codecLock) {
            val activeCodec = codec ?: return
            runCatching {
                val params = android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                activeCodec.setParameters(params)
            }
        }
    }

    fun updateBitrate(bitrateBps: Int) {
        synchronized(codecLock) {
            val activeCodec = codec ?: return
            runCatching {
                val params = android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps.coerceIn(500_000, 20_000_000))
                }
                activeCodec.setParameters(params)
            }
        }
    }

    private fun releaseCodec() {
        synchronized(codecLock) {
            val active = codec ?: return
            codec = null
            // Flush queued buffers before stop/release to avoid MediaCodec discarded-buffer warnings (L7).
            runCatching { active.flush() }
            runCatching { active.stop() }
            runCatching { active.release() }
        }
    }

    override fun close() {
        releaseCodec()
    }
}

/**
 * Owns the phone-side camera stream lifecycle. One [CamDroidStreamServer] at a
 * time; the ec0 companion callbacks delegate every `cam.control.cmd` here.
 */
class Ec0CameraStreamer(
    private val appContext: Context,
    private val streamPort: Int = CamDroidConstants.DEFAULT_TCP_PORT,
    private val captureWidth: Int = 1920,
    private val captureHeight: Int = 1080,
    /** Capture profile ceiling; the desktop's Start command selects 30 or 60 fps. */
    private val maxFps: Int = 60,
    private val jpegQuality: Int = 80,
    private val hasCameraPermission: () -> Boolean = {
        androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.CAMERA,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    },
) {
    private val lock = Any()
    private var server: CamDroidStreamServer? = null
    private var activeProfile: CameraCaptureProfile = CameraCaptureProfile(
        width = captureWidth,
        height = captureHeight,
        fps = maxFps.coerceAtMost(30),
        label = "${captureWidth}x${captureHeight}",
    )

    @Volatile
    private var frontCameraRequested: Boolean = false

    @Volatile
    private var flashEnabledState: Boolean = false

    @Volatile
    private var mirrorEnabledState: Boolean = false

    @Volatile
    private var zoomX100State: Long = 100L

    @Volatile
    private var exposureEvState: Int = 0

    @Volatile
    private var activeCodec: String = "h264"

    @Volatile
    private var liveSource: CameraXFrameSource? = null

    @Volatile
    private var lastSwitchCameraAtMs: Long = 0L

    /** Re-promote hook: Ec0CompanionService upgrades its FGS type on arming. */
    @Volatile
    var onArming: (() -> Unit)? = null

    private val _liveStatus = MutableStateFlow(
        CameraStatusInfo(
            state = CameraStreamState.IDLE,
            backend = CameraBackend.CAMDROID_NATIVE,
            port = streamPort,
            resolution = "${captureWidth}x${captureHeight}",
            fps = maxFps.coerceAtMost(30),
        ),
    )
    val liveStatus: StateFlow<CameraStatusInfo> = _liveStatus.asStateFlow()

    val isStreaming: Boolean
        get() = synchronized(lock) {
            val st = server?.snapshot?.state
            st == ec0.core.engine.services.CamDroidServerState.STREAMING ||
                st == ec0.core.engine.services.CamDroidServerState.ARMED
        }

    fun stopFromPhone() = synchronized(lock) {
        disarmLocked("stopped from phone")
    }

    fun handleCommand(command: CamDroidControlCommand): CameraStatusInfo? = synchronized(lock) {
        when (command) {
            is CamDroidControlCommand.Start -> armForStart(command)
            is CamDroidControlCommand.Stop -> {
                disarmLocked("stopped by desktop")
                CameraStatusInfo(
                    state = CameraStreamState.STOPPED,
                    backend = CameraBackend.CAMDROID_NATIVE,
                    port = streamPort,
                    codec = activeCodec,
                    resolution = "${activeProfile.width}x${activeProfile.height}",
                    fps = activeProfile.fps,
                    audioEnabled = false,
                    reason = "Stopped by desktop",
                )
            }
            is CamDroidControlCommand.SwitchCamera -> {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastSwitchCameraAtMs < SWITCH_CAMERA_DEBOUNCE_MS) {
                    return currentStatusLocked(reason = null)
                }
                lastSwitchCameraAtMs = nowMs
                frontCameraRequested = !frontCameraRequested
                if (frontCameraRequested) flashEnabledState = false
                liveSource?.setFacing(back = !frontCameraRequested)
                currentStatusLocked(reason = null).also { _liveStatus.value = it }
            }
            is CamDroidControlCommand.SetZoom -> {
                zoomX100State = command.zoomX100
                liveSource?.setZoom(command.zoomX100 / 100.0)
                currentStatusLocked(reason = null).also { _liveStatus.value = it }
            }
            is CamDroidControlCommand.SetFlash -> {
                flashEnabledState = command.enabled
                liveSource?.setTorch(command.enabled)
                currentStatusLocked(reason = null).also { _liveStatus.value = it }
            }
            is CamDroidControlCommand.SetExposure -> {
                exposureEvState = command.compensation
                liveSource?.setExposureCompensation(command.compensation)
                currentStatusLocked(reason = null).also { _liveStatus.value = it }
            }
            is CamDroidControlCommand.SetMirror -> {
                mirrorEnabledState = command.enabled
                currentStatusLocked(reason = null).also { _liveStatus.value = it }
            }
            is CamDroidControlCommand.SetBitrate -> {
                if (command.value > 0L) {
                    liveSource?.updateBitrate(command.value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
                currentStatusLocked(reason = null).also { _liveStatus.value = it }
            }
            is CamDroidControlCommand.RequestKeyframe -> {
                liveSource?.requestKeyFrame()
                currentStatusLocked(reason = null)
            }
            else -> null
        }
    }

    private fun currentStatusLocked(reason: String?): CameraStatusInfo = CameraStatusInfo(
        state = when (server?.snapshot?.state) {
            ec0.core.engine.services.CamDroidServerState.STREAMING -> CameraStreamState.STREAMING
            ec0.core.engine.services.CamDroidServerState.ARMED -> CameraStreamState.STARTING
            ec0.core.engine.services.CamDroidServerState.ERROR -> CameraStreamState.ERROR
            else -> CameraStreamState.IDLE
        },
        backend = CameraBackend.CAMDROID_NATIVE,
        port = streamPort,
        v4l2DevicePath = CamDroidConstants.DEFAULT_V4L2_DEVICE,
        codec = activeCodec,
        resolution = "${activeProfile.width}x${activeProfile.height}",
        fps = (liveSource?.measuredFps ?: activeProfile.fps).coerceIn(1, activeProfile.fps),
        audioEnabled = false,
        frontCamera = frontCameraRequested,
        flashEnabled = flashEnabledState,
        mirrorEnabled = mirrorEnabledState,
        zoomX100 = zoomX100State,
        exposureEv = exposureEvState,
        reason = reason,
    )

    private fun armForStart(command: CamDroidControlCommand.Start): CameraStatusInfo {
        val token = command.token
        if (token.isNullOrBlank()) {
            return currentStatusLocked(
                "Start without a stream token — desktop must arm camera over encrypted session first",
            ).copy(state = CameraStreamState.ERROR)
        }
        if (!hasCameraPermission()) {
            return currentStatusLocked("CAMERA permission not granted on the phone")
                .copy(state = CameraStreamState.ERROR)
        }
        runCatching { onArming?.invoke() }

        disarmLocked("re-armed by a new start command")
        val profile = parseCameraProfile(
            resolution = command.resolution,
            requestedFps = command.fps,
            maxFpsCeiling = maxFps,
        )
        activeProfile = profile
        val requestedH264 = command.codec.equals("h264", ignoreCase = true)
        val source = CameraXFrameSource(
            appContext = appContext,
            width = profile.width,
            height = profile.height,
            fps = profile.fps,
            jpegQuality = jpegQuality,
            startBackCamera = !frontCameraRequested,
            preferH264 = requestedH264,
        )
        val negotiatedCodec = HardwareH264Config.selectEffectiveCodec(
            requestedCodec = command.codec,
            hardwareEncoderAvailable = source.isHardwareH264Ready,
        )
        activeCodec = negotiatedCodec
        android.util.Log.i(
            "ec0.camera",
            "arming stream server (${profile.width}x${profile.height}@${profile.fps}, codec=$negotiatedCodec)",
        )

        val newServer = CamDroidStreamServer(
            frameSourceFactory = { source },
            port = streamPort,
            width = profile.width,
            height = profile.height,
            targetFps = profile.fps,
            codec = negotiatedCodec,
        )
        newServer.onControlCommand = { cmd ->
            // Ignore redundant Start on the already-authenticated TCP stream.
            if (cmd !is CamDroidControlCommand.Start) {
                runCatching { handleCommand(cmd) }
            }
        }
        return when (val armResult = newServer.arm(token)) {
            is CamDroidArmResult.Armed -> {
                server = newServer
                liveSource = source
                android.util.Log.i("ec0.camera", "armed on :${armResult.port} ($negotiatedCodec) — awaiting token handshake")
                CameraStatusInfo(
                    state = CameraStreamState.STREAMING,
                    backend = CameraBackend.CAMDROID_NATIVE,
                    port = armResult.port,
                    v4l2DevicePath = CamDroidConstants.DEFAULT_V4L2_DEVICE,
                    codec = negotiatedCodec,
                    resolution = "${profile.width}x${profile.height}",
                    fps = profile.fps,
                    audioEnabled = false,
                    frontCamera = frontCameraRequested,
                    reason = null,
                ).also { _liveStatus.value = it }
            }
            is CamDroidArmResult.Failed -> {
                android.util.Log.w("ec0.camera", "arm failed: ${armResult.reason}")
                runCatching { source.close() }
                currentStatusLocked(armResult.reason)
                    .copy(state = CameraStreamState.ERROR)
                    .also { _liveStatus.value = it }
            }
        }
    }

    private fun disarmLocked(reason: String) {
        android.util.Log.i("ec0.camera", "disarm: $reason")
        runCatching { server?.disarm() }
        runCatching { server?.close() }
        server = null
        runCatching { liveSource?.close() }
        liveSource = null
        _liveStatus.value = CameraStatusInfo(
            state = CameraStreamState.IDLE,
            backend = CameraBackend.CAMDROID_NATIVE,
            port = streamPort,
            codec = activeCodec,
            resolution = "${activeProfile.width}x${activeProfile.height}",
            fps = activeProfile.fps,
            frontCamera = frontCameraRequested,
            reason = reason,
        )
    }

    /**
     * Captures a single JPEG frame for Feature #2 ("Insert from Phone" Photo / Document Scan).
     * Reuses the freshest live frame if streaming, otherwise opens a short-lived CameraX grab.
     */
    fun captureSingleJpegSnapshot(timeoutMs: Long = 3_500L): ByteArray? {
        if (!hasCameraPermission()) return null
        liveSource?.latestJpegSnapshot()?.let { return it }
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = AtomicReference<ByteArray?>(null)
        val oneShot = CameraXFrameSource(
            appContext = appContext,
            width = 1280,
            height = 720,
            fps = 15,
            jpegQuality = 85,
            startBackCamera = !frontCameraRequested,
            preferH264 = false,
        )
        return try {
            oneShot.start(
                sink = { jpeg ->
                    if (jpeg.size >= 4 && result.compareAndSet(null, jpeg)) {
                        latch.countDown()
                    }
                },
                onError = { latch.countDown() },
            )
            latch.await(timeoutMs.coerceIn(500L, 8_000L), TimeUnit.MILLISECONDS)
            result.get()
        } finally {
            runCatching { oneShot.close() }
        }
    }

    fun shutdown() = synchronized(lock) {
        disarmLocked("service shutdown")
    }

    companion object {
        private const val SWITCH_CAMERA_DEBOUNCE_MS = 350L
    }
}

/**
 * CameraX `ImageAnalysis` MJPEG frame source with bulk row-slice YUV→NV21
 * conversion, reusable frame buffers, explicit FPS throttling, and upright
 * sensor-rotation correction.
 */
class CameraXFrameSource(
    private val appContext: Context,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val jpegQuality: Int = 80,
    private val startBackCamera: Boolean = true,
    private val preferH264: Boolean = false,
) : CamDroidFrameSource {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val analyzerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ec0-camera-analyzer").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val cameraRef = AtomicReference<androidx.camera.core.Camera?>(null)
    private val lastFrameMs = AtomicLong(0L)
    // Allow 25% HAL cadence jitter (e.g., 24ms gate for 30fps) so slightly early 31-32ms
    // Camera2 frames are not dropped and cut in half to 15-20fps (fixes L9).
    private val minIntervalMs = ((1000L / fps.coerceIn(1, 60)) * 75L / 100L).coerceAtLeast(1L)
    private val fpsWindowStartMs = AtomicLong(0L)
    private val fpsWindowFrames = java.util.concurrent.atomic.AtomicInteger(0)
    private val _measuredFps = java.util.concurrent.atomic.AtomicInteger(fps)
    val measuredFps: Int get() = _measuredFps.get()

    // Optional hardware MediaCodec H.264 encoder when desktop requested `h264`.
    private val h264Encoder: HardwareH264Encoder? = if (preferH264) {
        runCatching { HardwareH264Encoder(width, height, fps) }
            .getOrNull()
            ?.takeIf { it.isAvailable }
    } else {
        null
    }

    val isHardwareH264Ready: Boolean get() = h264Encoder?.isAvailable == true

    // Reusable scratch buffers accessed exclusively on analyzerExecutor.
    private var nv21Scratch = ByteArray(0)
    private var rotatedScratch = ByteArray(0)
    private var chromaRowV = ByteArray(0)
    private var chromaRowU = ByteArray(0)
    private val jpegOut = ByteArrayOutputStream(256 * 1024)

    private val lifecycleOwner = ServiceLifecycleOwner()
    private var provider: ProcessCameraProvider? = null

    @Volatile
    private var analysisUseCase: ImageAnalysis? = null

    @Volatile
    private var orientationListener: OrientationEventListener? = null

    private val lastTargetRotation = java.util.concurrent.atomic.AtomicInteger(Surface.ROTATION_0)

    private val lastJpegSnapshot = AtomicReference<ByteArray?>(null)

    fun latestJpegSnapshot(): ByteArray? = lastJpegSnapshot.get()

    override fun start(sink: (ByteArray) -> Unit, onError: (String) -> Unit) {
        if (closed.get()) {
            onError("frame source already closed — stream cannot start")
            return
        }
        val cameraProvider = try {
            ProcessCameraProvider.getInstance(appContext).get(5, TimeUnit.SECONDS)
        } catch (e: Exception) {
            android.util.Log.w("ec0.camera", "provider unavailable: ${e.message}")
            onError("CameraX provider unavailable: ${e.message}")
            return
        }
        provider = cameraProvider

        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(width, height),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                ),
            )
            .build()
        val initialRotation = currentDisplayRotation()
        lastTargetRotation.set(initialRotation)
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setTargetRotation(initialRotation)
            .build()
        analysis.setAnalyzer(analyzerExecutor) { proxy ->
            pumpFrame(proxy, sink, onError)
        }
        analysisUseCase = analysis

        val selector =
            if (startBackCamera) CameraSelector.DEFAULT_BACK_CAMERA
            else CameraSelector.DEFAULT_FRONT_CAMERA
        mainHandler.post {
            if (closed.get()) return@post
            try {
                lifecycleOwner.driveToResumed()
                cameraRef.set(cameraProvider.bindToLifecycle(lifecycleOwner, selector, analysis))
                runCatching {
                    val listener = object : OrientationEventListener(appContext) {
                        override fun onOrientationChanged(orientation: Int) {
                            if (closed.get() || orientation == ORIENTATION_UNKNOWN) return
                            val nextRot = resolveCameraTargetRotation(orientation, currentDisplayRotation())
                            if (lastTargetRotation.getAndSet(nextRot) != nextRot) {
                                mainHandler.post {
                                    if (!closed.get()) {
                                        analysisUseCase?.targetRotation = nextRot
                                    }
                                }
                            }
                        }
                    }
                    if (listener.canDetectOrientation()) {
                        listener.enable()
                        orientationListener = listener
                    }
                }
                android.util.Log.i("ec0.camera", "CameraX bound (${width}x${height}@$fps, back=$startBackCamera)")
            } catch (e: Exception) {
                android.util.Log.w("ec0.camera", "bind failed: ${e.message}")
                onError("CameraX bind failed: ${e.message}")
            }
        }
    }

    private fun pumpFrame(proxy: ImageProxy, sink: (ByteArray) -> Unit, onError: (String) -> Unit) {
        try {
            if (closed.get()) return
            val now = android.os.SystemClock.elapsedRealtime()
            val last = lastFrameMs.get()
            if (last > 0L && now - last < minIntervalMs) return
            if (!lastFrameMs.compareAndSet(last, now)) return

            val rotation = proxy.imageInfo.rotationDegrees
            val encoded = runCatching {
                val encoder = h264Encoder?.takeIf { it.isAvailable }
                if (encoder != null) {
                    val nv21 = imageProxyToNv21Fast(proxy)
                    val rotated = rotateNv21Fast(nv21, proxy.width, proxy.height, rotation)
                    val outW = if (rotation == 90 || rotation == 270) proxy.height else proxy.width
                    val outH = if (rotation == 90 || rotation == 270) proxy.width else proxy.height
                    encoder.encodeNv21(rotated, outW, outH)
                } else {
                    imageProxyToRotatedJpeg(proxy, rotation)?.also { lastJpegSnapshot.set(it) }
                }
            }.getOrElse {
                onError("frame conversion failed: ${it.message}")
                return
            }
            if (encoded != null && !closed.get()) {
                val winStart = fpsWindowStartMs.get()
                if (winStart == 0L) {
                    fpsWindowStartMs.set(now)
                    fpsWindowFrames.set(1)
                } else {
                    val count = fpsWindowFrames.incrementAndGet()
                    val elapsed = now - winStart
                    if (elapsed >= 1_000L) {
                        _measuredFps.set(((count * 1_000L) / elapsed).toInt().coerceIn(1, 120))
                        fpsWindowStartMs.set(now)
                        fpsWindowFrames.set(0)
                        if (orientationListener == null) {
                            val liveRot = currentDisplayRotation()
                            if (lastTargetRotation.getAndSet(liveRot) != liveRot) {
                                mainHandler.post {
                                    if (!closed.get()) {
                                        analysisUseCase?.targetRotation = liveRot
                                    }
                                }
                            }
                        }
                    }
                }
                sink(encoded)
            }
        } finally {
            proxy.close()
        }
    }

    private fun currentDisplayRotation(): Int = runCatching {
        appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
            ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            ?.rotation
    }.getOrNull() ?: Surface.ROTATION_0

    private fun imageProxyToRotatedJpeg(proxy: ImageProxy, rotationDegrees: Int): ByteArray? {
        val nv21 = imageProxyToNv21Fast(proxy)
        val rotated = rotateNv21Fast(nv21, proxy.width, proxy.height, rotationDegrees)
        val outW = if (rotationDegrees == 90 || rotationDegrees == 270) proxy.height else proxy.width
        val outH = if (rotationDegrees == 90 || rotationDegrees == 270) proxy.width else proxy.height
        val yuv = YuvImage(rotated, ImageFormat.NV21, outW, outH, null)
        jpegOut.reset()
        val ok = yuv.compressToJpeg(Rect(0, 0, outW, outH), jpegQuality, jpegOut)
        return if (ok) jpegOut.toByteArray() else null
    }

    /**
     * Stride-correct, bulk-copy YUV_420_888 → NV21 converter using reusable buffers.
     * Avoids per-pixel ByteBuffer JNI calls for full-speed 1080p30/60 capture.
     */
    private fun imageProxyToNv21Fast(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val required = ySize + (ySize / 2)
        if (nv21Scratch.size != required) {
            nv21Scratch = ByteArray(required)
        }
        val nv21 = nv21Scratch

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer.duplicate()
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        if (yPixelStride == 1 && yRowStride == w) {
            yBuf.position(0)
            yBuf.get(nv21, 0, ySize)
        } else if (yPixelStride == 1) {
            var dst = 0
            for (row in 0 until h) {
                yBuf.position(row * yRowStride)
                yBuf.get(nv21, dst, w)
                dst += w
            }
        } else {
            var dst = 0
            for (row in 0 until h) {
                val rowBase = row * yRowStride
                for (col in 0 until w) {
                    nv21[dst++] = yBuf.get(rowBase + col * yPixelStride)
                }
            }
        }

        val chromaH = h / 2
        val chromaW = w / 2
        val vBuf = vPlane.buffer.duplicate()
        val uBuf = uPlane.buffer.duplicate()
        val vRowStride = vPlane.rowStride
        val uRowStride = uPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uPixelStride = uPlane.pixelStride

        // Fast path: standard Android semi-planar NV21 layout (vPixelStride == 2, uPixelStride == 2).
        var dst = ySize
        val vRowLen = (chromaW - 1) * vPixelStride + 1
        val uRowLen = (chromaW - 1) * uPixelStride + 1
        if (chromaRowV.size < vRowLen) chromaRowV = ByteArray(vRowLen)
        if (chromaRowU.size < uRowLen) chromaRowU = ByteArray(uRowLen)

        for (row in 0 until chromaH) {
            val vStart = row * vRowStride
            val uStart = row * uRowStride
            val vRemaining = (vBuf.limit() - vStart).coerceAtMost(vRowLen)
            val uRemaining = (uBuf.limit() - uStart).coerceAtMost(uRowLen)
            if (vRemaining > 0) {
                vBuf.position(vStart)
                vBuf.get(chromaRowV, 0, vRemaining)
            }
            if (uRemaining > 0) {
                uBuf.position(uStart)
                uBuf.get(chromaRowU, 0, uRemaining)
            }
            var vOff = 0
            var uOff = 0
            for (col in 0 until chromaW) {
                nv21[dst++] = chromaRowV[vOff]
                nv21[dst++] = chromaRowU[uOff]
                vOff += vPixelStride
                uOff += uPixelStride
            }
        }
        return nv21
    }

    /** Rotates an NV21 buffer by 0/90/180/270 degrees clockwise into reusable scratch storage. */
    private fun rotateNv21Fast(src: ByteArray, width: Int, height: Int, degrees: Int): ByteArray {
        val rotation = ((degrees % 360) + 360) % 360
        if (rotation == 0) return src
        if (rotatedScratch.size != src.size) {
            rotatedScratch = ByteArray(src.size)
        }
        val dst = rotatedScratch
        val ySize = width * height
        val chromaW = width / 2
        val chromaH = height / 2

        when (rotation) {
            90 -> {
                val outW = height
                val tile = 16
                var ty = 0
                while (ty < height) {
                    val yEnd = minOf(ty + tile, height)
                    var tx = 0
                    while (tx < width) {
                        val xEnd = minOf(tx + tile, width)
                        for (y in ty until yEnd) {
                            val srcRow = y * width
                            val dstCol = outW - 1 - y
                            for (x in tx until xEnd) {
                                dst[x * outW + dstCol] = src[srcRow + x]
                            }
                        }
                        tx += tile
                    }
                    ty += tile
                }
                val outChromaW = chromaH
                var cty = 0
                while (cty < chromaH) {
                    val cyEnd = minOf(cty + tile, chromaH)
                    var ctx = 0
                    while (ctx < chromaW) {
                        val cxEnd = minOf(ctx + tile, chromaW)
                        for (cy in cty until cyEnd) {
                            val srcRow = ySize + cy * chromaW * 2
                            val dstCol = (outChromaW - 1 - cy) * 2
                            for (cx in ctx until cxEnd) {
                                val dstIdx = ySize + cx * outChromaW * 2 + dstCol
                                val srcIdx = srcRow + cx * 2
                                dst[dstIdx] = src[srcIdx]
                                dst[dstIdx + 1] = src[srcIdx + 1]
                            }
                        }
                        ctx += tile
                    }
                    cty += tile
                }
            }
            180 -> {
                for (i in 0 until ySize) {
                    dst[ySize - 1 - i] = src[i]
                }
                val totalPairs = chromaW * chromaH
                for (i in 0 until totalPairs) {
                    val srcIdx = ySize + i * 2
                    val dstIdx = ySize + (totalPairs - 1 - i) * 2
                    dst[dstIdx] = src[srcIdx]
                    dst[dstIdx + 1] = src[srcIdx + 1]
                }
            }
            else -> { // 270
                val outW = height
                val outH = width
                val tile = 16
                var ty = 0
                while (ty < height) {
                    val yEnd = minOf(ty + tile, height)
                    var tx = 0
                    while (tx < width) {
                        val xEnd = minOf(tx + tile, width)
                        for (y in ty until yEnd) {
                            val srcRow = y * width
                            for (x in tx until xEnd) {
                                dst[(outH - 1 - x) * outW + y] = src[srcRow + x]
                            }
                        }
                        tx += tile
                    }
                    ty += tile
                }
                val outChromaW = chromaH
                val outChromaH = chromaW
                var cty = 0
                while (cty < chromaH) {
                    val cyEnd = minOf(cty + tile, chromaH)
                    var ctx = 0
                    while (ctx < chromaW) {
                        val cxEnd = minOf(ctx + tile, chromaW)
                        for (cy in cty until cyEnd) {
                            val srcRow = ySize + cy * chromaW * 2
                            for (cx in ctx until cxEnd) {
                                val dstIdx = ySize + (outChromaH - 1 - cx) * outChromaW * 2 + cy * 2
                                val srcIdx = srcRow + cx * 2
                                dst[dstIdx] = src[srcIdx]
                                dst[dstIdx + 1] = src[srcIdx + 1]
                            }
                        }
                        ctx += tile
                    }
                    cty += tile
                }
            }
        }
        return dst
    }

    fun setFacing(back: Boolean) {
        val currentProvider = provider ?: return
        val useCase = analysisUseCase ?: return
        val selector =
            if (back) CameraSelector.DEFAULT_BACK_CAMERA
            else CameraSelector.DEFAULT_FRONT_CAMERA
        mainHandler.post {
            if (closed.get()) return@post
            runCatching {
                currentProvider.unbind(useCase)
                cameraRef.set(currentProvider.bindToLifecycle(lifecycleOwner, selector, useCase))
                requestKeyFrame()
            }
        }
    }

    fun setZoom(ratio: Double) {
        runCatching { cameraRef.get()?.cameraControl?.setZoomRatio(ratio.coerceIn(1.0, 10.0).toFloat()) }
    }

    fun setTorch(enabled: Boolean) {
        runCatching { cameraRef.get()?.cameraControl?.enableTorch(enabled) }
    }

    fun setExposureCompensation(evSteps: Int) {
        runCatching {
            val cam = cameraRef.get() ?: return
            val range = cam.cameraInfo.exposureState.exposureCompensationRange
            val target = (evSteps * 2).coerceIn(range.lower, range.upper)
            cam.cameraControl.setExposureCompensationIndex(target)
        }
    }

    fun requestKeyFrame() {
        runCatching { h264Encoder?.requestKeyFrame() }
    }

    fun updateBitrate(bitrateBps: Int) {
        runCatching { h264Encoder?.updateBitrate(bitrateBps) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Clean quiesced CameraX teardown (eliminates ImageReader abandonLocked L6,
        // MediaCodec discarded buffers L7, and AIBinder_linkToDeath L8):
        //   1. Clear analyzer + unbind UseCase synchronously on the main looper BEFORE
        //      shutting down analyzerExecutor so no ImageProxy is ever rejected or abandoned.
        //   2. Transition Lifecycle cleanly (RESUMED -> STARTED -> CREATED -> DESTROYED).
        //   3. Await analyzerExecutor termination, THEN close HardwareH264Encoder.
        val teardownTask = {
            runCatching { orientationListener?.disable() }
            orientationListener = null
            runCatching { analysisUseCase?.clearAnalyzer() }
            runCatching { analysisUseCase?.let { provider?.unbind(it) } }
            runCatching { provider?.unbindAll() }
            runCatching { lifecycleOwner.destroyCleanly() }
                .onFailure { android.util.Log.w("ec0.camera", "source teardown: ${it.message}") }
            cameraRef.set(null)
            analysisUseCase = null
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardownTask()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            val posted = runCatching {
                mainHandler.post {
                    try {
                        teardownTask()
                    } finally {
                        latch.countDown()
                    }
                }
            }.getOrDefault(false)
            if (posted) {
                runCatching { latch.await(1_500L, TimeUnit.MILLISECONDS) }
            }
        }
        analyzerExecutor.shutdown()
        runCatching { analyzerExecutor.awaitTermination(1_500L, TimeUnit.MILLISECONDS) }
        runCatching { h264Encoder?.close() }
    }

    private class ServiceLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry

        fun driveToResumed() {
            runCatching {
                registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
                registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
        }

        fun destroyCleanly() {
            val state = registry.currentState
            if (state == Lifecycle.State.INITIALIZED || state == Lifecycle.State.DESTROYED) return
            runCatching {
                if (state.isAtLeast(Lifecycle.State.RESUMED)) {
                    registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                }
                if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                }
                if (registry.currentState != Lifecycle.State.DESTROYED) {
                    registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                }
            }.onFailure { android.util.Log.w("ec0.camera", "lifecycle destroy: ${it.message}") }
        }
    }
}
