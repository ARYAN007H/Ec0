/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Ed25519 (RFC 8032) long-term device identity keypair management, deterministic
 * ASN.1 SPKI/PKCS#8 DER wrapping, and raw 32-byte seed -> public-key derivation
 * (docs/engine/design.md §2.1, §8.1).
 *
 * Engine priority (works identically on Android API 28–35 AND JVM 17+):
 *   1. Native Rust `ed25519-dalek` via [RustCoreBridge] (`libec0_core.so`)
 *   2. BouncyCastle lightweight `Ed25519PrivateKeyParameters` / `Ed25519Signer`
 *      (pure bytecode, zero JCA provider dependency — fixes Android Conscrypt
 *      missing `KeyPairGenerator.getInstance("Ed25519")`).
 */
package ec0.core.engine.crypto

import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineEncoding
import ec0.core.engine.EngineEncoding.decodeHex
import ec0.core.engine.EngineIdentity
import ec0.core.engine.nativebridge.RustCoreBridge
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

private class RawEd25519PrivateKey(
    private val pkcs8Der: ByteArray,
) : PrivateKey {
    override fun getAlgorithm(): String = "Ed25519"
    override fun getFormat(): String = "PKCS#8"
    override fun getEncoded(): ByteArray = pkcs8Der.copyOf()
}

private class RawEd25519PublicKey(
    private val spkiDer: ByteArray,
) : PublicKey {
    override fun getAlgorithm(): String = "Ed25519"
    override fun getFormat(): String = "X.509"
    override fun getEncoded(): ByteArray = spkiDer.copyOf()
}

class Ed25519KeyPair internal constructor(
    private val privateSeedBytes: ByteArray,
    private val publicKeyBytes: ByteArray,
    val privateKey: PrivateKey,
    val publicKey: PublicKey,
) {
    val deviceId: String = EngineIdentity.computeDeviceId(publicKeyBytes)
    val shortFingerprint: String = EngineIdentity.shortFingerprint(deviceId)

    val privateSeedRaw: ByteArray get() = privateSeedBytes.copyOf()
    val publicKeyRaw: ByteArray get() = publicKeyBytes.copyOf()

    fun sign(message: ByteArray): ByteArray = Ed25519Identity.signRaw(privateSeedBytes, message)

    fun verify(message: ByteArray, signature: ByteArray): Boolean =
        Ed25519Identity.verify(publicKeyBytes, message, signature)
}

object Ed25519Identity {

    /**
     * ASN.1 DER prefix for Ed25519 SubjectPublicKeyInfo (OID 1.3.101.112, 12 bytes).
     * Total SPKI DER = 12B prefix + 32B raw public key = 44 bytes.
     */
    val SPKI_PREFIX: ByteArray = "302a300506032b6570032100".decodeHex()

    /**
     * ASN.1 DER prefix for Ed25519 PKCS#8 PrivateKeyInfo (OID 1.3.101.112, 16 bytes).
     * Total PKCS#8 DER = 16B prefix + 32B raw secret seed = 48 bytes.
     */
    val PKCS8_PREFIX: ByteArray = "302e020100300506032b657004220420".decodeHex()

    private val secureRandom = SecureRandom()

    /**
     * Generates a fresh random Ed25519 identity keypair via Rust `ed25519-dalek`
     * when native JNI is loaded, falling back to BouncyCastle lightweight Ed25519.
     */
    fun generate(): Ed25519KeyPair {
        val nativePair = RustCoreBridge.ed25519Keygen()
        if (nativePair != null) {
            val (seed, pub) = nativePair
            return wrapKeyPair(seed, pub)
        }
        return generateBouncyCastle()
    }

    internal fun generateBouncyCastle(): Ed25519KeyPair {
        val privParams = Ed25519PrivateKeyParameters(secureRandom)
        val seed = privParams.encoded
        val pub = privParams.generatePublicKey().encoded
        return wrapKeyPair(seed, pub)
    }

