# ec0 AI Agent Integration Guide (Rust `ec0-mcp`)

`ec0-mcp` is a zero-bloat, statically linked **Rust Model Context Protocol (MCP) server** that lets any AI agent (Claude Desktop, Claude Code, Cursor, Windsurf, Codex, or custom MCP clients) control your paired Linux and Android devices over an authenticated, loopback-only bridge (`127.0.0.1`).

---

## 1. Architecture & Security Model

```text
AI Agent (Claude / Cursor / Codex / Custom)
   │  MCP JSON-RPC 2.0 over stdio (< 1.5 ms startup, < 3 MB RAM)
   ▼
ec0-mcp (Static Rust binary)
   │  127.0.0.1 loopback TCP + 256-bit per-launch bearer token (~/.config/ec0/agent-bridge.json, mode 0600)
   ▼
ec0 Desktop LocalAgentBridgeServer
   │  Post-Quantum ML-KEM-768 + X25519 · ChaCha20-Poly1305
   ▼
Paired Phones & Tablets (1-to-N concurrent fan-out)
```

### 3-Tier Permission Policy (Enforced on Both `ec0-mcp` and `ec0` Desktop)
Configure your preferred tier in **ec0 Desktop → Settings → Power Mode (`Ctrl+Shift+P`) → AI Agents & MCP**:

| Tier | Allowed Capabilities | Blocked Capabilities |
| :--- | :--- | :--- |
| **`read_only`** | Inspect status, paired devices, battery, clipboard shelf, notifications, SMS threads, active tabs, and phone file listings | All writes and controls |
| **`standard`** *(default)* | Everything in `read_only` + clipboard sync, URL/tab handoff, file send & phone file download, Focus/DND sync, media playback, Find My ring, webcam & mirror control, session key rotation | Remote touch/text input, SMS send, notification reply, app launch, device revocation |
| **`full_control`** *(opt-in)* | Full human-equivalent & multi-device automation including `ec0_remote_input`, `ec0_reply_notification`, `ec0_send_sms`, `ec0_launch_phone_app`, and `ec0_revoke_device` | None (URL/path/package validation always enforced) |

---

## 2. Quick Setup (1 Minute)

### Step A — Install `ec0-mcp`
If you installed the ec0 `.deb` / `.rpm` package, `ec0-mcp` is already bundled at `/opt/ec0/bin/ec0-mcp` (symlinked from `/opt/ec0/lib/app/resources/ec0-mcp`). If you use the AppImage, invoke it with `./ec0-*.AppImage --mcp`. You can also run the helper script or build from source:

```bash
# Option 1: Install helper (links bundled binary or downloads latest static musl release)
bash packaging/mcp/install-mcp.sh

# Option 2: Build locally from source
cargo build --release --manifest-path rust-core/Cargo.toml -p ec0-mcp
cp rust-core/target/release/ec0-mcp ~/.local/bin/ec0-mcp
```

### Step B — Connect Your AI Client

You can copy any ready-to-paste config directly from **ec0 Desktop → Settings → Power Mode → AI Agents & MCP**, or run `ec0-mcp --print-config <client>`:

#### Claude Code (CLI)
```bash
claude mcp add ec0 -- ~/.local/bin/ec0-mcp
```

#### Claude Desktop (`~/.config/Claude/claude_desktop_config.json`)
```json
{
  "mcpServers": {
    "ec0": {
      "command": "/home/YOUR_USER/.local/bin/ec0-mcp",
      "args": []
    }
  }
}
```

#### Cursor (`.cursor/mcp.json`) / Windsurf
```json
{
  "mcpServers": {
    "ec0": {
      "command": "/home/YOUR_USER/.local/bin/ec0-mcp",
      "args": [],
      "env": {}
    }
  }
}
```

#### Codex (`~/.codex/config.toml`)
```toml
[mcp_servers.ec0]
command = "/home/YOUR_USER/.local/bin/ec0-mcp"
args = []
```

---

## 3. Deep Agent Integration Prompt (`AGENTS.md` / System Instructions)

