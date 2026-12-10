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
  focusDnd: false,
  frameCount: 0,
  activeOtp: null,
  shelf: [],
  activeBenchGroup: "crypto",
  theme: localStorage.getItem("ec0-theme") || "light",
};

const $ = (id) => document.getElementById(id);

function escapeHtml(str) {
  return String(str)
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#39;");
}

function applyTheme(theme) {
  state.theme = theme;
  if (theme === "dark") {
    document.documentElement.setAttribute("data-theme", "dark");
    $("themeToggleLabel").textContent = "Paper";
  } else {
    document.documentElement.removeAttribute("data-theme");
    $("themeToggleLabel").textContent = "Ink";
  }
  localStorage.setItem("ec0-theme", theme);
}

function setAndroidToast(msg) {
  $("androidToast").textContent = msg;
}

function logWireFrame(kind, detail) {
  state.frameCount += 1;
  const tag = deterministicHexTag(`${state.frameCount}:${kind}:${detail}`, 6);
  const el = document.createElement("div");
  el.className = "wire-entry";

  const head = document.createElement("span");
  head.className = "mono";
  head.textContent = `#${String(state.frameCount).padStart(4, "0")} · ${kind}`;

  const body = document.createElement("span");
  body.textContent = `${detail} · tag:${tag}`;

  el.append(head, body);
  const log = $("wireLog");
  log.prepend(el);
  while (log.children.length > 18) {
    log.lastElementChild.remove();
  }
  $("frameCounter").textContent = `FRAMES: ${state.frameCount}`;
}

function handleIncomingSms(sender, body) {
  const code = extractOtpCode(sender, body);
  logWireFrame("NOTIFY_SYNC", `${sender}: ${body.slice(0, 44)}`);
  if (code) {
    state.activeOtp = code;
    $("otpHudCode").textContent = code;
    $("otpHud").classList.remove("hidden");
    setAndroidToast(`2FA OTP "${code}" extracted from ${sender} notification -> HUD shown on Linux.`);
  } else {
    setAndroidToast(`Notification from ${sender} ignored by OTP sniffer (no 2FA context/code).`);
  }
}

function autoTypeActiveOtp() {
  if (!state.activeOtp) return;
  const target = $("linuxOtpTarget");
  const code = state.activeOtp;
  target.value = "";
  target.focus();
  let i = 0;
  const tick = () => {
    if (i < code.length) {
      target.value += code[i];
      i += 1;
      setTimeout(tick, 45);
    } else {
      logWireFrame("OTP_AUTOTYPE", `Typed ${code.length} digits into active Linux window`);
      $("otpHud").classList.add("hidden");
      state.activeOtp = null;
      setAndroidToast("2FA code auto-typed on Linux and dismissed from HUD.");
    }
  };
  tick();
}

function renderShelf() {
  const list = $("clipboardShelf");
  $("shelfCount").textContent = `${state.shelf.length} / 20`;
  if (state.shelf.length === 0) {
    list.innerHTML = '<div class="shelf-empty">No clipboard items synced yet.</div>';
    return;
  }
  list.innerHTML = "";
  for (const item of state.shelf) {
    const row = document.createElement("div");
    row.className = item.sensitive ? "shelf-item sensitive" : "shelf-item";

    const txt = document.createElement("span");
    txt.className = "shelf-text mono";
    txt.textContent = item.sensitive ? `${item.text.slice(0, 14)}•••• (scrubbed in 45s)` : item.text;

    const meta = document.createElement("span");
    meta.className = "shelf-meta mono";
    meta.textContent = item.sensitive ? "SECRET" : item.origin;

    row.append(txt, meta);
    list.append(row);
  }
}

function pushClipboard(rawText, origin = "Android") {
  const text = rawText.trim();
  if (!text) return;
  const sensitive = isSensitiveClipboard(text);
  const entry = { id: `${Date.now()}-${Math.random()}`, text, origin, sensitive };
  state.shelf = pushClipboardShelf(state.shelf, entry, 20);
  renderShelf();
  logWireFrame(
    sensitive ? "CLIP_SENSITIVE" : "CLIP_SYNC",
    sensitive ? "Secret flagged (45 s auto-scrub)" : text.slice(0, 42)
  );
  if (sensitive) {
    setAndroidToast("Sensitive API key/secret detected — scheduled for 45 s auto-scrub.");
    setTimeout(() => {
      state.shelf = state.shelf.filter((item) => item.id !== entry.id);
      renderShelf();
      logWireFrame("CLIP_SCRUB", "Expired secret purged from Linux clipboard shelf");
    }, 45_000);
  } else {
    setAndroidToast(`Clipboard synced over AEAD channel (${text.length} chars).`);
  }
}

