//! Feature 9: Multi-Device Mesh & Quick Target Switcher (`Ctrl+K`).
//!
//! Manages the fleet of paired phones, tablets, and secondary Linux laptops with:
//! - Live status, battery, charging, signal dBm, USB auto-boost state, and per-device focus mode
//! - Active target selection by exact ID or case-insensitive alias
//! - Selective fan-out targeting (`"all"`, `"active"`, comma-separated targets, or single ID/alias)
//! - Sub-millisecond fuzzy search for `Ctrl+K` quick target switching

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

use crate::usb_transport::{select_transport_link, AdbUsbDevice, StreamProfile, TransportLinkKind};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MeshDeviceType {
    Phone,
    Tablet,
    Laptop,
    Desktop,
}

impl MeshDeviceType {
    pub fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "tablet" | "pad" => Self::Tablet,
            "laptop" | "notebook" => Self::Laptop,
            "desktop" | "pc" | "linux" => Self::Desktop,
            _ => Self::Phone,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MeshDevice {
    pub device_id: String,
    pub alias: String,
    pub device_type: MeshDeviceType,
    pub online: bool,
    pub battery_pct: u8,
    pub charging: bool,
    pub signal_dbm: Option<i16>,
    pub transport: TransportLinkKind,
    pub usb_serial: Option<String>,
    pub usb_forward_port: Option<u16>,
    pub lan_wifi_online: bool,
    pub relay_online: bool,
    pub capabilities: Vec<String>,
    pub focus_mode: String,
    pub last_seen_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FocusBroadcastReceipt {
    pub mode: String,
    pub synced_device_ids: Vec<String>,
    pub skipped_offline_ids: Vec<String>,
}

#[derive(Debug, Clone, Default)]
pub struct DeviceMesh {
    devices: BTreeMap<String, MeshDevice>,
    active_device_id: Option<String>,
    usb_auto_boost: bool,
}

impl DeviceMesh {
    pub fn new() -> Self {
        Self {
            devices: BTreeMap::new(),
            active_device_id: None,
            usb_auto_boost: true,
        }
    }

    pub fn set_usb_auto_boost(&mut self, enabled: bool) {
        self.usb_auto_boost = enabled;
        self.recompute_transports();
    }

    pub fn usb_auto_boost_enabled(&self) -> bool {
        self.usb_auto_boost
    }

    /// Registers or updates a paired device in the mesh and auto-selects it if none is active.
    pub fn upsert_device(&mut self, mut dev: MeshDevice) -> MeshDevice {
        dev.battery_pct = dev.battery_pct.min(100);
        let id = dev.device_id.clone();
        self.devices.insert(id.clone(), dev.clone());
        if self.active_device_id.is_none()
            || (dev.online
                && self
                    .active_device()
                    .map(|a| !a.online)
                    .unwrap_or(true))
        {
            self.active_device_id = Some(id);
        }
        self.recompute_transports();
        self.devices
            .get(&dev.device_id)
            .cloned()
            .unwrap_or(dev)
    }

    pub fn remove_device(&mut self, device_id: &str) -> bool {
        let removed = self.devices.remove(device_id).is_some();
        if removed && self.active_device_id.as_deref() == Some(device_id) {
            self.active_device_id = self
                .devices
                .values()
                .find(|d| d.online)
                .or_else(|| self.devices.values().next())
                .map(|d| d.device_id.clone());
        }
        removed
    }

    pub fn active_device(&self) -> Option<&MeshDevice> {
        let id = self.active_device_id.as_deref()?;
        self.devices.get(id)
    }

    pub fn active_device_id(&self) -> Option<&str> {
        self.active_device_id.as_deref()
    }

    pub fn list_devices(&self) -> Vec<MeshDevice> {
        let active = self.active_device_id.as_deref();
        let mut list: Vec<MeshDevice> = self.devices.values().cloned().collect();
        list.sort_by(|a, b| {
            let a_active = active == Some(a.device_id.as_str());
            let b_active = active == Some(b.device_id.as_str());
            b_active
                .cmp(&a_active)
                .then_with(|| b.online.cmp(&a.online))
                .then_with(|| a.alias.to_ascii_lowercase().cmp(&b.alias.to_ascii_lowercase()))
        });
        list
    }

    pub fn connected_count(&self) -> usize {
        self.devices.values().filter(|d| d.online).count()
    }

    /// Selects the active target by exact `device_id` or case-insensitive `alias`.
    pub fn select_active(&mut self, id_or_alias: &str) -> Result<MeshDevice, String> {
        let needle = id_or_alias.trim();
        if needle.is_empty() {
            return Err("device_id cannot be empty".to_string());
        }
        let matched_id = if self.devices.contains_key(needle) {
            Some(needle.to_string())
        } else {
            let lower = needle.to_ascii_lowercase();
            self.devices
                .values()
                .find(|d| d.alias.to_ascii_lowercase() == lower)
                .map(|d| d.device_id.clone())
        };
        let Some(id) = matched_id else {
            return Err(format!("No paired device matching '{needle}'"));
        };
        self.active_device_id = Some(id.clone());
        Ok(self.devices[&id].clone())
    }

    /// Resolves a target selector (`"all"`, `"active"`, comma-separated list, or single ID/alias)
    /// into concrete online `MeshDevice`s for selective mesh operations.
    pub fn resolve_online_targets(&self, target: &str) -> Result<Vec<MeshDevice>, String> {
        let trimmed = target.trim();
        if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("active") {
            let Some(active) = self.active_device() else {
                return Err("No active paired device available".to_string());
            };
            if !active.online {
                return Err(format!("Active device '{}' is currently offline", active.alias));
            }
            return Ok(vec![active.clone()]);
        }
        if trimmed.eq_ignore_ascii_case("all") {
            let online: Vec<MeshDevice> =
                self.devices.values().filter(|d| d.online).cloned().collect();
            if online.is_empty() {
                return Err("No online paired devices in mesh".to_string());
            }
            return Ok(online);
        }

        let mut resolved = Vec::new();
        for token in trimmed.split(',').map(str::trim).filter(|s| !s.is_empty()) {
            let lower = token.to_ascii_lowercase();
            let found = self
                .devices
                .get(token)
                .or_else(|| self.devices.values().find(|d| d.alias.to_ascii_lowercase() == lower))
                .ok_or_else(|| format!("Unknown mesh target '{token}'"))?;
            if !found.online {
                return Err(format!("Target device '{}' is offline", found.alias));
            }
            if !resolved.iter().any(|d: &MeshDevice| d.device_id == found.device_id) {
                resolved.push(found.clone());
            }
        }
        if resolved.is_empty() {
            return Err("No valid online targets resolved".to_string());
        }
        Ok(resolved)
    }

    /// Fuzzy search for the `Ctrl+K` quick target switcher, scoring exact/prefix/substring
    /// matches against alias, device ID, device type, and transport.
    pub fn quick_switch_search(&self, query: &str) -> Vec<MeshDevice> {
        let q = query.trim().to_ascii_lowercase();
        let all = self.list_devices();
        if q.is_empty() {
            return all;
        }
        let mut scored: Vec<(i32, MeshDevice)> = all
            .into_iter()
            .filter_map(|d| {
                let alias_l = d.alias.to_ascii_lowercase();
                let id_l = d.device_id.to_ascii_lowercase();
                let mut score = if alias_l == q || id_l == q {
                    100
                } else if alias_l.starts_with(&q) || id_l.starts_with(&q) {
                    80
                } else if alias_l.contains(&q) || id_l.contains(&q) {
                    50
                } else if is_subsequence(&q, &alias_l) {
                    30
                } else {
                    return None;
                };
                if d.online {
                    score += 15;
                }
                if self.active_device_id.as_deref() == Some(d.device_id.as_str()) {
                    score += 10;
                }
                Some((score, d))
            })
            .collect();
        scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.alias.cmp(&b.1.alias)));
        scored.into_iter().map(|(_, d)| d).collect()
    }

