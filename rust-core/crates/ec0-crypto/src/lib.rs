//! Production post-quantum & authenticated encryption core for ec0.
//!
//! Wire-compatible with Kotlin `PostQuantumKem`, `AeadFrameCodec`, and `HkdfSha256`:
//! - NIST FIPS 203 ML-KEM-768 (`ek` = 1184B, `dk` = 2400B, `ct` = 1088B, `ss` = 32B)
//! - RFC 7748 X25519 + RFC 8032 Ed25519
//! - RFC 8439 ChaCha20-Poly1305 AEAD
//! - RFC 5869 HKDF-SHA256 + `ec0-sas-v1` Safety Numbers

use chacha20poly1305::{
    aead::{Aead, Payload},
    ChaCha20Poly1305, KeyInit, Nonce,
};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use fips203::ml_kem_768;
use fips203::traits::{Decaps, Encaps, KeyGen, SerDes};
use hkdf::Hkdf;
use rand::rngs::OsRng;
use sha2::{Digest, Sha256};
use thiserror::Error;
use x25519_dalek::{EphemeralSecret, PublicKey as X25519PublicKey};
use zeroize::Zeroize;

pub const ML_KEM_768_EK_LEN: usize = ml_kem_768::EK_LEN; // 1184
pub const ML_KEM_768_DK_LEN: usize = ml_kem_768::DK_LEN; // 2400
pub const ML_KEM_768_CT_LEN: usize = ml_kem_768::CT_LEN; // 1088
pub const ML_KEM_768_SS_LEN: usize = 32;
pub const SAFETY_NUMBER_TAG: &[u8] = b"ec0-sas-v1";
pub const PQC_TRANSCRIPT_TAG: &[u8] = b"ec0-pqc-mlkem768-v1";

#[derive(Debug, Error)]
pub enum CryptoError {
    #[error("invalid key or input length: expected {expected}, got {actual}")]
    InvalidLength { expected: usize, actual: usize },
    #[error("ML-KEM-768 operation failed: {0}")]
    MlKemFailed(&'static str),
    #[error("ChaCha20-Poly1305 authentication tag verification failed")]
    AeadAuthFailed,
    #[error("HKDF expansion failed")]
    HkdfFailed,
    #[error("Ed25519 signature verification failed")]
    SignatureInvalid,
}

pub struct MlKem768Pair {
    pub ek: [u8; ML_KEM_768_EK_LEN],
    pub dk: [u8; ML_KEM_768_DK_LEN],
}

impl Drop for MlKem768Pair {
    fn drop(&mut self) {
        self.dk.zeroize();
    }
}

pub struct MlKem768Encap {
    pub ct: [u8; ML_KEM_768_CT_LEN],
    pub ss: [u8; ML_KEM_768_SS_LEN],
}

impl Drop for MlKem768Encap {
    fn drop(&mut self) {
        self.ss.zeroize();
    }
}

/// Generates an ephemeral NIST FIPS 203 ML-KEM-768 keypair.
pub fn ml_kem_768_keygen() -> Result<MlKem768Pair, CryptoError> {
    let (ek, dk) = ml_kem_768::KG::try_keygen().map_err(|_| CryptoError::MlKemFailed("keygen"))?;
    Ok(MlKem768Pair {
        ek: ek.into_bytes(),
        dk: dk.into_bytes(),
    })
}

/// Encapsulates a 32-byte shared secret against a peer's 1184-byte ML-KEM-768 `ek`.
pub fn ml_kem_768_encaps(ek_bytes: &[u8]) -> Result<MlKem768Encap, CryptoError> {
    let ek_arr: [u8; ML_KEM_768_EK_LEN] = ek_bytes.try_into().map_err(|_| {
        CryptoError::InvalidLength {
            expected: ML_KEM_768_EK_LEN,
            actual: ek_bytes.len(),
        }
    })?;
    let ek = ml_kem_768::EncapsKey::try_from_bytes(ek_arr)
        .map_err(|_| CryptoError::MlKemFailed("malformed encapsulation key"))?;
    let (ss, ct) = ek
        .try_encaps()
        .map_err(|_| CryptoError::MlKemFailed("encapsulation failed"))?;
    let ss_bytes: [u8; 32] = ss.into_bytes();
    if ss_bytes.iter().all(|&b| b == 0) {
        return Err(CryptoError::MlKemFailed("all-zero shared secret"));
    }
    Ok(MlKem768Encap {
        ct: ct.into_bytes(),
        ss: ss_bytes,
    })
}

/// Decapsulates a 1088-byte ML-KEM-768 ciphertext using the 2400-byte `dk`.
pub fn ml_kem_768_decaps(
    dk_bytes: &[u8],
    ct_bytes: &[u8],
) -> Result<[u8; ML_KEM_768_SS_LEN], CryptoError> {
    let dk_arr: [u8; ML_KEM_768_DK_LEN] = dk_bytes.try_into().map_err(|_| {
        CryptoError::InvalidLength {
            expected: ML_KEM_768_DK_LEN,
            actual: dk_bytes.len(),
        }
    })?;
    let ct_arr: [u8; ML_KEM_768_CT_LEN] = ct_bytes.try_into().map_err(|_| {
        CryptoError::InvalidLength {
            expected: ML_KEM_768_CT_LEN,
            actual: ct_bytes.len(),
        }
    })?;
    let dk = ml_kem_768::DecapsKey::try_from_bytes(dk_arr)
        .map_err(|_| CryptoError::MlKemFailed("malformed decapsulation key"))?;
    let ct = ml_kem_768::CipherText::try_from_bytes(ct_arr)
        .map_err(|_| CryptoError::MlKemFailed("malformed ciphertext"))?;
    let ss = dk
        .try_decaps(&ct)
        .map_err(|_| CryptoError::MlKemFailed("decapsulation failed"))?;
    let ss_bytes: [u8; 32] = ss.into_bytes();
    if ss_bytes.iter().all(|&b| b == 0) {
        return Err(CryptoError::MlKemFailed("all-zero shared secret"));
    }
    Ok(ss_bytes)
}

/// Raw RFC 8439 ChaCha20-Poly1305 AEAD encryption (`ciphertext || 16B Poly1305 tag`).
pub fn aead_encrypt_raw(
    key32: &[u8],
    nonce12: &[u8],
    aad: &[u8],
    plaintext: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    if key32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: key32.len(),
        });
    }
    if nonce12.len() != 12 {
        return Err(CryptoError::InvalidLength {
            expected: 12,
            actual: nonce12.len(),
        });
    }
    let cipher = ChaCha20Poly1305::new_from_slice(key32).map_err(|_| CryptoError::AeadAuthFailed)?;
    let nonce = Nonce::from_slice(nonce12);
    cipher
        .encrypt(
            nonce,
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|_| CryptoError::AeadAuthFailed)
}

