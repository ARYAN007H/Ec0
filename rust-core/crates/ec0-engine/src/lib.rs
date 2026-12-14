//! Tokio-powered native Linux background engine for `ec0d`:
//! - Real authenticated, Host-validated loopback WebDAV server (`127.0.0.1`) serving
//!   files inside a strictly path-guarded VFS root (`~/Ec0-Phone-Root` or `--vfs-root`)
//! - Single-instance Unix Domain Socket IPC (`PING`, `STATUS`, `TOGGLE_DND`, `CLIP:...`)
//! - Thread-safe `ContinuityHub` clipboard shelf and Focus/DND state

pub mod agent_bridge;
pub mod mcp_audit;
pub mod mesh;
pub mod ocr_runner;
pub mod pocket_shelf;
pub mod status_bar;
pub mod usb_transport;

pub use agent_bridge::run_loopback_agent_bridge;

use ec0_protocol::{
    vfs_is_inside_root, ClipboardEntry, ClipboardShelf, ClipboardVault, ClipboardVaultItem,
    NotificationRouter, TabHandoffHistory, WebcamStudioState, WireEnvelope,
};
use mcp_audit::McpAuditManager;
use mesh::DeviceMesh;
use pocket_shelf::PocketShelfQueue;
use rand::rngs::OsRng;
use rand::RngCore;
use status_bar::{build_status_bar_payload, StatusBarPayload};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::sync::Mutex;
use usb_transport::probe_usb_adb_devices;

#[cfg(unix)]
use tokio::net::{UnixListener, UnixStream};

#[derive(Debug, Clone)]
pub struct DaemonConfig {
    pub webdav_port: u16,
    pub vfs_root: PathBuf,
    pub ipc_socket_path: PathBuf,
    pub token_file_path: PathBuf,
    pub device_name: String,
}

/// Resolves a Linux `SUN_LEN`-safe Unix domain socket path for `ec0d.sock`.
/// Linux limits `sockaddr_un.sun_path` to 108 bytes including NUL; if `$XDG_RUNTIME_DIR/ec0d.sock`
/// exceeds 100 bytes, transparently falls back to `/tmp/ec0-<uid>/ec0d.sock`.
pub fn resolve_ipc_socket_path(runtime_dir: &str) -> PathBuf {
    let candidate = PathBuf::from(runtime_dir).join("ec0d.sock");
    if candidate.as_os_str().len() <= 100 {
        return candidate;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let uid = std::fs::metadata("/proc/self")
            .map(|m| m.uid())
            .unwrap_or_else(|_| std::process::id());
        PathBuf::from(format!("/tmp/ec0-{uid}/ec0d.sock"))
    }
    #[cfg(not(unix))]
    {
        PathBuf::from("/tmp/ec0d.sock")
    }
}

impl Default for DaemonConfig {
    fn default() -> Self {
        let runtime_dir =
            std::env::var("XDG_RUNTIME_DIR").unwrap_or_else(|_| "/tmp".to_string());
        let home_dir = std::env::var("HOME").unwrap_or_else(|_| "/tmp".to_string());
        Self {
            webdav_port: 53320,
            vfs_root: PathBuf::from(&home_dir).join("Ec0-Phone-Root"),
            ipc_socket_path: resolve_ipc_socket_path(&runtime_dir),
            token_file_path: PathBuf::from(&runtime_dir).join("ec0d-webdav.token"),
            device_name: std::env::var("HOSTNAME").unwrap_or_else(|_| "Linux-Desktop".to_string()),
        }
    }
}

/// Generates a 256-bit CSPRNG hex session token for loopback WebDAV authentication.
pub fn generate_session_token_hex() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    let mut hex = String::with_capacity(64);
    for b in bytes {
        hex.push_str(&format!("{b:02x}"));
    }
    hex
}

/// Constant-time byte slice equality to avoid timing leaks on Bearer/Basic tokens.
pub(crate) fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Validates that an HTTP `Host` header refers strictly to loopback (`127.0.0.1`, `localhost`, `[::1]`).
/// Rejects missing or empty `Host` headers to block HTTP/1.0 DNS-rebinding bypasses.
pub fn is_allowed_loopback_host(host_header: Option<&str>) -> bool {
    let Some(raw) = host_header else {
        return false;
    };
    let trimmed = raw.trim().to_ascii_lowercase();
    if trimmed.is_empty() {
        return false;
    }
    let host_only = if trimmed.starts_with('[') {
        let Some(end) = trimmed.find(']') else {
            return false;
        };
        &trimmed[..=end]
    } else {
        trimmed.split(':').next().unwrap_or("")
    };
    matches!(host_only, "127.0.0.1" | "localhost" | "[::1]")
}

fn decode_basic_base64(input: &str) -> Option<String> {
    let bytes: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if bytes.is_empty() || !bytes.len().is_multiple_of(4) {
        return None;
    }
    fn val(b: u8) -> Option<u8> {
        match b {
            b'A'..=b'Z' => Some(b - b'A'),
            b'a'..=b'z' => Some(b - b'a' + 26),
            b'0'..=b'9' => Some(b - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let mut out = Vec::with_capacity((bytes.len() / 4) * 3);
    for chunk in bytes.as_chunks::<4>().0 {
        let a = val(chunk[0])?;
        let b = val(chunk[1])?;
        out.push((a << 2) | (b >> 4));
        if chunk[2] != b'=' {
            let c = val(chunk[2])?;
            out.push((b << 4) | (c >> 2));
            if chunk[3] != b'=' {
                let d = val(chunk[3])?;
                out.push((c << 6) | d);
            }
        }
    }
    String::from_utf8(out).ok()
}

fn is_authorized(auth_header: Option<&str>, expected_token: &str) -> bool {
    let Some(header) = auth_header else {
        return false;
    };
    let trimmed = header.trim();
    if trimmed.len() > 7 && trimmed[..7].eq_ignore_ascii_case("bearer ") {
        return constant_time_eq(trimmed[7..].trim().as_bytes(), expected_token.as_bytes());
    }
    if trimmed.len() > 6 && trimmed[..6].eq_ignore_ascii_case("basic ") {
        if let Some(decoded) = decode_basic_base64(trimmed[6..].trim()) {
            if let Some((_, pass)) = decoded.split_once(':') {
                return constant_time_eq(pass.as_bytes(), expected_token.as_bytes());
            }
        }
    }
    false
}

fn percent_decode(raw: &str) -> Option<String> {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            if i + 2 >= bytes.len() {
                return None;
            }
            let hi = (bytes[i + 1] as char).to_digit(16)?;
            let lo = (bytes[i + 2] as char).to_digit(16)?;
            out.push(((hi << 4) | lo) as u8);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn xml_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            _ => out.push(ch),
        }
    }
    out
}

fn infer_mime(path: &Path) -> &'static str {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase())
        .as_deref()
    {
        Some("txt" | "md" | "log") => "text/plain; charset=utf-8",
        Some("json") => "application/json; charset=utf-8",
        Some("png") => "image/png",
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("pdf") => "application/pdf",
        _ => "application/octet-stream",
    }
}

