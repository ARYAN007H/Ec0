//! `ec0-protocol`: Wire Envelopes, Universal Clipboard, 2FA OTP Sniffer, Resumable Bulk Transfer,
//! VFS Path Guard, Continuity States, LocalSend v2 & KDE Connect Compatibility, and QR Pairing.

use qrcode::QrCode;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::path::{Component, Path, PathBuf};
use thiserror::Error;

pub const EC0_CONTROL_PORT: u16 = 53318;
pub const EC0_BULK_PORT: u16 = 53319;
pub const EC0_MDNS_SERVICE: &str = "_ec0._tcp.local.";
pub const CLIPBOARD_SHELF_LIMIT: usize = 20;
pub const OTP_TTL_MS: u64 = 60_000;

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("Rate limit exceeded")]
    RateLimited,
    #[error("Unsafe VFS path rejected: {0}")]
    UnsafeVfsPath(String),
    #[error("Invalid share URI or payload: {0}")]
    InvalidShare(String),
    #[error("Serialization error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct WireEnvelope {
    pub version: u8,
    pub id: String,
    pub sender_id: String,
    pub timestamp_ms: u64,
    pub payload: WirePayload,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum WirePayload {
    Heartbeat {
        battery_pct: u8,
        charging: bool,
        wifi_ssid: String,
        active_transport: TransportKind,
        pq_epoch: u32,
    },
    ClipboardSync { item: ClipboardEntry },
    OtpDetected { code: String, sender: String, preview: String, expires_at_ms: u64 },
    HandoffTab { url: String, title: String, video_timestamp_secs: Option<u32> },
    NotificationRelay { id: String, app_name: String, title: String, body: String, can_reply: bool },
    NotificationReply { notification_id: String, reply_text: String },
    SmsMessage { thread_id: String, sender: String, body: String, timestamp_ms: u64, outgoing: bool },
    CallStateUpdate { call_id: String, caller: String, state: CallState, duration_secs: u32, audio_routed_to_pc: bool },
    FocusSync { enabled: bool, mode_name: String },
    UniversalControlInput { dx: f32, dy: f32, scroll_y: f32, button_mask: u8, key_code: Option<u32> },
    FileTransferOffer { transfer_id: String, file_name: String, size_bytes: u64, sha256_hex: String, resume_offset: u64 },
    FileTransferProgress { transfer_id: String, bytes_done: u64, total_bytes: u64, mbps: f32, state: TransferState },
    ContinuityCaptureRequest { kind: CaptureKind },
    ScreenshotPreview { file_name: String, width: u32, height: u32, size_bytes: u64 },
    RemoteCommand { action: RemoteAction },
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum TransportKind { UsbDirect, WifiDirect, LanTcp, Offline }

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CallState { Idle, Ringing, Active, Ended }

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum TransferState { Queued, Transferring, VerifyingSha256, Completed, Failed }

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CaptureKind { CameraWebcam, Photo, DocumentScan, Sketch, ScreenMirrorZeroAdb, ScreenMirrorScrcpy }

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum RemoteAction {
    LockPc,
    RingPhone,
    ToggleFocus,
    AutoTypeOtp { code: String },
    MountPhoneWebDav,
    UnmountPhoneWebDav,
    UnlockDesktopBiometric { challenge: String, signature_b64: String },
}

pub struct TokenBucketRateLimiter {
    capacity: f64,
    tokens: f64,
    refill_per_sec: f64,
    last_ms: u64,
}

impl TokenBucketRateLimiter {
    pub fn new(capacity: f64, refill_per_sec: f64, now_ms: u64) -> Self {
        Self { capacity, tokens: capacity, refill_per_sec, last_ms: now_ms }
    }

    pub fn try_acquire(&mut self, now_ms: u64, cost: f64) -> Result<(), ProtocolError> {
        let elapsed_secs = now_ms.saturating_sub(self.last_ms) as f64 / 1000.0;
        self.tokens = (self.tokens + elapsed_secs * self.refill_per_sec).min(self.capacity);
        self.last_ms = now_ms;
        if self.tokens >= cost {
            self.tokens -= cost;
            Ok(())
        } else {
            Err(ProtocolError::RateLimited)
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipboardEntry {
    pub id: String,
    pub text: String,
    pub source_device: String,
    pub timestamp_ms: u64,
    pub sensitive: bool,
    pub mime: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct OtpBanner {
    pub code: String,
    pub sender: String,
    pub expires_at_ms: u64,
}

pub struct ClipboardShelf {
    items: VecDeque<ClipboardEntry>,
    limit: usize,
}

impl Default for ClipboardShelf {
    fn default() -> Self { Self::new(CLIPBOARD_SHELF_LIMIT) }
}

impl ClipboardShelf {
    pub fn new(limit: usize) -> Self {
        Self { items: VecDeque::with_capacity(limit), limit }
    }

    pub fn push(&mut self, mut entry: ClipboardEntry) -> Option<String> {
        if looks_sensitive(&entry.text) {
            entry.sensitive = true;
        }
        let otp = extract_2fa_otp(&entry.text);
        if self.items.front().map(|e| e.text == entry.text).unwrap_or(false) {
            return otp;
        }
        self.items.push_front(entry);
        while self.items.len() > self.limit {
            self.items.pop_back();
        }
        otp
    }

    pub fn undo_latest(&mut self) -> Option<ClipboardEntry> { self.items.pop_front() }

    pub fn scrub_expired_sensitive(&mut self, now_ms: u64, max_age_ms: u64) -> usize {
        let before = self.items.len();
        self.items.retain(|e| !e.sensitive || now_ms.saturating_sub(e.timestamp_ms) <= max_age_ms);
        before - self.items.len()
    }

    pub fn entries(&self) -> &VecDeque<ClipboardEntry> { &self.items }
}

pub fn looks_sensitive(text: &str) -> bool {
    let t = text.trim();
    if t.contains("-----BEGIN") && t.contains("PRIVATE KEY") { return true; }
    if t.starts_with("eyJ") && t.matches('.').count() == 2 && t.len() > 40 { return true; }
    if t.starts_with("ghp_") || t.starts_with("github_pat_") || t.starts_with("sk-") { return true; }
    let digits_only: String = t.chars().filter(|c| c.is_ascii_digit()).collect();
    if (13..=19).contains(&digits_only.len()) && t.chars().all(|c| c.is_ascii_digit() || c == ' ' || c == '-') {
        return luhn_check(&digits_only);
    }
    false
}

fn luhn_check(digits: &str) -> bool {
    let mut sum = 0u32;
    for (idx, ch) in digits.chars().rev().enumerate() {
        let mut d = ch.to_digit(10).unwrap_or(0);
        if idx % 2 == 1 {
            d *= 2;
            if d > 9 { d -= 9; }
        }
        sum += d;
    }
    sum % 10 == 0
}

pub fn extract_2fa_otp(text: &str) -> Option<String> {
    let lower = text.to_ascii_lowercase();
    let has_otp_keyword = [
        "otp", "code", "verify", "verification", "passcode", "security", "login", "sign-in", "2fa", "pin",
    ]
    .iter()
    .any(|kw| lower.contains(kw));
    if !has_otp_keyword {
        return None;
    }
    for token in text.split(|c: char| !c.is_ascii_alphanumeric() && c != '-') {
        let trimmed = token.trim_start_matches(|c: char| c.is_ascii_alphabetic() || c == '-');
        let clean: String = trimmed.chars().filter(|c| c.is_ascii_digit()).collect();
        if (4..=8).contains(&clean.len()) && trimmed.chars().all(|c| c.is_ascii_digit() || c == '-') {
            return Some(clean);
        }
    }
    None
}

pub fn sanitize_vfs_path(root: &Path, requested: &str) -> Result<PathBuf, ProtocolError> {
    if requested.contains('\0') || requested.contains('\\') {
        return Err(ProtocolError::UnsafeVfsPath(requested.to_string()));
    }
    let rel = Path::new(requested.trim_start_matches('/'));
    let mut clean = PathBuf::from(root);
    for comp in rel.components() {
        match comp {
            Component::Normal(seg) => clean.push(seg),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(ProtocolError::UnsafeVfsPath(requested.to_string()));
            }
        }
    }
    Ok(clean)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum QuickShareDecision {
    HandoffUrl(String),
    ClipboardText(String),
    FileTransfer { uris: Vec<String> },
    OpenPairingUi,
}

pub fn route_quick_share(
    is_paired: bool,
    shared_text: Option<&str>,
    shared_uris: &[String],
) -> QuickShareDecision {
    if !is_paired {
        return QuickShareDecision::OpenPairingUi;
    }
    if !shared_uris.is_empty() {
        let safe: Vec<String> = shared_uris
            .iter()
            .filter(|u| u.starts_with("content://") && !u.contains(".."))
            .cloned()
            .collect();
        if !safe.is_empty() {
            return QuickShareDecision::FileTransfer { uris: safe };
        }
    }
    if let Some(txt) = shared_text.map(str::trim).filter(|s| !s.is_empty()) {
        if (txt.starts_with("https://") || txt.starts_with("http://"))
            && !txt.contains(char::is_whitespace)
        {
            return QuickShareDecision::HandoffUrl(txt.to_string());
        }
        return QuickShareDecision::ClipboardText(txt.to_string());
    }
    QuickShareDecision::OpenPairingUi
}

#[derive(Debug, Clone)]
pub struct ProximityEstimator {
    smoothed_rssi: f32,
    initialized: bool,
}

impl Default for ProximityEstimator {
    fn default() -> Self { Self::new() }
}

impl ProximityEstimator {
    pub fn new() -> Self { Self { smoothed_rssi: -90.0, initialized: false } }

    pub fn update_rssi(&mut self, rssi_dbm: i8) -> f32 {
        let sample = rssi_dbm as f32;
        if !self.initialized {
            self.smoothed_rssi = sample;
            self.initialized = true;
        } else {
            self.smoothed_rssi = 0.25 * sample + 0.75 * self.smoothed_rssi;
        }
        self.smoothed_rssi
    }

    pub fn is_within_unlock_zone(&self) -> bool { self.initialized && self.smoothed_rssi >= -62.0 }
    pub fn is_walked_away(&self) -> bool { self.initialized && self.smoothed_rssi <= -82.0 }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct LocalSendAnnouncement {
    pub alias: String,
    pub version: String,
    pub device_model: String,
    pub device_type: String,
    pub fingerprint: String,
    pub port: u16,
    pub protocol: String,
    pub announce: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct KdeConnectPacket {
    pub id: u64,
    #[serde(rename = "type")]
    pub packet_type: String,
    pub body: serde_json::Value,
}

pub fn sha256_hex(data: &[u8]) -> String { hex::encode(Sha256::digest(data)) }

pub fn generate_qr_matrix(uri: &str) -> Result<Vec<Vec<bool>>, ProtocolError> {
    let code = QrCode::new(uri.as_bytes()).map_err(|e| ProtocolError::InvalidShare(e.to_string()))?;
    let w = code.width();
    let mut rows = vec![vec![false; w]; w];
    for (y, row) in rows.iter_mut().enumerate() {
        for (x, cell) in row.iter_mut().enumerate() {
            *cell = code[(x, y)] == qrcode::Color::Dark;
        }
    }
    Ok(rows)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn otp_sniffer_and_clipboard_shelf() {
        let mut shelf = ClipboardShelf::default();
        let otp = shelf.push(ClipboardEntry {
            id: "1".into(),
            text: "Your GitHub verification code is G-849201. Do not share.".into(),
            source_device: "Pixel".into(),
            timestamp_ms: 1_000,
            sensitive: false,
            mime: "text/plain".into(),
        });
        assert_eq!(otp.as_deref(), Some("849201"));

        shelf.push(ClipboardEntry {
            id: "2".into(),
            text: "ghp_secretToken1234567890".into(),
            source_device: "Linux".into(),
            timestamp_ms: 1_000,
            sensitive: false,
            mime: "text/plain".into(),
        });
        assert!(shelf.entries().front().unwrap().sensitive);
        assert_eq!(shelf.scrub_expired_sensitive(70_000, 30_000), 1);
    }

    #[test]
    fn vfs_path_guard_blocks_traversal() {
        let root = Path::new("/tmp/ec0-vfs");
        assert!(sanitize_vfs_path(root, "DCIM/Camera/IMG_001.jpg").is_ok());
        assert!(sanitize_vfs_path(root, "../etc/passwd").is_err());
        assert!(sanitize_vfs_path(root, "DCIM/../../etc/shadow").is_err());
        assert!(sanitize_vfs_path(root, "bad\0path").is_err());
    }

    #[test]
    fn quick_share_routes_urls_files_and_text() {
        assert_eq!(
            route_quick_share(true, Some("https://rust-lang.org"), &[]),
            QuickShareDecision::HandoffUrl("https://rust-lang.org".into())
        );
        assert_eq!(
            route_quick_share(true, Some("hello world"), &[]),
            QuickShareDecision::ClipboardText("hello world".into())
        );
        assert_eq!(
            route_quick_share(true, None, &["content://media/external/images/1".into()]),
            QuickShareDecision::FileTransfer { uris: vec!["content://media/external/images/1".into()] }
        );
        assert_eq!(
            route_quick_share(false, Some("https://rust-lang.org"), &[]),
            QuickShareDecision::OpenPairingUi
        );
    }

    #[test]
    fn qr_matrix_builds_cleanly() {
        let m = generate_qr_matrix("ec0pair://192.168.1.42:53318?pk=abc").unwrap();
        assert!(m.len() >= 21);
        assert_eq!(m.len(), m[0].len());
    }
}
