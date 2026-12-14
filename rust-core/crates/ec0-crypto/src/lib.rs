//! Production post-quantum & authenticated encryption core for ec0.
//!
//! Wire-compatible with Kotlin `PostQuantumKem`, `AeadFrameCodec`, and `HkdfSha256`:
//! - Cryspen formally verified FIPS 203 ML-KEM-768 (`libcrux-ml-kem`, `ek` = 1184B, `dk` = 2400B, `ct` = 1088B, `ss` = 32B)
//! - RFC 7748 X25519 + RFC 8032 Ed25519
//! - RFC 8439 ChaCha20-Poly1305 AEAD
//! - RFC 5869 HKDF-SHA256 + `ec0-sas-v1` Safety Numbers

use chacha20poly1305::{
    aead::{Aead, AeadInPlace, Payload},
    ChaCha20Poly1305, KeyInit, Nonce, Tag,
};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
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
pub const AEAD_HEADER_BYTES: usize = 9;
pub const AEAD_TAG_BYTES: usize = 16;
pub const FRAME_AUTH_CONFIRM: u8 = 0x01;
pub const FRAME_ENVELOPE_JSON: u8 = 0x02;
pub const FRAME_BULK_CHUNK: u8 = 0x03;
pub const FRAME_KEY_UPDATE: u8 = 0x04;
pub const SAFETY_NUMBER_TAG: &[u8] = b"ec0-sas-v1";
pub const IDENTITY_SAFETY_NUMBER_TAG: &[u8] = b"ec0-identity-safety-number-v1";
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

/// Validates ec0 AEAD frame-type and monotonic counter separation invariant:
/// - `counter` must be non-negative in signed 64-bit wire space (`<= i64::MAX`)
/// - `FRAME_AUTH_CONFIRM (0x01)` is valid ONLY at `counter == 0`
/// - `FRAME_ENVELOPE_JSON (0x02)`, `FRAME_BULK_CHUNK (0x03)`, `FRAME_KEY_UPDATE (0x04)`
///   are valid ONLY at `counter >= 1`.
#[inline]
pub fn validate_frame_type_and_counter(frame_type: u8, counter: u64) -> Result<(), CryptoError> {
    if counter > i64::MAX as u64 {
        return Err(CryptoError::AeadAuthFailed);
    }
    match frame_type {
        FRAME_AUTH_CONFIRM if counter == 0 => Ok(()),
        FRAME_ENVELOPE_JSON | FRAME_BULK_CHUNK | FRAME_KEY_UPDATE if counter >= 1 => Ok(()),
        _ => Err(CryptoError::AeadAuthFailed),
    }
}

#[inline]
fn build_frame_nonce_and_aad(
    session_id32: &[u8; 32],
    frame_type: u8,
    counter: u64,
) -> ([u8; 12], [u8; 41]) {
    let c = counter.to_be_bytes();
    let nonce = [0, 0, 0, frame_type, c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7]];
    let mut aad = [0u8; 41];
    aad[0..32].copy_from_slice(session_id32);
    aad[32] = frame_type;
    aad[33..41].copy_from_slice(&c);
    (nonce, aad)
}

/// Fused single-allocation AEAD frame sealing using a pre-initialized `ChaCha20Poly1305` cipher.
/// Packet layout: `[frameType: 1B][counter_be: 8B][ciphertext: N][poly1305_tag: 16B]`.
pub fn aead_seal_frame_with_cipher(
    cipher: &ChaCha20Poly1305,
    session_id32: &[u8; 32],
    frame_type: u8,
    counter: u64,
    plaintext: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    validate_frame_type_and_counter(frame_type, counter)?;
    let (nonce, aad) = build_frame_nonce_and_aad(session_id32, frame_type, counter);

    let ct_end = AEAD_HEADER_BYTES + plaintext.len();
    let mut out = vec![0u8; ct_end + AEAD_TAG_BYTES];
    out[0] = frame_type;
    out[1..AEAD_HEADER_BYTES].copy_from_slice(&counter.to_be_bytes());
    out[AEAD_HEADER_BYTES..ct_end].copy_from_slice(plaintext);

    let tag = cipher
        .encrypt_in_place_detached(Nonce::from_slice(&nonce), &aad, &mut out[AEAD_HEADER_BYTES..ct_end])
        .map_err(|_| CryptoError::AeadAuthFailed)?;
    out[ct_end..].copy_from_slice(&tag);
    Ok(out)
}

