/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Zero-ADB Android Screen Mirror Streamer (`MediaProjection` + `MediaCodec` H.264):
 *   - Captures the phone screen via Android's standard `MediaProjection` API into a
 *     zero-copy `VirtualDisplay` feeding hardware `MediaCodec` (`video/avc`,
 *     `COLOR_FormatSurface`) — zero ADB, zero USB cable, zero Developer Options.
 *   - Streams Annex-B H.264 NALUs (with cached SPS/PPS prepended ahead of IDR
 *     keyframes) directly over a token-authenticated TCP socket (`EC0M` + 16-byte
 *     one-shot token delivered over the encrypted ec0 session) to Desktop's
 *     `ZeroAdbMirrorReceiver`.
 */
package ec0.android

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import ec0.core.engine.EngineEncoding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

data class PendingProjectionMirrorRequest(
    val host: String,
    val port: Int,
    val tokenHex: String,
    val maxFps: Int = 60,
    val bitrateKbps: Int = 6_000,
)

class Ec0ScreenMirrorStreamer(
    private val appContext: Context,
) {
    private val active = AtomicBoolean(false)
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var drainThread: Thread? = null

    private val _isMirroring = MutableStateFlow(false)
    val isMirroring: StateFlow<Boolean> = _isMirroring.asStateFlow()

    /**
     * Starts streaming screen video to [request.host]:[request.port] using a granted
     * `MediaProjection` activity result (`resultCode`, `resultData`).
     */
    fun startWithProjectionGrant(
        resultCode: Int,
        resultData: Intent,
        request: PendingProjectionMirrorRequest,
    ): Boolean {
        stop()
        val mgr = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false
        val proj = runCatching { mgr.getMediaProjection(resultCode, resultData) }
            .onFailure { err ->
                android.util.Log.e(
                    "ec0.mirror",
                    "getMediaProjection failed (is FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION active?): ${err.javaClass.simpleName}: ${err.message}",
                )
            }
            .getOrNull()
            ?: return false

        val metrics = appContext.resources.displayMetrics
        // Scale down to <= 1080px on the long edge (macroblock-aligned) for crisp, low-latency 60fps LAN streaming
        val scale = if (maxOf(metrics.widthPixels, metrics.heightPixels) > 1080) {
            1080f / maxOf(metrics.widthPixels, metrics.heightPixels).toFloat()
        } else {
            1f
        }
        val encW = ((metrics.widthPixels * scale).toInt() and 15.inv()).coerceIn(480, 1080)
        val encH = ((metrics.heightPixels * scale).toInt() and 15.inv()).coerceIn(480, 1920)
        val fps = request.maxFps.coerceIn(15, 60)
        val bitrateBps = (request.bitrateKbps.coerceIn(1_500, 16_000) * 1_000)

        active.set(true)
        projection = proj
        proj.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stop()
                }
            },
            Handler(Looper.getMainLooper()),
        )

        val thread = Thread({
            var spsPps: ByteArray? = null
            try {
                val tokenBytes = EngineEncoding.fromHex(request.tokenHex)
                val sock = Socket().apply {
                    tcpNoDelay = true
                    sendBufferSize = 512 * 1024
                    connect(InetSocketAddress(request.host, request.port), 5_000)
                }
                socket = sock
                val out = BufferedOutputStream(sock.getOutputStream(), 128 * 1024)
                out.write(byteArrayOf('E'.code.toByte(), 'C'.code.toByte(), '0'.code.toByte(), 'M'.code.toByte()))
                out.write(tokenBytes)
                out.flush()

                fun configureMirrorEncoder(strictLowLatency: Boolean): Triple<MediaCodec, Surface, Boolean> {
                    val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    try {
                        var prependsHeader = false
                        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                            // Repeat static screen frames every 100ms so desktop ffmpeg receives
                            // immediate video frames even when the phone display is completely idle.
                            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                            if (strictLowLatency) {
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                                    prependsHeader = true
                                }
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                                    setInteger(MediaFormat.KEY_LATENCY, 0)
                                }
                            }
                        }
                        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        val surf = c.createInputSurface()
                        c.start()
                        return Triple(c, surf, prependsHeader)
                    } catch (e: Exception) {
                        runCatching { c.release() }
                        throw e
                    }
                }
                val (codec, surface, encoderPrependsHeader) = runCatching { configureMirrorEncoder(strictLowLatency = true) }
                    .getOrElse { configureMirrorEncoder(strictLowLatency = false) }
                encoder = codec
                inputSurface = surface

                virtualDisplay = proj.createVirtualDisplay(
                    "ec0-mirror",
                    encW,
                    encH,
                    metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    null,
                )
                runCatching {
                    codec.setParameters(
                        android.os.Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        },
                    )
                }
                _isMirroring.value = true

                val info = MediaCodec.BufferInfo()
                var lastSyncReqMs = System.currentTimeMillis()
                while (active.get() && !sock.isClosed) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastSyncReqMs >= SYNC_FRAME_REQUEST_INTERVAL_MS) {
                        lastSyncReqMs = nowMs
                        runCatching {
                            codec.setParameters(
                                android.os.Bundle().apply {
                                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                },
                            )
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 20_000L)
                    if (outIdx >= 0) {
                        try {
                            val buf = codec.getOutputBuffer(outIdx)
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                buf.get(data)
                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (isConfig) {
                                    spsPps = data
                                    out.write(data)
                                    out.flush()
                                } else {
                                    if (shouldPrependCachedSpsPps(isKey, spsPps, encoderPrependsHeader, data)) {
                                        out.write(spsPps!!)
                                    }
                                    out.write(data)
                                    out.flush()
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("ec0.mirror", "Zero-ADB mirror stream ended: ${e.message}")
            } finally {
                stop()
            }
        }, "ec0-screen-mirror-tx").apply { isDaemon = true }
        drainThread = thread
        thread.start()
        return true
    }

    fun stop() {
        if (!active.compareAndSet(true, false) && projection == null && encoder == null) {
            _isMirroring.value = false
            return
        }
        _isMirroring.value = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        internal const val SYNC_FRAME_REQUEST_INTERVAL_MS: Long = 2_000L

        /**
         * Returns true if [data] already contains an Annex-B H.264 SPS (NAL type 7) unit.
         */
        internal fun containsAnnexBSpsNal(data: ByteArray): Boolean {
            var i = 0
            while (i + 4 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    val startLen = when {
                        data[i + 2] == 1.toByte() -> 3
                        data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                        else -> 0
                    }
                    if (startLen > 0) {
                        val nalIdx = i + startLen
                        if (nalIdx < data.size && ((data[nalIdx].toInt() and 0x1F) == 7)) {
                            return true
                        }
                        i = nalIdx
                        continue
                    }
                }
                i++
            }
            return false
        }

        /**
         * Avoids emitting duplicate SPS/PPS parameter sets ahead of an IDR keyframe when
         * Android's MediaCodec already prepended them (`KEY_PREPEND_HEADER_TO_SYNC_FRAMES`).
         */
        internal fun shouldPrependCachedSpsPps(
            isKeyFrame: Boolean,
            cachedSpsPps: ByteArray?,
            encoderPrependsHeader: Boolean,
            frameData: ByteArray,
        ): Boolean {
            if (!isKeyFrame || cachedSpsPps == null || cachedSpsPps.isEmpty()) return false
            if (encoderPrependsHeader && containsAnnexBSpsNal(frameData)) return false
            if (containsAnnexBSpsNal(frameData)) return false
            return true
        }
    }
}
