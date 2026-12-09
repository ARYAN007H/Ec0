/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Android PipeWire Audio Sink Streamer (`Ec0AudioCaptureStreamer`):
 *   - Captures 48 kHz PCM16 audio via `AudioPlaybackCaptureConfiguration` (when
 *     a MediaProjection grant is active on Android 10+) or falls back to
 *     `AudioRecord` (`VOICE_COMMUNICATION` / `MIC`) when `RECORD_AUDIO` is granted.
 *   - Streams raw S16LE PCM frames over a token-authenticated TCP socket
 *     (`EC0A` + 16-byte one-shot token) directly to Desktop's
 *     `PhoneAudioStreamReceiver` (`pw-cat` / `pacat`).
 */
package ec0.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import ec0.core.engine.EngineEncoding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class Ec0AudioCaptureStreamer(
    private val appContext: Context,
) {
    private val active = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var workerThread: Thread? = null

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    fun hasRecordAudioPermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun start(
        host: String,
        port: Int,
        tokenHex: String,
        sampleRateHz: Int = 48_000,
        channels: Int = 2,
        mediaProjection: MediaProjection? = null,
    ): Boolean {
        stop()
        if (host.isBlank() || port !in 1..65535 || tokenHex.length < 32) return false
        if (!hasRecordAudioPermission()) return false

        val channelMask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(channelMask)
            .build()

        val rec = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
                val captureCfg = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(captureCfg)
                    .build()
            } else {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf * 2)
                    .build()
            }
        }.getOrNull() ?: return false

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return false
        }

        active.set(true)
        recorder = rec
        workerThread = Thread({
            try {
                val tokenBytes = EngineEncoding.fromHex(tokenHex)
                val sock = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, port), 5_000)
                }
                socket = sock
                val out = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
                out.write(byteArrayOf('E'.code.toByte(), 'C'.code.toByte(), '0'.code.toByte(), 'A'.code.toByte()))
                out.write(tokenBytes)
                out.flush()

                rec.startRecording()
                _isStreaming.value = true
                val buf = ByteArray(minBuf)
                while (active.get() && !sock.isClosed) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0) {
                        out.write(buf, 0, read)
                        out.flush()
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("ec0.audio", "Phone audio stream ended: ${e.message}")
            } finally {
                stop()
            }
        }, "ec0-phone-audio-tx").apply { isDaemon = true }
        workerThread?.start()
        return true
    }

    fun stop() {
        if (!active.compareAndSet(true, false) && recorder == null && socket == null) {
            _isStreaming.value = false
            return
        }
        _isStreaming.value = false
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { socket?.close() }
        socket = null
    }
}
