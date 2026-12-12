/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure JVM-testable helpers extracted from MainActivity:
 * Share Sheet URI validation, peer link state mapping, link telemetry calculation,
 * and dynamic tile registry mapping.
 */
package ec0.android

import ec0.core.engine.EngineCapability
import ec0.core.engine.EngineConnectionState
import ec0.core.engine.android.PairingStepState
import ec0.core.engine.protocol.PresenceBeaconInfo
import ec0.core.engine.protocol.beaconCapabilityWireNames
import ec0.ui.models.CapabilityTile
import ec0.ui.models.LinkTelemetryUi
import ec0.ui.models.PeerLinkState
import ec0.ui.models.computeTileRegistry

/**
 * Pure defensive validator for incoming Android `ACTION_SEND` / `ACTION_SEND_MULTIPLE`
 * share intents (unit-tested on JVM without android.jar):
 *   - Accepts ONLY `content://` URIs (blocks `file://` path exfiltration attacks!).
 *   - Rejects any URI whose authority belongs to ec0 itself (prevents self-provider loops).
 *   - Sanitizes display filenames to strip path separators, `..`, and control characters.
 */
object ShareIntentSanitizer {
    /** Hard upper bound on files accepted from a single external share intent to prevent cache-exhaustion DoS. */
    const val MAX_SHARE_BATCH_FILES: Int = 64

    fun isAllowedShareUri(uriString: String?, appPackageName: String = "ec0.android"): Boolean {
        val raw = uriString?.trim() ?: return false
        if (raw.length > 2048) return false
        if (raw.any { it.code < 32 || it.code == 127 || it.isWhitespace() }) return false
        if (!raw.startsWith("content://", ignoreCase = true)) return false
        val afterScheme = raw.substring("content://".length)
        val rawAuthority = afterScheme.substringBefore('/').lowercase()
        val hostAuthority = rawAuthority.substringAfterLast('@').substringBefore(':')
        if (hostAuthority.isBlank()) return false
        val pathPart = afterScheme.substringAfter('/', missingDelimiterValue = "")
        if (pathPart.split('/').any { it == ".." || it.equals("%2e%2e", ignoreCase = true) }) {
            return false
        }
        val ownPkg = appPackageName.trim().lowercase()
        if (ownPkg.isNotEmpty() && (hostAuthority == ownPkg || hostAuthority.startsWith("$ownPkg."))) {
            return false
        }
        return true
    }

    fun sanitizeShareFileName(raw: String?, fallback: String = "shared-file"): String {
        val cleaned = raw.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("..", "_")
            .filter { ch -> ch >= ' ' && ch != '\u007f' && ch != '/' && ch != '\\' && ch != '\u0000' }
            .trim()
            .take(160)
        return cleaned.ifBlank { fallback }
    }
}

/**
 * Pure peerLink mapping: "Wi-Fi TLS" while an engine session is CONNECTED
 * (or the pairing pipeline has committed), "searching" otherwise.
 */
fun mapPeerLinkState(
    pairing: PairingStepState,
    hasPinnedPeers: Boolean,
    connectionStates: Map<String, EngineConnectionState>,
): PeerLinkState = when {
    connectionStates.values.any { it == EngineConnectionState.CONNECTED } ||
        pairing is PairingStepState.Connected ->
        PeerLinkState(connected = true, transport = "Wi-Fi TLS")
    else -> PeerLinkState(connected = false, transport = "searching")
}

/**
 * Pure Android link telemetry computer: calculates live grade, jitter, and recommended
 * bitrate from measured session RTT samples so Continuity telemetry never stalls at "Offline"
 * while a session is connected.
 */
fun computeAndroidLinkTelemetry(
    connected: Boolean,
    rttSamplesMs: List<Int>,
): LinkTelemetryUi {
    if (!connected) {
        return LinkTelemetryUi(
            transportLabel = "Offline",
            rttSamplesMs = rttSamplesMs,
            autoFailoverActive = false,
            gradeLabel = "Offline",
            jitterMs = 0,
            recommendedBitrateMbps = 0,
        )
    }
    val effectiveSamples = if (rttSamplesMs.isNotEmpty()) rttSamplesMs else listOf(4)
    val avgRtt = effectiveSamples.average()
    val jitter = if (effectiveSamples.size >= 2) {
        effectiveSamples.zipWithNext { a, b -> kotlin.math.abs(b - a) }.average().toInt()
    } else {
        0
    }
    val (grade, bitrate) = when {
        avgRtt <= 15.0 && jitter <= 10 -> "Excellent" to 16
        avgRtt <= 40.0 && jitter <= 25 -> "Good" to 12
        avgRtt <= 100.0 -> "Fair" to 8
        else -> "Degraded" to 4
    }
    return LinkTelemetryUi(
        transportLabel = "Wi-Fi Encrypted",
        rttSamplesMs = effectiveSamples,
        autoFailoverActive = false,
        gradeLabel = grade,
        jitterMs = jitter,
        recommendedBitrateMbps = bitrate,
    )
}

/**
 * The phone's honest support set for the dynamic tile registry.
 */
val phoneLocalTileSupport: Set<EngineCapability> = setOf(
    EngineCapability.CLIPBOARD,
    EngineCapability.FILE,
    EngineCapability.NOTIFICATION,
    EngineCapability.INPUT,
    EngineCapability.MEDIA_CONTROL,
    EngineCapability.FIND_MY,
)

/**
 * Pure tile-registry mapping: the phone's dashboard tiles = the DESKTOP's beacon
 * capabilities ∩ [phoneLocalSupport].
 */
fun mapPhoneTileRegistry(
    peerPresence: Map<String, PresenceBeaconInfo>,
    connectionStates: Map<String, EngineConnectionState>,
    phoneLocalSupport: Set<EngineCapability> = phoneLocalTileSupport,
): List<CapabilityTile> = computeTileRegistry(
    peerCapabilities = peerPresence.mapValues { (_, beacon) ->
        beaconCapabilityWireNames(beacon.capabilities)
    },
    localSupport = beaconCapabilityWireNames(phoneLocalSupport),
    onlineByDevice = connectionStates.mapValues { (_, state) ->
        state == EngineConnectionState.CONNECTED
    },
)
