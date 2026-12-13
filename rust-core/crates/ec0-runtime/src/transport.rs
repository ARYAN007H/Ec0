//! Post-Quantum 4-message handshake (Cryspen libcrux FIPS-203 ML-KEM-768 + X25519 + Ed25519)
//! + CachedAeadSession framed transport + EC0-RELAY-V1 blind relay negotiation.

use crate::identity::{
    compute_pairing_proof, derive_device_id, hex_decode, hex_encode, LocalIdentity, PeerStore,
};
use ec0_crypto::{
    compute_safety_number, derive_hybrid_session_keys, derive_relay_room_token, ed25519_sign_raw,
    hkdf_sha256_expand, hkdf_sha256_extract, ml_kem_768_decaps, ml_kem_768_encaps,
    ml_kem_768_keygen, sha256_digest, verify_ed25519_signature, x25519_diffie_hellman_raw,
    x25519_keygen_raw, CachedAeadSession, FRAME_AUTH_CONFIRM, FRAME_BULK_CHUNK,
    FRAME_ENVELOPE_JSON, FRAME_KEY_UPDATE, PQC_TRANSCRIPT_TAG,
};
use serde::{Deserialize, Serialize};
use std::sync::{Arc, Mutex};
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;

pub const MAX_PREAUTH_FRAME_BYTES: usize = 64 * 1024;
pub const MAX_SESSION_FRAME_BYTES: usize = 8 * 1024 * 1024;