/// Fused single-allocation AEAD frame opening using a pre-initialized `ChaCha20Poly1305` cipher.
/// Enforces exact `wire_counter == expected_counter`, frame-type separation, and zeroizes on auth failure.
pub fn aead_open_frame_with_cipher(
    cipher: &ChaCha20Poly1305,
    session_id32: &[u8; 32],
    expected_counter: u64,
    packet: &[u8],
) -> Result<(u8, Vec<u8>), CryptoError> {
    if packet.len() < AEAD_HEADER_BYTES + AEAD_TAG_BYTES {
        return Err(CryptoError::AeadAuthFailed);
    }
    let frame_type = packet[0];
    let wire_counter = u64::from_be_bytes([
        packet[1], packet[2], packet[3], packet[4], packet[5], packet[6], packet[7], packet[8],
    ]);
    if wire_counter != expected_counter {
        return Err(CryptoError::AeadAuthFailed);
    }
    validate_frame_type_and_counter(frame_type, wire_counter)?;
    let (nonce, aad) = build_frame_nonce_and_aad(session_id32, frame_type, wire_counter);

    let ct_end = packet.len() - AEAD_TAG_BYTES;
    let mut plaintext = packet[AEAD_HEADER_BYTES..ct_end].to_vec();
    let tag = Tag::from_slice(&packet[ct_end..]);
    if cipher
        .decrypt_in_place_detached(Nonce::from_slice(&nonce), &aad, &mut plaintext, tag)
        .is_err()
    {
        plaintext.zeroize();
        return Err(CryptoError::AeadAuthFailed);
    }
    Ok((frame_type, plaintext))
}

/// Stateless fused single-allocation AEAD frame seal (`[type:1B][counter:8B][ct || tag16]`).
pub fn aead_seal_frame(
    key32: &[u8],
    session_id32: &[u8],
    frame_type: u8,
    counter: u64,
    plaintext: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    if key32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: key32.len(),
        });
    }
    let sid: &[u8; 32] = session_id32.try_into().map_err(|_| CryptoError::InvalidLength {
        expected: 32,
        actual: session_id32.len(),
    })?;
    let cipher = ChaCha20Poly1305::new_from_slice(key32).map_err(|_| CryptoError::AeadAuthFailed)?;
    aead_seal_frame_with_cipher(&cipher, sid, frame_type, counter, plaintext)
}

/// Stateless fused single-allocation AEAD frame open (`(frameType, plaintext)`).
pub fn aead_open_frame(
    key32: &[u8],
    session_id32: &[u8],
    expected_counter: u64,
    packet: &[u8],
) -> Result<(u8, Vec<u8>), CryptoError> {
    if key32.len() != 32 {
        return Err(CryptoError::InvalidLength {
            expected: 32,
            actual: key32.len(),
        });
    }
    let sid: &[u8; 32] = session_id32.try_into().map_err(|_| CryptoError::InvalidLength {
        expected: 32,
        actual: session_id32.len(),
    })?;
    let cipher = ChaCha20Poly1305::new_from_slice(key32).map_err(|_| CryptoError::AeadAuthFailed)?;
    aead_open_frame_with_cipher(&cipher, sid, expected_counter, packet)
}

