import {
  extractOtpCode,
  isSensitiveClipboard,
  isVfsRequestSafe,
  pushClipboardShelf,
  deterministicHexTag,
  VERIFIED_BENCHMARK_GROUPS,
  computeHybridDelta,
  computeBarWidths,
} from "./core-logic.mjs";

const GRANTED_VFS_ROOTS = ["/storage/emulated/0/DCIM", "/storage/emulated/0/Download"];

const state = {
  theme: "dark",
  frameCounter: 1,
  dnd: false,
  vfsMounted: true,
  activeBenchTab: "crypto",
  otpCode: null,
  otpTimerSec: 0,
  otpInterval: null,
  shelf: [
    {
      text: "cargo build --release --manifest-path rust-core/Cargo.toml -p ec0-ffi",
      origin: "ThinkPad Linux",
      sensitive: false,
    },
    {
      text: "https://github.com/ARYAN007H/Ec0/pull/40",
      origin: "Pixel 9 Pro",
      sensitive: false,
    },
  ],
  audits: [
    {
      kind: "ok",
      text: "HANDSHAKE ML-KEM-768 + X25519 verified (274.0 µs Rust JNI)",
      meta: "counter=0",
    },
    {
      kind: "ok",
      text: "MOUNT ~/Ec0-Phone loopback WebDAV ready via ec0d (2.74 MB RSS)",
      meta: "127.0.0.1:53320",
    },
  ],
};

// --- DOM refs ---
const el = {
  themeToggle: document.getElementById("themeToggle"),
  heroFrameBadge: document.getElementById("heroFrameBadge"),
  heroSasCode: document.getElementById("heroSasCode"),
  copySasBtn: document.getElementById("copySasBtn"),
  heroSendOtpBtn: document.getElementById("heroSendOtpBtn"),
  heroToggleDndBtn: document.getElementById("heroToggleDndBtn"),
  heroStatusLine: document.getElementById("heroStatusLine"),
  wireCounter: document.getElementById("wireCounter"),
  wireTag: document.getElementById("wireTag"),
  wireDndState: document.getElementById("wireDndState"),
  androidDndTile: document.getElementById("androidDndTile"),
  androidDndLabel: document.getElementById("androidDndLabel"),
  androidWebdavTile: document.getElementById("androidWebdavTile"),
  androidWebdavLabel: document.getElementById("androidWebdavLabel"),
  linuxDndBtn: document.getElementById("linuxDndBtn"),
  androidComposerForm: document.getElementById("androidComposerForm"),
  androidMessageInput: document.getElementById("androidMessageInput"),
  linuxOtpHud: document.getElementById("linuxOtpHud"),
  otpHudCode: document.getElementById("otpHudCode"),
  otpHudSource: document.getElementById("otpHudSource"),
  otpCountdown: document.getElementById("otpCountdown"),
  otpCopyBtn: document.getElementById("otpCopyBtn"),
  otpAutoTypeBtn: document.getElementById("otpAutoTypeBtn"),
  otpDismissBtn: document.getElementById("otpDismissBtn"),
  shelfCount: document.getElementById("shelfCount"),
  clipboardShelfList: document.getElementById("clipboardShelfList"),
  wireAuditList: document.getElementById("wireAuditList"),
  resetDemoBtn: document.getElementById("resetDemoBtn"),
  benchGrid: document.getElementById("benchGrid"),
  benchGroupSummary: document.getElementById("benchGroupSummary"),
  paletteBackdrop: document.getElementById("paletteBackdrop"),
  paletteInput: document.getElementById("paletteInput"),
  paletteList: document.getElementById("paletteList"),
  openPaletteHero: document.getElementById("openPaletteHero"),
  openPaletteDemo: document.getElementById("openPaletteDemo"),
};

function setHeroStatus(msg) {
  if (el.heroStatusLine) el.heroStatusLine.textContent = msg;
}

function advanceWireFrame(summary, kind = "ok") {
  state.frameCounter += 1;
  const counterLabel = `#${String(state.frameCounter).padStart(4, "0")}`;
  const tag = deterministicHexTag(`${state.frameCounter}:${summary}`, 8);
  el.wireCounter.textContent = counterLabel;
  el.wireTag.textContent = tag;
  el.heroFrameBadge.innerHTML = `Frame ${counterLabel}<br />AEAD OK`;
  state.audits.unshift({
    kind,
    text: summary,
    meta: `tag:${tag.slice(0, 8)}`,
  });
  state.audits = state.audits.slice(0, 8);
  renderAudits();
}

