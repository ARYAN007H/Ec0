//! Zero-allocation protocol helpers, 2FA OTP sniffer, VFS path containment guard,
//! 20-item clipboard shelf, and bounded Continuity wire envelopes for ec0.
//!
//! Semantically identical to Kotlin `OtpCodeExtractor` and `VfsPathGuard`.

use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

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
pub fn vfs_is_inside_root(canonical_root: &str, canonical_candidate: &str) -> bool {
    let root = canonical_root.trim_end_matches('/');
    let candidate = canonical_candidate.trim_end_matches('/');
    if root.is_empty() {
        return !candidate.is_empty() && candidate.starts_with('/');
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

/// Fast byte scanner finding the first complete JPEG (`FF D8 .. FF D9`) frame bounds
/// `(start_inclusive, end_exclusive)` inside a streaming MJPEG buffer.
pub fn find_jpeg_frame_bounds(data: &[u8]) -> Option<(usize, usize)> {
    let len = data.len();
    if len < 4 {
        return None;
    }
    let mut soi: Option<usize> = None;
    let mut i = 0usize;
    while i + 1 < len {
        if data[i] == 0xFF {
            let next = data[i + 1];
            if soi.is_none() && next == 0xD8 {
                soi = Some(i);
                i += 2;
                continue;
            } else if let Some(start) = soi {
                if next == 0xD9 {
                    return Some((start, i + 2));
                }
            }
        }
        i += 1;
    }
    None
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
}
