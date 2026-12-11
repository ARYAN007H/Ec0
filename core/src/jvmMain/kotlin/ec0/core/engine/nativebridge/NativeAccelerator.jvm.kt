/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.core.engine.nativebridge

internal actual object NativeAccelerator {
    actual val isNativeAvailable: Boolean
        get() = RustCoreBridge.isNativeAvailable

    actual val engineBackendLabel: String
        get() = RustCoreBridge.engineBackendLabel

    actual fun sha256(data: ByteArray): ByteArray? = RustCoreBridge.sha256(data)

    actual fun extractOtp(title: String, body: String): String? =
        RustCoreBridge.extractOtp(title, body)

    actual fun vfsIsInsideRoot(canonicalRoot: String, canonicalCandidate: String): Boolean? =
        RustCoreBridge.vfsIsInsideRoot(canonicalRoot, canonicalCandidate)

    actual fun computeSafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
        sessionId32: ByteArray,
        postQuantum: Boolean,
    ): String? = RustCoreBridge.computeSafetyNumber(
        localPub32 = localPub32,
        peerPub32 = peerPub32,
        sessionId32 = sessionId32,
        postQuantum = postQuantum,
    )
}
