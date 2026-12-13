//! MCP (Model Context Protocol) JSON-RPC 2.0 schema definitions, tool catalog,
//! resource catalog, prompt templates, and one-shot client config generators.

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

pub const PROTOCOL_VERSION: &str = "2025-03-26";
pub const SERVER_NAME: &str = "ec0-mcp";
pub const SERVER_VERSION: &str = env!("CARGO_PKG_VERSION");

/// Security permission tier controlling what an AI agent may execute.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PermissionTier {
    /// Inspect status, devices, clipboard, notifications, SMS threads, active tabs, and phone file listings.
    ReadOnly = 0,
    /// Everyday continuity: clipboard sync, URL handoff, file send/download, focus mode, media, ring, camera, mirror.
    Standard = 1,
    /// Full remote automation: remote touch/text input, SMS sending, notification replies, app launch, device revocation.
    FullControl = 2,
}

impl PermissionTier {
    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "read_only" | "readonly" | "read" => Self::ReadOnly,
            "full_control" | "full" | "admin" => Self::FullControl,
            _ => Self::Standard,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::ReadOnly => "read_only",
            Self::Standard => "standard",
            Self::FullControl => "full_control",
        }
    }
}

#[derive(Debug, Deserialize)]
pub struct JsonRpcRequest {
    pub jsonrpc: Option<String>,
    pub id: Option<Value>,
    pub method: String,
    #[serde(default)]
    pub params: Value,
}

#[derive(Debug, Serialize)]
pub struct JsonRpcResponse {
    pub jsonrpc: &'static str,
    pub id: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub result: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<JsonRpcError>,
}

#[derive(Debug, Serialize)]
pub struct JsonRpcError {
    pub code: i32,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<Value>,
}

impl JsonRpcResponse {
    pub fn ok(id: Value, result: Value) -> Self {
        Self {
            jsonrpc: "2.0",
            id,
            result: Some(result),
            error: None,
        }
    }

    pub fn err(id: Value, code: i32, message: impl Into<String>) -> Self {
        Self {
            jsonrpc: "2.0",
            id,
            result: None,
            error: Some(JsonRpcError {
                code,
                message: message.into(),
                data: None,
            }),
        }
    }
}

/// Minimum permission tier required to invoke a given ec0 MCP tool.
pub fn required_tier_for_tool(tool_name: &str) -> Option<PermissionTier> {
    use PermissionTier::*;
    match tool_name {
        // Read-only inspection tools
        "ec0_get_status"
        | "ec0_get_pairing_qr"
        | "ec0_list_devices"
        | "ec0_get_clipboard"
        | "ec0_list_notifications"
        | "ec0_get_active_tabs"
        | "ec0_list_remote_files"
        | "ec0_list_sms_threads" => Some(ReadOnly),

        // Standard everyday continuity actions
        "ec0_select_active_device"
        | "ec0_connect_device"
        | "ec0_send_clipboard"
        | "ec0_handoff_url"
        | "ec0_send_file"
        | "ec0_read_remote_file"
        | "ec0_dismiss_notification"
        | "ec0_set_focus_mode"
        | "ec0_media_control"
        | "ec0_ring_device"
        | "ec0_camera_control"
        | "ec0_screen_mirror_control"
        | "ec0_sidecar_control"
        | "ec0_universal_control"
        | "ec0_capture_from_phone"
        | "ec0_audio_control"
        | "ec0_rotate_session_keys" => Some(Standard),

        // High-impact automation actions requiring explicit opt-in
        "ec0_remote_input"
        | "ec0_reply_notification"
        | "ec0_send_sms"
        | "ec0_launch_phone_app"
        | "ec0_revoke_device" => Some(FullControl),

        _ => None,
    }
}