#[derive(Debug, Serialize, Deserialize)]
struct ClientHello {
    device_id: String,
    alias: String,
    ik_pub_hex: String,
    epk_i_hex: String,
    pq_ek_hex: String,
    pairing_proof_hex: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
struct ServerHello {
    device_id: String,
    alias: String,
    rk_pub_hex: String,
    epk_r_hex: String,
    pq_ct_hex: String,
    sig_r_hex: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct ClientAuth {
    sig_i_hex: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct ServerAuthConfirm {
    ok: bool,
    tag_hex: String,
}

pub struct PqSession {
    stream: TcpStream,
    aead: CachedAeadSession,
    pub peer_device_id: String,
    pub peer_alias: String,
    pub peer_pub_key32: [u8; 32],
    pub session_id32: [u8; 32],
    pub safety_number: String,
    pub send_counter: u64,
    pub recv_counter: u64,
    pub epoch: u64,
    send_key32: [u8; 32],
    recv_key32: [u8; 32],
}

async fn write_len_frame<W: AsyncWrite + Unpin>(w: &mut W, payload: &[u8]) -> Result<(), String> {
    let len = u32::try_from(payload.len()).map_err(|_| "frame too large".to_string())?;
    w.write_all(&len.to_be_bytes())
        .await
        .map_err(|e| format!("write len: {e}"))?;
    w.write_all(payload)
        .await
        .map_err(|e| format!("write body: {e}"))?;
    w.flush().await.map_err(|e| format!("flush: {e}"))
}

async fn read_len_frame<R: AsyncRead + Unpin>(r: &mut R, max_len: usize) -> Result<Vec<u8>, String> {
    let mut hdr = [0u8; 4];
    r.read_exact(&mut hdr)
        .await
        .map_err(|e| format!("read len: {e}"))?;
    let len = u32::from_be_bytes(hdr) as usize;
    if len == 0 || len > max_len {
        return Err(format!("frame size {len} exceeds cap {max_len}"));
    }
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf)
        .await
        .map_err(|e| format!("read body: {e}"))?;
    Ok(buf)
}

fn transcript_hash(
    ik_pub32: &[u8; 32],
    rk_pub32: &[u8; 32],
    epk_i32: &[u8; 32],
    epk_r32: &[u8; 32],
    pq_ek: &[u8],
    pq_ct: &[u8],
) -> [u8; 32] {
    let mut buf = Vec::with_capacity(PQC_TRANSCRIPT_TAG.len() + 128 + pq_ek.len() + pq_ct.len());
    buf.extend_from_slice(PQC_TRANSCRIPT_TAG);
    buf.extend_from_slice(ik_pub32);
    buf.extend_from_slice(rk_pub32);
    buf.extend_from_slice(epk_i32);
    buf.extend_from_slice(epk_r32);
    buf.extend_from_slice(pq_ek);
    buf.extend_from_slice(pq_ct);
    sha256_digest(&buf)
}

/// Negotiates a blind `EC0-RELAY-V1` bidirectional tunnel before running the E2E PQ handshake.
pub async fn connect_blind_relay(
    relay_host: &str,
    relay_port: u16,
    local_device_id: &str,
    peer_device_id: &str,
    initiator: bool,
    auth_token: Option<&str>,
) -> Result<TcpStream, String> {
    let mut stream = TcpStream::connect((relay_host, relay_port))
        .await
        .map_err(|e| format!("relay connect failed: {e}"))?;
    let room = derive_relay_room_token(local_device_id, peer_device_id);
    let role = if initiator { "I" } else { "R" };
    let line = match auth_token.filter(|t| !t.trim().is_empty()) {
        Some(tok) => format!("EC0-RELAY-V1 {room} {role} {}\r\n", tok.trim()),
        None => format!("EC0-RELAY-V1 {room} {role}\r\n"),
    };
    stream
        .write_all(line.as_bytes())
        .await
        .map_err(|e| format!("relay write: {e}"))?;

    let mut reader = BufReader::new(&mut stream);
    loop {
        let mut resp = String::new();
        let n = reader
            .read_line(&mut resp)
            .await
            .map_err(|e| format!("relay read: {e}"))?;
        if n == 0 {
            return Err("relay closed before pairing".to_string());
        }
        let status = resp.trim();
        if status == "PAIRED" {
            break;
        } else if status == "WAIT" {
            continue;
        } else {
            return Err(format!("relay error: {status}"));
        }
    }
    Ok(stream)
}

/// Executes the Initiator side of the 4-message Hybrid ML-KEM-768 + X25519 + Ed25519 handshake.
pub async fn handshake_initiator(
    mut stream: TcpStream,
    identity: &LocalIdentity,
    peers: &Arc<Mutex<PeerStore>>,
    expected_peer_pub32: Option<[u8; 32]>,
    qr_nonce16: Option<[u8; 16]>,
    peer_host: Option<String>,
    peer_port: u16,
) -> Result<PqSession, String> {
    let (x_sk, x_pk) = x25519_keygen_raw();
    let pq_pair = ml_kem_768_keygen().map_err(|e| format!("mlkem keygen: {e}"))?;

    let pairing_proof_hex = match (qr_nonce16, expected_peer_pub32) {
        (Some(nonce), Some(rk_pub)) => {
            let proof = compute_pairing_proof(&nonce, &identity.pub_key32, &rk_pub, &x_pk);
            Some(hex_encode(&proof))
        }
        _ => None,
    };

    let ch = ClientHello {
        device_id: identity.device_id.clone(),
        alias: identity.alias.clone(),
        ik_pub_hex: hex_encode(&identity.pub_key32),
        epk_i_hex: hex_encode(&x_pk),
        pq_ek_hex: hex_encode(&pq_pair.ek),
        pairing_proof_hex,
    };
    let ch_bytes = serde_json::to_vec(&ch).map_err(|e| e.to_string())?;
    write_len_frame(&mut stream, &ch_bytes).await?;

    let sh_bytes = read_len_frame(&mut stream, MAX_PREAUTH_FRAME_BYTES).await?;
    let sh: ServerHello =
        serde_json::from_slice(&sh_bytes).map_err(|e| format!("bad SERVER_HELLO: {e}"))?;

    let rk_pub = decode_arr32(&sh.rk_pub_hex, "rk_pub")?;
    if derive_device_id(&rk_pub) != sh.device_id {
        return Err("responder device_id mismatch".to_string());
    }
    if let Some(exp) = expected_peer_pub32 {
        if exp != rk_pub {
            return Err("responder public key does not match QR pin".to_string());
        }
    } else {
        let pinned = peers
            .lock()
            .map_err(|_| "peer lock poisoned".to_string())?
            .is_pinned_key(&sh.device_id, &rk_pub);
        if !pinned {
            return Err("responder is not pinned (TOFU disabled)".to_string());
        }
    }

    let epk_r = decode_arr32(&sh.epk_r_hex, "epk_r")?;
    let pq_ct = hex_decode(&sh.pq_ct_hex).ok_or_else(|| "bad pq_ct hex".to_string())?;
    let sig_r = decode_arr64(&sh.sig_r_hex, "sig_r")?;

    let th = transcript_hash(&identity.pub_key32, &rk_pub, &x_pk, &epk_r, &pq_pair.ek, &pq_ct);
    verify_ed25519_signature(&rk_pub, &th, &sig_r)
        .map_err(|_| "responder Ed25519 signature invalid".to_string())?;

    let x_ss = x25519_diffie_hellman_raw(&x_sk, &epk_r).map_err(|e| e.to_string())?;
    let pq_ss = ml_kem_768_decaps(&pq_pair.dk, &pq_ct).map_err(|e| e.to_string())?;
    let (k_i2r, k_r2i, sid) =
        derive_hybrid_session_keys(&x_ss, &pq_ss, &th, PQC_TRANSCRIPT_TAG)
            .map_err(|e| e.to_string())?;
    let aead = CachedAeadSession::new(&k_i2r, &k_r2i, &sid).map_err(|e| e.to_string())?;

    // Message 3: CLIENT_AUTH inside AEAD 0x01 counter 0
    let sig_i = ed25519_sign_raw(&identity.seed32, &th);
    let ca_bytes = serde_json::to_vec(&ClientAuth {
        sig_i_hex: hex_encode(&sig_i),
    })
    .map_err(|e| e.to_string())?;
    let ca_pkt = aead
        .seal_frame(FRAME_AUTH_CONFIRM, 0, &ca_bytes)
        .map_err(|e| e.to_string())?;
    write_len_frame(&mut stream, &ca_pkt).await?;

    // Message 4: SERVER_AUTH_CONFIRM inside AEAD 0x01 counter 0
    let confirm_pkt = read_len_frame(&mut stream, MAX_PREAUTH_FRAME_BYTES).await?;
    let (ftype, confirm_plain) = aead
        .open_frame(0, &confirm_pkt)
        .map_err(|_| "SERVER_AUTH_CONFIRM AEAD failed".to_string())?;
    if ftype != FRAME_AUTH_CONFIRM {
        return Err("unexpected frame type on auth confirm".to_string());
    }
    let confirm: ServerAuthConfirm =
        serde_json::from_slice(&confirm_plain).map_err(|e| format!("bad auth confirm: {e}"))?;
    if !confirm.ok {
        return Err("responder rejected handshake".to_string());
    }

    if qr_nonce16.is_some() {
        let mut store = peers.lock().map_err(|_| "peer lock poisoned".to_string())?;
        store.commit_pin(
            &identity.pub_key32,
            sh.device_id.clone(),
            sh.alias.clone(),
            rk_pub,
            peer_host,
            peer_port,
        );
    }

    let safety_number =
        compute_safety_number(&identity.pub_key32, &rk_pub, &sid, true).unwrap_or_default();

    Ok(PqSession {
        stream,
        aead,
        peer_device_id: sh.device_id,
        peer_alias: sh.alias,
        peer_pub_key32: rk_pub,
        session_id32: sid,
        safety_number,
        send_counter: 1,
        recv_counter: 1,
        epoch: 1,
        send_key32: k_i2r,
        recv_key32: k_r2i,
    })
}

/// Executes the Responder side of the 4-message Hybrid ML-KEM-768 + X25519 + Ed25519 handshake
/// with deferred QR pin commitment (pin committed ONLY after CLIENT_AUTH Ed25519 verifies).
pub async fn handshake_responder(
    mut stream: TcpStream,
    identity: &LocalIdentity,
    peers: &Arc<Mutex<PeerStore>>,
    remote_host: Option<String>,
) -> Result<PqSession, String> {
    let ch_bytes = read_len_frame(&mut stream, MAX_PREAUTH_FRAME_BYTES).await?;
    let ch: ClientHello =
        serde_json::from_slice(&ch_bytes).map_err(|e| format!("bad CLIENT_HELLO: {e}"))?;

    let ik_pub = decode_arr32(&ch.ik_pub_hex, "ik_pub")?;
    if derive_device_id(&ik_pub) != ch.device_id {
        return Err("initiator device_id mismatch".to_string());
    }
    let epk_i = decode_arr32(&ch.epk_i_hex, "epk_i")?;
    let pq_ek = hex_decode(&ch.pq_ek_hex).ok_or_else(|| "bad pq_ek hex".to_string())?;

    let (already_pinned, qr_valid) = {
        let store = peers.lock().map_err(|_| "peer lock poisoned".to_string())?;
        let pinned = store.is_pinned_key(&ch.device_id, &ik_pub);
        let qr_ok = match &ch.pairing_proof_hex {
            Some(hex) => decode_arr32(hex, "pairing_proof")
                .map(|proof| {
                    store.verify_qr_proof_without_consuming(
                        &ik_pub,
                        &identity.pub_key32,
                        &epk_i,
                        &proof,
                    )
                })
                .unwrap_or(false),
            None => false,
        };
        (pinned, qr_ok)
    };

    if !already_pinned && !qr_valid {
        return Err("unknown peer without valid QR pairing proof (TOFU disabled)".to_string());
    }

    let (x_sk, x_pk) = x25519_keygen_raw();
    let encap = ml_kem_768_encaps(&pq_ek).map_err(|e| format!("mlkem encaps: {e}"))?;
    let th = transcript_hash(&ik_pub, &identity.pub_key32, &epk_i, &x_pk, &pq_ek, &encap.ct);
    let sig_r = ed25519_sign_raw(&identity.seed32, &th);

    let sh = ServerHello {
        device_id: identity.device_id.clone(),
        alias: identity.alias.clone(),
        rk_pub_hex: hex_encode(&identity.pub_key32),
        epk_r_hex: hex_encode(&x_pk),
        pq_ct_hex: hex_encode(&encap.ct),
        sig_r_hex: hex_encode(&sig_r),
    };
    let sh_bytes = serde_json::to_vec(&sh).map_err(|e| e.to_string())?;
    write_len_frame(&mut stream, &sh_bytes).await?;

    let x_ss = x25519_diffie_hellman_raw(&x_sk, &epk_i).map_err(|e| e.to_string())?;
    let (k_i2r, k_r2i, sid) =
        derive_hybrid_session_keys(&x_ss, &encap.ss, &th, PQC_TRANSCRIPT_TAG)
            .map_err(|e| e.to_string())?;
    // Responder sends with k_r2i, receives with k_i2r
    let aead = CachedAeadSession::new(&k_r2i, &k_i2r, &sid).map_err(|e| e.to_string())?;

    let ca_pkt = read_len_frame(&mut stream, MAX_PREAUTH_FRAME_BYTES).await?;
    let (ftype, ca_plain) = aead
        .open_frame(0, &ca_pkt)
        .map_err(|_| "CLIENT_AUTH AEAD failed".to_string())?;
    if ftype != FRAME_AUTH_CONFIRM {
        return Err("unexpected frame type on CLIENT_AUTH".to_string());
    }
    let ca: ClientAuth =
        serde_json::from_slice(&ca_plain).map_err(|e| format!("bad CLIENT_AUTH: {e}"))?;
    let sig_i = decode_arr64(&ca.sig_i_hex, "sig_i")?;
    verify_ed25519_signature(&ik_pub, &th, &sig_i)
        .map_err(|_| "initiator Ed25519 signature invalid".to_string())?;

    // Deferred pin commitment: burn QR nonce & pin ONLY after Ed25519 verified!
    if !already_pinned && qr_valid {
        let mut store = peers.lock().map_err(|_| "peer lock poisoned".to_string())?;
        store.commit_pin(
            &identity.pub_key32,
            ch.device_id.clone(),
            ch.alias.clone(),
            ik_pub,
            remote_host,
            53318,
        );
        store.consume_qr_nonce();
    }

    let confirm_bytes = serde_json::to_vec(&ServerAuthConfirm {
        ok: true,
        tag_hex: hex_encode(&sid[..8]),
    })
    .map_err(|e| e.to_string())?;
    let confirm_pkt = aead
        .seal_frame(FRAME_AUTH_CONFIRM, 0, &confirm_bytes)
        .map_err(|e| e.to_string())?;
    write_len_frame(&mut stream, &confirm_pkt).await?;

    let safety_number =
        compute_safety_number(&identity.pub_key32, &ik_pub, &sid, true).unwrap_or_default();

    Ok(PqSession {
        stream,
        aead,
        peer_device_id: ch.device_id,
        peer_alias: ch.alias,
        peer_pub_key32: ik_pub,
        session_id32: sid,
        safety_number,
        send_counter: 1,
        recv_counter: 1,
        epoch: 1,
        send_key32: k_r2i,
        recv_key32: k_i2r,
    })
}

impl PqSession {
    pub async fn send_json(&mut self, value: &serde_json::Value) -> Result<(), String> {
        let plain = serde_json::to_vec(value).map_err(|e| e.to_string())?;
        let pkt = self
            .aead
            .seal_frame(FRAME_ENVELOPE_JSON, self.send_counter, &plain)
            .map_err(|e| e.to_string())?;
        self.send_counter += 1;
        write_len_frame(&mut self.stream, &pkt).await
    }

