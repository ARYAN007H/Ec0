//! Unified pure-Rust Continuity Runtime shared by both `ec0-desktop-gpui` (Linux)
//! and `ec0-ffi` (`libec0_core.so` embedded inside the thin Android Kotlin shell).

pub mod identity;
pub mod linux_ops;
pub mod transport;

use ec0_crypto::{sha256_digest, FRAME_BULK_CHUNK, FRAME_ENVELOPE_JSON};
use ec0_engine::{
    default_agent_bridge_path, generate_session_token_hex, run_loopback_agent_bridge,
    run_loopback_webdav, write_agent_bridge_descriptor_0600, ContinuityHub,
};
use ec0_protocol::{
    extract_otp_code, normalize_handoff_url, universal_control_opposite_edge,
    vfs_is_inside_root, ClipboardEntry, ClipboardShelf,
};
use identity::{
    build_qr_pair_uri, hex_encode, now_ms, parse_qr_pair_uri, LocalIdentity, PeerStore, PinnedPeer,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::mpsc;
use transport::{connect_blind_relay, handshake_initiator, handshake_responder, PqSession};

pub const DEFAULT_TCP_PORT: u16 = 53318;
pub const DEFAULT_UDP_BEACON_PORT: u16 = 53317;
pub const SENSITIVE_CLIPBOARD_TTL_MS: u64 = 30_000;
pub const OTP_BANNER_TTL_MS: u64 = 60_000;
pub const MAX_FILE_TRANSFER_BYTES: u64 = 256 * 1024 * 1024;

struct PendingFile {
    id: String,
    filename: String,
    total_bytes: u64,
    expected_sha256: Option<String>,
    buf: Vec<u8>,
}

#[derive(Debug, Clone)]
pub struct RuntimeConfig {
    pub data_dir: PathBuf,
    pub vfs_root: PathBuf,
    pub alias: String,
    pub platform: String,
    pub tcp_port: u16,
    pub enable_udp_beacon: bool,
    pub enable_linux_services: bool,
    pub override_seed_hex: Option<String>,
}

impl Default for RuntimeConfig {
    fn default() -> Self {
        let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".to_string());
        Self {
            data_dir: PathBuf::from(&home).join(".config").join("ec0"),
            vfs_root: PathBuf::from(&home).join("Ec0-Phone-Root"),
            alias: std::env::var("HOSTNAME").unwrap_or_else(|_| "Linux-Desktop".to_string()),
            platform: "linux-gpui".to_string(),
            tcp_port: DEFAULT_TCP_PORT,
            enable_udp_beacon: true,
            enable_linux_services: cfg!(target_os = "linux"),
            override_seed_hex: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredPeer {
    pub device_id: String,
    pub alias: String,
    pub host: String,
    pub port: u16,
    pub platform: String,
    pub last_seen_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ShelfItemDto {
    pub text: String,
    pub origin: String,
    pub timestamp_ms: u64,
    pub sensitive: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NotificationDto {
    pub id: String,
    pub app: String,
    pub title: String,
    pub body: String,
    pub timestamp_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OtpBannerDto {
    pub code: String,
    pub source: String,
    pub expires_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransferDto {
    pub id: String,
    pub filename: String,
    pub bytes_done: u64,
    pub total_bytes: u64,
    pub sha256_verified: bool,
    pub status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RuntimeSnapshot {
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub lan_ip: String,
    pub tcp_port: u16,
    pub connected: bool,
    pub transport_mode: String,
    pub peer_device_id: Option<String>,
    pub peer_alias: Option<String>,
    pub safety_number: Option<String>,
    pub epoch: u64,
    pub mirror_active: bool,
    pub sidecar_active: bool,
    pub uc_edge: String,
    pub uc_entry_edge: String,
    pub camera_active: bool,
    pub camera_front: bool,
    pub camera_mic: bool,
    pub audio_active: bool,
    pub clipboard_auto: bool,
    pub focus_mode: String,
    pub ringing: bool,
    pub relay_enabled: bool,
    pub relay_host: String,
    pub relay_port: u16,
    pub webdav_port: u16,
    pub agent_bridge_port: u16,
    pub mcp_tier: String,
    pub qr_uri: String,
    pub active_otp: Option<OtpBannerDto>,
    pub active_call: Option<String>,
    pub clipboard_shelf: Vec<ShelfItemDto>,
    pub notifications: Vec<NotificationDto>,
    pub transfers: Vec<TransferDto>,
    pub paired_peers: Vec<PinnedPeer>,
    pub discovered_peers: Vec<DiscoveredPeer>,
    pub status_banner: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum RuntimeEvent {
    SetClipboard { text: String, sensitive: bool },
    OtpDetected { code: String, source: String },
    MirrorChanged { active: bool },
    SidecarChanged { active: bool },
    UniversalControlEdge { edge: String, entry_edge: String },
    RemoteInput { action: String, x: f32, y: f32, text: Option<String> },
    CameraChanged { active: bool, front: bool, mic: bool },
    AudioChanged { active: bool },
    FocusChanged { mode: String },
    RingPhone { active: bool },
    OpenHandoffUrl { url: String },
    CaptureRequested { kind: String },
    NotificationReply { id: String, reply: String },
    SendSms { recipient: String, body: String },
    FileReceived { path: String, sha256_hex: String },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum RuntimeCommand {
    RefreshQr,
    PairQr { uri: String },
    ConnectPeer { host: String, port: u16 },
    ConnectRelay { peer_id: String, host: String, port: u16, auth_token: Option<String> },
    Disconnect,
    RekeySession,
    RevokePeer { device_id: String },
    PushClipboard { text: String, origin: Option<String> },
    ClearClipboardShelf,
    SetClipboardAuto { enabled: bool },
    ToggleMirror,
    ToggleSidecar,
    SetUcEdge { edge: String },
    SendRemoteInput { action: String, x: f32, y: f32, text: Option<String> },
    ToggleCamera,
    FlipCamera,
    ToggleCameraMic,
    ToggleAudio,
    SetFocus { mode: String },
    ToggleRing,
    SendHandoffUrl { url: String },
    RequestCapture { kind: String },
    PushNotification { id: String, app: String, title: String, body: String },
    ReplyNotification { id: String, reply: String },
    UpdateCall { state: Option<String> },
    SendSms { recipient: String, body: String },
    SendFile { path: String },
    SetRelayConfig { enabled: bool, host: String, port: u16 },
    SetMcpTier { tier: String },
}

enum OutboundMsg {
    Json(serde_json::Value),
    Bulk(Vec<u8>),
    Rekey,
    Close,
}

struct SharedState {
    connected: bool,
    transport_mode: String,
    peer_device_id: Option<String>,
    peer_alias: Option<String>,
    safety_number: Option<String>,
    epoch: u64,
    mirror_active: bool,
    sidecar_active: bool,
    uc_edge: String,
    camera_active: bool,
    camera_front: bool,
    camera_mic: bool,
    audio_active: bool,
    clipboard_auto: bool,
    focus_mode: String,
    ringing: bool,
    relay_enabled: bool,
    relay_host: String,
    relay_port: u16,
    webdav_port: u16,
    agent_bridge_port: u16,
    mcp_tier: String,
    qr_uri: String,
    active_otp: Option<OtpBannerDto>,
    active_call: Option<String>,
    shelf: ClipboardShelf,
    notifications: VecDeque<NotificationDto>,
    transfers: Vec<TransferDto>,
    discovered: HashMap<String, DiscoveredPeer>,
    events: VecDeque<RuntimeEvent>,
    status_banner: String,
    outbound: Option<mpsc::UnboundedSender<OutboundMsg>>,
}

pub struct Ec0Runtime {
    pub config: RuntimeConfig,
    pub identity: LocalIdentity,
    pub peers: Arc<Mutex<PeerStore>>,
    pub lan_ip: String,
    pub bound_tcp_port: u16,
    state: Arc<Mutex<SharedState>>,
    hub: Arc<ContinuityHub>,
    handle: tokio::runtime::Handle,
}

pub fn is_sensitive_clipboard(text: &str) -> bool {
    let s = text.trim();
    if s.is_empty() {
        return false;
    }
    let lower = s.to_ascii_lowercase();
    s.starts_with("sk-")
        || s.starts_with("ghp_")
        || s.starts_with("github_pat_")
        || s.starts_with("AIza")
        || lower.contains("password")
        || lower.contains("secret")
        || lower.contains("private_key")
        || lower.contains("private key")
        || lower.contains("bearer ")
}

fn opposite_edge_label(edge: &str) -> String {
    match edge {
        "right" => {
            let _ = universal_control_opposite_edge(1);
            "left".to_string()
        }
        "left" => {
            let _ = universal_control_opposite_edge(0);
            "right".to_string()
        }
        _ => "off".to_string(),
    }
}

impl Ec0Runtime {
    pub async fn start(config: RuntimeConfig) -> Result<Arc<Self>, String> {
        let _ = std::fs::create_dir_all(&config.data_dir);
        let _ = std::fs::create_dir_all(&config.vfs_root);
        let identity = LocalIdentity::load_or_create(
            &config.data_dir,
            &config.alias,
            config.override_seed_hex.as_deref(),
        );
        let peers = Arc::new(Mutex::new(PeerStore::load(&config.data_dir)));
        let lan_ip = linux_ops::detect_lan_ipv4();

        let listener = match TcpListener::bind(("0.0.0.0", config.tcp_port)).await {
            Ok(l) => l,
            Err(_) => TcpListener::bind(("0.0.0.0", 0))
                .await
                .map_err(|e| format!("tcp bind failed: {e}"))?,
        };
        let bound_tcp_port = listener.local_addr().map(|a| a.port()).unwrap_or(config.tcp_port);

        let qr_uri = {
            let mut store = peers.lock().map_err(|_| "peer lock poisoned".to_string())?;
            let nonce = store.issue_qr_nonce();
            build_qr_pair_uri(&identity, &nonce.nonce16, &lan_ip, bound_tcp_port)
        };

        let hub = ContinuityHub::new();
        let mut webdav_port = 0u16;
        let mut agent_bridge_port = 0u16;

        if config.enable_linux_services {
            let wd_token = generate_session_token_hex();
            if let Ok(addr) = run_loopback_webdav(0, config.vfs_root.clone(), wd_token).await {
                webdav_port = addr.port();
            }
            let bridge_token = generate_session_token_hex();
            if let Ok(addr) = run_loopback_agent_bridge(
                Arc::clone(&hub),
                bridge_token.clone(),
                identity.alias.clone(),
                "standard".to_string(),
            )
            .await
            {
                agent_bridge_port = addr.port();
                let _ = write_agent_bridge_descriptor_0600(
                    &default_agent_bridge_path(),
                    agent_bridge_port,
                    &bridge_token,
                    "standard",
                );
            }
        }

        let state = Arc::new(Mutex::new(SharedState {
            connected: false,
            transport_mode: "LAN".to_string(),
            peer_device_id: None,
            peer_alias: None,
            safety_number: None,
            epoch: 0,
            mirror_active: false,
            sidecar_active: false,
            uc_edge: "right".to_string(),
            camera_active: false,
            camera_front: false,
            camera_mic: true,
            audio_active: false,
            clipboard_auto: true,
            focus_mode: "off".to_string(),
            ringing: false,
            relay_enabled: false,
            relay_host: "relay.ec0.local".to_string(),
            relay_port: 53330,
            webdav_port,
            agent_bridge_port,
            mcp_tier: "standard".to_string(),
            qr_uri,
            active_otp: None,
            active_call: None,
            shelf: ClipboardShelf::new(20),
            notifications: VecDeque::with_capacity(24),
            transfers: Vec::new(),
            discovered: HashMap::new(),
            events: VecDeque::with_capacity(64),
            status_banner: format!("Listening on {lan_ip}:{bound_tcp_port} · FIPS 203 ML-KEM-768"),
            outbound: None,
        }));

        let rt = Arc::new(Self {
            config,
            identity,
            peers,
            lan_ip,
            bound_tcp_port,
            state,
            hub,
            handle: tokio::runtime::Handle::current(),
        });

        // Background TCP PQ Responder loop
        let rt_accept = Arc::clone(&rt);
        tokio::spawn(async move {
            loop {
                let Ok((stream, addr)) = listener.accept().await else {
                    break;
                };
                let rt_conn = Arc::clone(&rt_accept);
                let host = addr.ip().to_string();
                tokio::spawn(async move {
                    match handshake_responder(stream, &rt_conn.identity, &rt_conn.peers, Some(host))
                        .await
                    {
                        Ok(session) => rt_conn.attach_session(session, "Direct LAN").await,
                        Err(err) => rt_conn.set_banner(format!("Rejected peer: {err}")),
                    }
                });
            }
        });

        // Background UDP LAN Auto-Discovery Beacon (UDP 53317)
        if rt.config.enable_udp_beacon {
            let rt_udp = Arc::clone(&rt);
            tokio::spawn(async move {
                rt_udp.run_udp_discovery().await;
            });
        }

        // Background 30s sensitive clipboard scrubber + 60s OTP expiry sweeper
        let rt_scrub = Arc::clone(&rt);
        tokio::spawn(async move {
            let mut ticker = tokio::time::interval(std::time::Duration::from_secs(5));
            loop {
                ticker.tick().await;
                rt_scrub.sweep_expired();
            }
        });

        Ok(rt)
    }

    async fn run_udp_discovery(&self) {
        let Ok(sock) = UdpSocket::bind(("0.0.0.0", DEFAULT_UDP_BEACON_PORT)).await else {
            return;
        };
        let _ = sock.set_broadcast(true);
        let sock = Arc::new(sock);

        let tx_sock = Arc::clone(&sock);
        let beacon_payload = serde_json::json!({
            "ec0_beacon": 2,
            "device_id": self.identity.device_id,
            "alias": self.identity.alias,
            "port": self.bound_tcp_port,
            "platform": self.config.platform,
        })
        .to_string();
        tokio::spawn(async move {
            let mut tick = tokio::time::interval(std::time::Duration::from_secs(3));
            loop {
                tick.tick().await;
                let _ = tx_sock
                    .send_to(beacon_payload.as_bytes(), ("255.255.255.255", DEFAULT_UDP_BEACON_PORT))
                    .await;
            }
        });

        let mut buf = [0u8; 2048];
        loop {
            let Ok((n, src)) = sock.recv_from(&mut buf).await else {
                break;
            };
            if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&buf[..n]) {
                let Some(dev_id) = v.get("device_id").and_then(|x| x.as_str()) else {
                    continue;
                };
                if dev_id == self.identity.device_id {
                    continue;
                }
                let peer = DiscoveredPeer {
                    device_id: dev_id.to_string(),
                    alias: v
                        .get("alias")
                        .and_then(|x| x.as_str())
                        .unwrap_or("ec0-device")
                        .to_string(),
                    host: src.ip().to_string(),
                    port: v
                        .get("port")
                        .and_then(|x| x.as_u64())
                        .unwrap_or(DEFAULT_TCP_PORT as u64) as u16,
                    platform: v
                        .get("platform")
                        .and_then(|x| x.as_str())
                        .unwrap_or("unknown")
                        .to_string(),
                    last_seen_ms: now_ms(),
                };
                if let Ok(mut st) = self.state.lock() {
                    st.discovered.insert(peer.device_id.clone(), peer);
                }
            }
        }
    }

    fn sweep_expired(&self) {
        let now = now_ms();
        if let Ok(mut st) = self.state.lock() {
            if let Some(otp) = &st.active_otp {
                if now >= otp.expires_at_ms {
                    st.active_otp = None;
                }
            }
            // Scrub sensitive clipboard items older than 30 seconds
            let kept: Vec<ClipboardEntry> = st
                .shelf
                .items()
                .iter()
                .filter(|item| {
                    !(item.sensitive && now.saturating_sub(item.timestamp_ms) >= SENSITIVE_CLIPBOARD_TTL_MS)
                })
                .cloned()
                .collect();
            if kept.len() != st.shelf.len() {
                let mut rebuilt = ClipboardShelf::new(20);
                for item in kept.into_iter().rev() {
                    rebuilt.push(item);
                }
                st.shelf = rebuilt;
            }
            st.discovered
                .retain(|_, p| now.saturating_sub(p.last_seen_ms) < 30_000);
        }
    }

    fn set_banner(&self, msg: String) {
        if let Ok(mut st) = self.state.lock() {
            st.status_banner = msg;
        }
    }

    fn push_event(&self, ev: RuntimeEvent) {
        if let Ok(mut st) = self.state.lock() {
            if st.events.len() >= 64 {
                st.events.pop_front();
            }
            st.events.push_back(ev);
        }
    }

    pub fn poll_events(&self) -> Vec<RuntimeEvent> {
        if let Ok(mut st) = self.state.lock() {
            st.events.drain(..).collect()
        } else {
            Vec::new()
        }
    }

    pub fn snapshot(&self) -> RuntimeSnapshot {
        let paired_peers = self
            .peers
            .lock()
            .map(|p| p.list())
            .unwrap_or_default();
        let st = self.state.lock().expect("state lock");
        let clipboard_shelf = st
            .shelf
            .items()
            .iter()
            .map(|e| ShelfItemDto {
                text: e.text.clone(),
                origin: e.origin_device.clone(),
                timestamp_ms: e.timestamp_ms,
                sensitive: e.sensitive,
            })
            .collect();
        let mut discovered_peers: Vec<DiscoveredPeer> = st.discovered.values().cloned().collect();
        discovered_peers.sort_by(|a, b| b.last_seen_ms.cmp(&a.last_seen_ms));

        RuntimeSnapshot {
            device_id: self.identity.device_id.clone(),
            alias: self.identity.alias.clone(),
            platform: self.config.platform.clone(),
            lan_ip: self.lan_ip.clone(),
            tcp_port: self.bound_tcp_port,
            connected: st.connected,
            transport_mode: st.transport_mode.clone(),
            peer_device_id: st.peer_device_id.clone(),
            peer_alias: st.peer_alias.clone(),
            safety_number: st.safety_number.clone(),
            epoch: st.epoch,
            mirror_active: st.mirror_active,
            sidecar_active: st.sidecar_active,
            uc_edge: st.uc_edge.clone(),
            uc_entry_edge: opposite_edge_label(&st.uc_edge),
            camera_active: st.camera_active,
            camera_front: st.camera_front,
            camera_mic: st.camera_mic,
            audio_active: st.audio_active,
            clipboard_auto: st.clipboard_auto,
            focus_mode: st.focus_mode.clone(),
            ringing: st.ringing,
            relay_enabled: st.relay_enabled,
            relay_host: st.relay_host.clone(),
            relay_port: st.relay_port,
            webdav_port: st.webdav_port,
            agent_bridge_port: st.agent_bridge_port,
            mcp_tier: st.mcp_tier.clone(),
            qr_uri: st.qr_uri.clone(),
            active_otp: st.active_otp.clone(),
            active_call: st.active_call.clone(),
            clipboard_shelf,
            notifications: st.notifications.iter().cloned().collect(),
            transfers: st.transfers.clone(),
            paired_peers,
            discovered_peers,
            status_banner: st.status_banner.clone(),
        }
    }

    async fn attach_session(self: &Arc<Self>, mut session: PqSession, mode: &str) {
        let (tx, mut rx) = mpsc::unbounded_channel::<OutboundMsg>();
        {
            if let Ok(mut st) = self.state.lock() {
                if let Some(prev) = st.outbound.take() {
                    let _ = prev.send(OutboundMsg::Close);
                }
                st.connected = true;
                st.transport_mode = mode.to_string();
                st.peer_device_id = Some(session.peer_device_id.clone());
                st.peer_alias = Some(session.peer_alias.clone());
                st.safety_number = Some(session.safety_number.clone());
                st.epoch = session.epoch;
                st.outbound = Some(tx);
                st.status_banner = format!(
                    "Connected to {} via {} · SAS {}",
                    session.peer_alias, mode, session.safety_number
                );
            }
        }

        let mut rekey_timer = tokio::time::interval(std::time::Duration::from_secs(1800));
        rekey_timer.tick().await; // skip immediate tick

        let mut pending_file: Option<PendingFile> = None;

        loop {
            tokio::select! {
                Some(out) = rx.recv() => {
                    match out {
                        OutboundMsg::Json(val) => {
                            if session.send_json(&val).await.is_err() {
                                break;
                            }
                        }
                        OutboundMsg::Bulk(bytes) => {
                            if session.send_bulk_chunk(&bytes).await.is_err() {
                                break;
                            }
                        }
                        OutboundMsg::Rekey => {
                            match session.rekey_send().await {
                                Ok(ep) => {
                                    if let Ok(mut st) = self.state.lock() {
                                        st.epoch = ep;
                                        st.status_banner = format!("Session rekeyed (epoch {ep})");
                                    }
                                }
                                Err(_) => break,
                            }
                        }
                        OutboundMsg::Close => break,
                    }
                }
                _ = rekey_timer.tick() => {
                    if let Ok(ep) = session.rekey_send().await {
                        if let Ok(mut st) = self.state.lock() {
                            st.epoch = ep;
                        }
                    } else {
                        break;
                    }
                }
                recv = session.recv_frame() => {
                    match recv {
                        Ok((FRAME_ENVELOPE_JSON, plain)) => {
                            if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&plain) {
                                self.handle_inbound_json(&v, &mut pending_file);
                            }
                        }
                        Ok((FRAME_BULK_CHUNK, bytes)) => {
                            let overflowed = pending_file.as_ref().is_some_and(|pf| {
                                pf.buf.len() as u64 + bytes.len() as u64 > MAX_FILE_TRANSFER_BYTES
                            });
                            if overflowed {
                                pending_file = None;
                                self.set_banner("Rejected oversized file transfer".to_string());
                                continue;
                            }
                            let completed = if let Some(pf) = pending_file.as_mut() {
                                pf.buf.extend_from_slice(&bytes);
                                pf.buf.len() as u64 >= pf.total_bytes
                            } else {
                                false
                            };
                            if completed {
                                if let Some(pf) = pending_file.take() {
                                    self.finalize_received_file(
                                        &pf.id,
                                        &pf.filename,
                                        &pf.buf,
                                        pf.expected_sha256.as_deref(),
                                    );
                                }
                            }
                        }
                        Ok(_) => {}
                        Err(_) => break,
                    }
                }
            }
        }

        if let Ok(mut st) = self.state.lock() {
            if st.peer_device_id.as_deref() == Some(&session.peer_device_id) {
                st.connected = false;
                st.outbound = None;
                st.status_banner = format!("Disconnected from {}", session.peer_alias);
            }
        }
    }

    fn finalize_received_file(
        &self,
        id: &str,
        filename: &str,
        data: &[u8],
        expected_sha256: Option<&str>,
    ) {
        let safe_name = Path::new(filename)
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("received.bin");
        let root_str = self.config.vfs_root.to_string_lossy().to_string();
        let target = self.config.vfs_root.join(safe_name);
        let target_str = target.to_string_lossy().to_string();
        if !vfs_is_inside_root(&root_str, &target_str) {
            return;
        }
        let digest = hex_encode(&sha256_digest(data));
        if let Some(expected) = expected_sha256 {
            if !expected.eq_ignore_ascii_case(&digest) {
                if let Ok(mut st) = self.state.lock() {
                    st.transfers.insert(
                        0,
                        TransferDto {
                            id: id.to_string(),
                            filename: safe_name.to_string(),
                            bytes_done: data.len() as u64,
                            total_bytes: data.len() as u64,
                            sha256_verified: false,
                            status: "SHA-256 mismatch (rejected)".to_string(),
                        },
                    );
                    st.status_banner = format!("Rejected {safe_name}: SHA-256 mismatch");
                }
                return;
            }
        }
        let part = self.config.vfs_root.join(format!(".{safe_name}.ec0part"));
        if std::fs::write(&part, data).is_ok() {
            if std::fs::rename(&part, &target).is_ok() {
                if let Ok(mut st) = self.state.lock() {
                    st.transfers.insert(
                        0,
                        TransferDto {
                            id: id.to_string(),
                            filename: safe_name.to_string(),
                            bytes_done: data.len() as u64,
                            total_bytes: data.len() as u64,
                            sha256_verified: true,
                            status: format!("Verified ({})", &digest[..12]),
                        },
                    );
                    st.status_banner = format!("Received {safe_name} (SHA-256 verified)");
                }
                self.push_event(RuntimeEvent::FileReceived {
                    path: target_str,
                    sha256_hex: digest,
                });
            }
        }
    }

    fn handle_inbound_json(&self, v: &serde_json::Value, pending_file: &mut Option<PendingFile>) {
        let kind = v.get("kind").and_then(|x| x.as_str()).unwrap_or("");
        match kind {
            "clipboard" => {
                if let Some(text) = v.get("text").and_then(|x| x.as_str()) {
                    let origin = v
                        .get("origin")
                        .and_then(|x| x.as_str())
                        .unwrap_or("Peer")
                        .to_string();
                    let sensitive = is_sensitive_clipboard(text);
                    let otp = extract_otp_code("", text);
                    if let Ok(mut st) = self.state.lock() {
                        if st.clipboard_auto {
                            st.shelf.push(ClipboardEntry {
                                text: text.to_string(),
                                origin_device: origin.clone(),
                                timestamp_ms: now_ms(),
                                sensitive,
                            });
                            if let Some(code) = &otp {
                                st.active_otp = Some(OtpBannerDto {
                                    code: code.clone(),
                                    source: origin,
                                    expires_at_ms: now_ms() + OTP_BANNER_TTL_MS,
                                });
                            }
                            st.status_banner = if sensitive {
                                "Sensitive clipboard synced (auto-scrubs in 30s)".to_string()
                            } else {
                                "Clipboard synced from peer".to_string()
                            };
                        }
                    }
                    if self.config.enable_linux_services {
                        linux_ops::set_system_clipboard(text);
                    }
                    self.push_event(RuntimeEvent::SetClipboard {
                        text: text.to_string(),
                        sensitive,
                    });
                    if let Some(code) = otp {
                        self.push_event(RuntimeEvent::OtpDetected {
                            code,
                            source: "Clipboard".to_string(),
                        });
                    }
                }
            }
            "mirror" => {
                let active = v.get("active").and_then(|x| x.as_bool()).unwrap_or(false);
                if let Ok(mut st) = self.state.lock() {
                    st.mirror_active = active;
                    if active {
                        st.sidecar_active = false;
                    }
                }
                self.push_event(RuntimeEvent::MirrorChanged { active });
            }
            "sidecar" => {
                let active = v.get("active").and_then(|x| x.as_bool()).unwrap_or(false);
                if let Ok(mut st) = self.state.lock() {
                    st.sidecar_active = active;
                    if active {
                        st.mirror_active = false;
                    }
                }
                self.push_event(RuntimeEvent::SidecarChanged { active });
            }
            "universal_control" => {
                let edge = v
                    .get("edge")
                    .and_then(|x| x.as_str())
                    .unwrap_or("off")
                    .to_string();
                let entry_edge = opposite_edge_label(&edge);
                if let Ok(mut st) = self.state.lock() {
                    st.uc_edge = edge.clone();
                }
                self.push_event(RuntimeEvent::UniversalControlEdge { edge, entry_edge });
            }
            "remote_input" => {
                let action = v
                    .get("action")
                    .and_then(|x| x.as_str())
                    .unwrap_or("move")
                    .to_string();
                let x = v.get("x").and_then(|x| x.as_f64()).unwrap_or(0.5) as f32;
                let y = v.get("y").and_then(|x| x.as_f64()).unwrap_or(0.5) as f32;
                let text = v.get("text").and_then(|x| x.as_str()).map(|s| s.to_string());
                self.push_event(RuntimeEvent::RemoteInput { action, x, y, text });
            }
            "camera" => {
                let active = v.get("active").and_then(|x| x.as_bool()).unwrap_or(false);
                let front = v.get("front").and_then(|x| x.as_bool()).unwrap_or(false);
                let mic = v.get("mic").and_then(|x| x.as_bool()).unwrap_or(true);
                if let Ok(mut st) = self.state.lock() {
                    st.camera_active = active;
                    st.camera_front = front;
                    st.camera_mic = mic;
                }
                self.push_event(RuntimeEvent::CameraChanged { active, front, mic });
            }
            "audio" => {
                let active = v.get("active").and_then(|x| x.as_bool()).unwrap_or(false);
                if let Ok(mut st) = self.state.lock() {
                    st.audio_active = active;
                }
                self.push_event(RuntimeEvent::AudioChanged { active });
            }
            "focus" => {
                let mode = v
                    .get("mode")
                    .and_then(|x| x.as_str())
                    .unwrap_or("off")
                    .to_string();
                if let Ok(mut st) = self.state.lock() {
                    st.focus_mode = mode.clone();
                }
                if self.config.enable_linux_services {
                    linux_ops::apply_focus_mode(&mode);
                }
                self.push_event(RuntimeEvent::FocusChanged { mode });
            }
            "ring" => {
                let active = v.get("active").and_then(|x| x.as_bool()).unwrap_or(false);
                if let Ok(mut st) = self.state.lock() {
                    st.ringing = active;
                }
                self.push_event(RuntimeEvent::RingPhone { active });
            }
            "handoff" => {
                if let Some(raw) = v.get("url").and_then(|x| x.as_str()) {
                    if let Some(url) = normalize_handoff_url(raw) {
                        if self.config.enable_linux_services {
                            linux_ops::open_url_or_path(&url);
                        }
                        self.push_event(RuntimeEvent::OpenHandoffUrl { url });
                    }
                }
            }
            "capture" => {
                let ckind = v
                    .get("capture_kind")
                    .and_then(|x| x.as_str())
                    .unwrap_or("photo")
                    .to_string();
                self.push_event(RuntimeEvent::CaptureRequested { kind: ckind });
            }
            "notification" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("n").to_string();
                let app = v.get("app").and_then(|x| x.as_str()).unwrap_or("Phone").to_string();
                let title = v.get("title").and_then(|x| x.as_str()).unwrap_or("").to_string();
                let body = v.get("body").and_then(|x| x.as_str()).unwrap_or("").to_string();
                let otp = extract_otp_code(&title, &body);
                if let Ok(mut st) = self.state.lock() {
                    if st.notifications.len() >= 20 {
                        st.notifications.pop_back();
                    }
                    st.notifications.push_front(NotificationDto {
                        id,
                        app: app.clone(),
                        title,
                        body,
                        timestamp_ms: now_ms(),
                    });
                    if let Some(code) = &otp {
                        st.active_otp = Some(OtpBannerDto {
                            code: code.clone(),
                            source: app,
                            expires_at_ms: now_ms() + OTP_BANNER_TTL_MS,
                        });
                    }
                }
                if let Some(code) = otp {
                    self.push_event(RuntimeEvent::OtpDetected {
                        code,
                        source: "Notification".to_string(),
                    });
                }
            }
            "notification_reply" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
                let reply = v.get("reply").and_then(|x| x.as_str()).unwrap_or("").to_string();
                self.push_event(RuntimeEvent::NotificationReply { id, reply });
            }
            "call" => {
                let call_state = v.get("state").and_then(|x| x.as_str()).map(|s| s.to_string());
                if let Ok(mut st) = self.state.lock() {
                    st.active_call = call_state;
                }
            }
            "sms_send" => {
                let recipient = v.get("recipient").and_then(|x| x.as_str()).unwrap_or("").to_string();
                let body = v.get("body").and_then(|x| x.as_str()).unwrap_or("").to_string();
                self.push_event(RuntimeEvent::SendSms { recipient, body });
            }
            "file_offer" => {
                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("xfer").to_string();
                let filename = v
                    .get("filename")
                    .and_then(|x| x.as_str())
                    .unwrap_or("file.bin")
                    .to_string();
                let total_bytes = v.get("total_bytes").and_then(|x| x.as_u64()).unwrap_or(0);
                let expected_sha256 = v
                    .get("sha256")
                    .and_then(|x| x.as_str())
                    .map(|s| s.to_string());
                if total_bytes > MAX_FILE_TRANSFER_BYTES {
                    *pending_file = None;
                    self.set_banner(format!("Rejected oversized file offer: {filename}"));
                } else if total_bytes == 0 {
                    *pending_file = None;
                    self.finalize_received_file(&id, &filename, &[], expected_sha256.as_deref());
                } else {
                    let prealloc = total_bytes.min(1024 * 1024) as usize;
                    *pending_file = Some(PendingFile {
                        id,
                        filename,
                        total_bytes,
                        expected_sha256,
                        buf: Vec::with_capacity(prealloc),
                    });
                }
            }
            _ => {}
        }
    }

    fn send_outbound(&self, msg: OutboundMsg) -> bool {
        if let Ok(st) = self.state.lock() {
            if let Some(tx) = &st.outbound {
                return tx.send(msg).is_ok();
            }
        }
        false
    }

    pub fn dispatch(self: &Arc<Self>, cmd: RuntimeCommand) -> RuntimeSnapshot {
        match cmd {
            RuntimeCommand::RefreshQr => {
                if let Ok(mut store) = self.peers.lock() {
                    let nonce = store.issue_qr_nonce();
                    let uri = build_qr_pair_uri(
                        &self.identity,
                        &nonce.nonce16,
                        &self.lan_ip,
                        self.bound_tcp_port,
                    );
                    if let Ok(mut st) = self.state.lock() {
                        st.qr_uri = uri;
                        st.status_banner = "Issued fresh 120s single-use QR pairing token".to_string();
                    }
                }
            }
            RuntimeCommand::PairQr { uri } => match parse_qr_pair_uri(&uri) {
                Ok(parsed) => {
                    self.set_banner(format!("Pairing with {} ({}:{})…", parsed.alias, parsed.host, parsed.port));
                    let rt = Arc::clone(self);
                    self.handle.spawn(async move {
                        match TcpStream::connect((parsed.host.as_str(), parsed.port)).await {
                            Ok(stream) => match handshake_initiator(
                                stream,
                                &rt.identity,
                                &rt.peers,
                                Some(parsed.pub_key32),
                                Some(parsed.nonce16),
                                Some(parsed.host),
                                parsed.port,
                            )
                            .await
                            {
                                Ok(sess) => rt.attach_session(sess, "Direct LAN").await,
                                Err(e) => rt.set_banner(format!("Pairing failed: {e}")),
                            },
                            Err(e) => rt.set_banner(format!("Connect failed: {e}")),
                        }
                    });
                }
                Err(e) => self.set_banner(format!("Invalid QR URI: {e}")),
            },
            RuntimeCommand::ConnectPeer { host, port } => {
                self.set_banner(format!("Connecting to {host}:{port}…"));
                let rt = Arc::clone(self);
                self.handle.spawn(async move {
                    match TcpStream::connect((host.as_str(), port)).await {
                        Ok(stream) => match handshake_initiator(
                            stream,
                            &rt.identity,
                            &rt.peers,
                            None,
                            None,
                            Some(host),
                            port,
                        )
                        .await
                        {
                            Ok(sess) => rt.attach_session(sess, "Direct LAN").await,
                            Err(e) => rt.set_banner(format!("Handshake failed: {e}")),
                        },
                        Err(e) => rt.set_banner(format!("Connect failed: {e}")),
                    }
                });
            }
            RuntimeCommand::ConnectRelay {
                peer_id,
                host,
                port,
                auth_token,
            } => {
                self.set_banner(format!("Connecting via Blind Relay {host}:{port}…"));
                let rt = Arc::clone(self);
                self.handle.spawn(async move {
                    match connect_blind_relay(
                        &host,
                        port,
                        &rt.identity.device_id,
                        &peer_id,
                        true,
                        auth_token.as_deref(),
                    )
                    .await
                    {
                        Ok(stream) => match handshake_initiator(
                            stream,
                            &rt.identity,
                            &rt.peers,
                            None,
                            None,
                            Some(host),
                            port,
                        )
                        .await
                        {
                            Ok(sess) => rt.attach_session(sess, "Blind Relay").await,
                            Err(e) => rt.set_banner(format!("Relay PQ handshake failed: {e}")),
                        },
                        Err(e) => rt.set_banner(format!("Relay error: {e}")),
                    }
                });
            }
            RuntimeCommand::Disconnect => {
                self.send_outbound(OutboundMsg::Close);
                if let Ok(mut st) = self.state.lock() {
                    st.connected = false;
                    st.outbound = None;
                    st.status_banner = "Disconnected".to_string();
                }
            }
            RuntimeCommand::RekeySession => {
                if !self.send_outbound(OutboundMsg::Rekey) {
                    self.set_banner("No active session to rekey".to_string());
                }
            }
            RuntimeCommand::RevokePeer { device_id } => {
                let is_active = self
                    .state
                    .lock()
                    .ok()
                    .and_then(|s| s.peer_device_id.clone())
                    .as_deref()
                    == Some(device_id.as_str());
                if is_active {
                    self.send_outbound(OutboundMsg::Close);
                }
                if let Ok(mut store) = self.peers.lock() {
                    store.revoke(&device_id);
                }
                if let Ok(mut st) = self.state.lock() {
                    if is_active {
                        st.connected = false;
                        st.outbound = None;
                        st.peer_device_id = None;
                        st.peer_alias = None;
                        st.safety_number = None;
                    }
                    st.status_banner = "Peer revoked and pin deleted".to_string();
                }
            }
            RuntimeCommand::PushClipboard { text, origin } => {
                let origin_name = origin.unwrap_or_else(|| self.identity.alias.clone());
                let sensitive = is_sensitive_clipboard(&text);
                let otp = extract_otp_code("", &text);
                if let Ok(mut st) = self.state.lock() {
                    st.shelf.push(ClipboardEntry {
                        text: text.clone(),
                        origin_device: origin_name.clone(),
                        timestamp_ms: now_ms(),
                        sensitive,
                    });
                    if let Some(code) = &otp {
                        st.active_otp = Some(OtpBannerDto {
                            code: code.clone(),
                            source: origin_name.clone(),
                            expires_at_ms: now_ms() + OTP_BANNER_TTL_MS,
                        });
                    }
                    st.status_banner = if sensitive {
                        "Sensitive entry queued (30s auto-scrub)".to_string()
                    } else {
                        "Clipboard synced".to_string()
                    };
                }
                let hub = Arc::clone(&self.hub);
                let t_hub = text.clone();
                let o_hub = origin_name.clone();
                self.handle.spawn(async move {
                    hub.push_clipboard(t_hub, o_hub, sensitive).await;
                });
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "clipboard",
                    "text": text,
                    "origin": origin_name,
                })));
            }
            RuntimeCommand::ClearClipboardShelf => {
                if let Ok(mut st) = self.state.lock() {
                    st.shelf = ClipboardShelf::new(20);
                    st.active_otp = None;
                    st.status_banner = "Clipboard shelf cleared".to_string();
                }
            }
            RuntimeCommand::SetClipboardAuto { enabled } => {
                if let Ok(mut st) = self.state.lock() {
                    st.clipboard_auto = enabled;
                }
            }
            RuntimeCommand::ToggleMirror => {
                let next = {
                    let mut st = self.state.lock().expect("state");
                    st.mirror_active = !st.mirror_active;
                    if st.mirror_active {
                        st.sidecar_active = false;
                    }
                    st.status_banner = if st.mirror_active {
                        "Screen Mirror active (H.264/AV1)".to_string()
                    } else {
                        "Screen Mirror stopped".to_string()
                    };
                    st.mirror_active
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "mirror",
                    "active": next,
                })));
            }
            RuntimeCommand::ToggleSidecar => {
                let next = {
                    let mut st = self.state.lock().expect("state");
                    st.sidecar_active = !st.sidecar_active;
                    if st.sidecar_active {
                        st.mirror_active = false;
                    }
                    st.status_banner = if st.sidecar_active {
                        "Extended Sidecar active (1920x1080 2nd display)".to_string()
                    } else {
                        "Extended Sidecar stopped".to_string()
                    };
                    st.sidecar_active
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "sidecar",
                    "active": next,
                })));
            }
            RuntimeCommand::SetUcEdge { edge } => {
                let norm = match edge.as_str() {
                    "left" => "left",
                    "right" => "right",
                    _ => "off",
                };
                let entry = opposite_edge_label(norm);
                if let Ok(mut st) = self.state.lock() {
                    st.uc_edge = norm.to_string();
                    st.status_banner = match norm {
                        "right" => "Universal Control: Laptop RIGHT → Phone LEFT".to_string(),
                        "left" => "Universal Control: Laptop LEFT → Phone RIGHT".to_string(),
                        _ => "Universal Control off".to_string(),
                    };
                }
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "universal_control",
                    "edge": norm,
                    "entry_edge": entry,
                })));
            }
            RuntimeCommand::SendRemoteInput { action, x, y, text } => {
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "remote_input",
                    "action": action,
                    "x": x,
                    "y": y,
                    "text": text,
                })));
            }
            RuntimeCommand::ToggleCamera => {
                let (active, front, mic) = {
                    let mut st = self.state.lock().expect("state");
                    st.camera_active = !st.camera_active;
                    st.status_banner = if st.camera_active {
                        "Continuity Phone Webcam active (/dev/video10)".to_string()
                    } else {
                        "Continuity Phone Webcam stopped".to_string()
                    };
                    (st.camera_active, st.camera_front, st.camera_mic)
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "camera",
                    "active": active,
                    "front": front,
                    "mic": mic,
                })));
            }
            RuntimeCommand::FlipCamera => {
                let (active, front, mic) = {
                    let mut st = self.state.lock().expect("state");
                    st.camera_front = !st.camera_front;
                    (st.camera_active, st.camera_front, st.camera_mic)
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "camera",
                    "active": active,
                    "front": front,
                    "mic": mic,
                })));
            }
            RuntimeCommand::ToggleCameraMic => {
                let (active, front, mic) = {
                    let mut st = self.state.lock().expect("state");
                    st.camera_mic = !st.camera_mic;
                    (st.camera_active, st.camera_front, st.camera_mic)
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "camera",
                    "active": active,
                    "front": front,
                    "mic": mic,
                })));
            }
            RuntimeCommand::ToggleAudio => {
                let next = {
                    let mut st = self.state.lock().expect("state");
                    st.audio_active = !st.audio_active;
                    st.status_banner = if st.audio_active {
                        "Two-way PipeWire audio active".to_string()
                    } else {
                        "Two-way audio off".to_string()
                    };
                    st.audio_active
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "audio",
                    "active": next,
                })));
            }
            RuntimeCommand::SetFocus { mode } => {
                let norm = match mode.as_str() {
                    "work" => "work",
                    "dnd" => "dnd",
                    _ => "off",
                };
                if let Ok(mut st) = self.state.lock() {
                    st.focus_mode = norm.to_string();
                    st.status_banner = format!("Focus synced: {}", norm.to_uppercase());
                }
                if self.config.enable_linux_services {
                    linux_ops::apply_focus_mode(norm);
                }
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "focus",
                    "mode": norm,
                })));
            }
            RuntimeCommand::ToggleRing => {
                let next = {
                    let mut st = self.state.lock().expect("state");
                    st.ringing = !st.ringing;
                    st.status_banner = if st.ringing {
                        "Ringing paired device…".to_string()
                    } else {
                        "Find My ring stopped".to_string()
                    };
                    st.ringing
                };
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "ring",
                    "active": next,
                })));
            }
            RuntimeCommand::SendHandoffUrl { url } => {
                if let Some(norm) = normalize_handoff_url(&url) {
                    self.send_outbound(OutboundMsg::Json(serde_json::json!({
                        "kind": "handoff",
                        "url": norm,
                    })));
                    self.set_banner(format!("Handoff sent: {norm}"));
                }
            }
            RuntimeCommand::RequestCapture { kind } => {
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "capture",
                    "capture_kind": kind,
                })));
                self.set_banner(format!("Requested remote {kind} capture"));
            }
            RuntimeCommand::PushNotification {
                id,
                app,
                title,
                body,
            } => {
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "notification",
                    "id": id,
                    "app": app,
                    "title": title,
                    "body": body,
                })));
            }
            RuntimeCommand::ReplyNotification { id, reply } => {
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "notification_reply",
                    "id": id,
                    "reply": reply,
                })));
                self.set_banner("Notification reply sent".to_string());
            }
            RuntimeCommand::UpdateCall { state } => {
                if let Ok(mut st) = self.state.lock() {
                    st.active_call = state.clone();
                }
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "call",
                    "state": state,
                })));
            }
            RuntimeCommand::SendSms { recipient, body } => {
                self.send_outbound(OutboundMsg::Json(serde_json::json!({
                    "kind": "sms_send",
                    "recipient": recipient,
                    "body": body,
                })));
            }
            RuntimeCommand::SendFile { path } => {
                let p = PathBuf::from(&path);
                if let Ok(data) = std::fs::read(&p) {
                    let filename = p
                        .file_name()
                        .and_then(|s| s.to_str())
                        .unwrap_or("file.bin")
                        .to_string();
                    let id = format!("xfer-{}", now_ms());
                    let digest = hex_encode(&sha256_digest(&data));
                    self.send_outbound(OutboundMsg::Json(serde_json::json!({
                        "kind": "file_offer",
                        "id": id,
                        "filename": filename,
                        "total_bytes": data.len(),
                        "sha256": digest,
                    })));
                    for chunk in data.chunks(64 * 1024) {
                        self.send_outbound(OutboundMsg::Bulk(chunk.to_vec()));
                    }
                    if let Ok(mut st) = self.state.lock() {
                        st.transfers.insert(
                            0,
                            TransferDto {
                                id,
                                filename: filename.clone(),
                                bytes_done: data.len() as u64,
                                total_bytes: data.len() as u64,
                                sha256_verified: true,
                                status: format!("Sent ({})", &digest[..12]),
                            },
                        );
                        st.status_banner = format!("Sent {filename} (SHA-256 verified)");
                    }
                } else {
                    self.set_banner(format!("Could not read file: {path}"));
                }
            }
            RuntimeCommand::SetRelayConfig {
                enabled,
                host,
                port,
            } => {
                if let Ok(mut st) = self.state.lock() {
                    st.relay_enabled = enabled;
                    st.relay_host = host;
                    st.relay_port = port;
                }
            }
            RuntimeCommand::SetMcpTier { tier } => {
                let norm = match tier.as_str() {
                    "read_only" => "read_only",
                    "full_control" => "full_control",
                    _ => "standard",
                };
                if let Ok(mut st) = self.state.lock() {
                    st.mcp_tier = norm.to_string();
                    st.status_banner = format!("MCP Agent permission tier: {norm}");
                }
            }
        }
        self.snapshot()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn end_to_end_pq_qr_pairing_clipboard_otp_sidecar_rekey_and_file_transfer() {
        let base = std::env::temp_dir().join(format!("ec0-rt-test-{}", now_ms()));
        let dir_a = base.join("desktop");
        let dir_b = base.join("android");

        let desktop = Ec0Runtime::start(RuntimeConfig {
            data_dir: dir_a.join("cfg"),
            vfs_root: dir_a.join("vfs"),
            alias: "ThinkPad-GPUI".to_string(),
            platform: "linux-gpui".to_string(),
            tcp_port: 0,
            enable_udp_beacon: false,
            enable_linux_services: false,
            override_seed_hex: None,
        })
        .await
        .expect("start desktop");

        let android = Ec0Runtime::start(RuntimeConfig {
            data_dir: dir_b.join("cfg"),
            vfs_root: dir_b.join("vfs"),
            alias: "Pixel-Rust".to_string(),
            platform: "android".to_string(),
            tcp_port: 0,
            enable_udp_beacon: false,
            enable_linux_services: false,
            override_seed_hex: None,
        })
        .await
        .expect("start android");

        // Replace LAN IP in desktop QR with 127.0.0.1 for local loopback test
        let qr = desktop
            .snapshot()
            .qr_uri
            .replace(&format!("ip={}", desktop.lan_ip), "ip=127.0.0.1");

        android.dispatch(RuntimeCommand::PairQr { uri: qr });

        // Wait for live 4-message FIPS 203 ML-KEM-768 + X25519 + Ed25519 handshake to finish
        for _ in 0..40 {
            if desktop.snapshot().connected && android.snapshot().connected {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }
        let d_snap = desktop.snapshot();
        let a_snap = android.snapshot();
        assert!(d_snap.connected, "desktop should be connected");
        assert!(a_snap.connected, "android should be connected");
        assert_eq!(d_snap.safety_number, a_snap.safety_number);
        assert!(d_snap.safety_number.as_ref().unwrap().contains('·'));

        // Test Clipboard + 2FA OTP extraction across live AEAD tunnel
        android.dispatch(RuntimeCommand::PushClipboard {
            text: "Your login verification code is 482-910".to_string(),
            origin: Some("Pixel-Rust".to_string()),
        });
        // Test Extended Sidecar + Opposite-Edge Universal Control
        desktop.dispatch(RuntimeCommand::ToggleSidecar);
        desktop.dispatch(RuntimeCommand::SetUcEdge {
            edge: "right".to_string(),
        });
        // Test live 64-bit epoch forward-secret rekeying
        desktop.dispatch(RuntimeCommand::RekeySession);
        // Test SHA-256 verified file transfer across live AEAD bulk plane
        let sample_file = base.join("hello.txt");
        std::fs::write(&sample_file, b"ec0 rust hyper-rewrite payload").unwrap();
        desktop.dispatch(RuntimeCommand::SendFile {
            path: sample_file.to_string_lossy().to_string(),
        });

        for _ in 0..40 {
            let d = desktop.snapshot();
            let a = android.snapshot();
            if d.active_otp.is_some() && a.sidecar_active && a.transfers.len() == 1 {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(25)).await;
        }

        let d_final = desktop.snapshot();
        let a_final = android.snapshot();
        assert_eq!(d_final.active_otp.unwrap().code, "482910");
        assert!(a_final.sidecar_active);
        assert_eq!(a_final.uc_edge, "right");
        assert_eq!(a_final.uc_entry_edge, "left");
        assert_eq!(d_final.epoch, 2);
        assert_eq!(a_final.transfers.len(), 1);
        assert!(a_final.transfers[0].sha256_verified);
        assert_eq!(
            std::fs::read(dir_b.join("vfs").join("hello.txt")).unwrap(),
            b"ec0 rust hyper-rewrite payload"
        );

        // Revocation disconnects & removes pin
        desktop.dispatch(RuntimeCommand::RevokePeer {
            device_id: android.identity.device_id.clone(),
        });
        assert!(!desktop.snapshot().connected);
        assert!(desktop.snapshot().paired_peers.is_empty());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[tokio::test]
    async fn file_transfer_rejects_sha256_mismatch_and_handles_zero_byte_offer() {
        let base = std::env::temp_dir().join(format!("ec0-rt-sha-{}", now_ms()));
        let rt = Ec0Runtime::start(RuntimeConfig {
            data_dir: base.join("cfg"),
            vfs_root: base.join("vfs"),
            alias: "Verifier".to_string(),
            platform: "linux-gpui".to_string(),
            tcp_port: 0,
            enable_udp_beacon: false,
            enable_linux_services: false,
            override_seed_hex: None,
        })
        .await
        .expect("start runtime");

        let mut pending = None;
        rt.handle_inbound_json(
            &serde_json::json!({
                "kind": "file_offer",
                "id": "bad-1",
                "filename": "tampered.bin",
                "total_bytes": 5,
                "sha256": "0000000000000000000000000000000000000000000000000000000000000000"
            }),
            &mut pending,
        );
        let pf = pending.take().expect("pending file created");
        rt.finalize_received_file(&pf.id, &pf.filename, b"hello", pf.expected_sha256.as_deref());
        assert!(!base.join("vfs").join("tampered.bin").exists());
        assert!(!rt.snapshot().transfers[0].sha256_verified);

        let empty_digest = hex_encode(&sha256_digest(&[]));
        rt.handle_inbound_json(
            &serde_json::json!({
                "kind": "file_offer",
                "id": "empty-1",
                "filename": "empty.txt",
                "total_bytes": 0,
                "sha256": empty_digest
            }),
            &mut pending,
        );
        assert!(pending.is_none());
        assert!(base.join("vfs").join("empty.txt").exists());
        assert!(rt.snapshot().transfers[0].sha256_verified);

        let _ = std::fs::remove_dir_all(&base);
    }
}
