//! Zero-allocation protocol helpers, 2FA OTP sniffer, VFS path containment guard,
//! 20-item clipboard shelf, and bounded Continuity wire envelopes for ec0.
//!
//! Semantically identical to Kotlin `OtpCodeExtractor` and `VfsPathGuard`.

use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

pub mod clipboard_vault;
pub mod document_ocr;
pub mod handoff;
pub mod notifications;
pub mod webcam;

pub use clipboard_vault::{
    classify_clipboard, is_sensitive_clipboard, ClipboardKind, ClipboardVault, ClipboardVaultItem,
    DEFAULT_SENSITIVE_TTL_MS,
};
pub use document_ocr::{
    build_ocr_result, detect_document_bounds, enhance_document_contrast, DocumentBounds,
    DocumentOcrResult, GrayscaleImage,
};
pub use handoff::{TabHandoffHistory, TabHandoffPayload};
pub use notifications::{
    ActionDispatchReceipt, NotificationAction, NotificationActionKind, NotificationPriority,
    NotificationRouter, NotificationRoutingRule, NotificationThreadSummary, RelayedNotification,
    RouteDisposition,
};
pub use webcam::{WebcamControlPatch, WebcamLens, WebcamStudioPreset, WebcamStudioState};

pub const MAX_VFS_PATH_CHARS: usize = 4096;
pub const MAX_WIRE_ENVELOPE_BYTES: usize = 64 * 1024;

const OTP_CONTEXT_KEYWORDS: &[&str] = &[
    "code",
    "otp",
    "verification",
    "verify",
    "passcode",
    "2fa",
    "security",
    "login",
    "log in",
    "sign in",
    "signin",
    "sign-in",
    "authenticate",
    "auth",
    "one-time",
    "onetime",
    "token",
    "pin",
];

/// Zero-regex 2FA / OTP verification code extractor matching Kotlin `OtpCodeExtractor`.
/// Supports plain 4..8 digit codes, `G-482910`, `482-910`, and `482 910`.
pub fn extract_otp_code(title: &str, body: &str) -> Option<String> {
    let mut combined = String::with_capacity(title.len() + 1 + body.len());
    combined.push_str(title);
    combined.push(' ');
    combined.push_str(body);

    let lower = combined.to_ascii_lowercase();
    if !OTP_CONTEXT_KEYWORDS.iter().any(|kw| lower.contains(kw)) {
        return None;
    }

    let bytes = combined.as_bytes();
    let len = bytes.len();

    // Pass 1: grouped 3+3 codes (e.g. `482-910`, `482 910`, `G-482-910`)
    for i in 0..len {
        let mut start = i;
        if start + 2 <= len && bytes[start] == b'G' && bytes[start + 1] == b'-' {
            if start > 0 && is_prev_disallowed(bytes[start - 1], false) {
                continue;
            }
            start += 2;
        } else if start > 0 && is_prev_disallowed(bytes[start - 1], false) {
            continue;
        }
        if start + 7 <= len
            && bytes[start].is_ascii_digit()
            && bytes[start + 1].is_ascii_digit()
            && bytes[start + 2].is_ascii_digit()
            && (bytes[start + 3] == b'-' || bytes[start + 3] == b' ')
            && bytes[start + 4].is_ascii_digit()
            && bytes[start + 5].is_ascii_digit()
            && bytes[start + 6].is_ascii_digit()
        {
            let after = start + 7;
            if after == len || !is_next_disallowed(bytes[after]) {
                let mut code = String::with_capacity(6);
                code.push(bytes[start] as char);
                code.push(bytes[start + 1] as char);
                code.push(bytes[start + 2] as char);
                code.push(bytes[start + 4] as char);
                code.push(bytes[start + 5] as char);
                code.push(bytes[start + 6] as char);
                return Some(code);
            }
        }
    }

    // Pass 2: contiguous 4..8 digit codes (prefer 6-digit, skip 202x years)
    let mut fallback: Option<String> = None;
    let mut i = 0;
    while i < len {
        let mut digit_start = i;
        let has_g_prefix =
            i + 2 < len && bytes[i] == b'G' && bytes[i + 1] == b'-' && bytes[i + 2].is_ascii_digit();
        if has_g_prefix {
            if i > 0 && is_prev_disallowed(bytes[i - 1], true) {
                i += 1;
                continue;
            }
            digit_start = i + 2;
        } else {
            if !bytes[i].is_ascii_digit() {
                i += 1;
                continue;
            }
            if i > 0 && is_prev_disallowed(bytes[i - 1], true) {
                while i < len && bytes[i].is_ascii_digit() {
                    i += 1;
                }
                continue;
            }
        }

        let mut j = digit_start;
        while j < len && bytes[j].is_ascii_digit() {
            j += 1;
        }
        let dlen = j - digit_start;
        let valid_after = j == len || !is_next_disallowed(bytes[j]);
        if valid_after && (4..=8).contains(&dlen) {
            let candidate = &combined[digit_start..j];
            if dlen == 6 {
                return Some(candidate.to_string());
            }
            if fallback.is_none() && !(dlen == 4 && candidate.starts_with("202")) {
                fallback = Some(candidate.to_string());
            }
        }
        i = j;
    }

    fallback
}

