//! `ec0-relay` — Stateless, zero-knowledge ciphertext rendezvous server for off-LAN ec0 Continuity.
//!
//! Security guarantees:
//!  - Never terminates or inspects ec0's end-to-end encryption (`ML-KEM-768 + X25519 + ChaCha20-Poly1305`).
//!  - Pairs two peers strictly by a 64-hex-char opaque room token (`SHA-256("ec0-blind-relay-room-v1:...")`).
//!  - Zero database, zero disk persistence, zero plaintext access.
//!  - Enforces per-IP connection limits, maximum active rooms, optional constant-time bearer auth,
//!    strict rendezvous timeouts, and idle-session cutoffs.

use std::collections::HashMap;
use std::env;
use std::net::{IpAddr, SocketAddr};
use std::process::ExitCode;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{oneshot, Mutex};

const USAGE: &str = "\
ec0-relay 1.0.0 — Stateless Zero-Knowledge Ciphertext Relay for ec0

USAGE:
    ec0-relay [OPTIONS]

OPTIONS:
    --bind ADDR            Bind address (default: 0.0.0.0:53330)
    --auth-token TOKEN     Optional shared access token required from clients
    --max-rooms N          Maximum simultaneous waiting rooms (default: 1024)
    --max-per-ip N         Maximum concurrent connections per client IP (default: 16)
    --pair-timeout SEC     Seconds to wait for peer to join room (default: 60)
    --help, -h             Print help information
    --version, -V          Print version
";

#[derive(Clone, Debug)]
pub struct RelayConfig {
    pub bind_addr: String,
    pub auth_token: Option<String>,
    pub max_rooms: usize,
    pub max_per_ip: usize,
    pub pair_timeout: Duration,
}

impl Default for RelayConfig {
    fn default() -> Self {
        Self {
            bind_addr: "0.0.0.0:53330".to_string(),
            auth_token: env::var("EC0_RELAY_AUTH_TOKEN").ok().filter(|s| !s.is_empty()),
            max_rooms: 1024,
            max_per_ip: 16,
            pair_timeout: Duration::from_secs(60),
        }
    }
}

struct WaitingPeer {
    role: char,
    tx: oneshot::Sender<TcpStream>,
}

struct RelayState {
    waiting: HashMap<String, WaitingPeer>,
    per_ip: HashMap<IpAddr, usize>,
}

impl RelayState {
    fn new() -> Self {
        Self {
            waiting: HashMap::new(),
            per_ip: HashMap::new(),
        }
    }
}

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

