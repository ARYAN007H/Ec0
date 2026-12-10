//! Production post-quantum & authenticated encryption core for ec0.
//!
//! Wire-compatible with Kotlin `PostQuantumKem`, `AeadFrameCodec`, and `HkdfSha256`:
//! - Cryspen formally verified FIPS 203 ML-KEM-768 (`libcrux-ml-kem`, `ek` = 1184B, `dk` = 2400B, `ct` = 1088B, `ss` = 32B)
//! - RFC 7748 X25519 + RFC 8032 Ed25519
//! - RFC 8439 ChaCha20-Poly1305 AEAD
//! - RFC 5869 HKDF-SHA256 + `ec0-sas-v1` Safety Numbers

use chacha20poly1305::{
    aead::{Aead, Payload},
    ChaCha20Poly1305, KeyInit, Nonce,
};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use libcrux_ml_kem::mlkem768::{
    self, MlKem768Ciphertext, MlKem768PrivateKey, MlKem768PublicKey,
};
use rand::{rngs::OsRng, RngCore};
use sha2::{Digest, Sha256};
use thiserror::Error;
use x25519_dalek::{EphemeralSecret, PublicKey as X25519PublicKey};
use zeroize::Zeroize;

pub const ML_KEM_768_EK_LEN: usize = 1184;
pub const ML_KEM_768_DK_LEN: usize = 2400;
pub const ML_KEM_768_CT_LEN: usize = 1088;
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

/// Generates an ephemeral NIST FIPS 203 ML-KEM-768 keypair via Cryspen `libcrux-ml-kem`.
pub fn ml_kem_768_keygen() -> Result<MlKem768Pair, CryptoError> {
    let mut randomness = [0u8; 64];
    OsRng.fill_bytes(&mut randomness);
    let kp = mlkem768::generate_key_pair(randomness);
    randomness.zeroize();

    let ek: [u8; ML_KEM_768_EK_LEN] = kp
        .public_key()
        .as_ref()
        .try_into()
        .map_err(|_| CryptoError::MlKemFailed("unexpected public key length"))?;
    let dk: [u8; ML_KEM_768_DK_LEN] = kp
        .private_key()
        .as_ref()
        .try_into()
        .map_err(|_| CryptoError::MlKemFailed("unexpected private key length"))?;

    Ok(MlKem768Pair { ek, dk })
}

/// Encapsulates a 32-byte shared secret against a peer's 1184-byte ML-KEM-768 `ek`.
/// Performs mandatory FIPS 203 public key validation before encapsulation.
pub fn ml_kem_768_encaps(ek_bytes: &[u8]) -> Result<MlKem768Encap, CryptoError> {
    let ek_arr: [u8; ML_KEM_768_EK_LEN] = ek_bytes.try_into().map_err(|_| {
        CryptoError::InvalidLength {
            expected: ML_KEM_768_EK_LEN,
            actual: ek_bytes.len(),
        }
    })?;
    let pk = MlKem768PublicKey::from(ek_arr);
    if !mlkem768::validate_public_key(&pk) {
        return Err(CryptoError::MlKemFailed("FIPS 203 public key validation failed"));
    }
    let mut randomness = [0u8; 32];
    OsRng.fill_bytes(&mut randomness);
    let (ct_obj, ss_obj) = mlkem768::encapsulate(&pk, randomness);
    randomness.zeroize();

    let ct: [u8; ML_KEM_768_CT_LEN] = ct_obj
        .as_ref()
        .try_into()
        .map_err(|_| CryptoError::MlKemFailed("unexpected ciphertext length"))?;
    let ss: [u8; ML_KEM_768_SS_LEN] = ss_obj
        .as_ref()
        .try_into()
        .map_err(|_| CryptoError::MlKemFailed("unexpected shared secret length"))?;
    if ss.iter().all(|&b| b == 0) {
        return Err(CryptoError::MlKemFailed("all-zero shared secret"));
    }
    Ok(MlKem768Encap { ct, ss })
}

