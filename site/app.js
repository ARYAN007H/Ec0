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
      metric: "Opposite-Edge · 60 Hz",
      title: "Glide across your monitor edge — and extend onto your phone.",
      desc: "Push your cursor off the right edge of your Linux monitor and it enters naturally from the left edge of your phone (enforced via opposite-edge involution in Rust). Drag files across the barrier to send instantly, or turn your phone into a real extended Sidecar 2nd display.",
      rails: ["rail-linux-phone"],
      packets: ["pkt-phone"],
      nodes: ["linux", "phone"],
      specs: [
        ["Input sink", "Wayland RemoteDesktop Portal -> uinput -> xdotool"],
        ["Edge handoff", "Opposite-edge barrier involution + file drop hook"],
        ["Lane priority", "Control & realtime input preempt bulk file chunks"],
      ],
    },
    clipboard: {
      code: "DETAIL B · CLIPBOARD & 2FA FAN-OUT",
      metric: "30s Scrub · 60s OTP",
      title: "One copy fans out across phone and tablet — secrets scrub themselves.",
      desc: "Clipboard updates broadcast concurrently to every linked device over cached-cipher Rust AEAD frames. Sensitive entries scrub automatically after 30 seconds, while detected 2FA/OTP banners offer 1-click Copy & Auto-Type for 60 seconds.",
      rails: ["rail-linux-phone", "rail-linux-tablet"],
      packets: ["pkt-phone", "pkt-tablet"],
      nodes: ["linux", "phone", "tablet"],
      specs: [
        ["Fan-out", "Concurrent delivery across all active sessions"],
        ["2FA Hygiene", "30s sensitive auto-scrub · 60s OTP quick-paste"],
        ["Shelf cap", "20-item local ring with search and pinning"],
      ],
    },
    media: {
      code: "DETAIL C · HARDWARE MIRROR, SIDECAR & CAM",
      metric: "VA-API / NVDEC · EXIF-Safe",
      title: "GPU-decoded mirror, Sidecar 2nd screen, and 1080p Continuity Camera.",
      desc: "LinuxHardwareVideoDecoderProbe selects VA-API (/dev/dri/renderD*), NVIDIA NVDEC, or Vulkan decode automatically, while Rust's segment-aware JPEG scanner handles camera frames with embedded EXIF thumbnails without truncation.",
      rails: ["rail-linux-phone", "rail-linux-tablet"],
      packets: ["pkt-phone", "pkt-tablet"],
      nodes: ["linux", "phone", "tablet"],
      specs: [
        ["HW probe", "VA-API -> NVDEC -> Vulkan -> CPU fallback"],
        ["Webcam sink", "v4l2loopback /dev/video10 + PipeWire virtual mic"],
        ["Sidecar & Mirror", "Virtual 2nd display + zero-ADB H.264 touch stream"],
      ],
    },
    proximity: {
      code: "DETAIL D · FAIL-CLOSED 0-RTT & PROXIMITY",
      metric: "Fail-Closed · 15s Grace",
      title: "Single-use 0-RTT roaming and walk-away workstation lock.",
      desc: "ChaCha20-Poly1305 single-use resumption tickets fail closed if the anti-replay cache saturates with unexpired entries (falling back to full 1-RTT ML-KEM-768 + X25519 instead of ever evicting an unexpired ticket). BLE RSSI hysteresis locks Linux via loginctl when you step away.",
      rails: ["rail-linux-phone", "rail-linux-relay", "rail-relay-phone"],
      packets: ["pkt-phone", "pkt-relay"],
      nodes: ["linux", "phone", "relay"],
      specs: [
        ["0-RTT ticket", "ChaCha20-Poly1305 · fail-closed anti-replay cache"],
        ["RSSI filter", "Rolling median + EMA hysteresis (-68 / -82 dBm)"],
        ["Off-LAN path", "Zero-knowledge blind relay (ec0-relay, 689 KiB)"],
      ],
    },
    mcp: {
      code: "DETAIL E · RUST MCP AGENT CHANNEL",
      metric: "30 Tools · 127.0.0.1",
      title: "Let Claude, Cursor, or Codex drive your phone through Rust.",
      desc: "ec0-mcp is a static musl Rust stdio server speaking MCP JSON-RPC 2.0 to the authenticated loopback bridge hosted by ec0 desktop or headless ec0 --daemon (alongside the 0.97 MiB RSS standalone Rust ec0d helper), gated by Read-Only, Standard, or Full-Control tiers.",
      rails: ["rail-linux-mcp", "rail-linux-phone", "rail-linux-tablet"],
      packets: ["pkt-mcp", "pkt-phone"],
      nodes: ["mcp", "linux", "phone"],
      specs: [
        ["Loopback auth", "256-bit bearer token in 0600 agent-bridge.json"],
        ["Daemon mode", "ec0 --daemon systemd unit + 0.97 MiB ec0d helper"],
        ["Safety gates", "Rust URL allowlist, root-jailed VFS, 3 permission tiers"],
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
      heading: "Calm Control Center upfront. Zero protocol jargon.",
      lead: "Open ec0 and you see a clean paired device card and everyday tiles: Screen Mirror, Extend Display (Sidecar), Universal Control, Phone Webcam, Clipboard, and Focus. No cipher names, ports, or 100 toggles get in your way.",
      bullets: [
        "<strong>01. Universal Clipboard &amp; 2FA</strong> — Copy on phone, paste on Linux; sensitive secrets scrub in 30s and 2FA banners auto-dismiss after 60s.",
        "<strong>02. Opposite-Edge Control &amp; Sidecar</strong> — Glide your pointer off the right edge onto your phone's left edge, drag files across, or use your phone as a 2nd screen.",
        "<strong>03. Walk-Away Lock</strong> — Step away from your desk with your phone in your pocket and Linux locks after a 15-second grace period.",
        "<strong>04. One-Click Hardware Mirror &amp; Webcam</strong> — Launch phone mirroring with VA-API/NVDEC decode or stream 1080p Continuity Camera to <code>/dev/video10</code>.",
      ],
      plateLabel: "ELEVATION · SIMPLE SURFACE",
      plateShortcut: "DEFAULT",
      rows: [
        ["Device Pairing", "Scan QR · Automatic LAN & USB"],
        ["Clipboard & 2FA", "Instant Sync · 30s Secret Scrub"],
        ["Extended Sidecar", "Phone as Virtual 2nd Monitor"],
        ["Video Decode", "Auto GPU (VA-API / NVDEC)"],
        ["Walk-Away Guard", "BLE RSSI Hysteresis · 15s Grace"],
        ["Rust Helper", "ec0d Static musl · 0.97 MiB RSS"],
      ],
    },
    power: {
      heading: "Every wire, key, decoder, and AI agent exposed on demand.",
      lead: "Press Ctrl+Shift+P anywhere to unlock Power Mode: inspect ML-KEM-768 Safety Numbers, verify native Rust libec0_core.so offload, tune Wayland RemoteDesktop Portal vs uinput, pick GPU video decoders, and configure the 30-tool Rust MCP server.",
      bullets: [
        "<strong>01. Rust Hyper-Core &amp; PQ Vault</strong> — Inspect live Cryspen libcrux ML-KEM-768 + X25519 cipher suite, 16-digit Safety Number, and 64-bit BE key ratchet epoch.",
        "<strong>02. Input &amp; Decode Diagnostics</strong> — Verify Wayland RemoteDesktop Portal, uinput ACLs, VA-API / NVDEC probe results, and RTT.",
        "<strong>03. Headless systemd Daemon</strong> — Run <code>ec0 --daemon</code> for full background Android continuity, WebDAV, and AI Agent IPC with GUI closed (plus 0.97 MiB RSS standalone Rust <code>ec0d</code> helper).",
        "<strong>04. Granular MCP Tiers</strong> — Toggle Read-Only, Standard, or Full-Control permissions for Claude, Cursor, Windsurf, and Codex.",
      ],
      plateLabel: "ELEVATION · POWER INSPECTOR",
      plateShortcut: "CTRL+SHIFT+P",
      rows: [
        ["Native Core", "libec0_core.so · 290 MB/s AEAD"],
        ["WebSocket Plane", "Rust 64-bit XOR · 3.35 GB/s"],
        ["Crypto & Audit", "libcrux ML-KEM-768 · 89.2 µs"],
        ["Wayland Input", "org.freedesktop.portal.RemoteDesktop"],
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
      tag: "STAGE 01 · FIPS 203 + CACHED RUST AEAD",
      title: "Cryspen libcrux ML-KEM-768 + fused cached-cipher AEAD in Rust.",
      copy: "Every session derives directional ChaCha20-Poly1305 AEAD keys from Cryspen's formally verified ML-KEM-768 (89.2 µs via JNI, 6.6× faster than JVM) and X25519, then keeps pre-initialized ciphers inside a zero-unsafe Rust handle registry (290.4 MB/s AEAD, 3.35 GB/s 64-bit WebSocket framing) with explicit Drop zeroization.",
      diagram: `Initiator (Linux)                        Responder (Android)
─────────────────                        ───────────────────
Ed25519 + X25519 + ML-KEM-768 ek ──────▶ Validate FIPS 203 ek (libcrux)
                                         Encapsulate ct (1088 B) + X25519
Verify Ed25519 + Decapsulate ss ◀─────── Signed ServerHello + ct
HKDF-SHA256(x25519_ss || mlkem_ss) ═════ Cached Rust ChaCha20-Poly1305
Safety Number: 8421 · 0934 · 5172 · 4408  (64-bit BE rekey / 30m)`,
    },
    zerortt: {
      tag: "STAGE 02 · FAIL-CLOSED 0-RTT RESUME",
      title: "Single-use AEAD tickets with fail-closed flood protection.",
      copy: "When your laptop wakes or your phone switches between Wi-Fi and relay, ec0 presents a ChaCha20-Poly1305 resumption ticket. Both Rust and Kotlin enforce single-use anti-replay caches that fail closed under unexpired saturation (falling back cleanly to 1-RTT PQC instead of evicting an unexpired ticket).",
      diagram: `Resume Cache (ec0-crypto)                Session Transport
─────────────────────────                ─────────────────
Seal ticket(peer_id, epoch, exp, psk) ─▶ Encrypted 0-RTT Ticket (AEAD)
Wi-Fi -> 5G / Wake from sleep            Present ticket + early-data frame
Prune expired -> Fail-closed if full  ◀─ Constant-time verify & consume
Derive early_key + fresh session  ══════ Active (zero replay window)`,
    },
    lanes: {
      tag: "STAGE 03 · 64-BIT WS + PRIORITY LANES",
      title: "3.35 GB/s Rust WebSocket framing with zero head-of-line blocking.",
      copy: "Outbound frames are masked via 64-bit word-wide single-allocation Rust framing and scheduled across three priority queues: CONTROL_HIGH > INPUT_REALTIME > BULK_FILE, while large files offload to a dedicated session-bound Bulk TCP Data Plane.",
      diagram: `Outbound Scheduler (Ec0Session + Rust WS)
─────────────────────────────────────────
[Lane 0: CONTROL_HIGH]    Clipboard / 2FA / Handoff  ──▶ Dispatched first
[Lane 1: INPUT_REALTIME]  60 Hz Pointer / Key / Edge ──▶ Preempts bulk
[Lane 2: BULK_FILE]       Session-bound Bulk TCP     ──▶ 290 MB/s AEAD`,
    },
    agent: {
      tag: "STAGE 04 · HEADLESS DAEMON & 30-TOOL MCP",
      title: "Always-on headless daemon backing 30 MCP tools.",
      copy: "The systemd unit runs ec0 --daemon (full headless Android continuity, WebDAV, and authenticated loopback Agent Bridge at ~/.config/ec0/agent-bridge.json, mode 0600), while standalone ec0d provides a 0.97 MiB RSS static musl local helper. Claude, Cursor, Windsurf, or Codex connect via ec0-mcp over stdio.",
      diagram: `AI Agent (Claude / Cursor / Codex)
        │  JSON-RPC 2.0 (stdio · 0.50 ms CLI start)
        ▼
   ec0-mcp (Rust static musl binary)
        │  127.0.0.1 + 256-bit Bearer (0600)
        ▼
   ec0 --daemon (or ec0 Desktop GUI)
        │  ML-KEM-768 + X25519 · Cached Rust AEAD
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
