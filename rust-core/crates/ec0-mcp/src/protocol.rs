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
    #[allow(dead_code)]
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
        // Read-only inspection tools (10)
        "ec0_get_status"
        | "ec0_get_pairing_qr"
        | "ec0_list_devices"
        | "ec0_get_clipboard"
        | "ec0_list_notifications"
        | "ec0_get_active_tabs"
        | "ec0_list_remote_files"
        | "ec0_list_sms_threads"
        | "ec0_get_status_bar"
        | "ec0_mcp_audit" => Some(ReadOnly),

        // Standard everyday continuity actions (23)
        "ec0_select_active_device"
        | "ec0_connect_device"
        | "ec0_send_clipboard"
        | "ec0_clipboard_vault"
        | "ec0_pocket_shelf"
        | "ec0_ocr_document"
        | "ec0_handoff_url"
        | "ec0_send_file"
        | "ec0_read_remote_file"
        | "ec0_dismiss_notification"
        | "ec0_notification_rule"
        | "ec0_set_focus_mode"
        | "ec0_media_control"
        | "ec0_ring_device"
        | "ec0_camera_control"
        | "ec0_screen_mirror_control"
        | "ec0_sidecar_control"
        | "ec0_universal_control"
        | "ec0_capture_from_phone"
        | "ec0_audio_control"
        | "ec0_usb_transport"
        | "ec0_mesh_switch"
        | "ec0_rotate_session_keys" => Some(Standard),

        // High-impact automation actions requiring explicit opt-in (6)
        "ec0_remote_input"
        | "ec0_reply_notification"
        | "ec0_notification_action"
        | "ec0_send_sms"
        | "ec0_launch_phone_app"
        | "ec0_revoke_device" => Some(FullControl),

        _ => None,
    }
}

/// Exact subset of MCP tools implemented natively by the standalone headless `ec0d` daemon.
/// When `ec0-mcp` connects to `ec0d` (`daemon: "ec0d-rust"`), `tools/list` filters to these
/// 21 tools so agents never see desktop-only phone session tools advertised as broken.
pub fn is_supported_by_headless_ec0d(tool_name: &str) -> bool {
    matches!(
        tool_name,
        "ec0_get_status"
            | "ec0_get_status_bar"
            | "ec0_list_devices"
            | "ec0_select_active_device"
            | "ec0_mesh_switch"
            | "ec0_get_clipboard"
            | "ec0_send_clipboard"
            | "ec0_clipboard_vault"
            | "ec0_pocket_shelf"
            | "ec0_ocr_document"
            | "ec0_handoff_url"
            | "ec0_get_active_tabs"
            | "ec0_list_notifications"
            | "ec0_dismiss_notification"
            | "ec0_reply_notification"
            | "ec0_notification_action"
            | "ec0_notification_rule"
            | "ec0_camera_control"
            | "ec0_usb_transport"
            | "ec0_set_focus_mode"
            | "ec0_mcp_audit"
    )
}

