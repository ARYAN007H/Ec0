/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * ChaCha20-Poly1305 (RFC 8439) AEAD frame encryption/decryption and session
 * counter channel (docs/engine/design.md §3.5, Amendment 1).
 *
 * Packet layout on wire:
 *   [frameType: 1B][counter: 8B big-endian][ciphertext || poly1305_tag: N + 16B]
 *
 * Nonce (12 bytes):
 *   [0x00, 0x00, 0x00, frameType] (4B) || counter_uint64_be (8B)
 *
 * Additional Authenticated Data (AAD, 41 bytes):
 *   sessionId (32B) || frameType (1B) || counter_uint64_be (8B)
 *
 * Counter invariant:
 *   - counter == 0 is reserved exclusively for frameType == 0x01 (AUTH_CONFIRM).
 *   - counter >= 1 is reserved exclusively for frameType == 0x02 (ENVELOPE_JSON),
 *     frameType == 0x03 (BULK_CHUNK) and frameType == 0x04 (KEY_UPDATE).
 *
 * Re-key notice (FRAME_KEY_UPDATE payload, docs/engine/design.md §3.5):
 *   payload = 8-byte big-endian TARGET epoch (`sender.rekeyEpoch + 1` at seal
 *   time). Convention: seal the notice under the CURRENT (pre-rotation) key,
 *   then rotate locally; the peer adopts on receipt. The receiver derives the
 *   sender's state from which key opened the notice: current key -> the sender
 *   will rotate to the payload epoch next (rotate to match); derived
 *   next-epoch key -> the sender already rotated (adopt its keys, ignore the
 *   payload). A notice that opens under neither key means a skipped rotation
 *   — the re-key chain is sequential (`prk` chaining), so that is
 *   unrecoverable and must fail loudly.
 */
package ec0.core.engine.crypto

import ec0.core.engine.EngineConstants
import ec0.core.engine.HkdfSha256
import ec0.core.engine.SessionKeyMaterial
import ec0.core.engine.nativebridge.RustCoreBridge
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.io.Closeable
import java.security.GeneralSecurityException
import java.security.NoSuchAlgorithmException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

class AeadSecurityException(message: String, cause: Throwable? = null) :
    GeneralSecurityException(message, cause)

data class DecryptedAeadFrame(
    val frameType: Byte,
    val counter: Long,
    val plaintext: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecryptedAeadFrame) return false
        return frameType == other.frameType &&
            counter == other.counter &&
            plaintext.contentEquals(other.plaintext)
    }

    override fun hashCode(): Int = plaintext.contentHashCode()
}

object AeadFrameCodec {

    private const val JCA_ALGORITHM = "ChaCha20-Poly1305"
    private const val KEY_ALGORITHM = "ChaCha20"

    /**
     * Raw RFC 8439 §2.8 AEAD encryption (`ciphertext || 16B tag`).
     * Accelerates via compiled Rust `libec0_core.so` when loaded; falls back to JCA
     * and BouncyCastle lightweight ChaCha20-Poly1305 (Android API 28 safe).
     */
    fun encryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray {
        require(key32.size == EngineConstants.SESSION_KEY_BYTES) {
            "ChaCha20-Poly1305 key must be 32 bytes (got ${key32.size})"
        }
        require(nonce12.size == EngineConstants.AEAD_NONCE_BYTES) {
            "ChaCha20-Poly1305 nonce must be 12 bytes (got ${nonce12.size})"
        }
        if (RustCoreBridge.isNativeAvailable) {
            return RustCoreBridge.aeadEncryptRaw(key32, nonce12, aad, plaintext)
                ?: throw AeadSecurityException("Native Rust ChaCha20-Poly1305 encryption failed")
        }
        return encryptRawJvm(key32, nonce12, aad, plaintext)
    }

