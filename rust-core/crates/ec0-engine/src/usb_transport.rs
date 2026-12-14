//! Feature 8: Zero-Config USB Tethering / ADB Auto-Boost Fallback.
//!
//! Detects USB-connected Android devices via `adb devices -l` (using explicit non-shell argv
//! and bounded execution timeout), reconciles them against paired devices, manages `adb reverse`
//! / `adb forward` tunnel upgrades for high-bandwidth streams (Sidecar, Phone Drive, Webcam,
//! Mirror), and seamlessly falls back to LAN Wi-Fi PQ transport on USB disconnect.

use serde::{Deserialize, Serialize};
use std::process::Stdio;
use std::time::Duration;

/// Active link transport for a paired device, ordered by bandwidth/latency preference.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransportLinkKind {
    UsbAdbBoost,
    LanWifiPq,
    BlindRelay,
    Offline,
}

impl TransportLinkKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::UsbAdbBoost => "usb_adb_boost",
            Self::LanWifiPq => "lan_wifi_pq",
            Self::BlindRelay => "blind_relay",
            Self::Offline => "offline",
        }
    }

    pub fn display_label(self) -> &'static str {
        match self {
            Self::UsbAdbBoost => "USB Auto-Boost",
            Self::LanWifiPq => "Wi-Fi PQ-TLS",
            Self::BlindRelay => "Blind Relay",
            Self::Offline => "Offline",
        }
    }

    pub fn is_high_bandwidth(self) -> bool {
        matches!(self, Self::UsbAdbBoost | Self::LanWifiPq)
    }
}

/// High-bandwidth feature stream that benefits from automatic USB link upgrade.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamProfile {
    ControlPlane,
    Clipboard,
    FileTransfer,
    PhoneDrive,
    Webcam,
    ScreenMirror,
    Sidecar,
}

