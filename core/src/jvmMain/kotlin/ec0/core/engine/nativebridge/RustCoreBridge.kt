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
            } catch (_: UnsatisfiedLinkError) {
                isNativeAvailable = false
            }
        }
    }

    private fun trySystemLoadLibrary(): Boolean = try {
        System.loadLibrary(LIB_NAME)
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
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

    // ---- Safe Kotlin typed wrappers ----

    /** Returns Pair(ek[1184], dk[2400]) or null if native engine unavailable. */
    fun mlKem768Keygen(): Pair<ByteArray, ByteArray>? {
        if (!isNativeAvailable) return null
        val combined = nativeMlKem768Keygen() ?: return null
        if (combined.size != 1184 + 2400) return null
        val ek = combined.copyOfRange(0, 1184)
        val dk = combined.copyOfRange(1184, 1184 + 2400)
        combined.fill(0)
        return ek to dk
    }

    /** Returns Pair(ct[1088], ss[32]) or null on malformed key / native unavailable. */
    fun mlKem768Encaps(ek1184: ByteArray): Pair<ByteArray, ByteArray>? {
        if (!isNativeAvailable) return null
        val combined = nativeMlKem768Encaps(ek1184) ?: return null
        if (combined.size != 1088 + 32) return null
        val ct = combined.copyOfRange(0, 1088)
        val ss = combined.copyOfRange(1088, 1088 + 32)
        combined.fill(0)
        return ct to ss
    }

    /** Returns 32-byte shared secret or null on error / native unavailable. */
    fun mlKem768Decaps(dk2400: ByteArray, ct1088: ByteArray): ByteArray? {
        if (!isNativeAvailable) return null
        val ss = nativeMlKem768Decaps(dk2400, ct1088) ?: return null
        return if (ss.size == 32) ss else null
    }

    fun aeadEncryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable) return null
        return nativeAeadEncryptRaw(key32, nonce12, aad, plaintext)
    }

    fun aeadDecryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable) return null
        return nativeAeadDecryptRaw(key32, nonce12, aad, ciphertextWithTag)
    }

    fun sha256(data: ByteArray): ByteArray? {
        if (!isNativeAvailable) return null
        return nativeSha256(data)
    }

    fun extractOtp(title: String, body: String): String? {
        if (!isNativeAvailable) return null
        return nativeExtractOtp(title, body)
    }

    fun vfsIsInsideRoot(canonicalRoot: String, canonicalCandidate: String): Boolean? {
        if (!isNativeAvailable) return null
        return nativeVfsIsInsideRoot(canonicalRoot, canonicalCandidate)
    }

    fun computeSafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
        sessionId32: ByteArray,
        postQuantum: Boolean,
    ): String? {
        if (!isNativeAvailable) return null
        return nativeComputeSafetyNumber(localPub32, peerPub32, sessionId32, postQuantum)
    }
}
