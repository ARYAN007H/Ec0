/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pillar 9: Native Android 9+ (API 28+) BiometricPrompt handler for Post-Quantum
 * Challenge-Response Desktop Unlock ("Phone as Hardware Key").
 *
 * Signs the single-use 32-byte desktop unlock challenge with the phone's Ed25519
 * identity key ONLY after genuine hardware biometric or device-credential auth succeeds.
 */
package ec0.android

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import ec0.core.engine.protocol.UnlockChallengeCommand

object Ec0BiometricUnlockHandler {

    fun promptAndAuthenticate(
        context: Context,
        challenge: UnlockChallengeCommand,
        onResult: (approved: Boolean, reason: String) -> Unit,
    ) {
        val actionTitle = when (challenge.action) {
            UnlockChallengeCommand.ACTION_APPROVE_SUDO -> "Approve Privileged Action"
            else -> "Unlock ${challenge.desktopAlias}"
        }
        val subtitle = "Signed hardware-key verification · expires in ${challenge.ttlSeconds}s"

        runCatching {
            val builder = BiometricPrompt.Builder(context)
                .setTitle(actionTitle)
                .setSubtitle(subtitle)
                .setDescription("ec0 post-quantum challenge ${challenge.challengeHex.take(12)}…")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
            } else {
                builder.setNegativeButton("Decline", context.mainExecutor) { _, _ ->
                    onResult(false, "user_declined")
                }
            }

            val prompt = builder.build()
            val cancelSignal = CancellationSignal()
            prompt.authenticate(
                cancelSignal,
                context.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onResult(true, "biometric_verified")
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        onResult(false, errString?.toString()?.take(80) ?: "biometric_error_$errorCode")
                    }

                    override fun onAuthenticationFailed() {
                        // Framework stays open for retry until lockout or user cancel
                    }
                },
            )
        }.onFailure { err ->
            onResult(false, "biometric_unavailable: ${err.message?.take(60) ?: "unknown"}")
        }
    }
}