/// Raw RFC 8439 ChaCha20-Poly1305 AEAD decryption with Poly1305 tag verification.
pub fn aead_decrypt_raw(
    key32: &[u8],
    nonce12: &[u8],
    aad: &[u8],
    ciphertext_with_tag: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    if key32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: key32.len(),
        });
    }
    if nonce12.len() != 12 {
        return Err(CryptoError::InvalidLength {
            expected: 12,
            actual: nonce12.len(),
        });
    }
    if ciphertext_with_tag.len() < 16 {
        return Err(CryptoError::AeadAuthFailed);
    }
    let cipher = ChaCha20Poly1305::new_from_slice(key32).map_err(|_| CryptoError::AeadAuthFailed)?;
    let nonce = Nonce::from_slice(nonce12);
    cipher
        .decrypt(
            nonce,
            Payload {
                msg: ciphertext_with_tag,
                aad,
            },
        )
        .map_err(|_| CryptoError::AeadAuthFailed)
}

/// FIPS 180-4 SHA-256 digest (32 bytes).
pub fn sha256_digest(data: &[u8]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(data);
    hasher.finalize().into()
}

/// Byte-for-byte compatible with Kotlin `HkdfSha256.computeSafetyNumber`.
/// Formats a role-symmetric 16-digit Safety Number: `"XXXX · XXXX · XXXX · XXXX"`.
pub fn compute_safety_number(
    local_pub32: &[u8],
    peer_pub32: &[u8],
    session_id32: &[u8],
    post_quantum: bool,
) -> Result<String, CryptoError> {
    if local_pub32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: local_pub32.len(),
        });
    }
    if peer_pub32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: peer_pub32.len(),
        });
    }
    if session_id32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: session_id32.len(),
        });
    }
    let (k1, k2) = if local_pub32 <= peer_pub32 {
        (local_pub32, peer_pub32)
    } else {
        (peer_pub32, local_pub32)
    };
    let mut hasher = Sha256::new();
    hasher.update(SAFETY_NUMBER_TAG);
    hasher.update([if post_quantum { 1u8 } else { 0u8 }]);
    hasher.update(k1);
    hasher.update(k2);
    hasher.update(session_id32);
    let digest = hasher.finalize();

    let mut groups = Vec::with_capacity(4);
    for idx in 0..4 {
        let base = idx * 4;
        let v = (((digest[base] as u32) & 0x7f) << 24)
            | ((digest[base + 1] as u32) << 16)
            | ((digest[base + 2] as u32) << 8)
            | (digest[base + 3] as u32);
        groups.push(format!("{:04}", v % 10_000));
    }
    Ok(groups.join(" · "))
}

