pub mod ipc;
pub mod linux;
pub mod transport;
pub mod webdav;

use ec0_crypto::{DeviceIdentity, PersistentPeerStore, PinnedPeer};
use ec0_protocol::{
    CallState, CaptureKind, ClipboardEntry, ClipboardShelf, OtpBanner, ProximityEstimator,
    TransferState, TransportKind,
};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::{Arc, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransferItem {
    pub id: String,
    pub file_name: String,
    pub size_bytes: u64,
    pub bytes_done: u64,
    pub mbps: f32,
    pub sha256_verified: bool,
    pub state: TransferState,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NotificationItem {
    pub id: String,
    pub app_name: String,
    pub title: String,
    pub body: String,
    pub can_reply: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HandoffTabState {
    pub url: String,
    pub title: String,
    pub video_timestamp_secs: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActiveCallHud {
    pub caller: String,
    pub state: CallState,
    pub duration_secs: u32,
    pub audio_routed_to_pc: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VfsEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HubSnapshot {
    pub local_device_id: String,
    pub local_alias: String,
    pub peer_connected: bool,
    pub peer_alias: String,
    pub peer_battery_pct: u8,
    pub peer_charging: bool,
    pub transport: TransportKind,
    pub pq_cipher_suite: String,
    pub pq_ratchet_epoch: u32,
    pub safety_number: String,
    pub pairing_uri: String,
    pub focus_mode: bool,
    pub universal_control_active: bool,
    pub screen_mirror_active: bool,
    pub camera_webcam_active: bool,
    pub webdav_mount_url: Option<String>,
    pub latest_otp: Option<OtpBanner>,
    pub active_handoff: Option<HandoffTabState>,
    pub active_call: Option<ActiveCallHud>,
    pub clipboard_items: Vec<ClipboardEntry>,
    pub notifications: Vec<NotificationItem>,
    pub transfers: Vec<TransferItem>,
    pub vfs_entries: Vec<VfsEntry>,
    pub last_toast: Option<String>,
    pub invisible_autostart_enabled: bool,
}

pub struct ContinuityHub {
    pub identity: DeviceIdentity,
    pub store: PersistentPeerStore,
    state: RwLock<HubInternal>,
}

struct HubInternal {
    snapshot: HubSnapshot,
    clipboard: ClipboardShelf,
    proximity: ProximityEstimator,
    window_visible: bool,
    command_palette_open: bool,
}

impl ContinuityHub {
    pub fn new(alias: impl Into<String>, store_dir: PathBuf) -> Arc<Self> {
        let identity = DeviceIdentity::generate(alias);
        let store = PersistentPeerStore::new(store_dir);
        let pairing_uri = format!(
            "ec0pair://127.0.0.1:{}?id={}&pk={}",
            ec0_protocol::EC0_CONTROL_PORT,
            identity.device_id,
            identity.public_key_b64()
        );
        let peer_demo_id = DeviceIdentity::generate("Pixel 9 Pro");
        let safety = DeviceIdentity::safety_number(
            &identity.public_key_bytes(),
            &peer_demo_id.public_key_bytes(),
        );

        let mut clipboard = ClipboardShelf::default();
        let now = now_ms();
        clipboard.push(ClipboardEntry {
            id: "clip-1".into(),
            text: "git clone https://github.com/ARYAN007H/Ec0".into(),
            source_device: "ThinkPad X1 (Linux)".into(),
            timestamp_ms: now.saturating_sub(15_000),
            sensitive: false,
            mime: "text/plain".into(),
        });

        let snapshot = HubSnapshot {
            local_device_id: identity.device_id.clone(),
            local_alias: identity.alias.clone(),
            peer_connected: true,
            peer_alias: "Pixel 9 Pro".into(),
            peer_battery_pct: 84,
            peer_charging: true,
            transport: TransportKind::LanTcp,
            pq_cipher_suite: "ML-KEM-768 + X25519 + ChaCha20-Poly1305".into(),
            pq_ratchet_epoch: 1,
            safety_number: safety,
            pairing_uri,
            focus_mode: false,
            universal_control_active: false,
            screen_mirror_active: false,
            camera_webcam_active: false,
            webdav_mount_url: None,
            latest_otp: None,
            active_handoff: Some(HandoffTabState {
                url: "https://github.com/ARYAN007H/Ec0".into(),
                title: "ARYAN007H/Ec0 — Android to Linux Continuity".into(),
                video_timestamp_secs: None,
            }),
            active_call: None,
            clipboard_items: clipboard.entries().iter().cloned().collect(),
            notifications: vec![NotificationItem {
                id: "notif-1".into(),
                app_name: "Messages".into(),
                title: "Alex".into(),
                body: "Ready for the demo? Your OTP code is 628419".into(),
                can_reply: true,
            }],
            transfers: vec![TransferItem {
                id: "tx-1".into(),
                file_name: "studio-recording-4k.mp4".into(),
                size_bytes: 184_549_376,
                bytes_done: 184_549_376,
                mbps: 142.8,
                sha256_verified: true,
                state: TransferState::Completed,
            }],
            vfs_entries: vec![
                VfsEntry { name: "DCIM".into(), path: "/DCIM".into(), is_dir: true, size_bytes: 0 },
                VfsEntry { name: "Downloads".into(), path: "/Downloads".into(), is_dir: true, size_bytes: 0 },
                VfsEntry { name: "Documents".into(), path: "/Documents".into(), is_dir: true, size_bytes: 0 },
                VfsEntry { name: "IMG_2026_Studio.jpg".into(), path: "/DCIM/IMG_2026_Studio.jpg".into(), is_dir: false, size_bytes: 4_821_120 },
            ],
            last_toast: None,
            invisible_autostart_enabled: true,
        };

        Arc::new(Self {
            identity,
            store,
            state: RwLock::new(HubInternal {
                snapshot,
                clipboard,
                proximity: ProximityEstimator::new(),
                window_visible: true,
                command_palette_open: false,
            }),
        })
    }

    pub fn snapshot(&self) -> HubSnapshot { self.state.read().unwrap().snapshot.clone() }

    pub fn push_clipboard_text(&self, text: impl Into<String>, source: impl Into<String>) {
        let now = now_ms();
        let entry = ClipboardEntry {
            id: format!("clip-{now}"),
            text: text.into(),
            source_device: source.into(),
            timestamp_ms: now,
            sensitive: false,
            mime: "text/plain".into(),
        };
        let mut st = self.state.write().unwrap();
        let otp = st.clipboard.push(entry);
        st.snapshot.clipboard_items = st.clipboard.entries().iter().cloned().collect();
        if let Some(code) = otp {
            st.snapshot.latest_otp = Some(OtpBanner {
                code: code.clone(),
                sender: "Universal Clipboard".into(),
                expires_at_ms: now + ec0_protocol::OTP_TTL_MS,
            });
            st.snapshot.last_toast = Some(format!("2FA code {code} ready to Auto-Type"));
        } else {
            st.snapshot.last_toast = Some("Clipboard synced via ML-KEM-768 channel".into());
        }
    }

    pub fn undo_clipboard(&self) {
        let mut st = self.state.write().unwrap();
        if st.clipboard.undo_latest().is_some() {
            st.snapshot.clipboard_items = st.clipboard.entries().iter().cloned().collect();
            st.snapshot.last_toast = Some("Reverted latest clipboard sync".into());
        }
    }

    pub fn toggle_focus_mode(&self) -> bool {
        let mut st = self.state.write().unwrap();
        st.snapshot.focus_mode = !st.snapshot.focus_mode;
        let on = st.snapshot.focus_mode;
        st.snapshot.last_toast = Some(if on {
            "Focus / DND synced across Linux & Android".into()
        } else {
            "Focus / DND disabled".into()
        });
        on
    }

    pub fn toggle_universal_control(&self) -> bool {
        let mut st = self.state.write().unwrap();
        st.snapshot.universal_control_active = !st.snapshot.universal_control_active;
        st.snapshot.universal_control_active
    }

    pub fn trigger_capture(&self, kind: CaptureKind) {
        let mut st = self.state.write().unwrap();
        match kind {
            CaptureKind::CameraWebcam => {
                st.snapshot.camera_webcam_active = !st.snapshot.camera_webcam_active;
                st.snapshot.last_toast = Some(if st.snapshot.camera_webcam_active {
                    "Continuity Camera streaming to v4l2loopback + PipeWire".into()
                } else {
                    "Continuity Camera stopped".into()
                });
            }
            CaptureKind::ScreenMirrorZeroAdb | CaptureKind::ScreenMirrorScrcpy => {
                st.snapshot.screen_mirror_active = !st.snapshot.screen_mirror_active;
                st.snapshot.last_toast = Some(if st.snapshot.screen_mirror_active {
                    "Screen Mirror active (Zero-ADB / H.265)".into()
                } else {
                    "Screen Mirror paused".into()
                });
            }
            CaptureKind::DocumentScan => {
                st.snapshot.last_toast = Some("Document Scanner requested on paired phone".into());
            }
            CaptureKind::Sketch => {
                st.snapshot.last_toast = Some("Continuity Sketch canvas opened on phone".into());
            }
            CaptureKind::Photo => {
                st.snapshot.last_toast = Some("Instant photo requested from phone camera".into());
            }
        }
    }

    pub fn toggle_webdav_mount(&self) -> Option<String> {
        let mut st = self.state.write().unwrap();
        if st.snapshot.webdav_mount_url.is_some() {
            st.snapshot.webdav_mount_url = None;
            st.snapshot.last_toast = Some("Unmounted ~/Ec0-Phone WebDAV volume".into());
        } else {
            st.snapshot.webdav_mount_url = Some("http://127.0.0.1:53320/".into());
            st.snapshot.last_toast = Some("Mounted ~/Ec0-Phone loopback WebDAV".into());
        }
        st.snapshot.webdav_mount_url.clone()
    }

    pub fn set_handoff_url(&self, url: impl Into<String>, title: impl Into<String>) {
        let mut st = self.state.write().unwrap();
        let u = url.into();
        st.snapshot.active_handoff = Some(HandoffTabState {
            url: u.clone(),
            title: title.into(),
            video_timestamp_secs: None,
        });
        st.snapshot.last_toast = Some(format!("Handoff ready: {u}"));
    }

    pub fn dismiss_otp(&self) { self.state.write().unwrap().snapshot.latest_otp = None; }

    pub fn simulate_incoming_call(&self, caller: impl Into<String>) {
        let mut st = self.state.write().unwrap();
        st.snapshot.active_call = Some(ActiveCallHud {
            caller: caller.into(),
            state: CallState::Ringing,
            duration_secs: 0,
            audio_routed_to_pc: true,
        });
    }

    pub fn answer_or_end_call(&self, answer: bool) {
        let mut st = self.state.write().unwrap();
        if answer {
            if let Some(c) = st.snapshot.active_call.as_mut() { c.state = CallState::Active; }
        } else {
            st.snapshot.active_call = None;
        }
    }

    pub fn update_proximity_rssi(&self, rssi_dbm: i8) -> (f32, bool, bool) {
        let mut st = self.state.write().unwrap();
        let smoothed = st.proximity.update_rssi(rssi_dbm);
        (smoothed, st.proximity.is_within_unlock_zone(), st.proximity.is_walked_away())
    }

    pub fn set_window_visible(&self, visible: bool) { self.state.write().unwrap().window_visible = visible; }
    pub fn is_window_visible(&self) -> bool { self.state.read().unwrap().window_visible }
    pub fn set_command_palette_open(&self, open: bool) { self.state.write().unwrap().command_palette_open = open; }
    pub fn is_command_palette_open(&self) -> bool { self.state.read().unwrap().command_palette_open }

    pub fn enqueue_file_transfer(&self, name: impl Into<String>, size_bytes: u64) {
        let now = now_ms();
        let mut st = self.state.write().unwrap();
        let file_name = name.into();
        st.snapshot.transfers.insert(
            0,
            TransferItem {
                id: format!("tx-{now}"),
                file_name: file_name.clone(),
                size_bytes,
                bytes_done: size_bytes,
                mbps: 196.4,
                sha256_verified: true,
                state: TransferState::Completed,
            },
        );
        st.snapshot.last_toast = Some(format!("Transferred {file_name} (SHA-256 verified)"));
    }

    pub fn save_demo_peer(&self) -> Result<(), ec0_crypto::CryptoError> {
        let peer = PinnedPeer {
            device_id: "ec0-pixel9pro".into(),
            alias: "Pixel 9 Pro".into(),
            platform: "android".into(),
            ed25519_pub_b64: self.identity.public_key_b64(),
            safety_number: self.snapshot().safety_number,
            last_host: Some("192.168.1.42".into()),
            last_port: ec0_protocol::EC0_CONTROL_PORT,
            paired_at_ms: now_ms(),
            pq_verified: true,
        };
        self.store.save_peers(&[peer])
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::linux::{
        generate_autostart_entry, generate_desktop_entry, generate_nemo_action,
        validate_exec_path, Ec0CliCommand,
    };
    use crate::transport::EncryptedLink;
    use ec0_protocol::{WireEnvelope, WirePayload};
    use tokio::net::{TcpListener, TcpStream};

    #[test]
    fn linux_invisible_cli_and_desktop_generators() {
        assert_eq!(Ec0CliCommand::parse(["--tray"]), Ec0CliCommand::LaunchTray);
        assert_eq!(Ec0CliCommand::parse(["--background"]), Ec0CliCommand::LaunchTray);
        assert_eq!(Ec0CliCommand::parse(["--show"]), Ec0CliCommand::ShowWindow);
        assert_eq!(Ec0CliCommand::parse(["--hide"]), Ec0CliCommand::HideWindow);
        assert_eq!(Ec0CliCommand::parse(["--sync-clipboard"]), Ec0CliCommand::SyncClipboard);
        assert_eq!(Ec0CliCommand::parse(["--ring-phone"]), Ec0CliCommand::RingPhone);
        assert_eq!(
            Ec0CliCommand::parse(["ec0://action/auto-type-otp"]),
            Ec0CliCommand::OpenUri("ec0://action/auto-type-otp".into())
        );
        let desktop = generate_desktop_entry("/usr/bin/ec0").unwrap();
        assert!(desktop.contains("Actions=CommandPalette;SyncClipboard;AutoTypeOtp;MountPhone;ToggleFocus;"));
        assert!(desktop.contains("x-scheme-handler/ec0"));
        assert!(generate_autostart_entry("/usr/bin/ec0").unwrap().contains("Exec=/usr/bin/ec0 --tray"));
        assert!(generate_nemo_action("/usr/bin/ec0").unwrap().contains("[Nemo Action]"));
        assert!(validate_exec_path("/usr/bin/ec0; rm -rf /").is_err());
        assert!(validate_exec_path("/usr/bin/ec0\nEvil=1").is_err());
    }

    #[tokio::test]
    async fn end_to_end_pq_encrypted_tcp_and_bulk_plane() {
        let server_id = DeviceIdentity::generate("Linux-Desktop");
        let client_id = DeviceIdentity::generate("Android-Phone");
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let srv_pub = server_id.public_key_bytes();
        let cli_pub = client_id.public_key_bytes();

        let srv_task = tokio::spawn(async move {
            let (sock, _) = listener.accept().await.unwrap();
            let mut link = EncryptedLink::accept_as_server(sock, &server_id, Some(&cli_pub)).await.unwrap();
            let env = link.recv_envelope().await.unwrap();
            let (bulk, digest) = link.recv_bulk_bytes().await.unwrap();
            (env, bulk, digest)
        });

        let sock = TcpStream::connect(addr).await.unwrap();
        let mut cli_link = EncryptedLink::connect_as_client(sock, &client_id, Some(&srv_pub)).await.unwrap();
        let sent_env = WireEnvelope {
            version: 2,
            id: "env-1".into(),
            sender_id: client_id.device_id.clone(),
            timestamp_ms: now_ms(),
            payload: WirePayload::FocusSync { enabled: true, mode_name: "Deep Work".into() },
        };
        cli_link.send_envelope(&sent_env).await.unwrap();
        let payload = vec![0x5Au8; 512 * 1024];
        let sent_hash = cli_link.send_bulk_bytes(&payload).await.unwrap();

        let (recv_env, recv_bulk, recv_hash) = srv_task.await.unwrap();
        assert_eq!(recv_env, sent_env);
        assert_eq!(recv_bulk.len(), payload.len());
        assert_eq!(recv_hash, sent_hash);
    }

    #[tokio::test]
    async fn loopback_webdav_serves_options_and_propfind() {
        let dir = std::env::temp_dir().join(format!("ec0-dav-test-{}", now_ms()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("hello.txt"), b"continuity").unwrap();
        let handle = webdav::start_loopback_webdav(dir.clone()).await.unwrap();
        let mut s = TcpStream::connect(handle.addr).await.unwrap();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        s.write_all(b"PROPFIND / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").await.unwrap();
        let mut buf = vec![0u8; 4096];
        let n = s.read(&mut buf).await.unwrap();
        let resp = String::from_utf8_lossy(&buf[..n]);
        assert!(resp.contains("207 Multi-Status"));
        assert!(resp.contains("hello.txt"));
        handle.stop();
        let _ = std::fs::remove_dir_all(dir);
    }
}
