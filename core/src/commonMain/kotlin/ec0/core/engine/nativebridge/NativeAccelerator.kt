/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Platform acceleration hooks delegating hot cryptographic and protocol routines
 * to the native Rust JNI library (`libec0_core.so`) on JVM/Android, with transparent
 * pure-Kotlin fallback when the native binary is absent.
 */
package ec0.core.engine.nativebridge

internal expect object NativeAccelerator {
    val isNativeAvailable: Boolean
    val engineBackendLabel: String
    fun sha256(data: ByteArray): ByteArray?
    fun extractOtp(title: String, body: String): String?
    fun vfsIsInsideRoot(canonicalRoot: String, canonicalCandidate: String): Boolean?
    fun computeSafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
        sessionId32: ByteArray,
        postQuantum: Boolean,
    ): String?
    fun computeIdentitySafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
    ): String?
    fun hkdfSha256Extract(salt: ByteArray, ikm: ByteArray): ByteArray?
    fun hkdfSha256Expand(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray?
    fun normalizeHandoffUrl(raw: String): String?
}
