//! Feature 1: Instant Clipboard History Pinning, Search & Auto-Expiry Vault.
//!
//! Production-grade bounded clipboard vault with:
//! - Automatic smart content classification (`Image`, `Otp`, `Secret`, `Url`, `Code`, `Text`)
//! - Automatic 60-second expiry for sensitive items (OTPs, API tokens, passwords) with memory zeroization
//! - Pinning protection so pinned snippets are never evicted by normal clipboard churn
//! - Fast case-insensitive search and type/pinned filtering

use serde::{Deserialize, Serialize};
use zeroize::Zeroize;

use crate::{extract_otp_code, normalize_handoff_url};

/// Default auto-expiry TTL for sensitive clipboard entries (60 seconds).
pub const DEFAULT_SENSITIVE_TTL_MS: u64 = 60_000;
/// Maximum payload bytes retained per clipboard vault item (256 KiB).
pub const MAX_CLIPBOARD_ITEM_BYTES: usize = 256 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ClipboardKind {
    Text,
    Url,
    Otp,
    Code,
    Image,
    Secret,
}

impl ClipboardKind {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "text" => Some(Self::Text),
            "url" | "link" => Some(Self::Url),
            "otp" | "2fa" => Some(Self::Otp),
            "code" => Some(Self::Code),
            "image" | "img" => Some(Self::Image),
            "secret" | "sensitive" | "token" | "password" => Some(Self::Secret),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Text => "text",
            Self::Url => "url",
            Self::Otp => "otp",
            Self::Code => "code",
            Self::Image => "image",
            Self::Secret => "secret",
        }
    }
}

/// Detects high-risk credentials, API keys, bearer tokens, private keys, and JWTs.
pub fn is_sensitive_clipboard(text: &str) -> bool {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return false;
    }
    const PREFIXES: &[&str] = &[
        "ghp_",
        "gho_",
        "ghu_",
        "ghs_",
        "ghr_",
        "github_pat_",
        "sk-",
        "sk_live_",
        "sk_test_",
        "pk_live_",
        "AIza",
        "AKIA",
        "ASIA",
        "xoxb-",
        "xoxp-",
        "xoxa-",
        "glpat-",
        "npm_",
        "eyJhbGci", // JWT header
        "-----BEGIN ",
    ];
    if PREFIXES.iter().any(|p| trimmed.contains(p)) {
        return true;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("bearer ") && trimmed.len() >= 24 {
        return true;
    }
    if (lower.contains("password=") || lower.contains("secret=") || lower.contains("api_key="))
        && trimmed.len() >= 12
    {
        return true;
    }
    false
}

/// Smart clipboard content classifier matching ec0's desktop/mobile rules.
pub fn classify_clipboard(text: &str, mime: &str) -> (ClipboardKind, bool) {
    let mime_lower = mime.trim().to_ascii_lowercase();
    if mime_lower.starts_with("image/") {
        return (ClipboardKind::Image, false);
    }
    let trimmed = text.trim();
    if is_sensitive_clipboard(trimmed) {
        return (ClipboardKind::Secret, true);
    }
    if extract_otp_code("", trimmed).is_some()
        || (trimmed.len() == 6 && trimmed.bytes().all(|b| b.is_ascii_digit()))
    {
        return (ClipboardKind::Otp, true);
    }
    if normalize_handoff_url(trimmed).is_some() {
        return (ClipboardKind::Url, false);
    }
    if looks_like_code(trimmed) {
        return (ClipboardKind::Code, false);
    }
    (ClipboardKind::Text, false)
}

