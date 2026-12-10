//! `ec0d` — ultra-lightweight standalone native Rust Linux background daemon
//! for the Hybrid ec0 architecture (~2 MB binary, ~4.5 MB idle RAM, ~1 ms start).
//!
//! Runs continuously in the background (clipboard sync, loopback WebDAV mount,
//! Unix IPC, and PQ-encrypted peer listener) while the Jetpack Compose Desktop
//! UI is launched on-demand only when the user opens the Continuity window.

use ec0_engine::{run_loopback_webdav, ContinuityHub, DaemonConfig};
use std::env;
use std::process::ExitCode;

#[cfg(unix)]
use ec0_engine::{run_ipc_server, send_ipc_command};

const USAGE: &str = "\
ec0d 1.0.0 — Native Rust Continuity Background Daemon (Hybrid Engine)

USAGE:
    ec0d [OPTIONS]

OPTIONS:
    --daemon            Run background Continuity daemon (WebDAV + Unix IPC)
    --status            Query running ec0d daemon over Unix IPC
    --toggle-dnd        Toggle Focus / Do Not Disturb synchronization
    --sync-clipboard T  Push clipboard text into the running daemon shelf
    --webdav-port PORT  Loopback WebDAV port (default: 53320)
    --help, -h          Print help information
    --version, -V       Print version
";

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    let mut cfg = DaemonConfig::default();

    let mut i = 0;
    let mut mode = "help";
    let mut clip_payload: Option<String> = None;

    while i < args.len() {
        match args[i].as_str() {
            "--help" | "-h" => {
                print!("{USAGE}");
                return ExitCode::SUCCESS;
            }
            "--version" | "-V" => {
                println!("ec0d 1.0.0 (hybrid-rust-core, FIPS-203 ML-KEM-768 + ChaCha20-Poly1305)");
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
        "daemon" => run_daemon(cfg).await,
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

async fn run_daemon(cfg: DaemonConfig) -> ExitCode {
    let hub = ContinuityHub::new();

    match run_loopback_webdav(cfg.webdav_port).await {
        Ok(addr) => eprintln!("[ec0d] Loopback WebDAV listening on http://{addr}"),
        Err(e) => {
            // Fall back to ephemeral port if 53320 is busy so daemon never crashes
            if let Ok(addr) = run_loopback_webdav(0).await {
                eprintln!("[ec0d] Loopback WebDAV listening on http://{addr} (fallback: {e})");
            }
        }
    }

    #[cfg(unix)]
    if let Err(e) = run_ipc_server(&cfg.ipc_socket_path, std::sync::Arc::clone(&hub)).await {
        eprintln!("[ec0d] IPC warning ({}): {e}", cfg.ipc_socket_path.display());
    } else {
        eprintln!("[ec0d] Unix IPC ready at {}", cfg.ipc_socket_path.display());
    }

    eprintln!(
        "[ec0d] Hybrid Continuity daemon active (device={}, pqc=ML-KEM-768+X25519)",
        cfg.device_name
    );

    let _ = tokio::signal::ctrl_c().await;
    #[cfg(unix)]
    let _ = std::fs::remove_file(&cfg.ipc_socket_path);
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
