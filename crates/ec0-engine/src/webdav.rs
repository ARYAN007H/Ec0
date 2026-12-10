use ec0_protocol::sanitize_vfs_path;
use std::net::SocketAddr;
use std::path::PathBuf;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::task::JoinHandle;

pub struct LoopbackWebDavHandle {
    pub addr: SocketAddr,
    task: JoinHandle<()>,
}

impl LoopbackWebDavHandle {
    pub fn url(&self) -> String { format!("http://127.0.0.1:{}/", self.addr.port()) }
    pub fn stop(self) { self.task.abort(); }
}

pub async fn start_loopback_webdav(root_dir: PathBuf) -> std::io::Result<LoopbackWebDavHandle> {
    std::fs::create_dir_all(&root_dir)?;
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let addr = listener.local_addr()?;

    let task = tokio::spawn(async move {
        while let Ok((mut stream, _)) = listener.accept().await {
            let root = root_dir.clone();
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let Ok(n) = stream.read(&mut buf).await else { return };
                if n == 0 { return; }
                let req = String::from_utf8_lossy(&buf[..n]);
                let first_line = req.lines().next().unwrap_or("");
                let mut parts = first_line.split_whitespace();
                let method = parts.next().unwrap_or("GET");
                let raw_path = parts.next().unwrap_or("/");

                let safe_path = match sanitize_vfs_path(&root, raw_path) {
                    Ok(p) => p,
                    Err(_) => {
                        let _ = stream.write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n").await;
                        return;
                    }
                };

                match method {
                    "OPTIONS" => {
                        let resp = "HTTP/1.1 200 OK\r\nDAV: 1, 2\r\nAllow: OPTIONS, GET, HEAD, PROPFIND\r\nContent-Length: 0\r\n\r\n";
                        let _ = stream.write_all(resp.as_bytes()).await;
                    }
                    "PROPFIND" => {
                        let mut xml = String::from(r#"<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">"#);
                        if safe_path.is_dir() {
                            if let Ok(entries) = std::fs::read_dir(&safe_path) {
                                for entry in entries.flatten() {
                                    let name = entry.file_name().to_string_lossy().to_string();
                                    let is_dir = entry.path().is_dir();
                                    let len = entry.metadata().map(|m| m.len()).unwrap_or(0);
                                    let rtype = if is_dir { "<D:collection/>" } else { "" };
                                    xml.push_str(&format!(
                                        "<D:response><D:href>/{name}</D:href><D:propstat><D:prop><D:resourcetype>{rtype}</D:resourcetype><D:getcontentlength>{len}</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
                                    ));
                                }
                            }
                        }
                        xml.push_str("</D:multistatus>");
                        let header = format!(
                            "HTTP/1.1 207 Multi-Status\r\nContent-Type: application/xml; charset=utf-8\r\nContent-Length: {}\r\n\r\n",
                            xml.len()
                        );
                        let _ = stream.write_all(header.as_bytes()).await;
                        let _ = stream.write_all(xml.as_bytes()).await;
                    }
                    "GET" | "HEAD" => {
                        if safe_path.is_file() {
                            if let Ok(bytes) = tokio::fs::read(&safe_path).await {
                                let header = format!(
                                    "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\n\r\n",
                                    bytes.len()
                                );
                                let _ = stream.write_all(header.as_bytes()).await;
                                if method == "GET" {
                                    let _ = stream.write_all(&bytes).await;
                                }
                                return;
                            }
                        }
                        let _ = stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n").await;
                    }
                    _ => {
                        let _ = stream.write_all(b"HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n").await;
                    }
                }
            });
        }
    });

    Ok(LoopbackWebDavHandle { addr, task })
}
