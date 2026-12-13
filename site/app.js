(() => {
  "use strict";

  // -------------------------------------------------------------------------
  // 1. Subtle WebAudio Drafting Click & Ambient Tone (Opt-In Only)
  // -------------------------------------------------------------------------
  let audioCtx = null;
  let ambientGain = null;
  let ambientOsc = null;
  let soundEnabled = false;

  function ensureAudio() {
    if (!audioCtx) {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (!Ctx) return null;
      audioCtx = new Ctx();
    }
    if (audioCtx.state === "suspended") {
      audioCtx.resume().catch(() => {});
    }
    return audioCtx;
  }

  function playDraftingTick(freq = 640) {
    if (!soundEnabled) return;
    const ctx = ensureAudio();
    if (!ctx) return;
    const now = ctx.currentTime;
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = "triangle";
    osc.frequency.setValueAtTime(freq, now);
    osc.frequency.exponentialRampToValueAtTime(freq * 0.65, now + 0.045);
    gain.gain.setValueAtTime(0.035, now);
    gain.gain.exponentialRampToValueAtTime(0.0001, now + 0.05);
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start(now);
    osc.stop(now + 0.055);
  }

  function setAmbientSound(on) {
    soundEnabled = on;
    const toggleBtn = document.getElementById("sound-toggle");
    const label = document.getElementById("sound-label");
    const waveOff = document.getElementById("sound-wave-off");
    const waveOn = document.getElementById("sound-wave-on");
    if (toggleBtn) toggleBtn.setAttribute("aria-pressed", String(on));
    if (label) label.textContent = on ? "Sound on" : "Sound off";
    if (waveOff) waveOff.style.display = on ? "none" : "block";
    if (waveOn) waveOn.style.display = on ? "block" : "none";

    if (on) {
      const ctx = ensureAudio();
      if (!ctx) return;
      if (!ambientOsc) {
        ambientOsc = ctx.createOscillator();
        ambientGain = ctx.createGain();
        ambientOsc.type = "sine";
        ambientOsc.frequency.setValueAtTime(144, ctx.currentTime);
        ambientGain.gain.setValueAtTime(0.008, ctx.currentTime);
        ambientOsc.connect(ambientGain);
        ambientGain.connect(ctx.destination);
        ambientOsc.start();
      } else if (ambientGain) {
        ambientGain.gain.setTargetAtTime(0.008, ctx.currentTime, 0.12);
      }
      playDraftingTick(760);
    } else if (ambientGain && audioCtx) {
      ambientGain.gain.setTargetAtTime(0.0001, audioCtx.currentTime, 0.1);
    }
  }

  const soundBtn = document.getElementById("sound-toggle");
  if (soundBtn) {
    soundBtn.addEventListener("click", () => setAmbientSound(!soundEnabled));
  }

  // -------------------------------------------------------------------------
  // 2. Blueprint (Power) <-> Daylight (Simple) Theme Switch
  // -------------------------------------------------------------------------
  const themeButtons = document.querySelectorAll("[data-set-theme]");
  function applyTheme(theme) {
    document.documentElement.setAttribute("data-theme", theme);
    themeButtons.forEach((btn) => {
      const active = btn.getAttribute("data-set-theme") === theme;
      btn.classList.toggle("is-active", active);
      btn.setAttribute("aria-pressed", String(active));
    });
    playDraftingTick(theme === "daylight" ? 520 : 680);
  }

  themeButtons.forEach((btn) => {
    btn.addEventListener("click", () => {
      const target = btn.getAttribute("data-set-theme") || "blueprint";
      applyTheme(target);
    });
  });

  // -------------------------------------------------------------------------
  // 3. Sheet 02 — Interactive Isometric Floorplan & Inspector
  // -------------------------------------------------------------------------
  const FLOWS = {
    edge: {
      code: "DETAIL A · EDGE-DRAG & CONTROL",
      metric: "60 Hz · 0-Copy",
      title: "Drag a file past your monitor edge straight onto your phone.",
      desc: "Universal Control fuses with AirDrop-style transfers: slide a dragged file against your configured screen edge and ec0 hands it over the encrypted lane directly to your paired phone, while Wayland RemoteDesktop Portal injects pointer and keyboard events cleanly.",
      rails: ["rail-linux-phone"],
      packets: ["pkt-phone"],
      nodes: ["linux", "phone"],
      specs: [
        ["Input sink", "Wayland RemoteDesktop Portal -> uinput -> xdotool"],
        ["Edge trigger", "Configurable monitor barrier + file drop hook"],
        ["Lane priority", "Control & realtime input preempt bulk file chunks"],
      ],
    },
    clipboard: {
      code: "DETAIL B · CLIPBOARD & 2FA FAN-OUT",
      metric: "< 12 ms · 30s TTL",
      title: "One copy fans out across phone and tablet — secrets scrub themselves.",
      desc: "Clipboard updates broadcast concurrently to every linked device over AEAD-authenticated frames. Detected 2FA/OTP codes never enter long-term history and scrub automatically from desktop memory after 30 seconds.",
      rails: ["rail-linux-phone", "rail-linux-tablet"],
      packets: ["pkt-phone", "pkt-tablet"],
      nodes: ["linux", "phone", "tablet"],
      specs: [
        ["Fan-out", "Concurrent delivery across all active sessions"],
        ["2FA Hygiene", "Ephemeral 30s auto-scrub + instant Undo toast"],
        ["Shelf cap", "20-item local ring with search and pinning"],
      ],
    },
    media: {
      code: "DETAIL C · HARDWARE MIRROR & CAMERA",
      metric: "VA-API / NVDEC · 60 FPS",
      title: "GPU-decoded screen mirror and 1080p Continuity Camera.",
      desc: "LinuxHardwareVideoDecoderProbe detects VA-API (/dev/dri/renderD*), NVIDIA NVDEC, or Vulkan acceleration automatically, passing hardware decode flags into ffmpeg and scrcpy with graceful software fallback.",
      rails: ["rail-linux-phone"],
      packets: ["pkt-phone"],
      nodes: ["linux", "phone"],
      specs: [
        ["HW probe", "VA-API -> NVDEC -> Vulkan -> CPU fallback"],
        ["Webcam sink", "v4l2loopback /dev/video10 (OBS, Meet, Zoom)"],
        ["Zero-ADB", "Token-gated H.264 stream with touch return"],
      ],
    },
    proximity: {
      code: "DETAIL D · 0-RTT RESUME & BLE PROXIMITY",
      metric: "~15 ms · 15s Grace",
      title: "Instant Wi-Fi/cellular roaming and walk-away workstation lock.",
      desc: "ChaCha20-Poly1305 single-use resumption tickets restore sessions in ~15 ms when switching networks or failing over to the blind relay. Rolling-median BLE RSSI hysteresis locks Linux via loginctl when you step away and reconnects on approach.",
      rails: ["rail-linux-phone", "rail-linux-relay", "rail-relay-phone"],
      packets: ["pkt-phone", "pkt-relay"],
      nodes: ["linux", "phone", "relay"],
      specs: [
        ["0-RTT ticket", "ChaCha20-Poly1305 + anti-replay nonce window"],
        ["RSSI filter", "Rolling median + EMA hysteresis (-68 / -82 dBm)"],
        ["Off-LAN path", "Zero-knowledge blind relay with E2E encryption"],
      ],
    },
    mcp: {
      code: "DETAIL E · RUST MCP AGENT CHANNEL",
      metric: "25 Tools · 127.0.0.1",
      title: "Let Claude, Cursor, or Codex drive your phone through Rust.",
      desc: "ec0-mcp is a static ~600 KB Rust stdio server speaking MCP JSON-RPC 2.0 to the authenticated loopback bridge hosted by ec0 desktop or the headless ec0d daemon (~5 MB RAM), gated by Read-Only, Standard, or Full-Control permission tiers.",
      rails: ["rail-linux-mcp", "rail-linux-phone", "rail-linux-tablet"],
      packets: ["pkt-mcp", "pkt-phone"],
      nodes: ["mcp", "linux", "phone"],
      specs: [
        ["Loopback auth", "256-bit bearer token in 0600 agent-bridge.json"],
        ["Daemon mode", "ec0d systemd unit keeps MCP online headless"],
        ["Safety gates", "Strict URL allowlist, path jail, 3 permission tiers"],
      ],
    },
  };

  const NODE_TO_FLOW = {
    linux: "edge",
    phone: "media",
    tablet: "clipboard",
    relay: "proximity",
    mcp: "mcp",
  };

  const flowTabs = document.querySelectorAll("[data-flow]");
  const isoNodes = document.querySelectorAll(".iso-node");

  function setActiveFlow(flowKey) {
    const data = FLOWS[flowKey] || FLOWS.edge;
    flowTabs.forEach((btn) => {
      const active = btn.getAttribute("data-flow") === flowKey;
      btn.classList.toggle("is-active", active);
      btn.setAttribute("aria-selected", String(active));
    });

    document.querySelectorAll(".iso-rail").forEach((el) => {
      el.classList.toggle("is-lit", data.rails.includes(el.id));
    });
    document.querySelectorAll(".iso-packet").forEach((el) => {
      el.classList.toggle("is-lit", data.packets.includes(el.id));
    });
    isoNodes.forEach((node) => {
      const id = node.getAttribute("data-node");
      node.classList.toggle("is-selected", data.nodes.includes(id));
    });

    const codeEl = document.getElementById("inspector-code");
    const metricEl = document.getElementById("inspector-metric");
    const titleEl = document.getElementById("inspector-title");
    const descEl = document.getElementById("inspector-desc");
    const specsEl = document.getElementById("inspector-specs");

    if (codeEl) codeEl.textContent = data.code;
    if (metricEl) metricEl.textContent = data.metric;
    if (titleEl) titleEl.textContent = data.title;
    if (descEl) descEl.textContent = data.desc;
    if (specsEl) {
      specsEl.innerHTML = data.specs
        .map(([k, v]) => `<div><dt>${k}</dt><dd>${v}</dd></div>`)
        .join("");
    }
    playDraftingTick(620);
  }

  flowTabs.forEach((btn) => {
    btn.addEventListener("click", () => setActiveFlow(btn.getAttribute("data-flow")));
  });

  isoNodes.forEach((node) => {
    const activate = () => {
      const key = NODE_TO_FLOW[node.getAttribute("data-node")] || "edge";
      setActiveFlow(key);
    };
    node.addEventListener("click", activate);
    node.addEventListener("keydown", (e) => {
      if (e.key === "Enter" || e.key === " ") {
        e.preventDefault();
        activate();
      }
    });
  });

  // -------------------------------------------------------------------------
  // 4. Sheet 03 — Simple Mode vs Power Mode Interactive Switcher
  // -------------------------------------------------------------------------
  const UX_MODES = {
    simple: {
      heading: "Four plain-English actions. Zero protocol vocabulary.",
      lead: "Open ec0 for the first time and you see a single paired device card, a one-tap QR link, and everyday tools: Clipboard, Send Files, Mirror Screen, and Use Phone as Webcam. No cipher names, ports, or flags interrupt your day.",
      bullets: [
        "<strong>01. Copy &amp; Paste Everywhere</strong> — Copy on your phone, paste on Linux; 2FA codes auto-scrub after 30 seconds.",
        "<strong>02. Edge-Drag File Drop</strong> — Push any file to the edge of your screen to drop it onto your phone without picking up a cable.",
        "<strong>03. Walk-Away Lock</strong> — Step away from your desk with your phone in your pocket and Linux locks after a 15-second grace period.",
        "<strong>04. One-Click Hardware Mirror</strong> — Launch your phone screen with automatic VA-API or NVDEC GPU decode and instant touch forwarding.",
      ],
      plateLabel: "ELEVATION · SIMPLE SURFACE",
      plateShortcut: "DEFAULT",
      rows: [
        ["Device Pairing", "Scan QR · Automatic LAN & USB"],
        ["Clipboard & 2FA", "Instant Sync · 30s Secret Scrub"],
        ["Screen Edge Drop", "Drag to Edge -> Phone Downloads"],
        ["Video Decode", "Auto GPU (VA-API / NVDEC)"],
        ["Walk-Away Guard", "BLE RSSI Hysteresis · 15s Grace"],
        ["Background Daemon", "ec0d Rust Service · ~5 MB RAM"],
      ],
    },
    power: {
      heading: "Every wire, key, decoder, and AI agent exposed on demand.",
      lead: "Press Ctrl+Shift+P anywhere to unlock Power Mode: inspect ML-KEM-768 Safety Numbers, tune Wayland RemoteDesktop Portal vs uinput, pick hardware video decode backends, manage 0-RTT tickets, and configure the 30-tool Rust MCP server.",
      bullets: [
        "<strong>01. Post-Quantum Vault</strong> — Inspect live ML-KEM-768 + X25519 cipher suite, 16-digit Safety Number, and 30-minute key ratchet epoch.",
        "<strong>02. Input &amp; Decode Diagnostics</strong> — Verify Wayland RemoteDesktop Portal, uinput ACLs, VA-API / NVDEC probe results, and RTT.",
        "<strong>03. Headless systemd Daemon</strong> — Run <code>ec0 --daemon</code> for full background Android continuity, WebDAV, and AI Agent IPC with GUI closed (or standalone ~5 MB Rust <code>ec0d</code> for local loopback state).",
        "<strong>04. Granular MCP Tiers</strong> — Toggle Read-Only, Standard, or Full-Control permissions for Claude, Cursor, Windsurf, and Codex.",
      ],
      plateLabel: "ELEVATION · POWER INSPECTOR",
      plateShortcut: "CTRL+SHIFT+P",
      rows: [
        ["Crypto & Audit", "ML-KEM-768 + X25519 · Ed25519 TOFU"],
        ["Transport Lanes", "0-RTT Resume · Priority Multiplexer"],
        ["Wayland Input", "org.freedesktop.portal.RemoteDesktop"],
        ["HW Video Probe", "/dev/dri/renderD* · NVDEC · Vulkan"],
        ["Agent Bridge", "127.0.0.1 · 0600 Bearer · 30 Tools"],
        ["Systemd Unit", "systemctl --user enable --now ec0d"],
      ],
    },
  };

  const uxTabs = document.querySelectorAll("[data-uxmode]");
  uxTabs.forEach((btn) => {
    btn.addEventListener("click", () => {
      const mode = btn.getAttribute("data-uxmode") || "simple";
      const d = UX_MODES[mode];
      uxTabs.forEach((b) => {
        const active = b.getAttribute("data-uxmode") === mode;
        b.classList.toggle("is-active", active);
        b.setAttribute("aria-selected", String(active));
      });
      const headingEl = document.getElementById("ux-heading");
      const leadEl = document.getElementById("ux-lead");
      const bulletsEl = document.getElementById("ux-bullets");
      const plateLabelEl = document.getElementById("plate-label");
      const plateShortEl = document.getElementById("plate-shortcut");
      const rowsEl = document.getElementById("plate-rows");
      if (headingEl) headingEl.textContent = d.heading;
      if (leadEl) leadEl.textContent = d.lead;
      if (bulletsEl) bulletsEl.innerHTML = d.bullets.map((b) => `<li>${b}</li>`).join("");
      if (plateLabelEl) plateLabelEl.textContent = d.plateLabel;
      if (plateShortEl) plateShortEl.textContent = d.plateShortcut;
      if (rowsEl) {
        rowsEl.innerHTML = d.rows
          .map(([k, v]) => `<div class="plate-row"><span>${k}</span><span>${v}</span></div>`)
          .join("");
      }
      playDraftingTick(mode === "power" ? 720 : 540);
    });
  });

  // -------------------------------------------------------------------------
  // 5. Sheet 04 — Protocol Stage Inspector
  // -------------------------------------------------------------------------
  const STAGES = {
    pqc: {
      tag: "STAGE 01 · FIPS 203 + RFC 7748",
      title: "Hybrid ML-KEM-768 + X25519 inside native Rust JNI.",
      copy: "Every session derives directional ChaCha20-Poly1305 AEAD keys from both Cryspen's formally verified ML-KEM-768 implementation and X25519, authenticated with TOFU-pinned Ed25519 identities and a 16-digit Safety Number.",
      diagram: `Initiator (Linux)                        Responder (Android)
─────────────────                        ───────────────────
Ed25519 + X25519 + ML-KEM-768 ek ──────▶ Validate FIPS 203 ek
                                         Encapsulate ct (1088 B) + X25519
Verify Ed25519 + Decapsulate ss ◀─────── Signed ServerHello + ct
HKDF-SHA256(x25519_ss || mlkem_ss) ═════ Directional ChaCha20-Poly1305
Safety Number: 8421 · 0934 · 5172 · 4408  (forward-secret rekey / 30m)`,
    },
    zerortt: {
      tag: "STAGE 02 · 0-RTT FAST RESUME",
      title: "Encrypted single-use tickets reconnect network hops in ~15 ms.",
      copy: "When your laptop wakes from suspend or your phone hops from Wi-Fi to 5G relay, ec0 presents an AEAD-sealed resumption ticket derived via HKDF-SHA256. Each ticket ID is consumed once inside a bounded anti-replay cache with strict TTL expiry.",
      diagram: `Resume Cache (ec0-crypto)                Session Transport
─────────────────────────                ─────────────────
Seal ticket(peer_id, epoch, exp, psk) ─▶ Encrypted 0-RTT Ticket (AEAD)
Wi-Fi -> 5G / Wake from sleep            Present ticket + early-data frame
Check TTL + Single-Use Nonce Set  ◀───── Constant-time verify & consume
Derive early_key + fresh session  ══════ Active in ~15 ms (zero replay)`,
    },
    lanes: {
      tag: "STAGE 03 · MULTIPLEXED PRIORITY LANES",
      title: "Bulk file transfers never stall your cursor or clipboard.",
      copy: "Instead of FIFO head-of-line blocking behind a 2 GB video upload, Ec0Session schedules outbound frames across three priority queues: CONTROL_HIGH (clipboard, focus, calls) > INPUT_REALTIME (60 Hz cursor/keys) > BULK_FILE.",
      diagram: `Outbound Scheduler (Ec0Session)
───────────────────────────────
[Lane 0: CONTROL_HIGH]    Clipboard / 2FA / Handoff  ──▶ Dispatched first
[Lane 1: INPUT_REALTIME]  Pointer / Key / Edge Drop  ──▶ Sub-8 ms budget
[Lane 2: BULK_FILE]       64 KiB file stream chunks  ──▶ Yields cleanly`,
    },
    agent: {
      tag: "STAGE 04 · HEADLESS DAEMON & RUST MCP",
      title: "Always-on headless daemon backing 30 MCP tools.",
      copy: "The systemd unit runs ec0 --daemon (full headless Android continuity, WebDAV, and authenticated loopback Agent Bridge at ~/.config/ec0/agent-bridge.json, mode 0600), while standalone ec0d provides a ~5 MB local loopback helper. Claude Desktop, Cursor, Windsurf, or Codex connect via ec0-mcp over stdio.",
      diagram: `AI Agent (Claude / Cursor / Codex)
        │  JSON-RPC 2.0 (stdio)
        ▼
   ec0-mcp (Rust static binary)
        │  127.0.0.1 + 256-bit Bearer (0600)
        ▼
   ec0 --daemon (or ec0 Desktop GUI)
        │  ML-KEM-768 + X25519 Encrypted Tunnel
        ▼
   Android Phone + Tablet (30 tools · 3 permission tiers)`,
    },
  };

  const stageTabs = document.querySelectorAll("[data-stage]");
  stageTabs.forEach((btn) => {
    btn.addEventListener("click", () => {
      const key = btn.getAttribute("data-stage") || "pqc";
      const s = STAGES[key];
      stageTabs.forEach((b) => {
        const active = b.getAttribute("data-stage") === key;
        b.classList.toggle("is-active", active);
        b.setAttribute("aria-selected", String(active));
      });
      const tagEl = document.getElementById("proto-tag");
      const titleEl = document.getElementById("proto-title");
      const copyEl = document.getElementById("proto-copy");
      const diagEl = document.getElementById("proto-diagram");
      if (tagEl) tagEl.textContent = s.tag;
      if (titleEl) titleEl.textContent = s.title;
      if (copyEl) copyEl.textContent = s.copy;
      if (diagEl) diagEl.textContent = s.diagram;
      playDraftingTick(660);
    });
  });

  // -------------------------------------------------------------------------
  // 6. Sheet 05 — Install Schedule Tabs & Copy Button
  // -------------------------------------------------------------------------
  const INSTALLS = {
    deb: {
      label: "PACKAGE · DEBIAN / UBUNTU (.DEB)",
      code: `gh release download --repo ARYAN007H/Ec0 --pattern '*.deb'
sudo apt install ./ec0_*.deb
ec0`,
    },
    rpm: {
      label: "PACKAGE · FEDORA / RHEL (.RPM)",
      code: `gh release download --repo ARYAN007H/Ec0 --pattern '*.rpm'
sudo dnf install ./ec0-*.rpm
ec0`,
    },
    appimage: {
      label: "PORTABLE · LINUX APPIMAGE",
      code: `gh release download --repo ARYAN007H/Ec0 --pattern '*.AppImage'
chmod +x ec0-*.AppImage
./ec0-*.AppImage`,
    },
    android: {
      label: "MOBILE · ANDROID 9+ DIRECT APK",
      code: `# Download signed APK from GitHub Releases (no Google Play required)
gh release download --repo ARYAN007H/Ec0 --pattern '*direct*.apk'
adb install ec0-android-direct.apk`,
    },
    daemon: {
      label: "HEADLESS · SYSTEMD USER DAEMON (EC0 --DAEMON)",
      code: `# After installing the ec0 .deb or .rpm package (/opt/ec0/bin/ec0):
mkdir -p ~/.config/systemd/user
cp packaging/systemd/ec0d.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now ec0d.service`,
    },
    mcp: {
      label: "AI AGENTS · RUST EC0-MCP ONE-COMMAND INSTALL",
      code: `bash packaging/mcp/install-mcp.sh --client claude
# Bundled at /opt/ec0/bin/ec0-mcp (.deb/.rpm) or ./ec0-*.AppImage --mcp
ec0-mcp --print-config cursor`,
    },
  };

  const installTabs = document.querySelectorAll("[data-install]");
  const installLabel = document.getElementById("install-target-label");
  const installCode = document.getElementById("install-code");
  const copyBtn = document.getElementById("copy-install-btn");

  installTabs.forEach((btn) => {
    btn.addEventListener("click", () => {
      const key = btn.getAttribute("data-install") || "deb";
      const item = INSTALLS[key];
      installTabs.forEach((b) => {
        const active = b.getAttribute("data-install") === key;
        b.classList.toggle("is-active", active);
        b.setAttribute("aria-selected", String(active));
      });
      if (installLabel) installLabel.textContent = item.label;
      if (installCode) installCode.textContent = item.code;
      if (copyBtn) copyBtn.textContent = "Copy commands";
      playDraftingTick(590);
    });
  });

  if (copyBtn && installCode) {
    copyBtn.addEventListener("click", async () => {
      const text = installCode.textContent || "";
      try {
        await navigator.clipboard.writeText(text);
        copyBtn.textContent = "Copied";
        playDraftingTick(820);
        setTimeout(() => {
          copyBtn.textContent = "Copy commands";
        }, 1800);
      } catch {
        copyBtn.textContent = "Select & copy";
      }
    });
  }
})();
