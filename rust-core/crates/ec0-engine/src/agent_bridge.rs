//! Authenticated loopback JSON-line AI Agent Bridge (`127.0.0.1:0`) wire-compatible with `ec0-mcp`.
//!
//! Integrates all 10 ec0 production backend features:
//! 1. Clipboard History Pinning, Search & 60s Sensitive Auto-Expiry Vault (`ec0_get_clipboard`, `ec0_send_clipboard`, `ec0_clipboard_vault`)
//! 2. Drag-and-Drop Pocket Shelf Queue (`ec0_pocket_shelf`)
//! 3. Live Waybar / Noctalia / Hyprpanel Status Pill (`ec0_get_status_bar`)
//! 4. Local Document OCR & Scan Enrichment (`ec0_ocr_document`)
//! 5. Bidirectional Browser Tab Handoff with Reading Position (`ec0_handoff_url`, `ec0_get_active_tabs`)
//! 6. Smart Per-App Notification Routing & Inline Quick Actions (`ec0_list_notifications`, `ec0_dismiss_notification`, `ec0_reply_notification`, `ec0_notification_action`, `ec0_notification_rule`)
//! 7. Adaptive Phone Webcam Studio Controls (`ec0_camera_control`)
//! 8. Zero-Config USB Tethering / ADB Auto-Boost Fallback (`ec0_usb_transport`)
//! 9. Multi-Device Mesh & Quick Target Switcher (`ec0_list_devices`, `ec0_select_active_device`, `ec0_mesh_switch`, `ec0_set_focus_mode`)
//! 10. Auditable MCP Activity Feed & Per-Tool Confirmation Prompts (`ec0_mcp_audit` + automatic auditing/gating of every call)

use std::sync::Arc;
use std::time::{Duration, Instant};

use ec0_protocol::{
    ClipboardKind, NotificationActionKind, NotificationPriority, NotificationRoutingRule,
    TabHandoffPayload, WebcamControlPatch, WebcamLens, WebcamStudioPreset,
};
use serde_json::{json, Value};
use tokio::io::{AsyncWriteExt, BufReader};
use tokio::net::TcpListener;

use crate::mcp_audit::{notify_desktop_approval_prompt, McpAuditDecision};
use crate::mesh::{MeshDevice, MeshDeviceType};
use crate::ocr_runner::run_local_document_ocr;
use crate::status_bar::build_status_bar_payload;
use crate::usb_transport::{
    probe_usb_adb_devices, select_transport_link, StreamProfile, TransportLinkKind,
};
use crate::{constant_time_eq, now_ms, read_line_bounded, ContinuityHub};

/// Runs an authenticated loopback JSON-line Agent Bridge (`127.0.0.1:0`) wire-compatible
/// with `ec0-mcp`, enabling headless AI agent continuity at ~5 MB RAM even when the GUI is closed.
pub async fn run_loopback_agent_bridge(
    hub: Arc<ContinuityHub>,
    token: String,
    device_name: String,
    permission_tier: String,
) -> std::io::Result<std::net::SocketAddr> {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await?;
    let addr = listener.local_addr()?;
    tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                break;
            };
            let hub = Arc::clone(&hub);
            let token = token.clone();
            let device_name = device_name.clone();
            let permission_tier = permission_tier.clone();
            tokio::spawn(async move {
                let line_res = tokio::time::timeout(Duration::from_secs(10), async {
                    let mut reader = BufReader::new(&mut stream);
                    read_line_bounded(&mut reader, 512 * 1024).await
                })
                .await;
                let Ok(Ok(Some(line))) = line_res else {
                    return;
                };
                if line.trim().is_empty() {
                    return;
                }
                let resp = handle_agent_bridge_line(
                    line.trim(),
                    &hub,
                    &token,
                    &device_name,
                    &permission_tier,
                )
                .await;
                let serialized = format!("{}\n", serde_json::to_string(&resp).unwrap_or_default());
                let _ = stream.write_all(serialized.as_bytes()).await;
            });
        }
    });
    Ok(addr)
}