/// Resolves a WebDAV URI path strictly inside `canonical_root`, rejecting `..`,
/// control characters, NUL bytes, and symlink escapes.
fn resolve_contained_path(canonical_root: &Path, uri_path: &str) -> Result<PathBuf, u16> {
    let decoded = percent_decode(uri_path.split('?').next().unwrap_or("/")).ok_or(400u16)?;
    if decoded.bytes().any(|b| b < 32 || b == 127) {
        return Err(403);
    }
    let mut rel = PathBuf::new();
    for seg in decoded.split('/') {
        match seg {
            "" | "." => {}
            ".." => return Err(403),
            other => {
                if other.contains('\\') {
                    return Err(403);
                }
                rel.push(other);
            }
        }
    }
    let candidate = canonical_root.join(rel);
    let canonical_target = std::fs::canonicalize(&candidate).map_err(|_| 404u16)?;
    let root_str = canonical_root.to_string_lossy();
    let target_str = canonical_target.to_string_lossy();
    if !vfs_is_inside_root(&root_str, &target_str) {
        return Err(403);
    }
    Ok(canonical_target)
}

pub struct ContinuityHub {
    pub shelf: Mutex<ClipboardShelf>,
    pub vault: Mutex<ClipboardVault>,
    pub dnd_enabled: Mutex<bool>,
    pub focus_mode: Mutex<String>,
    pub last_envelope: Mutex<Option<WireEnvelope>>,
    pub mesh: Mutex<DeviceMesh>,
    pub notifications: Mutex<NotificationRouter>,
    pub tab_handoffs: Mutex<TabHandoffHistory>,
    pub webcam: Mutex<WebcamStudioState>,
    pub pocket_shelf: Mutex<PocketShelfQueue>,
    pub mcp_audit: Mutex<McpAuditManager>,
}

impl ContinuityHub {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            shelf: Mutex::new(ClipboardShelf::new(20)),
            vault: Mutex::new(ClipboardVault::new(50)),
            dnd_enabled: Mutex::new(false),
            focus_mode: Mutex::new("off".to_string()),
            last_envelope: Mutex::new(None),
            mesh: Mutex::new(DeviceMesh::new()),
            notifications: Mutex::new(NotificationRouter::default()),
            tab_handoffs: Mutex::new(TabHandoffHistory::new(20)),
            webcam: Mutex::new(WebcamStudioState::default()),
            pocket_shelf: Mutex::new(PocketShelfQueue::new()),
            mcp_audit: Mutex::new(McpAuditManager::new()),
        })
    }

    /// Spawns a lightweight background sweeper that purges expired sensitive clipboard items
    /// (zeroizing memory) and expired MCP approval requests every 10 seconds.
    pub fn spawn_background_maintenance(self: &Arc<Self>) -> tokio::task::JoinHandle<()> {
        let hub = Arc::clone(self);
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(10));
            loop {
                interval.tick().await;
                let ts = now_ms();
                let _ = hub.vault.lock().await.purge_expired(ts);
                let _ = hub.mcp_audit.lock().await.prune_expired(ts);
            }
        })
    }

    pub async fn push_clipboard(&self, text: String, origin: String, sensitive: bool) {
        let ts = now_ms();
        {
            let mut shelf = self.shelf.lock().await;
            shelf.push(ClipboardEntry {
                text: text.clone(),
                origin_device: origin.clone(),
                timestamp_ms: ts,
                sensitive,
            });
        }
        let mut vault = self.vault.lock().await;
        let _ = vault.push(
            text,
            "text/plain",
            origin,
            ts,
            if sensitive { Some(true) } else { None },
            None,
        );
    }

    pub async fn push_clipboard_vault(
        &self,
        text: String,
        mime: &str,
        origin: &str,
        explicit_sensitive: Option<bool>,
        custom_ttl_ms: Option<u64>,
    ) -> Option<ClipboardVaultItem> {
        let ts = now_ms();
        let item = {
            let mut vault = self.vault.lock().await;
            vault.push(
                text.clone(),
                mime,
                origin,
                ts,
                explicit_sensitive,
                custom_ttl_ms,
            )?
        };
        {
            let mut shelf = self.shelf.lock().await;
            shelf.push(ClipboardEntry {
                text,
                origin_device: origin.to_string(),
                timestamp_ms: ts,
                sensitive: item.sensitive,
            });
        }
        Some(item)
    }

    pub async fn status_bar_payload(&self, ts: u64) -> StatusBarPayload {
        let focus_mode = self.focus_mode.lock().await.clone();
        let unread = self.notifications.lock().await.unread_count();
        let pocket_active = self.pocket_shelf.lock().await.active_count();
        let pending_approvals = self.mcp_audit.lock().await.pending_count(ts);
        let webcam_active = self.webcam.lock().await.active;
        let mesh = self.mesh.lock().await;
        build_status_bar_payload(
            &mesh,
            &focus_mode,
            unread,
            pocket_active,
            pending_approvals,
            webcam_active,
        )
    }

    pub async fn status_json(&self) -> String {
        let ts = now_ms();
        let (shelf_len, pinned_len) = {
            let mut vault = self.vault.lock().await;
            vault.purge_expired(ts);
            (vault.len(), vault.pinned_count())
        };
        let dnd = *self.dnd_enabled.lock().await;
        let focus_mode = self.focus_mode.lock().await.clone();
        let connected_devices = self.mesh.lock().await.connected_count();
        let unread_notifications = self.notifications.lock().await.unread_count();
        let pocket_active = self.pocket_shelf.lock().await.active_count();
        let pending_approvals = self.mcp_audit.lock().await.pending_count(ts);
        serde_json::json!({
            "engine": "ec0d-rust",
            "webdav": "authenticated-loopback",
            "clipboard_items": shelf_len,
            "clipboard_pinned": pinned_len,
            "dnd": dnd,
            "focus_mode": focus_mode,
            "connected_devices": connected_devices,
            "unread_notifications": unread_notifications,
            "pocket_active_transfers": pocket_active,
            "pending_mcp_approvals": pending_approvals
        })
        .to_string()
    }
}

pub(crate) fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Runs a real, authenticated, Host-validated loopback WebDAV server on `127.0.0.1:<port>`
/// serving `root_dir` with strict symlink and path traversal containment.
pub async fn run_loopback_webdav(
    port: u16,
    root_dir: PathBuf,
    auth_token: String,
) -> std::io::Result<std::net::SocketAddr> {
    run_loopback_webdav_with_hub(port, root_dir, auth_token, None).await
}

/// Runs the authenticated loopback WebDAV server and also exposes `GET /_ec0/status-bar.json`
/// for Waybar / Noctalia / Hyprpanel status polling when `hub` is attached.
pub async fn run_loopback_webdav_with_hub(
    port: u16,
    root_dir: PathBuf,
    auth_token: String,
    hub: Option<Arc<ContinuityHub>>,
) -> std::io::Result<std::net::SocketAddr> {
    std::fs::create_dir_all(&root_dir)?;
    let canonical_root = Arc::new(std::fs::canonicalize(&root_dir)?);
    let token = Arc::new(auth_token);

    let listener = TcpListener::bind(("127.0.0.1", port)).await?;
    let local_addr = listener.local_addr()?;

    tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                break;
            };
            let root = Arc::clone(&canonical_root);
            let tok = Arc::clone(&token);
            let hub_ref = hub.clone();
            tokio::spawn(async move {
                let _ = handle_webdav_conn(&mut stream, &root, &tok, hub_ref.as_deref()).await;
            });
        }
    });
    Ok(local_addr)
}

