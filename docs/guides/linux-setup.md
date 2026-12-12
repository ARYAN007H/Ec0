# Linux Desktop Setup & Self-Hosted Blind Relay Guide

This guide covers optional system integrations on Linux (Ubuntu/Debian, Fedora, Arch) and how to self-host `ec0-relay` for off-LAN connectivity.

## 1. Core Desktop Integrations

### Clipboard Sync (Wayland & X11)
- **Wayland**: install `wl-clipboard` (`wl-copy`, `wl-paste`)
- **X11**: install `xclip`

```bash
# Ubuntu / Debian
sudo apt install wl-clipboard xclip

# Fedora
sudo dnf install wl-clipboard xclip

# Arch Linux
sudo pacman -S wl-clipboard xclip
```

### Continuity Camera (`v4l2loopback`)
To expose your phone camera as a standard Linux webcam (`/dev/video10`) for Zoom, OBS, Firefox, and Chromium:

```bash
# Load kernel module
sudo modprobe v4l2loopback devices=1 video_nr=10 card_label="ec0 Camera" exclusive_caps=1
```

### Remote Input & Universal Control (`/dev/uinput`)
Install the bundled udev rule so `ec0` can inject pointer and keyboard events without root privileges:

```bash
sudo cp packaging/udev/99-ec0-uinput.rules /etc/udev/rules.d/
sudo udevadm control --reload-rules && sudo udevadm trigger
sudo usermod -aG input "$USER"
```

Log out and back in once for the `input` group membership to take effect.

### Phone Drive Mounting (`~/Ec0-Phone`)
Ensure `gvfs` and WebDAV backends are installed so `ec0` can mount your phone storage natively in Nautilus and Dolphin:

- **Ubuntu / Debian**: `sudo apt install gvfs gvfs-backends`
- **Fedora**: `sudo dnf install gvfs gvfs-dav`
- **Arch Linux**: `sudo pacman -S gvfs gvfs-dnssd`

### Screen Mirroring (`scrcpy` & `ffmpeg`)
Zero-ADB embedded mirroring requires `ffmpeg`. Full interactive USB/wireless mirroring uses `scrcpy` and `adb`.

## 2. Self-Hosting `ec0-relay` (Off-LAN Blind Ciphertext Relay)

`ec0-relay` forwards only opaque ciphertext frames between two paired devices over NAT or cellular networks. It never holds identity keys or sees plaintext.

### Docker

```bash
docker build -f packaging/relay/Dockerfile -t ec0-relay .
docker run -d --name ec0-relay --restart unless-stopped \
  -p 53330:53330 \
  -e EC0_RELAY_LISTEN=0.0.0.0:53330 \
  -e EC0_RELAY_AUTH_TOKEN="replace-with-random-secret" \
  ec0-relay
```

### Systemd Service
Build `ec0-relay` from `rust-core/` (`cargo build --release -p ec0-relay`), install the binary to `/usr/local/bin/ec0-relay`, and enable `packaging/systemd/ec0-relay.service`.

Then open **Settings → Off-LAN Blind Relay** in both the Linux desktop app and Android app, enable the relay, and enter your host, port (`53330`), and optional auth token.