    /** Alias for [generate] used by transport and service test suites. */
    fun generateKeyPair(): Ed25519KeyPair = generate()

    /**
     * Reconstructs an [Ed25519KeyPair] from a 32-byte RFC 8032 secret seed,
     * deriving the 32-byte public key deterministically per RFC 8032 §5.1.5.
     */
    fun fromPrivateSeed(seedRaw32: ByteArray): Ed25519KeyPair {
        require(seedRaw32.size == EngineConstants.ED25519_KEY_BYTES) {
            "Ed25519 private seed must be 32 bytes (got ${seedRaw32.size})"
        }
        val pubRaw32 = derivePublicKeyFromSeed(seedRaw32)
        return fromRawKeyPair(seedRaw32, pubRaw32)
    }

    /**
     * Reconstructs an [Ed25519KeyPair] from raw 32-byte seed and public key,
     * verifying that [publicKeyRaw32] genuinely corresponds to [seedRaw32].
     */
    fun fromRawKeyPair(seedRaw32: ByteArray, publicKeyRaw32: ByteArray): Ed25519KeyPair {
        require(seedRaw32.size == EngineConstants.ED25519_KEY_BYTES) {
            "Ed25519 private seed must be 32 bytes (got ${seedRaw32.size})"
        }
        require(publicKeyRaw32.size == EngineConstants.ED25519_KEY_BYTES) {
            "Ed25519 public key must be 32 bytes (got ${publicKeyRaw32.size})"
        }
        val derivedPub = derivePublicKeyFromSeed(seedRaw32)
        require(EngineEncoding.constantTimeEquals(derivedPub, publicKeyRaw32)) {
            "Ed25519 public key does not match private seed"
        }
        return wrapKeyPair(seedRaw32.copyOf(), publicKeyRaw32.copyOf())
    }

    fun publicKeyFromRaw(publicKeyRaw32: ByteArray): PublicKey {
        require(publicKeyRaw32.size == EngineConstants.ED25519_KEY_BYTES) {
            "Ed25519 public key must be 32 bytes (got ${publicKeyRaw32.size})"
        }
        val spki = encodeSpkiDer(publicKeyRaw32)
        return tryJcaPublicKey(spki) ?: RawEd25519PublicKey(spki)
    }

    fun encodeSpkiDer(publicKeyRaw32: ByteArray): ByteArray {
        require(publicKeyRaw32.size == EngineConstants.ED25519_KEY_BYTES)
        return SPKI_PREFIX + publicKeyRaw32
    }

    fun decodeSpkiDer(spkiDer: ByteArray): ByteArray {
        require(spkiDer.size == SPKI_PREFIX.size + EngineConstants.ED25519_KEY_BYTES) {
            "Invalid Ed25519 SPKI DER length: ${spkiDer.size}"
        }
        for (i in SPKI_PREFIX.indices) {
            require(spkiDer[i] == SPKI_PREFIX[i]) { "Invalid Ed25519 SPKI ASN.1 header at byte $i" }
        }
        return spkiDer.copyOfRange(SPKI_PREFIX.size, spkiDer.size)
    }

    fun encodePkcs8Der(seedRaw32: ByteArray): ByteArray {
        require(seedRaw32.size == EngineConstants.ED25519_KEY_BYTES)
        return PKCS8_PREFIX + seedRaw32
    }

    fun decodePkcs8Der(pkcs8Der: ByteArray): ByteArray {
        require(pkcs8Der.size >= PKCS8_PREFIX.size + EngineConstants.ED25519_KEY_BYTES) {
            "Invalid Ed25519 PKCS#8 DER length: ${pkcs8Der.size}"
        }
        for (i in PKCS8_PREFIX.indices) {
            require(pkcs8Der[i] == PKCS8_PREFIX[i]) { "Invalid Ed25519 PKCS#8 ASN.1 header at byte $i" }
        }
        return pkcs8Der.copyOfRange(PKCS8_PREFIX.size, PKCS8_PREFIX.size + EngineConstants.ED25519_KEY_BYTES)
    }