/// Hybrid X25519 + ML-KEM-768 HKDF-SHA256 session key derivation for the standalone daemon.
pub fn derive_hybrid_session_keys(
    x25519_ss: &[u8; 32],
    pqc_ss: &[u8; 32],
    salt: &[u8],
    info: &[u8],
) -> Result<([u8; 32], [u8; 32], [u8; 32]), CryptoError> {
    let mut ikm = [0u8; 64];
    ikm[..32].copy_from_slice(x25519_ss);
    ikm[32..].copy_from_slice(pqc_ss);
    let hk = Hkdf::<Sha256>::new(Some(salt), &ikm);
    ikm.zeroize();
    let mut out = [0u8; 96];
    hk.expand(info, &mut out)
        .map_err(|_| CryptoError::HkdfFailed)?;
    let mut k_i2r = [0u8; 32];
    let mut k_r2i = [0u8; 32];
    let mut sid = [0u8; 32];
    k_i2r.copy_from_slice(&out[0..32]);
    k_r2i.copy_from_slice(&out[32..64]);
    sid.copy_from_slice(&out[64..96]);
    out.zeroize();
    Ok((k_i2r, k_r2i, sid))
}

/// Performs a full ephemeral X25519 + ML-KEM-768 + Ed25519 hybrid handshake locally (for daemon / verification).
pub fn verify_ed25519_signature(
    pub_key32: &[u8; 32],
    message: &[u8],
    sig64: &[u8; 64],
) -> Result<(), CryptoError> {
    let vk = VerifyingKey::from_bytes(pub_key32).map_err(|_| CryptoError::SignatureInvalid)?;
    let sig = Signature::from_bytes(sig64);
    vk.verify(message, &sig)
        .map_err(|_| CryptoError::SignatureInvalid)
}

pub fn generate_ed25519_identity() -> (SigningKey, [u8; 32]) {
    let sk = SigningKey::generate(&mut OsRng);
    let pk = sk.verifying_key().to_bytes();
    (sk, pk)
}

pub fn run_x25519_pair_exchange() -> ([u8; 32], [u8; 32]) {
    let a = EphemeralSecret::random_from_rng(OsRng);
    let b = EphemeralSecret::random_from_rng(OsRng);
    let pa = X25519PublicKey::from(&a);
    let pb = X25519PublicKey::from(&b);
    let sa = a.diffie_hellman(&pb).to_bytes();
    let sb = b.diffie_hellman(&pa).to_bytes();
    (sa, sb)
}

pub fn sign_ed25519(sk: &SigningKey, msg: &[u8]) -> [u8; 64] {
    sk.sign(msg).to_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ml_kem_768_round_trip() {
        let kp = ml_kem_768_keygen().expect("keygen");
        assert_eq!(kp.ek.len(), 1184);
        assert_eq!(kp.dk.len(), 2400);
        let enc = ml_kem_768_encaps(&kp.ek).expect("encaps");
        assert_eq!(enc.ct.len(), 1088);
        let ss2 = ml_kem_768_decaps(&kp.dk, &enc.ct).expect("decaps");
        assert_eq!(enc.ss, ss2);
    }

    #[test]
    fn aead_rfc8439_round_trip_and_tamper_rejection() {
        let key = [0x42u8; 32];
        let nonce = [0x07u8; 12];
        let aad = b"ec0-session-aad";
        let pt = b"post-quantum continuity payload";
        let mut ct = aead_encrypt_raw(&key, &nonce, aad, pt).expect("encrypt");
        let opened = aead_decrypt_raw(&key, &nonce, aad, &ct).expect("decrypt");
        assert_eq!(opened, pt);

        // Flip 1 bit in tag -> must fail
        let last = ct.len() - 1;
        ct[last] ^= 0x01;
        assert!(aead_decrypt_raw(&key, &nonce, aad, &ct).is_err());
    }

    #[test]
    fn safety_number_is_role_symmetric() {
        let a = [0x11u8; 32];
        let b = [0x99u8; 32];
        let sid = [0x55u8; 32];
        let s1 = compute_safety_number(&a, &b, &sid, true).unwrap();
        let s2 = compute_safety_number(&b, &a, &sid, true).unwrap();
        assert_eq!(s1, s2);
        assert_eq!(s1.split(" · ").count(), 4);
    }

    #[test]
    fn x25519_and_hybrid_kdf_match() {
        let (sa, sb) = run_x25519_pair_exchange();
        assert_eq!(sa, sb);
        let kp = ml_kem_768_keygen().unwrap();
        let enc = ml_kem_768_encaps(&kp.ek).unwrap();
        let dec = ml_kem_768_decaps(&kp.dk, &enc.ct).unwrap();
        let k1 = derive_hybrid_session_keys(&sa, &enc.ss, b"salt", b"info").unwrap();
        let k2 = derive_hybrid_session_keys(&sb, &dec, b"salt", b"info").unwrap();
        assert_eq!(k1, k2);
    }
}