/// Allowed JSON argument keys for each ec0 MCP tool (enforces `additionalProperties: false`).
pub fn allowed_params_for_tool(tool_name: &str) -> Option<&'static [&'static str]> {
    match tool_name {
        "ec0_get_status"
        | "ec0_list_devices"
        | "ec0_rotate_session_keys"
        | "ec0_get_status_bar" => Some(&[]),
        "ec0_get_active_tabs" => Some(&["limit"]),
        "ec0_get_pairing_qr" | "ec0_list_sms_threads" => Some(&["refresh"]),
        "ec0_select_active_device" | "ec0_connect_device" => Some(&["device_id"]),
        "ec0_revoke_device" => Some(&["device_id", "approval_id"]),
        "ec0_get_clipboard" => Some(&["limit", "query", "kind", "pinned_only", "approval_id"]),
        "ec0_list_notifications" => Some(&["limit", "grouped"]),
        "ec0_send_clipboard" => Some(&["text", "mime", "sensitive", "ttl_ms", "target", "approval_id"]),
        "ec0_clipboard_vault" => Some(&["action", "id", "query", "kind", "pinned_only", "limit"]),
        "ec0_pocket_shelf" => Some(&["action", "file_path", "target", "id", "limit"]),
        "ec0_ocr_document" => Some(&["image_path", "lang", "copy_to_clipboard"]),
        "ec0_handoff_url" => Some(&[
            "url",
            "title",
            "scroll_pct",
            "scroll_y_px",
            "media_position_sec",
            "selected_text",
            "target",
        ]),
        "ec0_send_file" => Some(&["file_path", "device_id", "approval_id"]),
        "ec0_list_remote_files" | "ec0_read_remote_file" => Some(&["remote_path"]),
        "ec0_dismiss_notification" => Some(&["notification_id"]),
        "ec0_reply_notification" => Some(&["notification_id", "reply_text", "approval_id"]),
        "ec0_notification_action" => {
            Some(&["notification_id", "action", "action_id", "reply_text", "approval_id"])
        }
        "ec0_notification_rule" => Some(&[
            "action",
            "package_name",
            "muted",
            "allow_during_focus",
            "auto_extract_otp",
            "priority",
        ]),
        "ec0_send_sms" => Some(&["address", "body", "approval_id"]),
        "ec0_set_focus_mode" | "ec0_capture_from_phone" => Some(&["mode"]),
        "ec0_media_control" => Some(&["action", "volume_pct"]),
        "ec0_ring_device" => Some(&["ring"]),
        "ec0_camera_control" => Some(&[
            "action",
            "lens",
            "preset",
            "zoom_x100",
            "exposure_ev_x10",
            "auto_framing",
            "portrait_blur_pct",
            "target_fps",
            "pip_preview",
            "orientation_deg",
        ]),
        "ec0_screen_mirror_control" => Some(&["action", "device_id"]),
        "ec0_sidecar_control" | "ec0_audio_control" => Some(&["action"]),
        "ec0_universal_control" => Some(&["edge", "return_cursor"]),
        "ec0_usb_transport" => Some(&[
            "action",
            "enabled",
            "stream",
            "serial",
            "remote_port",
            "local_port",
        ]),
        "ec0_mesh_switch" => Some(&[
            "action",
            "query",
            "target",
            "device_id",
            "alias",
            "device_type",
            "online",
            "battery_pct",
            "charging",
            "signal_dbm",
            "usb_serial",
        ]),
        "ec0_mcp_audit" => Some(&[
            "action",
            "limit",
            "approval_id",
            "enabled",
            "approval_ttl_ms",
            "desktop_notifications",
            "tools",
        ]),
        "ec0_remote_input" => Some(&[
            "action",
            "x_permille",
            "y_permille",
            "end_x_permille",
            "end_y_permille",
            "duration_ms",
            "text",
            "approval_id",
        ]),
        "ec0_launch_phone_app" => Some(&["package_name", "approval_id"]),
        _ => None,
    }
}

