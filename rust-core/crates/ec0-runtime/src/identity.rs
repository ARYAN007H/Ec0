//! Persistent Ed25519 identity, peer pinning, QR pairing nonces (120s TTL),
//! and HMAC-SHA256 pairing proofs (zero TOFU by default).

use ec0_crypto::{
    compute_identity_safety_number, ed25519_keygen_raw, ed25519_public_from_seed, hmac_sha256,
    sha256_digest,
};
use rand::{rngs::OsRng, RngCore};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::Zeroize;

pub const QR_NONCE_TTL_MS: u64 = 120_000;
const PAIRING_PROOF_DOMAIN: &[u8] = b"ec0-qr-pair-v2";

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn hex_encode(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

pub fn hex_decode(s: &str) -> Option<Vec<u8>> {
    let clean = s.trim();
    if clean.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(clean.len() / 2);
    let bytes = clean.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let hi = (bytes[i] as char).to_digit(16)?;
        let lo = (bytes[i + 1] as char).to_digit(16)?;
        out.push(((hi << 4) | lo) as u8);
        i += 2;
    }
    Some(out)
}

pub fn b64url_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity((input.len() * 4).div_ceil(3));
    let mut i = 0;
    while i < input.len() {
        let b0 = input[i];
        let b1 = if i + 1 < input.len() { input[i + 1] } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] } else { 0 };
        out.push(TABLE[(b0 >> 2) as usize] as char);
        out.push(TABLE[(((b0 & 0x03) << 4) | (b1 >> 4)) as usize] as char);
        if i + 1 < input.len() {
            out.push(TABLE[(((b1 & 0x0f) << 2) | (b2 >> 6)) as usize] as char);
        }
        if i + 2 < input.len() {
            out.push(TABLE[(b2 & 0x3f) as usize] as char);
        }
        i += 3;
    }
    out
}

pub fn b64url_decode(input: &str) -> Option<Vec<u8>> {
    fn val(b: u8) -> Option<u8> {
        match b {
            b'A'..=b'Z' => Some(b - b'A'),
            b'a'..=b'z' => Some(b - b'a' + 26),
            b'0'..=b'9' => Some(b - b'0' + 52),
            b'-' | b'+' => Some(62),
            b'_' | b'/' => Some(63),
            _ => None,
        }
    }
    let clean: Vec<u8> = input
        .bytes()
        .filter(|&b| b != b'=' && !b.is_ascii_whitespace())
        .collect();
    if clean.len() % 4 == 1 {
        return None;
    }
    let mut out = Vec::with_capacity((clean.len() * 3) / 4);
    let mut i = 0;
    while i < clean.len() {
        let a = val(clean[i])?;
        let b = val(*clean.get(i + 1)?)?;
        out.push((a << 2) | (b >> 4));
        if let Some(&c_raw) = clean.get(i + 2) {
            let c = val(c_raw)?;
            out.push((b << 4) | (c >> 2));
            if let Some(&d_raw) = clean.get(i + 3) {
                let d = val(d_raw)?;
                out.push((c << 6) | d);
            }
        }
        i += 4;
    }
    Some(out)
}

pub fn derive_device_id(pub_key32: &[u8; 32]) -> String {
    hex_encode(&sha256_digest(pub_key32))
}

#[derive(Clone)]
pub struct LocalIdentity {
    pub seed32: [u8; 32],
    pub pub_key32: [u8; 32],
    pub device_id: String,
    pub alias: String,
}

impl Drop for LocalIdentity {
    fn drop(&mut self) {
        self.seed32.zeroize();
    }
}

#[derive(Serialize, Deserialize)]
struct PersistedIdentity {
    seed_hex: String,
    alias: String,
}

