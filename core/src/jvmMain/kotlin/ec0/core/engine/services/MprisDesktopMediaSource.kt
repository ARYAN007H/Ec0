/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * B2 — MPris2 desktop media source over the session bus. Enumerates
 * `org.mpris.MediaPlayer2.*` players, exposes PlaybackStatus/Metadata/
 * Position as a StateFlow the phone renders, and scopes control commands to
 * the ACTIVE player (playerctl `--player=` targeting).
 *
 * All D-Bus text is produced by `busctl --user --json=short` invocations
 * (injected launcher — CI parses fixtures, never a live session):
 *   - player enumeration: `busctl --user list` rows containing
 *     `org.mpris.MediaPlayer2.`
 *   - properties: `busctl --user get-property <dest> /org/mpris/MediaPlayer2
 *     org.mpris.MediaPlayer2.Player <Property>` → {"type":"…","data":[…]}
 */
package ec0.core.engine.services

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import ec0.core.engine.protocol.MediaControlCommand
import ec0.core.engine.protocol.MediaPlaybackState
import ec0.core.engine.protocol.MediaSessionInfo


/** Pure parsing of busctl output — fixture-tested, no live D-Bus. */
object MprisParser {

    const val MPRIS_PREFIX: String = "org.mpris.MediaPlayer2."

