//! Best-effort native Linux desktop OS hooks (clipboard, xdg-open, Focus/DND,
//! scrcpy screen mirror, xrandr Extended Sidecar, v4l2loopback webcam).
//! All commands fail gracefully if an optional system utility is absent.

#[cfg(target_os = "linux")]
use std::process::{Command, Stdio};

pub fn set_system_clipboard(text: &str) {
    #[cfg(target_os = "linux")]
    {
        if let Ok(mut child) = Command::new("wl-copy")
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        {
            if let Some(mut stdin) = child.stdin.take() {
                use std::io::Write;
                let _ = stdin.write_all(text.as_bytes());
            }
            return;
        }
        if let Ok(mut child) = Command::new("xclip")
            .args(["-selection", "clipboard"])
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        {
            if let Some(mut stdin) = child.stdin.take() {
                use std::io::Write;
                let _ = stdin.write_all(text.as_bytes());
            }
        }
    }
    #[cfg(not(target_os = "linux"))]
    let _ = text;
}

pub fn read_system_clipboard() -> Option<String> {
    #[cfg(target_os = "linux")]
    {
        if let Ok(out) = Command::new("wl-paste").arg("--no-newline").output() {
            if out.status.success() {
                let s = String::from_utf8_lossy(&out.stdout).to_string();
                if !s.is_empty() {
                    return Some(s);
                }
            }
        }
        if let Ok(out) = Command::new("xclip")
            .args(["-o", "-selection", "clipboard"])
            .output()
        {
            if out.status.success() {
                let s = String::from_utf8_lossy(&out.stdout).to_string();
                if !s.is_empty() {
                    return Some(s);
                }
            }
        }
    }
    None
}

pub fn open_url_or_path(target: &str) {
    #[cfg(target_os = "linux")]
    {
        let _ = Command::new("xdg-open")
            .arg(target)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
    #[cfg(not(target_os = "linux"))]
    let _ = target;
}

pub fn apply_focus_mode(mode: &str) {
    #[cfg(target_os = "linux")]
    {
        let paused = if mode == "dnd" || mode == "work" {
            "true"
        } else {
            "false"
        };
        let _ = Command::new("dunstctl")
            .args(["set-paused", paused])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
        let show_banners = if mode == "off" { "true" } else { "false" };
        let _ = Command::new("gsettings")
            .args([
                "set",
                "org.gnome.desktop.notifications",
                "show-banners",
                show_banners,
            ])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
    }
    #[cfg(not(target_os = "linux"))]
    let _ = mode;
}

pub fn detect_lan_ipv4() -> String {
    if let Ok(sock) = std::net::UdpSocket::bind("0.0.0.0:0") {
        if sock.connect("8.8.8.8:80").is_ok() {
            if let Ok(addr) = sock.local_addr() {
                return addr.ip().to_string();
            }
        }
    }
    "127.0.0.1".to_string()
}