Drop this snippet into your workspace `AGENTS.md`, `.cursorrules`, or agent system prompt (or click **Copy Agent Prompt** inside ec0 Settings):

```markdown
## ec0 Multi-Device Continuity Tools (MCP)
You have live access to the user's paired Android phones and tablets through the local `ec0` MCP server.
- Call `ec0_list_devices` first to see connected devices, aliases, and battery levels.
- To broadcast to every connected phone and tablet simultaneously, pass `"target": "all"` (or `"device_id": "all"` for `ec0_send_file`).
- Prefer read-only tools (`ec0_get_status`, `ec0_list_notifications`, `ec0_get_clipboard`, `ec0_list_remote_files`) when gathering context.
- Always confirm with the user before sending outbound messages (`ec0_send_sms`, `ec0_reply_notification`), injecting screen input (`ec0_remote_input`), or revoking a device (`ec0_revoke_device`).
- If a tool returns `PERMISSION_DENIED`, instruct the user to switch the Agent Permission Tier to **Full Control** in **ec0 → Settings → Power Mode → AI Agents & MCP**.
```

---

## 4. Complete Tool, Resource & Prompt Reference

### Tools (30)
- **Fleet & Security**: `ec0_get_status`, `ec0_get_pairing_qr`, `ec0_list_devices`, `ec0_select_active_device`, `ec0_connect_device`, `ec0_rotate_session_keys`, `ec0_revoke_device`
- **Clipboard & Handoff**: `ec0_get_clipboard`, `ec0_send_clipboard`, `ec0_handoff_url`, `ec0_get_active_tabs`
- **Files & Phone Storage (VFS)**: `ec0_send_file`, `ec0_list_remote_files`, `ec0_read_remote_file`
- **Notifications, SMS & Focus**: `ec0_list_notifications`, `ec0_dismiss_notification`, `ec0_reply_notification`, `ec0_list_sms_threads`, `ec0_send_sms`, `ec0_set_focus_mode`
- **Media, Camera, Screen, Sidecar, Capture & Input**: `ec0_media_control`, `ec0_ring_device`, `ec0_camera_control`, `ec0_screen_mirror_control`, `ec0_sidecar_control`, `ec0_universal_control`, `ec0_capture_from_phone`, `ec0_audio_control`, `ec0_remote_input`, `ec0_launch_phone_app`

### Resources (5)
- `ec0://status` — Live engine status, transport, cipher suite, and active permission tier
- `ec0://devices` — Paired devices with live battery, charging state, and connection status
- `ec0://clipboard` — Recent non-sensitive universal clipboard shelf items
- `ec0://notifications` — Recent Android notifications and extracted 2FA OTP codes
- `ec0://agent-guide` — Built-in agent integration instructions

### Workflow Prompts (4)
- `cross_device_handoff` — Deliver a link, snippet, or file to phone/tablet/all and verify
- `phone_triage_and_reply` — Summarize unread notifications & SMS safely before replying
- `focus_workspace` — Switch desktop + all paired devices into Work / DND / Meeting Focus
- `pull_latest_phone_photos` — Browse `/DCIM/Camera` and download requested photos locally

---

## 5. Headless Mode (`ec0 --daemon` & Standalone `ec0d`)

The bundled systemd user unit (`packaging/systemd/ec0d.service`) launches `/opt/ec0/bin/ec0 --daemon` (`Ec0HeadlessDaemon`), keeping full post-quantum Android continuity, loopback WebDAV, and the 30-tool AI Agent Bridge online without a desktop window:

```bash
mkdir -p ~/.config/systemd/user
cp packaging/systemd/ec0d.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now ec0d.service
```

Both `ec0 --daemon` and the lightweight standalone Rust `ec0d --daemon` local loopback helper (~0.97 MiB idle RSS, 860.9 KiB static-musl binary) bind strictly to `127.0.0.1`, write `~/.config/ec0/agent-bridge.json` with POSIX `0600` permissions, and respond to `ec0-mcp` immediately.