/// Stateful native AEAD session holding pre-initialized `ChaCha20Poly1305` ciphers so
/// high-rate screen mirror / bulk transfer / 60Hz input frames skip per-packet key setup
/// and avoid copying raw 32-byte keys across JNI on every packet.
pub struct CachedAeadSession {
    send_cipher: ChaCha20Poly1305,
    recv_cipher: ChaCha20Poly1305,
    session_id: [u8; 32],
}

impl Drop for CachedAeadSession {
    fn drop(&mut self) {
        self.session_id.zeroize();
    }
}

impl CachedAeadSession {
    pub fn new(
        send_key32: &[u8; 32],
        recv_key32: &[u8; 32],
        session_id32: &[u8; 32],
    ) -> Result<Self, CryptoError> {
        let send_cipher =
            ChaCha20Poly1305::new_from_slice(send_key32).map_err(|_| CryptoError::AeadAuthFailed)?;
        let recv_cipher =
            ChaCha20Poly1305::new_from_slice(recv_key32).map_err(|_| CryptoError::AeadAuthFailed)?;
        Ok(Self {
            send_cipher,
            recv_cipher,
            session_id: *session_id32,
        })
    }

    pub fn update_keys(
        &mut self,
        send_key32: &[u8; 32],
        recv_key32: &[u8; 32],
    ) -> Result<(), CryptoError> {
        self.send_cipher =
            ChaCha20Poly1305::new_from_slice(send_key32).map_err(|_| CryptoError::AeadAuthFailed)?;
        self.recv_cipher =
            ChaCha20Poly1305::new_from_slice(recv_key32).map_err(|_| CryptoError::AeadAuthFailed)?;
        Ok(())
    }

    pub fn seal_frame(
        &self,
        frame_type: u8,
        counter: u64,
        plaintext: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        aead_seal_frame_with_cipher(&self.send_cipher, &self.session_id, frame_type, counter, plaintext)
    }

    pub fn open_frame(
        &self,
        expected_counter: u64,
        packet: &[u8],
    ) -> Result<(u8, Vec<u8>), CryptoError> {
        aead_open_frame_with_cipher(&self.recv_cipher, &self.session_id, expected_counter, packet)
    }
}

/// RFC 2104 HMAC-SHA256 (32 bytes).
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC-SHA256 accepts any key size");
    mac.update(data);
    mac.finalize().into_bytes().into()
}

/// RFC 5869 §2.2 HKDF-SHA256 Extract. Empty `salt` defaults to 32 zero bytes.
pub fn hkdf_sha256_extract(salt: &[u8], ikm: &[u8]) -> [u8; 32] {
    let eff_salt = if salt.is_empty() { None } else { Some(salt) };
    let (prk, _) = Hkdf::<Sha256>::extract(eff_salt, ikm);
    prk.into()
}

