/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * NIST FIPS 203 ML-KEM-768 Post-Quantum Key Encapsulation Mechanism (KEM)
 * used in hybrid combination with RFC 7748 X25519 for "Harvest Now, Decrypt Later"
 * quantum-resistant session establishment across Linux JVM and Android.
 *
 * Uses BouncyCastle's lightweight PQC API directly (no JCA provider registration)
 * so Android's stripped built-in BC provider never collides with FIPS 203 ML-KEM.
 */
package ec0.core.engine.crypto

import ec0.core.engine.EngineConstants
import ec0.core.engine.nativebridge.RustCoreBridge
import ec0.core.kdeconnect.Sha256
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.security.SecureRandom

/** Policy governing post-quantum hybrid ML-KEM-768 negotiation during session handshakes. */
enum class PostQuantumMode {
    /** Classical X25519 only (used exclusively for legacy Golden Vector 1 conformance tests). */
    DISABLED,
    /** Negotiate hybrid X25519 + ML-KEM-768 whenever both peers advertise it (default). */
    HYBRID_ML_KEM_768_PREFERRED,
    /** Hard-require hybrid X25519 + ML-KEM-768 and reject any non-PQ downgrade attempt. */
    HYBRID_ML_KEM_768_REQUIRED,
}

class MlKem768KeyPair internal constructor(
    private val publicKeyParams: MLKEMPublicKeyParameters? = null,
    private val privateKeyParams: MLKEMPrivateKeyParameters? = null,
    private val nativeEncapsKeyRaw: ByteArray? = null,
    private val nativeDecapsKeyRaw: ByteArray? = null,
) {
    /** 1184-byte FIPS 203 ML-KEM-768 encapsulation key (`ek`). */
    val encapsulationKeyRaw: ByteArray
        get() = nativeEncapsKeyRaw?.copyOf() ?: publicKeyParams!!.encoded

    internal fun decapsulate(ciphertext1088: ByteArray): ByteArray {
        if (ciphertext1088.size != EngineConstants.ML_KEM_768_CT_BYTES) {
            throw HandshakeSecurityException(
                "ML-KEM-768 ciphertext must be ${EngineConstants.ML_KEM_768_CT_BYTES} bytes (got ${ciphertext1088.size})",
            )
        }
        val secret = if (nativeDecapsKeyRaw != null && RustCoreBridge.isNativeAvailable) {
            RustCoreBridge.mlKem768Decaps(nativeDecapsKeyRaw, ciphertext1088)
                ?: throw HandshakeSecurityException("Native Rust ML-KEM-768 decapsulation failed")
        } else {
            val priv = privateKeyParams
                ?: throw HandshakeSecurityException("ML-KEM-768 private key unavailable")
            MLKEMExtractor(priv).extractSecret(ciphertext1088)
        }
        if (secret.size != EngineConstants.ML_KEM_768_SS_BYTES || secret.all { it == 0.toByte() }) {
            throw HandshakeSecurityException("ML-KEM-768 decapsulation produced invalid shared secret")
        }
        return secret
    }
}

data class MlKem768Encapsulation(
    /** 1088-byte FIPS 203 ML-KEM-768 ciphertext (`ct`). */
    val ciphertext: ByteArray,
    /** 32-byte post-quantum shared secret (`ss_pq`). Caller should zeroize after KDF. */
    val sharedSecret: ByteArray,
)

object PostQuantumKem {
    private val secureRandom = SecureRandom()

    /** Generates an ephemeral FIPS 203 ML-KEM-768 keypair (`ek` = 1184B). Uses Rust JNI when loaded. */
    fun generateMlKem768KeyPair(random: SecureRandom = secureRandom): MlKem768KeyPair {
        if (random === secureRandom && RustCoreBridge.isNativeAvailable) {
            val nativePair = RustCoreBridge.mlKem768Keygen()
            if (nativePair != null) {
                return MlKem768KeyPair(
                    nativeEncapsKeyRaw = nativePair.first,
                    nativeDecapsKeyRaw = nativePair.second,
                )
            }
        }
        return generateMlKem768KeyPairJvm(random)
    }