impl LocalIdentity {
    pub fn load_or_create(
        data_dir: &Path,
        alias: &str,
        override_seed_hex: Option<&str>,
    ) -> Self {
        if let Some(hex) = override_seed_hex {
            if let Some(bytes) = hex_decode(hex) {
                if bytes.len() == 32 {
                    let mut seed32 = [0u8; 32];
                    seed32.copy_from_slice(&bytes);
                    let pub_key32 = ed25519_public_from_seed(&seed32);
                    let device_id = derive_device_id(&pub_key32);
                    return Self {
                        seed32,
                        pub_key32,
                        device_id,
                        alias: alias.to_string(),
                    };
                }
            }
        }

        let path = data_dir.join("identity.json");
        if let Ok(raw) = std::fs::read_to_string(&path) {
            if let Ok(saved) = serde_json::from_str::<PersistedIdentity>(&raw) {
                if let Some(bytes) = hex_decode(&saved.seed_hex) {
                    if bytes.len() == 32 {
                        let mut seed32 = [0u8; 32];
                        seed32.copy_from_slice(&bytes);
                        let pub_key32 = ed25519_public_from_seed(&seed32);
                        let device_id = derive_device_id(&pub_key32);
                        return Self {
                            seed32,
                            pub_key32,
                            device_id,
                            alias: if alias.is_empty() {
                                saved.alias
                            } else {
                                alias.to_string()
                            },
                        };
                    }
                }
            }
        }

        let (seed32, pub_key32) = ed25519_keygen_raw();
        let device_id = derive_device_id(&pub_key32);
        let id = Self {
            seed32,
            pub_key32,
            device_id,
            alias: alias.to_string(),
        };
        let _ = id.persist(data_dir);
        id
    }

