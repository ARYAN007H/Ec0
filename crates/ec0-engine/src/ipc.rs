use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IpcCommand {
    pub cmd: String,
    #[serde(default)]
    pub arg: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IpcResponse {
    pub ok: bool,
    pub message: String,
}

pub fn default_ipc_socket_path() -> PathBuf {
    let base = std::env::var("XDG_RUNTIME_DIR")
        .or_else(|_| std::env::var("TMPDIR"))
        .unwrap_or_else(|_| "/tmp".into());
    PathBuf::from(base).join("ec0-continuity.sock")
}

#[cfg(unix)]
pub fn send_ipc_command(sock_path: &Path, command: &IpcCommand) -> Option<IpcResponse> {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    let mut stream = UnixStream::connect(sock_path).ok()?;
    let payload = serde_json::to_vec(command).ok()?;
    stream.write_all(&payload).ok()?;
    stream.write_all(b"\n").ok()?;
    let _ = stream.shutdown(std::net::Shutdown::Write);
    let mut resp_buf = String::new();
    stream.read_to_string(&mut resp_buf).ok()?;
    serde_json::from_str(&resp_buf).ok()
}

#[cfg(not(unix))]
pub fn send_ipc_command(_sock_path: &Path, _command: &IpcCommand) -> Option<IpcResponse> { None }