async fn write_simple_resp(
    stream: &mut tokio::net::TcpStream,
    status: &str,
    extra_headers: &str,
    content_type: &str,
    body: &[u8],
    head_only: bool,
) -> std::io::Result<()> {
    let header = format!(
        "HTTP/1.1 {status}\r\n{extra_headers}Content-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    stream.write_all(header.as_bytes()).await?;
    if !head_only && !body.is_empty() {
        stream.write_all(body).await?;
    }
    Ok(())
}

/// Reads a single `\n`-terminated UTF-8 line with a hard byte cap (`max_bytes`)
/// so a hostile peer can never exhaust memory with an unterminated stream.
pub(crate) async fn read_line_bounded<R: AsyncRead + Unpin>(
    reader: &mut BufReader<R>,
    max_bytes: usize,
) -> std::io::Result<Option<String>> {
    let mut out = Vec::with_capacity(256.min(max_bytes));
    loop {
        let available = reader.fill_buf().await?;
        if available.is_empty() {
            if out.is_empty() {
                return Ok(None);
            }
            break;
        }
        if let Some(nl_pos) = available.iter().position(|&b| b == b'\n') {
            if out.len() + nl_pos + 1 > max_bytes {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    "line exceeds maximum size",
                ));
            }
            out.extend_from_slice(&available[..=nl_pos]);
            reader.consume(nl_pos + 1);
            break;
        } else {
            let len = available.len();
            if out.len() + len > max_bytes {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    "line exceeds maximum size",
                ));
            }
            out.extend_from_slice(available);
            reader.consume(len);
        }
    }
    String::from_utf8(out)
        .map(Some)
        .map_err(|_| std::io::Error::new(std::io::ErrorKind::InvalidData, "invalid UTF-8"))
}

async fn handle_webdav_conn(
    stream: &mut tokio::net::TcpStream,
    canonical_root: &Path,
    expected_token: &str,
    hub: Option<&ContinuityHub>,
) -> std::io::Result<()> {
    let parsed_headers = tokio::time::timeout(Duration::from_secs(10), async {
        let mut reader = BufReader::new(&mut *stream);
        let Some(req_line) = read_line_bounded(&mut reader, 4096).await? else {
            return Ok::<Option<(String, String, Option<String>, Option<String>, String)>, std::io::Error>(None);
        };
        let mut parts = req_line.split_whitespace();
        let method = parts.next().unwrap_or("").to_ascii_uppercase();
        let raw_target = parts.next().unwrap_or("/").to_string();

        let mut host_hdr: Option<String> = None;
        let mut auth_hdr: Option<String> = None;
        let mut depth_hdr = String::from("1");

        let mut header_bytes = req_line.len();
        for _ in 0..64 {
            let Some(line) = read_line_bounded(&mut reader, 4096).await? else {
                break;
            };
            header_bytes += line.len();
            if line == "\r\n" || line == "\n" || header_bytes > 16_384 {
                break;
            }
            if let Some((k, v)) = line.split_once(':') {
                let key = k.trim();
                let val = v.trim();
                if key.eq_ignore_ascii_case("host") {
                    host_hdr = Some(val.to_string());
                } else if key.eq_ignore_ascii_case("authorization") {
                    auth_hdr = Some(val.to_string());
                } else if key.eq_ignore_ascii_case("depth") {
                    depth_hdr = val.to_string();
                }
            }
        }
        Ok(Some((method, raw_target, host_hdr, auth_hdr, depth_hdr)))
    })
    .await;

    let Ok(Ok(Some((method, raw_target, host_hdr, auth_hdr, depth_hdr)))) = parsed_headers else {
        return Ok(());
    };

    if !is_allowed_loopback_host(host_hdr.as_deref()) {
        return write_simple_resp(
            stream,
            "403 Forbidden",
            "",
            "text/plain; charset=utf-8",
            b"Forbidden Host header",
            false,
        )
        .await;
    }

    if !is_authorized(auth_hdr.as_deref(), expected_token) {
        return write_simple_resp(
            stream,
            "401 Unauthorized",
            "WWW-Authenticate: Basic realm=\"ec0d-vfs\"\r\n",
            "text/plain; charset=utf-8",
            b"Unauthorized",
            false,
        )
        .await;
    }

    // Authenticated status-bar JSON endpoint for Waybar / Noctalia / Hyprpanel.
    if (method == "GET" || method == "HEAD")
        && raw_target.split('?').next() == Some("/_ec0/status-bar.json")
    {
        if let Some(h) = hub {
            let payload = h.status_bar_payload(now_ms()).await;
            let body = serde_json::to_vec(&payload).unwrap_or_default();
            return write_simple_resp(
                stream,
                "200 OK",
                "Cache-Control: no-store\r\n",
                "application/json; charset=utf-8",
                &body,
                method == "HEAD",
            )
            .await;
        }
    }

    let target = match resolve_contained_path(canonical_root, &raw_target) {
        Ok(p) => p,
        Err(400) => {
            return write_simple_resp(
                stream,
                "400 Bad Request",
                "",
                "text/plain; charset=utf-8",
                b"Bad Request",
                false,
            )
            .await;
        }
        Err(403) => {
            return write_simple_resp(
                stream,
                "403 Forbidden",
                "",
                "text/plain; charset=utf-8",
                b"Forbidden path",
                false,
            )
            .await;
        }
        Err(_) => {
            return write_simple_resp(
                stream,
                "404 Not Found",
                "",
                "text/plain; charset=utf-8",
                b"Not Found",
                false,
            )
            .await;
        }
    };

    match method.as_str() {
        "OPTIONS" => {
            write_simple_resp(
                stream,
                "200 OK",
                "DAV: 1, 2\r\nAllow: OPTIONS, PROPFIND, GET, HEAD\r\n",
                "text/plain; charset=utf-8",
                b"",
                false,
            )
            .await
        }
        "PROPFIND" => {
            let base_href = if raw_target.ends_with('/') {
                raw_target.clone()
            } else if target.is_dir() {
                format!("{raw_target}/")
            } else {
                raw_target.clone()
            };
            let mut xml = String::from(
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">",
            );
            let root_name = target
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("Ec0-Phone");
            if target.is_dir() {
                xml.push_str(&format!(
                    "<D:response><D:href>{}</D:href><D:propstat><D:prop><D:displayname>{}</D:displayname><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>",
                    xml_escape(&base_href),
                    xml_escape(root_name)
                ));
                if depth_hdr != "0" {
                    const MAX_PROPFIND_ENTRIES: usize = 1_000;
                    let root_str = canonical_root.to_string_lossy();
                    if let Ok(entries) = std::fs::read_dir(&target) {
                        for entry in entries.flatten().take(MAX_PROPFIND_ENTRIES) {
                            let name_os = entry.file_name();
                            let Some(name) = name_os.to_str() else {
                                continue;
                            };
                            if name.starts_with('.') || name.contains("..") {
                                continue;
                            }
                            let Ok(canon_child) = std::fs::canonicalize(entry.path()) else {
                                continue;
                            };
                            if !vfs_is_inside_root(&root_str, &canon_child.to_string_lossy()) {
                                continue;
                            }
                            let Ok(meta) = std::fs::metadata(&canon_child) else {
                                continue;
                            };
                            let child_href = if meta.is_dir() {
                                format!("{base_href}{name}/")
                            } else {
                                format!("{base_href}{name}")
                            };
                            if meta.is_dir() {
                                xml.push_str(&format!(
                                    "<D:response><D:href>{}</D:href><D:propstat><D:prop><D:displayname>{}</D:displayname><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>",
                                    xml_escape(&child_href),
                                    xml_escape(name)
                                ));
                            } else {
                                xml.push_str(&format!(
                                    "<D:response><D:href>{}</D:href><D:propstat><D:prop><D:displayname>{}</D:displayname><D:resourcetype/><D:getcontentlength>{}</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>",
                                    xml_escape(&child_href),
                                    xml_escape(name),
                                    meta.len()
                                ));
                            }
                        }
                    }
                }
            } else if let Ok(meta) = std::fs::metadata(&target) {
                xml.push_str(&format!(
                    "<D:response><D:href>{}</D:href><D:propstat><D:prop><D:displayname>{}</D:displayname><D:resourcetype/><D:getcontentlength>{}</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>",
                    xml_escape(&base_href),
                    xml_escape(root_name),
                    meta.len()
                ));
            }
            xml.push_str("</D:multistatus>");
            write_simple_resp(
                stream,
                "207 Multi-Status",
                "",
                "application/xml; charset=utf-8",
                xml.as_bytes(),
                false,
            )
            .await
        }
        "GET" | "HEAD" => {
            if target.is_dir() {
                return write_simple_resp(
                    stream,
                    "400 Bad Request",
                    "",
                    "text/plain; charset=utf-8",
                    b"Cannot GET directory collection",
                    false,
                )
                .await;
            }
            let Ok(meta) = std::fs::metadata(&target) else {
                return write_simple_resp(
                    stream,
                    "404 Not Found",
                    "",
                    "text/plain; charset=utf-8",
                    b"Not Found",
                    false,
                )
                .await;
            };
            let content_len = meta.len();
            let header = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {content_len}\r\nConnection: close\r\n\r\n",
                infer_mime(&target)
            );
            stream.write_all(header.as_bytes()).await?;
            if method == "HEAD" {
                return Ok(());
            }
            // Stream file in bounded 64 KiB chunks to guarantee constant RAM even for multi-GB videos.
            let Ok(mut file) = std::fs::File::open(&target) else {
                return Ok(());
            };
            let mut buf = [0u8; 64 * 1024];
            let mut remaining = content_len;
            while remaining > 0 {
                let to_read = (remaining as usize).min(buf.len());
                let n = std::io::Read::read(&mut file, &mut buf[..to_read])?;
                if n == 0 {
                    break;
                }
                stream.write_all(&buf[..n]).await?;
                remaining -= n as u64;
            }
            Ok(())
        }
        _ => {
            write_simple_resp(
                stream,
                "405 Method Not Allowed",
                "Allow: OPTIONS, PROPFIND, GET, HEAD\r\n",
                "text/plain; charset=utf-8",
                b"Method Not Allowed",
                false,
            )
            .await
        }
    }
}