    /// Broadcasts a Focus Mode update across all online paired devices in the mesh.
    pub fn broadcast_focus(&mut self, mode: &str) -> FocusBroadcastReceipt {
        let mut synced = Vec::new();
        let mut skipped = Vec::new();
        for dev in self.devices.values_mut() {
            if dev.online {
                dev.focus_mode = mode.to_string();
                synced.push(dev.device_id.clone());
            } else {
                skipped.push(dev.device_id.clone());
            }
        }
        FocusBroadcastReceipt {
            mode: mode.to_string(),
            synced_device_ids: synced,
            skipped_offline_ids: skipped,
        }
    }

    /// Reconciles live ADB USB probes against mesh devices, automatically upgrading
    /// matching devices to `UsbAdbBoost` and falling back cleanly on unplug.
    pub fn reconcile_usb_probes(&mut self, usb_devices: &[AdbUsbDevice]) -> Vec<String> {
        let mut upgraded_ids = Vec::new();
        for dev in self.devices.values_mut() {
            let matched = usb_devices.iter().find(|u| {
                dev.usb_serial.as_deref() == Some(u.serial.as_str())
                    || u.model
                        .as_deref()
                        .map(|m| m.eq_ignore_ascii_case(&dev.alias))
                        .unwrap_or(false)
            });
            if let Some(usb) = matched {
                dev.usb_serial = Some(usb.serial.clone());
                dev.online = true;
                if self.usb_auto_boost {
                    upgraded_ids.push(dev.device_id.clone());
                }
            } else if dev.usb_serial.is_some() {
                dev.usb_serial = None;
                dev.usb_forward_port = None;
                dev.online = dev.lan_wifi_online || dev.relay_online;
            }
        }
        self.recompute_transports();
        upgraded_ids
    }