impl StreamProfile {
    pub fn prefers_usb_boost(self) -> bool {
        matches!(
            self,
            Self::FileTransfer | Self::PhoneDrive | Self::Webcam | Self::ScreenMirror | Self::Sidecar
        )
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AdbUsbDevice {
    pub serial: String,
    pub state: String,
    pub product: Option<String>,
    pub model: Option<String>,
    pub device_code: Option<String>,
    pub transport_id: Option<String>,
}

impl AdbUsbDevice {
    /// Returns true if the device is authorized and connected directly over USB (not TCP/IP `ip:port` or mDNS).
    pub fn is_ready_usb(&self) -> bool {
        self.state == "device"
            && !self.serial.contains(':')
            && !self.serial.contains("._adb-tls-connect.")
            && is_safe_adb_serial(&self.serial)
    }
}

/// Validates an ADB serial strictly before passing it to `adb -s <serial>`.
pub fn is_safe_adb_serial(serial: &str) -> bool {
    !serial.is_empty()
        && serial.len() <= 128
        && !serial.starts_with('-')
        && serial
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
}

/// Deterministic, panic-free parser for `adb devices -l` output.
pub fn parse_adb_devices_output(stdout: &str) -> Vec<AdbUsbDevice> {
    let mut out = Vec::new();
    for line in stdout.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty()
            || trimmed.starts_with("List of devices")
            || trimmed.starts_with('*')
        {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };
        let mut product = None;
        let mut model = None;
        let mut device_code = None;
        let mut transport_id = None;

        for token in parts {
            if let Some((k, v)) = token.split_once(':') {
                match k {
                    "product" => product = Some(v.to_string()),
                    "model" => model = Some(v.replace('_', " ")),
                    "device" => device_code = Some(v.to_string()),
                    "transport_id" => transport_id = Some(v.to_string()),
                    _ => {}
                }
            }
        }
        out.push(AdbUsbDevice {
            serial: serial.to_string(),
            state: state.to_string(),
            product,
            model,
            device_code,
            transport_id,
        });
    }
    out
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransportSelection {
    pub profile: StreamProfile,
    pub selected: TransportLinkKind,
    pub control_plane: TransportLinkKind,
    pub usb_serial: Option<String>,
    pub local_forward_port: Option<u16>,
    pub reason: String,
}

/// Selects the optimal active transport link for a given stream profile while always keeping
/// the Wi-Fi control plane alive for seamless fallback on USB unplug.
pub fn select_transport_link(
    profile: StreamProfile,
    usb_serial: Option<&str>,
    usb_boost_enabled: bool,
    usb_forward_port: Option<u16>,
    lan_wifi_online: bool,
    relay_online: bool,
) -> TransportSelection {
    let control_plane = if lan_wifi_online {
        TransportLinkKind::LanWifiPq
    } else if usb_boost_enabled && usb_serial.is_some() {
        TransportLinkKind::UsbAdbBoost
    } else if relay_online {
        TransportLinkKind::BlindRelay
    } else {
        TransportLinkKind::Offline
    };

    if usb_boost_enabled {
        if let Some(serial) = usb_serial.filter(|s| is_safe_adb_serial(s)) {
            if profile.prefers_usb_boost() || !lan_wifi_online {
                return TransportSelection {
                    profile,
                    selected: TransportLinkKind::UsbAdbBoost,
                    control_plane,
                    usb_serial: Some(serial.to_string()),
                    local_forward_port: usb_forward_port,
                    reason: if profile.prefers_usb_boost() {
                        "Upgraded high-bandwidth stream to wired USB ADB tunnel".to_string()
                    } else {
                        "Using USB ADB link while LAN Wi-Fi is unavailable".to_string()
                    },
                };
            }
        }
    }

    if lan_wifi_online {
        TransportSelection {
            profile,
            selected: TransportLinkKind::LanWifiPq,
            control_plane,
            usb_serial: usb_serial.map(ToString::to_string),
            local_forward_port: None,
            reason: "Using post-quantum encrypted LAN Wi-Fi link".to_string(),
        }
    } else if relay_online {
        TransportSelection {
            profile,
            selected: TransportLinkKind::BlindRelay,
            control_plane,
            usb_serial: None,
            local_forward_port: None,
            reason: "Using off-LAN blind ciphertext relay".to_string(),
        }
    } else {
        TransportSelection {
            profile,
            selected: TransportLinkKind::Offline,
            control_plane: TransportLinkKind::Offline,
            usb_serial: None,
            local_forward_port: None,
            reason: "No USB, LAN Wi-Fi, or Relay transport reachable".to_string(),
        }
    }
}

/// Probes locally connected ADB USB devices safely (no shell, 3-second timeout).
pub async fn probe_usb_adb_devices() -> Vec<AdbUsbDevice> {
    let fut = tokio::process::Command::new("adb")
        .args(["devices", "-l"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output();

    match tokio::time::timeout(Duration::from_secs(3), fut).await {
        Ok(Ok(out)) if out.status.success() => {
            let stdout = String::from_utf8_lossy(&out.stdout);
            parse_adb_devices_output(&stdout)
                .into_iter()
                .filter(AdbUsbDevice::is_ready_usb)
                .collect()
        }
        _ => Vec::new(),
    }
}

/// Configures `adb -s <serial> reverse tcp:<remote_port> tcp:<local_port>` safely without a shell.
pub async fn setup_adb_reverse_tunnel(
    serial: &str,
    remote_port: u16,
    local_port: u16,
) -> Result<(), String> {
    if !is_safe_adb_serial(serial) {
        return Err(format!("Unsafe ADB serial '{serial}'"));
    }
    if remote_port == 0 || local_port == 0 {
        return Err("ADB reverse ports must be non-zero".to_string());
    }
    let remote_spec = format!("tcp:{remote_port}");
    let local_spec = format!("tcp:{local_port}");
    let fut = tokio::process::Command::new("adb")
        .args(["-s", serial, "reverse", &remote_spec, &local_spec])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .output();

    match tokio::time::timeout(Duration::from_secs(5), fut).await {
        Ok(Ok(out)) if out.status.success() => Ok(()),
        Ok(Ok(out)) => Err(format!(
            "adb reverse failed: {}",
            String::from_utf8_lossy(&out.stderr).trim()
        )),
        Ok(Err(e)) => Err(format!("adb executable not available: {e}")),
        Err(_) => Err("adb reverse timed out".to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_adb_devices_and_upgrades_high_bandwidth_streams_seamlessly() {
        let sample = "\
List of devices attached
R5CT80ABCD1            device usb:1-2 product:panther model:Pixel_9_Pro device:panther transport_id:4
192.168.1.44:5555      device product:cph2733 model:CPH2733 device:OP5D06 transport_id:7
UNAUTHORIZED99         unauthorized usb:1-3 transport_id:8
";
        let parsed = parse_adb_devices_output(sample);
        assert_eq!(parsed.len(), 3);
        let ready_usb: Vec<_> = parsed.into_iter().filter(AdbUsbDevice::is_ready_usb).collect();
        assert_eq!(ready_usb.len(), 1);
        assert_eq!(ready_usb[0].serial, "R5CT80ABCD1");
        assert_eq!(ready_usb[0].model.as_deref(), Some("Pixel 9 Pro"));

        // Sidecar upgrades to USB Auto-Boost while control plane stays on Wi-Fi PQ
        let sidecar = select_transport_link(
            StreamProfile::Sidecar,
            Some("R5CT80ABCD1"),
            true,
            Some(53321),
            true,
            true,
        );
        assert_eq!(sidecar.selected, TransportLinkKind::UsbAdbBoost);
        assert_eq!(sidecar.control_plane, TransportLinkKind::LanWifiPq);

        // Unplugging USB falls back immediately to Wi-Fi PQ with zero interruption
        let unplugged = select_transport_link(
            StreamProfile::Sidecar,
            None,
            true,
            None,
            true,
            true,
        );
        assert_eq!(unplugged.selected, TransportLinkKind::LanWifiPq);
        assert_eq!(unplugged.control_plane, TransportLinkKind::LanWifiPq);

        // Control plane prefers Wi-Fi PQ even when USB is plugged in
        let ctrl = select_transport_link(
            StreamProfile::ControlPlane,
            Some("R5CT80ABCD1"),
            true,
            Some(53321),
            true,
            false,
        );
        assert_eq!(ctrl.selected, TransportLinkKind::LanWifiPq);
    }
}