/// Runs the single-instance Unix Domain Socket IPC server for instant UI/CLI signaling.
#[cfg(unix)]
pub async fn run_ipc_server(
    socket_path: &Path,
    hub: Arc<ContinuityHub>,
) -> std::io::Result<()> {
    if socket_path.exists() {
        let _ = std::fs::remove_file(socket_path);
    }
    if let Some(parent) = socket_path.parent() {
        let _ = std::fs::create_dir_all(parent);
        if parent
            .file_name()
            .and_then(|n| n.to_str())
            .map(|n| n.starts_with("ec0-"))
            .unwrap_or(false)
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(parent, std::fs::Permissions::from_mode(0o700));
        }
    }
    let listener = UnixListener::bind(socket_path)?;
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(socket_path, std::fs::Permissions::from_mode(0o600));
    }
    tokio::spawn(async move {
        loop {
            let Ok((mut stream, _)) = listener.accept().await else {
                break;
            };
            let hub = Arc::clone(&hub);
            tokio::spawn(async move {
                let line_res = tokio::time::timeout(Duration::from_secs(10), async {
                    let mut reader = BufReader::new(&mut stream);
                    read_line_bounded(&mut reader, 512 * 1024).await
                })
                .await;
                if let Ok(Ok(Some(line))) = line_res {
                    let cmd = line.trim();
                    let ts = now_ms();
                    let reply = match cmd {
                        "STATUS" => hub.status_json().await,
                        "PING" => "PONG".to_string(),
                        "WAYBAR" | "STATUS_BAR" => {
                            let payload = hub.status_bar_payload(ts).await;
                            serde_json::to_string(&payload).unwrap_or_else(|_| "{}".to_string())
                        }
                        "POCKET" => {
                            let snap = hub.pocket_shelf.lock().await.snapshot(32);
                            serde_json::to_string(&snap).unwrap_or_else(|_| "{}".to_string())
                        }
                        "AUDIT" => {
                            let mut audit = hub.mcp_audit.lock().await;
                            let pending = audit.pending_approvals(ts);
                            let entries = audit.recent_entries(50);
                            serde_json::json!({
                                "policy": audit.policy,
                                "pending": pending,
                                "entries": entries
                            })
                            .to_string()
                        }
                        "USB_PROBE" => {
                            let usb = probe_usb_adb_devices().await;
                            let upgraded = hub.mesh.lock().await.reconcile_usb_probes(&usb);
                            serde_json::json!({
                                "ok": true,
                                "usb_devices": usb,
                                "upgraded_device_ids": upgraded
                            })
                            .to_string()
                        }
                        "TOGGLE_DND" => {
                            let mut dnd = hub.dnd_enabled.lock().await;
                            *dnd = !*dnd;
                            let new_mode = if *dnd { "dnd" } else { "off" };
                            *hub.focus_mode.lock().await = new_mode.to_string();
                            let receipt = hub.mesh.lock().await.broadcast_focus(new_mode);
                            serde_json::json!({
                                "dnd": *dnd,
                                "focus_mode": new_mode,
                                "synced_devices": receipt.synced_device_ids
                            })
                            .to_string()
                        }
                        other if other.starts_with("CLIP:") => {
                            let text = other.trim_start_matches("CLIP:").to_string();
                            let stored = hub
                                .push_clipboard_vault(text, "text/plain", "local-ipc", None, None)
                                .await;
                            match stored {
                                Some(item) => serde_json::json!({
                                    "ok": true,
                                    "id": item.id,
                                    "kind": item.kind,
                                    "sensitive": item.sensitive,
                                    "expires_at_ms": item.expires_at_ms
                                })
                                .to_string(),
                                None => "{\"ok\":false,\"error\":\"Invalid clipboard payload\"}"
                                    .to_string(),
                            }
                        }
                        other if other.starts_with("DROP:") => {
                            let raw = other.trim_start_matches("DROP:");
                            let (target, path) = match raw.split_once('|') {
                                Some((t, p)) => (t.trim(), p.trim()),
                                None => ("active", raw.trim()),
                            };
                            let mut pocket = hub.pocket_shelf.lock().await;
                            match pocket.enqueue_file(path, target, ts) {
                                Ok(item) => serde_json::json!({"ok": true, "item": item}).to_string(),
                                Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
                            }
                        }
                        other if other.starts_with("SWITCH:") => {
                            let target = other.trim_start_matches("SWITCH:").trim();
                            let mut mesh = hub.mesh.lock().await;
                            match mesh.select_active(target) {
                                Ok(dev) => serde_json::json!({"ok": true, "active_device": dev})
                                    .to_string(),
                                Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
                            }
                        }
                        other if other.starts_with("APPROVE:") => {
                            let id = other.trim_start_matches("APPROVE:").trim();
                            let mut audit = hub.mcp_audit.lock().await;
                            match audit.approve(id, ts) {
                                Ok(req) => {
                                    serde_json::json!({"ok": true, "approval": req}).to_string()
                                }
                                Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
                            }
                        }
                        other if other.starts_with("REJECT:") => {
                            let id = other.trim_start_matches("REJECT:").trim();
                            let mut audit = hub.mcp_audit.lock().await;
                            match audit.reject(id, ts) {
                                Ok(req) => {
                                    serde_json::json!({"ok": true, "approval": req}).to_string()
                                }
                                Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
                            }
                        }
                        _ => "{\"ok\":true,\"ack\":true}".to_string(),
                    };
                    let _ = stream.write_all(format!("{reply}\n").as_bytes()).await;
                }
            });
        }
    });
    Ok(())
}