    /** Extracts MPris destination names from a `busctl --user list` dump
     *  (first column; instance-suffixed names like firefox.instance1234 are
     *  valid destinations). */
    fun parseListNames(raw: String): List<String> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.contains(MPRIS_PREFIX) }
            .mapNotNull { line ->
                line.split(Regex("\\s+")).firstOrNull { it.startsWith(MPRIS_PREFIX) }
            }
            .distinct()
            .toList()

    /**
     * Parses BOTH real Linux `busctl --json=short` scalar payloads
     * (`{"type":"s","data":"Playing"}`) and array-wrapped fixture payloads
     * (`{"type":"s","data":["Playing"]}`).
     */
    fun parseStringProperty(raw: String): String? = runCatching {
        val root = Json.parseToJsonElement(raw).jsonObject
        if (root["type"]?.jsonPrimitive?.contentOrNull != "s") return null
        val dataEl = root["data"] ?: return null
        val prim = when (dataEl) {
            is JsonPrimitive -> dataEl
            is kotlinx.serialization.json.JsonArray -> dataEl.firstOrNull() as? JsonPrimitive
            else -> null
        }
        prim?.takeIf { it.isString }?.contentOrNull
    }.getOrNull()

    /**
     * Parses BOTH scalar (`{"type":"x","data":231000000}`) and array-wrapped
     * (`{"type":"x","data":[231000000]}`) int64 microsecond properties.
     */
    fun parseInt64Property(raw: String): Long? = runCatching {
        val root = Json.parseToJsonElement(raw).jsonObject
        if (root["type"]?.jsonPrimitive?.contentOrNull != "x") return null
        val dataEl = root["data"] ?: return null
        val prim = when (dataEl) {
            is JsonPrimitive -> dataEl
            is kotlinx.serialization.json.JsonArray -> dataEl.firstOrNull() as? JsonPrimitive
            else -> null
        }
        prim?.longOrNull
    }.getOrNull()

    /**
     * Parses an `a{sv}` Metadata payload into a flat map of the keys ec0
     * cares about: xesam:title, xesam:artist, xesam:album, mpris:length.
     * Handles BOTH real `busctl --json=short` scalar variant values (`"data":"Title"`)
     * AND array-wrapped variant values (`"data":["Title"]`) for `s`, `as`, `x`, `t`.
     */
    fun parseMetadata(raw: String): Map<String, String> = runCatching {
        val root = Json.parseToJsonElement(raw).jsonObject
        if (root["type"]?.jsonPrimitive?.contentOrNull != "a{sv}") return emptyMap()
        val dataRoot = root["data"] ?: return emptyMap()
        val entries: JsonObject = when (dataRoot) {
            is JsonObject -> dataRoot
            is kotlinx.serialization.json.JsonArray -> dataRoot.firstOrNull() as? JsonObject ?: return emptyMap()
            else -> return emptyMap()
        }
        val out = mutableMapOf<String, String>()
        for ((key, value) in entries) {
            val valueObj = value as? JsonObject ?: continue
            val type = valueObj["type"]?.jsonPrimitive?.contentOrNull ?: continue
            val rawData = valueObj["data"] ?: continue
            when (type) {
                "s", "o" -> {
                    val str = when (rawData) {
                        is JsonPrimitive -> rawData.contentOrNull
                        is kotlinx.serialization.json.JsonArray ->
                            (rawData.firstOrNull() as? JsonPrimitive)?.contentOrNull
                        else -> null
                    }
                    if (!str.isNullOrBlank()) out[key] = str
                }
                "as" -> {
                    val joined = when (rawData) {
                        is kotlinx.serialization.json.JsonArray -> {
                            val first = rawData.firstOrNull()
                            if (first is kotlinx.serialization.json.JsonArray) {
                                first.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(", ")
                            } else {
                                rawData.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(", ")
                            }
                        }
                        is JsonPrimitive -> rawData.contentOrNull.orEmpty()
                        else -> ""
                    }
                    if (joined.isNotBlank()) out[key] = joined
                }
                "x", "t", "i", "u" -> {
                    val num = when (rawData) {
                        is JsonPrimitive -> rawData.longOrNull
                        is kotlinx.serialization.json.JsonArray ->
                            (rawData.firstOrNull() as? JsonPrimitive)?.longOrNull
                        else -> null
                    }
                    if (num != null) out[key] = num.toString()
                }
            }
        }
        out
    }.getOrDefault(emptyMap())

    /**
     * Formats noisy D-Bus MPRIS instance suffixes (e.g. `org.mpris.MediaPlayer2.brave.instance2627`)
     * into clean human names (`Brave`, `Firefox`, `Chromium`) while preserving simple player IDs (`vlc`).
     */
    fun formatFriendlyPlayerName(playerId: String): String {
        val raw = playerId.removePrefix(MPRIS_PREFIX)
        val instanceIdx = raw.indexOf(".instance")
        if (instanceIdx > 0) {
            val base = raw.substring(0, instanceIdx).substringAfterLast('.')
            return base.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase() else ch.toString()
            }
        }
        return raw
    }

    /** Scores candidate MPRIS sessions so active playback always beats idle browser tabs. */
    fun scoreCandidate(info: MediaSessionInfo): Int {
        val hasTitle = info.title.isNotBlank() && info.title != "Unknown title"
        return when (info.state) {
            MediaPlaybackState.PLAYING -> if (hasTitle) 100 else 75
            MediaPlaybackState.PAUSED -> if (hasTitle) 60 else 30
            MediaPlaybackState.STOPPED -> if (hasTitle) 20 else 0
        }
    }

    /** Builds the ec0 media-session model from parsed MPris properties. */
    fun toMediaSessionInfo(
        playerId: String,
        playbackStatus: String?,
        metadata: Map<String, String>,
        positionUs: Long?,
    ): MediaSessionInfo = MediaSessionInfo(
        playerName = formatFriendlyPlayerName(playerId),
        title = metadata["xesam:title"]?.takeIf { it.isNotBlank() } ?: "Unknown title",
        artist = metadata["xesam:artist"] ?: "",
        album = metadata["xesam:album"] ?: "",
        state = when (playbackStatus) {
            "Playing" -> MediaPlaybackState.PLAYING
            "Paused" -> MediaPlaybackState.PAUSED
            else -> MediaPlaybackState.STOPPED
        },
        positionMs = (positionUs ?: 0L) / 1_000,
        durationMs = metadata["mpris:length"]?.toLongOrNull()?.div(1_000) ?: 0L,
        volumePct = 100,
    )

    private val SAFE_PLAYER_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")

    /** Returns true only for safe D-Bus / playerctl player identifiers (no leading '-' or shell/control chars). */
    fun isValidPlayerId(playerId: String): Boolean =
        playerId.isNotBlank() && SAFE_PLAYER_ID_REGEX.matches(playerId)

    /** playerctl targeting a SPECIFIC player (kills firstOrNull ambiguity + rejects invalid player IDs). */
    fun buildTargetedPlayerctlCommand(command: MediaControlCommand, playerId: String): List<String>? {
        if (!isValidPlayerId(playerId)) return null
        val base = listOf("playerctl", "--player=$playerId")
        return when (command.action) {
            MediaControlCommand.ACTION_PLAY -> base + "play"
            MediaControlCommand.ACTION_PAUSE -> base + "pause"
            MediaControlCommand.ACTION_PLAY_PAUSE -> base + "play-pause"
            MediaControlCommand.ACTION_NEXT -> base + "next"
            MediaControlCommand.ACTION_PREVIOUS -> base + "previous"
            MediaControlCommand.ACTION_SET_VOLUME -> {
                val vol = (command.volumePct ?: 100).coerceIn(0, 100)
                base + "volume" + "%.2f".format(java.util.Locale.US, vol / 100.0)
            }
            else -> null
        }
    }

}