/// Complete catalog of ec0 MCP tools with concise descriptions and strict JSON Schemas.
pub fn tool_definitions() -> Value {
    let mut tools = json!([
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
            "description": "Search and read recent non-sensitive cross-device clipboard vault items with optional type/pinned filters and automatic 60s sensitive-item expiry.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50, "default": 10 },
                    "query": { "type": "string", "description": "Optional case-insensitive search filter." },
                    "kind": { "type": "string", "enum": ["text", "url", "otp", "code", "image", "secret"] },
                    "pinned_only": { "type": "boolean", "default": false },
                    "approval_id": { "type": "string", "description": "Optional user approval token if confirmation policy gates clipboard reads." }
                },
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_send_clipboard",
            "description": "Copy text to the clipboard vault (auto-classifying secrets/OTPs with 60s auto-expiry) and push to a specific paired device or all connected devices.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "text": { "type": "string", "minLength": 1, "maxLength": 262144, "description": "UTF-8 text to sync to paired device clipboard(s)." },
                    "mime": { "type": "string", "default": "text/plain" },
                    "sensitive": { "type": "boolean", "description": "Explicitly mark item sensitive for 60s auto-expiry and zeroization." },
                    "ttl_ms": { "type": "integer", "minimum": 1000, "maximum": 86400000 },
                    "target": { "type": "string", "default": "all", "description": "'all' (default), 'active', or comma-separated paired device IDs/aliases." },
                    "approval_id": { "type": "string" }
                },
                "required": ["text"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_clipboard_vault",
            "description": "Pin, unpin, search, remove, or purge expired items in the ec0 Clipboard History Vault.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["pin", "unpin", "remove", "clear_unpinned", "purge_expired", "search"] },
                    "id": { "type": "integer", "minimum": 1 },
                    "query": { "type": "string" },
                    "kind": { "type": "string", "enum": ["text", "url", "otp", "code", "image", "secret"] },
                    "pinned_only": { "type": "boolean", "default": false },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50, "default": 20 }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_handoff_url",
            "description": "Hand off an http:// or https:// URL or active browser tab with reading scroll position, selected text fragment, or media timestamp so it resumes seamlessly on paired devices.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "url": { "type": "string", "description": "Safe http:// or https:// URL to hand off." },
                    "title": { "type": "string", "default": "", "description": "Optional page or video title." },
                    "scroll_pct": { "type": "number", "minimum": 0, "maximum": 100, "default": 0 },
                    "scroll_y_px": { "type": "integer", "minimum": 0, "default": 0 },
                    "media_position_sec": { "type": "integer", "minimum": 0, "default": 0 },
                    "selected_text": { "type": "string", "maxLength": 1024, "description": "Optional highlighted text snippet for W3C Text Fragment resume." },
                    "target": { "type": "string", "default": "all", "description": "'all' or a specific paired device_id." }
                },
                "required": ["url"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_get_active_tabs",
            "description": "Get recent browser tabs handed off between devices along with synthesized reading/timestamp resume URLs.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50, "default": 10 }
                },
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
                    "device_id": { "type": "string", "description": "Optional target paired device_id. Omit to send to the currently active paired device, or pass 'all' to fan out to all connected devices." },
                    "approval_id": { "type": "string", "description": "Optional user approval token if confirmation policy gates file sends." }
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
            "description": "List recent notifications relayed from paired Android devices (flat or grouped by conversation thread, with quick actions and extracted 2FA OTP codes).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50, "default": 20 },
                    "grouped": { "type": "boolean", "default": false, "description": "Group notifications into per-app conversation thread summaries." }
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
                    "reply_text": { "type": "string", "minLength": 1, "maxLength": 2000 },
                    "approval_id": { "type": "string" }
                },
                "required": ["notification_id", "reply_text"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_notification_action",
            "description": "[Requires Full Control tier] Trigger an inline quick action (mark_read, archive, delete, reply, open, custom) on a relayed phone notification.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "notification_id": { "type": "string" },
                    "action": { "type": "string", "enum": ["mark_read", "archive", "delete", "reply", "open", "custom"] },
                    "action_id": { "type": "string" },
                    "reply_text": { "type": "string", "maxLength": 2000 },
                    "approval_id": { "type": "string" }
                },
                "required": ["notification_id", "action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_notification_rule",
            "description": "Configure smart per-app notification routing rules (mute noisy apps, allow urgent apps during Focus Mode, toggle OTP extraction).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["set", "remove", "list"] },
                    "package_name": { "type": "string", "minLength": 3, "maxLength": 160 },
                    "muted": { "type": "boolean", "default": false },
                    "allow_during_focus": { "type": "boolean", "default": false },
                    "auto_extract_otp": { "type": "boolean", "default": true },
                    "priority": { "type": "string", "enum": ["low", "default", "high", "urgent"], "default": "default" }
                },
                "required": ["action"],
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
                    "body": { "type": "string", "minLength": 1, "maxLength": 1600, "description": "SMS message text." },
                    "approval_id": { "type": "string" }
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
                    "mode": { "type": "string", "enum": ["off", "dnd", "work", "meeting", "sleep"] }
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
            "description": "Control Adaptive Phone Webcam Studio (lens switching, exposure EV, zoom, torch, auto-framing, portrait blur, PiP preview, FPS, orientation).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["start", "stop", "switch_lens", "toggle_mic", "flash_on", "flash_off", "zoom", "studio_patch", "set_preset"] },
                    "lens": { "type": "string", "enum": ["back", "front", "ultra_wide"] },
                    "preset": { "type": "string", "enum": ["balanced", "low_light", "presentation", "portrait"] },
                    "zoom_x100": { "type": "integer", "minimum": 100, "maximum": 500 },
                    "exposure_ev_x10": { "type": "integer", "minimum": -20, "maximum": 20 },
                    "auto_framing": { "type": "boolean" },
                    "portrait_blur_pct": { "type": "integer", "minimum": 0, "maximum": 100 },
                    "target_fps": { "type": "integer", "enum": [15, 24, 30, 60] },
                    "pip_preview": { "type": "boolean" },
                    "orientation_deg": { "type": "integer", "enum": [0, 90, 180, 270] }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        }
    ])
    .as_array()
    .cloned()
    .unwrap_or_default();
    let pro_tools = json!([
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
                    "text": { "type": "string", "maxLength": 2048 },
                    "approval_id": { "type": "string" }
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
                    "package_name": { "type": "string", "minLength": 3, "maxLength": 160 },
                    "approval_id": { "type": "string" }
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
                    "device_id": { "type": "string" },
                    "approval_id": { "type": "string" }
                },
                "required": ["device_id"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_pocket_shelf",
            "description": "Manage the Wayland/Hyprland Drag-and-Drop Pocket Shelf AirDrop queue (enqueue local files, inspect live transfer progress, cancel, or clear finished items).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["enqueue", "list", "cancel", "clear_finished"] },
                    "file_path": { "type": "string", "description": "Absolute local file path for 'enqueue'." },
                    "target": { "type": "string", "default": "active" },
                    "id": { "type": "integer", "minimum": 1 },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 64, "default": 20 }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_get_status_bar",
            "description": "Fetch live Waybar / Noctalia / Hyprpanel JSON status pill containing active phone battery, charging state, signal dBm, transport, unread notifications, and pending approvals.",
            "inputSchema": {
                "type": "object",
                "properties": {},
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_ocr_document",
            "description": "Run local privacy-preserving OCR on a scanned document image, extracting clean text, URLs, and 2FA OTP codes with optional clipboard copy.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "image_path": { "type": "string", "description": "Absolute local path to scanned image file." },
                    "lang": { "type": "string", "default": "eng", "description": "Tesseract language code (e.g. 'eng', 'eng+deu')." },
                    "copy_to_clipboard": { "type": "boolean", "default": false }
                },
                "required": ["image_path"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_usb_transport",
            "description": "Inspect or trigger Zero-Config USB Tethering / ADB Auto-Boost fallback for high-bandwidth streams (Sidecar, Phone Drive, Webcam, Mirror).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["status", "probe", "set_auto_boost", "select_stream", "setup_tunnel"] },
                    "enabled": { "type": "boolean" },
                    "stream": { "type": "string", "enum": ["control_plane", "clipboard", "file_transfer", "phone_drive", "webcam", "screen_mirror", "sidecar"] },
                    "serial": { "type": "string", "maxLength": 128, "description": "Optional USB ADB serial for 'setup_tunnel'." },
                    "remote_port": { "type": "integer", "minimum": 1, "maximum": 65535, "default": 53318 },
                    "local_port": { "type": "integer", "minimum": 1, "maximum": 65535, "default": 53318 }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_mesh_switch",
            "description": "Multi-device mesh Ctrl+K fuzzy target search, quick target switch, and peer registration across phones, tablets, and laptops.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["search", "select", "register"] },
                    "query": { "type": "string" },
                    "target": { "type": "string" },
                    "device_id": { "type": "string" },
                    "alias": { "type": "string" },
                    "device_type": { "type": "string", "enum": ["phone", "tablet", "laptop", "desktop"] },
                    "online": { "type": "boolean" },
                    "battery_pct": { "type": "integer", "minimum": 0, "maximum": 100 },
                    "charging": { "type": "boolean" },
                    "signal_dbm": { "type": "integer", "minimum": -120, "maximum": 0 },
                    "usb_serial": { "type": "string" }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        },
        {
            "name": "ec0_mcp_audit",
            "description": "Inspect the auditable AI agent activity feed and pending user confirmation requests (mutating approve/reject/set_policy actions require Full Control tier).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "pending", "approve", "reject", "set_policy"] },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 200, "default": 50 },
                    "approval_id": { "type": "string" },
                    "enabled": { "type": "boolean" },
                    "approval_ttl_ms": { "type": "integer", "minimum": 5000, "maximum": 600000 },
                    "desktop_notifications": { "type": "boolean" },
                    "tools": { "type": "array", "items": { "type": "string" } }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        }
    ]);
    if let Some(extra) = pro_tools.as_array() {
        tools.extend(extra.iter().cloned());
    }
    Value::Array(tools)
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
            "uri": "ec0://status-bar",
            "name": "Waybar / Noctalia / Hyprpanel Status Pill",
            "description": "Live phone battery, charging, signal strength, transport, unread count, and active transfers.",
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
            "name": "Universal Clipboard Vault",
            "description": "Recent non-sensitive cross-device clipboard items with pinned entries and smart types.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://notifications",
            "name": "Relayed Phone Notifications",
            "description": "Recent Android notifications, thread summaries, and extracted 2FA OTP codes.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://pocket-shelf",
            "name": "Pocket Shelf Drop Queue",
            "description": "Active and queued drag-and-drop AirDrop file transfers.",
            "mimeType": "application/json"
        },
        {
            "uri": "ec0://audit",
            "name": "MCP Activity Feed & Pending Approvals",
            "description": "Redacted timeline of AI agent actions and pending user confirmation prompts.",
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
                { "name": "mode", "description": "dnd, work, meeting, sleep, or off", "required": true }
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
   If a tool returns `PERMISSION_DENIED`, tell the user to open **ec0 -> Settings -> Power User Mode -> AI Agents & MCP (Rust ec0-mcp)** and switch Permission Tier to **Full Control**.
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