pub(crate) async fn handle_agent_bridge_line(
    raw_line: &str,
    hub: &ContinuityHub,
    expected_token: &str,
    device_name: &str,
    permission_tier: &str,
) -> Value {
    let started = Instant::now();
    let Ok(req) = serde_json::from_str::<Value>(raw_line) else {
        return json!({"ok": false, "error": "Malformed JSON request"});
    };
    let supplied_token = req.get("token").and_then(Value::as_str).unwrap_or("");
    if !constant_time_eq(supplied_token.as_bytes(), expected_token.as_bytes()) {
        return json!({"ok": false, "error": "Unauthorized bearer token"});
    }
    let action = req.get("action").and_then(Value::as_str).unwrap_or("");
    let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
    let ts = now_ms();

    // Feature 10: Enforce per-tool user confirmation prompts when enabled in policy.
    let approval_used = if action != "ec0_mcp_audit" {
        let mut audit = hub.mcp_audit.lock().await;
        if audit.policy.requires_confirmation(action) {
            if let Some(approval_id) = params.get("approval_id").and_then(Value::as_str) {
                match audit.consume_approved(approval_id, action, &params, ts) {
                    Ok(()) => Some(approval_id.to_string()),
                    Err(reason) => {
                        audit.record_event(
                            action,
                            permission_tier,
                            &params,
                            McpAuditDecision::DeniedValidation,
                            Some(approval_id.to_string()),
                            started.elapsed().as_millis() as u64,
                            Some(reason.clone()),
                            ts,
                        );
                        return json!({
                            "ok": false,
                            "error": format!("APPROVAL_REJECTED: {reason}")
                        });
                    }
                }
            } else {
                let pending = audit.create_confirmation_request(action, &params, ts);
                let notify = audit.policy.desktop_notifications;
                audit.record_event(
                    action,
                    permission_tier,
                    &params,
                    McpAuditDecision::AwaitingConfirmation,
                    Some(pending.approval_id.clone()),
                    started.elapsed().as_millis() as u64,
                    None,
                    ts,
                );
                if notify {
                    notify_desktop_approval_prompt(&pending);
                }
                return json!({
                    "ok": false,
                    "error": format!(
                        "CONFIRMATION_REQUIRED: User confirmation required before executing '{}'. Approve via ec0 Settings or `ec0d --approve {}` and retry with approval_id.",
                        action, pending.approval_id
                    ),
                    "approvalRequired": true,
                    "approvalId": pending.approval_id,
                    "expiresAtMs": pending.expires_at_ms
                });
            }
        } else {
            None
        }
    } else {
        None
    };

    let response = dispatch_action(action, &params, hub, device_name, permission_tier, ts).await;

    // Record auditable timeline entry for every tool invocation (except high-frequency audit polls).
    if action != "ec0_mcp_audit" {
        let ok = response.get("ok").and_then(Value::as_bool) == Some(true);
        let err = if ok {
            None
        } else {
            response
                .get("error")
                .and_then(Value::as_str)
                .map(ToString::to_string)
        };
        let mut audit = hub.mcp_audit.lock().await;
        audit.record_event(
            action,
            permission_tier,
            &params,
            if ok {
                McpAuditDecision::Allowed
            } else {
                McpAuditDecision::DeniedValidation
            },
            approval_used,
            started.elapsed().as_millis() as u64,
            err,
            now_ms(),
        );
    }

    response
}