function renderShelf() {
  el.shelfCount.textContent = String(state.shelf.length);
  el.clipboardShelfList.innerHTML = "";
  state.shelf.forEach((item) => {
    const row = document.createElement("div");
    row.className = "shelf-item";

    const left = document.createElement("div");
    left.style.minWidth = "0";

    const textEl = document.createElement("div");
    textEl.className = "shelf-text mono";
    textEl.textContent = item.sensitive
      ? "•••••••••••••••••••• (scrubbed sensitive token)"
      : item.text;

    const originEl = document.createElement("div");
    originEl.className = "shelf-origin";
    originEl.textContent = item.sensitive
      ? `${item.origin} · auto-cleared from cross-device sync`
      : `${item.origin} · synced over AEAD`;

    left.appendChild(textEl);
    left.appendChild(originEl);

    const btn = document.createElement("button");
    btn.className = "btn btn-ghost";
    btn.type = "button";
    btn.textContent = item.sensitive ? "Blocked" : "Copy";
    btn.disabled = item.sensitive;
    btn.addEventListener("click", () => {
      copyText(item.text, "Copied shelf item to clipboard.");
    });

    row.appendChild(left);
    row.appendChild(btn);
    el.clipboardShelfList.appendChild(row);
  });
}

function renderAudits() {
  el.wireAuditList.innerHTML = "";
  state.audits.forEach((a) => {
    const row = document.createElement("div");
    row.className = `audit-row ${a.kind}`;
    const msg = document.createElement("span");
    msg.textContent = a.text;
    const meta = document.createElement("span");
    meta.style.opacity = "0.75";
    meta.style.whiteSpace = "nowrap";
    meta.textContent = a.meta;
    row.appendChild(msg);
    row.appendChild(meta);
    el.wireAuditList.appendChild(row);
  });
}

function renderDnd() {
  el.androidDndTile.setAttribute("aria-pressed", String(state.dnd));
  el.androidDndLabel.textContent = state.dnd ? "ON" : "OFF";
  el.linuxDndBtn.textContent = state.dnd ? "Focus DND: On" : "Focus DND: Off";
  el.wireDndState.textContent = state.dnd ? "On (Synced)" : "Off";
}

function toggleDnd(source = "Android") {
  state.dnd = !state.dnd;
  renderDnd();
  advanceWireFrame(`FOCUS_SYNC from ${source} → DND=${state.dnd ? "ENABLED" : "DISABLED"}`);
  setHeroStatus(`Focus / Do Not Disturb ${state.dnd ? "enabled" : "disabled"} across both devices.`);
}

function showOtpHud(code, sourceLabel) {
  state.otpCode = code;
  state.otpTimerSec = 60;
  el.otpHudCode.textContent = code;
  el.otpHudSource.innerHTML = `${sourceLabel} · Auto-clearing in <span class="mono" id="otpCountdown">60s</span>`;
  el.linuxOtpHud.classList.add("visible");

  if (state.otpInterval) clearInterval(state.otpInterval);
  state.otpInterval = setInterval(() => {
    state.otpTimerSec -= 1;
    const cd = document.getElementById("otpCountdown");
    if (cd) cd.textContent = `${Math.max(0, state.otpTimerSec)}s`;
    if (state.otpTimerSec <= 0) {
      dismissOtpHud("OTP HUD expired after 60s window.");
    }
  }, 1000);
}

function dismissOtpHud(reason) {
  if (state.otpInterval) clearInterval(state.otpInterval);
  state.otpInterval = null;
  state.otpCode = null;
  el.linuxOtpHud.classList.remove("visible");
  if (reason) setHeroStatus(reason);
}

