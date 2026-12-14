//! Authenticated loopback IPC bridge client + strict security input validator.
//!
//! Connects strictly to `127.0.0.1` using the ephemeral port and 256-bit bearer token
//! written by the running ec0 desktop app to `~/.config/ec0/agent-bridge.json` (mode `0600`).

use std::env;
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream};
use std::path::{Component, Path, PathBuf};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use thiserror::Error;

use crate::protocol::{allowed_params_for_tool, required_tier_for_tool, PermissionTier};

const DEFAULT_CONNECT_TIMEOUT_MS: u64 = 1_500;
const DEFAULT_IO_TIMEOUT_MS: u64 = 15_000;
const MAX_LOCAL_SEND_BYTES: u64 = 10 * 1024 * 1024 * 1024; // 10 GiB sanity cap

#[derive(Debug, Error)]
pub enum BridgeError {
    #[error("ec0 desktop app is not running or its AI Agent Bridge is disabled (missing {0}). Open ec0 -> Settings -> Power User Mode -> AI Agents & MCP (Rust ec0-mcp).")]
    NotRunning(String),
    #[error("Failed to read bridge metadata: {0}")]
    InvalidConfig(String),
    #[error("Security violation: {0}")]
    SecurityRejected(String),
    #[error("PERMISSION_DENIED: Tool '{tool}' requires '{required}' permission tier (currently '{current}'). Enable Full Control in ec0 -> Settings -> Power User Mode -> AI Agents & MCP (Rust ec0-mcp).")]
    PermissionDenied {
        tool: String,
        required: String,
        current: String,
    },
    #[error("Invalid argument: {0}")]
    InvalidArgument(String),
    #[error("IPC connection failed: {0}")]
    Io(String),
    #[error("ec0 engine returned error: {0}")]
    RemoteError(String),
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BridgeDescriptor {
    pub host: String,
    pub port: u16,
    pub token: String,
    #[serde(default = "default_tier")]
    pub permission_tier: String,
    #[serde(default)]
    pub pid: u64,
    #[serde(default)]
    pub daemon: Option<String>,
}

fn default_tier() -> String {
    "standard".to_string()
}

pub trait BridgeTransport: Send + Sync {
    fn invoke(&self, action: &str, params: Value) -> Result<Value, BridgeError>;
    fn current_tier(&self) -> Result<PermissionTier, BridgeError>;
    fn is_headless_ec0d(&self) -> bool {
        false
    }
}

/// Live loopback TCP client backed by `~/.config/ec0/agent-bridge.json`.
#[derive(Debug, Clone)]
pub struct LoopbackBridgeClient {
    descriptor_path: PathBuf,
    tier_override: Option<PermissionTier>,
}

impl LoopbackBridgeClient {
    pub fn from_env() -> Self {
        let descriptor_path = env::var("EC0_AGENT_BRIDGE_FILE")
            .map(PathBuf::from)
            .unwrap_or_else(|_| default_bridge_file_path());
        let tier_override = env::var("EC0_MCP_TIER")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(|s| PermissionTier::parse(&s));
        Self {
            descriptor_path,
            tier_override,
        }
    }

    #[cfg(test)]
    pub fn with_path(descriptor_path: PathBuf, tier_override: Option<PermissionTier>) -> Self {
        Self {
            descriptor_path,
            tier_override,
        }
    }

    fn load_descriptor(&self) -> Result<BridgeDescriptor, BridgeError> {
        let raw = fs::read_to_string(&self.descriptor_path)
            .map_err(|_| BridgeError::NotRunning(self.descriptor_path.display().to_string()))?;
        let desc: BridgeDescriptor = serde_json::from_str(&raw)
            .map_err(|e| BridgeError::InvalidConfig(e.to_string()))?;

        // Enforce strict loopback-only host so a tampered config can never cause SSRF.
        if desc.host != "127.0.0.1" && desc.host != "::1" && desc.host != "localhost" {
            return Err(BridgeError::SecurityRejected(format!(
                "Refusing non-loopback bridge host '{}'",
                desc.host
            )));
        }
        if desc.port == 0 || desc.token.trim().len() < 16 {
            return Err(BridgeError::InvalidConfig(
                "Invalid bridge port or bearer token".to_string(),
            ));
        }
        Ok(desc)
    }

    fn effective_tier(&self, desc: &BridgeDescriptor) -> PermissionTier {
        let remote = PermissionTier::parse(&desc.permission_tier);
        match self.tier_override {
            // Env override can only restrict further, never escalate beyond what the user granted in the desktop app!
            Some(ov) => remote.min(ov),
            None => remote,
        }
    }
}

impl BridgeTransport for LoopbackBridgeClient {
    fn current_tier(&self) -> Result<PermissionTier, BridgeError> {
        let desc = self.load_descriptor()?;
        Ok(self.effective_tier(&desc))
    }