    internal fun encryptRawJvm(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray = try {
        val cipher = Cipher.getInstance(JCA_ALGORITHM)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key32, KEY_ALGORITHM),
            IvParameterSpec(nonce12),
        )
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        cipher.doFinal(plaintext)
    } catch (_: NoSuchAlgorithmException) {
        encryptRawBouncyCastle(key32, nonce12, aad, plaintext)
    } catch (e: GeneralSecurityException) {
        throw AeadSecurityException("ChaCha20-Poly1305 encryption failed", e)
    }

    internal fun encryptRawBouncyCastle(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray = try {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, ParametersWithIV(KeyParameter(key32), nonce12))
        if (aad.isNotEmpty()) {
            cipher.processAADBytes(aad, 0, aad.size)
        }
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        var offset = 0
        if (plaintext.isNotEmpty()) {
            offset += cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        }
        offset += cipher.doFinal(out, offset)
        if (offset == out.size) out else out.copyOf(offset)
    } catch (e: Exception) {
        throw AeadSecurityException("BouncyCastle ChaCha20-Poly1305 encryption failed", e)
    }

    /**
     * Raw RFC 8439 §2.8 AEAD decryption. Throws [AeadSecurityException] on tag mismatch.
     * Accelerates via compiled Rust `libec0_core.so` when loaded; falls back to JCA
     * and BouncyCastle lightweight ChaCha20-Poly1305 (Android API 28 safe).
     */
    fun decryptRaw(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray {
        require(key32.size == EngineConstants.SESSION_KEY_BYTES) {
            "ChaCha20-Poly1305 key must be 32 bytes (got ${key32.size})"
        }
        require(nonce12.size == EngineConstants.AEAD_NONCE_BYTES) {
            "ChaCha20-Poly1305 nonce must be 12 bytes (got ${nonce12.size})"
        }
        if (ciphertextWithTag.size < EngineConstants.AEAD_TAG_BYTES) {
            throw AeadSecurityException(
                "Ciphertext shorter than Poly1305 tag (${ciphertextWithTag.size} bytes)",
            )
        }
        if (RustCoreBridge.isNativeAvailable) {
            return RustCoreBridge.aeadDecryptRaw(key32, nonce12, aad, ciphertextWithTag)
                ?: throw AeadSecurityException("ChaCha20-Poly1305 authentication tag verification failed")
        }
        return decryptRawJvm(key32, nonce12, aad, ciphertextWithTag)
    }

    internal fun decryptRawJvm(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray = try {
        val cipher = Cipher.getInstance(JCA_ALGORITHM)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key32, KEY_ALGORITHM),
            IvParameterSpec(nonce12),
        )
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        cipher.doFinal(ciphertextWithTag)
    } catch (_: NoSuchAlgorithmException) {
        decryptRawBouncyCastle(key32, nonce12, aad, ciphertextWithTag)
    } catch (e: GeneralSecurityException) {
        throw AeadSecurityException("ChaCha20-Poly1305 authentication tag verification failed", e)
    }

    internal fun decryptRawBouncyCastle(
        key32: ByteArray,
        nonce12: ByteArray,
        aad: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray = try {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, ParametersWithIV(KeyParameter(key32), nonce12))
        if (aad.isNotEmpty()) {
            cipher.processAADBytes(aad, 0, aad.size)
        }
        val out = ByteArray(cipher.getOutputSize(ciphertextWithTag.size))
        var offset = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.size, out, 0)
        offset += cipher.doFinal(out, offset)
        if (offset == out.size) out else out.copyOf(offset)
    } catch (e: InvalidCipherTextException) {
        throw AeadSecurityException("ChaCha20-Poly1305 authentication tag verification failed", e)
    } catch (e: Exception) {
        throw AeadSecurityException("BouncyCastle ChaCha20-Poly1305 decryption failed", e)
    }

    /**
     * Seals an `ec0-engine` session frame (`[frameType: 1B][counter: 8B][ciphertext || tag]`).
     * Uses fused single-allocation Rust `aead_seal_frame` when native JNI is loaded.
     */
    fun sealFrame(
        key32: ByteArray,
        sessionId32: ByteArray,
        frameType: Byte,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray {
        require(key32.size == EngineConstants.SESSION_KEY_BYTES) {
            "ChaCha20-Poly1305 key must be 32 bytes (got ${key32.size})"
        }
        require(sessionId32.size == EngineConstants.SESSION_ID_BYTES) {
            "sessionId must be 32 bytes"
        }
        validateFrameTypeAndCounter(frameType, counter)

        if (RustCoreBridge.isNativeAvailable) {
            return RustCoreBridge.aeadSealFrame(key32, sessionId32, frameType, counter, plaintext)
                ?: throw AeadSecurityException("Native Rust fused AEAD sealFrame failed")
        }
        return sealFrameJvm(key32, sessionId32, frameType, counter, plaintext)
    }

    internal fun sealFrameJvm(
        key32: ByteArray,
        sessionId32: ByteArray,
        frameType: Byte,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray {
        val nonce12 = buildSessionNonce(frameType, counter)
        val aad41 = buildSessionAad(sessionId32, frameType, counter)
        val ctAndTag = encryptRawJvm(key32, nonce12, aad41, plaintext)

        val packet = ByteArray(EngineConstants.AEAD_HEADER_BYTES + ctAndTag.size)
        packet[0] = frameType
        writeLongBE(packet, 1, counter)
        ctAndTag.copyInto(packet, destinationOffset = EngineConstants.AEAD_HEADER_BYTES)
        return packet
    }

    /**
     * Opens and authenticates an `ec0-engine` session frame, strictly enforcing
     * that the wire counter equals [expectedCounter] and satisfies the counter=0
     * vs counter>=1 frame-type separation rule.
     * Uses fused single-allocation Rust `aead_open_frame` when native JNI is loaded.
     */
    fun openFrame(
        key32: ByteArray,
        sessionId32: ByteArray,
        expectedCounter: Long,
        packet: ByteArray,
    ): DecryptedAeadFrame {
        require(key32.size == EngineConstants.SESSION_KEY_BYTES) {
            "ChaCha20-Poly1305 key must be 32 bytes (got ${key32.size})"
        }
        require(sessionId32.size == EngineConstants.SESSION_ID_BYTES) {
            "sessionId must be 32 bytes"
        }
        if (packet.size < EngineConstants.AEAD_HEADER_BYTES + EngineConstants.AEAD_TAG_BYTES) {
            throw AeadSecurityException("Truncated AEAD frame packet (${packet.size} bytes)")
        }
        val frameType = packet[0]
        val wireCounter = readLongBE(packet, 1)
        if (wireCounter != expectedCounter) {
            throw AeadSecurityException(
                "AEAD counter mismatch: expected $expectedCounter, got $wireCounter",
            )
        }
        validateFrameTypeAndCounter(frameType, wireCounter)

        if (RustCoreBridge.isNativeAvailable) {
            val opened = RustCoreBridge.aeadOpenFrame(key32, sessionId32, expectedCounter, packet)
                ?: throw AeadSecurityException("Native Rust fused AEAD authentication failed")
            return DecryptedAeadFrame(opened.first, wireCounter, opened.second)
        }
        return openFrameJvm(key32, sessionId32, expectedCounter, packet)
    }

    internal fun openFrameJvm(
        key32: ByteArray,
        sessionId32: ByteArray,
        expectedCounter: Long,
        packet: ByteArray,
    ): DecryptedAeadFrame {
        val frameType = packet[0]
        val wireCounter = readLongBE(packet, 1)
        val nonce12 = buildSessionNonce(frameType, wireCounter)
        val aad41 = buildSessionAad(sessionId32, frameType, wireCounter)
        val ctAndTag = packet.copyOfRange(EngineConstants.AEAD_HEADER_BYTES, packet.size)
        val plaintext = decryptRawJvm(key32, nonce12, aad41, ctAndTag)
        return DecryptedAeadFrame(frameType, wireCounter, plaintext)
    }

    internal fun buildSessionNonce(frameType: Byte, counter: Long): ByteArray {
        val nonce = ByteArray(EngineConstants.AEAD_NONCE_BYTES)
        nonce[0] = 0
        nonce[1] = 0
        nonce[2] = 0
        nonce[3] = frameType
        writeLongBE(nonce, 4, counter)
        return nonce
    }

    internal fun buildSessionAad(sessionId32: ByteArray, frameType: Byte, counter: Long): ByteArray {
        val aad = ByteArray(EngineConstants.AEAD_AAD_BYTES)
        sessionId32.copyInto(aad, destinationOffset = 0)
        aad[32] = frameType
        writeLongBE(aad, 33, counter)
        return aad
    }

    private fun validateFrameTypeAndCounter(frameType: Byte, counter: Long) {
        if (counter < 0L) {
            throw AeadSecurityException("Negative AEAD counter prohibited: $counter")
        }
        when (frameType) {
            EngineConstants.FRAME_AUTH_CONFIRM -> {
                if (counter != 0L) {
                    throw AeadSecurityException(
                        "FRAME_AUTH_CONFIRM (0x01) is only permitted at counter=0 (got counter=$counter)",
                    )
                }
            }
            EngineConstants.FRAME_ENVELOPE_JSON,
            EngineConstants.FRAME_BULK_CHUNK,
            EngineConstants.FRAME_KEY_UPDATE,
            -> {
                if (counter == 0L) {
                    throw AeadSecurityException(
                        "Application frameType 0x0${frameType.toInt()} prohibited at counter=0",
                    )
                }
            }
            else -> throw AeadSecurityException("Unknown AEAD frameType: 0x${(frameType.toInt() and 0xff).toString(16)}")
        }
    }

    private fun writeLongBE(buf: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            buf[offset + i] = (value ushr (56 - i * 8)).toByte()
        }
    }

    private fun readLongBE(buf: ByteArray, offset: Int): Long {
        var result = 0L
        for (i in 0 until 8) {
            result = (result shl 8) or (buf[offset + i].toLong() and 0xffL)
        }
        return result
    }
}