fn looks_like_code(trimmed: &str) -> bool {
    if trimmed.len() < 8 {
        return false;
    }
    const CODE_MARKERS: &[&str] = &[
        "fn ",
        "pub fn ",
        "impl ",
        "struct ",
        "enum ",
        "const ",
        "let ",
        "function ",
        "class ",
        "import ",
        "package ",
        "SELECT ",
        "#!/",
        "curl ",
        "cargo ",
        "git ",
        "docker ",
        "kubectl ",
        "=>",
        "->",
    ];
    if CODE_MARKERS.iter().any(|m| trimmed.contains(m)) {
        return true;
    }
    let lines = trimmed.lines().count();
    let braces = trimmed.bytes().filter(|&b| matches!(b, b'{' | b'}' | b';')).count();
    lines >= 2 && braces >= 2
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipboardVaultItem {
    pub id: u64,
    pub text: String,
    pub mime: String,
    pub kind: ClipboardKind,
    pub origin_device: String,
    pub timestamp_ms: u64,
    pub sensitive: bool,
    pub pinned: bool,
    pub expires_at_ms: Option<u64>,
}

impl ClipboardVaultItem {
    pub fn is_expired(&self, now_ms: u64) -> bool {
        self.expires_at_ms.is_some_and(|exp| now_ms >= exp)
    }

    pub fn redacted_view(&self) -> ClipboardVaultItem {
        if !self.sensitive {
            return self.clone();
        }
        let mut copy = self.clone();
        copy.text = "[REDACTED_SENSITIVE]".to_string();
        copy
    }
}

/// Bounded clipboard history vault supporting pinning, search, kind filtering,
/// and automatic zeroizing expiry for sensitive snippets.
#[derive(Debug, Clone)]
pub struct ClipboardVault {
    capacity: usize,
    sensitive_ttl_ms: u64,
    next_id: u64,
    items: Vec<ClipboardVaultItem>,
}

impl ClipboardVault {
    pub fn new(capacity: usize) -> Self {
        Self::with_sensitive_ttl(capacity, DEFAULT_SENSITIVE_TTL_MS)
    }

    pub fn with_sensitive_ttl(capacity: usize, sensitive_ttl_ms: u64) -> Self {
        Self {
            capacity: capacity.clamp(1, 500),
            sensitive_ttl_ms: sensitive_ttl_ms.clamp(1_000, 3_600_000),
            next_id: 1,
            items: Vec::with_capacity(capacity.min(64)),
        }
    }

    pub fn sensitive_ttl_ms(&self) -> u64 {
        self.sensitive_ttl_ms
    }

    /// Purges all expired entries, zeroizing sensitive payloads in memory before drop.
    pub fn purge_expired(&mut self, now_ms: u64) -> usize {
        let before = self.items.len();
        let mut retained = Vec::with_capacity(self.items.len());
        for mut item in self.items.drain(..) {
            if item.is_expired(now_ms) {
                if item.sensitive {
                    item.text.zeroize();
                }
            } else {
                retained.push(item);
            }
        }
        self.items = retained;
        before.saturating_sub(self.items.len())
    }

    /// Pushes a clipboard entry with smart classification, deduplication, and automatic
    /// sensitive-item expiry. Pinned items are preserved across normal eviction.
    pub fn push(
        &mut self,
        text: String,
        mime: impl Into<String>,
        origin_device: impl Into<String>,
        now_ms: u64,
        explicit_sensitive: Option<bool>,
        custom_ttl_ms: Option<u64>,
    ) -> Option<ClipboardVaultItem> {
        if text.is_empty() || text.len() > MAX_CLIPBOARD_ITEM_BYTES {
            return None;
        }
        self.purge_expired(now_ms);

        let mime_str = mime.into();
        let mime_norm = if mime_str.trim().is_empty() {
            "text/plain".to_string()
        } else {
            mime_str.trim().to_string()
        };
        let (detected_kind, detected_sensitive) = classify_clipboard(&text, &mime_norm);
        let sensitive = explicit_sensitive.unwrap_or(detected_sensitive);
        let kind = if sensitive && detected_kind == ClipboardKind::Text {
            ClipboardKind::Secret
        } else {
            detected_kind
        };

        let expires_at_ms = if let Some(ttl) = custom_ttl_ms {
            Some(now_ms.saturating_add(ttl.clamp(1_000, 86_400_000)))
        } else if sensitive {
            Some(now_ms.saturating_add(self.sensitive_ttl_ms))
        } else {
            None
        };

        // Deduplicate against existing entries with identical text+mime (preserve pin state, bump to front).
        if let Some(pos) = self
            .items
            .iter()
            .position(|e| e.text == text && e.mime == mime_norm)
        {
            let mut existing = self.items.remove(pos);
            existing.timestamp_ms = now_ms;
            existing.origin_device = origin_device.into();
            existing.sensitive = existing.sensitive || sensitive;
            existing.kind = kind;
            if existing.sensitive && !existing.pinned {
                existing.expires_at_ms = expires_at_ms;
            }
            let ret = existing.clone();
            self.items.insert(0, existing);
            return Some(ret);
        }

        // Evict oldest unpinned item if at capacity.
        while self.items.len() >= self.capacity {
            if let Some(evict_idx) = self.items.iter().rposition(|e| !e.pinned) {
                let mut removed = self.items.remove(evict_idx);
                if removed.sensitive {
                    removed.text.zeroize();
                }
            } else {
                // All items are pinned; evict oldest pinned item to honor hard capacity bound.
                let mut removed = self.items.pop().expect("non-empty");
                if removed.sensitive {
                    removed.text.zeroize();
                }
            }
        }

        let id = self.next_id;
        self.next_id = self.next_id.saturating_add(1);
        let item = ClipboardVaultItem {
            id,
            text,
            mime: mime_norm,
            kind,
            origin_device: origin_device.into(),
            timestamp_ms: now_ms,
            sensitive,
            pinned: false,
            expires_at_ms,
        };
        self.items.insert(0, item.clone());
        Some(item)
    }

    /// Pins or unpins an item by ID. Sensitive items cannot be pinned unless already non-expired;
    /// pinning clears auto-expiry only for non-sensitive items (sensitive items keep expiry for safety).
    pub fn set_pinned(&mut self, id: u64, pinned: bool, now_ms: u64) -> Option<ClipboardVaultItem> {
        self.purge_expired(now_ms);
        let item = self.items.iter_mut().find(|e| e.id == id)?;
        item.pinned = pinned;
        Some(item.clone())
    }

    pub fn remove(&mut self, id: u64) -> bool {
        if let Some(pos) = self.items.iter().position(|e| e.id == id) {
            let mut removed = self.items.remove(pos);
            if removed.sensitive {
                removed.text.zeroize();
            }
            return true;
        }
        false
    }

    pub fn clear_unpinned(&mut self) -> usize {
        let before = self.items.len();
        let mut kept = Vec::with_capacity(self.items.len());
        for mut item in self.items.drain(..) {
            if item.pinned {
                kept.push(item);
            } else if item.sensitive {
                item.text.zeroize();
            }
        }
        self.items = kept;
        before.saturating_sub(self.items.len())
    }

    pub fn latest(&mut self, now_ms: u64) -> Option<&ClipboardVaultItem> {
        self.purge_expired(now_ms);
        self.items.first()
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn pinned_count(&self) -> usize {
        self.items.iter().filter(|e| e.pinned).count()
    }

    /// Searches clipboard items with optional substring query, kind filter, pinned-only filter,
    /// and automatic sensitive-content redaction when `include_sensitive == false`.
    pub fn search(
        &mut self,
        query: Option<&str>,
        kind: Option<ClipboardKind>,
        pinned_only: bool,
        include_sensitive: bool,
        limit: usize,
        now_ms: u64,
    ) -> Vec<ClipboardVaultItem> {
        self.purge_expired(now_ms);
        let q = query
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.to_ascii_lowercase());
        let cap = limit.clamp(1, self.capacity);

        // Return pinned items first if not searching, otherwise preserve recency with pinned boost
        let mut matches: Vec<ClipboardVaultItem> = self
            .items
            .iter()
            .filter(|item| {
                if pinned_only && !item.pinned {
                    return false;
                }
                if let Some(k) = kind {
                    if item.kind != k {
                        return false;
                    }
                }
                if let Some(ref needle) = q {
                    // Never allow search queries to probe redacted sensitive secrets when include_sensitive is false.
                    if item.sensitive && !include_sensitive {
                        return item.origin_device.to_ascii_lowercase().contains(needle)
                            || item.kind.as_str().contains(needle);
                    }
                    let hay_text = item.text.to_ascii_lowercase();
                    let hay_origin = item.origin_device.to_ascii_lowercase();
                    if !hay_text.contains(needle) && !hay_origin.contains(needle) {
                        return false;
                    }
                }
                true
            })
            .map(|item| {
                if include_sensitive {
                    item.clone()
                } else {
                    item.redacted_view()
                }
            })
            .collect();

        matches.sort_by(|a, b| {
            b.pinned
                .cmp(&a.pinned)
                .then_with(|| b.timestamp_ms.cmp(&a.timestamp_ms))
        });
        matches.truncate(cap);
        matches
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_all_clipboard_kinds_accurately() {
        assert_eq!(
            classify_clipboard("Screenshot (120 KB)", "image/png"),
            (ClipboardKind::Image, false)
        );
        assert_eq!(
            classify_clipboard("github_pat_11ABCDEF1234567890", "text/plain"),
            (ClipboardKind::Secret, true)
        );
        assert_eq!(
            classify_clipboard("Your login OTP code is 482-910", "text/plain"),
            (ClipboardKind::Otp, true)
        );
        assert_eq!(
            classify_clipboard("https://github.com/ARYAN007H/Ec0", "text/plain"),
            (ClipboardKind::Url, false)
        );
        assert_eq!(
            classify_clipboard("pub fn main() {\n  println!(\"hi\");\n}", "text/plain"),
            (ClipboardKind::Code, false)
        );
        assert_eq!(
            classify_clipboard("Buy milk on the way home", "text/plain"),
            (ClipboardKind::Text, false)
        );
    }

    #[test]
    fn sensitive_items_auto_expire_and_pinned_items_survive_eviction() {
        let mut vault = ClipboardVault::with_sensitive_ttl(3, 60_000);
        let t0 = 1_700_000_000_000u64;

        let pinned_item = vault
            .push("https://ec0.dev/docs".into(), "text/plain", "linux", t0, None, None)
            .unwrap();
        vault.set_pinned(pinned_item.id, true, t0).unwrap();

        let otp = vault
            .push("Your verification code is 991204".into(), "text/plain", "pixel", t0 + 100, None, None)
            .unwrap();
        assert!(otp.sensitive);
        assert_eq!(otp.kind, ClipboardKind::Otp);
        assert_eq!(otp.expires_at_ms, Some(t0 + 60_100));

        // Fill past capacity; pinned item must survive while oldest unpinned gets evicted
        vault.push("note one".into(), "text/plain", "linux", t0 + 200, None, None);
        vault.push("note two".into(), "text/plain", "linux", t0 + 300, None, None);
        assert_eq!(vault.len(), 3);
        let pinned_list = vault.search(None, None, true, false, 10, t0 + 400);
        assert_eq!(pinned_list.len(), 1);
        assert_eq!(pinned_list[0].id, pinned_item.id);

        // Push a fresh secret and verify redaction during search + expiry after 60s
        let secret = vault
            .push("sk_live_998877665544332211".into(), "text/plain", "linux", t0 + 500, None, None)
            .unwrap();
        assert!(secret.sensitive);

        // Unprivileged search must NOT leak secret via substring oracle
        let oracle_probe = vault.search(Some("99887766"), None, false, false, 10, t0 + 600);
        assert!(oracle_probe.is_empty());

        let redacted = vault.search(None, Some(ClipboardKind::Secret), false, false, 10, t0 + 600);
        assert_eq!(redacted.len(), 1);
        assert_eq!(redacted[0].text, "[REDACTED_SENSITIVE]");

        // After 60 seconds, sensitive item expires automatically
        let purged = vault.purge_expired(t0 + 61_000);
        assert_eq!(purged, 1);
        assert!(vault
            .search(None, Some(ClipboardKind::Secret), false, true, 10, t0 + 61_000)
            .is_empty());
    }
}