    pub async fn send_bulk_chunk(&mut self, bytes: &[u8]) -> Result<(), String> {
        let pkt = self
            .aead
            .seal_frame(FRAME_BULK_CHUNK, self.send_counter, bytes)
            .map_err(|e| e.to_string())?;
        self.send_counter += 1;
        write_len_frame(&mut self.stream, &pkt).await
    }

    /// Ratchets directional ChaCha20-Poly1305 keys forward using 64-bit big-endian epoch notice.
    pub async fn rekey_send(&mut self) -> Result<u64, String> {
        let next_epoch = self.epoch + 1;
        let epoch_be = next_epoch.to_be_bytes();
        let pkt = self
            .aead
            .seal_frame(FRAME_KEY_UPDATE, self.send_counter, &epoch_be)
            .map_err(|e| e.to_string())?;
        write_len_frame(&mut self.stream, &pkt).await?;

        self.send_key32 = ratchet_key(&self.send_key32, &self.session_id32, next_epoch)?;
        self.aead
            .update_keys(&self.send_key32, &self.recv_key32)
            .map_err(|e| e.to_string())?;
        self.epoch = next_epoch;
        self.send_counter = 1;
        Ok(next_epoch)
    }

    pub async fn recv_frame(&mut self) -> Result<(u8, Vec<u8>), String> {
        loop {
            let pkt = read_len_frame(&mut self.stream, MAX_SESSION_FRAME_BYTES).await?;
            let (ftype, plain) = self
                .aead
                .open_frame(self.recv_counter, &pkt)
                .map_err(|_| "AEAD frame authentication failed".to_string())?;
            if ftype == FRAME_KEY_UPDATE {
                if plain.len() != 8 {
                    return Err("invalid 64-bit rekey epoch payload".to_string());
                }
                let next_epoch = u64::from_be_bytes(plain[..8].try_into().unwrap());
                if next_epoch == 0 {
                    return Err("rekey epoch cannot be zero".to_string());
                }
                self.recv_key32 = ratchet_key(&self.recv_key32, &self.session_id32, next_epoch)?;
                self.aead
                    .update_keys(&self.send_key32, &self.recv_key32)
                    .map_err(|e| e.to_string())?;
                self.epoch = next_epoch;
                self.recv_counter = 1;
                continue;
            }
            self.recv_counter += 1;
            return Ok((ftype, plain));
        }
    }
}

fn ratchet_key(current: &[u8; 32], sid: &[u8; 32], epoch: u64) -> Result<[u8; 32], String> {
    let prk = hkdf_sha256_extract(sid, current);
    let info = format!("ec0-rekey-epoch-{epoch}");
    let out = hkdf_sha256_expand(&prk, info.as_bytes(), 32).map_err(|e| e.to_string())?;
    let mut next = [0u8; 32];
    next.copy_from_slice(&out);
    Ok(next)
}

fn decode_arr32(hex: &str, name: &str) -> Result<[u8; 32], String> {
    let b = hex_decode(hex)
        .filter(|v| v.len() == 32)
        .ok_or_else(|| format!("invalid 32-byte {name}"))?;
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&b);
    Ok(arr)
}

fn decode_arr64(hex: &str, name: &str) -> Result<[u8; 64], String> {
    let b = hex_decode(hex)
        .filter(|v| v.len() == 64)
        .ok_or_else(|| format!("invalid 64-byte {name}"))?;
    let mut arr = [0u8; 64];
    arr.copy_from_slice(&b);
    Ok(arr)
}
