use std::path::{Path, PathBuf};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum LinuxIntegrationError {
    #[error("Unsafe executable path rejected: {0}")]
    UnsafeExecPath(String),
    #[error("IO error: {0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Ec0CliCommand {
    LaunchGui,
    LaunchTray,
    RunDaemon,
    ShowWindow,
    HideWindow,
    SyncClipboard,
    RingPhone,
    SendFiles(Vec<PathBuf>),
    OpenUri(String),
    PrintHelp,
}

impl Ec0CliCommand {
    pub fn parse<I, S>(args: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let mut iter = args.into_iter().map(|s| s.as_ref().to_string());
        let first = match iter.next() {
            Some(v) => v,
            None => return Self::LaunchGui,
        };
        match first.as_str() {
            "--tray" | "--background" => Self::LaunchTray,
            "--daemon" => Self::RunDaemon,
            "--show" => Self::ShowWindow,
            "--hide" => Self::HideWindow,
            "--sync-clipboard" => Self::SyncClipboard,
            "--ring-phone" => Self::RingPhone,
            "--send" => Self::SendFiles(iter.map(PathBuf::from).collect()),
            "-h" | "--help" => Self::PrintHelp,
            uri if uri.starts_with("ec0://") || uri.starts_with("ec0pair://") => {
                Self::OpenUri(uri.to_string())
            }
            _ => Self::LaunchGui,
        }
    }
}

pub fn validate_exec_path(exec_path: &str) -> Result<&str, LinuxIntegrationError> {
    let trimmed = exec_path.trim();
    if trimmed.is_empty()
        || trimmed.contains('\n')
        || trimmed.contains('\r')
        || trimmed.contains(';')
        || trimmed.contains('`')
        || trimmed.contains('$')
        || trimmed.contains('&')
        || trimmed.contains('|')
        || trimmed.contains('"')
        || trimmed.contains('\'')
    {
        return Err(LinuxIntegrationError::UnsafeExecPath(exec_path.to_string()));
    }
    Ok(trimmed)
}

pub fn generate_desktop_entry(exec_path: &str) -> Result<String, LinuxIntegrationError> {
    let exec = validate_exec_path(exec_path)?;
    Ok(format!(
        "[Desktop Entry]\n\
         Type=Application\n\
         Name=ec0\n\
         GenericName=Android to Linux Continuity\n\
         Comment=Invisible, post-quantum encrypted Android to Linux ecosystem\n\
         Exec={exec} %u\n\
         Icon=ec0\n\
         Terminal=false\n\
         Categories=Network;Utility;\n\
         StartupWMClass=ec0\n\
         MimeType=x-scheme-handler/ec0;x-scheme-handler/ec0pair;\n\
         Actions=CommandPalette;SyncClipboard;AutoTypeOtp;MountPhone;ToggleFocus;\n\n\
         [Desktop Action CommandPalette]\n\
         Name=Open Quick Command Palette\n\
         Exec={exec} ec0://action/command-palette\n\n\
         [Desktop Action SyncClipboard]\n\
         Name=Send Clipboard to Phone\n\
         Exec={exec} --sync-clipboard\n\n\
         [Desktop Action AutoTypeOtp]\n\
         Name=Auto-Type Latest 2FA Code\n\
         Exec={exec} ec0://action/auto-type-otp\n\n\
         [Desktop Action MountPhone]\n\
         Name=Mount Phone Storage (~/Ec0-Phone)\n\
         Exec={exec} ec0://action/mount-phone\n\n\
         [Desktop Action ToggleFocus]\n\
         Name=Toggle Focus / Do Not Disturb\n\
         Exec={exec} ec0://action/toggle-focus\n"
    ))
}

pub fn generate_autostart_entry(exec_path: &str) -> Result<String, LinuxIntegrationError> {
    let exec = validate_exec_path(exec_path)?;
    Ok(format!(
        "[Desktop Entry]\n\
         Type=Application\n\
         Name=ec0 Continuity Daemon\n\
         Comment=Starts ec0 silently in the system tray\n\
         Exec={exec} --tray\n\
         Icon=ec0\n\
         Terminal=false\n\
         X-GNOME-Autostart-enabled=true\n\
         X-KDE-autostart-after=panel\n"
    ))
}

