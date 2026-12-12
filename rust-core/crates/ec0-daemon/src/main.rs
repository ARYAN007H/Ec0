//! `ec0d` — lightweight standalone native Rust Linux background daemon
//! for the Hybrid ec0 architecture (~600 KB binary, ~3 MB idle RAM, ~1 ms CLI start).
//!
//! Responsibilities:
//!  - Authenticated, Host-validated loopback WebDAV server (`127.0.0.1`) serving the
//!    path-guarded VFS directory (`--vfs-root`, default `~/Ec0-Phone-Root`).
//!  - Single-instance Unix Domain Socket IPC (`STATUS`, `TOGGLE_DND`, `CLIP:...`) for
//!    instant CLI/tray/desktop signaling while the Compose GUI stays closed until needed.
//!
//! Note: End-to-end encrypted LAN peer WebSocket/PQ sessions (`ML-KEM-768 + X25519`)
//! run through `Ec0Server` accelerated via `libec0_core.so`.

use ec0_engine::{
    default_agent_bridge_path, generate_session_token_hex, run_loopback_agent_bridge,
    run_loopback_webdav, write_agent_bridge_descriptor_0600, ContinuityHub, DaemonConfig,
};
use std::env;
use std::path::PathBuf;
use std::process::ExitCode;

#[cfg(unix)]
use ec0_engine::{run_ipc_server, send_ipc_command};

const USAGE: &str = "\
ec0d 1.0.0 — Native Rust Continuity Background Daemon (Hybrid Engine)

USAGE:
    ec0d [OPTIONS]

OPTIONS:
    --daemon                Run authenticated loopback WebDAV + Unix IPC + MCP Agent Bridge
    --status                Query running ec0d daemon over Unix IPC
    --toggle-dnd            Toggle Focus / Do Not Disturb synchronization
    --sync-clipboard T      Push clipboard text into the running daemon shelf
    --webdav-port PORT      Loopback WebDAV port (default: 53320, 0 for ephemeral)
    --vfs-root DIR          Directory served via authenticated WebDAV (default: ~/Ec0-Phone-Root)
    --agent-tier TIER       Headless MCP bridge tier: read_only|standard|full_control (default: standard)
    --agent-bridge-file P   Override ~/.config/ec0/agent-bridge.json descriptor path
    --help, -h              Print help information
    --version, -V           Print version
";

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    let mut cfg = DaemonConfig::default();

    let mut i = 0;
    let mut mode = "help";
    let mut clip_payload: Option<String> = None;
    let mut agent_tier = "standard".to_string();
    let mut agent_bridge_file = default_agent_bridge_path();

    while i < args.len() {
        match args[i].as_str() {
            "--help" | "-h" => {
                print!("{USAGE}");
                return ExitCode::SUCCESS;
            }
            "--version" | "-V" => {
                println!("ec0d 1.0.0 (hybrid-rust-core, authenticated loopback WebDAV + Unix IPC + MCP Agent Bridge)");
                return ExitCode::SUCCESS;
            }
            "--daemon" => mode = "daemon",
            "--status" => mode = "status",
            "--toggle-dnd" => mode = "toggle-dnd",
            "--webdav-port" => {
                if let Some(val) = args.get(i + 1) {
                    if let Ok(port) = val.parse::<u16>() {
                        cfg.webdav_port = port;
                    }
                    i += 1;
                }
            }
            "--vfs-root" => {
                if let Some(val) = args.get(i + 1) {
                    cfg.vfs_root = PathBuf::from(val);
                    i += 1;
                }
            }
            "--agent-tier" => {
                if let Some(val) = args.get(i + 1) {
                    if matches!(val.as_str(), "read_only" | "standard" | "full_control") {
                        agent_tier = val.clone();
                    }
                    i += 1;
                }
            }
            "--agent-bridge-file" => {
                if let Some(val) = args.get(i + 1) {
                    agent_bridge_file = PathBuf::from(val);
                    i += 1;
                }
            }
            "--sync-clipboard" => {
                mode = "clip";
                if let Some(val) = args.get(i + 1) {
                    clip_payload = Some(val.clone());
                    i += 1;
                }
            }
            _ => {}
        }
        i += 1;
    }

    match mode {
        "daemon" => run_daemon(cfg, agent_tier, agent_bridge_file).await,
        "status" => send_cli_cmd(&cfg, "STATUS").await,
        "toggle-dnd" => send_cli_cmd(&cfg, "TOGGLE_DND").await,
        "clip" => {
            let text = clip_payload.unwrap_or_default();
            send_cli_cmd(&cfg, &format!("CLIP:{text}")).await
        }
        _ => {
            print!("{USAGE}");
            ExitCode::SUCCESS
        }
    }
}

