//! `ec0-crypto`: Pure-Rust Post-Quantum & Authenticated Cryptography
//! - Hybrid NIST FIPS 203 ML-KEM-768 + X25519 key encapsulation & exchange
//! - Ed25519 mutual peer identity pinning & 16-digit Safety Numbers
//! - Zero-copy ChaCha20-Poly1305 AEAD transport framing with HKDF-SHA256 forward-secret key ratcheting
//! - Single-use Ed25519 biometric desktop unlock challenge/response verifier
//! - Atomic peer pinning store

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use fips203::ml_kem_768;
use fips203::traits::{Decaps, Encaps, KeyGen, SerDes};
use hkdf::Hkdf;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop};

pub const HKDF_INFO_SESSION_INIT: &[u8] = b"ec0-v2-pq-hybrid-session-key";
pub const HKDF_INFO_RATCHET: &[u8] = b"ec0-v2-pq-ratchet-step";
pub const RATCHET_EVERY_FRAMES: u64 = 1024;
pub const MAX_AEAD_FRAME_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Error)]
pub enum CryptoError {
    #[error("ML-KEM-768 error: {0}")]
    MlKem(String),
    #[error("Invalid key length or encoding: {0}")]
    InvalidKey(String),
    #[error("Signature verification failed")]
    InvalidSignature,
    #[error("AEAD encryption/decryption failed")]
    AeadFailure,
    #[error("Frame replay or out-of-order nonce detected (seq={0})")]
    ReplayDetected(u64),
    #[error("Frame size exceeds limit ({0} > {1})")]
    FrameTooLarge(usize, usize),
    #[error("Biometric challenge expired, unknown, or already consumed")]
    InvalidBiometricChallenge,
    #[error("IO error: {0}")]
    Io(#[from] std::io::Error),
    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Clone)]
pub struct DeviceIdentity {
    pub device_id: String,
    pub alias: String,
    signing_key: SigningKey,
}

impl DeviceIdentity {
    pub fn generate(alias: impl Into<String>) -> Self {
        let signing_key = SigningKey::generate(&mut OsRng);
        let pub_bytes = signing_key.verifying_key().to_bytes();
        let fp = Sha256::digest(pub_bytes);
        let device_id = format!("ec0-{}", hex::encode(&fp[..8]));
        Self {
            device_id,
            alias: alias.into(),
            signing_key,
        }
    }

    pub fn from_seed(device_id: String, alias: String, seed: [u8; 32]) -> Self {
        let signing_key = SigningKey::from_bytes(&seed);
        Self {
            device_id,
            alias,
            signing_key,
        }
    }

    pub fn public_key_bytes(&self) -> [u8; 32] {
        self.signing_key.verifying_key().to_bytes()
    }

    pub fn public_key_b64(&self) -> String {
        B64.encode(self.public_key_bytes())
    }

    pub fn seed_bytes(&self) -> [u8; 32] {
        self.signing_key.to_bytes()
    }

    pub fn sign(&self, message: &[u8]) -> [u8; 64] {
        self.signing_key.sign(message).to_bytes()
    }

    pub fn verify_peer(
        peer_pub_key: &[u8; 32],
        message: &[u8],
        sig_bytes: &[u8; 64],
    ) -> Result<(), CryptoError> {
        let vk = VerifyingKey::from_bytes(peer_pub_key)
            .map_err(|e| CryptoError::InvalidKey(e.to_string()))?;
        let sig = Signature::from_bytes(sig_bytes);
        vk.verify(message, &sig)
            .map_err(|_| CryptoError::InvalidSignature)
    }

    pub fn safety_number(pub_a: &[u8; 32], pub_b: &[u8; 32]) -> String {
        let (first, second) = if pub_a <= pub_b { (pub_a, pub_b) } else { (pub_b, pub_a) };
        let mut hasher = Sha256::new();
        hasher.update(b"ec0-safety-number-v1");
        hasher.update(first);
        hasher.update(second);
        let digest = hasher.finalize();

        let mut groups = Vec::with_capacity(4);
        for chunk in digest[..16].chunks_exact(4) {
            let val = u32::from_be_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]) % 10_000;
            groups.push(format!("{val:04}"));
        }
        groups.join(" ")
    }
}

#[derive(Zeroize, ZeroizeOnDrop)]
pub struct HybridSessionSecret {
    pub tx_key: [u8; 32],
    pub rx_key: [u8; 32],
    pub ratchet_chain_key: [u8; 32],
    pub transcript_hash: [u8; 32],
}