function toggleFocusDnd() {
  state.focusDnd = !state.focusDnd;
  const aBadge = $("androidFocusBadge");
  const lBadge = $("linuxFocusBadge");
  aBadge.textContent = state.focusDnd ? "FOCUS: DND" : "FOCUS: OFF";
  lBadge.textContent = state.focusDnd ? "DND: ACTIVE" : "DND: OFF";
  aBadge.classList.toggle("active", state.focusDnd);
  lBadge.classList.toggle("active", state.focusDnd);
  logWireFrame("FOCUS_SYNC", state.focusDnd ? "mode=dnd" : "mode=off");
  setAndroidToast(
    state.focusDnd
      ? "Bidirectional Focus/DND active on Android and Linux."
      : "Focus/DND cleared across paired devices."
  );
}

function simulateQuickShare() {
  const sha = deterministicHexTag("IMG_4821.dng:67108864", 12);
  logWireFrame("BULK_XFER", `IMG_4821.dng (64 MiB) · sha256:${sha}`);
  setAndroidToast(`64 MiB RAW transfer verified via Rust SHA-256 (sha256:${sha}…).`);
}

function ringPhone() {
  logWireFrame("FIND_MY_RING", "Override silent ringer on Pixel 9 Pro");
  setAndroidToast("Ring command delivered — Pixel 9 Pro ringing at max alarm volume.");
}

function runVfsCheck(path) {
  const res = isVfsRequestSafe(path, GRANTED_VFS_ROOTS);
  const el = $("vfsResult");
  if (res.allowed) {
    el.classList.remove("denied");
    el.textContent = `GRANTED: ${res.normalized} (inside ${res.matchedRoot})`;
    logWireFrame("VFS_ALLOW", res.normalized);
  } else {
    el.classList.add("denied");
    el.textContent = `403 BLOCKED: ${res.reason}`;
    logWireFrame("VFS_DENY", res.reason);
  }
}

function formatMetricValue(val, unit) {
  if (val >= 1000) return `${val.toLocaleString("en-US", { maximumFractionDigits: 1 })} ${unit}`;
  return `${val} ${unit}`;
}

function renderBenchmarks(groupId) {
  state.activeBenchGroup = groupId;
  const group = VERIFIED_BENCHMARK_GROUPS[groupId];
  if (!group) return;

  document.querySelectorAll("[data-bench-group]").forEach((btn) => {
    const active = btn.dataset.benchGroup === groupId;
    btn.classList.toggle("active", active);
    btn.setAttribute("aria-selected", String(active));
  });

  $("benchSummary").textContent = group.summary;
  const grid = $("benchGrid");
  grid.innerHTML = "";

  for (const metric of group.metrics) {
    const delta = computeHybridDelta(metric);
    const widths = computeBarWidths(metric);

    const card = document.createElement("article");
    card.className = "bench-card";
    card.innerHTML = `
      <div class="bench-card-head">
        <div>
          <h3>${escapeHtml(metric.title)}</h3>
          <p class="bench-subtitle">${escapeHtml(metric.subtitle)}</p>
        </div>
        <span class="bench-delta ${delta.improved ? "improved" : ""}">${escapeHtml(delta.label)}</span>
      </div>
      <div class="bench-bars">
        <div class="bar-row">
          <div class="bar-label-line">
            <span class="bar-series">Production Hybrid (PR #40)</span>
            <span class="bar-val">${escapeHtml(formatMetricValue(metric.hybrid.value, metric.unit))}</span>
          </div>
          <div class="bar-track"><div class="bar-fill hybrid" style="width:${widths.hybrid.toFixed(1)}%"></div></div>
          <div class="bar-note">${escapeHtml(metric.hybrid.note)}</div>
        </div>
        <div class="bar-row">
          <div class="bar-label-line">
            <span class="bar-series">Pure Kotlin Baseline</span>
            <span class="bar-val">${escapeHtml(formatMetricValue(metric.kotlin.value, metric.unit))}</span>
          </div>
          <div class="bar-track"><div class="bar-fill kotlin" style="width:${widths.kotlin.toFixed(1)}%"></div></div>
          <div class="bar-note">${escapeHtml(metric.kotlin.note)}</div>
        </div>
        <div class="bar-row">
          <div class="bar-label-line">
            <span class="bar-series">Pure Rust Experiment (PR #41)</span>
            <span class="bar-val">${escapeHtml(formatMetricValue(metric.rust.value, metric.unit))}</span>
          </div>
          <div class="bar-track"><div class="bar-fill rust" style="width:${widths.rust.toFixed(1)}%"></div></div>
          <div class="bar-note">${escapeHtml(metric.rust.note)}</div>
        </div>
      </div>
      <p class="bench-caveat">${escapeHtml(metric.caveat)}</p>
    `;
    grid.append(card);
  }
}

