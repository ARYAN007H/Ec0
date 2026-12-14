/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Wave 3 & 4 pure KMP intelligence engines (shared across :core, :ui, :desktop, :android-app):
 *   - LinkQualityEngine: rolling RTT, jitter, and throughput analyzer with adaptive bitrate/chunk recommendations.
 *   - BatteryAlertTracker: deduplicated low-battery (<=15%) and full-charge (100%) smart alert state machine.
 *   - ClipboardSmartDetector: detects actionable URLs, 2FA OTPs, emails, JSON, and phone numbers in clipboard text.
 *   - CommandPaletteFuzzyMatcher: Spotlight-grade subsequence, prefix, and word-boundary fuzzy scorer.
 *   - ReconnectBackoffPolicy: capped exponential reconnect backoff with deterministic jitter and instant link reset.
 */
package ec0.core.engine.protocol

import kotlin.math.abs
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// 1. Adaptive Link Quality Engine
// ---------------------------------------------------------------------------

enum class LinkGrade(val label: String) {
    EXCELLENT("Excellent"),
    GOOD("Good"),
    FAIR("Fair"),
    DEGRADED("Degraded"),
    OFFLINE("Offline"),
}

data class LinkQualitySnapshot(
    val grade: LinkGrade = LinkGrade.OFFLINE,
    val avgRttMs: Int = 0,
    val jitterMs: Int = 0,
    val peakThroughputBps: Long = 0L,
    val recommendedMirrorBitrateKbps: Int = 8_000,
    val recommendedMirrorFps: Int = 60,
    val recommendedCameraBitrateKbps: Int = 6_000,
    val recommendedChunkSizeBytes: Int = 256 * 1024,
)