pub struct HybridHandshakeInitiator {
    ml_kem_dk: ml_kem_768::DecapsKey,
    pub ml_kem_ek_bytes: Vec<u8>,
    x25519_secret: x25519_dalek::StaticSecret,
    pub x25519_pub_bytes: [u8; 32],
    pub nonce: [u8; 16],
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HandshakeClientHello {
    pub device_id: String,
    pub ml_kem_ek_b64: String,
    pub x25519_pub_b64: String,
    pub nonce_b64: String,
    pub ed25519_pub_b64: String,
    pub signature_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HandshakeServerHello {
    pub device_id: String,
    pub ml_kem_ct_b64: String,
    pub x25519_pub_b64: String,
    pub nonce_b64: String,
    pub ed25519_pub_b64: String,
    pub signature_b64: String,
}

impl HybridHandshakeInitiator {
    pub fn start(identity: &DeviceIdentity) -> Result<(Self, HandshakeClientHello), CryptoError> {
        let (ek, dk) = ml_kem_768::KG::try_keygen()
            .map_err(|e| CryptoError::MlKem(format!("{e:?}")))?;
        let ml_kem_ek_bytes = ek.into_bytes().to_vec();

        let x25519_secret = x25519_dalek::StaticSecret::random_from_rng(OsRng);
        let x25519_pub_bytes = x25519_dalek::PublicKey::from(&x25519_secret).to_bytes();

        let mut nonce = [0u8; 16];
        OsRng.fill_bytes(&mut nonce);

        let mut sig_input = Vec::with_capacity(ml_kem_ek_bytes.len() + 48);
        sig_input.extend_from_slice(&ml_kem_ek_bytes);
        sig_input.extend_from_slice(&x25519_pub_bytes);
        sig_input.extend_from_slice(&nonce);
        let sig = identity.sign(&sig_input);

        let hello = HandshakeClientHello {
            device_id: identity.device_id.clone(),
            ml_kem_ek_b64: B64.encode(&ml_kem_ek_bytes),
            x25519_pub_b64: B64.encode(x25519_pub_bytes),
            nonce_b64: B64.encode(nonce),
            ed25519_pub_b64: identity.public_key_b64(),
            signature_b64: B64.encode(sig),
        };

        Ok((
            Self {
                ml_kem_dk: dk,
                ml_kem_ek_bytes,
                x25519_secret,
                x25519_pub_bytes,
                nonce,
            },
            hello,
        ))
    }

    pub fn finish(
        self,
        server_hello: &HandshakeServerHello,
        pinned_peer_pub: Option<&[u8; 32]>,
    ) -> Result<HybridSessionSecret, CryptoError> {
        let ct_bytes = B64
            .decode(&server_hello.ml_kem_ct_b64)
            .map_err(|e| CryptoError::InvalidKey(e.to_string()))?;
        let srv_x25519: [u8; 32] = B64
            .decode(&server_hello.x25519_pub_b64)
            .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
            .try_into()
            .map_err(|_| CryptoError::InvalidKey("x25519 key length != 32".into()))?;
        let srv_nonce: [u8; 16] = B64
            .decode(&server_hello.nonce_b64)
            .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
            .try_into()
            .map_err(|_| CryptoError::InvalidKey("nonce length != 16".into()))?;
        let srv_ed25519: [u8; 32] = B64
            .decode(&server_hello.ed25519_pub_b64)
            .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
            .try_into()
            .map_err(|_| CryptoError::InvalidKey("ed25519 key length != 32".into()))?;
        let srv_sig: [u8; 64] = B64
            .decode(&server_hello.signature_b64)
            .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
            .try_into()
            .map_err(|_| CryptoError::InvalidKey("signature length != 64".into()))?;

        if let Some(expected) = pinned_peer_pub {
            if expected != &srv_ed25519 {
                return Err(CryptoError::InvalidSignature);
            }
        }

        let mut sig_input = Vec::with_capacity(ct_bytes.len() + 64);
        sig_input.extend_from_slice(&ct_bytes);
        sig_input.extend_from_slice(&srv_x25519);
        sig_input.extend_from_slice(&srv_nonce);
        sig_input.extend_from_slice(&self.nonce);
        DeviceIdentity::verify_peer(&srv_ed25519, &sig_input, &srv_sig)?;

        let ct_arr: [u8; ml_kem_768::CT_LEN] = ct_bytes
            .as_slice()
            .try_into()
            .map_err(|_| CryptoError::MlKem("invalid ML-KEM-768 ciphertext size".into()))?;
        let ct = ml_kem_768::CipherText::try_from_bytes(ct_arr)
            .map_err(|e| CryptoError::MlKem(format!("{e:?}")))?;
        let pq_shared = self
            .ml_kem_dk
            .try_decaps(&ct)
            .map_err(|e| CryptoError::MlKem(format!("{e:?}")))?;

        let classical_shared = self
            .x25519_secret
            .diffie_hellman(&x25519_dalek::PublicKey::from(srv_x25519));

        derive_hybrid_keys(
            &pq_shared.into_bytes(),
            classical_shared.as_bytes(),
            &self.ml_kem_ek_bytes,
            &ct_bytes,
            &self.x25519_pub_bytes,
            &srv_x25519,
            &self.nonce,
            &srv_nonce,
            true,
        )
    }
}

pub fn respond_hybrid_handshake(
    identity: &DeviceIdentity,
    client_hello: &HandshakeClientHello,
    pinned_peer_pub: Option<&[u8; 32]>,
) -> Result<(HandshakeServerHello, HybridSessionSecret), CryptoError> {
    let ek_bytes = B64
        .decode(&client_hello.ml_kem_ek_b64)
        .map_err(|e| CryptoError::InvalidKey(e.to_string()))?;
    let cli_x25519: [u8; 32] = B64
        .decode(&client_hello.x25519_pub_b64)
        .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
        .try_into()
        .map_err(|_| CryptoError::InvalidKey("x25519 key length != 32".into()))?;
    let cli_nonce: [u8; 16] = B64
        .decode(&client_hello.nonce_b64)
        .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
        .try_into()
        .map_err(|_| CryptoError::InvalidKey("nonce length != 16".into()))?;
    let cli_ed25519: [u8; 32] = B64
        .decode(&client_hello.ed25519_pub_b64)
        .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
        .try_into()
        .map_err(|_| CryptoError::InvalidKey("ed25519 key length != 32".into()))?;
    let cli_sig: [u8; 64] = B64
        .decode(&client_hello.signature_b64)
        .map_err(|e| CryptoError::InvalidKey(e.to_string()))?
        .try_into()
        .map_err(|_| CryptoError::InvalidKey("signature length != 64".into()))?;

    if let Some(expected) = pinned_peer_pub {
        if expected != &cli_ed25519 {
            return Err(CryptoError::InvalidSignature);
        }
    }

    let mut verify_input = Vec::with_capacity(ek_bytes.len() + 48);
    verify_input.extend_from_slice(&ek_bytes);
    verify_input.extend_from_slice(&cli_x25519);
    verify_input.extend_from_slice(&cli_nonce);
    DeviceIdentity::verify_peer(&cli_ed25519, &verify_input, &cli_sig)?;

    let ek_arr: [u8; ml_kem_768::EK_LEN] = ek_bytes
        .as_slice()
        .try_into()
        .map_err(|_| CryptoError::MlKem("invalid ML-KEM-768 encapsulation key size".into()))?;
    let ek = ml_kem_768::EncapsKey::try_from_bytes(ek_arr)
        .map_err(|e| CryptoError::MlKem(format!("{e:?}")))?;
    let (pq_shared, ct) = ek
        .try_encaps()
        .map_err(|e| CryptoError::MlKem(format!("{e:?}")))?;
    let ct_bytes = ct.into_bytes().to_vec();

    let srv_secret = x25519_dalek::StaticSecret::random_from_rng(OsRng);
    let srv_x25519 = x25519_dalek::PublicKey::from(&srv_secret).to_bytes();
    let classical_shared = srv_secret.diffie_hellman(&x25519_dalek::PublicKey::from(cli_x25519));

    let mut srv_nonce = [0u8; 16];
    OsRng.fill_bytes(&mut srv_nonce);

    let mut sig_input = Vec::with_capacity(ct_bytes.len() + 64);
    sig_input.extend_from_slice(&ct_bytes);
    sig_input.extend_from_slice(&srv_x25519);
    sig_input.extend_from_slice(&srv_nonce);
    sig_input.extend_from_slice(&cli_nonce);
    let srv_sig = identity.sign(&sig_input);

    let server_hello = HandshakeServerHello {
        device_id: identity.device_id.clone(),
        ml_kem_ct_b64: B64.encode(&ct_bytes),
        x25519_pub_b64: B64.encode(srv_x25519),
        nonce_b64: B64.encode(srv_nonce),
        ed25519_pub_b64: identity.public_key_b64(),
        signature_b64: B64.encode(srv_sig),
    };

    let secret = derive_hybrid_keys(
        &pq_shared.into_bytes(),
        classical_shared.as_bytes(),
        &ek_bytes,
        &ct_bytes,
        &cli_x25519,
        &srv_x25519,
        &cli_nonce,
        &srv_nonce,
        false,
    )?;

    Ok((server_hello, secret))
}

#[allow(clippy::too_many_arguments)]
fn derive_hybrid_keys(
    pq_ss: &[u8],
    x25519_ss: &[u8],
    ek: &[u8],
    ct: &[u8],
    cli_x: &[u8; 32],
    srv_x: &[u8; 32],
    cli_nonce: &[u8; 16],
    srv_nonce: &[u8; 16],
    is_initiator: bool,
) -> Result<HybridSessionSecret, CryptoError> {
    let mut th = Sha256::new();
    th.update(b"ec0-hybrid-transcript-v2");
    th.update(ek);
    th.update(ct);
    th.update(cli_x);
    th.update(srv_x);
    th.update(cli_nonce);
    th.update(srv_nonce);
    let transcript_hash: [u8; 32] = th.finalize().into();

    let mut ikm = Vec::with_capacity(pq_ss.len() + x25519_ss.len());
    ikm.extend_from_slice(pq_ss);
    ikm.extend_from_slice(x25519_ss);

    let hk = Hkdf::<Sha256>::new(Some(&transcript_hash), &ikm);
    let mut okm = [0u8; 96];
    hk.expand(HKDF_INFO_SESSION_INIT, &mut okm)
        .map_err(|_| CryptoError::AeadFailure)?;
    ikm.zeroize();

    let mut key_c2s = [0u8; 32];
    let mut key_s2c = [0u8; 32];
    let mut chain = [0u8; 32];
    key_c2s.copy_from_slice(&okm[0..32]);
    key_s2c.copy_from_slice(&okm[32..64]);
    chain.copy_from_slice(&okm[64..96]);
    okm.zeroize();

    let (tx_key, rx_key) = if is_initiator {
        (key_c2s, key_s2c)
    } else {
        (key_s2c, key_c2s)
    };

    Ok(HybridSessionSecret {
        tx_key,
        rx_key,
        ratchet_chain_key: chain,
        transcript_hash,
    })
}

pub struct AeadSessionChannel {
    tx_cipher: ChaCha20Poly1305,
    rx_cipher: ChaCha20Poly1305,
    tx_key: [u8; 32],
    rx_key: [u8; 32],
    tx_seq: u64,
    rx_seq: u64,
    tx_epoch: u32,
    rx_epoch: u32,
}

impl Drop for AeadSessionChannel {
    fn drop(&mut self) {
        self.tx_key.zeroize();
        self.rx_key.zeroize();
    }
}

impl AeadSessionChannel {
    pub fn new(secret: &HybridSessionSecret) -> Self {
        Self {
            tx_cipher: ChaCha20Poly1305::new((&secret.tx_key).into()),
            rx_cipher: ChaCha20Poly1305::new((&secret.rx_key).into()),
            tx_key: secret.tx_key,
            rx_key: secret.rx_key,
            tx_seq: 0,
            rx_seq: 0,
            tx_epoch: 0,
            rx_epoch: 0,
        }
    }

    pub fn tx_epoch(&self) -> u32 { self.tx_epoch }
    pub fn rx_epoch(&self) -> u32 { self.rx_epoch }

    pub fn seal_frame(&mut self, plaintext: &[u8], aad: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if plaintext.len() > MAX_AEAD_FRAME_BYTES {
            return Err(CryptoError::FrameTooLarge(plaintext.len(), MAX_AEAD_FRAME_BYTES));
        }
        if self.tx_seq > 0 && self.tx_seq % RATCHET_EVERY_FRAMES == 0 {
            self.ratchet_tx()?;
        }
        let seq = self.tx_seq;
        let epoch = self.tx_epoch;
        let mut nonce_bytes = [0u8; 12];
        nonce_bytes[0..4].copy_from_slice(&epoch.to_be_bytes());
        nonce_bytes[4..12].copy_from_slice(&seq.to_be_bytes());
        let nonce = Nonce::from_slice(&nonce_bytes);

        let ct = self
            .tx_cipher
            .encrypt(nonce, Payload { msg: plaintext, aad })
            .map_err(|_| CryptoError::AeadFailure)?;
        self.tx_seq += 1;

        let mut frame = Vec::with_capacity(12 + ct.len());
        frame.extend_from_slice(&epoch.to_be_bytes());
        frame.extend_from_slice(&seq.to_be_bytes());
        frame.extend_from_slice(&ct);
        Ok(frame)
    }

    pub fn open_frame(&mut self, frame: &[u8], aad: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if frame.len() < 12 + 16 {
            return Err(CryptoError::AeadFailure);
        }
        let epoch = u32::from_be_bytes([frame[0], frame[1], frame[2], frame[3]]);
        let seq = u64::from_be_bytes([
            frame[4], frame[5], frame[6], frame[7], frame[8], frame[9], frame[10], frame[11],
        ]);
        if seq < self.rx_seq {
            return Err(CryptoError::ReplayDetected(seq));
        }
        while self.rx_epoch < epoch {
            self.ratchet_rx()?;
        }
        if epoch != self.rx_epoch {
            return Err(CryptoError::ReplayDetected(seq));
        }
        let nonce = Nonce::from_slice(&frame[0..12]);
        let pt = self
            .rx_cipher
            .decrypt(nonce, Payload { msg: &frame[12..], aad })
            .map_err(|_| CryptoError::AeadFailure)?;
        self.rx_seq = seq + 1;
        Ok(pt)
    }

    fn ratchet_tx(&mut self) -> Result<(), CryptoError> {
        self.tx_key = hkdf_ratchet(&self.tx_key, self.tx_epoch + 1)?;
        self.tx_cipher = ChaCha20Poly1305::new((&self.tx_key).into());
        self.tx_epoch += 1;
        Ok(())
    }

    fn ratchet_rx(&mut self) -> Result<(), CryptoError> {
        self.rx_key = hkdf_ratchet(&self.rx_key, self.rx_epoch + 1)?;
        self.rx_cipher = ChaCha20Poly1305::new((&self.rx_key).into());
        self.rx_epoch += 1;
        Ok(())
    }
}

fn hkdf_ratchet(current_key: &[u8; 32], next_epoch: u32) -> Result<[u8; 32], CryptoError> {
    let salt = next_epoch.to_be_bytes();
    let hk = Hkdf::<Sha256>::new(Some(&salt), current_key);
    let mut next_key = [0u8; 32];
    hk.expand(HKDF_INFO_RATCHET, &mut next_key)
        .map_err(|_| CryptoError::AeadFailure)?;
    Ok(next_key)
}

pub struct BiometricUnlockVerifier {
    pending: HashMap<String, (u64, [u8; 32])>,
    consumed: HashSet<String>,
}

impl Default for BiometricUnlockVerifier {
    fn default() -> Self { Self::new() }
}

impl BiometricUnlockVerifier {
    pub fn new() -> Self {
        Self { pending: HashMap::new(), consumed: HashSet::new() }
    }

    pub fn issue_challenge(&mut self, peer_pub: [u8; 32], now_ms: u64, ttl_ms: u64) -> String {
        let mut raw = [0u8; 24];
        OsRng.fill_bytes(&mut raw);
        let challenge = B64.encode(raw);
        self.pending.insert(challenge.clone(), (now_ms + ttl_ms, peer_pub));
        challenge
    }

    pub fn verify_and_consume(
        &mut self,
        challenge: &str,
        sig_b64: &str,
        now_ms: u64,
    ) -> Result<(), CryptoError> {
        if self.consumed.contains(challenge) {
            return Err(CryptoError::InvalidBiometricChallenge);
        }
        let (expires_at, peer_pub) = self
            .pending
            .remove(challenge)
            .ok_or(CryptoError::InvalidBiometricChallenge)?;
        if now_ms > expires_at {
            return Err(CryptoError::InvalidBiometricChallenge);
        }
        let sig: [u8; 64] = B64
            .decode(sig_b64)
            .map_err(|_| CryptoError::InvalidSignature)?
            .try_into()
            .map_err(|_| CryptoError::InvalidSignature)?;
        DeviceIdentity::verify_peer(&peer_pub, challenge.as_bytes(), &sig)?;
        self.consumed.insert(challenge.to_string());
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PinnedPeer {
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub ed25519_pub_b64: String,
    pub safety_number: String,
    pub last_host: Option<String>,
    pub last_port: u16,
    pub paired_at_ms: u64,
    pub pq_verified: bool,
}

#[derive(Debug, Clone)]
pub struct PersistentPeerStore {
    root_dir: PathBuf,
}

impl PersistentPeerStore {
    pub fn new(root_dir: impl Into<PathBuf>) -> Self {
        Self { root_dir: root_dir.into() }
    }

    pub fn peers_path(&self) -> PathBuf {
        self.root_dir.join("pinned_peers.json")
    }

    pub fn has_paired_peers(&self) -> bool {
        self.load_peers().map(|v| !v.is_empty()).unwrap_or(false)
    }

    pub fn load_peers(&self) -> Result<Vec<PinnedPeer>, CryptoError> {
        let p = self.peers_path();
        if !p.exists() {
            return Ok(Vec::new());
        }
        let content = std::fs::read_to_string(p)?;
        if content.trim().is_empty() {
            return Ok(Vec::new());
        }
        Ok(serde_json::from_str(&content)?)
    }

    pub fn save_peers(&self, peers: &[PinnedPeer]) -> Result<(), CryptoError> {
        std::fs::create_dir_all(&self.root_dir)?;
        let target = self.peers_path();
        let tmp = self.root_dir.join("pinned_peers.json.tmp");
        let payload = serde_json::to_string_pretty(peers)?;
        std::fs::write(&tmp, payload)?;
        std::fs::rename(tmp, target)?;
        Ok(())
    }

    pub fn root_dir(&self) -> &Path { &self.root_dir }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hybrid_ml_kem_768_x25519_handshake_and_ratchet() {
        let linux_id = DeviceIdentity::generate("ThinkPad-Linux");
        let phone_id = DeviceIdentity::generate("Pixel-Android");

        let sn_a = DeviceIdentity::safety_number(&linux_id.public_key_bytes(), &phone_id.public_key_bytes());
        let sn_b = DeviceIdentity::safety_number(&phone_id.public_key_bytes(), &linux_id.public_key_bytes());
        assert_eq!(sn_a, sn_b);
        assert_eq!(sn_a.len(), 19);

        let (initiator, cli_hello) = HybridHandshakeInitiator::start(&linux_id).unwrap();
        let (srv_hello, phone_secret) =
            respond_hybrid_handshake(&phone_id, &cli_hello, Some(&linux_id.public_key_bytes())).unwrap();
        let linux_secret = initiator.finish(&srv_hello, Some(&phone_id.public_key_bytes())).unwrap();

        assert_eq!(linux_secret.tx_key, phone_secret.rx_key);
        assert_eq!(linux_secret.rx_key, phone_secret.tx_key);

        let mut linux_ch = AeadSessionChannel::new(&linux_secret);
        let mut phone_ch = AeadSessionChannel::new(&phone_secret);

        for i in 0..1030u64 {
            let msg = format!("continuity-frame-{i}");
            let sealed = linux_ch.seal_frame(msg.as_bytes(), b"aad").unwrap();
            let opened = phone_ch.open_frame(&sealed, b"aad").unwrap();
            assert_eq!(opened, msg.as_bytes());
        }
        assert_eq!(linux_ch.tx_epoch(), 1);
        assert_eq!(phone_ch.rx_epoch(), 1);

        let sealed = linux_ch.seal_frame(b"fresh", b"aad").unwrap();
        let _ = phone_ch.open_frame(&sealed, b"aad").unwrap();
        assert!(matches!(
            phone_ch.open_frame(&sealed, b"aad"),
            Err(CryptoError::ReplayDetected(_))
        ));
    }

    #[test]
    fn biometric_unlock_is_strictly_single_use() {
        let phone = DeviceIdentity::generate("Phone");
        let mut verifier = BiometricUnlockVerifier::new();
        let ch = verifier.issue_challenge(phone.public_key_bytes(), 1_000, 30_000);
        let sig_b64 = B64.encode(phone.sign(ch.as_bytes()));
        verifier.verify_and_consume(&ch, &sig_b64, 2_000).unwrap();
        assert!(verifier.verify_and_consume(&ch, &sig_b64, 2_100).is_err());
    }
}
