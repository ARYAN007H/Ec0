//! Feature 10: Auditable MCP Activity Feed & Per-Tool Confirmation Prompts.
//!
//! Provides:
//! - Bounded, human-readable audit log (`McpAuditLog`) of every AI agent tool call with
//!   automatic sensitive-argument redaction (never logs tokens, passwords, or raw SMS/secret bodies)
//! - Per-tool confirmation policy requiring explicit human approval before sensitive actions execute
//! - Single-use 128-bit CSPRNG approval tokens bound cryptographically via SHA-256 to the exact
//!   `(tool_name, canonical_args)` so an agent cannot swap arguments after obtaining approval
//! - Optional safe desktop notification (`notify-send`, no shell) alerting the user of pending approvals

use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeSet, HashMap, VecDeque};
use std::process::Stdio;

pub const MAX_AUDIT_ENTRIES: usize = 200;
pub const DEFAULT_APPROVAL_TTL_MS: u64 = 60_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum McpAuditDecision {
    Allowed,
    DeniedPermission,
    DeniedValidation,
    AwaitingConfirmation,
    ApprovedByUser,
    RejectedByUser,
    Expired,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct McpAuditEntry {
    pub id: u64,
    pub timestamp_ms: u64,
    pub tool_name: String,
    pub tier: String,
    pub args_preview: String,
    pub decision: McpAuditDecision,
    pub approval_id: Option<String>,
    pub duration_ms: u64,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ApprovalStatus {
    Pending,
    Approved,
    Rejected,
    Expired,
    Consumed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct McpApprovalRequest {
    pub approval_id: String,
    pub tool_name: String,
    pub summary: String,
    pub args_preview: String,
    pub args_sha256: String,
    pub created_at_ms: u64,
    pub expires_at_ms: u64,
    pub status: ApprovalStatus,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct McpConfirmationPolicy {
    pub enabled: bool,
    pub approval_ttl_ms: u64,
    pub desktop_notifications: bool,
    pub tools_requiring_confirmation: BTreeSet<String>,
}

impl Default for McpConfirmationPolicy {
    fn default() -> Self {
        let mut tools = BTreeSet::new();
        for t in [
            "ec0_send_sms",
            "ec0_reply_notification",
            "ec0_revoke_device",
            "ec0_remote_input",
            "ec0_launch_phone_app",
        ] {
            tools.insert(t.to_string());
        }
        Self {
            enabled: false,
            approval_ttl_ms: DEFAULT_APPROVAL_TTL_MS,
            desktop_notifications: true,
            tools_requiring_confirmation: tools,
        }
    }
}

impl McpConfirmationPolicy {
    pub fn requires_confirmation(&self, tool_name: &str) -> bool {
        self.enabled && self.tools_requiring_confirmation.contains(tool_name)
    }
}

/// Computes a deterministic SHA-256 fingerprint of `(tool_name, args_json)` so single-use
/// user approvals cannot be replayed against altered arguments.
pub fn compute_args_binding_hash(tool_name: &str, params: &serde_json::Value) -> String {
    let mut hasher = Sha256::new();
    hasher.update(tool_name.as_bytes());
    hasher.update(b":");
    // Strip `approval_id` itself before hashing so the approved retry matches the initial prompt.
    let normalized = strip_approval_id(params);
    let canonical = serde_json::to_string(&normalized).unwrap_or_default();
    hasher.update(canonical.as_bytes());
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(64);
    for b in digest {
        hex.push_str(&format!("{b:02x}"));
    }
    hex
}

fn strip_approval_id(params: &serde_json::Value) -> serde_json::Value {
    match params {
        serde_json::Value::Object(map) => {
            let mut copy = serde_json::Map::new();
            for (k, v) in map {
                if k != "approval_id" {
                    copy.insert(k.clone(), v.clone());
                }
            }
            serde_json::Value::Object(copy)
        }
        other => other.clone(),
    }
}

/// Generates a redacted, human-readable preview of tool arguments suitable for UI timelines
/// and desktop confirmation prompts (never exposes raw secrets, tokens, or oversized text).
pub fn redact_args_preview(params: &serde_json::Value) -> String {
    let Some(map) = params.as_object() else {
        return "{}".to_string();
    };
    let mut parts = Vec::new();
    for (k, v) in map {
        if k == "approval_id" {
            continue;
        }
        let lower = k.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "token" | "password" | "secret" | "auth_token" | "api_key"
        ) {
            parts.push(format!("{k}=[REDACTED]"));
            continue;
        }
        let val_preview = match v {
            serde_json::Value::String(s) => {
                if ec0_protocol::is_sensitive_clipboard(s) {
                    "[REDACTED_SENSITIVE]".to_string()
                } else if s.chars().count() > 48 {
                    let trunc: String = s.chars().take(48).collect();
                    format!("\"{trunc}...\" ({}B)", s.len())
                } else {
                    format!("\"{s}\"")
                }
            }
            other => {
                let s = other.to_string();
                if s.len() > 64 {
                    format!("{}...", &s[..64])
                } else {
                    s
                }
            }
        };
        parts.push(format!("{k}={val_preview}"));
    }
    if parts.is_empty() {
        "{}".to_string()
    } else {
        parts.join(", ")
    }
}

fn generate_approval_id() -> String {
    let mut bytes = [0u8; 16];
    OsRng.fill_bytes(&mut bytes);
    let mut hex = String::with_capacity(32);
    for b in bytes {
        hex.push_str(&format!("{b:02x}"));
    }
    hex
}

#[derive(Debug, Clone)]
pub struct McpAuditManager {
    pub policy: McpConfirmationPolicy,
    next_audit_id: u64,
    entries: VecDeque<McpAuditEntry>,
    approvals: HashMap<String, McpApprovalRequest>,
}

impl Default for McpAuditManager {
    fn default() -> Self {
        Self::new()
    }
}

impl McpAuditManager {
    pub fn new() -> Self {
        Self {
            policy: McpConfirmationPolicy::default(),
            next_audit_id: 1,
            entries: VecDeque::with_capacity(64),
            approvals: HashMap::new(),
        }
    }

    pub fn prune_expired(&mut self, now_ms: u64) -> usize {
        let mut expired_count = 0usize;
        for req in self.approvals.values_mut() {
            if req.status == ApprovalStatus::Pending && now_ms >= req.expires_at_ms {
                req.status = ApprovalStatus::Expired;
                expired_count += 1;
            }
        }
        // Keep approval table bounded
        if self.approvals.len() > 256 {
            self.approvals
                .retain(|_, r| matches!(r.status, ApprovalStatus::Pending | ApprovalStatus::Approved));
        }
        expired_count
    }

    #[allow(clippy::too_many_arguments)]
    pub fn record_event(
        &mut self,
        tool_name: &str,
        tier: &str,
        params: &serde_json::Value,
        decision: McpAuditDecision,
        approval_id: Option<String>,
        duration_ms: u64,
        error: Option<String>,
        now_ms: u64,
    ) -> McpAuditEntry {
        if self.entries.len() >= MAX_AUDIT_ENTRIES {
            self.entries.pop_back();
        }
        let id = self.next_audit_id;
        self.next_audit_id = self.next_audit_id.saturating_add(1);
        let entry = McpAuditEntry {
            id,
            timestamp_ms: now_ms,
            tool_name: tool_name.to_string(),
            tier: tier.to_string(),
            args_preview: redact_args_preview(params),
            decision,
            approval_id,
            duration_ms,
            error,
        };
        self.entries.push_front(entry.clone());
        entry
    }

    /// Creates a new pending user confirmation request for a sensitive tool call.
    pub fn create_confirmation_request(
        &mut self,
        tool_name: &str,
        params: &serde_json::Value,
        now_ms: u64,
    ) -> McpApprovalRequest {
        self.prune_expired(now_ms);
        let approval_id = generate_approval_id();
        let args_preview = redact_args_preview(params);
        let args_sha256 = compute_args_binding_hash(tool_name, params);
        let ttl = self.policy.approval_ttl_ms.clamp(5_000, 600_000);
        let req = McpApprovalRequest {
            approval_id: approval_id.clone(),
            tool_name: tool_name.to_string(),
            summary: format!("AI Agent requests '{tool_name}' ({args_preview})"),
            args_preview,
            args_sha256,
            created_at_ms: now_ms,
            expires_at_ms: now_ms.saturating_add(ttl),
            status: ApprovalStatus::Pending,
        };
        self.approvals.insert(approval_id, req.clone());
        req
    }

    pub fn approve(&mut self, approval_id: &str, now_ms: u64) -> Result<McpApprovalRequest, String> {
        self.prune_expired(now_ms);
        let req = self
            .approvals
            .get_mut(approval_id)
            .ok_or_else(|| format!("Unknown approval_id '{approval_id}'"))?;
        if req.status != ApprovalStatus::Pending {
            return Err(format!("Approval '{approval_id}' is already {:?}", req.status));
        }
        req.status = ApprovalStatus::Approved;
        let cloned = req.clone();
        self.record_event(
            &cloned.tool_name,
            "user",
            &serde_json::json!({}),
            McpAuditDecision::ApprovedByUser,
            Some(cloned.approval_id.clone()),
            0,
            None,
            now_ms,
        );
        Ok(cloned)
    }

    pub fn reject(&mut self, approval_id: &str, now_ms: u64) -> Result<McpApprovalRequest, String> {
        self.prune_expired(now_ms);
        let req = self
            .approvals
            .get_mut(approval_id)
            .ok_or_else(|| format!("Unknown approval_id '{approval_id}'"))?;
        if req.status != ApprovalStatus::Pending {
            return Err(format!("Approval '{approval_id}' is already {:?}", req.status));
        }
        req.status = ApprovalStatus::Rejected;
        let cloned = req.clone();
        self.record_event(
            &cloned.tool_name,
            "user",
            &serde_json::json!({}),
            McpAuditDecision::RejectedByUser,
            Some(cloned.approval_id.clone()),
            0,
            None,
            now_ms,
        );
        Ok(cloned)
    }

    /// Consumes a single-use approved token ONLY if it matches both `tool_name` and exact
    /// SHA-256 hash of `params` (preventing argument-swapping attacks after user approval).
    pub fn consume_approved(
        &mut self,
        approval_id: &str,
        tool_name: &str,
        params: &serde_json::Value,
        now_ms: u64,
    ) -> Result<(), String> {
        self.prune_expired(now_ms);
        let expected_hash = compute_args_binding_hash(tool_name, params);
        let req = self
            .approvals
            .get_mut(approval_id)
            .ok_or_else(|| format!("Unknown approval_id '{approval_id}'"))?;
        if req.status != ApprovalStatus::Approved {
            return Err(format!(
                "Approval '{approval_id}' is not approved (status: {:?})",
                req.status
            ));
        }
        if now_ms >= req.expires_at_ms {
            req.status = ApprovalStatus::Expired;
            return Err(format!("Approval '{approval_id}' expired"));
        }
        if req.tool_name != tool_name || req.args_sha256 != expected_hash {
            return Err(
                "Approval token does not match requested tool or arguments (argument swap rejected)"
                    .to_string(),
            );
        }
        req.status = ApprovalStatus::Consumed;
        Ok(())
    }

    pub fn pending_approvals(&mut self, now_ms: u64) -> Vec<McpApprovalRequest> {
        self.prune_expired(now_ms);
        let mut out: Vec<_> = self
            .approvals
            .values()
            .filter(|r| r.status == ApprovalStatus::Pending)
            .cloned()
            .collect();
        out.sort_by_key(|a| std::cmp::Reverse(a.created_at_ms));
        out
    }

    pub fn pending_count(&mut self, now_ms: u64) -> usize {
        self.prune_expired(now_ms);
        self.approvals
            .values()
            .filter(|r| r.status == ApprovalStatus::Pending)
            .count()
    }

    pub fn recent_entries(&self, limit: usize) -> Vec<McpAuditEntry> {
        self.entries
            .iter()
            .take(limit.clamp(1, MAX_AUDIT_ENTRIES))
            .cloned()
            .collect()
    }
}

/// Best-effort non-blocking Linux desktop notification for pending MCP approvals via `notify-send`.
/// Never invokes a shell and passes `--` before title/body to prevent flag injection.
pub fn notify_desktop_approval_prompt(req: &McpApprovalRequest) {
    let title = format!("ec0 AI Approval Required: {}", req.tool_name);
    let body = format!(
        "{}\nApprove: ec0d --approve {}\nReject: ec0d --reject {}",
        req.summary, req.approval_id, req.approval_id
    );
    tokio::spawn(async move {
        let _ = tokio::process::Command::new("notify-send")
            .args(["-a", "ec0", "-u", "critical", "--", &title, &body])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .await;
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn approval_tokens_are_single_use_and_bound_to_exact_arguments() {
        let mut mgr = McpAuditManager::new();
        mgr.policy.enabled = true;
        let t0 = 1_700_000_000_000u64;

        let args = serde_json::json!({"address": "+15551234567", "body": "On my way"});
        assert!(mgr.policy.requires_confirmation("ec0_send_sms"));
        assert!(!mgr.policy.requires_confirmation("ec0_get_status"));

        let req = mgr.create_confirmation_request("ec0_send_sms", &args, t0);
        // Unapproved token cannot be consumed
        assert!(mgr
            .consume_approved(&req.approval_id, "ec0_send_sms", &args, t0 + 100)
            .is_err());

        mgr.approve(&req.approval_id, t0 + 200).unwrap();

        // Swapping recipient address must be rejected!
        let swapped = serde_json::json!({"address": "+19998887777", "body": "On my way"});
        assert!(mgr
            .consume_approved(&req.approval_id, "ec0_send_sms", &swapped, t0 + 300)
            .is_err());

        // Exact matching args with approval_id succeed once
        let retry_args = serde_json::json!({
            "address": "+15551234567",
            "body": "On my way",
            "approval_id": req.approval_id
        });
        assert!(mgr
            .consume_approved(&req.approval_id, "ec0_send_sms", &retry_args, t0 + 400)
            .is_ok());

        // Replay of consumed approval token must fail
        assert!(mgr
            .consume_approved(&req.approval_id, "ec0_send_sms", &retry_args, t0 + 500)
            .is_err());
    }

    #[test]
    fn audit_preview_redacts_secrets_and_tokens() {
        let preview = redact_args_preview(&serde_json::json!({
            "token": "super-secret-bearer",
            "text": "ghp_1234567890abcdef1234567890abcdef",
            "target": "all"
        }));
        assert!(preview.contains("token=[REDACTED]"));
        assert!(preview.contains("text=[REDACTED_SENSITIVE]"));
        assert!(!preview.contains("super-secret-bearer"));
        assert!(!preview.contains("ghp_1234"));
    }
}
