//! Feature 5: Bidirectional Browser Tab Handoff with Reading Position & Text Fragment Resume.
//!
//! Validates URLs strictly (`http://` / `https://` only), preserves scroll percentage,
//! pixel offset, media timestamp, and optional selected text highlight, and synthesizes
//! safe resume URLs (YouTube `&t=Ns` or W3C Text Fragments `#:~:text=...`).

use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

use crate::normalize_handoff_url;

pub const MAX_HANDOFF_TITLE_CHARS: usize = 512;
pub const MAX_SELECTED_TEXT_CHARS: usize = 1024;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct TabHandoffPayload {
    pub url: String,
    pub title: String,
    pub scroll_pct: f32,
    pub scroll_y_px: u32,
    pub media_position_sec: u64,
    pub selected_text: Option<String>,
    pub source_device: String,
    pub timestamp_ms: u64,
}

impl TabHandoffPayload {
    /// Constructs a validated `TabHandoffPayload`. Returns `None` if `raw_url` fails strict
    /// `http://` / `https://` safety normalization.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        raw_url: &str,
        title: &str,
        scroll_pct: f32,
        scroll_y_px: u32,
        media_position_sec: u64,
        selected_text: Option<&str>,
        source_device: impl Into<String>,
        timestamp_ms: u64,
    ) -> Option<Self> {
        let url = normalize_handoff_url(raw_url)?;
        let clean_title: String = title
            .chars()
            .filter(|c| !c.is_control())
            .take(MAX_HANDOFF_TITLE_CHARS)
            .collect::<String>()
            .trim()
            .to_string();
        let clean_selected = selected_text
            .map(|s| {
                s.chars()
                    .filter(|c| !c.is_control())
                    .take(MAX_SELECTED_TEXT_CHARS)
                    .collect::<String>()
                    .trim()
                    .to_string()
            })
            .filter(|s| !s.is_empty());

        let clamped_scroll = if scroll_pct.is_finite() {
            scroll_pct.clamp(0.0, 100.0)
        } else {
            0.0
        };

        Some(Self {
            url,
            title: clean_title,
            scroll_pct: clamped_scroll,
            scroll_y_px,
            media_position_sec,
            selected_text: clean_selected,
            source_device: source_device.into(),
            timestamp_ms,
        })
    }

    /// Generates a safe, browser-ready resume URL:
    /// - For YouTube / youtu.be links with `media_position_sec > 0`, appends `t=<sec>s` if not already present.
    /// - For article links with `selected_text`, appends a W3C Text Fragment `#:~:text=<encoded>` if no fragment exists.
    pub fn to_resume_url(&self) -> String {
        let mut out = self.url.clone();

        if self.media_position_sec > 0 && is_youtube_url(&out) && !has_time_param(&out) {
            let (base, frag) = match out.split_once('#') {
                Some((b, f)) => (b.to_string(), Some(f.to_string())),
                None => (out.clone(), None),
            };
            let sep = if base.contains('?') { '&' } else { '?' };
            out = format!("{base}{sep}t={}s", self.media_position_sec);
            if let Some(f) = frag {
                out.push('#');
                out.push_str(&f);
            }
            return out;
        }

        if let Some(ref highlight) = self.selected_text {
            if !out.contains('#') {
                let snippet: String = highlight.chars().take(180).collect();
                let encoded = percent_encode_fragment(&snippet);
                if !encoded.is_empty() {
                    out.push_str("#:~:text=");
                    out.push_str(&encoded);
                }
            }
        }
        out
    }
}

fn is_youtube_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    let after = lower
        .strip_prefix("https://")
        .or_else(|| lower.strip_prefix("http://"))
        .unwrap_or("");
    let host = after.split('/').next().unwrap_or("").split(':').next().unwrap_or("");
    matches!(
        host,
        "youtube.com" | "www.youtube.com" | "m.youtube.com" | "youtu.be"
    )
}

fn has_time_param(url: &str) -> bool {
    let query = url
        .split_once('?')
        .map(|(_, q)| q.split('#').next().unwrap_or(""))
        .unwrap_or("");
    query
        .split('&')
        .any(|kv| kv.starts_with("t=") || kv.starts_with("start="))
}

fn percent_encode_fragment(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len() * 2);
    for b in raw.as_bytes() {
        let unreserved = b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~');
        if unreserved {
            out.push(*b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// Bounded ring buffer of recent browser tab handoffs with reading positions.
#[derive(Debug, Clone)]
pub struct TabHandoffHistory {
    capacity: usize,
    entries: VecDeque<TabHandoffPayload>,
}

impl TabHandoffHistory {
    pub fn new(capacity: usize) -> Self {
        let cap = capacity.clamp(1, 100);
        Self {
            capacity: cap,
            entries: VecDeque::with_capacity(cap),
        }
    }

    pub fn push(&mut self, payload: TabHandoffPayload) {
        if let Some(pos) = self.entries.iter().position(|e| e.url == payload.url) {
            self.entries.remove(pos);
        }
        if self.entries.len() >= self.capacity {
            self.entries.pop_back();
        }
        self.entries.push_front(payload);
    }

    pub fn latest(&self) -> Option<&TabHandoffPayload> {
        self.entries.front()
    }

    pub fn list(&self, limit: usize) -> Vec<TabHandoffPayload> {
        self.entries.iter().take(limit.clamp(1, self.capacity)).cloned().collect()
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_youtube_timestamp_and_article_text_fragment_resume_urls() {
        let yt = TabHandoffPayload::new(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "Rust Async Deep Dive",
            0.0,
            0,
            245,
            None,
            "pixel-9",
            1_700_000_000_000,
        )
        .unwrap();
        assert_eq!(
            yt.to_resume_url(),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=245s"
        );

        let article = TabHandoffPayload::new(
            "docs.rs/tokio/latest/tokio/",
            "Tokio Docs",
            42.5,
            1840,
            0,
            Some("asynchronous runtime"),
            "linux-desktop",
            1_700_000_000_001,
        )
        .unwrap();
        assert_eq!(
            article.to_resume_url(),
            "https://docs.rs/tokio/latest/tokio/#:~:text=asynchronous%20runtime"
        );

        // Unsafe URLs must still be rejected
        assert!(TabHandoffPayload::new(
            "javascript:alert(1)",
            "xss",
            0.0,
            0,
            0,
            None,
            "evil",
            0
        )
        .is_none());
    }
}
