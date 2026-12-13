/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Production JNI bridge connecting Kotlin/Compose (Linux Desktop + Android)
 * to the compiled native Rust core (`libec0_core.so` from `rust-core/crates/ec0-ffi`).
 *
 * Loading strategy:
 *  1. `System.loadLibrary("ec0_core")` — resolves immediately on Android from
 *     `jniLibs/arm64-v8a/libec0_core.so` and on Linux when `-Djava.library.path`
 *     or LD_LIBRARY_PATH includes the native directory.
 *  2. Classpath resource extraction (`/native/linux-x86_64/libec0_core.so`) —
 *     extracts into a private temp file and calls `System.load(...)`, so
 *     jpackage `.deb` / `.rpm` / `.AppImage` and unit tests work zero-config.
 *  3. Graceful fallback: if no native binary matches the host ABI, `isNativeAvailable`
 *     is `false` and callers transparently fall back to the pure-Kotlin/JVM engine.
 */
package ec0.core.engine.nativebridge

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object RustCoreBridge {

    private const val LIB_NAME = "ec0_core"

    /** True once `libec0_core.so` is loaded and verified via `nativeEngineInfo()`. */
    @Volatile
    var isNativeAvailable: Boolean = false
        private set

    /** Human-readable active engine descriptor (e.g. for Settings & Diagnostics). */
    @Volatile
    var engineBackendLabel: String = "JVM / BouncyCastle Fallback"
        private set

    init {
        loadNativeLibrary()
    }

    private fun loadNativeLibrary() {
        val loaded = trySystemLoadLibrary() || tryClasspathExtraction()
        if (loaded) {
            try {
                val info = nativeEngineInfo()
                if (!info.isNullOrBlank()) {
                    engineBackendLabel = info
                    isNativeAvailable = true
                }
            } catch (_: Throwable) {
                isNativeAvailable = false
            }
        }
    }

    private fun trySystemLoadLibrary(): Boolean = try {
        System.loadLibrary(LIB_NAME)
        true
    } catch (_: Throwable) {
        false
    }

    private fun tryClasspathExtraction(): Boolean {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val osArch = System.getProperty("os.arch").orEmpty().lowercase()
        val resourcePath = when {
            osName.contains("linux") && (osArch == "amd64" || osArch == "x86_64") ->
                "/native/linux-x86_64/libec0_core.so"
            osName.contains("linux") && (osArch == "aarch64" || osArch == "arm64") ->
                "/native/linux-aarch64/libec0_core.so"
            else -> return false
        }
        val stream = RustCoreBridge::class.java.getResourceAsStream(resourcePath) ?: return false
        return try {
            val tmpDir = Files.createTempDirectory("ec0-native-").toFile()
            tmpDir.deleteOnExit()
            val libFile = File(tmpDir, "libec0_core.so")
            libFile.deleteOnExit()
            stream.use { input ->
                Files.copy(input, libFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            libFile.setReadable(true, true)
            libFile.setExecutable(true, true)
            System.load(libFile.absolutePath)
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ---- Native JNI declarations (must match rust-core/crates/ec0-ffi/src/lib.rs) ----

    @JvmStatic
    private external fun nativeEngineInfo(): String?

    @JvmStatic
    private external fun nativeMlKem768Keygen(): ByteArray?

    @JvmStatic
    private external fun nativeMlKem768Encaps(ek1184: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeMlKem768Decaps(dk2400: ByteArray, ct1088: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeAeadEncryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeAeadDecryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeSha256(data: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeExtractOtp(title: String, body: String): String?

    @JvmStatic
    private external fun nativeVfsIsInsideRoot(canonicalRoot: String, canonicalCandidate: String): Boolean

    @JvmStatic
    private external fun nativeComputeSafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
        sessionId32: ByteArray,
        postQuantum: Boolean,
    ): String?

    @JvmStatic
    private external fun nativeEd25519Keygen(): ByteArray?

    @JvmStatic
    private external fun nativeEd25519PublicFromSeed(seed32: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeEd25519Sign(seed32: ByteArray, message: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeEd25519Verify(pub32: ByteArray, message: ByteArray, sig64: ByteArray): Boolean

    @JvmStatic
    private external fun nativeX25519Keygen(): ByteArray?

    @JvmStatic
    private external fun nativeX25519DiffieHellman(scalar32: ByteArray, peerPub32: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeIsAnnexBKeyOrConfig(data: ByteArray): Boolean

    @JvmStatic
    private external fun nativeFindJpegFrameBounds(data: ByteArray): Long

    @JvmStatic
    private external fun nativeUniversalControlOppositeEdge(edgeOrdinal: Int): Int

    // ---- Safe Kotlin typed wrappers ----

    /** Returns Pair(ek[1184], dk[2400]) or null if native engine unavailable. */
    fun mlKem768Keygen(): Pair<ByteArray, ByteArray>? {
        if (!isNativeAvailable) return null
        val combined = runCatching { nativeMlKem768Keygen() }.getOrNull() ?: return null
        if (combined.size != 1184 + 2400) return null
        val ek = combined.copyOfRange(0, 1184)
        val dk = combined.copyOfRange(1184, 1184 + 2400)
        combined.fill(0)
        return ek to dk
    }

    /** Returns Pair(ct[1088], ss[32]) or null on malformed key / native unavailable. */
    fun mlKem768Encaps(ek1184: ByteArray): Pair<ByteArray, ByteArray>? {
        if (!isNativeAvailable) return null
        val combined = runCatching { nativeMlKem768Encaps(ek1184) }.getOrNull() ?: return null
        if (combined.size != 1088 + 32) return null
        val ct = combined.copyOfRange(0, 1088)
        val ss = combined.copyOfRange(1088, 1088 + 32)
        combined.fill(0)
        return ct to ss
    }

    /** Returns 32-byte shared secret or null on error / native unavailable. */
    fun mlKem768Decaps(dk2400: ByteArray, ct1088: ByteArray): ByteArray? {
        if (!isNativeAvailable) return null
        val ss = runCatching { nativeMlKem768Decaps(dk2400, ct1088) }.getOrNull() ?: return null
        return if (ss.size == 32) ss else null
    }

    fun aeadEncryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable) return null
        return runCatching { nativeAeadEncryptRaw(key32, nonce12, aad, plaintext) }.getOrNull()
    }

    fun aeadDecryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable) return null
        return runCatching { nativeAeadDecryptRaw(key32, nonce12, aad, ciphertextWithTag) }.getOrNull()
    }

    fun sha256(data: ByteArray): ByteArray? {
        if (!isNativeAvailable) return null
        return runCatching { nativeSha256(data) }.getOrNull()
    }

    fun extractOtp(title: String, body: String): String? {
        if (!isNativeAvailable) return null
        return runCatching { nativeExtractOtp(title, body) }.getOrNull()
    }

    fun vfsIsInsideRoot(canonicalRoot: String, canonicalCandidate: String): Boolean? {
        if (!isNativeAvailable) return null
        return runCatching { nativeVfsIsInsideRoot(canonicalRoot, canonicalCandidate) }.getOrNull()
    }

    fun computeSafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
        sessionId32: ByteArray,
        postQuantum: Boolean,
    ): String? {
        if (!isNativeAvailable) return null
        return runCatching {
            nativeComputeSafetyNumber(localPub32, peerPub32, sessionId32, postQuantum)
        }.getOrNull()
    }

    /** Returns Pair(seed32, pub32) via Rust `ed25519-dalek`, or null if unavailable. */
    fun ed25519Keygen(): Pair<ByteArray, ByteArray>? {
        if (!isNativeAvailable) return null
        val combined = runCatching { nativeEd25519Keygen() }.getOrNull() ?: return null
        if (combined.size != 64) {
            combined.fill(0)
            return null
        }
        val seed = combined.copyOfRange(0, 32)
        val pub = combined.copyOfRange(32, 64)
        combined.fill(0)
        return seed to pub
    }

    fun ed25519PublicFromSeed(seed32: ByteArray): ByteArray? {
        if (!isNativeAvailable || seed32.size != 32) return null
        val pub = runCatching { nativeEd25519PublicFromSeed(seed32) }.getOrNull() ?: return null
        return if (pub.size == 32) pub else null
    }

    fun ed25519Sign(seed32: ByteArray, message: ByteArray): ByteArray? {
        if (!isNativeAvailable || seed32.size != 32) return null
        val sig = runCatching { nativeEd25519Sign(seed32, message) }.getOrNull() ?: return null
        return if (sig.size == 64) sig else null
    }

    fun ed25519Verify(pub32: ByteArray, message: ByteArray, sig64: ByteArray): Boolean? {
        if (!isNativeAvailable || pub32.size != 32 || sig64.size != 64) return null
        return runCatching { nativeEd25519Verify(pub32, message, sig64) }.getOrNull()
    }

    /** Returns Pair(scalar32, pub32) via Rust `x25519-dalek`, or null if unavailable. */
    fun x25519Keygen(): Pair<ByteArray, ByteArray>? {
        if (!isNativeAvailable) return null
        val combined = runCatching { nativeX25519Keygen() }.getOrNull() ?: return null
        if (combined.size != 64) {
            combined.fill(0)
            return null
        }
        val scalar = combined.copyOfRange(0, 32)
        val pub = combined.copyOfRange(32, 64)
        combined.fill(0)
        return scalar to pub
    }

    /** Performs RFC 7748 X25519 DH via Rust `x25519-dalek`. Returns null if unavailable OR low-order/all-zero. */
    fun x25519DiffieHellman(scalar32: ByteArray, peerPub32: ByteArray): ByteArray? {
        if (!isNativeAvailable || scalar32.size != 32 || peerPub32.size != 32) return null
        val shared = runCatching { nativeX25519DiffieHellman(scalar32, peerPub32) }.getOrNull() ?: return null
        return if (shared.size == 32) shared else null
    }

    /** Zero-allocation Rust Annex-B H.264/HEVC keyframe/SPS/PPS detector, or null if native unavailable. */
    fun isAnnexBKeyOrConfig(data: ByteArray): Boolean? {
        if (!isNativeAvailable || data.size < 4) return null
        return runCatching { nativeIsAnnexBKeyOrConfig(data) }.getOrNull()
    }

    /** Fast Rust JPEG frame boundary scanner `(startInclusive, endExclusive)`, or null if unavailable/incomplete. */
    fun findJpegFrameBounds(data: ByteArray): Pair<Int, Int>? {
        if (!isNativeAvailable || data.size < 4) return null
        val packed = runCatching { nativeFindJpegFrameBounds(data) }.getOrNull() ?: return null
        if (packed < 0L) return null
        val start = (packed ushr 32).toInt()
        val end = (packed and 0xFFFF_FFFFL).toInt()
        return if (start in 0 until end && end <= data.size) start to end else null
    }

    /** Canonical Rust Universal Control opposite edge resolver, or null if native unavailable. */
    fun universalControlOppositeEdge(edgeOrdinal: Int): Int? {
        if (!isNativeAvailable) return null
        return runCatching { nativeUniversalControlOppositeEdge(edgeOrdinal) }.getOrNull()
    }
}
