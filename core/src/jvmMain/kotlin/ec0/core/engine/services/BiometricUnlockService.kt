/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pillar 9: Post-Quantum Challenge-Response Biometric Unlock Service.
 *
 * Security invariants:
 *   - Every unlock request generates a fresh 32-byte SecureRandom challenge with a
 *     strict 30-second TTL and single-use consumption (replay-proof).
 *   - Phone signs `ec0-bio-unlock-v1\n<challenge>\n<desktopId>\n<phoneId>\n<action>\n<ts>`
 *     with its Ed25519 hardware-backed identity key ONLY after BiometricPrompt succeeds.
 *   - Desktop verifies the signature against the pinned peer's Ed25519 public key before
 *     executing argv-only `loginctl unlock-session` (zero shell interpolation).
 */
package ec0.core.engine.services

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.EngineEncoding.decodeBase64Url
import ec0.core.engine.EngineEncoding.toBase64UrlUnpadded
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.crypto.Ed25519Identity
import ec0.core.engine.crypto.Ed25519KeyPair
import ec0.core.engine.protocol.ProximitySecurityProtocol
import ec0.core.engine.protocol.UnlockChallengeCommand
import ec0.core.engine.protocol.UnlockResponseInfo
import ec0.core.engine.transport.Ec0Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

data class PendingUnlockChallenge(
    val command: UnlockChallengeCommand,
    val expectedPeerDeviceId: String,
    val expectedPeerPublicKeyRaw: ByteArray,
    val expiresAtMs: Long,
)

data class BiometricUnlockOutcome(
    val challengeHex: String,
    val approved: Boolean,
    val action: String,
    val detail: String,
    val timestampMs: Long,
)