async fn dispatch_action(
    action: &str,
    params: &Value,
    hub: &ContinuityHub,
    device_name: &str,
    permission_tier: &str,
    ts: u64,
) -> Value {
    match action {
        "ec0_get_status" | "ec0_status" => {
            let mut vault = hub.vault.lock().await;
            vault.purge_expired(ts);
            let clip_len = vault.len();
            let pinned_len = vault.pinned_count();
            drop(vault);

            let focus_mode = hub.focus_mode.lock().await.clone();
            let mesh = hub.mesh.lock().await;
            let connected = mesh.connected_count();
            let active_id = mesh.active_device_id().map(ToString::to_string);
            let usb_boost = mesh.usb_auto_boost_enabled();
            drop(mesh);

            let unread = hub.notifications.lock().await.unread_count();
            let pocket_active = hub.pocket_shelf.lock().await.active_count();
            let webcam = hub.webcam.lock().await.clone();
            let pending_approvals = hub.mcp_audit.lock().await.pending_count(ts);

            json!({
                "ok": true,
                "data": {
                    "engine": "ec0d-rust-headless",
                    "deviceName": device_name,
                    "permissionTier": permission_tier,
                    "clipboardCount": clip_len,
                    "clipboardPinnedCount": pinned_len,
                    "focusMode": focus_mode,
                    "dnd": focus_mode != "off",
                    "connectedDevices": connected,
                    "activeDeviceId": active_id,
                    "usbAutoBoost": usb_boost,
                    "unreadNotifications": unread,
                    "pocketActiveTransfers": pocket_active,
                    "webcam": webcam,
                    "pendingMcpApprovals": pending_approvals
                }
            })
        }

        // Feature 3: Live Waybar / Noctalia / Hyprpanel Status Pill
        "ec0_get_status_bar" => {
            let payload = hub.status_bar_payload(ts).await;
            json!({ "ok": true, "data": payload })
        }

        // Feature 9: Multi-Device Mesh & Quick Target Switcher
        "ec0_list_devices" => {
            let mesh = hub.mesh.lock().await;
            let active_id = mesh.active_device_id().map(ToString::to_string);
            let devices = mesh.list_devices();
            json!({
                "ok": true,
                "data": {
                    "activeDeviceId": active_id,
                    "usbAutoBoost": mesh.usb_auto_boost_enabled(),
                    "devices": devices,
                    "daemonMode": "ec0d-rust"
                }
            })
        }
        "ec0_select_active_device" => {
            let id = params
                .get("device_id")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            let mut mesh = hub.mesh.lock().await;
            match mesh.select_active(id) {
                Ok(dev) => json!({ "ok": true, "data": { "activeDevice": dev } }),
                Err(e) => json!({ "ok": false, "error": e }),
            }
        }
        "ec0_mesh_switch" => {
            let op = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("search");
            let mut mesh = hub.mesh.lock().await;
            match op {
                "search" => {
                    let query = params.get("query").and_then(Value::as_str).unwrap_or("");
                    let matches = mesh.quick_switch_search(query);
                    json!({
                        "ok": true,
                        "data": {
                            "query": query,
                            "activeDeviceId": mesh.active_device_id(),
                            "matches": matches
                        }
                    })
                }
                "select" => {
                    let target = params
                        .get("target")
                        .or_else(|| params.get("device_id"))
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    match mesh.select_active(target) {
                        Ok(dev) => json!({ "ok": true, "data": { "activeDevice": dev } }),
                        Err(e) => json!({ "ok": false, "error": e }),
                    }
                }
                "register" => {
                    let device_id = params
                        .get("device_id")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim();
                    let alias = params
                        .get("alias")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim();
                    if device_id.is_empty() || alias.is_empty() {
                        return json!({"ok": false, "error": "register requires non-empty device_id and alias"});
                    }
                    let dev_type = MeshDeviceType::parse(
                        params
                            .get("device_type")
                            .and_then(Value::as_str)
                            .unwrap_or("phone"),
                    );
                    let online = params.get("online").and_then(Value::as_bool).unwrap_or(true);
                    let battery = params
                        .get("battery_pct")
                        .and_then(Value::as_u64)
                        .unwrap_or(100)
                        .min(100) as u8;
                    let charging = params
                        .get("charging")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let signal_dbm = params
                        .get("signal_dbm")
                        .and_then(Value::as_i64)
                        .map(|v| v.clamp(-120, 0) as i16);
                    let usb_serial = params
                        .get("usb_serial")
                        .and_then(Value::as_str)
                        .map(ToString::to_string);
                    let dev = mesh.upsert_device(MeshDevice {
                        device_id: device_id.to_string(),
                        alias: alias.to_string(),
                        device_type: dev_type,
                        online,
                        battery_pct: battery,
                        charging,
                        signal_dbm,
                        transport: if online {
                            TransportLinkKind::LanWifiPq
                        } else {
                            TransportLinkKind::Offline
                        },
                        usb_serial,
                        usb_forward_port: None,
                        lan_wifi_online: online,
                        relay_online: false,
                        capabilities: vec!["clip".into(), "file".into(), "focus".into()],
                        focus_mode: "off".into(),
                        last_seen_ms: ts,
                    });
                    json!({ "ok": true, "data": { "device": dev } })
                }
                other => json!({"ok": false, "error": format!("Unsupported mesh action '{other}'")}),
            }
        }

        // Feature 1: Clipboard History Pinning, Search & 60s Auto-Expiry Vault
        "ec0_get_clipboard" => {
            let limit = params
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(20)
                .clamp(1, 50) as usize;
            let query = params.get("query").and_then(Value::as_str);
            let kind = params
                .get("kind")
                .and_then(Value::as_str)
                .and_then(ClipboardKind::parse);
            let pinned_only = params
                .get("pinned_only")
                .and_then(Value::as_bool)
                .unwrap_or(false);

            let mut vault = hub.vault.lock().await;
            let items = vault.search(query, kind, pinned_only, false, limit, ts);
            let latest = items.first().map(|e| e.text.clone()).unwrap_or_default();
            json!({
                "ok": true,
                "data": {
                    "latest": latest,
                    "pinnedCount": vault.pinned_count(),
                    "sensitiveTtlMs": vault.sensitive_ttl_ms(),
                    "items": items
                }
            })
        }
        "ec0_send_clipboard" => {
            let text = params.get("text").and_then(Value::as_str).unwrap_or("");
            if text.is_empty() || text.len() > 262_144 {
                return json!({"ok": false, "error": "Clipboard text must be 1..262144 bytes"});
            }
            let mime = params
                .get("mime")
                .and_then(Value::as_str)
                .unwrap_or("text/plain");
            let sensitive = params.get("sensitive").and_then(Value::as_bool);
            let ttl_ms = params.get("ttl_ms").and_then(Value::as_u64);
            let target = params
                .get("target")
                .and_then(Value::as_str)
                .unwrap_or("all");

            // Validate explicit specific target against mesh if devices are registered
            let target_ids: Vec<String> = {
                let mesh = hub.mesh.lock().await;
                if target != "all" && !target.trim().is_empty() && !mesh.list_devices().is_empty() {
                    match mesh.resolve_online_targets(target) {
                        Ok(devs) => devs.into_iter().map(|d| d.device_id).collect(),
                        Err(e) => return json!({"ok": false, "error": e}),
                    }
                } else {
                    mesh.list_devices()
                        .into_iter()
                        .filter(|d| d.online)
                        .map(|d| d.device_id)
                        .collect()
                }
            };

            let stored = hub
                .push_clipboard_vault(text.to_string(), mime, "mcp-agent", sensitive, ttl_ms)
                .await;
            let Some(item) = stored else {
                return json!({"ok": false, "error": "Failed to store clipboard item"});
            };
            json!({
                "ok": true,
                "data": {
                    "stored": true,
                    "id": item.id,
                    "kind": item.kind,
                    "bytes": text.len(),
                    "sensitive": item.sensitive,
                    "expiresAtMs": item.expires_at_ms,
                    "deliveredTargets": target_ids
                }
            })
        }
        "ec0_clipboard_vault" => {
            let op = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("search");
            let mut vault = hub.vault.lock().await;
            match op {
                "pin" | "unpin" => {
                    let Some(id) = params.get("id").and_then(Value::as_u64) else {
                        return json!({"ok": false, "error": "Missing numeric clipboard item 'id'"});
                    };
                    let pin = op == "pin";
                    match vault.set_pinned(id, pin, ts) {
                        Some(item) => json!({ "ok": true, "data": { "item": item.redacted_view() } }),
                        None => json!({ "ok": false, "error": format!("Clipboard item #{id} not found or expired") }),
                    }
                }
                "remove" => {
                    let Some(id) = params.get("id").and_then(Value::as_u64) else {
                        return json!({"ok": false, "error": "Missing numeric clipboard item 'id'"});
                    };
                    let removed = vault.remove(id);
                    json!({ "ok": removed, "data": { "removed": removed, "id": id } })
                }
                "clear_unpinned" => {
                    let cleared = vault.clear_unpinned();
                    json!({ "ok": true, "data": { "cleared": cleared, "remaining": vault.len() } })
                }
                "purge_expired" => {
                    let purged = vault.purge_expired(ts);
                    json!({ "ok": true, "data": { "purged": purged, "remaining": vault.len() } })
                }
                "search" => {
                    let query = params.get("query").and_then(Value::as_str);
                    let kind = params
                        .get("kind")
                        .and_then(Value::as_str)
                        .and_then(ClipboardKind::parse);
                    let pinned_only = params
                        .get("pinned_only")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let limit = params
                        .get("limit")
                        .and_then(Value::as_u64)
                        .unwrap_or(20)
                        .clamp(1, 50) as usize;
                    let items = vault.search(query, kind, pinned_only, false, limit, ts);
                    json!({ "ok": true, "data": { "items": items, "total": items.len() } })
                }
                other => json!({"ok": false, "error": format!("Unsupported clipboard vault action '{other}'")}),
            }
        }

        // Feature 2: Drag-and-Drop Pocket Shelf Queue
        "ec0_pocket_shelf" => {
            let op = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("list");
            let mut pocket = hub.pocket_shelf.lock().await;
            match op {
                "enqueue" => {
                    let file_path = params
                        .get("file_path")
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    let target = params
                        .get("target")
                        .and_then(Value::as_str)
                        .unwrap_or("active");
                    match pocket.enqueue_file(file_path, target, ts) {
                        Ok(item) => json!({ "ok": true, "data": { "item": item } }),
                        Err(e) => json!({ "ok": false, "error": e }),
                    }
                }
                "cancel" => {
                    let Some(id) = params.get("id").and_then(Value::as_u64) else {
                        return json!({"ok": false, "error": "Missing numeric pocket item 'id'"});
                    };
                    match pocket.cancel(id, ts) {
                        Some(item) => json!({ "ok": true, "data": { "item": item } }),
                        None => json!({ "ok": false, "error": format!("Pocket item #{id} not found") }),
                    }
                }
                "clear_finished" => {
                    let cleared = pocket.clear_finished();
                    json!({ "ok": true, "data": { "cleared": cleared } })
                }
                "list" => {
                    let limit = params
                        .get("limit")
                        .and_then(Value::as_u64)
                        .unwrap_or(20)
                        .clamp(1, 64) as usize;
                    json!({ "ok": true, "data": pocket.snapshot(limit) })
                }
                other => json!({"ok": false, "error": format!("Unsupported pocket shelf action '{other}'")}),
            }
        }

        // Feature 4: Local Document OCR & Scan Enrichment
        "ec0_ocr_document" => {
            let image_path = params
                .get("image_path")
                .and_then(Value::as_str)
                .unwrap_or("");
            let lang = params.get("lang").and_then(Value::as_str).unwrap_or("eng");
            let copy_to_clipboard = params
                .get("copy_to_clipboard")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            match run_local_document_ocr(image_path, lang, None, true).await {
                Ok(result) => {
                    if copy_to_clipboard && !result.extracted_text.is_empty() {
                        let _ = hub
                            .push_clipboard_vault(
                                result.extracted_text.clone(),
                                "text/plain",
                                "document-ocr",
                                None,
                                None,
                            )
                            .await;
                    }
                    json!({ "ok": true, "data": result })
                }
                Err(e) => json!({ "ok": false, "error": e }),
            }
        }

        // Feature 5: Bidirectional Browser Tab Handoff with Reading Position
        "ec0_handoff_url" => {
            let raw_url = params.get("url").and_then(Value::as_str).unwrap_or("");
            let title = params.get("title").and_then(Value::as_str).unwrap_or("");
            let scroll_pct = params
                .get("scroll_pct")
                .and_then(Value::as_f64)
                .unwrap_or(0.0) as f32;
            let scroll_y_px = params
                .get("scroll_y_px")
                .and_then(Value::as_u64)
                .unwrap_or(0)
                .min(u32::MAX as u64) as u32;
            let media_position_sec = params
                .get("media_position_sec")
                .and_then(Value::as_u64)
                .unwrap_or(0);
            let selected_text = params.get("selected_text").and_then(Value::as_str);
            let Some(payload) = TabHandoffPayload::new(
                raw_url,
                title,
                scroll_pct,
                scroll_y_px,
                media_position_sec,
                selected_text,
                device_name,
                ts,
            ) else {
                return json!({"ok": false, "error": "Unsafe or malformed handoff URL (http:// or https:// required)"});
            };
            let resume_url = payload.to_resume_url();
            hub.tab_handoffs.lock().await.push(payload.clone());
            json!({
                "ok": true,
                "data": {
                    "handoff": payload,
                    "resumeUrl": resume_url
                }
            })
        }
        "ec0_get_active_tabs" => {
            let limit = params
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(10)
                .clamp(1, 50) as usize;
            let history = hub.tab_handoffs.lock().await;
            let tabs: Vec<Value> = history
                .list(limit)
                .into_iter()
                .map(|t| {
                    let resume = t.to_resume_url();
                    json!({
                        "url": t.url,
                        "resumeUrl": resume,
                        "title": t.title,
                        "scrollPct": t.scroll_pct,
                        "scrollYPx": t.scroll_y_px,
                        "mediaPositionSec": t.media_position_sec,
                        "selectedText": t.selected_text,
                        "sourceDevice": t.source_device,
                        "timestampMs": t.timestamp_ms
                    })
                })
                .collect();
            json!({ "ok": true, "data": { "tabs": tabs } })
        }

        // Feature 6: Smart Per-App Notification Routing & Inline Quick Actions
        "ec0_list_notifications" => {
            let limit = params
                .get("limit")
                .and_then(Value::as_u64)
                .unwrap_or(20)
                .clamp(1, 50) as usize;
            let grouped = params
                .get("grouped")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let router = hub.notifications.lock().await;
            if grouped {
                json!({
                    "ok": true,
                    "data": {
                        "unreadCount": router.unread_count(),
                        "threads": router.list_threads(limit),
                        "rules": router.rules()
                    }
                })
            } else {
                json!({
                    "ok": true,
                    "data": {
                        "unreadCount": router.unread_count(),
                        "notifications": router.list_active(limit),
                        "rules": router.rules()
                    }
                })
            }
        }
        "ec0_dismiss_notification" => {
            let id = params
                .get("notification_id")
                .and_then(Value::as_str)
                .unwrap_or("");
            let dismissed = hub.notifications.lock().await.dismiss(id);
            if dismissed {
                json!({ "ok": true, "data": { "dismissed": true, "notificationId": id } })
            } else {
                json!({ "ok": false, "error": format!("Notification '{id}' not found") })
            }
        }
        "ec0_reply_notification" => {
            let id = params
                .get("notification_id")
                .and_then(Value::as_str)
                .unwrap_or("");
            let reply_text = params.get("reply_text").and_then(Value::as_str);
            let mut router = hub.notifications.lock().await;
            match router.trigger_action(id, NotificationActionKind::Reply, None, reply_text) {
                Ok(receipt) => json!({ "ok": true, "data": { "receipt": receipt } }),
                Err(e) => json!({ "ok": false, "error": e }),
            }
        }
        "ec0_notification_action" => {
            let id = params
                .get("notification_id")
                .and_then(Value::as_str)
                .unwrap_or("");
            let kind_str = params.get("action").and_then(Value::as_str).unwrap_or("");
            let Some(kind) = NotificationActionKind::parse(kind_str) else {
                return json!({"ok": false, "error": format!("Invalid notification action '{kind_str}'")});
            };
            let action_id = params.get("action_id").and_then(Value::as_str);
            let reply_text = params.get("reply_text").and_then(Value::as_str);
            let mut router = hub.notifications.lock().await;
            match router.trigger_action(id, kind, action_id, reply_text) {
                Ok(receipt) => json!({ "ok": true, "data": { "receipt": receipt } }),
                Err(e) => json!({ "ok": false, "error": e }),
            }
        }
        "ec0_notification_rule" => {
            let op = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("list");
            let mut router = hub.notifications.lock().await;
            match op {
                "set" => {
                    let pkg = params
                        .get("package_name")
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    let muted = params.get("muted").and_then(Value::as_bool).unwrap_or(false);
                    let allow_focus = params
                        .get("allow_during_focus")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let auto_otp = params
                        .get("auto_extract_otp")
                        .and_then(Value::as_bool)
                        .unwrap_or(true);
                    let priority = match params
                        .get("priority")
                        .and_then(Value::as_str)
                        .unwrap_or("default")
                    {
                        "low" => NotificationPriority::Low,
                        "high" => NotificationPriority::High,
                        "urgent" => NotificationPriority::Urgent,
                        _ => NotificationPriority::Default,
                    };
                    let rule = NotificationRoutingRule {
                        package_name: pkg.to_string(),
                        muted,
                        allow_during_focus: allow_focus,
                        auto_extract_otp: auto_otp,
                        priority,
                    };
                    match router.set_rule(rule.clone()) {
                        Ok(()) => json!({ "ok": true, "data": { "rule": rule } }),
                        Err(e) => json!({ "ok": false, "error": e }),
                    }
                }
                "remove" => {
                    let pkg = params
                        .get("package_name")
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    let removed = router.remove_rule(pkg);
                    json!({ "ok": true, "data": { "removed": removed, "packageName": pkg } })
                }
                "list" => json!({ "ok": true, "data": { "rules": router.rules() } }),
                other => json!({"ok": false, "error": format!("Unsupported notification rule action '{other}'")}),
            }
        }

        // Feature 7: Adaptive Phone Webcam Studio Controls
        "ec0_camera_control" => {
            let action_str = params.get("action").and_then(Value::as_str).unwrap_or("");
            let mut cam = hub.webcam.lock().await;
            let mut patch = WebcamControlPatch::default();
            match action_str {
                "start" => patch.active = Some(true),
                "stop" => patch.active = Some(false),
                "switch_lens" => patch.switch_lens = Some(true),
                "toggle_mic" => patch.mic_enabled = Some(!cam.mic_enabled),
                "flash_on" | "torch_on" => patch.torch = Some(true),
                "flash_off" | "torch_off" => patch.torch = Some(false),
                "zoom" | "studio_patch" | "set_preset" => {}
                "" => {}
                other => {
                    return json!({"ok": false, "error": format!("Unsupported camera action '{other}'")});
                }
            }
            if let Some(lens_s) = params.get("lens").and_then(Value::as_str) {
                let Some(lens) = WebcamLens::parse(lens_s) else {
                    return json!({"ok": false, "error": format!("Invalid lens '{lens_s}'")});
                };
                patch.lens = Some(lens);
            }
            if let Some(preset_s) = params.get("preset").and_then(Value::as_str) {
                let Some(preset) = WebcamStudioPreset::parse(preset_s) else {
                    return json!({"ok": false, "error": format!("Invalid webcam preset '{preset_s}'")});
                };
                patch.preset = Some(preset);
            }
            if let Some(z) = params.get("zoom_x100").and_then(Value::as_u64) {
                patch.zoom_x100 = Some(z.min(u16::MAX as u64) as u16);
            }
            if let Some(ev) = params.get("exposure_ev_x10").and_then(Value::as_i64) {
                patch.exposure_ev_x10 = Some(ev.clamp(i8::MIN as i64, i8::MAX as i64) as i8);
            }
            if let Some(af) = params.get("auto_framing").and_then(Value::as_bool) {
                patch.auto_framing = Some(af);
            }
            if let Some(blur) = params.get("portrait_blur_pct").and_then(Value::as_u64) {
                patch.portrait_blur_pct = Some(blur.min(255) as u8);
            }
            if let Some(fps) = params.get("target_fps").and_then(Value::as_u64) {
                patch.target_fps = Some(fps.min(255) as u8);
            }
            if let Some(pip) = params.get("pip_preview").and_then(Value::as_bool) {
                patch.pip_preview_enabled = Some(pip);
            }
            if let Some(deg) = params.get("orientation_deg").and_then(Value::as_u64) {
                patch.orientation_deg = Some(deg.min(u16::MAX as u64) as u16);
            }
            match cam.apply_patch(&patch) {
                Ok(()) => json!({ "ok": true, "data": { "studioState": *cam } }),
                Err(e) => json!({ "ok": false, "error": e }),
            }
        }

        // Feature 8: Zero-Config USB Tethering / ADB Auto-Boost Fallback
        "ec0_usb_transport" => {
            let op = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("status");
            match op {
                "probe" => {
                    let usb = probe_usb_adb_devices().await;
                    let upgraded = hub.mesh.lock().await.reconcile_usb_probes(&usb);
                    json!({
                        "ok": true,
                        "data": {
                            "usbDevices": usb,
                            "upgradedDeviceIds": upgraded
                        }
                    })
                }
                "set_auto_boost" => {
                    let enabled = params
                        .get("enabled")
                        .and_then(Value::as_bool)
                        .unwrap_or(true);
                    hub.mesh.lock().await.set_usb_auto_boost(enabled);
                    json!({ "ok": true, "data": { "usbAutoBoost": enabled } })
                }
                "select_stream" => {
                    let stream_s = params
                        .get("stream")
                        .and_then(Value::as_str)
                        .unwrap_or("sidecar");
                    let profile = match stream_s {
                        "control_plane" => StreamProfile::ControlPlane,
                        "clipboard" => StreamProfile::Clipboard,
                        "file_transfer" => StreamProfile::FileTransfer,
                        "phone_drive" => StreamProfile::PhoneDrive,
                        "webcam" => StreamProfile::Webcam,
                        "screen_mirror" => StreamProfile::ScreenMirror,
                        _ => StreamProfile::Sidecar,
                    };
                    let mesh = hub.mesh.lock().await;
                    let active = mesh.active_device();
                    let sel = select_transport_link(
                        profile,
                        active.and_then(|d| d.usb_serial.as_deref()),
                        mesh.usb_auto_boost_enabled(),
                        active.and_then(|d| d.usb_forward_port),
                        active.map(|d| d.lan_wifi_online).unwrap_or(false),
                        active.map(|d| d.relay_online).unwrap_or(false),
                    );
                    json!({ "ok": true, "data": sel })
                }
                "setup_tunnel" => {
                    let serial = params
                        .get("serial")
                        .and_then(Value::as_str)
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string);
                    let target_serial = match serial {
                        Some(s) => s,
                        None => {
                            let mesh = hub.mesh.lock().await;
                            match mesh.active_device().and_then(|d| d.usb_serial.clone()) {
                                Some(s) => s,
                                None => {
                                    return json!({
                                        "ok": false,
                                        "error": "Missing 'serial' and active device has no USB serial attached"
                                    });
                                }
                            }
                        }
                    };
                    let remote_port = params
                        .get("remote_port")
                        .and_then(Value::as_u64)
                        .and_then(|p| u16::try_from(p).ok())
                        .unwrap_or(53318);
                    let local_port = params
                        .get("local_port")
                        .and_then(Value::as_u64)
                        .and_then(|p| u16::try_from(p).ok())
                        .unwrap_or(53318);
                    match crate::usb_transport::setup_adb_reverse_tunnel(
                        &target_serial,
                        remote_port,
                        local_port,
                    )
                    .await
                    {
                        Ok(()) => {
                            let updated = hub
                                .mesh
                                .lock()
                                .await
                                .set_usb_forward_port(&target_serial, local_port);
                            json!({
                                "ok": true,
                                "data": {
                                    "serial": target_serial,
                                    "remotePort": remote_port,
                                    "localPort": local_port,
                                    "device": updated
                                }
                            })
                        }
                        Err(e) => json!({ "ok": false, "error": e }),
                    }
                }
                "status" => {
                    let mesh = hub.mesh.lock().await;
                    let active = mesh.active_device().cloned();
                    json!({
                        "ok": true,
                        "data": {
                            "usbAutoBoost": mesh.usb_auto_boost_enabled(),
                            "activeDevice": active
                        }
                    })
                }
                other => json!({"ok": false, "error": format!("Unsupported USB transport action '{other}'")}),
            }
        }

        // Focus Mode (broadcasts across entire DeviceMesh!)
        "ec0_set_focus_mode" => {
            let mode = params.get("mode").and_then(Value::as_str).unwrap_or("off");
            if !matches!(mode, "off" | "dnd" | "work" | "meeting" | "sleep") {
                return json!({"ok": false, "error": format!("Invalid focus mode '{mode}'")});
            }
            *hub.focus_mode.lock().await = mode.to_string();
            *hub.dnd_enabled.lock().await = mode != "off";
            let receipt = hub.mesh.lock().await.broadcast_focus(mode);
            json!({
                "ok": true,
                "data": {
                    "mode": mode,
                    "dnd": mode != "off",
                    "meshBroadcast": receipt
                }
            })
        }
        "ec0_get_focus_mode" => {
            let mode = hub.focus_mode.lock().await.clone();
            json!({
                "ok": true,
                "data": {
                    "mode": mode,
                    "dnd": mode != "off"
                }
            })
        }

        // Feature 10: Auditable MCP Activity Feed & Per-Tool Confirmation Prompts
        "ec0_mcp_audit" => {
            let op = params
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("list");
            if matches!(op, "approve" | "reject" | "set_policy")
                && !permission_tier.eq_ignore_ascii_case("full_control")
            {
                return json!({
                    "ok": false,
                    "error": format!(
                        "PERMISSION_DENIED: ec0_mcp_audit:{op} requires 'full_control' permission tier (currently '{permission_tier}')"
                    )
                });
            }
            let mut audit = hub.mcp_audit.lock().await;
            match op {
                "list" => {
                    let limit = params
                        .get("limit")
                        .and_then(Value::as_u64)
                        .unwrap_or(50)
                        .clamp(1, 200) as usize;
                    let pending = audit.pending_approvals(ts);
                    json!({
                        "ok": true,
                        "data": {
                            "policy": audit.policy,
                            "pendingApprovals": pending,
                            "entries": audit.recent_entries(limit)
                        }
                    })
                }
                "pending" => {
                    let pending = audit.pending_approvals(ts);
                    json!({ "ok": true, "data": { "pendingApprovals": pending } })
                }
                "approve" => {
                    let id = params
                        .get("approval_id")
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    match audit.approve(id, ts) {
                        Ok(req) => json!({ "ok": true, "data": { "approval": req } }),
                        Err(e) => json!({ "ok": false, "error": e }),
                    }
                }
                "reject" => {
                    let id = params
                        .get("approval_id")
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    match audit.reject(id, ts) {
                        Ok(req) => json!({ "ok": true, "data": { "approval": req } }),
                        Err(e) => json!({ "ok": false, "error": e }),
                    }
                }
                "set_policy" => {
                    if let Some(enabled) = params.get("enabled").and_then(Value::as_bool) {
                        audit.policy.enabled = enabled;
                    }
                    if let Some(ttl) = params.get("approval_ttl_ms").and_then(Value::as_u64) {
                        audit.policy.approval_ttl_ms = ttl.clamp(5_000, 600_000);
                    }
                    if let Some(notif) = params
                        .get("desktop_notifications")
                        .and_then(Value::as_bool)
                    {
                        audit.policy.desktop_notifications = notif;
                    }
                    if let Some(tools) = params.get("tools").and_then(Value::as_array) {
                        audit.policy.tools_requiring_confirmation = tools
                            .iter()
                            .filter_map(Value::as_str)
                            .map(ToString::to_string)
                            .collect();
                    }
                    json!({ "ok": true, "data": { "policy": audit.policy } })
                }
                other => json!({"ok": false, "error": format!("Unsupported audit action '{other}'")}),
            }
        }

        "ec0_get_diagnostics" => {
            let status_bar = build_status_bar_payload(
                &*hub.mesh.lock().await,
                &hub.focus_mode.lock().await.clone(),
                hub.notifications.lock().await.unread_count(),
                hub.pocket_shelf.lock().await.active_count(),
                hub.mcp_audit.lock().await.pending_count(ts),
                hub.webcam.lock().await.active,
            );
            json!({
                "ok": true,
                "data": {
                    "daemon": "ec0d-rust",
                    "webdav": "authenticated-loopback",
                    "agentBridge": "authenticated-loopback",
                    "permissionTier": permission_tier,
                    "statusBar": status_bar
                }
            })
        }

        other => json!({
            "ok": false,
            "error": format!("Action '{other}' requires an active paired Android session in ec0 desktop.")
        }),
    }
}