#[inline]
fn is_prev_disallowed(b: u8, disallow_dash: bool) -> bool {
    b.is_ascii_alphanumeric() || b == b'$' || (disallow_dash && b == b'-')
}

#[inline]
fn is_next_disallowed(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'%'
}

/// POSIX lexical path containment matching Kotlin `VfsPathGuard.isInsideRoot`.
///
/// Formal invariants:
/// - Empty root or empty candidate ALWAYS returns `false` (never authorizes `/etc/passwd` on `""`).
/// - Reflexivity: for any non-empty valid POSIX root `r` (including `"/"`), `vfs_is_inside_root(r, r) == true`.
/// - Prefix isolation: `"/a/b"` never contains `"/a/b_evil"`.
pub fn vfs_is_inside_root(canonical_root: &str, canonical_candidate: &str) -> bool {
    if canonical_root.is_empty() || canonical_candidate.is_empty() {
        return false;
    }
    let root = canonical_root.trim_end_matches('/');
    let candidate = canonical_candidate.trim_end_matches('/');
    if root.is_empty() {
        // Only valid when canonical_root was "/" (or "///"); never an empty string.
        return canonical_root.starts_with('/') && canonical_candidate.starts_with('/');
    }
    if candidate == root {
        return true;
    }
    candidate.starts_with(root)
        && candidate.len() > root.len()
        && candidate.as_bytes()[root.len()] == b'/'
}

/// Validates a VFS request path against granted roots without allowing `..` escape or backslashes.
pub fn vfs_is_request_inside_granted_roots(raw_path: &str, granted_roots: &[&str]) -> bool {
    if raw_path.is_empty() || raw_path.len() > MAX_VFS_PATH_CHARS {
        return false;
    }
    if raw_path.bytes().any(|b| b < 32 || b == 127 || b == b'\\') {
        return false;
    }
    let Some(normalized) = normalize_lexical(raw_path) else {
        return false;
    };
    granted_roots.iter().any(|root| {
        normalize_lexical(root)
            .map(|nr| vfs_is_inside_root(&nr, &normalized))
            .unwrap_or(false)
    })
}