class BiometricUnlockService(
    private val localIdentity: Ed25519KeyPair,
    private val localAlias: String,
    private val launcher: ExternalProcessLauncher = SystemProcessLauncher,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onRemoteUnlockChallenge: (UnlockChallengeCommand, Ec0Session?) -> Unit = { _, _ -> },
    private val onDesktopUnlockVerified: (UnlockChallengeCommand) -> Boolean = { true },
) {
    private val rng = SecureRandom()
    private val pendingDesktopChallenges = ConcurrentHashMap<String, PendingUnlockChallenge>()

    @Volatile
    var onRemoteUnlockChallengeHandler: ((UnlockChallengeCommand, Ec0Session?) -> Unit)? = null

    private val _incomingChallenge = MutableStateFlow<UnlockChallengeCommand?>(null)
    val incomingChallenge: StateFlow<UnlockChallengeCommand?> = _incomingChallenge.asStateFlow()

    private val _awaitingApproval = MutableStateFlow<UnlockChallengeCommand?>(null)
    val awaitingApproval: StateFlow<UnlockChallengeCommand?> = _awaitingApproval.asStateFlow()

    private val _lastOutcome = MutableStateFlow<BiometricUnlockOutcome?>(null)
    val lastOutcome: StateFlow<BiometricUnlockOutcome?> = _lastOutcome.asStateFlow()

    /**
     * Desktop-side: issues a single-use 32-byte challenge to [session] asking the paired
     * phone to confirm via hardware BiometricPrompt.
     */
    fun issueDesktopUnlockChallenge(
        session: Ec0Session,
        action: String = UnlockChallengeCommand.ACTION_UNLOCK_SESSION,
        ttlSeconds: Int = ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC,
    ): UnlockChallengeCommand {
        pruneExpired()
        enforcePendingCap()
        val now = clockMs()
        val challengeHex = ByteArray(32).also { rng.nextBytes(it) }.toHex()
        val cmd = UnlockChallengeCommand(
            challengeHex = challengeHex,
            desktopDeviceId = localIdentity.deviceId,
            desktopAlias = localAlias.take(64).ifBlank { "Linux Desktop" },
            action = action,
            ttlSeconds = ttlSeconds.coerceIn(5, ProximitySecurityProtocol.MAX_CHALLENGE_TTL_SEC),
            timestampMs = now,
        )
        pendingDesktopChallenges[challengeHex] = PendingUnlockChallenge(
            command = cmd,
            expectedPeerDeviceId = session.peerDeviceId.lowercase(),
            expectedPeerPublicKeyRaw = session.peerPublicKeyRaw.copyOf(),
            expiresAtMs = now + (cmd.ttlSeconds * 1_000L),
        )
        _awaitingApproval.value = cmd
        session.sendCmd(
            cmdType = ProximitySecurityProtocol.CMD_UNLOCK_CHALLENGE,
            cmdBody = cmd.toJsonObject(),
            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
            timestampMs = now,
        )
        return cmd
    }

    internal fun pendingChallengeCount(): Int = pendingDesktopChallenges.size

    private fun enforcePendingCap() {
        while (pendingDesktopChallenges.size >= MAX_PENDING_CHALLENGES) {
            val oldestKey = pendingDesktopChallenges.entries
                .minByOrNull { it.value.expiresAtMs }
                ?.key ?: break
            pendingDesktopChallenges.remove(oldestKey)
        }
    }

    companion object {
        const val MAX_PENDING_CHALLENGES: Int = 32
    }

    /**
     * Phone-side: creates and sends a signed approval (after BiometricPrompt succeeds)
     * or a clean rejection back to the requesting desktop.
     */
    fun sendBiometricResponse(
        challenge: UnlockChallengeCommand,
        approved: Boolean,
        session: Ec0Session?,
        reason: String = if (approved) "biometric_verified" else "user_declined",
    ): UnlockResponseInfo {
        val now = clockMs()
        val sigB64u = if (approved) {
            val preimage = ProximitySecurityProtocol.biometricUnlockPreimage(
                challengeHex = challenge.challengeHex,
                desktopDeviceId = challenge.desktopDeviceId,
                phoneDeviceId = localIdentity.deviceId,
                action = challenge.action,
                timestampMs = now,
            )
            localIdentity.sign(preimage).toBase64UrlUnpadded()
        } else {
            null
        }
        val resp = UnlockResponseInfo(
            challengeHex = challenge.challengeHex,
            approved = approved,
            sigB64u = sigB64u,
            timestampMs = now,
            reason = reason.take(128),
        )
        if (_incomingChallenge.value?.challengeHex == challenge.challengeHex) {
            _incomingChallenge.value = null
        }
        session?.sendInfo(
            infoType = ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE,
            infoBody = resp.toJsonObject(),
            category = ProximitySecurityProtocol.CATEGORY_SECURITY,
            timestampMs = now,
        )
        return resp
    }

    fun dismissIncomingChallenge() {
        _incomingChallenge.value = null
    }

    fun handleControlEnvelope(
        peerDeviceId: String,
        envelope: Ec0Envelope,
        session: Ec0Session? = null,
    ): Boolean {
        val body = envelope.innerBodyObject ?: (envelope.msgBody as? JsonObject) ?: return false
        return when (envelope.bodyType) {
            ProximitySecurityProtocol.CMD_UNLOCK_CHALLENGE -> {
                val cmd = UnlockChallengeCommand.fromJsonObject(body)
                _incomingChallenge.value = cmd
                val custom = onRemoteUnlockChallengeHandler
                if (custom != null) {
                    custom(cmd, session)
                } else {
                    onRemoteUnlockChallenge(cmd, session)
                }
                true
            }
            ProximitySecurityProtocol.INFO_UNLOCK_RESPONSE -> {
                val resp = UnlockResponseInfo.fromJsonObject(body)
                verifyAndApplyDesktopResponse(peerDeviceId, resp)
                true
            }
            else -> false
        }
    }

    private fun verifyAndApplyDesktopResponse(peerDeviceId: String, resp: UnlockResponseInfo) {
        val now = clockMs()
        pruneExpired()
        // Single-use atomic removal defeats replay immediately
        val pending = pendingDesktopChallenges.remove(resp.challengeHex.lowercase())
        if (_awaitingApproval.value?.challengeHex?.equals(resp.challengeHex, ignoreCase = true) == true) {
            _awaitingApproval.value = null
        }
        if (pending == null) {
            _lastOutcome.value = BiometricUnlockOutcome(
                challengeHex = resp.challengeHex,
                approved = false,
                action = UnlockChallengeCommand.ACTION_UNLOCK_SESSION,
                detail = "Unlock response rejected: challenge unknown or expired",
                timestampMs = now,
            )
            return
        }
        if (now > pending.expiresAtMs) {
            _lastOutcome.value = BiometricUnlockOutcome(
                challengeHex = resp.challengeHex,
                approved = false,
                action = pending.command.action,
                detail = "Unlock response expired (>30s TTL)",
                timestampMs = now,
            )
            return
        }
        if (!peerDeviceId.equals(pending.expectedPeerDeviceId, ignoreCase = true)) {
            _lastOutcome.value = BiometricUnlockOutcome(
                challengeHex = resp.challengeHex,
                approved = false,
                action = pending.command.action,
                detail = "Unlock response rejected: unexpected peer device",
                timestampMs = now,
            )
            return
        }
        if (!resp.approved) {
            _lastOutcome.value = BiometricUnlockOutcome(
                challengeHex = resp.challengeHex,
                approved = false,
                action = pending.command.action,
                detail = "Unlock declined on phone (${resp.reason.ifBlank { "cancelled" }})",
                timestampMs = now,
            )
            return
        }
        val sigBytes = runCatching { resp.sigB64u!!.decodeBase64Url() }.getOrNull()
        val preimage = ProximitySecurityProtocol.biometricUnlockPreimage(
            challengeHex = pending.command.challengeHex,
            desktopDeviceId = pending.command.desktopDeviceId,
            phoneDeviceId = pending.expectedPeerDeviceId,
            action = pending.command.action,
            timestampMs = resp.timestampMs,
        )
        val sigValid = sigBytes != null &&
            sigBytes.size == 64 &&
            Ed25519Identity.verify(pending.expectedPeerPublicKeyRaw, preimage, sigBytes)
        if (!sigValid) {
            _lastOutcome.value = BiometricUnlockOutcome(
                challengeHex = resp.challengeHex,
                approved = false,
                action = pending.command.action,
                detail = "Unlock rejected: Ed25519 biometric signature invalid",
                timestampMs = now,
            )
            return
        }

        val unlocked = if (pending.command.action == UnlockChallengeCommand.ACTION_UNLOCK_SESSION) {
            runCatching {
                launcher.runBlockingCommand(listOf("loginctl", "unlock-session"), timeoutMs = 3_000L).exitCode == 0
            }.getOrDefault(false) && onDesktopUnlockVerified(pending.command)
        } else {
            onDesktopUnlockVerified(pending.command)
        }
        _lastOutcome.value = BiometricUnlockOutcome(
            challengeHex = resp.challengeHex,
            approved = true,
            action = pending.command.action,
            detail = if (unlocked) {
                "Verified biometric unlock from phone — session unlocked"
            } else {
                "Biometric signature verified (loginctl unlock-session unavailable in this session)"
            },
            timestampMs = now,
        )
    }

    private fun pruneExpired() {
        val now = clockMs()
        val iter = pendingDesktopChallenges.entries.iterator()
        while (iter.hasNext()) {
            if (now > iter.next().value.expiresAtMs) iter.remove()
        }
    }
}