    internal fun generateMlKem768KeyPairJvm(random: SecureRandom = secureRandom): MlKem768KeyPair {
        val gen = MLKEMKeyPairGenerator()
        gen.init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768))
        val kp = gen.generateKeyPair()
        val pub = kp.public as MLKEMPublicKeyParameters
        val priv = kp.private as MLKEMPrivateKeyParameters
        check(pub.encoded.size == EngineConstants.ML_KEM_768_EK_BYTES) {
            "Unexpected ML-KEM-768 encapsulation key length: ${pub.encoded.size}"
        }
        return MlKem768KeyPair(publicKeyParams = pub, privateKeyParams = priv)
    }

    /** Encapsulates a fresh 32-byte post-quantum shared secret against the peer's 1184-byte `ek`. */
    fun encapsulateMlKem768(
        peerEncapsulationKey1184: ByteArray,
        random: SecureRandom = secureRandom,
    ): MlKem768Encapsulation {
        if (peerEncapsulationKey1184.size != EngineConstants.ML_KEM_768_EK_BYTES) {
            throw HandshakeSecurityException(
                "ML-KEM-768 encapsulation key must be ${EngineConstants.ML_KEM_768_EK_BYTES} bytes (got ${peerEncapsulationKey1184.size})",
            )
        }
        if (random === secureRandom && RustCoreBridge.isNativeAvailable) {
            val nativeEncap = RustCoreBridge.mlKem768Encaps(peerEncapsulationKey1184)
                ?: throw HandshakeSecurityException("Malformed ML-KEM-768 encapsulation key (native)")
            val (ct, ss) = nativeEncap
            if (ct.size != EngineConstants.ML_KEM_768_CT_BYTES || ss.size != EngineConstants.ML_KEM_768_SS_BYTES) {
                throw HandshakeSecurityException("ML-KEM-768 encapsulation produced unexpected sizes")
            }
            if (ss.all { it == 0.toByte() }) {
                throw HandshakeSecurityException("All-zero ML-KEM-768 shared secret rejected")
            }
            return MlKem768Encapsulation(ciphertext = ct, sharedSecret = ss)
        }
        return encapsulateMlKem768Jvm(peerEncapsulationKey1184, random)
    }

    internal fun encapsulateMlKem768Jvm(
        peerEncapsulationKey1184: ByteArray,
        random: SecureRandom = secureRandom,
    ): MlKem768Encapsulation {
        if (peerEncapsulationKey1184.size != EngineConstants.ML_KEM_768_EK_BYTES) {
            throw HandshakeSecurityException(
                "ML-KEM-768 encapsulation key must be ${EngineConstants.ML_KEM_768_EK_BYTES} bytes (got ${peerEncapsulationKey1184.size})",
            )
        }
        val pub = try {
            MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, peerEncapsulationKey1184)
        } catch (e: Exception) {
            throw HandshakeSecurityException("Malformed ML-KEM-768 encapsulation key", e)
        }
        val gen = MLKEMGenerator(random)
        val result = gen.generateEncapsulated(pub)
        val ct = result.encapsulation
        val ss = result.secret
        if (ct.size != EngineConstants.ML_KEM_768_CT_BYTES || ss.size != EngineConstants.ML_KEM_768_SS_BYTES) {
            throw HandshakeSecurityException("ML-KEM-768 encapsulation produced unexpected sizes")
        }
        if (ss.all { it == 0.toByte() }) {
            throw HandshakeSecurityException("All-zero ML-KEM-768 shared secret rejected")
        }
        return MlKem768Encapsulation(ciphertext = ct, sharedSecret = ss)
    }

    /**
     * Domain-separated SHA-256 transcript commitment over the ML-KEM-768 encapsulation key
     * and ciphertext: `SHA-256("ec0-pqc-mlkem768-v1" || ek(1184B) || ct(1088B))`.
     * Signed by both Ed25519 identity keys and mixed into HKDF info to prevent downgrade
     * or ciphertext-substitution attacks.
     */
    fun transcriptCommitment(
        encapsulationKey1184: ByteArray,
        ciphertext1088: ByteArray,
    ): ByteArray {
        require(encapsulationKey1184.size == EngineConstants.ML_KEM_768_EK_BYTES)
        require(ciphertext1088.size == EngineConstants.ML_KEM_768_CT_BYTES)
        val tag = EngineConstants.PQC_TRANSCRIPT_TAG.encodeToByteArray()
        val buf = ByteArray(tag.size + encapsulationKey1184.size + ciphertext1088.size)
        var off = 0
        tag.copyInto(buf, off); off += tag.size
        encapsulationKey1184.copyInto(buf, off); off += encapsulationKey1184.size
        ciphertext1088.copyInto(buf, off)
        return Sha256.digest(buf)
    }
}