/* Command Palette */
const PALETTE_COMMANDS = [
  { label: "Trigger Google 2FA OTP (G-482910)", tag: "SANDBOX", run: () => handleIncomingSms("Google", "G-482910 is your Google verification code.") },
  { label: "Auto-Type Active 2FA Code on Linux", tag: "OTP", run: () => autoTypeActiveOtp() },
  { label: "Toggle Bidirectional Focus / DND", tag: "FOCUS", run: () => toggleFocusDnd() },
  { label: "Test VFS Path Traversal Attack (../../etc/passwd)", tag: "SECURITY", run: () => { $("vfsPathInput").value = "/storage/emulated/0/DCIM/../../etc/passwd"; runVfsCheck($("vfsPathInput").value); } },
  { label: "Push Sensitive API Secret (45 s Auto-Scrub)", tag: "CLIPBOARD", run: () => pushClipboard("sk-proj9821ec0auditverifiedsecret1234", "Android") },
  { label: "View Crypto & Protocol Benchmarks", tag: "BENCH", run: () => { renderBenchmarks("crypto"); $("benchmarks").scrollIntoView({ behavior: "smooth" }); } },
  { label: "View Daemon RAM & CLI Startup Benchmarks", tag: "BENCH", run: () => { renderBenchmarks("footprint"); $("benchmarks").scrollIntoView({ behavior: "smooth" }); } },
  { label: "View Raw MiB Package & APK Sizes", tag: "BENCH", run: () => { renderBenchmarks("packages"); $("benchmarks").scrollIntoView({ behavior: "smooth" }); } },
  { label: "Toggle Paper / Ink Color Theme", tag: "THEME", run: () => applyTheme(state.theme === "dark" ? "light" : "dark") },
];

function renderPalette(query = "") {
  const q = query.trim().toLowerCase();
  const list = $("paletteList");
  list.innerHTML = "";
  const matches = PALETTE_COMMANDS.filter(
    (c) => c.label.toLowerCase().includes(q) || c.tag.toLowerCase().includes(q)
  );
  for (const cmd of matches) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "palette-item";
    btn.innerHTML = `<span>${escapeHtml(cmd.label)}</span><small>${escapeHtml(cmd.tag)}</small>`;
    btn.addEventListener("click", () => {
      closePalette();
      cmd.run();
    });
    list.append(btn);
  }
}

function openPalette() {
  $("paletteBackdrop").classList.remove("hidden");
  const input = $("paletteSearch");
  input.value = "";
  renderPalette("");
  input.focus();
}

function closePalette() {
  $("paletteBackdrop").classList.add("hidden");
}

function init() {
  applyTheme(state.theme);
  renderBenchmarks("crypto");
  renderShelf();

  $("themeToggleBtn").addEventListener("click", () =>
    applyTheme(state.theme === "dark" ? "light" : "dark")
  );
  $("openPaletteBtn").addEventListener("click", openPalette);
  $("paletteBackdrop").addEventListener("click", (e) => {
    if (e.target === $("paletteBackdrop")) closePalette();
  });
  $("paletteSearch").addEventListener("input", (e) => renderPalette(e.target.value));

  document.addEventListener("keydown", (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k") {
      e.preventDefault();
      openPalette();
    } else if (e.key === "Escape") {
      closePalette();
    }
  });

  document.querySelectorAll("[data-otp-preset]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const preset = btn.dataset.otpPreset;
      if (preset === "google") {
        handleIncomingSms("Google", "G-482910 is your Google verification code.");
      } else if (preset === "bank") {
        handleIncomingSms("Bank Alert", "Your login OTP is 739-204. Do not share.");
      } else {
        handleIncomingSms("Messages", "Meet me at 123456 tomorrow after work.");
      }
    });
  });

  $("sendCustomSmsBtn").addEventListener("click", () => {
    const val = $("customSmsInput").value.trim();
    if (val) {
      handleIncomingSms("Custom SMS", val);
      $("customSmsInput").value = "";
    }
  });

  $("autoTypeOtpBtn").addEventListener("click", autoTypeActiveOtp);

  $("sendClipBtn").addEventListener("click", () => {
    const val = $("clipInput").value;
    if (val.trim()) {
      pushClipboard(val, "Android");
      $("clipInput").value = "";
    }
  });

  $("pushLinkBtn").addEventListener("click", () =>
    pushClipboard("https://github.com/ARYAN007H/Ec0/pull/40", "Android")
  );
  $("pushSecretBtn").addEventListener("click", () =>
    pushClipboard("sk-proj9821ec0auditverifiedsecret1234", "Android")
  );

  $("toggleDndBtn").addEventListener("click", toggleFocusDnd);
  $("sendFileBtn").addEventListener("click", simulateQuickShare);
  $("ringPhoneBtn").addEventListener("click", ringPhone);

  $("checkVfsBtn").addEventListener("click", () => runVfsCheck($("vfsPathInput").value));
  $("vfsValidPreset").addEventListener("click", () => {
    $("vfsPathInput").value = "/storage/emulated/0/DCIM/Camera/IMG_4821.dng";
    runVfsCheck($("vfsPathInput").value);
  });
  $("vfsAttackPreset").addEventListener("click", () => {
    $("vfsPathInput").value = "/storage/emulated/0/DCIM/../../etc/passwd";
    runVfsCheck($("vfsPathInput").value);
  });

  document.querySelectorAll("[data-bench-group]").forEach((btn) => {
    btn.addEventListener("click", () => renderBenchmarks(btn.dataset.benchGroup));
  });
}

init();