pub fn generate_nemo_action(exec_path: &str) -> Result<String, LinuxIntegrationError> {
    let exec = validate_exec_path(exec_path)?;
    Ok(format!(
        "[Nemo Action]\n\
         Active=true\n\
         Name=Send to Phone via ec0\n\
         Comment=Encrypted LAN / USB-C transfer to your paired Android device\n\
         Exec={exec} --send %F\n\
         Icon-Name=ec0\n\
         Selection=notnone\n\
         Extensions=any;\n"
    ))
}

pub fn generate_dolphin_service_menu(exec_path: &str) -> Result<String, LinuxIntegrationError> {
    let exec = validate_exec_path(exec_path)?;
    Ok(format!(
        "[Desktop Entry]\n\
         Type=Service\n\
         MimeType=application/octet-stream;all/allfiles;\n\
         Actions=SendViaEc0;\n\n\
         [Desktop Action SendViaEc0]\n\
         Name=Send to Phone via ec0\n\
         Icon=ec0\n\
         Exec={exec} --send %F\n"
    ))
}

pub fn install_linux_integrations(
    home_dir: &Path,
    exec_path: &str,
    enable_autostart: bool,
) -> Result<Vec<PathBuf>, LinuxIntegrationError> {
    let mut written = Vec::new();
    let apps_dir = home_dir.join(".local/share/applications");
    std::fs::create_dir_all(&apps_dir)?;
    let desktop_file = apps_dir.join("ec0.desktop");
    std::fs::write(&desktop_file, generate_desktop_entry(exec_path)?)?;
    written.push(desktop_file);

    let nemo_dir = home_dir.join(".local/share/nemo/actions");
    std::fs::create_dir_all(&nemo_dir)?;
    let nemo_file = nemo_dir.join("ec0-airdrop.nemo_action");
    std::fs::write(&nemo_file, generate_nemo_action(exec_path)?)?;
    written.push(nemo_file);

    let dolphin_dir = home_dir.join(".local/share/kio/servicemenus");
    std::fs::create_dir_all(&dolphin_dir)?;
    let dolphin_file = dolphin_dir.join("ec0-send.desktop");
    std::fs::write(&dolphin_file, generate_dolphin_service_menu(exec_path)?)?;
    written.push(dolphin_file);

    let autostart_dir = home_dir.join(".config/autostart");
    let autostart_file = autostart_dir.join("ec0.desktop");
    if enable_autostart {
        std::fs::create_dir_all(&autostart_dir)?;
        std::fs::write(&autostart_file, generate_autostart_entry(exec_path)?)?;
        written.push(autostart_file);
    } else if autostart_file.exists() {
        let _ = std::fs::remove_file(&autostart_file);
    }
    Ok(written)
}

#[derive(Debug, Clone)]
pub struct LinuxCapabilities {
    pub has_uinput: bool,
    pub has_scrcpy: bool,
    pub has_pipewire: bool,
    pub has_v4l2loopback: bool,
    pub display_session: String,
}

impl LinuxCapabilities {
    pub fn probe() -> Self {
        let has_uinput = Path::new("/dev/uinput").exists();
        let has_scrcpy = command_exists("scrcpy");
        let has_pipewire = command_exists("wpctl") || command_exists("pw-cli");
        let has_v4l2loopback =
            Path::new("/dev/video10").exists() || Path::new("/sys/module/v4l2loopback").exists();
        let display_session = std::env::var("XDG_SESSION_TYPE").unwrap_or_else(|_| "x11".into());
        Self {
            has_uinput,
            has_scrcpy,
            has_pipewire,
            has_v4l2loopback,
            display_session,
        }
    }
}

fn command_exists(bin: &str) -> bool {
    std::env::var_os("PATH")
        .map(|paths| std::env::split_paths(&paths).any(|dir| dir.join(bin).is_file()))
        .unwrap_or(false)
}