function sendFromAndroid(title, body) {
  const raw = body.trim();
  if (!raw) return;

  const sensitive = isSensitiveClipboard(raw);
  const otp = sensitive ? null : extractOtpCode(title, raw);

  state.shelf = pushClipboardShelf(state.shelf, {
    text: raw,
    origin: title || "Pixel 9 Pro",
    sensitive,
  });
  renderShelf();

  if (sensitive) {
    advanceWireFrame(`SCRUBBER blocked sensitive secret from Android clipboard sync`, "blocked");
    setHeroStatus("Sensitive token detected — kept local on Android and masked on Linux.");
    return;
  }

  if (otp) {
    showOtpHud(otp, `2FA Code from ${title || "Android"}`);
    advanceWireFrame(`OTP_SNIFFER extracted ${otp} via zero-regex Rust parser`);
    setHeroStatus(`Encrypted 2FA code ${otp} delivered to Linux Auto-Type HUD.`);
  } else {
    advanceWireFrame(`CLIPBOARD_SYNC (${raw.length} bytes) Android → Linux`);
    setHeroStatus(`Synced ${raw.length} bytes from Android to Linux clipboard shelf.`);
  }
}

function handleVfsTransfer(rawPath, sizeLabel) {
  if (!state.vfsMounted) {
    advanceWireFrame(`VFS_REJECTED: ~/Ec0-Phone loopback mount paused by user`, "blocked");
    setHeroStatus("VFS mount is paused. Toggle VFS Mount on Android to resume.");
    return;
  }
  const verdict = isVfsRequestSafe(rawPath, GRANTED_VFS_ROOTS);
  if (!verdict.allowed) {
    advanceWireFrame(`VFS_GUARD BLOCKED "${rawPath}" — ${verdict.reason}`, "blocked");
    setHeroStatus(`Security block: VfsPathGuard rejected traversal path "${rawPath}".`);
    return;
  }
  const digest = deterministicHexTag(rawPath, 16);
  const name = rawPath.split("/").pop();
  advanceWireFrame(`FILE_DROP ${name} (${sizeLabel}) SHA-256:${digest.slice(0, 12)}… verified`, "ok");
  setHeroStatus(`Verified ${name} (${sizeLabel}) over ChaCha20-Poly1305 & SHA-256.`);
}

function copyText(text, statusMsg) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).catch(() => {});
  }
  setHeroStatus(statusMsg);
}

// --- Verified 3-Way Benchmarks Renderer ---
function renderBenchmarks(tabId) {
  state.activeBenchTab = tabId;
  const group = VERIFIED_BENCHMARK_GROUPS[tabId] || VERIFIED_BENCHMARK_GROUPS.crypto;
  el.benchGroupSummary.textContent = group.summary;

  document.querySelectorAll("[data-bench-tab]").forEach((btn) => {
    btn.setAttribute("aria-selected", String(btn.dataset.benchTab === tabId));
  });

  el.benchGrid.innerHTML = "";
  group.metrics.forEach((metric) => {
    const delta = computeHybridDelta(metric);
    const widths = computeBarWidths(metric);

    const card = document.createElement("article");
    card.className = "bench-card";

    const betterHint = metric.better === "higher" ? "Higher is better" : "Lower is better";
    const seriesList = [
      { key: "kotlin", label: "Pure Kotlin (PR #40)", val: metric.kotlin.value, note: metric.kotlin.note, w: widths.kotlin },
      { key: "hybrid", label: "Hybrid Rust+Kotlin (PR #40)", val: metric.hybrid.value, note: metric.hybrid.note, w: widths.hybrid },
      { key: "rust", label: "Pure Rust (PR #41)", val: metric.rust.value, note: metric.rust.note, w: widths.rust },
    ];

    card.innerHTML = `
      <div class="bench-card-head">
        <div>
          <h3 class="bench-title">${metric.title}</h3>
          <div class="bench-sub">${metric.subtitle} · ${betterHint}</div>
        </div>
        <span class="delta-tag ${delta.improved ? "" : "tradeoff"}">${delta.label} vs Kotlin</span>
      </div>
      <div class="bar-group">
        ${seriesList
          .map(
            (s) => `
          <div class="bar-row" title="${s.note}">
            <div class="bar-meta">
              <span class="bar-series">${s.label}</span>
              <span class="bar-val">${s.val.toLocaleString("en-US")} ${metric.unit}</span>
            </div>
            <div class="bar-track">
              <div class="bar-fill ${s.key}" style="width: ${s.w.toFixed(1)}%"></div>
            </div>
          </div>`
          )
          .join("")}
      </div>
      <div class="bench-caveat">${metric.caveat}</div>
    `;
    el.benchGrid.appendChild(card);
  });
}

