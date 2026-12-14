//! `ec0d` — lightweight standalone native Rust Linux background daemon
//! for the Hybrid ec0 architecture (~600 KB binary, ~3 MB idle RAM, ~1 ms CLI start).
//!
//! Responsibilities:
//!  - Authenticated, Host-validated loopback WebDAV server (`127.0.0.1`) serving the
//!    path-guarded VFS directory (`--vfs-root`, default `~/Ec0-Phone-Root`) and
//!    authenticated `/_ec0/status-bar.json` for Waybar / Noctalia / Hyprpanel.
//!  - Single-instance Unix Domain Socket IPC (`STATUS`, `WAYBAR`, `TOGGLE_DND`, `CLIP:...`,
//!    `DROP:...`, `POCKET`, `SWITCH:...`, `USB_PROBE`, `AUDIT`, `APPROVE:...`, `REJECT:...`).
//!  - Authenticated loopback AI Agent Bridge (`ec0-mcp`) with clipboard vault auto-expiry,
//!    multi-device mesh routing, webcam studio state, notification quick actions, and
//!    auditable per-tool confirmation prompts.

use ec0_engine::{
    default_agent_bridge_path, generate_session_token_hex, run_loopback_agent_bridge,
    run_loopback_webdav_with_hub, write_agent_bridge_descriptor_0600, ContinuityHub, DaemonConfig,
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
    --waybar                Output single-line Waybar / Noctalia / Hyprpanel JSON status pill
    --toggle-dnd            Toggle Focus / Do Not Disturb synchronization across mesh
    --sync-clipboard [T]    Push T (or current Linux clipboard if omitted) into the daemon vault
    --pocket-drop FILE      Enqueue an absolute local file into the Pocket Shelf drop queue
    --pocket-status         Query Pocket Shelf active transfer queue JSON
    --switch-device TARGET  Switch active mesh device by device ID or alias
    --usb-probe             Probe connected USB ADB devices and upgrade high-bandwidth transports
    --audit                 Show recent MCP AI agent audit log and pending approval requests
    --approve ID            Approve a pending MCP confirmation request by approval ID
    --reject ID             Reject a pending MCP confirmation request by approval ID
    --require-confirmation  Enable per-tool confirmation prompts for sensitive MCP calls in --daemon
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
    let mut payload_arg: Option<String> = None;
    let mut agent_tier = "standard".to_string();
    let mut agent_bridge_file = default_agent_bridge_path();
    let mut require_confirmation = false;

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
            "--waybar" => mode = "waybar",
            "--toggle-dnd" => mode = "toggle-dnd",
            "--pocket-status" => mode = "pocket-status",
            "--usb-probe" => mode = "usb-probe",
            "--audit" => mode = "audit",
            "--require-confirmation" => require_confirmation = true,
            "--webdav-port" => {
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --webdav-port requires a numeric port value (0-65535)");
                    return ExitCode::from(2);
                };
                match val.parse::<u16>() {
                    Ok(port) => cfg.webdav_port = port,
                    Err(_) => {
                        eprintln!("Error: invalid --webdav-port value '{val}' (expected 0-65535)");
                        return ExitCode::from(2);
                    }
                }
                i += 1;
            }
            "--vfs-root" => {
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --vfs-root requires a directory path");
                    return ExitCode::from(2);
                };
                cfg.vfs_root = PathBuf::from(val);
                i += 1;
            }
            "--agent-tier" => {
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --agent-tier requires read_only, standard, or full_control");
                    return ExitCode::from(2);
                };
                if !matches!(val.as_str(), "read_only" | "standard" | "full_control") {
                    eprintln!(
                        "Error: invalid --agent-tier '{val}' (expected read_only, standard, or full_control)"
                    );
                    return ExitCode::from(2);
                }
                agent_tier = val.clone();
                i += 1;
            }
            "--agent-bridge-file" => {
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --agent-bridge-file requires a file path");
                    return ExitCode::from(2);
                };
                agent_bridge_file = PathBuf::from(val);
                i += 1;
            }
            "--sync-clipboard" => {
                mode = "clip";
                if let Some(val) = args.get(i + 1).filter(|v| !v.starts_with("--")) {
                    payload_arg = Some(val.clone());
                    i += 1;
                }
            }
            "--pocket-drop" => {
                mode = "pocket-drop";
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --pocket-drop requires an absolute file path");
                    return ExitCode::from(2);
                };
                payload_arg = Some(val.clone());
                i += 1;
            }
            "--switch-device" => {
                mode = "switch-device";
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --switch-device requires a device ID or alias");
                    return ExitCode::from(2);
                };
                payload_arg = Some(val.clone());
                i += 1;
            }
            "--approve" => {
                mode = "approve";
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --approve requires an approval ID");
                    return ExitCode::from(2);
                };
                payload_arg = Some(val.clone());
                i += 1;
            }
            "--reject" => {
                mode = "reject";
                let Some(val) = args.get(i + 1) else {
                    eprintln!("Error: --reject requires an approval ID");
                    return ExitCode::from(2);
                };
                payload_arg = Some(val.clone());
                i += 1;
            }
            other => {
                eprintln!("Unknown option: {other}\n\n{USAGE}");
                return ExitCode::from(2);
            }
        }
        i += 1;
    }

    match mode {
        "daemon" => run_daemon(cfg, agent_tier, agent_bridge_file, require_confirmation).await,
        "status" => send_cli_cmd(&cfg, "STATUS").await,
        "waybar" => send_cli_cmd(&cfg, "WAYBAR").await,
        "toggle-dnd" => send_cli_cmd(&cfg, "TOGGLE_DND").await,
        "pocket-status" => send_cli_cmd(&cfg, "POCKET").await,
        "usb-probe" => send_cli_cmd(&cfg, "USB_PROBE").await,
        "audit" => send_cli_cmd(&cfg, "AUDIT").await,
        "clip" => {
            let text = match payload_arg {
                Some(t) if !t.is_empty() => t,
                _ => match read_system_clipboard_text() {
                    Some(t) if !t.is_empty() => t,
                    _ => {
                        eprintln!("Error: clipboard is empty or wl-paste/xclip/xsel is unavailable; pass text explicitly via --sync-clipboard <TEXT>");
                        return ExitCode::from(2);
                    }
                },
            };
            send_cli_cmd(&cfg, &format!("CLIP:{text}")).await
        }
        "pocket-drop" => {
            let path = payload_arg.unwrap_or_default();
            send_cli_cmd(&cfg, &format!("DROP:{path}")).await
        }
        "switch-device" => {
            let target = payload_arg.unwrap_or_default();
            send_cli_cmd(&cfg, &format!("SWITCH:{target}")).await
        }
        "approve" => {
            let id = payload_arg.unwrap_or_default();
            send_cli_cmd(&cfg, &format!("APPROVE:{id}")).await
        }
        "reject" => {
            let id = payload_arg.unwrap_or_default();
            send_cli_cmd(&cfg, &format!("REJECT:{id}")).await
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

async fn run_daemon(
    cfg: DaemonConfig,
    agent_tier: String,
    agent_bridge_file: PathBuf,
    require_confirmation: bool,
) -> ExitCode {
    let hub = ContinuityHub::new();
    if require_confirmation {
        hub.mcp_audit.lock().await.policy.enabled = true;
    }
    let _maintenance_task = hub.spawn_background_maintenance();

    let token = generate_session_token_hex();
    if let Err(e) = write_token_file_0600(&cfg.token_file_path, &token) {
        eprintln!(
            "[ec0d] Warning: could not persist WebDAV token at {}: {e}",
            cfg.token_file_path.display()
        );
    }

    match run_loopback_webdav_with_hub(
        cfg.webdav_port,
        cfg.vfs_root.clone(),
        token.clone(),
        Some(std::sync::Arc::clone(&hub)),
    )
    .await
    {
        Ok(addr) => eprintln!(
            "[ec0d] Authenticated loopback WebDAV + status-bar listening on http://{addr} (root={})",
            cfg.vfs_root.display()
        ),
        Err(e) => {
            if let Ok(addr) = run_loopback_webdav_with_hub(
                0,
                cfg.vfs_root.clone(),
                token,
                Some(std::sync::Arc::clone(&hub)),
            )
            .await
            {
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
                    "[ec0d] Authenticated loopback Agent Bridge listening on {addr} (tier={agent_tier}, confirm={require_confirmation})"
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

fn read_system_clipboard_text() -> Option<String> {
    let candidates: &[(&str, &[&str])] = &[
        ("wl-paste", &["--no-newline"]),
        ("xclip", &["-o", "-selection", "clipboard"]),
        ("xsel", &["--clipboard", "--output"]),
    ];
    for (bin, args) in candidates {
        let Ok(out) = std::process::Command::new(bin)
            .args(*args)
            .stdin(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .output()
        else {
            continue;
        };
        if out.status.success() {
            if let Ok(text) = String::from_utf8(out.stdout) {
                let cleaned = text.replace(['\r', '\n'], " ");
                if !cleaned.trim().is_empty() {
                    return Some(cleaned);
                }
            }
        }
    }
    None
}