    fn is_headless_ec0d(&self) -> bool {
        self.load_descriptor()
            .ok()
            .and_then(|d| d.daemon)
            .map(|d| d.eq_ignore_ascii_case("ec0d-rust"))
            .unwrap_or(false)
    }

    fn invoke(&self, action: &str, params: Value) -> Result<Value, BridgeError> {
        let desc = self.load_descriptor()?;
        let effective = self.effective_tier(&desc);
        enforce_tool_policy(action, &params, effective)?;

        let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), desc.port);
        let mut stream =
            TcpStream::connect_timeout(&addr, Duration::from_millis(DEFAULT_CONNECT_TIMEOUT_MS))
                .map_err(|e| {
                    BridgeError::Io(format!(
                        "Could not connect to ec0 desktop bridge on 127.0.0.1:{}: {}",
                        desc.port, e
                    ))
                })?;
        let _ = stream.set_read_timeout(Some(Duration::from_millis(DEFAULT_IO_TIMEOUT_MS)));
        let _ = stream.set_write_timeout(Some(Duration::from_millis(DEFAULT_IO_TIMEOUT_MS)));

        let payload = json!({
            "token": desc.token,
            "action": action,
            "params": params,
        });
        let mut line = serde_json::to_string(&payload)
            .map_err(|e| BridgeError::InvalidConfig(e.to_string()))?;
        line.push('\n');
        stream
            .write_all(line.as_bytes())
            .and_then(|_| stream.flush())
            .map_err(|e| BridgeError::Io(e.to_string()))?;

        let mut reader = BufReader::new(stream);
        let mut response_line = String::new();
        reader
            .read_line(&mut response_line)
            .map_err(|e| BridgeError::Io(e.to_string()))?;
        if response_line.trim().is_empty() {
            return Err(BridgeError::Io(
                "ec0 desktop bridge closed connection without response".to_string(),
            ));
        }
        let resp: Value = serde_json::from_str(&response_line)
            .map_err(|e| BridgeError::Io(format!("Malformed bridge JSON: {}", e)))?;

        if resp.get("ok").and_then(Value::as_bool) == Some(true) {
            Ok(resp.get("data").cloned().unwrap_or_else(|| json!({})))
        } else {
            let msg = resp
                .get("error")
                .and_then(Value::as_str)
                .unwrap_or("Unknown bridge error");
            Err(BridgeError::RemoteError(msg.to_string()))
        }
    }
}

pub fn default_bridge_file_path() -> PathBuf {
    if let Ok(xdg) = env::var("XDG_CONFIG_HOME") {
        if !xdg.trim().is_empty() {
            return PathBuf::from(xdg).join("ec0").join("agent-bridge.json");
        }
    }
    let home = env::var("HOME").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(home)
        .join(".config")
        .join("ec0")
        .join("agent-bridge.json")
}

