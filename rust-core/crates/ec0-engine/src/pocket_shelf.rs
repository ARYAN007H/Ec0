//! Feature 2: Drag-and-Drop "Pocket Shelf" Overlay Queue (Hyprland / Wayland Edge Drop).
//!
//! Manages a bounded, path-validated file drop queue designed for floating Wayland/Hyprland
//! corner-drop overlays. Files are canonicalized, blocked from pseudo-filesystems (`/proc`,
//! `/sys`, `/dev`), capped at 10 GiB, and tracked with live bytes_sent / throughput metrics.

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::fs;
use std::io::Read;
use std::path::Path;

pub const MAX_POCKET_QUEUE_ITEMS: usize = 64;
pub const MAX_POCKET_FILE_BYTES: u64 = 10 * 1024 * 1024 * 1024; // 10 GiB

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PocketTransferStatus {
    Queued,
    Transferring,
    Completed,
    Failed,
    Cancelled,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PocketDropItem {
    pub id: u64,
    pub file_path: String,
    pub file_name: String,
    pub size_bytes: u64,
    pub sha256_prefix: String,
    pub target_device: String,
    pub status: PocketTransferStatus,
    pub bytes_sent: u64,
    pub speed_bps: u64,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
    pub error: Option<String>,
}

impl PocketDropItem {
    pub fn progress_pct(&self) -> u8 {
        if self.size_bytes == 0 {
            return if self.status == PocketTransferStatus::Completed {
                100
            } else {
                0
            };
        }
        ((self.bytes_sent.min(self.size_bytes) * 100) / self.size_bytes) as u8
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PocketShelfSnapshot {
    pub active_transfers: usize,
    pub queued_count: usize,
    pub completed_count: usize,
    pub total_bytes_remaining: u64,
    pub aggregate_speed_bps: u64,
    pub items: Vec<PocketDropItem>,
}

#[derive(Debug, Clone)]
pub struct PocketShelfQueue {
    next_id: u64,
    items: VecDeque<PocketDropItem>,
}

impl Default for PocketShelfQueue {
    fn default() -> Self {
        Self::new()
    }
}

impl PocketShelfQueue {
    pub fn new() -> Self {
        Self {
            next_id: 1,
            items: VecDeque::with_capacity(16),
        }
    }

    /// Validates a dropped file path strictly (absolute regular file, canonicalized, not under
    /// `/proc`, `/sys`, `/dev`, size <= 10 GiB) and enqueues it onto the Pocket Shelf.
    pub fn enqueue_file(
        &mut self,
        raw_path: &str,
        target_device: impl Into<String>,
        now_ms: u64,
    ) -> Result<PocketDropItem, String> {
        let trimmed = raw_path.trim();
        if trimmed.is_empty() || trimmed.contains('\0') {
            return Err("Invalid file path".to_string());
        }
        let path = Path::new(trimmed);
        if !path.is_absolute() {
            return Err("Pocket Shelf requires an absolute local file path".to_string());
        }
        let canonical =
            fs::canonicalize(path).map_err(|e| format!("Dropped file not accessible: {e}"))?;
        let canonical_str = canonical.to_string_lossy().to_string();
        if canonical_str.starts_with("/proc/")
            || canonical_str.starts_with("/sys/")
            || canonical_str.starts_with("/dev/")
        {
            return Err("Refusing to send system pseudo-filesystem path".to_string());
        }
        let meta = fs::metadata(&canonical).map_err(|e| format!("Cannot stat file: {e}"))?;
        if !meta.is_file() {
            return Err("Pocket Shelf only accepts regular files".to_string());
        }
        let size_bytes = meta.len();
        if size_bytes > MAX_POCKET_FILE_BYTES {
            return Err("Dropped file exceeds 10 GiB limit".to_string());
        }

        let file_name = canonical
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("unnamed.bin")
            .to_string();

        // Compute fast leading 64 KiB SHA-256 fingerprint prefix (constant-time bounded I/O).
        let sha256_prefix = compute_file_prefix_hash(&canonical);

        // Enforce queue cap by evicting oldest terminal item first.
        while self.items.len() >= MAX_POCKET_QUEUE_ITEMS {
            if let Some(pos) = self.items.iter().rposition(|it| {
                matches!(
                    it.status,
                    PocketTransferStatus::Completed
                        | PocketTransferStatus::Failed
                        | PocketTransferStatus::Cancelled
                )
            }) {
                self.items.remove(pos);
            } else {
                return Err("Pocket Shelf queue is full (64 active items)".to_string());
            }
        }

        let id = self.next_id;
        self.next_id = self.next_id.saturating_add(1);
        let target = target_device.into();
        let target_norm = if target.trim().is_empty() {
            "active".to_string()
        } else {
            target.trim().to_string()
        };

        let item = PocketDropItem {
            id,
            file_path: canonical_str,
            file_name,
            size_bytes,
            sha256_prefix,
            target_device: target_norm,
            status: PocketTransferStatus::Queued,
            bytes_sent: 0,
            speed_bps: 0,
            created_at_ms: now_ms,
            updated_at_ms: now_ms,
            error: None,
        };
        self.items.push_front(item.clone());
        Ok(item)
    }

    pub fn update_progress(
        &mut self,
        id: u64,
        bytes_sent: u64,
        speed_bps: u64,
        status: PocketTransferStatus,
        error: Option<String>,
        now_ms: u64,
    ) -> Option<PocketDropItem> {
        let item = self.items.iter_mut().find(|it| it.id == id)?;
        item.bytes_sent = bytes_sent.min(item.size_bytes);
        item.speed_bps = speed_bps;
        item.status = status;
        item.error = error;
        item.updated_at_ms = now_ms;
        if status == PocketTransferStatus::Completed {
            item.bytes_sent = item.size_bytes;
            item.speed_bps = 0;
        }
        Some(item.clone())
    }

    pub fn cancel(&mut self, id: u64, now_ms: u64) -> Option<PocketDropItem> {
        let item = self.items.iter_mut().find(|it| it.id == id)?;
        if matches!(
            item.status,
            PocketTransferStatus::Queued | PocketTransferStatus::Transferring
        ) {
            item.status = PocketTransferStatus::Cancelled;
            item.speed_bps = 0;
            item.updated_at_ms = now_ms;
        }
        Some(item.clone())
    }

    pub fn clear_finished(&mut self) -> usize {
        let before = self.items.len();
        self.items.retain(|it| {
            matches!(
                it.status,
                PocketTransferStatus::Queued | PocketTransferStatus::Transferring
            )
        });
        before.saturating_sub(self.items.len())
    }

    pub fn active_count(&self) -> usize {
        self.items
            .iter()
            .filter(|it| {
                matches!(
                    it.status,
                    PocketTransferStatus::Queued | PocketTransferStatus::Transferring
                )
            })
            .count()
    }

    pub fn snapshot(&self, limit: usize) -> PocketShelfSnapshot {
        let mut active_transfers = 0usize;
        let mut queued_count = 0usize;
        let mut completed_count = 0usize;
        let mut total_bytes_remaining = 0u64;
        let mut aggregate_speed_bps = 0u64;

        for it in &self.items {
            match it.status {
                PocketTransferStatus::Transferring => {
                    active_transfers += 1;
                    total_bytes_remaining = total_bytes_remaining
                        .saturating_add(it.size_bytes.saturating_sub(it.bytes_sent));
                    aggregate_speed_bps = aggregate_speed_bps.saturating_add(it.speed_bps);
                }
                PocketTransferStatus::Queued => {
                    queued_count += 1;
                    total_bytes_remaining = total_bytes_remaining.saturating_add(it.size_bytes);
                }
                PocketTransferStatus::Completed => {
                    completed_count += 1;
                }
                PocketTransferStatus::Failed | PocketTransferStatus::Cancelled => {}
            }
        }

        PocketShelfSnapshot {
            active_transfers,
            queued_count,
            completed_count,
            total_bytes_remaining,
            aggregate_speed_bps,
            items: self
                .items
                .iter()
                .take(limit.clamp(1, MAX_POCKET_QUEUE_ITEMS))
                .cloned()
                .collect(),
        }
    }
}

fn compute_file_prefix_hash(path: &Path) -> String {
    let Ok(mut f) = fs::File::open(path) else {
        return String::new();
    };
    let mut buf = [0u8; 64 * 1024];
    let n = f.read(&mut buf).unwrap_or(0);
    let digest = Sha256::digest(&buf[..n]);
    let mut hex = String::with_capacity(16);
    for b in &digest[..8] {
        hex.push_str(&format!("{b:02x}"));
    }
    hex
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pocket_shelf_validates_enqueues_tracks_progress_and_blocks_pseudo_fs() {
        let mut q = PocketShelfQueue::new();
        assert!(q.enqueue_file("/proc/self/cmdline", "active", 100).is_err());
        assert!(q.enqueue_file("relative/path.txt", "active", 100).is_err());

        let tmp = std::env::temp_dir().join(format!("ec0-pocket-test-{}.bin", std::process::id()));
        fs::write(&tmp, vec![42u8; 4096]).unwrap();

        let item = q
            .enqueue_file(tmp.to_str().unwrap(), "pixel-9", 1000)
            .unwrap();
        assert_eq!(item.size_bytes, 4096);
        assert_eq!(item.sha256_prefix.len(), 16);

        let mid = q
            .update_progress(
                item.id,
                2048,
                1_000_000,
                PocketTransferStatus::Transferring,
                None,
                1100,
            )
            .unwrap();
        assert_eq!(mid.progress_pct(), 50);

        let snap = q.snapshot(10);
        assert_eq!(snap.active_transfers, 1);
        assert_eq!(snap.total_bytes_remaining, 2048);

        q.update_progress(item.id, 4096, 0, PocketTransferStatus::Completed, None, 1200);
        assert_eq!(q.clear_finished(), 1);
        assert_eq!(q.snapshot(10).items.len(), 0);

        let _ = fs::remove_file(&tmp);
    }
}