/// Decapsulates a 1088-byte ML-KEM-768 ciphertext using the 2400-byte `dk`.
pub fn ml_kem_768_decaps(
    dk_bytes: &[u8],
    ct_bytes: &[u8],
) -> Result<[u8; ML_KEM_768_SS_LEN], CryptoError> {
    let mut dk_arr: [u8; ML_KEM_768_DK_LEN] = dk_bytes.try_into().map_err(|_| {
        CryptoError::InvalidLength {
            expected: ML_KEM_768_DK_LEN,
            actual: dk_bytes.len(),
        }
    })?;
    let ct_arr: [u8; ML_KEM_768_CT_LEN] = ct_bytes.try_into().map_err(|_| {
        dk_arr.zeroize();
        CryptoError::InvalidLength {
            expected: ML_KEM_768_CT_LEN,
            actual: ct_bytes.len(),
        }
    })?;
    let sk = MlKem768PrivateKey::from(dk_arr);
    dk_arr.zeroize();
    let ct = MlKem768Ciphertext::from(ct_arr);
    let ss_obj = mlkem768::decapsulate(&sk, &ct);
    let ss: [u8; ML_KEM_768_SS_LEN] = ss_obj
        .as_ref()
        .try_into()
        .map_err(|_| CryptoError::MlKemFailed("unexpected decapsulated shared secret length"))?;
    if ss.iter().all(|&b| b == 0) {
        return Err(CryptoError::MlKemFailed("all-zero shared secret"));
    }
    Ok(ss)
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

/// Role-symmetric 64-hex-char blind rendezvous room token derived from two paired device IDs.
/// Neither device's raw ID nor any key material is revealed to the stateless relay server.
pub fn derive_relay_room_token(device_a: &str, device_b: &str) -> String {
    let a = device_a.trim().to_ascii_lowercase();
    let b = device_b.trim().to_ascii_lowercase();
    let (first, second) = if a <= b { (a, b) } else { (b, a) };
    let mut hasher = Sha256::new();
    hasher.update(b"ec0-blind-relay-room-v1:");
    hasher.update(first.as_bytes());
    hasher.update(b":");
    hasher.update(second.as_bytes());
    let digest = hasher.finalize();
    let mut out = String::with_capacity(64);
    for byte in digest {
        use std::fmt::Write;
        let _ = write!(&mut out, "{byte:02x}");
    }
    out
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

    fn next_u64(state: &mut u64) -> u64 {
        let mut x = *state;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        *state = x;
        x
    }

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
    fn ml_kem_768_rejects_invalid_public_key_coefficients() {
        // FIPS 203 requires polynomial coefficients < q (3329); 0xFF everywhere is invalid.
        let invalid_ek = [0xFFu8; ML_KEM_768_EK_LEN];
        assert!(ml_kem_768_encaps(&invalid_ek).is_err());
        assert!(ml_kem_768_encaps(&[0u8; 32]).is_err());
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

        let last = ct.len() - 1;
        ct[last] ^= 0x01;
        assert!(aead_decrypt_raw(&key, &nonce, aad, &ct).is_err());
    }

    #[test]
    fn safety_number_and_relay_room_token_are_role_symmetric() {
        let a = [0x11u8; 32];
        let b = [0x99u8; 32];
        let sid = [0x55u8; 32];
        let s1 = compute_safety_number(&a, &b, &sid, true).unwrap();
        let s2 = compute_safety_number(&b, &a, &sid, true).unwrap();
        assert_eq!(s1, s2);
        assert_eq!(s1.split(" · ").count(), 4);

        let r1 = derive_relay_room_token("Device-Alpha", "Device-Beta");
        let r2 = derive_relay_room_token("device-beta", "device-alpha");
        assert_eq!(r1, r2);
        assert_eq!(r1.len(), 64);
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

    #[test]
    fn fuzz_aead_and_mlkem_reject_malformed_inputs_without_panic() {
        let iters: usize = std::env::var("EC0_FUZZ_ITERS")
            .ok()
            .and_then(|v| v.parse().ok())
            .unwrap_or(500);
        let mut seed = 0xEC0_CAFE_BABE_1337u64;
        let key = [0x24u8; 32];
        let nonce = [0x09u8; 12];

        for i in 0..iters {
            let len = (next_u64(&mut seed) as usize) % 512;
            let mut buf = vec![0u8; len];
            for b in &mut buf {
                *b = (next_u64(&mut seed) & 0xFF) as u8;
            }
            let mut ct = aead_encrypt_raw(&key, &nonce, b"aad", &buf).expect("encrypt");
            let dec = aead_decrypt_raw(&key, &nonce, b"aad", &ct).expect("decrypt");
            assert_eq!(dec, buf);

            // Flip 1 random bit -> decryption MUST fail
            let flip_idx = (next_u64(&mut seed) as usize) % ct.len();
            ct[flip_idx] ^= 1u8 << ((next_u64(&mut seed) % 8) as u8);
            assert!(aead_decrypt_raw(&key, &nonce, b"aad", &ct).is_err());

            if i % 25 == 0 {
                let _ = ml_kem_768_encaps(&buf);
                let _ = ml_kem_768_decaps(&buf, &buf);
            }
        }
    }
}