/// RFC 5869 §2.3 HKDF-SHA256 Expand.
pub fn hkdf_sha256_expand(prk: &[u8], info: &[u8], out_len: usize) -> Result<Vec<u8>, CryptoError> {
    if prk.len() < 32 || out_len == 0 || out_len > 255 * 32 {
        return Err(CryptoError::HkdfFailed);
    }
    let hk = Hkdf::<Sha256>::from_prk(prk).map_err(|_| CryptoError::HkdfFailed)?;
    let mut okm = vec![0u8; out_len];
    hk.expand(info, &mut okm)
        .map_err(|_| CryptoError::HkdfFailed)?;
    Ok(okm)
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

/// Byte-for-byte compatible with Kotlin `HkdfSha256.computeIdentitySafetyNumber`.
/// Role-symmetric 16-digit persistent Identity Safety Number (`"XXXX · XXXX · XXXX · XXXX"`).
pub fn compute_identity_safety_number(
    local_pub32: &[u8],
    peer_pub32: &[u8],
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
    let (k1, k2) = if local_pub32 <= peer_pub32 {
        (local_pub32, peer_pub32)
    } else {
        (peer_pub32, local_pub32)
    };
    let mut hasher = Sha256::new();
    hasher.update(IDENTITY_SAFETY_NUMBER_TAG);
    hasher.update(k1);
    hasher.update(k2);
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

pub type HybridSessionKeys = ([u8; 32], [u8; 32], [u8; 32]);

/// Hybrid X25519 + ML-KEM-768 HKDF-SHA256 session key derivation for the standalone daemon.
pub fn derive_hybrid_session_keys(
    x25519_ss: &[u8; 32],
    pqc_ss: &[u8; 32],
    salt: &[u8],
    info: &[u8],
) -> Result<HybridSessionKeys, CryptoError> {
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

/// Generates a fresh Ed25519 identity as `(seed32, pub32)` raw bytes for FFI/JNI.
pub fn ed25519_keygen_raw() -> ([u8; 32], [u8; 32]) {
    let sk = SigningKey::generate(&mut OsRng);
    let seed = sk.to_bytes();
    let pk = sk.verifying_key().to_bytes();
    (seed, pk)
}

/// Derives the 32-byte RFC 8032 Ed25519 public key from a 32-byte secret seed.
pub fn ed25519_public_from_seed(seed32: &[u8; 32]) -> [u8; 32] {
    let sk = SigningKey::from_bytes(seed32);
    sk.verifying_key().to_bytes()
}

/// Signs `message` using a 32-byte RFC 8032 Ed25519 secret seed.
pub fn ed25519_sign_raw(seed32: &[u8; 32], message: &[u8]) -> [u8; 64] {
    let sk = SigningKey::from_bytes(seed32);
    sk.sign(message).to_bytes()
}

/// Generates an ephemeral RFC 7748 X25519 keypair as `(scalar32, pub32)` raw bytes.
pub fn x25519_keygen_raw() -> ([u8; 32], [u8; 32]) {
    let secret = x25519_dalek::StaticSecret::random_from_rng(OsRng);
    let public = X25519PublicKey::from(&secret);
    let scalar = secret.to_bytes();
    (scalar, public.to_bytes())
}

/// Derives the 32-byte X25519 public u-coordinate from a 32-byte private scalar.
pub fn x25519_public_from_scalar(scalar32: &[u8; 32]) -> [u8; 32] {
    let secret = x25519_dalek::StaticSecret::from(*scalar32);
    X25519PublicKey::from(&secret).to_bytes()
}

/// Performs RFC 7748 X25519 Diffie-Hellman and rejects all-zero / low-order shared secrets.
pub fn x25519_diffie_hellman_raw(
    scalar32: &[u8; 32],
    peer_pub32: &[u8; 32],
) -> Result<[u8; 32], CryptoError> {
    let secret = x25519_dalek::StaticSecret::from(*scalar32);
    let peer_pub = X25519PublicKey::from(*peer_pub32);
    let shared = secret.diffie_hellman(&peer_pub);
    let bytes = shared.to_bytes();
    if bytes.iter().all(|&b| b == 0) {
        return Err(CryptoError::AeadAuthFailed);
    }
    Ok(bytes)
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

pub const ZERO_RTT_TICKET_AAD: &[u8] = b"ec0-0rtt-ticket-v1";
pub const ZERO_RTT_TICKET_WIRE_LEN: usize = 12 + 92 + 16; // 12B nonce + 92B payload + 16B Poly1305 tag

/// Decrypted 0-RTT session resumption payload (zeroized on drop).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZeroRttTicketPayload {
    pub ticket_id: [u8; 16],
    pub peer_id_hash: [u8; 32],
    pub epoch: u32,
    pub expires_at_ms: u64,
    pub resume_psk: [u8; 32],
}

impl Drop for ZeroRttTicketPayload {
    fn drop(&mut self) {
        self.resume_psk.zeroize();
    }
}

/// Bounded single-use anti-replay cache for 0-RTT session resumption tickets.
pub struct ZeroRttReplayCache {
    seen: std::collections::HashMap<[u8; 16], u64>,
    max_entries: usize,
}

impl ZeroRttReplayCache {
    pub fn new(max_entries: usize) -> Self {
        Self {
            seen: std::collections::HashMap::new(),
            max_entries: max_entries.max(16),
        }
    }

    pub fn prune_expired(&mut self, now_ms: u64) {
        self.seen.retain(|_, exp| *exp > now_ms);
    }

    /// Returns `true` if `ticket_id` has not been consumed yet and records it until `expires_at_ms`.
    ///
    /// Security invariant (fail-closed anti-replay): if the cache is completely filled with
    /// unexpired entries after pruning, new 0-RTT tickets are REJECTED (forcing fallback to a
    /// full 1-RTT PQC handshake) rather than evicting an unexpired ticket and opening a replay window.
    pub fn check_and_record(&mut self, ticket_id: [u8; 16], expires_at_ms: u64, now_ms: u64) -> bool {
        self.prune_expired(now_ms);
        if expires_at_ms <= now_ms {
            return false;
        }
        if self.seen.contains_key(&ticket_id) {
            return false;
        }
        if self.seen.len() >= self.max_entries {
            return false;
        }
        self.seen.insert(ticket_id, expires_at_ms);
        true
    }
}

/// Seals a 0-RTT resumption ticket with ChaCha20-Poly1305 (`nonce12 || ciphertext || tag16`).
pub fn seal_zero_rtt_ticket(
    issuer_secret32: &[u8; 32],
    peer_device_id: &str,
    epoch: u32,
    expires_at_ms: u64,
    resume_psk: &[u8; 32],
) -> Result<(Vec<u8>, [u8; 16]), CryptoError> {
    let mut ticket_id = [0u8; 16];
    OsRng.fill_bytes(&mut ticket_id);
    let mut nonce = [0u8; 12];
    OsRng.fill_bytes(&mut nonce);

    let peer_hash = sha256_digest(peer_device_id.trim().to_ascii_lowercase().as_bytes());
    let mut full_plain = Vec::with_capacity(92);
    full_plain.extend_from_slice(&ticket_id);
    full_plain.extend_from_slice(&peer_hash);
    full_plain.extend_from_slice(&epoch.to_be_bytes());
    full_plain.extend_from_slice(&expires_at_ms.to_be_bytes());
    full_plain.extend_from_slice(resume_psk);

    let ct = aead_encrypt_raw(issuer_secret32, &nonce, ZERO_RTT_TICKET_AAD, &full_plain)?;
    full_plain.zeroize();

    let mut wire = Vec::with_capacity(12 + ct.len());
    wire.extend_from_slice(&nonce);
    wire.extend_from_slice(&ct);
    Ok((wire, ticket_id))
}

/// Authenticates, validates expiry + peer identity, and enforces single-use anti-replay for a 0-RTT ticket.
pub fn open_zero_rtt_ticket(
    issuer_secret32: &[u8; 32],
    wire_ticket: &[u8],
    expected_peer_device_id: &str,
    now_ms: u64,
    replay_cache: &mut ZeroRttReplayCache,
) -> Result<ZeroRttTicketPayload, CryptoError> {
    if wire_ticket.len() != ZERO_RTT_TICKET_WIRE_LEN {
        return Err(CryptoError::InvalidLength {
            expected: ZERO_RTT_TICKET_WIRE_LEN,
            actual: wire_ticket.len(),
        });
    }
    let nonce = &wire_ticket[0..12];
    let ct = &wire_ticket[12..];
    let mut plain = aead_decrypt_raw(issuer_secret32, nonce, ZERO_RTT_TICKET_AAD, ct)?;
    if plain.len() != 92 {
        plain.zeroize();
        return Err(CryptoError::AeadAuthFailed);
    }

    let mut ticket_id = [0u8; 16];
    ticket_id.copy_from_slice(&plain[0..16]);
    let mut peer_id_hash = [0u8; 32];
    peer_id_hash.copy_from_slice(&plain[16..48]);
    let epoch = u32::from_be_bytes([plain[48], plain[49], plain[50], plain[51]]);
    let expires_at_ms = u64::from_be_bytes([
        plain[52], plain[53], plain[54], plain[55], plain[56], plain[57], plain[58], plain[59],
    ]);
    let mut resume_psk = [0u8; 32];
    resume_psk.copy_from_slice(&plain[60..92]);
    plain.zeroize();

    let expected_hash = sha256_digest(expected_peer_device_id.trim().to_ascii_lowercase().as_bytes());
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= peer_id_hash[i] ^ expected_hash[i];
    }
    if diff != 0 || now_ms >= expires_at_ms {
        resume_psk.zeroize();
        return Err(CryptoError::AeadAuthFailed);
    }
    if !replay_cache.check_and_record(ticket_id, expires_at_ms, now_ms) {
        resume_psk.zeroize();
        return Err(CryptoError::AeadAuthFailed);
    }

    Ok(ZeroRttTicketPayload {
        ticket_id,
        peer_id_hash,
        epoch,
        expires_at_ms,
        resume_psk,
    })
}

/// Derives a dedicated 32-byte 0-RTT early-data ChaCha20-Poly1305 key via HKDF-SHA256.
pub fn derive_zero_rtt_early_key(
    resume_psk: &[u8; 32],
    ticket_id: &[u8; 16],
    context_info: &[u8],
) -> Result<[u8; 32], CryptoError> {
    let hk = Hkdf::<Sha256>::new(Some(ticket_id), resume_psk);
    let mut key = [0u8; 32];
    hk.expand(context_info, &mut key)
        .map_err(|_| CryptoError::HkdfFailed)?;
    Ok(key)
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
    fn zero_rtt_ticket_seals_opens_and_blocks_replays_and_expiry() {
        let secret = [0x33u8; 32];
        let psk = [0x7Au8; 32];
        let mut cache = ZeroRttReplayCache::new(64);

        let (ticket, tid) = seal_zero_rtt_ticket(&secret, "Pixel-9-Pro", 7, 10_000, &psk).unwrap();

        // Wrong peer rejected without consuming ticket
        assert!(open_zero_rtt_ticket(&secret, &ticket, "Other-Phone", 5_000, &mut cache).is_err());

        // Expired timestamp rejected
        assert!(open_zero_rtt_ticket(&secret, &ticket, "pixel-9-pro", 10_000, &mut cache).is_err());

        // Valid first open succeeds
        let opened = open_zero_rtt_ticket(&secret, &ticket, "pixel-9-pro", 5_000, &mut cache).unwrap();
        assert_eq!(opened.ticket_id, tid);
        assert_eq!(opened.epoch, 7);
        assert_eq!(opened.resume_psk, psk);

        // Immediate replay MUST fail
        assert!(open_zero_rtt_ticket(&secret, &ticket, "pixel-9-pro", 5_001, &mut cache).is_err());

        // Early-data key derivation is deterministic
        let ek1 = derive_zero_rtt_early_key(&opened.resume_psk, &opened.ticket_id, b"ec0-early-v1").unwrap();
        let ek2 = derive_zero_rtt_early_key(&psk, &tid, b"ec0-early-v1").unwrap();
        assert_eq!(ek1, ek2);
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

    #[test]
    fn ed25519_and_x25519_raw_ffi_primitives_work_and_reject_low_order_points() {
        let (seed, pub_key) = ed25519_keygen_raw();
        assert_eq!(ed25519_public_from_seed(&seed), pub_key);
        let msg = b"ec0-android-rust-ed25519-verify";
        let sig = ed25519_sign_raw(&seed, msg);
        assert!(verify_ed25519_signature(&pub_key, msg, &sig).is_ok());
        let mut bad_sig = sig;
        bad_sig[0] ^= 0x80;
        assert!(verify_ed25519_signature(&pub_key, msg, &bad_sig).is_err());

        let (sa, pa) = x25519_keygen_raw();
        let (sb, pb) = x25519_keygen_raw();
        assert_eq!(x25519_public_from_scalar(&sa), pa);
        let z1 = x25519_diffie_hellman_raw(&sa, &pb).expect("dh a->b");
        let z2 = x25519_diffie_hellman_raw(&sb, &pa).expect("dh b->a");
        assert_eq!(z1, z2);
        // All-zero low-order Curve25519 point MUST be rejected
        assert!(x25519_diffie_hellman_raw(&sa, &[0u8; 32]).is_err());
    }

    #[test]
    fn property_fused_aead_frame_and_cached_session_invariants() {
        let iters: usize = std::env::var("EC0_FUZZ_ITERS")
            .ok()
            .and_then(|v| v.parse().ok())
            .unwrap_or(500);
        let mut seed = 0xAEAD_F00D_2026_0001u64;
        let send_key = [0x3Au8; 32];
        let recv_key = [0x9Cu8; 32];
        let sid = [0x55u8; 32];

        let mut initiator = CachedAeadSession::new(&send_key, &recv_key, &sid).unwrap();
        let mut responder = CachedAeadSession::new(&recv_key, &send_key, &sid).unwrap();

        // Invariant: counter=0 accepts ONLY FRAME_AUTH_CONFIRM (0x01)
        assert!(initiator.seal_frame(FRAME_ENVELOPE_JSON, 0, b"bad").is_err());
        assert!(initiator.seal_frame(FRAME_AUTH_CONFIRM, 1, b"bad").is_err());
        let auth_pkt = initiator.seal_frame(FRAME_AUTH_CONFIRM, 0, b"auth").unwrap();
        let (ft, pt) = responder.open_frame(0, &auth_pkt).unwrap();
        assert_eq!(ft, FRAME_AUTH_CONFIRM);
        assert_eq!(pt, b"auth");

        let app_types = [FRAME_ENVELOPE_JSON, FRAME_BULK_CHUNK, FRAME_KEY_UPDATE];
        for i in 1..=(iters as u64) {
            let len = (next_u64(&mut seed) as usize) % 1024;
            let mut msg = vec![0u8; len];
            for b in &mut msg {
                *b = (next_u64(&mut seed) & 0xFF) as u8;
            }
            let ftype = app_types[(i as usize) % app_types.len()];
            let pkt = initiator.seal_frame(ftype, i, &msg).unwrap();
            assert_eq!(pkt.len(), AEAD_HEADER_BYTES + len + AEAD_TAG_BYTES);

            // Stateless fused API MUST produce byte-identical packet
            let stateless_pkt = aead_seal_frame(&send_key, &sid, ftype, i, &msg).unwrap();
            if i <= 32 {
                // Before first key rotation
                assert_eq!(pkt, stateless_pkt);
            }

            // Counter mismatch MUST fail
            assert!(responder.open_frame(i + 1, &pkt).is_err());

            // Random 1-bit tamper anywhere in header/counter/ciphertext/tag MUST fail
            let mut tampered = pkt.clone();
            let bit_pos = (next_u64(&mut seed) as usize) % (tampered.len() * 8);
            tampered[bit_pos / 8] ^= 1u8 << (bit_pos % 8);
            assert!(responder.open_frame(i, &tampered).is_err());

            // Valid open MUST recover exact frameType and plaintext
            let (out_type, out_pt) = responder.open_frame(i, &pkt).unwrap();
            assert_eq!(out_type, ftype);
            assert_eq!(out_pt, msg);

            // Rekey rotation at i == 32 proves forward secrecy
            if i == 32 {
                let next_s = sha256_digest(&send_key);
                let next_r = sha256_digest(&recv_key);
                initiator.update_keys(&next_s, &next_r).unwrap();
                responder.update_keys(&next_r, &next_s).unwrap();
                // Old packet can no longer open under rotated key even with matching counter
                assert!(responder.open_frame(i, &pkt).is_err());
            }
        }
    }

    #[test]
    fn property_zero_rtt_replay_cache_fails_closed_under_flood() {
        // Counterexample #3 proof: flooding cache with max_entries unexpired tickets
        // MUST NOT evict an unexpired victim ticket to allow replay!
        let secret = [0x44u8; 32];
        let psk = [0x88u8; 32];
        let mut cache = ZeroRttReplayCache::new(16);

        let (victim_ticket, _) = seal_zero_rtt_ticket(&secret, "Victim-Phone", 1, 60_000, &psk).unwrap();
        assert!(open_zero_rtt_ticket(&secret, &victim_ticket, "Victim-Phone", 1_000, &mut cache).is_ok());

        // Fill remaining 15 slots with distinct unexpired tickets
        for i in 0..15u32 {
            let (t, _) = seal_zero_rtt_ticket(&secret, "Flooder", i + 2, 60_000 + i as u64, &psk).unwrap();
            assert!(open_zero_rtt_ticket(&secret, &t, "Flooder", 1_000, &mut cache).is_ok());
        }

        // Cache is now full of unexpired entries: additional ticket MUST fail closed!
        let (overflow_ticket, _) = seal_zero_rtt_ticket(&secret, "Flooder", 99, 90_000, &psk).unwrap();
        assert!(open_zero_rtt_ticket(&secret, &overflow_ticket, "Flooder", 1_000, &mut cache).is_err());

        // Victim ticket MUST STILL BE REJECTED on replay (was NOT evicted!)
        assert!(open_zero_rtt_ticket(&secret, &victim_ticket, "Victim-Phone", 2_000, &mut cache).is_err());

        // Once expired tickets pass now_ms, cache prunes and accepts fresh tickets again
        let (fresh_ticket, _) = seal_zero_rtt_ticket(&secret, "Victim-Phone", 100, 150_000, &psk).unwrap();
        assert!(open_zero_rtt_ticket(&secret, &fresh_ticket, "Victim-Phone", 100_000, &mut cache).is_ok());
    }

    #[test]
    fn property_hkdf_and_identity_safety_number_invariants() {
        let mut seed = 0x1D5A_F370_9988_7766u64;
        for _ in 0..200 {
            let mut a = [0u8; 32];
            let mut b = [0u8; 32];
            for i in 0..32 {
                a[i] = (next_u64(&mut seed) & 0xFF) as u8;
                b[i] = (next_u64(&mut seed) & 0xFF) as u8;
            }
            // Role symmetry: compute_identity_safety_number(a, b) == compute_identity_safety_number(b, a)
            let s1 = compute_identity_safety_number(&a, &b).unwrap();
            let s2 = compute_identity_safety_number(&b, &a).unwrap();
            assert_eq!(s1, s2);
            assert_eq!(s1.split(" · ").count(), 4);

            // HKDF extract + expand determinism and length precision
            let prk_empty = hkdf_sha256_extract(&[], &a);
            let prk_zeros = hkdf_sha256_extract(&[0u8; 32], &a);
            assert_eq!(prk_empty, prk_zeros);
            let okm = hkdf_sha256_expand(&prk_empty, &b, 96).unwrap();
            assert_eq!(okm.len(), 96);
            assert_eq!(okm, hkdf_sha256_expand(&prk_zeros, &b, 96).unwrap());
        }
        assert!(hkdf_sha256_expand(&[0u8; 16], b"info", 32).is_err());
        assert!(hkdf_sha256_expand(&[0u8; 32], b"info", 0).is_err());
    }
}
