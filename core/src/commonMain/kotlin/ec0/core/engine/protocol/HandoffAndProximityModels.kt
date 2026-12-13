/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Continuity wire models and shared helpers (`commonMain`):
 *   - App and browser URL handoff (`handoff_activity`, `handoff_open`) with strict http/https validation.
 *   - 2FA / OTP verification code extractor (`OtpCodeExtractor`).
 *   - Proximity workstation lock and Find My Phone alert (`workstation_lock`, `find_my_ring`).
 *   - Continuity Sketch vector markup using integer permille coordinates for canonical signing.
 */
package ec0.core.engine.protocol

import ec0.core.engine.nativebridge.NativeAccelerator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

object HandoffProtocol {
    const val CATEGORY_HANDOFF: String = "handoff"
    const val INFO_HANDOFF_ACTIVITY: String = "handoff_activity"
    const val CMD_HANDOFF_OPEN: String = "handoff_open"

    private val SAFE_URL_REGEX = Regex(
        pattern = "^https?://[A-Za-z0-9.-]+(?::[0-9]{1,5})?(?:/[^\\s\"'<>\\\\]*)?$",
        option = RegexOption.IGNORE_CASE,
    )

    /**
     * Validates that [rawUrl] is a safe `http://` or `https://` URL with a valid
     * host and zero whitespace, quotes, or shell metacharacters before passing it
     * to `xdg-open` or Android `Intent.ACTION_VIEW`.
     */
    fun validateSafeHandoffUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.length in 10..2048) {
            "Handoff URL length out of bounds (${trimmed.length})"
        }
        require(SAFE_URL_REGEX.matches(trimmed)) {
            "Rejected unsafe handoff URL (only http:// and https:// without control characters are allowed)"
        }
        return trimmed
    }

    /**
     * Normalizes user-entered URLs (prepending `https://` to bare hostnames) while
     * strictly rejecting unsafe schemes (`javascript:`, `file:`, `data:`), whitespace,
     * quotes, or control characters. Delegates to the Rust native core when loaded.
     */
    fun normalizeHandoffUrl(raw: String): String? {
        if (NativeAccelerator.isNativeAvailable) {
            return NativeAccelerator.normalizeHandoffUrl(raw)
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 2_048) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F || it == '"' || it == '\'' || it == '<' || it == '>' || it == '\\' }) {
            return null
        }
        val schemeIdx = trimmed.indexOf("://")
        val colonIdx = trimmed.indexOf(':')
        val candidate = when {
            schemeIdx > 0 -> {
                val scheme = trimmed.substring(0, schemeIdx).lowercase()
                if (scheme != "http" && scheme != "https") return null
                trimmed
            }
            colonIdx > 0 -> {
                val prefix = trimmed.substring(0, colonIdx)
                val portPart = trimmed.substring(colonIdx + 1).takeWhile { it != '/' && it != '?' && it != '#' }
                val isPortOnHost = prefix.contains('.') && portPart.isNotEmpty() && portPart.length <= 5 && portPart.all { it.isDigit() }
                if (!isPortOnHost) return null
                "https://$trimmed"
            }
            else -> {
                val host = trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
                if (!host.contains('.') || host.startsWith('.') || host.endsWith('.')) return null
                "https://$trimmed"
            }
        }
        val afterScheme = candidate.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = authority.substringBefore(':')
        if (host.isEmpty() || host.startsWith('.') || host.endsWith('.')) return null
        if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
        return candidate
    }
}

/**
 * Broadcast by Android or Linux when the user has an active browser tab or document
 * ready for 1-click Continuity Handoff (`info_type = "handoff_activity"`).
 */