/// Sends a single command to an already-running `ec0d` instance over Unix IPC.
#[cfg(unix)]
pub async fn send_ipc_command(socket_path: &Path, command: &str) -> std::io::Result<String> {
    let mut stream = UnixStream::connect(socket_path).await?;
    stream.write_all(format!("{command}\n").as_bytes()).await?;
    let mut reader = BufReader::new(&mut stream);
    let mut reply = String::new();
    reader.read_line(&mut reply).await?;
    Ok(reply.trim().to_string())
}

/// Default path for the authenticated loopback AI Agent Bridge metadata file
/// (`~/.config/ec0/agent-bridge.json`), wire-compatible with `ec0-mcp`.
pub fn default_agent_bridge_path() -> PathBuf {
    if let Ok(xdg) = std::env::var("XDG_CONFIG_HOME") {
        if !xdg.trim().is_empty() {
            return PathBuf::from(xdg).join("ec0").join("agent-bridge.json");
        }
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".to_string());
    PathBuf::from(home)
        .join(".config")
        .join("ec0")
        .join("agent-bridge.json")
}

/// Writes the loopback Agent Bridge descriptor JSON with strict POSIX `0600` permissions.
pub fn write_agent_bridge_descriptor_0600(
    path: &Path,
    port: u16,
    token: &str,
    permission_tier: &str,
) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let body = serde_json::json!({
        "host": "127.0.0.1",
        "port": port,
        "token": token,
        "permissionTier": permission_tier,
        "pid": std::process::id(),
        "daemon": "ec0d-rust"
    });
    std::fs::write(path, serde_json::to_string_pretty(&body).unwrap_or_default())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))?;
    }
    Ok(())
}