fn normalize_lexical(raw_path: &str) -> Option<String> {
    let absolute = raw_path.starts_with('/');
    let mut stack: Vec<&str> = Vec::with_capacity(8);
    for seg in raw_path.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                stack.pop()?;
            }
            other => stack.push(other),
        }
    }
    let joined = stack.join("/");
    if absolute {
        if joined.is_empty() {
            Some("/".to_string())
        } else {
            Some(format!("/{joined}"))
        }
    } else if joined.is_empty() {
        None
    } else {
        Some(joined)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct WireEnvelope {
    pub id: String,
    pub kind: String,
    pub device_id: String,
    pub timestamp_ms: u64,
    pub payload_json: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EnvelopeParseError {
    TooLarge,
    InvalidUtf8,
    InvalidJson,
    InvalidField(&'static str),
}

/// Parses and validates a wire envelope with strict byte-size and field-length bounds.
pub fn parse_wire_envelope(raw: &[u8]) -> Result<WireEnvelope, EnvelopeParseError> {
    if raw.is_empty() || raw.len() > MAX_WIRE_ENVELOPE_BYTES {
        return Err(EnvelopeParseError::TooLarge);
    }
    let text = std::str::from_utf8(raw).map_err(|_| EnvelopeParseError::InvalidUtf8)?;
    let env: WireEnvelope =
        serde_json::from_str(text).map_err(|_| EnvelopeParseError::InvalidJson)?;
    if env.id.is_empty() || env.id.len() > 128 {
        return Err(EnvelopeParseError::InvalidField("id"));
    }
    if env.kind.is_empty() || env.kind.len() > 64 {
        return Err(EnvelopeParseError::InvalidField("kind"));
    }
    if env.device_id.is_empty() || env.device_id.len() > 128 {
        return Err(EnvelopeParseError::InvalidField("device_id"));
    }
    if env.payload_json.len() > MAX_WIRE_ENVELOPE_BYTES {
        return Err(EnvelopeParseError::InvalidField("payload_json"));
    }
    Ok(env)
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipboardEntry {
    pub text: String,
    pub origin_device: String,
    pub timestamp_ms: u64,
    pub sensitive: bool,
}

pub struct ClipboardShelf {
    capacity: usize,
    items: VecDeque<ClipboardEntry>,
}

impl ClipboardShelf {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity: capacity.max(1),
            items: VecDeque::with_capacity(capacity.max(1)),
        }
    }

    pub fn push(&mut self, entry: ClipboardEntry) {
        if let Some(front) = self.items.front() {
            if front.text == entry.text {
                return;
            }
        }
        if self.items.len() >= self.capacity {
            self.items.pop_back();
        }
        self.items.push_front(entry);
    }

    pub fn latest(&self) -> Option<&ClipboardEntry> {
        self.items.front()
    }

    pub fn items(&self) -> &VecDeque<ClipboardEntry> {
        &self.items
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }
}

/// Zero-allocation Annex-B H.264 / HEVC NAL scanner returning `true` when [data]
/// contains a parameter set (H.264 SPS=7, PPS=8; HEVC VPS=32, SPS=33, PPS=34)
/// or instantaneous decoder refresh keyframe (H.264 IDR=5; HEVC IDR=19/20).
pub fn is_annexb_key_or_config(data: &[u8]) -> bool {
    let len = data.len();
    if len < 4 {
        return false;
    }
    let mut i = 0usize;
    while i + 3 < len {
        if data[i] == 0 && data[i + 1] == 0 {
            let start_len = if data[i + 2] == 1 {
                3
            } else if i + 4 < len && data[i + 2] == 0 && data[i + 3] == 1 {
                4
            } else {
                0
            };
            if start_len > 0 {
                let nal_idx = i + start_len;
                if nal_idx < len {
                    let b = data[nal_idx];
                    let h264_type = b & 0x1F;
                    if h264_type == 5 || h264_type == 7 || h264_type == 8 {
                        return true;
                    }
                    // HEVC base-layer 2-byte NAL header: forbidden_zero_bit=0, nuh_layer_id=0
                    // (so (b & 0x81) == 0 and (b2 & 0xF8) == 0), nuh_temporal_id_plus1 >= 1.
                    // This prevents H.264 P-slices (0x41 -> (0x41 >> 1) == 32) from colliding with HEVC VPS.
                    if nal_idx + 1 < len {
                        let b2 = data[nal_idx + 1];
                        if (b & 0x81) == 0 && (b2 & 0xF8) == 0 && (b2 & 0x07) >= 1 {
                            let hevc_type = (b >> 1) & 0x3F;
                            if matches!(hevc_type, 19 | 20 | 32 | 33 | 34) {
                                return true;
                            }
                        }
                    }
                }
                i = nal_idx;
                continue;
            }
        }
        i += 1;
    }
    false
}

/// Segment-aware JPEG scanner finding the first complete JPEG (`FF D8 .. FF D9`) frame
/// bounds `(start_inclusive, end_exclusive)` inside a streaming MJPEG buffer.
///
/// Properly skips length-prefixed JPEG metadata/header segments (such as `APP1` EXIF
/// blocks that embed a thumbnail with its own `FF D8 .. FF D9`) and respects `FF 00`
/// byte stuffing inside entropy-coded scans, while remaining compatible with minimal
/// raw test streams.
pub fn find_jpeg_frame_bounds(data: &[u8]) -> Option<(usize, usize)> {
    let len = data.len();
    if len < 4 {
        return None;
    }
    // Locate outer SOI (FF D8)
    let mut start = None;
    let mut i = 0usize;
    while i + 1 < len {
        if data[i] == 0xFF && data[i + 1] == 0xD8 {
            start = Some(i);
            i += 2;
            break;
        }
        i += 1;
    }
    let soi = start?;
    let mut in_entropy_scan = false;

    while i + 1 < len {
        if data[i] != 0xFF {
            i += 1;
            continue;
        }
        // Skip fill 0xFF bytes per ITU-T T.81 §B.1.1.2
        let mut marker_idx = i + 1;
        while marker_idx < len && data[marker_idx] == 0xFF {
            marker_idx += 1;
        }
        if marker_idx >= len {
            return None;
        }
        let marker = data[marker_idx];
        // Byte-stuffed literal 0xFF inside entropy data
        if marker == 0x00 {
            i = marker_idx + 1;
            continue;
        }
        // End of Image (EOI)
        if marker == 0xD9 {
            return Some((soi, marker_idx + 1));
        }
        // Restart markers (RST0..RST7) and TEM have no length payload
        if (0xD0..=0xD7).contains(&marker) || marker == 0x01 {
            i = marker_idx + 1;
            continue;
        }
        // Before SOS, skip well-formed length-prefixed marker segments (APP0..APP15, COM, DQT, DHT, SOF, DRI, SOS header)
        if !in_entropy_scan
            && (matches!(marker, 0xC0..=0xCF | 0xDB | 0xDD | 0xE0..=0xEF | 0xFE | 0xDA))
        {
            if marker_idx + 2 >= len {
                return None;
            }
            let seg_len = u16::from_be_bytes([data[marker_idx + 1], data[marker_idx + 2]]) as usize;
            if seg_len >= 2 && marker_idx + 1 + seg_len <= len {
                if marker == 0xDA {
                    in_entropy_scan = true;
                }
                i = marker_idx + 1 + seg_len;
                continue;
            }
        }
        i = marker_idx + 1;
    }
    None
}

/// Word-wide (64-bit, LLVM auto-vectorizable to SSE2/AVX2/NEON) RFC 6455 §5.3 WebSocket XOR masking.
/// Algebraic involution: calling twice with the same `mask` always recovers the exact original bytes.
pub fn ws_xor_mask_in_place(data: &mut [u8], mask: [u8; 4]) {
    let mask8 = u64::from_ne_bytes([
        mask[0], mask[1], mask[2], mask[3], mask[0], mask[1], mask[2], mask[3],
    ]);
    let (chunks, remainder) = data.as_chunks_mut::<8>();
    for chunk in chunks {
        let mut word = u64::from_ne_bytes(*chunk);
        word ^= mask8;
        *chunk = word.to_ne_bytes();
    }
    for (idx, b) in remainder.iter_mut().enumerate() {
        *b ^= mask[idx & 3];
    }
}

/// Single-allocation RFC 6455 WebSocket frame encoder with 64-bit word-wide masking.
pub fn ws_encode_frame(
    opcode: u8,
    fin: bool,
    mask: Option<[u8; 4]>,
    payload: &[u8],
) -> Vec<u8> {
    let len = payload.len();
    let len_field_bytes = if len <= 125 {
        0
    } else if len <= 0xFFFF {
        2
    } else {
        8
    };
    let mask_bytes = if mask.is_some() { 4 } else { 0 };
    let header_len = 2 + len_field_bytes + mask_bytes;
    let mut out = vec![0u8; header_len + len];

    out[0] = (if fin { 0x80 } else { 0x00 }) | (opcode & 0x0F);
    let mask_bit = if mask.is_some() { 0x80 } else { 0x00 };
    let mut off = 2;
    if len <= 125 {
        out[1] = mask_bit | (len as u8);
    } else if len <= 0xFFFF {
        out[1] = mask_bit | 126;
        out[2] = ((len >> 8) & 0xFF) as u8;
        out[3] = (len & 0xFF) as u8;
        off = 4;
    } else {
        out[1] = mask_bit | 127;
        let len64 = (len as u64).to_be_bytes();
        out[2..10].copy_from_slice(&len64);
        off = 10;
    }

    if let Some(m) = mask {
        out[off..off + 4].copy_from_slice(&m);
        off += 4;
        out[off..].copy_from_slice(payload);
        ws_xor_mask_in_place(&mut out[off..], m);
    } else {
        out[off..].copy_from_slice(payload);
    }
    out
}

/// Normalizes and validates a user-entered Continuity Handoff URL.
/// Auto-prepends `https://` for bare hostnames with a dot (e.g. `github.com/ARYAN007H/Ec0`),
/// while rejecting unsafe schemes (`javascript:`, `file:`, `data:`), whitespace, quotes,
/// control characters, or bare single-label hosts without an explicit scheme.
pub fn normalize_handoff_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 2048 {
        return None;
    }
    if trimmed
        .bytes()
        .any(|b| b <= 0x20 || b == 0x7F || matches!(b, b'"' | b'\'' | b'<' | b'>' | b'\\'))
    {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    let candidate = if lower.starts_with("http://") || lower.starts_with("https://") {
        trimmed.to_string()
    } else {
        // Reject any other explicit scheme such as javascript:, file:, data:, ftp:
        if let Some(colon) = trimmed.find(':') {
            let before_colon = &trimmed[..colon];
            let slash = trimmed.find('/');
            let is_host_port = before_colon.contains('.')
                && trimmed[colon + 1..]
                    .split('/')
                    .next()
                    .map(|p| !p.is_empty() && p.len() <= 5 && p.bytes().all(|b| b.is_ascii_digit()))
                    .unwrap_or(false);
            if !is_host_port && slash.map(|s| colon < s).unwrap_or(true) {
                return None;
            }
        }
        let host_part = trimmed.split('/').next()?;
        let host_no_port = host_part.split(':').next()?;
        if !host_no_port.contains('.') || host_no_port.starts_with('.') || host_no_port.ends_with('.') {
            return None;
        }
        format!("https://{trimmed}")
    };

    if candidate.len() < 10 || candidate.len() > 2048 {
        return None;
    }
    let after_scheme = if candidate.len() >= 8 && candidate[..8].eq_ignore_ascii_case("https://") {
        &candidate[8..]
    } else if candidate.len() >= 7 && candidate[..7].eq_ignore_ascii_case("http://") {
        &candidate[7..]
    } else {
        return None;
    };
    let authority = after_scheme.split('/').next()?;
    if authority.is_empty() {
        return None;
    }
    let mut parts = authority.split(':');
    let host = parts.next()?;
    if host.is_empty()
        || !host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-')
    {
        return None;
    }
    if let Some(port_str) = parts.next() {
        if port_str.is_empty()
            || port_str.len() > 5
            || !port_str.bytes().all(|b| b.is_ascii_digit())
            || parts.next().is_some()
        {
            return None;
        }
        let port: u32 = port_str.parse().ok()?;
        if port == 0 || port > 65535 {
            return None;
        }
    }
    Some(candidate)
}

/// Constant-time O(1) 64-packet sliding anti-replay window (RFC 6479 style)
/// for datagram / out-of-order streams.
#[derive(Debug, Clone, Default)]
pub struct ReplayWindow64 {
    initialized: bool,
    highest: u64,
    bitmap: u64,
}

impl ReplayWindow64 {
    pub fn new() -> Self {
        Self::default()
    }

    /// Returns `true` iff `seq` is fresh (within the 64-packet window or newer) and marks it seen.
    pub fn check_and_record(&mut self, seq: u64) -> bool {
        if !self.initialized {
            self.initialized = true;
            self.highest = seq;
            self.bitmap = 1;
            return true;
        }
        if seq > self.highest {
            let shift = seq - self.highest;
            if shift >= 64 {
                self.bitmap = 1;
            } else {
                self.bitmap = (self.bitmap << shift) | 1;
            }
            self.highest = seq;
            return true;
        }
        let delta = self.highest - seq;
        if delta >= 64 {
            return false;
        }
        let bit = 1u64 << delta;
        if (self.bitmap & bit) != 0 {
            return false;
        }
        self.bitmap |= bit;
        true
    }
}

/// Screen edge encoding matching Kotlin `ScreenEdge`:
/// 0 = LEFT, 1 = RIGHT, 2 = TOP, 3 = BOTTOM.
#[inline]
pub fn universal_control_opposite_edge(edge: u8) -> u8 {
    match edge {
        0 => 1, // LEFT -> RIGHT
        1 => 0, // RIGHT -> LEFT
        2 => 3, // TOP -> BOTTOM
        3 => 2, // BOTTOM -> TOP
        _ => 0,
    }
}

/// Deterministic Universal Control remote pointer step.
/// Returns `(clamped_x, clamped_y, crossed_return_edge)`.
#[allow(clippy::too_many_arguments)]
pub fn universal_control_step(
    x: i32,
    y: i32,
    dx: i32,
    dy: i32,
    width: i32,
    height: i32,
    entry_edge: u8,
    overshoot_px: i32,
) -> (i32, i32, bool) {
    let safe_w = width.clamp(1, 8192);
    let safe_h = height.clamp(1, 8192);
    let cdx = dx.clamp(-4000, 4000);
    let cdy = dy.clamp(-4000, 4000);
    let raw_x = x.saturating_add(cdx);
    let raw_y = y.saturating_add(cdy);
    let max_x = safe_w - 1;
    let max_y = safe_h - 1;
    let overshoot = overshoot_px.clamp(0, 256);

    let crossed = match entry_edge {
        0 => raw_x < -overshoot && cdx < 0,           // entered LEFT, pushed back left
        1 => raw_x > max_x + overshoot && cdx > 0,    // entered RIGHT, pushed back right
        2 => raw_y < -overshoot && cdy < 0,           // entered TOP, pushed back up
        3 => raw_y > max_y + overshoot && cdy > 0,    // entered BOTTOM, pushed back down
        _ => false,
    };
    (raw_x.clamp(0, max_x), raw_y.clamp(0, max_y), crossed)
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

    fn fuzz_iters(default_n: usize) -> usize {
        std::env::var("EC0_FUZZ_ITERS")
            .ok()
            .and_then(|v| v.parse().ok())
            .unwrap_or(default_n)
    }

    #[test]
    fn otp_extractor_matches_all_formats() {
        assert_eq!(
            extract_otp_code("Google", "G-482910 is your Google verification code."),
            Some("482910".to_string())
        );
        assert_eq!(
            extract_otp_code("Bank", "Your login OTP is 482-910. Do not share."),
            Some("482910".to_string())
        );
        assert_eq!(
            extract_otp_code("Chat", "Let's meet at 123456 tomorrow"),
            None
        );
        assert_eq!(
            extract_otp_code("Security", "Copyright 2025 login code: 819204"),
            Some("819204".to_string())
        );
    }

    #[test]
    fn vfs_guard_blocks_traversal() {
        let roots = ["/storage/emulated/0/DCIM", "/storage/emulated/0/Download"];
        assert!(vfs_is_request_inside_granted_roots(
            "/storage/emulated/0/DCIM/Camera/img.jpg",
            &roots
        ));
        assert!(!vfs_is_request_inside_granted_roots(
            "/storage/emulated/0/DCIM/../../etc/passwd",
            &roots
        ));
        assert!(!vfs_is_request_inside_granted_roots(
            "/storage/emulated/0/DCIM\\..\\etc\\passwd",
            &roots
        ));
        assert!(!vfs_is_inside_root(
            "/home/u/Downloads",
            "/home/u/Downloads_evil/x"
        ));
    }

    #[test]
    fn fuzz_vfs_guard_blocks_all_escape_vectors() {
        let roots = ["/srv/ec0/DCIM", "/srv/ec0/Download"];
        let tokens = [
            "..", ".", "etc", "passwd", "DCIM", "DCIM_evil", "Download", "\\", "\0", "\n",
            "Camera", "a", "", "sub",
        ];
        let mut seed = 0x5EED_9911_AABB_CCDDu64;
        for _ in 0..fuzz_iters(10_000) {
            let segs = 1 + (next_u64(&mut seed) as usize % 10);
            let mut candidate = String::from("/");
            for s in 0..segs {
                if s > 0 {
                    candidate.push('/');
                }
                let tok = tokens[(next_u64(&mut seed) as usize) % tokens.len()];
                candidate.push_str(tok);
            }
            let allowed = vfs_is_request_inside_granted_roots(&candidate, &roots);
            if allowed {
                // Invariant: any allowed path MUST have no control bytes, no backslashes,
                // and its normalized form MUST start with a granted root + '/' or equal it.
                assert!(!candidate.contains('\\'));
                assert!(!candidate.bytes().any(|b| b < 32 || b == 127));
                let norm = normalize_lexical(&candidate).expect("allowed path normalizes");
                assert!(
                    roots.iter().any(|r| norm == *r || norm.starts_with(&format!("{r}/"))),
                    "VFS invariant violated for {candidate} -> {norm}"
                );
            }
        }
    }

    #[test]
    fn fuzz_otp_and_envelope_parser_are_panic_free_and_bounded() {
        let mut seed = 0xBEEF_F00D_1234_5678u64;
        let alphabet = b"0123456789abcdefG- {}[]\":,codeotpverify\n\r\t\0$%";
        for _ in 0..fuzz_iters(10_000) {
            let len = (next_u64(&mut seed) as usize) % 256;
            let mut raw = Vec::with_capacity(len);
            for _ in 0..len {
                let idx = (next_u64(&mut seed) as usize) % alphabet.len();
                raw.push(alphabet[idx]);
            }
            let _ = parse_wire_envelope(&raw);

            let s = String::from_utf8_lossy(&raw);
            if let Some(code) = extract_otp_code("verify", &s) {
                assert!((4..=8).contains(&code.len()));
                assert!(code.bytes().all(|b| b.is_ascii_digit()));
            }
        }
        // Oversized envelope must always be rejected
        let huge = vec![b'a'; MAX_WIRE_ENVELOPE_BYTES + 1];
        assert_eq!(parse_wire_envelope(&huge), Err(EnvelopeParseError::TooLarge));
    }

    #[test]
    fn annexb_and_jpeg_scanners_handle_keyframes_and_boundaries() {
        // 4-byte start code + H.264 SPS (0x67 -> type 7)
        assert!(is_annexb_key_or_config(&[0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E]));
        // 3-byte start code + H.264 IDR (0x65 -> type 5)
        assert!(is_annexb_key_or_config(&[0, 0, 1, 0x65, 0x88, 0x84]));
        // Non-IDR P-slice (0x41 -> type 1; must NOT collide with HEVC VPS 32!)
        assert!(!is_annexb_key_or_config(&[0, 0, 0, 1, 0x41, 0x9A, 0x00]));
        // Real HEVC VPS base-layer NAL (0x40 0x01 -> type 32, layer_id 0, tid 1)
        assert!(is_annexb_key_or_config(&[0, 0, 0, 1, 0x40, 0x01, 0x0C]));
        // Tiny/empty input never panics
        assert!(!is_annexb_key_or_config(&[]));
        assert!(!is_annexb_key_or_config(&[0, 0, 1]));

        let stream = [0x00, 0x11, 0xFF, 0xD8, 0xAA, 0xBB, 0xFF, 0xD9, 0xCC];
        assert_eq!(find_jpeg_frame_bounds(&stream), Some((2, 8)));
        assert_eq!(find_jpeg_frame_bounds(&[0xFF, 0xD8, 0xAA]), None);
    }

    #[test]
    fn universal_control_opposite_edge_and_return_detection() {
        assert_eq!(universal_control_opposite_edge(1), 0); // desktop RIGHT -> phone LEFT
        assert_eq!(universal_control_opposite_edge(0), 1); // desktop LEFT -> phone RIGHT
        assert_eq!(universal_control_opposite_edge(2), 3); // desktop TOP -> phone BOTTOM
        assert_eq!(universal_control_opposite_edge(3), 2); // desktop BOTTOM -> phone TOP

        // Entered phone on LEFT edge (0), moving right stays inside phone
        let (nx, ny, back) = universal_control_step(4, 1200, 120, 0, 1080, 2400, 0, 14);
        assert_eq!((nx, ny, back), (124, 1200, false));

        // Moving left inside phone does NOT return prematurely
        let (nx2, ny2, back2) = universal_control_step(124, 1200, -50, 0, 1080, 2400, 0, 14);
        assert_eq!((nx2, ny2, back2), (74, 1200, false));

        // Pushing past phone's LEFT entry edge signals return to desktop
        let (nx3, ny3, back3) = universal_control_step(4, 1200, -30, 0, 1080, 2400, 0, 14);
        assert_eq!((nx3, ny3, back3), (0, 1200, true));
    }

    #[test]
    fn property_vfs_root_invariants_and_counterexample_fixes() {
        // Counterexample #2 witnesses:
        assert!(!vfs_is_inside_root("", "/etc/passwd"));
        assert!(!vfs_is_inside_root("", ""));
        assert!(!vfs_is_inside_root("/home/u", ""));
        assert!(vfs_is_inside_root("/", "/"));
        assert!(vfs_is_inside_root("/", "/home/u"));

        // Reflexivity, prefix isolation, and transitivity over randomized POSIX paths
        let segs = ["home", "user", "Downloads", "DCIM", "sub", "a", "b_evil"];
        let mut seed = 0x7F50_1122_3344_5566u64;
        for _ in 0..fuzz_iters(2_000) {
            let depth = 1 + (next_u64(&mut seed) as usize % 4);
            let mut root = String::new();
            for _ in 0..depth {
                root.push('/');
                root.push_str(segs[(next_u64(&mut seed) as usize) % segs.len()]);
            }
            // Reflexive
            assert!(vfs_is_inside_root(&root, &root));
            assert!(vfs_is_inside_root(&format!("{root}/"), &root));
            // Child containment
            let child = format!("{root}/leaf.bin");
            assert!(vfs_is_inside_root(&root, &child));
            // Prefix attack rejection
            let sibling_prefix = format!("{root}_evil/secret");
            assert!(!vfs_is_inside_root(&root, &sibling_prefix));
        }
    }

    #[test]
    fn property_jpeg_bounds_skips_exif_app1_embedded_thumbnail() {
        // Counterexample #4 witness: outer JPEG contains APP1 (FF E1) EXIF segment with nested FF D8 ... FF D9 thumbnail!
        let mut jpeg = vec![0x12, 0x34]; // leading garbage
        let soi_idx = jpeg.len();
        jpeg.extend_from_slice(&[0xFF, 0xD8]); // Outer SOI
        // APP1 segment: marker FF E1, 2-byte BE length = 2 + 8 = 10, containing nested FF D8 AA BB FF D9
        jpeg.extend_from_slice(&[0xFF, 0xE1, 0x00, 0x0A, 0x45, 0x78, 0xFF, 0xD8, 0xAA, 0xBB, 0xFF, 0xD9]);
        // SOS segment (FF DA) with length 4 + entropy-coded data with FF 00 byte stuffing + real EOI
        jpeg.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x04, 0x01, 0x02]);
        jpeg.extend_from_slice(&[0x11, 0xFF, 0x00, 0x22, 0x33, 0xFF, 0xD9]);
        let eoi_end = jpeg.len();
        jpeg.extend_from_slice(&[0x99, 0x88]); // trailing bytes of next frame

        assert_eq!(find_jpeg_frame_bounds(&jpeg), Some((soi_idx, eoi_end)));
    }

    #[test]
    fn property_ws_xor_mask_involution_and_scalar_equivalence() {
        let mut seed = 0x6455_ABCD_EF01_2345u64;
        // Test every alignment 0..64 plus random large frames up to 4 KiB
        for len in (0usize..=64).chain([125, 126, 127, 255, 1024, 4097]) {
            let mask = [
                (next_u64(&mut seed) & 0xFF) as u8,
                (next_u64(&mut seed) & 0xFF) as u8,
                (next_u64(&mut seed) & 0xFF) as u8,
                (next_u64(&mut seed) & 0xFF) as u8,
            ];
            let mut orig = vec![0u8; len];
            for b in &mut orig {
                *b = (next_u64(&mut seed) & 0xFF) as u8;
            }
            let expected_scalar: Vec<u8> = orig
                .iter()
                .enumerate()
                .map(|(i, b)| b ^ mask[i & 3])
                .collect();

            let mut fast = orig.clone();
            ws_xor_mask_in_place(&mut fast, mask);
            assert_eq!(fast, expected_scalar, "scalar mismatch at len={len}");

            // Algebraic involution: masking twice MUST recover original bytes
            ws_xor_mask_in_place(&mut fast, mask);
            assert_eq!(fast, orig, "involution violated at len={len}");

            // Single-allocation encoder MUST emit exact RFC 6455 frame
            let wire = ws_encode_frame(0x02, true, Some(mask), &orig);
            let header_len = wire.len() - len;
            assert_eq!(&wire[header_len..], expected_scalar.as_slice());
        }
    }

    #[test]
    fn property_universal_control_involution_and_overflow_bounds() {
        for e in 0u8..4 {
            let opp = universal_control_opposite_edge(e);
            assert_ne!(opp, e);
            assert_eq!(universal_control_opposite_edge(opp), e);
        }
        let mut seed = 0x0C0C_DEAD_BEEF_9999u64;
        for _ in 0..fuzz_iters(2_000) {
            let w = (next_u64(&mut seed) as i32).clamp(-100, 10_000);
            let h = (next_u64(&mut seed) as i32).clamp(-100, 10_000);
            let x = next_u64(&mut seed) as i32;
            let y = next_u64(&mut seed) as i32;
            let dx = next_u64(&mut seed) as i32;
            let dy = next_u64(&mut seed) as i32;
            let edge = (next_u64(&mut seed) % 4) as u8;
            let (nx, ny, _) = universal_control_step(x, y, dx, dy, w, h, edge, 14);
            let max_x = w.clamp(1, 8192) - 1;
            let max_y = h.clamp(1, 8192) - 1;
            assert!((0..=max_x).contains(&nx));
            assert!((0..=max_y).contains(&ny));
        }
    }

    #[test]
    fn property_replay_window_and_handoff_url_invariants() {
        let mut win = ReplayWindow64::new();
        let mut accepted = std::collections::HashSet::new();
        let mut seed = 0x51D1_6464_AAAA_BBBBu64;
        for step in 0..2_000u64 {
            let base = step / 4;
            let jitter = (next_u64(&mut seed) % 90) as i64 - 45;
            let seq = (base as i64 + jitter).max(0) as u64;
            let ok = win.check_and_record(seq);
            if ok {
                assert!(accepted.insert(seq), "ReplayWindow64 accepted duplicate seq={seq}");
            }
            // Immediate replay of any accepted seq MUST always fail
            assert!(!win.check_and_record(seq));
        }

        // Handoff URL normalization: idempotency + unsafe-scheme rejection
        for good in [
            "google.com",
            "  github.com/ARYAN007H/Ec0  ",
            "http://192.168.1.10:8080/test",
            "example.org:8443/path",
        ] {
            let norm = normalize_handoff_url(good).expect("valid url");
            assert_eq!(normalize_handoff_url(&norm).as_deref(), Some(norm.as_str()));
        }
        for bad in [
            "",
            "   ",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "data:text/html,<h1>x</h1>",
            "not a url",
            "localhost",
            "https://evil.com/\nheader",
        ] {
            assert_eq!(normalize_handoff_url(bad), None, "should reject {bad}");
        }
    }
}
