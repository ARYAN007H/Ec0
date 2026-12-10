use ec0_engine::ipc::{default_ipc_socket_path, send_ipc_command, IpcCommand, IpcResponse};
use ec0_engine::linux::{install_linux_integrations, Ec0CliCommand, LinuxCapabilities};
use ec0_engine::ContinuityHub;
use ec0_ui::Ec0AppUi;
use std::path::PathBuf;
use std::sync::Arc;

struct DesktopApp { ui: Ec0AppUi }

impl eframe::App for DesktopApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.ui.render(ctx);
    }
}

fn store_dir() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".into());
    PathBuf::from(home).join(".config/ec0")
}

fn spawn_ipc_listener(hub: Arc<ContinuityHub>) {
    #[cfg(unix)]
    {
        use std::io::{BufRead, BufReader, Write};
        use std::os::unix::net::UnixListener;
        let sock = default_ipc_socket_path();
        let _ = std::fs::remove_file(&sock);
        if let Ok(listener) = UnixListener::bind(&sock) {
            std::thread::spawn(move || {
                for stream in listener.incoming().flatten() {
                    let mut reader = BufReader::new(&stream);
                    let mut line = String::new();
                    if reader.read_line(&mut line).is_ok() {
                        if let Ok(cmd) = serde_json::from_str::<IpcCommand>(&line) {
                            let msg = match cmd.cmd.as_str() {
                                "show_window" => { hub.set_window_visible(true); "window_shown" }
                                "hide_window" => { hub.set_window_visible(false); "window_hidden" }
                                "sync_clipboard" => { hub.push_clipboard_text("Synced via CLI/Dock", "Linux Desktop"); "clipboard_synced" }
                                "open_command_palette" => { hub.set_window_visible(true); hub.set_command_palette_open(true); "palette_opened" }
                                "toggle_focus" => { hub.toggle_focus_mode(); "focus_toggled" }
                                "open_uri" => {
                                    if let Some(uri) = cmd.arg {
                                        if uri.contains("command-palette") {
                                            hub.set_window_visible(true);
                                            hub.set_command_palette_open(true);
                                        } else if uri.contains("mount-phone") {
                                            hub.toggle_webdav_mount();
                                        } else if uri.contains("toggle-focus") {
                                            hub.toggle_focus_mode();
                                        }
                                    }
                                    "uri_handled"
                                }
                                _ => "ok",
                            };
                            let resp = IpcResponse { ok: true, message: msg.into() };
                            let mut w = &stream;
                            let _ = writeln!(w, "{}", serde_json::to_string(&resp).unwrap_or_default());
                        }
                    }
                }
            });
        }
    }
}

fn print_help() {
    println!(
        "ec0 1.0.0 (Pure Rust Linux Continuity Suite)\n\
         Usage: ec0 [OPTION | URI]\n\n\
         Options:\n\
         \x20 --tray, --background   Start invisibly in background / system tray\n\
         \x20 --daemon               Run headless continuity daemon (no GUI)\n\
         \x20 --show                 Wake existing ec0 window via Unix IPC\n\
         \x20 --hide                 Hide ec0 window to tray\n\
         \x20 --sync-clipboard       Push current clipboard to paired phone\n\
         \x20 --ring-phone           Ring paired Android phone\n\
         \x20 --send <FILES...>      Send files over ML-KEM-768 encrypted bulk plane\n\
         \x20 ec0://...              Handle deep-link action or pairing URI\n\
         \x20 --help                 Show this help message"
    );
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let cmd = Ec0CliCommand::parse(std::env::args().skip(1));
    let sock = default_ipc_socket_path();

    match cmd {
        Ec0CliCommand::PrintHelp => { print_help(); return Ok(()); }
        Ec0CliCommand::ShowWindow => {
            if send_ipc_command(&sock, &IpcCommand { cmd: "show_window".into(), arg: None }).is_some() { return Ok(()); }
        }
        Ec0CliCommand::HideWindow => {
            let _ = send_ipc_command(&sock, &IpcCommand { cmd: "hide_window".into(), arg: None });
            return Ok(());
        }
        Ec0CliCommand::SyncClipboard => {
            let _ = send_ipc_command(&sock, &IpcCommand { cmd: "sync_clipboard".into(), arg: None });
            return Ok(());
        }
        Ec0CliCommand::RingPhone => {
            let _ = send_ipc_command(&sock, &IpcCommand { cmd: "ring_phone".into(), arg: None });
            return Ok(());
        }
        Ec0CliCommand::OpenUri(uri) => {
            if send_ipc_command(&sock, &IpcCommand { cmd: "open_uri".into(), arg: Some(uri) }).is_some() { return Ok(()); }
        }
        Ec0CliCommand::LaunchGui => {
            if send_ipc_command(&sock, &IpcCommand { cmd: "show_window".into(), arg: None }).is_some() { return Ok(()); }
        }
        Ec0CliCommand::LaunchTray => {
            if send_ipc_command(&sock, &IpcCommand { cmd: "ping".into(), arg: None }).is_some() { return Ok(()); }
        }
        Ec0CliCommand::SendFiles(files) => {
            let joined = files.iter().map(|p| p.display().to_string()).collect::<Vec<_>>().join(",");
            if send_ipc_command(&sock, &IpcCommand { cmd: "send_files".into(), arg: Some(joined) }).is_some() { return Ok(()); }
        }
        Ec0CliCommand::RunDaemon => {
            let hub = ContinuityHub::new("Linux Workstation", store_dir());
            spawn_ipc_listener(hub.clone());
            let caps = LinuxCapabilities::probe();
            println!(
                "ec0d pure-rust daemon online (id={}, session={}, uinput={}, scrcpy={})",
                hub.identity.device_id, caps.display_session, caps.has_uinput, caps.has_scrcpy
            );
            let rt = tokio::runtime::Builder::new_multi_thread().enable_all().build()?;
            rt.block_on(async { let _ = tokio::signal::ctrl_c().await; });
            return Ok(());
        }
    }

    let hub = ContinuityHub::new("Linux Workstation", store_dir());
    spawn_ipc_listener(hub.clone());

    if let (Ok(home), Ok(exe)) = (std::env::var("HOME"), std::env::current_exe()) {
        if let Some(exe_str) = exe.to_str() {
            let _ = install_linux_integrations(std::path::Path::new(&home), exe_str, true);
        }
    }

    let native_options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("ec0 — Android to Linux Continuity")
            .with_inner_size([1040.0, 680.0])
            .with_min_inner_size([720.0, 500.0]),
        ..Default::default()
    };

    eframe::run_native(
        "ec0",
        native_options,
        Box::new(move |_cc| Ok(Box::new(DesktopApp { ui: Ec0AppUi::new(hub, false) }))),
    )?;
    Ok(())
}