    pub fn persist(&self, data_dir: &Path) -> std::io::Result<()> {
        std::fs::create_dir_all(data_dir)?;
        let path = data_dir.join("identity.json");
        let body = serde_json::to_string_pretty(&PersistedIdentity {
            seed_hex: hex_encode(&self.seed32),
            alias: self.alias.clone(),
        })
        .unwrap_or_default();
        std::fs::write(&path, body)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PinnedPeer {
    pub device_id: String,
    pub alias: String,
    pub pub_key_hex: String,
    pub last_host: Option<String>,
    pub last_port: u16,
    pub safety_number: String,
    pub paired_at_ms: u64,
}

#[derive(Debug, Clone)]
pub struct PendingQrNonce {
    pub nonce16: [u8; 16],
    pub expires_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ParsedQrPair {
    pub device_id: String,
    pub pub_key32: [u8; 32],
    pub nonce16: [u8; 16],
    pub host: String,
    pub port: u16,
    pub alias: String,
}

pub struct PeerStore {
    path: PathBuf,
    peers: HashMap<String, PinnedPeer>,
    active_qr: Option<PendingQrNonce>,
}

impl PeerStore {
    pub fn load(data_dir: &Path) -> Self {
        let path = data_dir.join("peers.json");
        let peers = std::fs::read_to_string(&path)
            .ok()
            .and_then(|s| serde_json::from_str::<Vec<PinnedPeer>>(&s).ok())
            .map(|list| {
                list.into_iter()
                    .map(|p| (p.device_id.clone(), p))
                    .collect::<HashMap<_, _>>()
            })
            .unwrap_or_default();
        Self {
            path,
            peers,
            active_qr: None,
        }
    }

    pub fn save(&self) {
        if let Some(parent) = self.path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let list: Vec<&PinnedPeer> = self.peers.values().collect();
        if let Ok(json) = serde_json::to_string_pretty(&list) {
            let _ = std::fs::write(&self.path, json);
        }
    }

    pub fn list(&self) -> Vec<PinnedPeer> {
        let mut out: Vec<PinnedPeer> = self.peers.values().cloned().collect();
        out.sort_by(|a, b| b.paired_at_ms.cmp(&a.paired_at_ms));
        out
    }

    pub fn get(&self, device_id: &str) -> Option<&PinnedPeer> {
        self.peers.get(device_id)
    }

    pub fn is_pinned_key(&self, device_id: &str, pub_key32: &[u8; 32]) -> bool {
        self.peers
            .get(device_id)
            .map(|p| p.pub_key_hex == hex_encode(pub_key32))
            .unwrap_or(false)
    }

    pub fn commit_pin(
        &mut self,
        local_pub32: &[u8; 32],
        device_id: String,
        alias: String,
        pub_key32: [u8; 32],
        host: Option<String>,
        port: u16,
    ) -> PinnedPeer {
        let safety_number =
            compute_identity_safety_number(local_pub32, &pub_key32).unwrap_or_default();
        let peer = PinnedPeer {
            device_id: device_id.clone(),
            alias,
            pub_key_hex: hex_encode(&pub_key32),
            last_host: host,
            last_port: port,
            safety_number,
            paired_at_ms: now_ms(),
        };
        self.peers.insert(device_id, peer.clone());
        self.save();
        peer
    }

    pub fn revoke(&mut self, device_id: &str) -> bool {
        let removed = self.peers.remove(device_id).is_some();
        if removed {
            self.save();
        }
        removed
    }

    pub fn issue_qr_nonce(&mut self) -> PendingQrNonce {
        let mut nonce16 = [0u8; 16];
        OsRng.fill_bytes(&mut nonce16);
        let q = PendingQrNonce {
            nonce16,
            expires_at_ms: now_ms().saturating_add(QR_NONCE_TTL_MS),
        };
        self.active_qr = Some(q.clone());
        q
    }

    pub fn verify_qr_proof_without_consuming(
        &self,
        ik_pub32: &[u8; 32],
        rk_pub32: &[u8; 32],
        epk_i32: &[u8; 32],
        proof32: &[u8; 32],
    ) -> bool {
        let Some(qr) = &self.active_qr else {
            return false;
        };
        if now_ms() > qr.expires_at_ms {
            return false;
        }
        let expected = compute_pairing_proof(&qr.nonce16, ik_pub32, rk_pub32, epk_i32);
        constant_time_eq32(&expected, proof32)
    }

    pub fn consume_qr_nonce(&mut self) {
        self.active_qr = None;
    }
}

pub fn compute_pairing_proof(
    nonce_qr16: &[u8; 16],
    ik_pub32: &[u8; 32],
    rk_pub32: &[u8; 32],
    epk_i32: &[u8; 32],
) -> [u8; 32] {
    let mut msg = Vec::with_capacity(PAIRING_PROOF_DOMAIN.len() + 96);
    msg.extend_from_slice(PAIRING_PROOF_DOMAIN);
    msg.extend_from_slice(ik_pub32);
    msg.extend_from_slice(rk_pub32);
    msg.extend_from_slice(epk_i32);
    hmac_sha256(nonce_qr16, &msg)
}

pub fn constant_time_eq32(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

pub fn build_qr_pair_uri(
    identity: &LocalIdentity,
    nonce16: &[u8; 16],
    lan_ip: &str,
    port: u16,
) -> String {
    let alias_enc = identity.alias.replace([' ', '&', '='], "_");
    format!(
        "ec0://pair?v=2&id={}&pk={}&n={}&p={}&a={}&ip={}",
        identity.device_id,
        b64url_encode(&identity.pub_key32),
        hex_encode(nonce16),
        port,
        alias_enc,
        lan_ip
    )
}

pub fn parse_qr_pair_uri(uri: &str) -> Result<ParsedQrPair, String> {
    let trimmed = uri.trim();
    let query = trimmed
        .strip_prefix("ec0://pair?")
        .ok_or_else(|| "URI must start with ec0://pair?".to_string())?;

    let mut params: HashMap<&str, &str> = HashMap::new();
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            params.insert(k, v);
        }
    }

    let device_id = params
        .get("id")
        .copied()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "missing id".to_string())?
        .to_string();

    let pk_raw = params.get("pk").copied().ok_or_else(|| "missing pk".to_string())?;
    let pk_bytes = if pk_raw.len() == 64 {
        hex_decode(pk_raw)
    } else {
        b64url_decode(pk_raw)
    }
    .filter(|b| b.len() == 32)
    .ok_or_else(|| "invalid pk".to_string())?;
    let mut pub_key32 = [0u8; 32];
    pub_key32.copy_from_slice(&pk_bytes);

    if derive_device_id(&pub_key32) != device_id {
        return Err("device_id does not match SHA-256(pk)".to_string());
    }

    let nonce_bytes = params
        .get("n")
        .copied()
        .and_then(hex_decode)
        .filter(|b| b.len() == 16)
        .ok_or_else(|| "invalid 16-byte nonce".to_string())?;
    let mut nonce16 = [0u8; 16];
    nonce16.copy_from_slice(&nonce_bytes);

    let port: u16 = params
        .get("p")
        .copied()
        .and_then(|s| s.parse().ok())
        .unwrap_or(53318);
    let host = params
        .get("ip")
        .copied()
        .filter(|s| !s.is_empty())
        .unwrap_or("127.0.0.1")
        .to_string();
    let alias = params
        .get("a")
        .copied()
        .filter(|s| !s.is_empty())
        .unwrap_or("ec0-peer")
        .to_string();

    Ok(ParsedQrPair {
        device_id,
        pub_key32,
        nonce16,
        host,
        port,
        alias,
    })
}