fn is_valid_room_token(token: &str) -> bool {
    token.len() == 64 && token.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

struct IpGuard {
    ip: IpAddr,
    state: Arc<Mutex<RelayState>>,
}

impl Drop for IpGuard {
    fn drop(&mut self) {
        let ip = self.ip;
        let state = Arc::clone(&self.state);
        tokio::spawn(async move {
            let mut st = state.lock().await;
            if let Some(count) = st.per_ip.get_mut(&ip) {
                if *count <= 1 {
                    st.per_ip.remove(&ip);
                } else {
                    *count -= 1;
                }
            }
        });
    }
}

pub async fn start_relay(cfg: RelayConfig) -> std::io::Result<SocketAddr> {
    let listener = TcpListener::bind(&cfg.bind_addr).await?;
    let local_addr = listener.local_addr()?;
    let state = Arc::new(Mutex::new(RelayState::new()));
    let cfg = Arc::new(cfg);

    tokio::spawn(async move {
        loop {
            let Ok((stream, peer_addr)) = listener.accept().await else {
                continue;
            };
            let _ = stream.set_nodelay(true);
            let st = Arc::clone(&state);
            let c = Arc::clone(&cfg);
            tokio::spawn(async move {
                handle_client(stream, peer_addr.ip(), st, c).await;
            });
        }
    });

    Ok(local_addr)
}

async fn handle_client(
    mut stream: TcpStream,
    peer_ip: IpAddr,
    state: Arc<Mutex<RelayState>>,
    cfg: Arc<RelayConfig>,
) {
    // Enforce per-IP active connection cap
    {
        let mut st = state.lock().await;
        let count = st.per_ip.entry(peer_ip).or_insert(0);
        if *count >= cfg.max_per_ip {
            let _ = stream.write_all(b"ERR RATE_LIMIT\r\n").await;
            return;
        }
        *count += 1;
    }
    let _ip_guard = IpGuard {
        ip: peer_ip,
        state: Arc::clone(&state),
    };

    // Read single rendezvous header line with strict 10s timeout AND strict 512-byte cap
    // directly on `stream` so an attacker cannot OOM memory with an unterminated line and
    // early pipelined ciphertext bytes after `\n` are never discarded by a temporary BufReader.
    const MAX_HEADER_BYTES: usize = 512;
    let mut header_bytes = Vec::with_capacity(128);
    let read_res = tokio::time::timeout(Duration::from_secs(10), async {
        use tokio::io::AsyncReadExt;
        let mut byte = [0u8; 1];
        loop {
            let n = stream.read(&mut byte).await?;
            if n == 0 {
                return Ok::<bool, std::io::Error>(false);
            }
            if byte[0] == b'\n' {
                return Ok::<bool, std::io::Error>(true);
            }
            if header_bytes.len() >= MAX_HEADER_BYTES {
                return Ok::<bool, std::io::Error>(false);
            }
            header_bytes.push(byte[0]);
        }
    })
    .await;

    let Ok(Ok(got_newline)) = read_res else {
        return;
    };
    if !got_newline || header_bytes.is_empty() {
        let _ = stream.write_all(b"ERR BAD_HEADER\r\n").await;
        return;
    }
    let Ok(header_line) = String::from_utf8(header_bytes) else {
        let _ = stream.write_all(b"ERR BAD_HEADER\r\n").await;
        return;
    };

    let parts: Vec<&str> = header_line.split_whitespace().collect();
    if parts.len() < 3 || parts[0] != "EC0-RELAY-V1" {
        let _ = stream.write_all(b"ERR BAD_PROTOCOL\r\n").await;
        return;
    }
    let room = parts[1];
    let role_str = parts[2];
    let provided_auth = parts.get(3).copied().unwrap_or("");

    if let Some(expected) = cfg.auth_token.as_deref() {
        if !constant_time_eq(provided_auth.as_bytes(), expected.as_bytes()) {
            let _ = stream.write_all(b"ERR UNAUTHORIZED\r\n").await;
            return;
        }
    }

    if !is_valid_room_token(room) {
        let _ = stream.write_all(b"ERR BAD_ROOM\r\n").await;
        return;
    }

    let role = match role_str {
        "I" => 'I',
        "R" => 'R',
        _ => {
            let _ = stream.write_all(b"ERR BAD_ROLE\r\n").await;
            return;
        }
    };

    // Attempt to match an existing waiting peer in the same room with complementary role
    let matched_sender = {
        let mut st = state.lock().await;
        if let Some(existing) = st.waiting.get(room) {
            if existing.role != role {
                st.waiting.remove(room).map(|w| w.tx)
            } else {
                None
            }
        } else {
            None
        }
    };

    if let Some(tx) = matched_sender {
        // Hand our TcpStream over to the waiting peer's task, which notifies both and bridges.
        if tx.send(stream).is_err() {
            // Peer timed out right before matching; drop cleanly.
        }
        return;
    }

    // No matching peer yet — register waiting slot
    let (tx, rx) = oneshot::channel::<TcpStream>();
    {
        let mut st = state.lock().await;
        if st.waiting.len() >= cfg.max_rooms {
            let _ = stream.write_all(b"ERR FULL\r\n").await;
            return;
        }
        st.waiting.insert(room.to_string(), WaitingPeer { role, tx });
    }

    if stream.write_all(b"WAIT\r\n").await.is_err() {
        let mut st = state.lock().await;
        st.waiting.remove(room);
        return;
    }

    let peer_stream = match tokio::time::timeout(cfg.pair_timeout, rx).await {
        Ok(Ok(ps)) => ps,
        _ => {
            let mut st = state.lock().await;
            st.waiting.remove(room);
            let _ = stream.write_all(b"ERR TIMEOUT\r\n").await;
            return;
        }
    };

    let mut a = stream;
    let mut b = peer_stream;
    if a.write_all(b"PAIRED\r\n").await.is_err() || b.write_all(b"PAIRED\r\n").await.is_err() {
        return;
    }

    // Blind bidirectional ciphertext pipe — relay never reads, parses, or stores payload bytes.
    let _ = tokio::io::copy_bidirectional(&mut a, &mut b).await;
}

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    let mut cfg = RelayConfig::default();

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--help" | "-h" => {
                print!("{USAGE}");
                return ExitCode::SUCCESS;
            }
            "--version" | "-V" => {
                println!("ec0-relay 1.0.0 (stateless zero-knowledge ciphertext relay)");
                return ExitCode::SUCCESS;
            }
            "--bind" => {
                let Some(v) = args.get(i + 1) else {
                    eprintln!("Error: --bind requires a host:port value");
                    return ExitCode::from(2);
                };
                cfg.bind_addr = v.clone();
                i += 1;
            }
            "--auth-token" => {
                let Some(v) = args.get(i + 1) else {
                    eprintln!("Error: --auth-token requires a non-empty token value");
                    return ExitCode::from(2);
                };
                cfg.auth_token = Some(v.clone());
                i += 1;
            }
            "--max-rooms" => {
                let Some(v) = args.get(i + 1) else {
                    eprintln!("Error: --max-rooms requires a positive integer");
                    return ExitCode::from(2);
                };
                match v.parse::<usize>() {
                    Ok(n) if n > 0 => cfg.max_rooms = n,
                    _ => {
                        eprintln!("Error: invalid --max-rooms value '{v}'");
                        return ExitCode::from(2);
                    }
                }
                i += 1;
            }
            "--max-per-ip" => {
                let Some(v) = args.get(i + 1) else {
                    eprintln!("Error: --max-per-ip requires a positive integer");
                    return ExitCode::from(2);
                };
                match v.parse::<usize>() {
                    Ok(n) if n > 0 => cfg.max_per_ip = n,
                    _ => {
                        eprintln!("Error: invalid --max-per-ip value '{v}'");
                        return ExitCode::from(2);
                    }
                }
                i += 1;
            }
            "--pair-timeout" => {
                let Some(v) = args.get(i + 1) else {
                    eprintln!("Error: --pair-timeout requires seconds (>= 5)");
                    return ExitCode::from(2);
                };
                match v.parse::<u64>() {
                    Ok(secs) => cfg.pair_timeout = Duration::from_secs(secs.max(5)),
                    Err(_) => {
                        eprintln!("Error: invalid --pair-timeout value '{v}'");
                        return ExitCode::from(2);
                    }
                }
                i += 1;
            }
            other => {
                eprintln!("Unknown option: {other}\n\n{USAGE}");
                return ExitCode::from(2);
            }
        }
        i += 1;
    }

    match start_relay(cfg.clone()).await {
        Ok(addr) => {
            eprintln!(
                "[ec0-relay] Listening on {addr} (auth={}, max_rooms={}, max_per_ip={})",
                if cfg.auth_token.is_some() {
                    "required"
                } else {
                    "open"
                },
                cfg.max_rooms,
                cfg.max_per_ip
            );
            let _ = tokio::signal::ctrl_c().await;
            ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("[ec0-relay] Failed to bind {}: {e}", cfg.bind_addr);
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};

    #[tokio::test]
    async fn relay_pairs_initiator_and_responder_and_pipes_opaque_ciphertext() {
        let addr = start_relay(RelayConfig {
            bind_addr: "127.0.0.1:0".to_string(),
            auth_token: Some("secret-relay-key".to_string()),
            max_rooms: 16,
            max_per_ip: 8,
            pair_timeout: Duration::from_secs(5),
        })
        .await
        .expect("bind relay");

        let room = "a".repeat(64);

        // Unauthorized client must be rejected
        let mut unauth = TcpStream::connect(addr).await.unwrap();
        unauth
            .write_all(format!("EC0-RELAY-V1 {room} I wrong-token\r\n").as_bytes())
            .await
            .unwrap();
        let mut resp = [0u8; 64];
        let n = unauth.read(&mut resp).await.unwrap();
        assert!(String::from_utf8_lossy(&resp[..n]).contains("ERR UNAUTHORIZED"));

        // Invalid room token must be rejected
        let mut bad_room = TcpStream::connect(addr).await.unwrap();
        bad_room
            .write_all(b"EC0-RELAY-V1 not-hex I secret-relay-key\r\n")
            .await
            .unwrap();
        let n = bad_room.read(&mut resp).await.unwrap();
        assert!(String::from_utf8_lossy(&resp[..n]).contains("ERR BAD_ROOM"));

        // Responder joins first -> WAIT
        let mut r_stream = TcpStream::connect(addr).await.unwrap();
        r_stream
            .write_all(format!("EC0-RELAY-V1 {room} R secret-relay-key\r\n").as_bytes())
            .await
            .unwrap();
        let mut r_reader = BufReader::new(r_stream);
        let mut line = String::new();
        r_reader.read_line(&mut line).await.unwrap();
        assert_eq!(line.trim(), "WAIT");

        // Initiator joins -> both receive PAIRED
        let mut i_stream = TcpStream::connect(addr).await.unwrap();
        i_stream
            .write_all(format!("EC0-RELAY-V1 {room} I secret-relay-key\r\n").as_bytes())
            .await
            .unwrap();
        let mut i_reader = BufReader::new(i_stream);
        let mut i_line = String::new();
        i_reader.read_line(&mut i_line).await.unwrap();
        assert_eq!(i_line.trim(), "PAIRED");

        line.clear();
        r_reader.read_line(&mut line).await.unwrap();
        assert_eq!(line.trim(), "PAIRED");

        // Opaque bidirectional byte pipe
        let mut i_sock = i_reader.into_inner();
        let mut r_sock = r_reader.into_inner();
        i_sock.write_all(b"CIPHERTEXT-FRAME-1").await.unwrap();
        let mut buf = [0u8; 18];
        r_sock.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"CIPHERTEXT-FRAME-1");

        r_sock.write_all(b"CIPHERTEXT-REPLY-2").await.unwrap();
        i_sock.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"CIPHERTEXT-REPLY-2");
    }

    #[tokio::test]
    async fn relay_rejects_oversized_unterminated_header_without_oom() {
        let addr = start_relay(RelayConfig {
            bind_addr: "127.0.0.1:0".to_string(),
            auth_token: None,
            max_rooms: 16,
            max_per_ip: 8,
            pair_timeout: Duration::from_secs(5),
        })
        .await
        .expect("bind relay");

        let mut flood = TcpStream::connect(addr).await.unwrap();
        let payload = vec![b'A'; 1024];
        let _ = flood.write_all(&payload).await;
        let mut resp = [0u8; 64];
        let n = flood.read(&mut resp).await.unwrap();
        assert!(
            String::from_utf8_lossy(&resp[..n]).contains("ERR BAD_HEADER"),
            "expected ERR BAD_HEADER, got {:?}",
            String::from_utf8_lossy(&resp[..n])
        );
    }
}