/// Complete catalog of ec0 MCP tools with concise descriptions and strict JSON Schemas.
pub fn tool_definitions() -> Value {
    json!([
        {
            "name": "ec0_get_status",
            "description": "Get live status of the ec0 continuity engine: active transport, connected device count, security suite, focus mode, mirror/sidecar/universal-control/camera state, and current AI permission tier.",
            "inputSchema": {
                "type": "object",
                "properties": {},
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_get_pairing_qr",
            "description": "Retrieve (or rotate) the single-use encrypted ec0://pair?... QR URI for pairing a phone or tablet without needing the desktop GUI.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "refresh": { "type": "boolean", "default": false, "description": "Rotate a fresh single-use pairing nonce before returning." }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_list_devices",
            "description": "List all paired phones, tablets, and nearby discovered devices with live connection state, battery percentage, charging status, transport path, and active selection.",
            "inputSchema": {
                "type": "object",
                "properties": {},
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_select_active_device",
            "description": "Select which paired device is the active target for single-device actions (screen mirror, camera, file browser, remote input).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device_id": { "type": "string", "description": "Paired device ID or exact alias from ec0_list_devices." }
                },
                "required": ["device_id"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_connect_device",
            "description": "Trigger an immediate reconnect attempt to a paired offline device (or all paired devices if device_id is omitted).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device_id": { "type": "string", "description": "Optional device ID. Omit to reconnect all paired devices concurrently." }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_get_clipboard",
            "description": "Read the current desktop clipboard summary and recent non-sensitive cross-device clipboard shelf items.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 20, "default": 10 }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_send_clipboard",
            "description": "Copy text to the local clipboard and immediately push it over the encrypted channel to a specific paired device or all connected devices.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "text": { "type": "string", "minLength": 1, "maxLength": 262144, "description": "UTF-8 text to sync to paired device clipboard(s)." },
                    "target": { "type": "string", "default": "all", "description": "'all' (default) or a specific paired device_id." }
                },
                "required": ["text"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_handoff_url",
            "description": "Hand off an http:// or https:// URL or active browser tab (with optional title and media timestamp) so it opens or appears as a 1-tap Handoff banner on paired devices.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "url": { "type": "string", "description": "Safe http:// or https:// URL to hand off." },
                    "title": { "type": "string", "default": "", "description": "Optional page or video title." },
                    "media_position_sec": { "type": "integer", "minimum": 0, "default": 0 },
                    "target": { "type": "string", "default": "all", "description": "'all' or a specific paired device_id." }
                },
                "required": ["url"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_get_active_tabs",
            "description": "Get the latest browser tab or URL handed off from paired mobile devices.",
            "inputSchema": {
                "type": "object",
                "properties": {},
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_send_file",
            "description": "Send a local file from the Linux host to a paired device (or all connected devices) over the encrypted resumable SHA-256 verified transfer channel.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "file_path": { "type": "string", "description": "Absolute local path to an existing regular file." },
                    "device_id": { "type": "string", "description": "Optional target paired device_id. Omit to send to the currently active paired device, or pass 'all' to fan out to all connected devices." }
                },
                "required": ["file_path"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_list_remote_files",
            "description": "List files and folders inside the active paired phone's shared storage (VFS).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "remote_path": { "type": "string", "default": "/", "description": "Phone-relative path (e.g. '/', '/DCIM/Camera', '/Download'). Must not contain '..'." }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_read_remote_file",
            "description": "Download a file from the paired phone's shared storage into the desktop's ec0 Downloads folder and return its saved local path.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "remote_path": { "type": "string", "description": "Phone-relative file path returned by ec0_list_remote_files." }
                },
                "required": ["remote_path"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_list_notifications",
            "description": "List recent notifications relayed from paired Android devices (including app name, title, body, reply capability, and extracted 2FA OTP codes).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50, "default": 20 }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_dismiss_notification",
            "description": "Dismiss a relayed notification on both desktop and the source paired phone.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "notification_id": { "type": "string" }
                },
                "required": ["notification_id"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_reply_notification",
            "description": "[Requires Full Control tier] Send a direct inline reply to a replyable phone notification (e.g. WhatsApp, Signal, Messages).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "notification_id": { "type": "string" },
                    "reply_text": { "type": "string", "minLength": 1, "maxLength": 2000 }
                },
                "required": ["notification_id", "reply_text"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_list_sms_threads",
            "description": "List recent synced SMS conversation threads from the paired phone.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "refresh": { "type": "boolean", "default": false, "description": "Request a fresh SMS sync from the phone before listing." }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_send_sms",
            "description": "[Requires Full Control tier] Send an SMS text message via the paired Android phone.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "address": { "type": "string", "minLength": 3, "maxLength": 32, "description": "Recipient phone number." },
                    "body": { "type": "string", "minLength": 1, "maxLength": 1600, "description": "SMS message text." }
                },
                "required": ["address", "body"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_set_focus_mode",
            "description": "Synchronize Focus / Do Not Disturb mode across desktop and all connected paired devices simultaneously.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "mode": { "type": "string", "enum": ["off", "dnd", "work", "meeting"] }
                },
                "required": ["mode"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_media_control",
            "description": "Control media playback or volume on the paired device.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["play_pause", "next", "previous", "set_volume"] },
                    "volume_pct": { "type": "integer", "minimum": 0, "maximum": 100, "description": "Required when action is 'set_volume'." }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_ring_device",
            "description": "Start or stop Find My Phone siren on the active paired phone (rings even in Silent/DND mode).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "ring": { "type": "boolean", "default": true }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_camera_control",
            "description": "Control Continuity Camera (use phone as virtual webcam/mic on Linux).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["start", "stop", "switch_lens", "toggle_mic", "flash_on", "flash_off", "zoom"] },
                    "zoom_x100": { "type": "integer", "minimum": 100, "maximum": 500, "description": "Used when action is 'zoom' (100 = 1x, 200 = 2x)." }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_screen_mirror_control",
            "description": "Start or stop Zero-ADB encrypted screen mirroring for the active paired phone, or save a screenshot of the active mirror frame.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["start", "stop", "screenshot"] },
                    "device_id": { "type": "string", "description": "Optional target paired device_id." }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_sidecar_control",
            "description": "Start, stop, or toggle Extended Sidecar wireless secondary display on the paired phone/tablet.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["start", "stop", "toggle"] }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_universal_control",
            "description": "Configure Universal Control screen-edge cursor handoff ('off', 'left', 'right', 'top', 'bottom') or immediately return the cursor back to the laptop.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "edge": { "type": "string", "enum": ["off", "left", "right", "top", "bottom"] },
                    "return_cursor": { "type": "boolean", "default": false }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_capture_from_phone",
            "description": "Trigger Continuity Capture ('Insert from Phone') to capture a photo, document scan, or sketch directly into the desktop clipboard.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "mode": { "type": "string", "enum": ["photo", "document_scan", "sketch"], "default": "photo" }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_audio_control",
            "description": "Toggle Phone-to-PC audio sink streaming or full-duplex call audio handoff.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["toggle_phone_audio", "toggle_call_audio"] }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_remote_input",
            "description": "[Requires Full Control tier] Inject touch tap, swipe, navigation key, or text into the active paired phone over the encrypted session.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["tap", "swipe", "text", "back", "home", "recents"] },
                    "x_permille": { "type": "integer", "minimum": 0, "maximum": 1000, "default": 500 },
                    "y_permille": { "type": "integer", "minimum": 0, "maximum": 1000, "default": 500 },
                    "end_x_permille": { "type": "integer", "minimum": 0, "maximum": 1000, "default": 500 },
                    "end_y_permille": { "type": "integer", "minimum": 0, "maximum": 1000, "default": 500 },
                    "duration_ms": { "type": "integer", "minimum": 10, "maximum": 2000, "default": 120 },
                    "text": { "type": "string", "maxLength": 2048 }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_launch_phone_app",
            "description": "[Requires Full Control tier] Launch an installed Android app by package name on the paired phone.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "package_name": { "type": "string", "minLength": 3, "maxLength": 160 }
                },
                "required": ["package_name"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_rotate_session_keys",
            "description": "Trigger immediate forward-secret AEAD session key rotation across all active encrypted device sessions.",
            "inputSchema": {
                "type": "object",
                "properties": {},
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_revoke_device",
            "description": "[Requires Full Control tier] Immediately revoke a lost or untrusted paired device, kill its live session, and delete its cryptographic pin.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "device_id": { "type": "string" }
                },
                "required": ["device_id"],
                "additionalProperties": false
            }
        }
    ])
}

/// Read-only MCP Resources exposed to agents for ambient context loading.
pub fn resource_definitions() -> Value {
    json!([
        {
            "uri": "ec0://status",
            "name": "ec0 Engine Status",
            "description": "Live connection state, security suite, active device, focus mode, and permission tier.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://devices",
            "name": "Paired & Nearby Devices",
            "description": "All paired phones/tablets with live online state, battery level, and transport.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://clipboard",
            "name": "Universal Clipboard Shelf",
            "description": "Recent non-sensitive cross-device clipboard items.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://notifications",
            "name": "Relayed Phone Notifications",
            "description": "Recent Android notifications and extracted 2FA OTP codes.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://agent-guide",
            "name": "ec0 AI Agent Integration Guide",
            "description": "Best practices, permission tiers, and multi-device workflows for AI agents using ec0.",
            "mimeType": "text/markdown"
        }
    ])
}

/// Reusable MCP workflow prompts agents can present to users.
pub fn prompt_definitions() -> Value {
    json!([
        {
            "name": "cross_device_handoff",
            "description": "Send a link, note, or local file from this desktop to the user's phone or tablet and confirm delivery.",
            "arguments": [
                { "name": "item", "description": "URL, text snippet, or local file path to send", "required": true },
                { "name": "target", "description": "Optional device alias or 'all'", "required": false }
            ]
        },
        {
            "name": "phone_triage_and_reply",
            "description": "Summarize unread phone notifications and SMS threads, extract any 2FA codes, and draft replies before sending.",
            "arguments": []
        },
        {
            "name": "focus_workspace",
            "description": "Enable Work or Meeting Focus mode across all paired devices and pause active media playback.",
            "arguments": [
                { "name": "mode", "description": "dnd, work, meeting, or off", "required": true }
            ]
        },
        {
            "name": "pull_latest_phone_photos",
            "description": "Inspect /DCIM/Camera on the paired phone and pull requested recent photos to the desktop.",
            "arguments": [
                { "name": "count", "description": "How many recent files to inspect", "required": false }
            ]
        }
    ])
}

pub fn render_prompt(name: &str, args: &Value) -> Option<Value> {
    match name {
        "cross_device_handoff" => {
            let item = args.get("item").and_then(Value::as_str).unwrap_or("");
            let target = args.get("target").and_then(Value::as_str).unwrap_or("all");
            Some(json!({
                "description": "Cross-device handoff workflow",
                "messages": [{
                    "role": "user",
                    "content": {
                        "type": "text",
                        "text": format!(
                            "First call ec0_list_devices to confirm connected devices. Then deliver '{}' to target '{}': use ec0_handoff_url if it is an http(s) URL, ec0_send_file if it is a local file path, or ec0_send_clipboard for plain text. Report concise delivery confirmation.",
                            item, target
                        )
                    }
                }]
            }))
        }
        "phone_triage_and_reply" => Some(json!({
            "description": "Summarize notifications and SMS safely",
            "messages": [{
                "role": "user",
                "content": {
                    "type": "text",
                    "text": "Call ec0_list_notifications and ec0_list_sms_threads. Group messages by urgency, highlight any 2FA codes, and ask for confirmation before calling ec0_reply_notification or ec0_send_sms."
                }
            }]
        })),
        "focus_workspace" => {
            let mode = args.get("mode").and_then(Value::as_str).unwrap_or("work");
            Some(json!({
                "description": "Synchronize focus mode across devices",
                "messages": [{
                    "role": "user",
                    "content": {
                        "type": "text",
                        "text": format!(
                            "Call ec0_set_focus_mode with mode='{}' so desktop and all connected phones/tablets switch together, and report how many devices were synced.",
                            mode
                        )
                    }
                }]
            }))
        }
        "pull_latest_phone_photos" => {
            let count = args.get("count").and_then(Value::as_str).unwrap_or("5");
            Some(json!({
                "description": "Inspect and pull recent phone photos",
                "messages": [{
                    "role": "user",
                    "content": {
                        "type": "text",
                        "text": format!(
                            "Call ec0_list_remote_files on '/DCIM/Camera', list the {} newest files with sizes, and use ec0_read_remote_file for any the user asks to pull.",
                            count
                        )
                    }
                }]
            }))
        }
        _ => None,
    }
}

pub const AGENT_INTEGRATION_GUIDE: &str = r#"# ec0 AI Agent Integration Guide (MCP)

You are connected to **ec0** — a private, post-quantum encrypted Linux + Android continuity engine running locally on this machine.

## Quick Rules for Reliable Multi-Device Actions
1. **Check live devices first**: Call `ec0_list_devices` before targeting a specific phone or tablet so you use exact `device_id` values and know which devices are currently online.
2. **Respect Permission Tiers**:
   - `read_only`: Inspection only (`ec0_get_status`, `ec0_list_devices`, `ec0_get_clipboard`, `ec0_list_notifications`, `ec0_list_remote_files`, `ec0_list_sms_threads`).
   - `standard` (default): Everyday continuity (`ec0_send_clipboard`, `ec0_handoff_url`, `ec0_send_file`, `ec0_read_remote_file`, `ec0_set_focus_mode`, `ec0_media_control`, `ec0_ring_device`, `ec0_camera_control`, `ec0_screen_mirror_control`).
   - `full_control` (opt-in): High-impact actions (`ec0_remote_input`, `ec0_reply_notification`, `ec0_send_sms`, `ec0_launch_phone_app`, `ec0_revoke_device`).
   If a tool returns `PERMISSION_DENIED`, tell the user to open **ec0 -> Settings -> Power Mode -> AI Agents (MCP)** and switch Permission Tier to **Full Control**.
3. **Multi-device fan-out**: Passing `"target": "all"` to `ec0_send_clipboard`, `ec0_handoff_url`, or `"device_id": "all"` to `ec0_send_file` fans out simultaneously across every connected phone and tablet.
4. **Confirm outbound messages**: Always ask the user before calling `ec0_send_sms`, `ec0_reply_notification`, or `ec0_revoke_device`.
"#;

/// Generates ready-to-paste client configuration snippets for popular MCP hosts.
pub fn print_client_config(client: &str, binary_path: &str) -> String {
    match client.trim().to_ascii_lowercase().as_str() {
        "claude" | "claude-desktop" => serde_json::to_string_pretty(&json!({
            "mcpServers": {
                "ec0": {
                    "command": binary_path,
                    "args": []
                }
            }
        }))
        .unwrap_or_default(),
        "claude-code" => format!("claude mcp add ec0 -- {}", binary_path),
        "cursor" | "windsurf" => serde_json::to_string_pretty(&json!({
            "mcpServers": {
                "ec0": {
                    "command": binary_path,
                    "args": [],
                    "env": {}
                }
            }
        }))
        .unwrap_or_default(),
        "codex" => format!(
            "[mcp_servers.ec0]\ncommand = \"{}\"\nargs = []\n",
            binary_path
        ),
        _ => serde_json::to_string_pretty(&json!({
            "name": "ec0",
            "transport": "stdio",
            "command": binary_path,
            "args": []
        }))
        .unwrap_or_default(),
    }
}