fn write_token_file_0600(path: &std::path::Path, token: &str) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    std::fs::write(path, token)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))?;
    }
    Ok(())
}

async fn run_daemon(cfg: DaemonConfig, agent_tier: String, agent_bridge_file: PathBuf) -> ExitCode {
    let hub = ContinuityHub::new();
    let token = generate_session_token_hex();
    if let Err(e) = write_token_file_0600(&cfg.token_file_path, &token) {
        eprintln!(
            "[ec0d] Warning: could not persist WebDAV token at {}: {e}",
            cfg.token_file_path.display()
        );
    }

    match run_loopback_webdav(cfg.webdav_port, cfg.vfs_root.clone(), token.clone()).await {
        Ok(addr) => eprintln!(
            "[ec0d] Authenticated loopback WebDAV listening on http://{addr} (root={})",
            cfg.vfs_root.display()
        ),
        Err(e) => {
            if let Ok(addr) = run_loopback_webdav(0, cfg.vfs_root.clone(), token).await {
                eprintln!(
                    "[ec0d] Authenticated loopback WebDAV listening on http://{addr} (fallback: {e})"
                );
            }
        }
    }

    let agent_token = generate_session_token_hex();
    let mut wrote_agent_descriptor = false;
    match run_loopback_agent_bridge(
        std::sync::Arc::clone(&hub),
        agent_token.clone(),
        cfg.device_name.clone(),
        agent_tier.clone(),
    )
    .await
    {
        Ok(addr) => {
            if let Err(e) = write_agent_bridge_descriptor_0600(
                &agent_bridge_file,
                addr.port(),
                &agent_token,
                &agent_tier,
            ) {
                eprintln!(
                    "[ec0d] Warning: could not write Agent Bridge descriptor at {}: {e}",
                    agent_bridge_file.display()
                );
            } else {
                wrote_agent_descriptor = true;
                eprintln!(
                    "[ec0d] Authenticated loopback Agent Bridge listening on {addr} (tier={agent_tier})"
                );
            }
        }
        Err(e) => eprintln!("[ec0d] Agent Bridge warning: {e}"),
    }

    #[cfg(unix)]
    if let Err(e) = run_ipc_server(&cfg.ipc_socket_path, std::sync::Arc::clone(&hub)).await {
        eprintln!("[ec0d] IPC warning ({}): {e}", cfg.ipc_socket_path.display());
    } else {
        eprintln!("[ec0d] Unix IPC ready at {}", cfg.ipc_socket_path.display());
    }

    eprintln!("[ec0d] Hybrid daemon active (device={})", cfg.device_name);

    let _ = tokio::signal::ctrl_c().await;
    #[cfg(unix)]
    {
        let _ = std::fs::remove_file(&cfg.ipc_socket_path);
        let _ = std::fs::remove_file(&cfg.token_file_path);
    }
    if wrote_agent_descriptor {
        let _ = std::fs::remove_file(&agent_bridge_file);
    }
    ExitCode::SUCCESS
}

async fn send_cli_cmd(cfg: &DaemonConfig, cmd: &str) -> ExitCode {
    #[cfg(unix)]
    match send_ipc_command(&cfg.ipc_socket_path, cmd).await {
        Ok(reply) => {
            println!("{reply}");
            ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("ec0d not running at {}: {e}", cfg.ipc_socket_path.display());
            ExitCode::FAILURE
        }
    }
    #[cfg(not(unix))]
    {
        let _ = (cfg, cmd);
        ExitCode::FAILURE
    }
}