/// Validates both the permission tier and all security-sensitive inputs before sending over IPC.
pub fn enforce_tool_policy(
    tool_name: &str,
    params: &Value,
    active_tier: PermissionTier,
) -> Result<(), BridgeError> {
    let required = required_tier_for_tool(tool_name)
        .ok_or_else(|| BridgeError::InvalidArgument(format!("Unknown tool '{}'", tool_name)))?;

    if active_tier < required {
        return Err(BridgeError::PermissionDenied {
            tool: tool_name.to_string(),
            required: required.as_str().to_string(),
            current: active_tier.as_str().to_string(),
        });
    }

    // Enforce JSON Schema `additionalProperties: false` so mistyped/injected keys
    // (such as `{"path":"/../../etc/passwd"}` or `{"active":false}`) are rejected
    // explicitly instead of silently falling back to defaults.
    if let Some(allowed) = allowed_params_for_tool(tool_name) {
        match params {
            Value::Null => {}
            Value::Object(map) => {
                for key in map.keys() {
                    if !allowed.contains(&key.as_str()) {
                        let expected = if allowed.is_empty() {
                            "none".to_string()
                        } else {
                            allowed.join(", ")
                        };
                        return Err(BridgeError::InvalidArgument(format!(
                            "Unknown parameter '{}' for tool '{}' (allowed: {})",
                            key, tool_name, expected
                        )));
                    }
                }
            }
            _ => {
                return Err(BridgeError::InvalidArgument(format!(
                    "Arguments for tool '{}' must be a JSON object",
                    tool_name
                )));
            }
        }
    }

    match tool_name {
        "ec0_handoff_url" => {
            let url = params
                .get("url")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'url'".into()))?;
            validate_safe_url(url)?;
        }
        "ec0_list_remote_files" => {
            let rp = params
                .get("remote_path")
                .and_then(Value::as_str)
                .unwrap_or("/");
            validate_remote_path(rp)?;
        }
        "ec0_read_remote_file" => {
            let rp = params
                .get("remote_path")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'remote_path'".into()))?;
            validate_remote_path(rp)?;
        }
        "ec0_send_file" => {
            let fp = params
                .get("file_path")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'file_path'".into()))?;
            validate_local_send_file(fp)?;
        }
        "ec0_set_focus_mode" => {
            let mode = params
                .get("mode")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'mode'".into()))?;
            if !matches!(mode, "off" | "dnd" | "work" | "meeting" | "sleep") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid focus mode '{}'",
                    mode
                )));
            }
        }
        "ec0_send_clipboard" => {
            let text = params
                .get("text")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'text'".into()))?;
            if text.is_empty() || text.len() > 262_144 {
                return Err(BridgeError::InvalidArgument(
                    "Clipboard text must be between 1 byte and 256 KiB".into(),
                ));
            }
        }
        "ec0_launch_phone_app" => {
            let pkg = params
                .get("package_name")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'package_name'".into()))?;
            if pkg.len() < 3
                || pkg.len() > 160
                || !pkg
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_')
            {
                return Err(BridgeError::SecurityRejected(format!(
                    "Invalid Android package name '{}'",
                    pkg
                )));
            }
        }
        "ec0_sidecar_control" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(action, "start" | "stop" | "toggle") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid sidecar action '{}'",
                    action
                )));
            }
        }
        "ec0_universal_control" => {
            if let Some(edge) = params.get("edge").and_then(Value::as_str) {
                if !matches!(edge, "off" | "left" | "right" | "top" | "bottom") {
                    return Err(BridgeError::InvalidArgument(format!(
                        "Invalid universal control edge '{}'",
                        edge
                    )));
                }
            }
        }
        "ec0_capture_from_phone" => {
            let mode = params
                .get("mode")
                .and_then(Value::as_str)
                .unwrap_or("photo");
            if !matches!(mode, "photo" | "document_scan" | "sketch") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid capture mode '{}'",
                    mode
                )));
            }
        }
        "ec0_audio_control" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(action, "toggle_phone_audio" | "toggle_call_audio") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid audio control action '{}'",
                    action
                )));
            }
        }
        "ec0_pocket_shelf" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(action, "enqueue" | "list" | "cancel" | "clear_finished") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid pocket shelf action '{}'",
                    action
                )));
            }
            if action == "enqueue" {
                let fp = params
                    .get("file_path")
                    .and_then(Value::as_str)
                    .ok_or_else(|| BridgeError::InvalidArgument("Missing 'file_path'".into()))?;
                validate_local_send_file(fp)?;
            }
        }
        "ec0_ocr_document" => {
            let ip = params
                .get("image_path")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'image_path'".into()))?;
            validate_local_send_file(ip)?;
            if let Some(lang) = params.get("lang").and_then(Value::as_str) {
                if lang.len() > 32
                    || lang.starts_with('-')
                    || !lang
                        .chars()
                        .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '+')
                {
                    return Err(BridgeError::SecurityRejected(format!(
                        "Invalid OCR language code '{}'",
                        lang
                    )));
                }
            }
        }
        "ec0_clipboard_vault" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(
                action,
                "pin" | "unpin" | "remove" | "clear_unpinned" | "purge_expired" | "search"
            ) {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid clipboard vault action '{}'",
                    action
                )));
            }
        }
        "ec0_notification_rule" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(action, "set" | "remove" | "list") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid notification rule action '{}'",
                    action
                )));
            }
            if matches!(action, "set" | "remove") {
                let pkg = params
                    .get("package_name")
                    .and_then(Value::as_str)
                    .ok_or_else(|| BridgeError::InvalidArgument("Missing 'package_name'".into()))?;
                if pkg.len() < 3
                    || pkg.len() > 160
                    || !pkg.contains('.')
                    || !pkg
                        .chars()
                        .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_')
                {
                    return Err(BridgeError::SecurityRejected(format!(
                        "Invalid Android package name '{}'",
                        pkg
                    )));
                }
            }
        }
        "ec0_notification_action" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(
                action,
                "mark_read" | "archive" | "delete" | "reply" | "open" | "custom"
            ) {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid notification quick action '{}'",
                    action
                )));
            }
        }
        "ec0_usb_transport" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(
                action,
                "status" | "probe" | "set_auto_boost" | "select_stream" | "setup_tunnel"
            ) {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid USB transport action '{}'",
                    action
                )));
            }
            if let Some(serial) = params.get("serial").and_then(Value::as_str) {
                if serial.is_empty()
                    || serial.len() > 128
                    || serial.starts_with('-')
                    || !serial
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
                {
                    return Err(BridgeError::SecurityRejected(format!(
                        "Unsafe ADB serial '{}'",
                        serial
                    )));
                }
            }
            for port_key in ["remote_port", "local_port"] {
                if let Some(p) = params.get(port_key).and_then(Value::as_u64) {
                    if p == 0 || p > 65535 {
                        return Err(BridgeError::InvalidArgument(format!(
                            "Invalid port '{p}' for '{port_key}'"
                        )));
                    }
                }
            }
        }
        "ec0_mesh_switch" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .ok_or_else(|| BridgeError::InvalidArgument("Missing 'action'".into()))?;
            if !matches!(action, "search" | "select" | "register") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid mesh switch action '{}'",
                    action
                )));
            }
        }
        "ec0_mcp_audit" => {
            let action = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("list");
            if !matches!(action, "list" | "pending" | "approve" | "reject" | "set_policy") {
                return Err(BridgeError::InvalidArgument(format!(
                    "Invalid audit action '{}'",
                    action
                )));
            }
            // Prevent ReadOnly/Standard agents from self-approving or weakening confirmation policy.
            if matches!(action, "approve" | "reject" | "set_policy")
                && active_tier < PermissionTier::FullControl
            {
                return Err(BridgeError::PermissionDenied {
                    tool: format!("ec0_mcp_audit:{action}"),
                    required: PermissionTier::FullControl.as_str().to_string(),
                    current: active_tier.as_str().to_string(),
                });
            }
        }
        _ => {}
    }

    Ok(())
}