/**
 * Stateful bidirectional AEAD channel bound to a derived [SessionKeyMaterial].
 * Automatically tracks `sendCounter` and `recvCounter` (`0` for auth confirmation,
 * `1, 2, 3...` for application frames) and supports forward-secret session key
 * rotation (`FRAME_KEY_UPDATE = 0x04`).
 */
class AeadSessionChannel(
    keys: SessionKeyMaterial,
    val isInitiator: Boolean,
    /**
     * Require the counter-0 AUTH_CONFIRM exchange before any application
     * frame. Handshake-built channels (default `true`) keep the fail-loud
     * guard; channels initialized directly from pre-derived
     * [SessionKeyMaterial] (loopback IPC, tests) have no handshake transcript
     * to confirm and opt out explicitly instead of silently skipping it.
     */
    private val requireAuthConfirm: Boolean = true,
) : Closeable {
    private var currentKeys: SessionKeyMaterial = keys
    private var sendKey: ByteArray = if (isInitiator) keys.kInitToResp else keys.kRespToInit
    private var recvKey: ByteArray = if (isInitiator) keys.kRespToInit else keys.kInitToResp
    private val sessionId: ByteArray = keys.sessionId
    private val nativeSessionHandle = AtomicLong(
        if (RustCoreBridge.isNativeAvailable) {
            RustCoreBridge.aeadSessionCreate(sendKey, recvKey, sessionId)
        } else {
            0L
        },
    )

    private val sendLock = ReentrantLock()
    private val recvLock = ReentrantLock()

    override fun close() {
        val handle = nativeSessionHandle.getAndSet(0L)
        if (handle > 0L) {
            RustCoreBridge.aeadSessionDestroy(handle)
        }
    }

    @Suppress("ProtectedInFinal", "DEPRECATION")
    protected fun finalize() {
        close()
    }

    var rekeyEpoch: Int = 0
        private set

    var nextSendCounter: Long = 0L
        private set

    var nextRecvCounter: Long = 0L
        private set

    /**
     * Rotates the symmetric directional keys forward using [HkdfSha256.deriveRekeyedSessionKeys]
     * without resetting the monotonic counters or `sessionId`. The re-key
     * chain derives from [SessionKeyMaterial.prk], so rotation is strictly
     * sequential: both peers must apply every epoch or the chain diverges
     * irrecoverably (detected by [openRekeyNotice], repaired only by a
     * re-handshake).
     */
    fun rotateKeys(): Int = sendLock.withLock {
        recvLock.withLock {
            rotateKeysInternal()
        }
    }

    /**
     * Seals the re-key notification under the CURRENT (pre-rotation) send key
     * with payload = 8-byte big-endian target epoch (`rekeyEpoch + 1`).
     *
     * Convention: call BEFORE [rotateKeys] (notify-then-rotate) so the peer
     * opens the notice under its current receive key and rotates to match.
     * Calling after [rotateKeys] still works — the peer recovers by opening
     * the notice under the derived next-epoch key — but prefer the ordered
     * form. The peer side is [openRekeyNotice].
     */
    fun sealRekeyNotice(): ByteArray = sendLock.withLock {
        sealApplicationFrame(
            EngineConstants.FRAME_KEY_UPDATE,
            encodeRekeyNotice(rekeyEpoch + 1),
        )
    }

    /**
     * Opens a re-key notification and brings this channel's keys in line with
     * the sender's. Which key opens the frame tells the receiver what the
     * sender did:
     *  - opens under the CURRENT receive key (sender sealed pre-rotation):
     *    payload epoch is the sender's next epoch — rotate to it (or accept
     *    an idempotent "no rotation" notice for the current epoch);
     *  - opens under the DERIVED next-epoch key (sender rotated before
     *    sealing): adopt those keys, payload is the sender's follow-up target
     *    and is not acted on here.
     *
     * Returns the acted-on payload epoch. Throws [AeadSecurityException] if
     * the notice opens under neither key (skipped rotation / epoch gap) or
     * the payload is inconsistent with the opening key.
     */
    fun openRekeyNotice(packet: ByteArray): Int = sendLock.withLock {
        recvLock.withLock {
            if (nextRecvCounter < 1L) {
                if (requireAuthConfirm) {
                    throw AeadSecurityException("Cannot receive rekey notice before AUTH_CONFIRM (counter=0)")
                }
                nextRecvCounter = 1L
            }
            val counter = nextRecvCounter
            val direct = try {
                AeadFrameCodec.openFrame(recvKey, sessionId, counter, packet)
            } catch (_: AeadSecurityException) {
                null
            }
            val frame: DecryptedAeadFrame
            var actedEpoch: Int
            if (direct != null) {
                frame = direct
                val epoch = decodeRekeyNotice(frame.plaintext)
                when (epoch) {
                    rekeyEpoch + 1 -> rotateKeysInternal()
                    rekeyEpoch -> Unit // idempotent notice: keys already current
                    else -> throw AeadSecurityException(
                        "Rekey notice epoch $epoch inconsistent with channel epoch $rekeyEpoch",
                    )
                }
                actedEpoch = epoch
            } else {
                // Recovery: the sender rotated before sealing — try the derived
                // next-epoch key and adopt it on match.
                val adoptEpoch = rekeyEpoch + 1
                val candidate = HkdfSha256.deriveRekeyedSessionKeys(currentKeys, adoptEpoch)
                val candidateRecv = if (isInitiator) candidate.kRespToInit else candidate.kInitToResp
                frame = AeadFrameCodec.openFrame(candidateRecv, sessionId, counter, packet)
                adoptKeys(candidate, adoptEpoch)
                val epoch = decodeRekeyNotice(frame.plaintext)
                // The opening key proves the sender sits on `adoptEpoch`; the
                // payload may only name that epoch (idempotent) or its next.
                if (epoch < adoptEpoch || epoch > adoptEpoch + 1) {
                    throw AeadSecurityException(
                        "Rekey notice epoch $epoch inconsistent with adopted epoch $adoptEpoch",
                    )
                }
                actedEpoch = epoch
            }
            if (frame.frameType != EngineConstants.FRAME_KEY_UPDATE) {
                throw AeadSecurityException(
                    "openRekeyNotice: expected FRAME_KEY_UPDATE, got 0x${(frame.frameType.toInt() and 0xff).toString(16)}",
                )
            }
            nextRecvCounter = counter + 1
            actedEpoch
        }
    }

    /** Derives `rekeyEpoch + 1` from the current chain and swaps it in. */
    private fun rotateKeysInternal(): Int {
        val nextEpoch = rekeyEpoch + 1
        val rotated = HkdfSha256.deriveRekeyedSessionKeys(currentKeys, nextEpoch)
        adoptKeys(rotated, nextEpoch)
        return nextEpoch
    }

    private fun adoptKeys(keys: SessionKeyMaterial, epoch: Int) {
        currentKeys = keys
        sendKey = if (isInitiator) keys.kInitToResp else keys.kRespToInit
        recvKey = if (isInitiator) keys.kRespToInit else keys.kInitToResp
        rekeyEpoch = epoch
        val handle = nativeSessionHandle.get()
        if (handle > 0L) {
            if (!RustCoreBridge.aeadSessionUpdateKeys(handle, sendKey, recvKey)) {
                close()
            }
        }
    }

    internal fun encodeRekeyNotice(epoch: Int): ByteArray {
        require(epoch >= 1) { "Rekey notice epoch must be >= 1, got $epoch" }
        val epoch64 = epoch.toLong()
        return ByteArray(8) { i ->
            (epoch64 ushr (8 * (7 - i))).toByte()
        }
    }

    internal fun decodeRekeyNotice(payload: ByteArray): Int {
        if (payload.size != 8) {
            throw AeadSecurityException("Rekey notice payload must be 8 bytes, got ${payload.size}")
        }
        var epoch64 = 0L
        for (b in payload) epoch64 = (epoch64 shl 8) or (b.toLong() and 0xffL)
        if (epoch64 < 1L || epoch64 > Int.MAX_VALUE.toLong()) {
            throw AeadSecurityException("Rekey notice epoch out of range [1, ${Int.MAX_VALUE}], got $epoch64")
        }
        return epoch64.toInt()
    }

    private fun sealWithCachedOrFallback(frameType: Byte, counter: Long, plaintext: ByteArray): ByteArray {
        val handle = nativeSessionHandle.get()
        if (handle > 0L) {
            return RustCoreBridge.aeadSessionSealFrame(handle, frameType, counter, plaintext)
                ?: throw AeadSecurityException("Native cached AEAD session sealFrame failed")
        }
        return AeadFrameCodec.sealFrame(
            key32 = sendKey,
            sessionId32 = sessionId,
            frameType = frameType,
            counter = counter,
            plaintext = plaintext,
        )
    }

    private fun openWithCachedOrFallback(expectedCounter: Long, packet: ByteArray): DecryptedAeadFrame {
        val handle = nativeSessionHandle.get()
        if (handle > 0L) {
            val opened = RustCoreBridge.aeadSessionOpenFrame(handle, expectedCounter, packet)
                ?: throw AeadSecurityException("Native cached AEAD session openFrame failed")
            return DecryptedAeadFrame(opened.first, expectedCounter, opened.second)
        }
        return AeadFrameCodec.openFrame(
            key32 = recvKey,
            sessionId32 = sessionId,
            expectedCounter = expectedCounter,
            packet = packet,
        )
    }

    fun sealAuthConfirm(plaintext: ByteArray): ByteArray = sendLock.withLock {
        if (nextSendCounter != 0L) {
            throw AeadSecurityException("sealAuthConfirm must be the first frame (counter=0)")
        }
        val packet = sealWithCachedOrFallback(
            frameType = EngineConstants.FRAME_AUTH_CONFIRM,
            counter = 0L,
            plaintext = plaintext,
        )
        nextSendCounter = 1L
        packet
    }

    fun openAuthConfirm(packet: ByteArray): ByteArray = recvLock.withLock {
        if (nextRecvCounter != 0L) {
            throw AeadSecurityException("openAuthConfirm must be the first received frame (counter=0)")
        }
        val frame = openWithCachedOrFallback(
            expectedCounter = 0L,
            packet = packet,
        )
        nextRecvCounter = 1L
        frame.plaintext
    }

    fun sealApplicationFrame(frameType: Byte, plaintext: ByteArray): ByteArray = sendLock.withLock {
        if (nextSendCounter < 1L) {
            if (requireAuthConfirm) {
                throw AeadSecurityException("Cannot send application frame before AUTH_CONFIRM (counter=0)")
            }
            // No-transcript channel: counter 0 is reserved for AUTH_CONFIRM,
            // so application frames begin at 1 (see validateFrameTypeAndCounter).
            nextSendCounter = 1L
        }
        val counter = nextSendCounter
        val packet = sealWithCachedOrFallback(
            frameType = frameType,
            counter = counter,
            plaintext = plaintext,
        )
        nextSendCounter = counter + 1L
        packet
    }

    fun openApplicationFrame(packet: ByteArray): DecryptedAeadFrame = recvLock.withLock {
        if (nextRecvCounter < 1L) {
            if (requireAuthConfirm) {
                throw AeadSecurityException("Cannot receive application frame before AUTH_CONFIRM (counter=0)")
            }
            nextRecvCounter = 1L
        }
        val counter = nextRecvCounter
        val frame = openWithCachedOrFallback(
            expectedCounter = counter,
            packet = packet,
        )
        nextRecvCounter = counter + 1L
        frame
    }
}