// --- Command Palette ---
const COMMANDS = [
  {
    name: "Trigger Google 2FA OTP Sync (G-482910)",
    hint: "OTP Sniffer",
    run: () => sendFromAndroid("Google", "G-482910 is your Google verification code."),
  },
  {
    name: "Toggle Focus / Do Not Disturb Sync",
    hint: "Focus Sync",
    run: () => toggleDnd("Command Palette"),
  },
  {
    name: "Copy Safety Number (4821 · 9043 · 1178 · 6502)",
    hint: "ec0-sas-v1",
    run: () => copyText(el.heroSasCode.textContent, "Safety Number copied to clipboard."),
  },
  {
    name: "Test VFS Path Traversal Attack (../../etc/passwd)",
    hint: "VfsPathGuard",
    run: () => handleVfsTransfer("/storage/emulated/0/DCIM/../../etc/passwd", "0 B"),
  },
  {
    name: "Send Encrypted RAW Photo (RAW_IMG_4821.dng)",
    hint: "SHA-256 Drop",
    run: () => handleVfsTransfer("/storage/emulated/0/DCIM/Camera/RAW_IMG_4821.dng", "18.4 MB"),
  },
  {
    name: "Switch Benchmarks to Daemon RAM & Startup",
    hint: "Benchmarks",
    run: () => {
      renderBenchmarks("footprint");
      document.getElementById("benchmarks").scrollIntoView({ behavior: "smooth" });
    },
  },
  {
    name: "Toggle Obsidian / Daylight Theme",
    hint: "Appearance",
    run: () => toggleTheme(),
  },
];

function renderPalette(query = "") {
  const q = query.trim().toLowerCase();
  el.paletteList.innerHTML = "";
  const matches = COMMANDS.filter(
    (c) => !q || c.name.toLowerCase().includes(q) || c.hint.toLowerCase().includes(q)
  );
  if (matches.length === 0) {
    const empty = document.createElement("div");
    empty.style.padding = "14px";
    empty.style.color = "var(--text-3)";
    empty.style.fontSize = "13px";
    empty.textContent = "No matching commands.";
    el.paletteList.appendChild(empty);
    return;
  }
  matches.forEach((cmd) => {
    const btn = document.createElement("button");
    btn.className = "palette-item";
    btn.type = "button";
    btn.innerHTML = `<span>${cmd.name}</span><span class="palette-hint">${cmd.hint}</span>`;
    btn.addEventListener("click", () => {
      closePalette();
      cmd.run();
    });
    el.paletteList.appendChild(btn);
  });
}

function openPalette() {
  el.paletteBackdrop.classList.add("open");
  el.paletteInput.value = "";
  renderPalette("");
  el.paletteInput.focus();
}

function closePalette() {
  el.paletteBackdrop.classList.remove("open");
}

function toggleTheme() {
  state.theme = state.theme === "dark" ? "light" : "dark";
  document.documentElement.setAttribute("data-theme", state.theme);
  el.themeToggle.textContent = state.theme === "dark" ? "Daylight" : "Obsidian";
}

// --- Event Wiring ---
el.themeToggle.addEventListener("click", toggleTheme);

el.copySasBtn.addEventListener("click", () => {
  copyText(el.heroSasCode.textContent, "Safety Number copied to clipboard.");
});

el.heroSendOtpBtn.addEventListener("click", () => {
  sendFromAndroid("Google", "G-482910 is your Google verification code.");
  document.getElementById("demo").scrollIntoView({ behavior: "smooth" });
});

el.heroToggleDndBtn.addEventListener("click", () => toggleDnd("Hero Quick Action"));
el.androidDndTile.addEventListener("click", () => toggleDnd("Android Quick Settings"));
el.linuxDndBtn.addEventListener("click", () => toggleDnd("Linux System Tray"));

el.androidWebdavTile.addEventListener("click", () => {
  state.vfsMounted = !state.vfsMounted;
  el.androidWebdavTile.setAttribute("aria-pressed", String(state.vfsMounted));
  el.androidWebdavLabel.textContent = state.vfsMounted ? "READY" : "PAUSED";
  advanceWireFrame(`VFS_MOUNT ~/Ec0-Phone ${state.vfsMounted ? "RESUMED" : "PAUSED"}`);
});