pub fn validate_safe_url(raw: &str) -> Result<(), BridgeError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 4096 {
        return Err(BridgeError::InvalidArgument("URL length out of bounds".into()));
    }
    if trimmed.chars().any(|c| c.is_control()) {
        return Err(BridgeError::SecurityRejected(
            "URL must not contain control characters".into(),
        ));
    }
    let lower = trimmed.to_ascii_lowercase();
    if !(lower.starts_with("https://") || lower.starts_with("http://")) {
        return Err(BridgeError::SecurityRejected(
            "Only http:// and https:// URLs are allowed for cross-device handoff".into(),
        ));
    }
    Ok(())
}

pub fn validate_remote_path(raw: &str) -> Result<(), BridgeError> {
    if raw.is_empty() || raw.len() > 1024 || raw.contains('\0') || raw.contains('\\') {
        return Err(BridgeError::SecurityRejected(
            "Invalid remote phone path".into(),
        ));
    }
    for comp in Path::new(raw).components() {
        if matches!(comp, Component::ParentDir) {
            return Err(BridgeError::SecurityRejected(
                "Path traversal ('..') is forbidden in remote_path".into(),
            ));
        }
    }
    Ok(())
}

pub fn validate_local_send_file(raw: &str) -> Result<PathBuf, BridgeError> {
    if raw.trim().is_empty() || raw.contains('\0') {
        return Err(BridgeError::SecurityRejected("Invalid file_path".into()));
    }
    let path = Path::new(raw);
    if !path.is_absolute() {
        return Err(BridgeError::InvalidArgument(
            "file_path must be an absolute path".into(),
        ));
    }
    let canonical = fs::canonicalize(path)
        .map_err(|e| BridgeError::InvalidArgument(format!("File not accessible: {}", e)))?;
    // Block pseudo-filesystems and sensitive system paths
    let canonical_str = canonical.to_string_lossy();
    if canonical_str.starts_with("/proc/")
        || canonical_str.starts_with("/sys/")
        || canonical_str.starts_with("/dev/")
    {
        return Err(BridgeError::SecurityRejected(
            "Cannot send files from system pseudo-filesystems (/proc, /sys, /dev)".into(),
        ));
    }
    let meta = fs::metadata(&canonical)
        .map_err(|e| BridgeError::InvalidArgument(format!("Cannot stat file: {}", e)))?;
    if !meta.is_file() {
        return Err(BridgeError::InvalidArgument(
            "file_path must point to a regular file".into(),
        ));
    }
    if meta.len() > MAX_LOCAL_SEND_BYTES {
        return Err(BridgeError::InvalidArgument(
            "File exceeds 10 GiB safety cap".into(),
        ));
    }
    Ok(canonical)
}