class LinkQualityEngine(
    private val maxSamples: Int = 24,
) {
    private val rttSamples = ArrayDeque<Int>(maxSamples)
    private var peakBps: Long = 0L
    private var recentDrops: Int = 0

    fun recordRtt(rttMs: Int) {
        val clamped = rttMs.coerceIn(0, 10_000)
        if (rttSamples.size >= maxSamples) rttSamples.removeFirst()
        rttSamples.addLast(clamped)
    }

    fun recordThroughput(bytesPerSec: Long) {
        if (bytesPerSec > peakBps) peakBps = bytesPerSec
    }

    fun recordDisconnect() {
        recentDrops = (recentDrops + 1).coerceAtMost(10)
    }

    fun reset() {
        rttSamples.clear()
        peakBps = 0L
        recentDrops = 0
    }

    fun evaluate(connected: Boolean, usbTunnelActive: Boolean = false): LinkQualitySnapshot {
        if (!connected) return LinkQualitySnapshot(grade = LinkGrade.OFFLINE)
        if (rttSamples.isEmpty()) {
            return LinkQualitySnapshot(
                grade = if (usbTunnelActive) LinkGrade.EXCELLENT else LinkGrade.GOOD,
                recommendedMirrorBitrateKbps = if (usbTunnelActive) 16_000 else 8_000,
                recommendedMirrorFps = 60,
                recommendedCameraBitrateKbps = if (usbTunnelActive) 10_000 else 6_000,
                recommendedChunkSizeBytes = if (usbTunnelActive) 512 * 1024 else 256 * 1024,
            )
        }

        val list = rttSamples.toList()
        val avg = list.average().roundToInt()
        var jitterAccum = 0
        for (i in 1 until list.size) {
            jitterAccum += abs(list[i] - list[i - 1])
        }
        val jitter = if (list.size > 1) jitterAccum / (list.size - 1) else 0

        val grade = when {
            usbTunnelActive && avg <= 15 -> LinkGrade.EXCELLENT
            avg <= 12 && jitter <= 6 && recentDrops == 0 -> LinkGrade.EXCELLENT
            avg <= 35 && jitter <= 18 && recentDrops <= 1 -> LinkGrade.GOOD
            avg <= 90 && jitter <= 45 -> LinkGrade.FAIR
            else -> LinkGrade.DEGRADED
        }

        return when (grade) {
            LinkGrade.EXCELLENT -> LinkQualitySnapshot(
                grade = grade,
                avgRttMs = avg,
                jitterMs = jitter,
                peakThroughputBps = peakBps,
                recommendedMirrorBitrateKbps = if (usbTunnelActive) 16_000 else 12_000,
                recommendedMirrorFps = 60,
                recommendedCameraBitrateKbps = if (usbTunnelActive) 10_000 else 8_000,
                recommendedChunkSizeBytes = 512 * 1024,
            )
            LinkGrade.GOOD -> LinkQualitySnapshot(
                grade = grade,
                avgRttMs = avg,
                jitterMs = jitter,
                peakThroughputBps = peakBps,
                recommendedMirrorBitrateKbps = 8_000,
                recommendedMirrorFps = 60,
                recommendedCameraBitrateKbps = 6_000,
                recommendedChunkSizeBytes = 256 * 1024,
            )
            LinkGrade.FAIR -> LinkQualitySnapshot(
                grade = grade,
                avgRttMs = avg,
                jitterMs = jitter,
                peakThroughputBps = peakBps,
                recommendedMirrorBitrateKbps = 4_000,
                recommendedMirrorFps = 30,
                recommendedCameraBitrateKbps = 3_500,
                recommendedChunkSizeBytes = 128 * 1024,
            )
            LinkGrade.DEGRADED, LinkGrade.OFFLINE -> LinkQualitySnapshot(
                grade = grade,
                avgRttMs = avg,
                jitterMs = jitter,
                peakThroughputBps = peakBps,
                recommendedMirrorBitrateKbps = 2_000,
                recommendedMirrorFps = 30,
                recommendedCameraBitrateKbps = 2_000,
                recommendedChunkSizeBytes = 64 * 1024,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 2. Smart Battery Alert Tracker (deduplicated per charge/discharge cycle)
// ---------------------------------------------------------------------------

enum class BatteryAlertKind {
    LOW_BATTERY,
    FULLY_CHARGED,
}

data class BatteryAlertEvent(
    val peerId: String,
    val peerAlias: String,
    val kind: BatteryAlertKind,
    val batteryPct: Int,
)

class BatteryAlertTracker(
    private val lowThresholdPct: Int = 15,
    private val lowResetPct: Int = 25,
) {
    private val lowAlertSent = HashSet<String>()
    private val fullAlertSent = HashSet<String>()

    fun onBeacon(
        peerId: String,
        peerAlias: String,
        batteryPct: Int,
        isCharging: Boolean,
    ): BatteryAlertEvent? {
        val key = peerId.lowercase()
        if (isCharging || batteryPct >= lowResetPct) {
            lowAlertSent.remove(key)
        }
        if (!isCharging || batteryPct < 95) {
            fullAlertSent.remove(key)
        }

        if (!isCharging && batteryPct <= lowThresholdPct && lowAlertSent.add(key)) {
            return BatteryAlertEvent(
                peerId = key,
                peerAlias = peerAlias,
                kind = BatteryAlertKind.LOW_BATTERY,
                batteryPct = batteryPct,
            )
        }
        if (isCharging && batteryPct >= 100 && fullAlertSent.add(key)) {
            return BatteryAlertEvent(
                peerId = key,
                peerAlias = peerAlias,
                kind = BatteryAlertKind.FULLY_CHARGED,
                batteryPct = batteryPct,
            )
        }
        return null
    }

    fun reset(peerId: String? = null) {
        if (peerId == null) {
            lowAlertSent.clear()
            fullAlertSent.clear()
        } else {
            val key = peerId.lowercase()
            lowAlertSent.remove(key)
            fullAlertSent.remove(key)
        }
    }
}

// ---------------------------------------------------------------------------
// 3. Smart Clipboard Content Classifier
// ---------------------------------------------------------------------------

enum class ClipboardContentKind(val badge: String) {
    IMAGE("Image"),
    URL("Link"),
    OTP("2FA Code"),
    EMAIL("Email"),
    PHONE("Phone"),
    JSON("JSON"),
    TEXT("Text"),
}

data class ClipboardSmartDetection(
    val kind: ClipboardContentKind,
    val extractedValue: String,
)

object ClipboardSmartDetector {
    private val URL_REGEX = Regex("""https?://[^\s<>"'`]{4,512}""", RegexOption.IGNORE_CASE)
    private val EMAIL_REGEX = Regex("""^[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}$""")
    private val PHONE_REGEX = Regex("""^\+?[0-9][0-9\s\-()]{6,18}[0-9]$""")
    private val OTP_CONTEXT_REGEX = Regex("""(?i)\b(?:otp|code|verification|passcode|pin|2fa|login|security)\b""")
    private val OTP_DIGITS_REGEX = Regex("""\b(\d{4,8})\b""")

    fun detect(
        rawText: String?,
        isSensitive: Boolean = false,
        mime: String = "text/plain",
    ): ClipboardSmartDetection {
        if (mime.trim().startsWith("image/", ignoreCase = true)) {
            return ClipboardSmartDetection(ClipboardContentKind.IMAGE, mime.trim().lowercase())
        }
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty()) return ClipboardSmartDetection(ClipboardContentKind.TEXT, "")

        if (!isSensitive) {
            URL_REGEX.find(trimmed)?.value?.let { url ->
                val cleaned = url.trimEnd('.', ',', ';', ')', ']')
                if (runCatching { HandoffProtocol.validateSafeHandoffUrl(cleaned) }.isSuccess) {
                    return ClipboardSmartDetection(ClipboardContentKind.URL, cleaned)
                }
            }
        }

        if (trimmed.length <= 160 && (OTP_CONTEXT_REGEX.containsMatchIn(trimmed) || (trimmed.length in 4..8 && trimmed.all { it.isDigit() }))) {
            OTP_DIGITS_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { code ->
                return ClipboardSmartDetection(ClipboardContentKind.OTP, code)
            }
        }

        if (!isSensitive) {
            if (EMAIL_REGEX.matches(trimmed)) {
                return ClipboardSmartDetection(ClipboardContentKind.EMAIL, trimmed)
            }
            if (PHONE_REGEX.matches(trimmed) && trimmed.count { it.isDigit() } in 7..15) {
                return ClipboardSmartDetection(ClipboardContentKind.PHONE, trimmed)
            }
            if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                return ClipboardSmartDetection(ClipboardContentKind.JSON, trimmed)
            }
        }

        return ClipboardSmartDetection(ClipboardContentKind.TEXT, trimmed)
    }
}

// ---------------------------------------------------------------------------
// 4. Spotlight Fuzzy Matcher for Quick Command Palette
// ---------------------------------------------------------------------------

object CommandPaletteFuzzyMatcher {
    /**
     * Returns a positive match score (higher is better), or `-1` if [query] does not
     * match [title]/[subtitle]/[keywords] as a subsequence.
     * Rewards exact prefix matches, word-boundary starts, and consecutive character runs.
     */
    fun score(query: String, title: String, subtitle: String = "", keywords: String = ""): Int {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return 1

        val titleScore = scoreField(q, title.lowercase(), weight = 3)
        val kwScore = scoreField(q, keywords.lowercase(), weight = 2)
        val subScore = scoreField(q, subtitle.lowercase(), weight = 1)
        return maxOf(titleScore, kwScore, subScore)
    }

    private fun scoreField(query: String, text: String, weight: Int): Int {
        if (text.isEmpty()) return -1
        if (text == query) return 500 * weight
        if (text.startsWith(query)) return (360 + query.length * 4) * weight
        val containsIdx = text.indexOf(query)
        if (containsIdx >= 0) {
            val boundaryBonus = if (containsIdx == 0 || !text[containsIdx - 1].isLetterOrDigit()) 60 else 20
            return (240 + boundaryBonus - containsIdx.coerceAtMost(40)) * weight
        }

        var qi = 0
        var score = 0
        var consecutive = 0
        for (ti in text.indices) {
            if (qi >= query.length) break
            if (text[ti] == query[qi]) {
                consecutive++
                val isBoundary = ti == 0 || !text[ti - 1].isLetterOrDigit()
                score += 8 + (consecutive * 4) + if (isBoundary) 12 else 0
                qi++
            } else {
                consecutive = 0
            }
        }
        return if (qi == query.length) (score - (text.length / 4)).coerceIn(1, 180) * weight else -1
    }
}

// ---------------------------------------------------------------------------
// 5. Smart Auto-Reconnect Backoff Policy
// ---------------------------------------------------------------------------

class ReconnectBackoffPolicy(
    private val initialDelayMs: Long = 500L,
    private val maxDelayMs: Long = 15_000L,
    private val jitterPercent: Int = 15,
) {
    private var attempt: Int = 0

    val currentAttempt: Int get() = attempt

    fun nextDelayMs(jitterSeed: Long = attempt.toLong() * 31L + 7L): Long {
        val shift = attempt.coerceAtMost(10)
        val base = (initialDelayMs shl shift).coerceAtMost(maxDelayMs)
        attempt = (attempt + 1).coerceAtMost(32)
        if (jitterPercent <= 0) return base
        val maxJitter = (base * jitterPercent) / 100L
        if (maxJitter <= 0L) return base
        val signedBucket = (((jitterSeed and Long.MAX_VALUE) % (maxJitter * 2 + 1)) - maxJitter)
        return (base + signedBucket).coerceIn(initialDelayMs, maxDelayMs)
    }

    /** Resets backoff immediately on USB attach, Wi-Fi network change, or successful handshake. */
    fun reset() {
        attempt = 0
    }
}
