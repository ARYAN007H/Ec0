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

    @JvmStatic
    private external fun nativeAeadSealFrame(
        key32: ByteArray,
        sessionId32: ByteArray,
        frameType: Byte,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeAeadOpenFrame(
        key32: ByteArray,
        sessionId32: ByteArray,
        expectedCounter: Long,
        packet: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeAeadSessionCreate(
        sendKey32: ByteArray,
        recvKey32: ByteArray,
        sessionId32: ByteArray,
    ): Long

    @JvmStatic
    private external fun nativeAeadSessionUpdateKeys(
        handle: Long,
        sendKey32: ByteArray,
        recvKey32: ByteArray,
    ): Boolean

    @JvmStatic
    private external fun nativeAeadSessionSealFrame(
        handle: Long,
        frameType: Byte,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeAeadSessionOpenFrame(
        handle: Long,
        expectedCounter: Long,
        packet: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeAeadSessionDestroy(handle: Long)

    @JvmStatic
    private external fun nativeWsEncodeFrame(
        opcode: Int,
        fin: Boolean,
        mask4OrNull: ByteArray?,
        payload: ByteArray,
    ): ByteArray?

    @JvmStatic
    private external fun nativeWsXorMask(data: ByteArray, mask4: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeHkdfSha256Extract(salt: ByteArray, ikm: ByteArray): ByteArray?

    @JvmStatic
    private external fun nativeHkdfSha256Expand(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray?

    @JvmStatic
    private external fun nativeComputeIdentitySafetyNumber(
        localPub32: ByteArray,
        peerPub32: ByteArray,
    ): String?

    @JvmStatic
    private external fun nativeNormalizeHandoffUrl(raw: String): String?

    @JvmStatic
    private external fun nativeClassifyClipboard(text: String, mime: String): String?

    @JvmStatic
    private external fun nativeBuildResumeHandoffUrl(
        rawUrl: String,
        mediaPositionSec: Long,
        selectedText: String?,
    ): String?

    @JvmStatic
    private external fun nativeDetectDocumentBounds(
        width: Int,
        height: Int,
        grayPixels: ByteArray,
    ): IntArray?

    @JvmStatic
    private external fun nativeEnhanceDocumentContrast(
        width: Int,
        height: Int,
        grayPixels: ByteArray,
    ): ByteArray?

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

    /** Fused single-allocation Rust AEAD frame seal (`[type:1B][counter:8B][ct || tag16]`). */
    fun aeadSealFrame(
        key32: ByteArray,
        sessionId32: ByteArray,
        frameType: Byte,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable || counter < 0L) return null
        return runCatching {
            nativeAeadSealFrame(key32, sessionId32, frameType, counter, plaintext)
        }.getOrNull()
    }

    /** Fused single-allocation Rust AEAD frame open returning `Pair(frameType, plaintext)` or null. */
    fun aeadOpenFrame(
        key32: ByteArray,
        sessionId32: ByteArray,
        expectedCounter: Long,
        packet: ByteArray,
    ): Pair<Byte, ByteArray>? {
        if (!isNativeAvailable || expectedCounter < 0L) return null
        val raw = runCatching {
            nativeAeadOpenFrame(key32, sessionId32, expectedCounter, packet)
        }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        return raw[0] to raw.copyOfRange(1, raw.size)
    }

    /** Creates a cached-cipher native Rust AEAD session handle (>0), or 0L if unavailable. */
    fun aeadSessionCreate(
        sendKey32: ByteArray,
        recvKey32: ByteArray,
        sessionId32: ByteArray,
    ): Long {
        if (!isNativeAvailable) return 0L
        return runCatching { nativeAeadSessionCreate(sendKey32, recvKey32, sessionId32) }.getOrDefault(0L)
    }

    fun aeadSessionUpdateKeys(handle: Long, sendKey32: ByteArray, recvKey32: ByteArray): Boolean {
        if (!isNativeAvailable || handle <= 0L) return false
        return runCatching { nativeAeadSessionUpdateKeys(handle, sendKey32, recvKey32) }.getOrDefault(false)
    }

    fun aeadSessionSealFrame(
        handle: Long,
        frameType: Byte,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable || handle <= 0L || counter < 0L) return null
        return runCatching {
            nativeAeadSessionSealFrame(handle, frameType, counter, plaintext)
        }.getOrNull()
    }

    fun aeadSessionOpenFrame(
        handle: Long,
        expectedCounter: Long,
        packet: ByteArray,
    ): Pair<Byte, ByteArray>? {
        if (!isNativeAvailable || handle <= 0L || expectedCounter < 0L) return null
        val raw = runCatching {
            nativeAeadSessionOpenFrame(handle, expectedCounter, packet)
        }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        return raw[0] to raw.copyOfRange(1, raw.size)
    }

    fun aeadSessionDestroy(handle: Long) {
        if (!isNativeAvailable || handle <= 0L) return
        runCatching { nativeAeadSessionDestroy(handle) }
    }

    /** Single-allocation Rust RFC 6455 WebSocket frame encoder with 64-bit word-wide masking. */
    fun wsEncodeFrame(
        opcode: Int,
        fin: Boolean,
        mask4OrNull: ByteArray?,
        payload: ByteArray,
    ): ByteArray? {
        if (!isNativeAvailable) return null
        if (mask4OrNull != null && mask4OrNull.size != 4) return null
        return runCatching { nativeWsEncodeFrame(opcode, fin, mask4OrNull, payload) }.getOrNull()
    }

    /** 64-bit word-wide Rust WebSocket XOR mask/unmask transform. */
    fun wsXorMask(data: ByteArray, mask4: ByteArray): ByteArray? {
        if (!isNativeAvailable || mask4.size != 4) return null
        return runCatching { nativeWsXorMask(data, mask4) }.getOrNull()
    }

    fun hkdfSha256Extract(salt: ByteArray, ikm: ByteArray): ByteArray? {
        if (!isNativeAvailable) return null
        val prk = runCatching { nativeHkdfSha256Extract(salt, ikm) }.getOrNull() ?: return null
        return if (prk.size == 32) prk else null
    }

    fun hkdfSha256Expand(prk: ByteArray, info: ByteArray, outLen: Int): ByteArray? {
        if (!isNativeAvailable || prk.size < 32 || outLen !in 1..(255 * 32)) return null
        val okm = runCatching { nativeHkdfSha256Expand(prk, info, outLen) }.getOrNull() ?: return null
        return if (okm.size == outLen) okm else null
    }

    fun computeIdentitySafetyNumber(localPub32: ByteArray, peerPub32: ByteArray): String? {
        if (!isNativeAvailable || localPub32.size != 32 || peerPub32.size != 32) return null
        return runCatching { nativeComputeIdentitySafetyNumber(localPub32, peerPub32) }.getOrNull()
    }

    fun normalizeHandoffUrl(raw: String): String? {
        if (!isNativeAvailable) return null
        return runCatching { nativeNormalizeHandoffUrl(raw) }.getOrNull()
    }

    /** Smart Rust clipboard classifier returning `Pair(kind, sensitive)` or null if native unavailable. */
    fun classifyClipboard(text: String, mime: String = "text/plain"): Pair<String, Boolean>? {
        if (!isNativeAvailable) return null
        val encoded = runCatching { nativeClassifyClipboard(text, mime) }.getOrNull() ?: return null
        val sep = encoded.indexOf(':')
        if (sep <= 0 || sep >= encoded.lastIndex) return null
        val kind = encoded.substring(0, sep)
        val sensitive = encoded.substring(sep + 1).equals("true", ignoreCase = true)
        return kind to sensitive
    }

    /** Builds a resume URL with YouTube `&t=Ns` timestamp or W3C Text Fragment via Rust `ec0-protocol`. */
    fun buildResumeHandoffUrl(
        rawUrl: String,
        mediaPositionSec: Long = 0L,
        selectedText: String? = null,
    ): String? {
        if (!isNativeAvailable) return null
        return runCatching {
            nativeBuildResumeHandoffUrl(rawUrl, mediaPositionSec.coerceAtLeast(0L), selectedText)
        }.getOrNull()
    }

    /** Detects tight document crop bounds `[left, top, right, bottom]` on an 8-bit grayscale buffer. */
    fun detectDocumentBounds(width: Int, height: Int, grayPixels: ByteArray): IntArray? {
        if (!isNativeAvailable || width <= 0 || height <= 0 || grayPixels.size != width * height) return null
        val bounds = runCatching { nativeDetectDocumentBounds(width, height, grayPixels) }.getOrNull() ?: return null
        return if (bounds.size == 4) bounds else null
    }

    /** Enhances scanned document contrast and white-paper balance on an 8-bit grayscale buffer. */
    fun enhanceDocumentContrast(width: Int, height: Int, grayPixels: ByteArray): ByteArray? {
        if (!isNativeAvailable || width <= 0 || height <= 0 || grayPixels.size != width * height) return null
        val enhanced = runCatching { nativeEnhanceDocumentContrast(width, height, grayPixels) }.getOrNull() ?: return null
        return if (enhanced.size == grayPixels.size) enhanced else null
    }
}