el.androidComposerForm.addEventListener("submit", (e) => {
  e.preventDefault();
  const val = el.androidMessageInput.value.trim();
  if (!val) return;
  sendFromAndroid("Pixel 9 Pro", val);
  el.androidMessageInput.value = "";
});

document.querySelectorAll("[data-preset]").forEach((btn) => {
  btn.addEventListener("click", () => {
    switch (btn.dataset.preset) {
      case "google-otp":
        sendFromAndroid("Google", "G-482910 is your Google verification code.");
        break;
      case "bank-otp":
        sendFromAndroid("Bank Security", "Your one-time login OTP is 739-204. Do not share.");
        break;
      case "snippet":
        sendFromAndroid("Termux", "ec0d --status && ls ~/Ec0-Phone/DCIM");
        break;
      case "secret":
        sendFromAndroid("Password Manager", "sk-live9482716450abcdef9876543210");
        break;
    }
  });
});

document.querySelectorAll("[data-vfs]").forEach((btn) => {
  btn.addEventListener("click", () => {
    handleVfsTransfer(btn.dataset.vfs, btn.dataset.size || "1.0 MB");
  });
});

el.otpCopyBtn.addEventListener("click", () => {
  if (!state.otpCode) return;
  copyText(state.otpCode, `Copied 2FA code ${state.otpCode} to Linux clipboard.`);
  advanceWireFrame(`OTP_HUD copied ${state.otpCode} to desktop clipboard`);
});

el.otpAutoTypeBtn.addEventListener("click", () => {
  if (!state.otpCode) return;
  const code = state.otpCode;
  advanceWireFrame(`OTP_HUD auto-typed ${code} into active Linux window (ydotool/xdotool)`);
  dismissOtpHud(`Auto-typed ${code} and wiped temporary OTP buffer.`);
});

el.otpDismissBtn.addEventListener("click", () => dismissOtpHud("Dismissed 2FA OTP HUD."));

el.resetDemoBtn.addEventListener("click", () => {
  dismissOtpHud();
  state.dnd = false;
  state.vfsMounted = true;
  state.frameCounter = 1;
  state.shelf = [
    {
      text: "cargo build --release --manifest-path rust-core/Cargo.toml -p ec0-ffi",
      origin: "ThinkPad Linux",
      sensitive: false,
    },
    {
      text: "https://github.com/ARYAN007H/Ec0/pull/40",
      origin: "Pixel 9 Pro",
      sensitive: false,
    },
  ];
  state.audits = [
    {
      kind: "ok",
      text: "HANDSHAKE ML-KEM-768 + X25519 verified (274.0 µs Rust JNI)",
      meta: "counter=0",
    },
    {
      kind: "ok",
      text: "MOUNT ~/Ec0-Phone loopback WebDAV ready via ec0d (2.74 MB RSS)",
      meta: "127.0.0.1:53320",
    },
  ];
  el.wireCounter.textContent = "#0001";
  el.wireTag.textContent = "9f4c2a18e7b30d51";
  el.heroFrameBadge.innerHTML = "Frame #0001<br />AEAD OK";
  el.androidWebdavTile.setAttribute("aria-pressed", "true");
  el.androidWebdavLabel.textContent = "READY";
  renderDnd();
  renderShelf();
  renderAudits();
  setHeroStatus("Sandbox reset to clean paired state.");
});

document.querySelectorAll("[data-bench-tab]").forEach((btn) => {
  btn.addEventListener("click", () => renderBenchmarks(btn.dataset.benchTab));
});

el.openPaletteHero.addEventListener("click", openPalette);
el.openPaletteDemo.addEventListener("click", openPalette);
el.paletteInput.addEventListener("input", (e) => renderPalette(e.target.value));
el.paletteBackdrop.addEventListener("click", (e) => {
  if (e.target === el.paletteBackdrop) closePalette();
});

window.addEventListener("keydown", (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k") {
    e.preventDefault();
    if (el.paletteBackdrop.classList.contains("open")) closePalette();
    else openPalette();
  } else if (e.key === "Escape" && el.paletteBackdrop.classList.contains("open")) {
    closePalette();
  }
});

// Initial render
renderDnd();
renderShelf();
renderAudits();
renderBenchmarks("crypto");
