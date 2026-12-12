(() => {
  const CHANNELS = {
    clipboard: {
      kicker: "Universal Clipboard · 20-item encrypted shelf",
      title: "Instant clipboard & 60-second 2FA OTP handoff",
      desc: "Copies text and PNG images across Wayland/X11 and Android using SHA-256 loopback suppression. Sensitive secrets stay scrubbed, and incoming SMS login codes surface a one-click Auto-Type prompt that clears itself after 60 seconds.",
      wire: "clipboard_sync · ChaCha20-Poly1305",
      native: "libec0_core.so (extract_otp + sha256)",
      transport: "USB-C ADB -> LAN -> ec0-relay",
      pixelAction: "Clipboard + 2FA OTP synced",
      tabletAction: "Clipboard shelf synced",
    },
    mirror: {
      kicker: "Screen Mirror · Zero-ADB & scrcpy",
      title: "Low-latency H.264 / H.265 / AV1 screen mirroring",
      desc: "Stream the full Android display into the desktop window with zero ADB setup, or launch individual Android apps in dedicated virtual displays while the phone screen stays dark.",
      wire: "EC0M token stream · ffmpeg low_delay",
      native: "Hardware MediaCodec + scrcpy",
      transport: "USB-C ADB -> 5 GHz LAN Direct",
      pixelAction: "Mirror 60 fps · screen off",
      tabletAction: "Single-app display ready",
    },
    camera: {
      kicker: "Continuity Camera · /dev/video10 + PipeWire",
      title: "Phone camera exposed as a native Linux webcam",
      desc: "Routes your phone camera into v4l2loopback and audio into a PipeWire virtual microphone with live zoom, lens switch, torch, and portrait blur controls.",
      wire: "cam_control + binary H.264 / PCM",
      native: "v4l2loopback + module-pipe-source",
      transport: "USB-C ADB -> LAN Direct",
      pixelAction: "1080p30 webcam -> /dev/video10",
      tabletAction: "Standby camera peer",
    },
    files: {
      kicker: "Resumable Transfers & Phone Drive",
      title: "SHA-256 chunked transfers and ~/Ec0-Phone mount",
      desc: "Transfers large directories in 256 KiB verified chunks that resume after Wi-Fi drops, or mounts your phone storage directly in Nautilus and Dolphin via loopback WebDAV.",
      wire: "file_offer + 256 KiB SHA-256 chunks",
      native: "libec0_core.so (vfs_is_inside_root + sha256)",
      transport: "USB-C ADB -> Wi-Fi Direct -> Relay",
      pixelAction: "Mounted at ~/Ec0-Phone",
      tabletAction: "Ready for resumable transfer",
    },
    focus: {
      kicker: "Focus Sync & Browser Handoff",
      title: "Synchronize Do Not Disturb and open tabs across devices",
      desc: "Switching to Meeting or Work focus on Linux silences every connected Android device at once. Active browser tabs and video timestamps hand off with a single click.",
      wire: "focus_state + browser_tab_handoff",
      native: "PipeWire mic auto-focus trigger",
      transport: "Parallel fan-out across all sessions",
      pixelAction: "Focus: Meeting · DND active",
      tabletAction: "Focus: Meeting · DND active",
    },
  };

  const PROTOCOL_VIEWS = {
    handshake: {
      code: [
        "1. CLIENT_HELLO  -> Ed25519 pubkey, X25519 eph, ML-KEM-768 ek (1184 B), nonce",
        "2. SERVER_HELLO  -> Ed25519 pubkey, X25519 eph, ML-KEM-768 ct (1088 B), sig",
        "3. HKDF-SHA256   -> IKM = X25519_ss || ML_KEM_ss (domain: \"ec0-session-v2-pq\")",
        "4. CLIENT_AUTH   -> Ed25519 signature over full transcript hash (32 B)",
        "5. SERVER_AUTH   -> Session ready · 16-digit Safety Number derived",
      ].join("\n"),
      footnote: "Verified in CI with EC0_REQUIRE_NATIVE_RUST=1, cargo-audit, cargo-deny, and nightly envelope/VFS fuzzing.",
    },
    aead: {
      code: [
        "Header (41 B)    -> [epoch: u32][seq: u64][frame_type: u8][flags: u16][len: u32]",
        "Cipher           -> RFC 8439 ChaCha20-Poly1305 (libec0_core.so JNI)",
        "Nonce            -> 96-bit monotonic sequence bound to direction & epoch",
        "Key Rotation     -> FRAME_KEY_UPDATE ratchets send/recv keys via HKDF-SHA256",
        "Replay Guard     -> Strict monotonic counter + 64-entry timestamp window",
      ].join("\n"),
      footnote: "Any single-bit tamper in header AAD or ciphertext aborts the session before application dispatch.",
    },
    relay: {
      code: [
        "Room Token       -> SHA256(\"ec0-blind-relay-room-v1:\" || min(idA,idB) || \":\" || max(idA,idB))",
        "Rendezvous       -> EC0-RELAY-V1 <64-hex-room> <role: I|R> [auth_token]",
        "Relay Response   -> PAIRED\\r\\n (stateless bidirectional TCP splice)",
        "Inside Tunnel    -> Exact same ML-KEM-768 + X25519 + Ed25519 AEAD session",
        "Relay Visibility -> Opaque ciphertext bytes and connection timing only",
      ].join("\n"),
      footnote: "Self-hostable Rust binary (ec0-relay) with Docker and systemd service definitions in packaging/.",
    },
  };

  const INSTALL_SNIPPETS = {
    deb: [
      "# Download the latest .deb from GitHub Releases and install",
      "sudo apt install ./ec0_*_amd64.deb",
      "",
      "# Optional: enable Wayland/X11 clipboard and phone drive mount",
      "sudo apt install wl-clipboard xclip gvfs gvfs-backends",
    ].join("\n"),
    rpm: [
      "# Download the latest .rpm from GitHub Releases and install",
      "sudo dnf install ./ec0-*.x86_64.rpm",
      "",
      "# Optional: enable Wayland/X11 clipboard and phone drive mount",
      "sudo dnf install wl-clipboard xclip gvfs gvfs-dav",
    ].join("\n"),
    appimage: [
      "# Make the downloaded AppImage executable and launch",
      "chmod +x ec0-*.AppImage",
      "./ec0-*.AppImage",
    ].join("\n"),
    android: [
      "# Direct / F-Droid APK (full feature set: arm64-v8a + x86_64 Rust JNI)",
      "adb install ec0-direct-release.apk",
      "",
      "# Verify release checksum before installing",
      "sha256sum -c SHA256SUMS --ignore-missing",
    ].join("\n"),
    mcp: [
      "# Install the static Rust ec0-mcp server (sub-ms startup, 25 tools)",
      "bash packaging/mcp/install-mcp.sh",
      "",
      "# Connect Claude Code in one line (or copy JSON from ec0 Power Mode)",
      "claude mcp add ec0 -- ~/.local/bin/ec0-mcp",
    ].join("\n"),
    relay: [
      "# Build and run your own zero-knowledge off-LAN relay with Docker",
      "docker build -f packaging/relay/Dockerfile -t ec0-relay .",
      "docker run -d --name ec0-relay --restart unless-stopped \\",
      "  -p 53330:53330 \\",
      "  -e EC0_RELAY_AUTH_TOKEN=\"replace-with-random-secret\" \\",
      "  ec0-relay",
    ].join("\n"),
  };

  let activeDevice = "pixel";
  let activeChannel = "clipboard";

  const deviceButtons = document.querySelectorAll("[data-device]");
  const channelButtons = document.querySelectorAll("[data-channel]");
  const railPixel = document.getElementById("rail-pixel");
  const railTablet = document.getElementById("rail-tablet");
  const pulsePixel = document.getElementById("pulse-pixel");
  const pulseTablet = document.getElementById("pulse-tablet");
  const nodePixelRect = document.querySelector("#node-pixel rect");
  const nodeTabletRect = document.querySelector("#node-tablet rect");
  const svgTransportLabel = document.getElementById("svg-transport-label");
  const pixelActionEl = document.getElementById("pixel-action");
  const tabletActionEl = document.getElementById("tablet-action");

  const inspectorKicker = document.getElementById("inspector-kicker");
  const inspectorTitle = document.getElementById("inspector-title");
  const inspectorDesc = document.getElementById("inspector-desc");
  const inspectorWire = document.getElementById("inspector-wire");
  const inspectorNative = document.getElementById("inspector-native");
  const inspectorTransport = document.getElementById("inspector-transport");

  function renderWorkbench() {
    const ch = CHANNELS[activeChannel] || CHANNELS.clipboard;
    const pixelOn = activeDevice === "pixel" || activeDevice === "both";
    const tabletOn = activeDevice === "tablet" || activeDevice === "both";

    railPixel.classList.toggle("rail-active", pixelOn);
    railTablet.classList.toggle("rail-active", tabletOn);
    pulsePixel.classList.toggle("pulse-active", pixelOn);
    pulseTablet.classList.toggle("pulse-active", tabletOn);
    nodePixelRect.classList.toggle("node-selected", pixelOn);
    nodeTabletRect.classList.toggle("node-selected", tabletOn);

    svgTransportLabel.textContent =
      activeDevice === "tablet"
        ? "Blind Relay · AEAD"
        : activeDevice === "both"
          ? "Parallel Fan-Out"
          : "LAN Direct · AEAD";

    pixelActionEl.textContent = pixelOn ? ch.pixelAction : "Standby session ready";
    tabletActionEl.textContent = tabletOn ? ch.tabletAction : "Standby session ready";

    const scopeLabel =
      activeDevice === "both"
        ? "All paired devices (2)"
        : activeDevice === "tablet"
          ? "Galaxy Tab S9"
          : "Pixel 9 Pro";

    inspectorKicker.textContent = `${ch.kicker} · ${scopeLabel}`;
    inspectorTitle.textContent = ch.title;
    inspectorDesc.textContent = ch.desc;
    inspectorWire.textContent = ch.wire;
    inspectorNative.textContent = ch.native;
    inspectorTransport.textContent = ch.transport;
  }

  deviceButtons.forEach((btn) => {
    btn.addEventListener("click", () => {
      activeDevice = btn.getAttribute("data-device") || "pixel";
      deviceButtons.forEach((b) => {
        const active = b === btn;
        b.classList.toggle("is-active", active);
        b.setAttribute("aria-selected", String(active));
      });
      renderWorkbench();
    });
  });

  channelButtons.forEach((btn) => {
    btn.addEventListener("click", () => {
      activeChannel = btn.getAttribute("data-channel") || "clipboard";
      channelButtons.forEach((b) => {
        const active = b === btn;
        b.classList.toggle("is-active", active);
        b.setAttribute("aria-selected", String(active));
      });
      renderWorkbench();
    });
  });

  // Protocol tabs
  const protoTabs = document.querySelectorAll("[data-proto]");
  const protoCode = document.getElementById("protocol-code");
  const protoFootnote = document.getElementById("protocol-footnote");

  protoTabs.forEach((tab) => {
    tab.addEventListener("click", () => {
      const key = tab.getAttribute("data-proto") || "handshake";
      const spec = PROTOCOL_VIEWS[key];
      if (!spec) return;
      protoTabs.forEach((t) => {
        const active = t === tab;
        t.classList.toggle("is-active", active);
        t.setAttribute("aria-selected", String(active));
      });
      protoCode.textContent = spec.code;
      protoFootnote.textContent = spec.footnote;
    });
  });

  // Install tabs + copy button
  const installTabs = document.querySelectorAll("[data-install]");
  const installCode = document.getElementById("install-code");
  const copyBtn = document.getElementById("copy-install-btn");
  let activeInstall = "deb";

  installTabs.forEach((tab) => {
    tab.addEventListener("click", () => {
      activeInstall = tab.getAttribute("data-install") || "deb";
      const snippet = INSTALL_SNIPPETS[activeInstall];
      if (!snippet) return;
      installTabs.forEach((t) => {
        const active = t === tab;
        t.classList.toggle("is-active", active);
        t.setAttribute("aria-selected", String(active));
      });
      installCode.textContent = snippet;
      copyBtn.textContent = "Copy command";
    });
  });

  copyBtn.addEventListener("click", async () => {
    const text = INSTALL_SNIPPETS[activeInstall] || "";
    try {
      await navigator.clipboard.writeText(text);
      copyBtn.textContent = "Copied";
      setTimeout(() => {
        copyBtn.textContent = "Copy command";
      }, 1800);
    } catch {
      copyBtn.textContent = "Select to copy";
    }
  });

  renderWorkbench();
})();