// Agent bridge server & dispatcher live in `crate::agent_bridge` (re-exported above).

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mesh::{MeshDevice, MeshDeviceType};
    use crate::usb_transport::TransportLinkKind;
    use tokio::io::AsyncReadExt;

    fn now_epoch_ms() -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }

    async fn raw_http(addr: std::net::SocketAddr, req: &str) -> String {
        let mut client = tokio::net::TcpStream::connect(addr).await.expect("connect");
        client.write_all(req.as_bytes()).await.unwrap();
        let mut buf = Vec::new();
        client.read_to_end(&mut buf).await.unwrap();
        String::from_utf8_lossy(&buf).to_string()
    }

    #[tokio::test]
    async fn webdav_enforces_auth_host_traversal_and_serves_real_files() {
        let dir = std::env::temp_dir().join(format!("ec0d-dav-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("notes.txt"), b"hello-real-webdav").unwrap();

        let token = generate_session_token_hex();
        let addr = run_loopback_webdav(0, dir.clone(), token.clone())
            .await
            .expect("bind");

        // 1. Missing Authorization -> 401
        let unauth = raw_http(addr, "GET /notes.txt HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").await;
        assert!(unauth.starts_with("HTTP/1.1 401 Unauthorized"), "{unauth}");

        // 2. DNS rebinding evil Host -> 403
        let evil_host = raw_http(
            addr,
            &format!("GET /notes.txt HTTP/1.1\r\nHost: evil.example.com\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(evil_host.starts_with("HTTP/1.1 403 Forbidden"), "{evil_host}");

        // 2b. Missing Host header (HTTP/1.0 DNS-rebinding bypass) -> 403
        let missing_host = raw_http(
            addr,
            &format!("GET /notes.txt HTTP/1.0\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(
            missing_host.starts_with("HTTP/1.1 403 Forbidden"),
            "{missing_host}"
        );

        // 3. Path traversal -> 403
        let trav = raw_http(
            addr,
            &format!("GET /../../etc/passwd HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(trav.starts_with("HTTP/1.1 403 Forbidden"), "{trav}");

        // 4. PROPFIND lists real file with exact Content-Length
        let prop = raw_http(
            addr,
            &format!("PROPFIND / HTTP/1.1\r\nHost: 127.0.0.1\r\nDepth: 1\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(prop.starts_with("HTTP/1.1 207 Multi-Status"), "{prop}");
        assert!(prop.contains("notes.txt"), "{prop}");
        let (hdrs, body) = prop.split_once("\r\n\r\n").unwrap();
        assert!(
            hdrs.contains(&format!("Content-Length: {}", body.len())),
            "Content-Length mismatch: hdrs={hdrs} actual={}",
            body.len()
        );

        // 5. GET serves exact file bytes
        let get_ok = raw_http(
            addr,
            &format!("GET /notes.txt HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(get_ok.starts_with("HTTP/1.1 200 OK"), "{get_ok}");
        assert!(get_ok.ends_with("hello-real-webdav"), "{get_ok}");

        // 6. HEAD returns Content-Length without body
        let head_ok = raw_http(
            addr,
            &format!("HEAD /notes.txt HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(head_ok.starts_with("HTTP/1.1 200 OK"), "{head_ok}");
        assert!(head_ok.contains("Content-Length: 17"), "{head_ok}");
        assert!(head_ok.ends_with("\r\n\r\n"), "{head_ok}");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn unix_ipc_round_trip_works() {
        use std::os::unix::fs::PermissionsExt;
        let hub = ContinuityHub::new();
        let sock = std::env::temp_dir().join(format!("ec0d-test-{}.sock", std::process::id()));
        run_ipc_server(&sock, Arc::clone(&hub)).await.unwrap();
        let mode = std::fs::metadata(&sock).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600, "Unix IPC socket must be owner-only 0600, got {:o}", mode);
        let pong = send_ipc_command(&sock, "PING").await.unwrap();
        assert_eq!(pong, "PONG");
        let _ = send_ipc_command(&sock, "CLIP:hello-hybrid").await.unwrap();
        let status = send_ipc_command(&sock, "STATUS").await.unwrap();
        assert!(status.contains("\"clipboard_items\":1"));
        let _ = std::fs::remove_file(&sock);
    }

    #[tokio::test]
    async fn loopback_agent_bridge_authenticates_and_handles_headless_actions() {
        let hub = ContinuityHub::new();
        let token = generate_session_token_hex();
        let addr = run_loopback_agent_bridge(
            Arc::clone(&hub),
            token.clone(),
            "Linux-Test-Host".to_string(),
            "standard".to_string(),
        )
        .await
        .expect("bind agent bridge");

        async fn call(addr: std::net::SocketAddr, req: serde_json::Value) -> serde_json::Value {
            let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
            let line = format!("{}\n", serde_json::to_string(&req).unwrap());
            s.write_all(line.as_bytes()).await.unwrap();
            let mut reader = BufReader::new(s);
            let mut out = String::new();
            reader.read_line(&mut out).await.unwrap();
            serde_json::from_str(&out).unwrap()
        }

        // 1. Bad bearer token rejected
        let bad = call(
            addr,
            serde_json::json!({"token": "wrong-token", "action": "ec0_status", "params": {}}),
        )
        .await;
        assert_eq!(bad["ok"], serde_json::json!(false));

        // 2. Push clipboard and read back
        let push = call(
            addr,
            serde_json::json!({"token": token, "action": "ec0_send_clipboard", "params": {"text": "headless-rust-clip"}}),
        )
        .await;
        assert_eq!(push["ok"], serde_json::json!(true));

        let clip = call(
            addr,
            serde_json::json!({"token": token, "action": "ec0_get_clipboard", "params": {}}),
        )
        .await;
        assert_eq!(clip["ok"], serde_json::json!(true));
        assert_eq!(clip["data"]["latest"], serde_json::json!("headless-rust-clip"));

        // 3. Toggle focus mode
        let focus = call(
            addr,
            serde_json::json!({"token": token, "action": "ec0_set_focus_mode", "params": {"mode": "work"}}),
        )
        .await;
        assert_eq!(focus["ok"], serde_json::json!(true));
        assert_eq!(focus["data"]["dnd"], serde_json::json!(true));
    }

    #[test]
    fn resolve_ipc_socket_path_falls_back_when_runtime_dir_exceeds_sun_len() {
        let short_path = resolve_ipc_socket_path("/run/user/1000");
        assert_eq!(short_path, PathBuf::from("/run/user/1000/ec0d.sock"));

        let long_runtime = format!("/tmp/{}", "a".repeat(120));
        let fallback = resolve_ipc_socket_path(&long_runtime);
        assert!(
            fallback.as_os_str().len() <= 100,
            "Fallback socket path must fit inside SUN_LEN: {:?}",
            fallback
        );
        assert!(fallback.ends_with("ec0d.sock"));
    }

    #[tokio::test]
    async fn webdav_status_bar_endpoint_requires_auth_and_reflects_live_hub_state() {
        let dir = std::env::temp_dir().join(format!("ec0d-bar-dav-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let hub = ContinuityHub::new();
        {
            let mut mesh = hub.mesh.lock().await;
            mesh.upsert_device(MeshDevice {
                device_id: "pixel-9".into(),
                alias: "Pixel 9 Pro".into(),
                device_type: MeshDeviceType::Phone,
                online: true,
                battery_pct: 88,
                charging: true,
                signal_dbm: Some(-54),
                transport: TransportLinkKind::UsbAdbBoost,
                usb_serial: Some("38091FDH200ABC".into()),
                usb_forward_port: Some(18443),
                lan_wifi_online: true,
                relay_online: false,
                capabilities: vec!["clip".into(), "webcam".into()],
                focus_mode: "off".into(),
                last_seen_ms: now_epoch_ms(),
            });
        }
        {
            let mut router = hub.notifications.lock().await;
            router.ingest(
                ec0_protocol::RelayedNotification {
                    id: "notif-1".into(),
                    app_package: "com.google.android.apps.messaging".into(),
                    app_name: "Messages".into(),
                    thread_key: "Alice".into(),
                    title: "Alice".into(),
                    body: "Your login code is 482-910".into(),
                    timestamp_ms: now_epoch_ms(),
                    can_reply: true,
                    otp_code: None,
                    avatar_sha256: None,
                    has_inline_image: false,
                    actions: vec![],
                    source_device: "pixel-9".into(),
                    dismissed: false,
                    read: false,
                },
                "off",
            );
        }

        let token = generate_session_token_hex();
        let addr = run_loopback_webdav_with_hub(0, dir.clone(), token.clone(), Some(Arc::clone(&hub)))
            .await
            .expect("bind");

        let unauth = raw_http(
            addr,
            "GET /_ec0/status-bar.json HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
        )
        .await;
        assert!(unauth.starts_with("HTTP/1.1 401 Unauthorized"), "{unauth}");

        let evil = raw_http(
            addr,
            &format!("GET /_ec0/status-bar.json HTTP/1.1\r\nHost: attacker.tld\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(evil.starts_with("HTTP/1.1 403 Forbidden"), "{evil}");

        let ok = raw_http(
            addr,
            &format!("GET /_ec0/status-bar.json HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer {token}\r\n\r\n"),
        )
        .await;
        assert!(ok.starts_with("HTTP/1.1 200 OK"), "{ok}");
        let (_, body) = ok.split_once("\r\n\r\n").unwrap();
        let payload: serde_json::Value = serde_json::from_str(body).unwrap();
        assert_eq!(payload["percentage"], serde_json::json!(88));
        assert_eq!(payload["metrics"]["active_device"], serde_json::json!("Pixel 9 Pro"));
        assert_eq!(payload["metrics"]["unread_notifications"], serde_json::json!(1));
        assert_eq!(payload["metrics"]["transport"], serde_json::json!("usb_adb_boost"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn unix_ipc_supports_waybar_pocket_mesh_switch_and_mcp_approval_commands() {
        let hub = ContinuityHub::new();
        {
            let mut mesh = hub.mesh.lock().await;
            mesh.upsert_device(MeshDevice {
                device_id: "phone-1".into(),
                alias: "Pixel 9".into(),
                device_type: MeshDeviceType::Phone,
                online: true,
                battery_pct: 74,
                charging: false,
                signal_dbm: Some(-61),
                transport: TransportLinkKind::LanWifiPq,
                usb_serial: None,
                usb_forward_port: None,
                lan_wifi_online: true,
                relay_online: false,
                capabilities: vec!["clip".into()],
                focus_mode: "off".into(),
                last_seen_ms: now_epoch_ms(),
            });
            mesh.upsert_device(MeshDevice {
                device_id: "tab-1".into(),
                alias: "Galaxy Tab S9".into(),
                device_type: MeshDeviceType::Tablet,
                online: true,
                battery_pct: 92,
                charging: false,
                signal_dbm: Some(-52),
                transport: TransportLinkKind::LanWifiPq,
                usb_serial: None,
                usb_forward_port: None,
                lan_wifi_online: true,
                relay_online: false,
                capabilities: vec!["clip".into(), "sidecar".into()],
                focus_mode: "off".into(),
                last_seen_ms: now_epoch_ms(),
            });
        }

        let sock = std::env::temp_dir().join(format!("ec0d-ipc-pro-{}.sock", std::process::id()));
        run_ipc_server(&sock, Arc::clone(&hub)).await.unwrap();

        let waybar = send_ipc_command(&sock, "WAYBAR").await.unwrap();
        let wb_json: serde_json::Value = serde_json::from_str(&waybar).unwrap();
        assert_eq!(wb_json["percentage"], serde_json::json!(74));

        // Switch active target by alias
        let switched = send_ipc_command(&sock, "SWITCH:Galaxy Tab S9").await.unwrap();
        let sw_json: serde_json::Value = serde_json::from_str(&switched).unwrap();
        assert_eq!(sw_json["ok"], serde_json::json!(true));
        assert_eq!(sw_json["active_device"]["device_id"], serde_json::json!("tab-1"));

        // Enqueue a real file into Pocket Shelf
        let drop_file = std::env::temp_dir().join(format!("ec0d-drop-{}.txt", std::process::id()));
        std::fs::write(&drop_file, b"pocket-shelf-e2e-payload").unwrap();
        let drop_resp = send_ipc_command(&sock, &format!("DROP:tab-1|{}", drop_file.display()))
            .await
            .unwrap();
        let drop_json: serde_json::Value = serde_json::from_str(&drop_resp).unwrap();
        assert_eq!(drop_json["ok"], serde_json::json!(true));
        assert_eq!(drop_json["item"]["target_device"], serde_json::json!("tab-1"));

        let pocket = send_ipc_command(&sock, "POCKET").await.unwrap();
        let pocket_json: serde_json::Value = serde_json::from_str(&pocket).unwrap();
        assert_eq!(pocket_json["queued_count"], serde_json::json!(1));

        // Create a pending MCP approval and approve it via Unix IPC
        let approval_id = {
            let mut audit = hub.mcp_audit.lock().await;
            let req = audit.create_confirmation_request(
                "ec0_send_clipboard",
                &serde_json::json!({"text": "hello"}),
                now_epoch_ms(),
            );
            req.approval_id
        };
        let approve_resp = send_ipc_command(&sock, &format!("APPROVE:{approval_id}"))
            .await
            .unwrap();
        let approve_json: serde_json::Value = serde_json::from_str(&approve_resp).unwrap();
        assert_eq!(approve_json["ok"], serde_json::json!(true));
        assert_eq!(approve_json["approval"]["status"], serde_json::json!("approved"));

        let audit_resp = send_ipc_command(&sock, "AUDIT").await.unwrap();
        let audit_json: serde_json::Value = serde_json::from_str(&audit_resp).unwrap();
        assert!(audit_json["entries"].is_array());

        let _ = std::fs::remove_file(&drop_file);
        let _ = std::fs::remove_file(&sock);
    }

    #[tokio::test]
    async fn agent_bridge_end_to_end_covers_all_ten_features_and_approval_gating() {
        let hub = ContinuityHub::new();
        let token = generate_session_token_hex();
        let addr = run_loopback_agent_bridge(
            Arc::clone(&hub),
            token.clone(),
            "Arch-Hyprland-Host".to_string(),
            "full_control".to_string(),
        )
        .await
        .expect("bind bridge");

        async fn call(
            addr: std::net::SocketAddr,
            token: &str,
            action: &str,
            params: serde_json::Value,
        ) -> serde_json::Value {
            let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
            let req = serde_json::json!({ "token": token, "action": action, "params": params });
            s.write_all(format!("{}\n", serde_json::to_string(&req).unwrap()).as_bytes())
                .await
                .unwrap();
            let mut reader = BufReader::new(s);
            let mut out = String::new();
            reader.read_line(&mut out).await.unwrap();
            serde_json::from_str(&out).unwrap()
        }

        // Feature 9: Mesh device register + Ctrl+K fuzzy search + quick switch + Focus broadcast
        let reg1 = call(
            addr,
            &token,
            "ec0_mesh_switch",
            serde_json::json!({
                "action": "register",
                "device_id": "oppo-cph",
                "alias": "OPPO CPH2733",
                "device_type": "phone",
                "online": true,
                "battery_pct": 81,
                "signal_dbm": -58,
                "usb_serial": "OPPO123456"
            }),
        )
        .await;
        assert_eq!(reg1["ok"], serde_json::json!(true), "{reg1}");

        let reg2 = call(
            addr,
            &token,
            "ec0_mesh_switch",
            serde_json::json!({
                "action": "register",
                "device_id": "tab-pro",
                "alias": "Lenovo Tab Pro",
                "device_type": "tablet",
                "online": true,
                "battery_pct": 65,
                "signal_dbm": -64
            }),
        )
        .await;
        assert_eq!(reg2["ok"], serde_json::json!(true), "{reg2}");

        let fuzzy = call(
            addr,
            &token,
            "ec0_mesh_switch",
            serde_json::json!({ "action": "search", "query": "ltp" }),
        )
        .await;
        assert_eq!(fuzzy["ok"], serde_json::json!(true));
        assert_eq!(fuzzy["data"]["matches"][0]["device_id"], serde_json::json!("tab-pro"));

        let sw = call(
            addr,
            &token,
            "ec0_mesh_switch",
            serde_json::json!({ "action": "select", "target": "tab-pro" }),
        )
        .await;
        assert_eq!(sw["ok"], serde_json::json!(true));
        assert_eq!(sw["data"]["activeDevice"]["device_id"], serde_json::json!("tab-pro"));

        let focus_bcast = call(
            addr,
            &token,
            "ec0_set_focus_mode",
            serde_json::json!({ "mode": "meeting" }),
        )
        .await;
        assert_eq!(focus_bcast["ok"], serde_json::json!(true));
        assert_eq!(
            focus_bcast["data"]["meshBroadcast"]["synced_device_ids"]
                .as_array()
                .unwrap()
                .len(),
            2
        );

        // Feature 1: Clipboard Vault push (regular + sensitive) + pin + search
        let c1 = call(
            addr,
            &token,
            "ec0_send_clipboard",
            serde_json::json!({ "text": "https://ec0.dev/docs" }),
        )
        .await;
        assert_eq!(c1["ok"], serde_json::json!(true), "{c1}");
        let clip_id = c1["data"]["id"].as_u64().unwrap();

        let pin = call(
            addr,
            &token,
            "ec0_clipboard_vault",
            serde_json::json!({ "action": "pin", "id": clip_id }),
        )
        .await;
        assert_eq!(pin["ok"], serde_json::json!(true), "{pin}");

        let secret_push = call(
            addr,
            &token,
            "ec0_send_clipboard",
            serde_json::json!({ "text": "ghp_1234567890abcdefghijklmnop1234567890" }),
        )
        .await;
        assert_eq!(secret_push["ok"], serde_json::json!(true));
        assert_eq!(secret_push["data"]["sensitive"], serde_json::json!(true));

        let search = call(
            addr,
            &token,
            "ec0_clipboard_vault",
            serde_json::json!({ "action": "search", "query": "ghp_" }),
        )
        .await;
        assert_eq!(search["ok"], serde_json::json!(true));
        // Sensitive items must never be oracle-searchable by secret substring
        assert_eq!(search["data"]["items"].as_array().unwrap().len(), 0);

        // Feature 2: Pocket Shelf enqueue + pseudo-FS rejection + list
        let tmp_doc = std::env::temp_dir().join(format!("ec0-e2e-shelf-{}.bin", std::process::id()));
        std::fs::write(&tmp_doc, b"0123456789abcdef").unwrap();
        let enqueue = call(
            addr,
            &token,
            "ec0_pocket_shelf",
            serde_json::json!({
                "action": "enqueue",
                "file_path": tmp_doc.to_string_lossy(),
                "target": "tab-pro"
            }),
        )
        .await;
        assert_eq!(enqueue["ok"], serde_json::json!(true), "{enqueue}");
        assert_eq!(enqueue["data"]["item"]["target_device"], serde_json::json!("tab-pro"));

        let bad_drop = call(
            addr,
            &token,
            "ec0_pocket_shelf",
            serde_json::json!({ "action": "enqueue", "file_path": "/proc/self/environ" }),
        )
        .await;
        assert_eq!(bad_drop["ok"], serde_json::json!(false));

        // Feature 3: Live Status Bar payload
        let bar = call(addr, &token, "ec0_get_status_bar", serde_json::json!({})).await;
        assert_eq!(bar["ok"], serde_json::json!(true), "{bar}");
        assert_eq!(bar["data"]["metrics"]["pocket_active_transfers"], serde_json::json!(1));
        assert_eq!(bar["data"]["metrics"]["active_device"], serde_json::json!("Lenovo Tab Pro"));

        // Feature 4: Document OCR blocks pseudo-FS cleanly
        let ocr_bad = call(
            addr,
            &token,
            "ec0_ocr_document",
            serde_json::json!({ "image_path": "/proc/cpuinfo", "lang": "eng" }),
        )
        .await;
        assert_eq!(ocr_bad["ok"], serde_json::json!(false));

        // Feature 5: Bidirectional Tab Handoff with YouTube reading position
        let handoff = call(
            addr,
            &token,
            "ec0_handoff_url",
            serde_json::json!({
                "url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "title": "Demo Talk",
                "media_position_sec": 185,
                "scroll_pct": 42.0
            }),
        )
        .await;
        assert_eq!(handoff["ok"], serde_json::json!(true), "{handoff}");
        let resume_url = handoff["data"]["resumeUrl"].as_str().unwrap();
        assert!(resume_url.contains("t=185s"), "{resume_url}");

        // Feature 6: Smart Notification Routing + Thread Grouping + Inline Quick Action
        let rule = call(
            addr,
            &token,
            "ec0_notification_rule",
            serde_json::json!({
                "action": "set",
                "package_name": "com.whatsapp",
                "muted": false,
                "allow_during_focus": true,
                "auto_extract_otp": true,
                "priority": "high"
            }),
        )
        .await;
        assert_eq!(rule["ok"], serde_json::json!(true), "{rule}");

        {
            let focus = hub.focus_mode.lock().await.clone();
            let mut router = hub.notifications.lock().await;
            let disp = router.ingest(
                ec0_protocol::RelayedNotification {
                    id: "wa-99".into(),
                    app_package: "com.whatsapp".into(),
                    app_name: "WhatsApp".into(),
                    thread_key: "Team".into(),
                    title: "Team".into(),
                    body: "Security code: 913-402".into(),
                    timestamp_ms: now_epoch_ms(),
                    can_reply: true,
                    otp_code: None,
                    avatar_sha256: None,
                    has_inline_image: false,
                    actions: vec![],
                    source_device: "oppo-cph".into(),
                    dismissed: false,
                    read: false,
                },
                &focus,
            );
            assert_eq!(disp, ec0_protocol::RouteDisposition::Delivered);
        }

        let threads = call(
            addr,
            &token,
            "ec0_list_notifications",
            serde_json::json!({ "grouped": true }),
        )
        .await;
        assert_eq!(threads["ok"], serde_json::json!(true), "{threads}");
        assert_eq!(threads["data"]["threads"][0]["latest_otp"], serde_json::json!("913402"));

        let act = call(
            addr,
            &token,
            "ec0_notification_action",
            serde_json::json!({
                "notification_id": "wa-99",
                "action": "mark_read"
            }),
        )
        .await;
        assert_eq!(act["ok"], serde_json::json!(true), "{act}");
        assert_eq!(hub.notifications.lock().await.unread_count(), 0);

        // Feature 7: Webcam Studio Controls + Front-Lens Torch Interlock
        let cam_torch = call(
            addr,
            &token,
            "ec0_camera_control",
            serde_json::json!({ "action": "flash_on" }),
        )
        .await;
        assert_eq!(cam_torch["data"]["studioState"]["torch"], serde_json::json!(true), "{cam_torch}");

        let cam_front = call(
            addr,
            &token,
            "ec0_camera_control",
            serde_json::json!({ "action": "studio_patch", "lens": "front", "portrait_blur_pct": 65, "zoom_x100": 200 }),
        )
        .await;
        assert_eq!(cam_front["ok"], serde_json::json!(true), "{cam_front}");
        assert_eq!(cam_front["data"]["studioState"]["torch"], serde_json::json!(false));
        assert_eq!(cam_front["data"]["studioState"]["portrait_blur_pct"], serde_json::json!(65));

        // Feature 8: USB Transport Stream Link Selector (with USB device active + auto-boost enabled)
        let _ = call(
            addr,
            &token,
            "ec0_mesh_switch",
            serde_json::json!({ "action": "select", "target": "oppo-cph" }),
        )
        .await;
        let _ = call(
            addr,
            &token,
            "ec0_usb_transport",
            serde_json::json!({ "action": "set_auto_boost", "enabled": true }),
        )
        .await;
        let usb_sel = call(
            addr,
            &token,
            "ec0_usb_transport",
            serde_json::json!({ "action": "select_stream", "stream": "sidecar" }),
        )
        .await;
        assert_eq!(usb_sel["ok"], serde_json::json!(true), "{usb_sel}");
        assert_eq!(usb_sel["data"]["selected"], serde_json::json!("usb_adb_boost"));

        // Feature 10: Auditable MCP Activity Feed + Single-Use Argument-Bound Approval Gating
        let set_pol = call(
            addr,
            &token,
            "ec0_mcp_audit",
            serde_json::json!({
                "action": "set_policy",
                "enabled": true,
                "desktop_notifications": false,
                "tools": ["ec0_send_clipboard"]
            }),
        )
        .await;
        assert_eq!(set_pol["ok"], serde_json::json!(true), "{set_pol}");

        // Calling gated tool without approval_id returns approvalRequired + approvalId
        let gated = call(
            addr,
            &token,
            "ec0_send_clipboard",
            serde_json::json!({ "text": "approved-message" }),
        )
        .await;
        assert_eq!(gated["ok"], serde_json::json!(false));
        assert_eq!(gated["approvalRequired"], serde_json::json!(true), "{gated}");
        let aid = gated["approvalId"].as_str().unwrap().to_string();

        // Approve the request
        let approved = call(
            addr,
            &token,
            "ec0_mcp_audit",
            serde_json::json!({ "action": "approve", "approval_id": aid }),
        )
        .await;
        assert_eq!(approved["ok"], serde_json::json!(true), "{approved}");

        // Attempting to reuse approval_id with DIFFERENT arguments MUST FAIL
        let swapped = call(
            addr,
            &token,
            "ec0_send_clipboard",
            serde_json::json!({ "text": "tampered-evil-payload", "approval_id": aid }),
        )
        .await;
        assert_eq!(swapped["ok"], serde_json::json!(false), "{swapped}");

        // Calling with the exact approved arguments succeeds
        let ok_after = call(
            addr,
            &token,
            "ec0_send_clipboard",
            serde_json::json!({ "text": "approved-message", "approval_id": aid }),
        )
        .await;
        assert_eq!(ok_after["ok"], serde_json::json!(true), "{ok_after}");

        // Replaying the same single-use approval_id again MUST FAIL
        let replay = call(
            addr,
            &token,
            "ec0_send_clipboard",
            serde_json::json!({ "text": "approved-message", "approval_id": aid }),
        )
        .await;
        assert_eq!(replay["ok"], serde_json::json!(false), "{replay}");

        // Audit feed captured entries and never leaked the earlier ghp_ secret
        let audit_list = call(
            addr,
            &token,
            "ec0_mcp_audit",
            serde_json::json!({ "action": "list", "limit": 100 }),
        )
        .await;
        assert_eq!(audit_list["ok"], serde_json::json!(true), "{audit_list}");
        let audit_str = serde_json::to_string(&audit_list["data"]["entries"]).unwrap();
        assert!(!audit_str.contains("ghp_1234567890"), "Audit log leaked secret!");

        let _ = std::fs::remove_file(&tmp_doc);
    }
}
