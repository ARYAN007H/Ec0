//! Tokio-powered native Linux background engine for `ec0d`:
//! - Real authenticated, Host-validated loopback WebDAV server (`127.0.0.1`) serving
//!   files inside a strictly path-guarded VFS root (`~/Ec0-Phone-Root` or `--vfs-root`)
//! - Single-instance Unix Domain Socket IPC (`PING`, `STATUS`, `TOGGLE_DND`, `CLIP:...`)
//! - Thread-safe `ContinuityHub` clipboard shelf and Focus/DND state

use ec0_protocol::{vfs_is_inside_root, ClipboardEntry, ClipboardShelf, WireEnvelope};
use rand::rngs::OsRng;
use rand::RngCore;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::sync::Mutex;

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

impl Default for DaemonConfig {
    fn default() -> Self {
        let runtime_dir =
            std::env::var("XDG_RUNTIME_DIR").unwrap_or_else(|_| "/tmp".to_string());
        let home_dir = std::env::var("HOME").unwrap_or_else(|_| "/tmp".to_string());
        Self {
            webdav_port: 53320,
            vfs_root: PathBuf::from(&home_dir).join("Ec0-Phone-Root"),
            ipc_socket_path: PathBuf::from(&runtime_dir).join("ec0d.sock"),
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
fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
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
    if bytes.is_empty() || bytes.len() % 4 != 0 {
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
    for chunk in bytes.chunks_exact(4) {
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
    pub dnd_enabled: Mutex<bool>,
    pub last_envelope: Mutex<Option<WireEnvelope>>,
}

impl ContinuityHub {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            shelf: Mutex::new(ClipboardShelf::new(20)),
            dnd_enabled: Mutex::new(false),
            last_envelope: Mutex::new(None),
        })
    }

    pub async fn push_clipboard(&self, text: String, origin: String, sensitive: bool) {
        let mut shelf = self.shelf.lock().await;
        shelf.push(ClipboardEntry {
            text,
            origin_device: origin,
            timestamp_ms: now_ms(),
            sensitive,
        });
    }

    pub async fn status_json(&self) -> String {
        let shelf_len = self.shelf.lock().await.len();
        let dnd = *self.dnd_enabled.lock().await;
        format!(
            "{{\"engine\":\"ec0d-rust\",\"webdav\":\"authenticated-loopback\",\"clipboard_items\":{shelf_len},\"dnd\":{dnd}}}"
        )
    }
}

fn now_ms() -> u64 {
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
            tokio::spawn(async move {
                let _ = handle_webdav_conn(&mut stream, &root, &tok).await;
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
async fn read_line_bounded<R: AsyncRead + Unpin>(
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
) -> std::io::Result<()> {
    let parsed_headers = tokio::time::timeout(Duration::from_secs(10), async {
        let mut reader = BufReader::new(&mut *stream);
        let Some(req_line) = read_line_bounded(&mut reader, 4096).await? else {
            return Ok::<Option<(String, String, Option<String>, Option<String>, String)>, std::io::Error>(None);
        };
        let mut parts = req_line.trim().split_whitespace();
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
                    let reply = match cmd {
                        "STATUS" => hub.status_json().await,
                        "PING" => "PONG".to_string(),
                        "TOGGLE_DND" => {
                            let mut dnd = hub.dnd_enabled.lock().await;
                            *dnd = !*dnd;
                            format!("{{\"dnd\":{}}}", *dnd)
                        }
                        other if other.starts_with("CLIP:") => {
                            let text = other.trim_start_matches("CLIP:").to_string();
                            hub.push_clipboard(text, "local-ipc".to_string(), false).await;
                            "{\"ok\":true}".to_string()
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

async fn handle_agent_bridge_line(
    raw_line: &str,
    hub: &ContinuityHub,
    expected_token: &str,
    device_name: &str,
    permission_tier: &str,
) -> serde_json::Value {
    let Ok(req) = serde_json::from_str::<serde_json::Value>(raw_line) else {
        return serde_json::json!({"ok": false, "error": "Malformed JSON request"});
    };
    let supplied_token = req.get("token").and_then(|v| v.as_str()).unwrap_or("");
    if !constant_time_eq(supplied_token.as_bytes(), expected_token.as_bytes()) {
        return serde_json::json!({"ok": false, "error": "Unauthorized bearer token"});
    }
    let action = req.get("action").and_then(|v| v.as_str()).unwrap_or("");
    let params = req
        .get("params")
        .cloned()
        .unwrap_or_else(|| serde_json::json!({}));

    match action {
        "ec0_get_status" | "ec0_status" => {
            let clip_len = hub.shelf.lock().await.len();
            let dnd = *hub.dnd_enabled.lock().await;
            serde_json::json!({
                "ok": true,
                "data": {
                    "engine": "ec0d-rust-headless",
                    "deviceName": device_name,
                    "permissionTier": permission_tier,
                    "clipboardCount": clip_len,
                    "focusMode": if dnd { "dnd" } else { "off" },
                    "connectedDevices": 0
                }
            })
        }
        "ec0_list_devices" => serde_json::json!({
            "ok": true,
            "data": {
                "devices": [],
                "daemonMode": "headless",
                "hint": "Open ec0 desktop for live Android WebSocket pairing or control local ec0d shelf/focus."
            }
        }),
        "ec0_get_clipboard" => {
            let shelf = hub.shelf.lock().await;
            let entries: Vec<serde_json::Value> = shelf
                .items()
                .iter()
                .map(|e| {
                    serde_json::json!({
                        "text": if e.sensitive { "[REDACTED_SENSITIVE]" } else { e.text.as_str() },
                        "origin": e.origin_device,
                        "timestampMs": e.timestamp_ms,
                        "sensitive": e.sensitive
                    })
                })
                .collect();
            let latest = shelf
                .latest()
                .map(|e| if e.sensitive { "[REDACTED_SENSITIVE]" } else { e.text.as_str() })
                .unwrap_or("");
            serde_json::json!({
                "ok": true,
                "data": {
                    "latest": latest,
                    "items": entries
                }
            })
        }
        "ec0_send_clipboard" => {
            let text = params.get("text").and_then(|v| v.as_str()).unwrap_or("");
            if text.is_empty() || text.len() > 262_144 {
                return serde_json::json!({"ok": false, "error": "Clipboard text must be 1..262144 bytes"});
            }
            let sensitive = params
                .get("sensitive")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            hub.push_clipboard(text.to_string(), "mcp-agent".to_string(), sensitive)
                .await;
            serde_json::json!({
                "ok": true,
                "data": {
                    "stored": true,
                    "bytes": text.len(),
                    "sensitive": sensitive
                }
            })
        }
        "ec0_set_focus_mode" => {
            let mode = params.get("mode").and_then(|v| v.as_str()).unwrap_or("off");
            if !matches!(mode, "off" | "dnd" | "work" | "meeting") {
                return serde_json::json!({"ok": false, "error": format!("Invalid focus mode '{mode}'")});
            }
            let mut dnd = hub.dnd_enabled.lock().await;
            *dnd = mode != "off";
            serde_json::json!({
                "ok": true,
                "data": {
                    "mode": mode,
                    "dnd": *dnd
                }
            })
        }
        "ec0_get_focus_mode" => {
            let dnd = *hub.dnd_enabled.lock().await;
            serde_json::json!({
                "ok": true,
                "data": {
                    "mode": if dnd { "dnd" } else { "off" },
                    "dnd": dnd
                }
            })
        }
        "ec0_list_notifications" => serde_json::json!({
            "ok": true,
            "data": { "notifications": [] }
        }),
        "ec0_get_diagnostics" => serde_json::json!({
            "ok": true,
            "data": {
                "daemon": "ec0d-rust",
                "webdav": "authenticated-loopback",
                "agentBridge": "authenticated-loopback",
                "permissionTier": permission_tier
            }
        }),
        other => serde_json::json!({
            "ok": false,
            "error": format!("Action '{other}' requires an active paired Android session in ec0 desktop.")
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;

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
}