/**
 * Polls MPris properties over the session bus and exposes the active
 * player's state. The [launcher] is injected — CI tests parse fixtures.
 */
class MprisDesktopMediaSource(
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val timeoutMs: Long = 5_000L,
) {
    private val _session = MutableStateFlow<MediaSessionInfo?>(null)
    val mediaSession: StateFlow<MediaSessionInfo?> = _session.asStateFlow()

    private var activePlayerId: String? = null
    private var explicitlyPinnedPlayerId: String? = null

    fun buildListNamesCommand(): List<String> =
        listOf("busctl", "--user", "list")

    fun buildGetPropertyCommand(playerId: String, property: String): List<String> =
        listOf(
            "busctl", "--user", "get-property",
            playerId, "/org/mpris/MediaPlayer2", "org.mpris.MediaPlayer2.Player", property,
            "--json=short",
        )

    private fun readPlayerSession(playerId: String): MediaSessionInfo? {
        val statusRes = runCatching { launcher.runBlockingCommand(buildGetPropertyCommand(playerId, "PlaybackStatus"), timeoutMs) }
            .getOrNull()
        val statusRaw = statusRes?.stdout?.trim().takeUnless { it.isNullOrBlank() }
        val metadataRaw = runCatching { launcher.runBlockingCommand(buildGetPropertyCommand(playerId, "Metadata"), timeoutMs) }
            .getOrNull()?.stdout?.trim().takeUnless { it.isNullOrBlank() }
        if (statusRaw == null && metadataRaw == null) return null
        val positionRaw = runCatching { launcher.runBlockingCommand(buildGetPropertyCommand(playerId, "Position"), timeoutMs) }
            .getOrNull()?.stdout?.trim().takeUnless { it.isNullOrBlank() }

        return MprisParser.toMediaSessionInfo(
            playerId = playerId,
            playbackStatus = statusRaw?.let(MprisParser::parseStringProperty),
            metadata = metadataRaw?.let(MprisParser::parseMetadata) ?: emptyMap(),
            positionUs = positionRaw?.let(MprisParser::parseInt64Property),
        )
    }

    /**
     * One poll tick: if a player was explicitly pinned via [setActivePlayer], reads it
     * directly; otherwise scores ALL live MPRIS2 players each poll so active playback
     * automatically wins over idle browser tabs and exited players clear cleanly.
     */
    fun poll(nowMs: Long = System.currentTimeMillis()): MediaSessionInfo? {
        val pinned = explicitlyPinnedPlayerId
        if (pinned != null) {
            val info = readPlayerSession(pinned)
            if (info != null) {
                activePlayerId = pinned
                _session.value = info
                return info
            }
            // Pinned player disappeared — fall through to live enumeration
            explicitlyPinnedPlayerId = null
            activePlayerId = null
        }

        val players = listPlayers()
        if (players.isEmpty()) {
            activePlayerId = null
            _session.value = null
            return null
        }

        var bestPlayer: String? = null
        var bestInfo: MediaSessionInfo? = null
        var bestScore = -1
        for (candidateId in players.take(8)) {
            val info = readPlayerSession(candidateId) ?: continue
            val score = MprisParser.scoreCandidate(info)
            if (score > bestScore) {
                bestScore = score
                bestPlayer = candidateId
                bestInfo = info
            }
        }

        // Do not publish an empty Stopped player with "Unknown title"
        if (bestInfo == null || bestScore <= 0) {
            activePlayerId = bestPlayer
            _session.value = null
            return null
        }

        activePlayerId = bestPlayer
        _session.value = bestInfo
        return bestInfo
    }

    /** Sets the player subsequent polls + commands target (from enumeration). */
    fun setActivePlayer(playerId: String?) {
        explicitlyPinnedPlayerId = playerId
        activePlayerId = playerId
    }

    fun listPlayers(raw: String? = null): List<String> {
        val dump = raw ?: runCatching { launcher.runBlockingCommand(buildListNamesCommand(), timeoutMs) }
            .getOrNull()?.stdout ?: return emptyList()
        return MprisParser.parseListNames(dump)
    }

    fun firstPlayerOrNull(raw: String? = null): String? = listPlayers(raw).firstOrNull()

    /** Targeted control command for the active player (argv — see [MprisParser]). */
    fun buildTargetedCommand(command: MediaControlCommand): List<String>? {
        val player = activePlayerId ?: return null
        return MprisParser.buildTargetedPlayerctlCommand(command, player)
    }
}