    fun sign(privateKey: PrivateKey, message: ByteArray): ByteArray {
        val seed32 = decodePkcs8Der(privateKey.encoded)
        return try {
            signRaw(seed32, message)
        } finally {
            seed32.fill(0)
        }
    }

    fun signRaw(seedRaw32: ByteArray, message: ByteArray): ByteArray {
        require(seedRaw32.size == EngineConstants.ED25519_KEY_BYTES) {
            "Ed25519 private seed must be 32 bytes (got ${seedRaw32.size})"
        }
        RustCoreBridge.ed25519Sign(seedRaw32, message)?.let { return it }
        return signRawBouncyCastle(seedRaw32, message)
    }

    internal fun signRawBouncyCastle(seedRaw32: ByteArray, message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(seedRaw32, 0))
        if (message.isNotEmpty()) {
            signer.update(message, 0, message.size)
        }
        return signer.generateSignature()
    }

    fun verify(publicKey: PublicKey, message: ByteArray, signature64: ByteArray): Boolean {
        if (signature64.size != EngineConstants.ED25519_SIG_BYTES) return false
        return try {
            val pubRaw32 = decodeSpkiDer(publicKey.encoded)
            verify(pubRaw32, message, signature64)
        } catch (_: Exception) {
            false
        }
    }

    fun verify(publicKeyRaw32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean {
        if (publicKeyRaw32.size != EngineConstants.ED25519_KEY_BYTES) return false
        if (signature64.size != EngineConstants.ED25519_SIG_BYTES) return false
        RustCoreBridge.ed25519Verify(publicKeyRaw32, message, signature64)?.let { return it }
        return verifyBouncyCastle(publicKeyRaw32, message, signature64)
    }

    internal fun verifyBouncyCastle(publicKeyRaw32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean {
        if (publicKeyRaw32.size != EngineConstants.ED25519_KEY_BYTES) return false
        if (signature64.size != EngineConstants.ED25519_SIG_BYTES) return false
        return try {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKeyRaw32, 0))
            if (message.isNotEmpty()) {
                verifier.update(message, 0, message.size)
            }
            verifier.verifySignature(signature64)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Derives the 32-byte compressed Edwards25519 public key from a 32-byte
     * secret seed per RFC 8032 §5.1.5 using Rust `ed25519-dalek` or constant-time
     * BouncyCastle lightweight Ed25519.
     */
    fun derivePublicKeyFromSeed(seedRaw32: ByteArray): ByteArray {
        require(seedRaw32.size == EngineConstants.ED25519_KEY_BYTES) {
            "Ed25519 seed must be 32 bytes"
        }
        RustCoreBridge.ed25519PublicFromSeed(seedRaw32)?.let { return it }
        return Ed25519PrivateKeyParameters(seedRaw32, 0).generatePublicKey().encoded
    }

    private fun wrapKeyPair(seedRaw32: ByteArray, pubRaw32: ByteArray): Ed25519KeyPair {
        val pkcs8 = encodePkcs8Der(seedRaw32)
        val spki = encodeSpkiDer(pubRaw32)
        val privKey = tryJcaPrivateKey(pkcs8) ?: RawEd25519PrivateKey(pkcs8)
        val pubKey = tryJcaPublicKey(spki) ?: RawEd25519PublicKey(spki)
        return Ed25519KeyPair(seedRaw32, pubRaw32, privKey, pubKey)
    }

    private fun tryJcaPrivateKey(pkcs8Der: ByteArray): PrivateKey? = try {
        KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(pkcs8Der))
    } catch (_: Throwable) {
        null
    }

    private fun tryJcaPublicKey(spkiDer: ByteArray): PublicKey? = try {
        KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spkiDer))
    } catch (_: Throwable) {
        null
    }
}
