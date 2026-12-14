//! Feature 3: Live Phone Battery, Signal & Notification Pill for Waybar / Noctalia / Hyprpanel.
//!
//! Exports a Waybar-native custom-module JSON payload (`text`, `alt`, `tooltip`, `class`,
//! `percentage`) alongside structured `metrics` for Hyprpanel / Noctalia / custom status bars.

use serde::{Deserialize, Serialize};

use crate::mesh::DeviceMesh;
use crate::usb_transport::TransportLinkKind;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StatusBarMetrics {
    pub active_device: Option<String>,
    pub active_device_id: Option<String>,
    pub connected_count: usize,
    pub battery_pct: Option<u8>,
    pub charging: bool,
    pub signal_dbm: Option<i16>,
    pub transport: String,
    pub focus_mode: String,
    pub dnd: bool,
    pub unread_notifications: usize,
    pub pocket_active_transfers: usize,
    pub pending_mcp_approvals: usize,
    pub webcam_active: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StatusBarPayload {
    pub text: String,
    pub alt: String,
    pub tooltip: String,
    pub class: Vec<String>,
    pub percentage: u8,
    pub metrics: StatusBarMetrics,
}

/// Builds a Waybar / Noctalia / Hyprpanel JSON status pill from live hub state.
pub fn build_status_bar_payload(
    mesh: &DeviceMesh,
    focus_mode: &str,
    unread_notifications: usize,
    pocket_active_transfers: usize,
    pending_mcp_approvals: usize,
    webcam_active: bool,
) -> StatusBarPayload {
    let dnd = focus_mode != "off";
    let connected_count = mesh.connected_count();
    let active = mesh.active_device().filter(|d| d.online);

    let mut classes = Vec::new();
    let (text, alt, tooltip, percentage, metrics) = if let Some(dev) = active {
        classes.push("connected".to_string());
        if dev.charging {
            classes.push("charging".to_string());
        }
        if dev.battery_pct <= 20 && !dev.charging {
            classes.push("low-battery".to_string());
        }
        if dnd {
            classes.push("dnd".to_string());
        }
        if dev.transport == TransportLinkKind::UsbAdbBoost {
            classes.push("usb-boost".to_string());
        }
        if pending_mcp_approvals > 0 {
            classes.push("approval-pending".to_string());
        }

        let bolt = if dev.charging { "⚡" } else { "" };
        let mut parts = vec![format!("󰄜 {}%{}", dev.battery_pct, bolt)];
        if unread_notifications > 0 {
            parts.push(format!("󰂚 {unread_notifications}"));
        }
        if dnd {
            parts.push(format!("󰂛 {focus_mode}"));
        }
        if pocket_active_transfers > 0 {
            parts.push(format!("󰇚 {pocket_active_transfers}"));
        }
        if pending_mcp_approvals > 0 {
            parts.push(format!("󰌾 {pending_mcp_approvals}"));
        }

        let signal_line = dev
            .signal_dbm
            .map(|dbm| format!("Signal: {dbm} dBm"))
            .unwrap_or_else(|| "Signal: N/A".to_string());
        let tooltip = format!(
            "ec0 · {} ({})\nBattery: {}%{}\n{}\nFocus: {}\nUnread notifications: {}\nActive transfers: {}\nPending MCP approvals: {}",
            dev.alias,
            dev.transport.display_label(),
            dev.battery_pct,
            if dev.charging { " (Charging)" } else { "" },
            signal_line,
            focus_mode,
            unread_notifications,
            pocket_active_transfers,
            pending_mcp_approvals
        );

        let alt = if pending_mcp_approvals > 0 {
            "approval-pending"
        } else if dnd {
            "dnd"
        } else if dev.battery_pct <= 20 && !dev.charging {
            "low-battery"
        } else if dev.charging {
            "charging"
        } else {
            "connected"
        }
        .to_string();

        let metrics = StatusBarMetrics {
            active_device: Some(dev.alias.clone()),
            active_device_id: Some(dev.device_id.clone()),
            connected_count,
            battery_pct: Some(dev.battery_pct),
            charging: dev.charging,
            signal_dbm: dev.signal_dbm,
            transport: dev.transport.as_str().to_string(),
            focus_mode: focus_mode.to_string(),
            dnd,
            unread_notifications,
            pocket_active_transfers,
            pending_mcp_approvals,
            webcam_active,
        };
        (parts.join(" · "), alt, tooltip, dev.battery_pct, metrics)
    } else {
        classes.push("offline".to_string());
        if dnd {
            classes.push("dnd".to_string());
        }
        let text = if dnd {
            format!("󰄜 offline · 󰂛 {focus_mode}")
        } else {
            "󰄜 offline".to_string()
        };
        let tooltip = format!(
            "ec0 · No phone connected\nFocus: {focus_mode}\nPending MCP approvals: {pending_mcp_approvals}"
        );
        let metrics = StatusBarMetrics {
            active_device: None,
            active_device_id: None,
            connected_count: 0,
            battery_pct: None,
            charging: false,
            signal_dbm: None,
            transport: TransportLinkKind::Offline.as_str().to_string(),
            focus_mode: focus_mode.to_string(),
            dnd,
            unread_notifications,
            pocket_active_transfers,
            pending_mcp_approvals,
            webcam_active,
        };
        (text, "offline".to_string(), tooltip, 0, metrics)
    };

    StatusBarPayload {
        text,
        alt,
        tooltip,
        class: classes,
        percentage,
        metrics,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mesh::{MeshDevice, MeshDeviceType};

    #[test]
    fn renders_waybar_compatible_payload_for_online_and_offline_states() {
        let mut mesh = DeviceMesh::new();
        let offline = build_status_bar_payload(&mesh, "off", 0, 0, 0, false);
        assert_eq!(offline.alt, "offline");
        assert_eq!(offline.percentage, 0);
        assert!(offline.class.contains(&"offline".to_string()));

        mesh.upsert_device(MeshDevice {
            device_id: "p9".into(),
            alias: "Pixel 9".into(),
            device_type: MeshDeviceType::Phone,
            online: true,
            battery_pct: 87,
            charging: true,
            signal_dbm: Some(-54),
            transport: TransportLinkKind::LanWifiPq,
            usb_serial: None,
            usb_forward_port: None,
            lan_wifi_online: true,
            relay_online: false,
            capabilities: vec![],
            focus_mode: "work".into(),
            last_seen_ms: 1000,
        });

        let online = build_status_bar_payload(&mesh, "work", 3, 1, 2, true);
        assert_eq!(online.percentage, 87);
        assert_eq!(online.alt, "approval-pending");
        assert!(online.text.contains("87%⚡"));
        assert!(online.text.contains("3"));
        assert!(online.tooltip.contains("Pixel 9"));
        assert!(online.class.contains(&"connected".to_string()));
        assert!(online.class.contains(&"charging".to_string()));
        assert!(online.class.contains(&"approval-pending".to_string()));
    }
}