data class HandoffActivityInfo(
    val activityId: String,
    val title: String,
    val url: String,
    val sourceApp: String = "Browser",
    val scrollPermille: Int = 0,
    val timestampMs: Long,
) {
    init {
        require(activityId.isNotBlank()) { "activityId must not be blank" }
        HandoffProtocol.validateSafeHandoffUrl(url)
        require(scrollPermille in 0..1_000) { "scrollPermille must be in 0..1000 (got $scrollPermille)" }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("activity_id", activityId)
        put("scroll_permille", scrollPermille)
        put("source_app", sourceApp)
        put("title", title)
        put("ts_ms", timestampMs)
        put("url", url)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): HandoffActivityInfo {
            val activityId = (obj["activity_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'activity_id' in handoff_activity")
            val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            val rawUrl = (obj["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'url' in handoff_activity")
            val sourceApp = (obj["source_app"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "Browser"
            val scroll = (obj["scroll_permille"] as? JsonPrimitive)?.intOrNull ?: 0
            val ts = (obj["ts_ms"] as? JsonPrimitive)?.longOrNull ?: 0L
            return HandoffActivityInfo(
                activityId = activityId,
                title = title,
                url = HandoffProtocol.validateSafeHandoffUrl(rawUrl),
                sourceApp = sourceApp,
                scrollPermille = scroll,
                timestampMs = ts,
            )
        }
    }
}

/**
 * Direct command to open a URL on the target peer (`cmd_type = "handoff_open"`).
 */
data class HandoffOpenCommand(
    val url: String,
    val title: String = "",
    val scrollPermille: Int = 0,
) {
    init {
        HandoffProtocol.validateSafeHandoffUrl(url)
        require(scrollPermille in 0..1_000) { "scrollPermille must be in 0..1000" }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("scroll_permille", scrollPermille)
        put("title", title)
        put("url", url)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): HandoffOpenCommand {
            val rawUrl = (obj["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'url' in handoff_open")
            val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            val scroll = (obj["scroll_permille"] as? JsonPrimitive)?.intOrNull ?: 0
            return HandoffOpenCommand(
                url = HandoffProtocol.validateSafeHandoffUrl(rawUrl),
                title = title,
                scrollPermille = scroll,
            )
        }
    }
}

/**
 * Pure-Kotlin 2FA / OTP verification code extractor for incoming Android notifications.
 * Supports plain 4–8 digit codes as well as Google-style `G-482910`, `482-910`, and `482 910`.
 */
object OtpCodeExtractor {
    private val CONTEXT_KEYWORDS = listOf(
        "code",
        "otp",
        "verification",
        "verify",
        "passcode",
        "2fa",
        "security",
        "login",
        "log in",
        "sign in",
        "signin",
        "sign-in",
        "authenticate",
        "auth",
        "one-time",
        "onetime",
        "token",
        "pin",
    )

    private val PREFIXED_OR_GROUPED_REGEX = Regex("(?<![0-9A-Za-z$])(?:G-)?([0-9]{3}[- ][0-9]{3})(?![0-9A-Za-z%])")
    private val DIGIT_CANDIDATE_REGEX = Regex("(?<![0-9A-Za-z$-])(?:G-)?([0-9]{4,8})(?![0-9A-Za-z%])")

    /**
     * Extracts a 4–8 digit OTP / 2FA code from [title] and [body] when the message
     * contains authentication context keywords. Strips `-` / space separators from
     * grouped 3+3 codes (e.g. `482-910` -> `482910`).
     */
    fun extractOtpCode(title: String, body: String): String? {
        if (NativeAccelerator.isNativeAvailable) {
            return NativeAccelerator.extractOtp(title, body)
        }
        val combined = "$title $body"
        val lower = combined.lowercase()
        if (CONTEXT_KEYWORDS.none { lower.contains(it) }) {
            return null
        }
        val grouped = PREFIXED_OR_GROUPED_REGEX.find(combined)?.groupValues?.getOrNull(1)
            ?.replace("-", "")
            ?.replace(" ", "")
        if (grouped != null && grouped.length == 6) {
            return grouped
        }
        val matches = DIGIT_CANDIDATE_REGEX.findAll(combined).map { it.groupValues[1] }.toList()
        // Prefer 6-digit codes first, then 4..8 digit codes that don't look like a 202x year
        val sixDigit = matches.firstOrNull { it.length == 6 }
        if (sixDigit != null) return sixDigit
        return matches.firstOrNull { candidate ->
            !(candidate.length == 4 && candidate.startsWith("202"))
        }
    }
}

object ProximitySecurityProtocol {
    const val CATEGORY_SECURITY: String = "sec"
    const val CMD_WORKSTATION_LOCK: String = "workstation_lock"
    const val CMD_FIND_MY_RING: String = "find_my_ring"
    const val CMD_UNLOCK_CHALLENGE: String = "unlock_challenge"
    const val INFO_UNLOCK_RESPONSE: String = "unlock_response"
    const val BIO_UNLOCK_SIG_TAG: String = "ec0-bio-unlock-v1"
    const val MAX_CHALLENGE_TTL_SEC: Int = 30

    private val CHALLENGE_HEX_REGEX = Regex("^[0-9a-f]{64}$")
    private val DEVICE_ID_REGEX = Regex("^[0-9a-f]{64}$")

    fun isValidChallengeHex(hex: String): Boolean = CHALLENGE_HEX_REGEX.matches(hex.lowercase())
    fun isValidDeviceId(id: String): Boolean = DEVICE_ID_REGEX.matches(id.lowercase())

    /**
     * Deterministic Ed25519 signature preimage signed by the phone ONLY after hardware
     * `BiometricPrompt` succeeds, binding the 32-byte single-use challenge to both peers.
     */
    fun biometricUnlockPreimage(
        challengeHex: String,
        desktopDeviceId: String,
        phoneDeviceId: String,
        action: String,
        timestampMs: Long,
    ): ByteArray {
        require(isValidChallengeHex(challengeHex)) { "Invalid unlock challenge hex" }
        require(isValidDeviceId(desktopDeviceId)) { "Invalid desktop deviceId" }
        require(isValidDeviceId(phoneDeviceId)) { "Invalid phone deviceId" }
        require(action in UnlockChallengeCommand.VALID_ACTIONS) { "Unsupported unlock action: '$action'" }
        return buildString(192) {
            append(BIO_UNLOCK_SIG_TAG).append('\n')
            append(challengeHex.lowercase()).append('\n')
            append(desktopDeviceId.lowercase()).append('\n')
            append(phoneDeviceId.lowercase()).append('\n')
            append(action).append('\n')
            append(timestampMs.toString())
        }.encodeToByteArray()
    }
}

/**
 * Single-use 32-byte cryptographic challenge sent by the Linux desktop to request
 * biometric approval (Fingerprint / Face) from the paired Android phone.
 */
data class UnlockChallengeCommand(
    val challengeHex: String,
    val desktopDeviceId: String,
    val desktopAlias: String,
    val action: String = ACTION_UNLOCK_SESSION,
    val ttlSeconds: Int = ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC,
    val timestampMs: Long,
) {
    init {
        require(ProximitySecurityProtocol.isValidChallengeHex(challengeHex)) { "challengeHex must be 64 hex chars" }
        require(ProximitySecurityProtocol.isValidDeviceId(desktopDeviceId)) { "desktopDeviceId must be 64 hex chars" }
        require(desktopAlias.isNotBlank() && desktopAlias.length <= 64 && desktopAlias.none { it.code < 32 }) {
            "Invalid desktopAlias"
        }
        require(action in VALID_ACTIONS) { "Unsupported unlock challenge action: '$action'" }
        require(ttlSeconds in 5..ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC) {
            "ttlSeconds must be in 5..${ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC}"
        }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action)
        put("challenge_hex", challengeHex.lowercase())
        put("desktop_alias", desktopAlias)
        put("desktop_id", desktopDeviceId.lowercase())
        put("ts_ms", timestampMs)
        put("ttl_sec", ttlSeconds)
    }

    companion object {
        const val ACTION_UNLOCK_SESSION: String = "unlock_session"
        const val ACTION_APPROVE_SUDO: String = "approve_sudo"
        val VALID_ACTIONS: Set<String> = setOf(ACTION_UNLOCK_SESSION, ACTION_APPROVE_SUDO)

        fun fromJsonObject(obj: JsonObject): UnlockChallengeCommand = UnlockChallengeCommand(
            challengeHex = (obj["challenge_hex"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'challenge_hex' in unlock_challenge"),
            desktopDeviceId = (obj["desktop_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'desktop_id' in unlock_challenge"),
            desktopAlias = ((obj["desktop_alias"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "Linux Desktop")
                .take(64),
            action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ACTION_UNLOCK_SESSION,
            ttlSeconds = ((obj["ttl_sec"] as? JsonPrimitive)?.intOrNull ?: ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC)
                .coerceIn(5, ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC),
            timestampMs = (obj["ts_ms"] as? JsonPrimitive)?.longOrNull ?: 0L,
        )
    }
}

/**
 * Signed response returned by Android after `BiometricPrompt` succeeds or is declined.
 */
data class UnlockResponseInfo(
    val challengeHex: String,
    val approved: Boolean,
    val sigB64u: String? = null,
    val timestampMs: Long,
    val reason: String = "",
) {
    init {
        require(ProximitySecurityProtocol.isValidChallengeHex(challengeHex)) { "Invalid challengeHex" }
        if (approved) {
            require(!sigB64u.isNullOrBlank() && sigB64u.length in 80..96) {
                "Approved unlock_response requires an Ed25519 signature"
            }
        }
        require(reason.length <= 128 && reason.none { it.code < 32 }) { "Invalid unlock reason" }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("approved", approved)
        put("challenge_hex", challengeHex.lowercase())
        if (reason.isNotBlank()) put("reason", reason)
        if (!sigB64u.isNullOrBlank()) put("sig", sigB64u)
        put("ts_ms", timestampMs)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): UnlockResponseInfo = UnlockResponseInfo(
            challengeHex = (obj["challenge_hex"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'challenge_hex' in unlock_response"),
            approved = (obj["approved"] as? JsonPrimitive)?.booleanOrNull ?: false,
            sigB64u = (obj["sig"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            timestampMs = (obj["ts_ms"] as? JsonPrimitive)?.longOrNull ?: 0L,
            reason = ((obj["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").take(128),
        )
    }
}

data class WorkstationLockCommand(
    val action: String = ACTION_LOCK,
    val reason: String = "remote_request",
) {
    init {
        require(action == ACTION_LOCK || action == ACTION_UNLOCK_HINT) {
            "Unsupported workstation_lock action: '$action'"
        }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action)
        put("reason", reason)
    }

    companion object {
        const val ACTION_LOCK: String = "lock"
        const val ACTION_UNLOCK_HINT: String = "unlock_hint"

        fun fromJsonObject(obj: JsonObject): WorkstationLockCommand {
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ACTION_LOCK
            val reason = (obj["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "remote_request"
            return WorkstationLockCommand(action = action, reason = reason)
        }
    }
}

data class FindMyRingCommand(
    val action: String = ACTION_START_RING,
    val durationSeconds: Int = 15,
    val overrideDnd: Boolean = true,
) {
    init {
        require(action == ACTION_START_RING || action == ACTION_STOP_RING) {
            "Unsupported find_my_ring action: '$action'"
        }
        require(durationSeconds in 1..120) {
            "durationSeconds must be in 1..120 (got $durationSeconds)"
        }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action)
        put("duration_sec", durationSeconds)
        put("override_dnd", overrideDnd)
    }

    companion object {
        const val ACTION_START_RING: String = "start_ring"
        const val ACTION_STOP_RING: String = "stop_ring"

        fun fromJsonObject(obj: JsonObject): FindMyRingCommand {
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ACTION_START_RING
            val duration = (obj["duration_sec"] as? JsonPrimitive)?.intOrNull ?: 15
            val overrideDnd = (obj["override_dnd"] as? JsonPrimitive)?.booleanOrNull ?: true
            return FindMyRingCommand(
                action = action,
                durationSeconds = duration,
                overrideDnd = overrideDnd,
            )
        }
    }
}

/**
 * Normalized (`0..1000` permille) point in a Continuity Sketch annotation stroke.
 */
data class ContinuitySketchPoint(
    val xPermille: Int,
    val yPermille: Int,
) {
    init {
        require(xPermille in 0..1_000) { "xPermille out of range: $xPermille" }
        require(yPermille in 0..1_000) { "yPermille out of range: $yPermille" }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("x", xPermille)
        put("y", yPermille)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): ContinuitySketchPoint = ContinuitySketchPoint(
            xPermille = (obj["x"] as? JsonPrimitive)?.intOrNull ?: 0,
            yPermille = (obj["y"] as? JsonPrimitive)?.intOrNull ?: 0,
        )
    }
}

data class ContinuitySketchStroke(
    val colorHex: String = "#3B82F6",
    val strokeWidthPx: Int = 4,
    val points: List<ContinuitySketchPoint>,
) {
    init {
        require(points.isNotEmpty()) { "ContinuitySketchStroke must contain at least 1 point" }
        require(strokeWidthPx in 1..64) { "strokeWidthPx must be in 1..64" }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("color", colorHex)
        put(
            "points",
            buildJsonArray {
                for (pt in points) add(pt.toJsonObject())
            },
        )
        put("width_px", strokeWidthPx)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): ContinuitySketchStroke {
            val color = (obj["color"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "#3B82F6"
            val width = (obj["width_px"] as? JsonPrimitive)?.intOrNull ?: 4
            val ptsArr = (obj["points"] as? JsonArray) ?: emptyList()
            val pts = ptsArr.mapNotNull { el ->
                (el as? JsonObject)?.let { ContinuitySketchPoint.fromJsonObject(it) }
            }
            return ContinuitySketchStroke(
                colorHex = color,
                strokeWidthPx = width,
                points = pts,
            )
        }
    }
}

data class ContinuitySketchOverlay(
    val baseClipSha256: String,
    val strokes: List<ContinuitySketchStroke>,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("base_clip_sha256", baseClipSha256)
        put(
            "strokes",
            buildJsonArray {
                for (s in strokes) add(s.toJsonObject())
            },
        )
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): ContinuitySketchOverlay {
            val sha = (obj["base_clip_sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            val arr = (obj["strokes"] as? JsonArray) ?: emptyList()
            val strokes = arr.mapNotNull { el ->
                (el as? JsonObject)?.let { ContinuitySketchStroke.fromJsonObject(it) }
            }
            return ContinuitySketchOverlay(baseClipSha256 = sha, strokes = strokes)
        }
    }
}