    /// Records a configured `adb reverse` local port for a USB-connected device.
    pub fn set_usb_forward_port(&mut self, serial: &str, local_port: u16) -> Option<MeshDevice> {
        let mut updated = None;
        for dev in self.devices.values_mut() {
            if dev.usb_serial.as_deref() == Some(serial) {
                dev.usb_forward_port = Some(local_port);
                dev.online = true;
                updated = Some(dev.clone());
                break;
            }
        }
        self.recompute_transports();
        updated
    }

    fn recompute_transports(&mut self) {
        for dev in self.devices.values_mut() {
            let sel = select_transport_link(
                StreamProfile::FileTransfer,
                dev.usb_serial.as_deref(),
                self.usb_auto_boost,
                dev.usb_forward_port,
                dev.lan_wifi_online,
                dev.relay_online,
            );
            dev.transport = sel.selected;
            dev.online = sel.selected != TransportLinkKind::Offline;
        }
    }
}

fn is_subsequence(needle: &str, haystack: &str) -> bool {
    let mut n_chars = needle.chars();
    let Some(mut target) = n_chars.next() else {
        return true;
    };
    for c in haystack.chars() {
        if c == target {
            match n_chars.next() {
                Some(next) => target = next,
                None => return true,
            }
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_dev(id: &str, alias: &str, kind: MeshDeviceType, online: bool) -> MeshDevice {
        MeshDevice {
            device_id: id.into(),
            alias: alias.into(),
            device_type: kind,
            online,
            battery_pct: 84,
            charging: true,
            signal_dbm: Some(-52),
            transport: if online {
                TransportLinkKind::LanWifiPq
            } else {
                TransportLinkKind::Offline
            },
            usb_serial: None,
            usb_forward_port: None,
            lan_wifi_online: online,
            relay_online: false,
            capabilities: vec!["clip".into(), "file".into(), "sidecar".into()],
            focus_mode: "off".into(),
            last_seen_ms: 1_700_000_000_000,
        }
    }

    #[test]
    fn mesh_handles_quick_switch_selective_fanout_focus_broadcast_and_usb_reconcile() {
        let mut mesh = DeviceMesh::new();
        mesh.upsert_device(make_dev("dev-pixel", "Pixel 9 Pro", MeshDeviceType::Phone, true));
        mesh.upsert_device(make_dev("dev-tab", "Galaxy Tab S9", MeshDeviceType::Tablet, true));
        mesh.upsert_device(make_dev("dev-thinkpad", "ThinkPad X1", MeshDeviceType::Laptop, false));

        // Fuzzy Ctrl+K search finds Galaxy Tab S9 via subsequence "gts9"
        let hits = mesh.quick_switch_search("gts9");
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].device_id, "dev-tab");

        // Selective comma-separated fan-out
        let subset = mesh.resolve_online_targets("Pixel 9 Pro, dev-tab").unwrap();
        assert_eq!(subset.len(), 2);

        // Broadcast focus syncs all online devices and skips offline
        let receipt = mesh.broadcast_focus("work");
        assert_eq!(receipt.synced_device_ids.len(), 2);
        assert_eq!(receipt.skipped_offline_ids, vec!["dev-thinkpad"]);

        // USB plug-in upgrades Pixel 9 Pro automatically
        let upgraded = mesh.reconcile_usb_probes(&[AdbUsbDevice {
            serial: "USBPIX9".into(),
            state: "device".into(),
            product: None,
            model: Some("Pixel 9 Pro".into()),
            device_code: None,
            transport_id: Some("1".into()),
        }]);
        assert_eq!(upgraded, vec!["dev-pixel"]);
        assert_eq!(
            mesh.select_active("dev-pixel").unwrap().transport,
            TransportLinkKind::UsbAdbBoost
        );

        // USB unplug falls back seamlessly to Wi-Fi PQ
        mesh.reconcile_usb_probes(&[]);
        assert_eq!(
            mesh.active_device().unwrap().transport,
            TransportLinkKind::LanWifiPq
        );
    }
}
