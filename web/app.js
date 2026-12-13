import {
  extractOtpCode,
  isSensitiveClipboard,
  isVfsRequestSafe,
  pushClipboardShelf,
  VERIFIED_BENCHMARK_GROUPS,
  computeHybridDelta,
  computeBarWidths,
} from "./core-logic.mjs";

const state = {
  theme: "dark",
  mirror: false,
  sidecar: false,
  ucEdge: "right",
  camera: false,
  cameraFront: false,
  cameraMic: true,
  clipAuto: true,
  focus: "off",
  ringing: false,
  activeBench: "crypto",
  activeSurface: "laptop", // "laptop" | "phone"
  phoneCursorX: 12,
  phoneCursorY: 50,
  shelf: [
    { text: "https://github.com/ARYAN007H/Ec0", origin: "ThinkPad" },
    { text: "Your verification code is 482-910", origin: "Pixel 9" },
  ],
};

const $ = (id) => document.getElementById(id);

let toastTimer = null;
function showToast(msg) {
  const el = $("toast");
  if (!el) return;
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add("hidden"), 2600);
}

// ---- Theme Toggle ----
$("themeToggleBtn").addEventListener("click", () => {
  state.theme = state.theme === "dark" ? "light" : "dark";
  document.documentElement.setAttribute("data-theme", state.theme);
  $("themeToggleLabel").textContent = state.theme === "dark" ? "Light" : "Dark";
});

// ---- Top Tabs ----
document.querySelectorAll(".nav-tab").forEach((btn) => {
  btn.addEventListener("click", () => {
    const target = btn.dataset.tab;
    document.querySelectorAll(".nav-tab").forEach((b) => {
      const on = b === btn;
      b.classList.toggle("active", on);
      b.setAttribute("aria-selected", String(on));
    });
    document.querySelectorAll(".panel").forEach((p) => {
      p.classList.toggle("active", p.id === `panel-${target}`);
    });
  });
});

// ---- Control Center Actions ----
function renderControlTiles() {
  // Screen Mirror
  $("tile-mirror").classList.toggle("active-tile", state.mirror);
  $("mirrorStatus").textContent = state.mirror ? "Live · 60fps H.264" : "Off";
  $("mirrorToggleBtn").textContent = state.mirror ? "Stop" : "Mirror";
  $("mirrorToggleBtn").classList.toggle("stop", state.mirror);

  // Sidecar
  $("tile-sidecar").classList.toggle("active-tile", state.sidecar);
  $("sidecarStatus").textContent = state.sidecar ? "Extended · 1920×1080" : "Use phone as 2nd screen";
  $("sidecarToggleBtn").textContent = state.sidecar ? "Stop" : "Extend";
  $("sidecarToggleBtn").classList.toggle("stop", state.sidecar);

  // Universal Control
  const ucOn = state.ucEdge !== "off";
  $("tile-uc").classList.toggle("active-tile", ucOn);
  $("ucStatus").textContent =
    state.ucEdge === "left"
      ? "Phone on left · enters RIGHT"
      : state.ucEdge === "right"
        ? "Phone on right · enters LEFT"
        : "Off";
  document.querySelectorAll("[data-edge]").forEach((b) => {
    b.classList.toggle("active", b.dataset.edge === state.ucEdge);
  });

  // Camera
  $("tile-camera").classList.toggle("active-tile", state.camera);
  $("cameraStatus").textContent = state.camera
    ? `Live · 1080p (${state.cameraFront ? "Front" : "Rear"})`
    : "Off";
  $("cameraToggleBtn").textContent = state.camera ? "Stop" : "Start";
  $("cameraToggleBtn").classList.toggle("stop", state.camera);
  $("cameraFlipBtn").classList.toggle("hidden", !state.camera);
  $("cameraMicBtn").classList.toggle("hidden", !state.camera);
  $("cameraMicBtn").textContent = state.cameraMic ? "Mic On" : "Muted";

  // Clipboard
  $("tile-clipboard").classList.toggle("active-tile", state.clipAuto);
  $("clipStatus").textContent = state.clipAuto ? "Auto-sync on" : "Paused";

  // Focus
  $("tile-focus").classList.toggle("active-tile", state.focus !== "off");
  $("focusStatus").textContent =
    state.focus === "work" ? "Work Focus" : state.focus === "dnd" ? "Do Not Disturb" : "Off";
  document.querySelectorAll("[data-focus]").forEach((b) => {
    b.classList.toggle("active", b.dataset.focus === state.focus);
  });

  // Ring Phone
  $("findPhoneBtn").textContent = state.ringing ? "Stop Ring" : "Ring Phone";

  // Stage visuals
  const canvas = $("stageCanvas");
  canvas.classList.toggle("phone-left", state.ucEdge === "left");

  const laptopGlow = $("laptopEdgeGlow");
  const phoneGlow = $("phoneEdgeGlow");
  laptopGlow.classList.toggle("hidden", !ucOn);
  phoneGlow.classList.toggle("hidden", !ucOn);
  if (state.ucEdge === "left") {
    laptopGlow.className = "edge-glow left";
    phoneGlow.className = "edge-glow right";
  } else {
    laptopGlow.className = "edge-glow right";
    phoneGlow.className = "edge-glow left";
  }

  const phoneBody = $("phoneScreen");
  phoneBody.classList.toggle("sidecar-mode", state.sidecar);
  phoneBody.classList.toggle("mirror-mode", state.mirror);

  if (state.sidecar) {
    $("phoneModeTag").textContent = "Sidecar 2nd Display";
    $("phoneSubLabel").textContent = "Extended Desktop (ec0-sidecar) · Touch enabled";
  } else if (state.mirror) {
    $("phoneModeTag").textContent = "Mirroring Live";
    $("phoneSubLabel").textContent = "Interactive touch & keyboard active";
  } else if (state.ucEdge === "left") {
    $("phoneModeTag").textContent = "UC Ready";
    $("phoneSubLabel").textContent = "Laptop LEFT → Phone RIGHT edge";
  } else if (state.ucEdge === "right") {
    $("phoneModeTag").textContent = "UC Ready";
    $("phoneSubLabel").textContent = "Laptop RIGHT → Phone LEFT edge";
  } else {
    $("phoneModeTag").textContent = "Idle";
    $("phoneSubLabel").textContent = "Enable Mirror, Extend, or Universal Control";
  }

  $("stageHint").textContent =
    state.ucEdge === "left"
      ? "Move your pointer across the left edge of the laptop — it enters the right edge of the phone and continues left."
      : state.ucEdge === "right"
        ? "Move your pointer across the right edge of the laptop — it enters the left edge of the phone and continues right."
        : "Turn Universal Control to Left or Right to test opposite-edge cursor handoff.";
}

$("mirrorToggleBtn").addEventListener("click", () => {
  state.mirror = !state.mirror;
  if (state.mirror) state.sidecar = false;
  renderControlTiles();
  showToast(state.mirror ? "Screen Mirror started" : "Screen Mirror stopped");
});

$("sidecarToggleBtn").addEventListener("click", () => {
  state.sidecar = !state.sidecar;
  if (state.sidecar) state.mirror = false;
  renderControlTiles();
  showToast(state.sidecar ? "Extended Sidecar display active" : "Sidecar display stopped");
});

document.querySelectorAll("[data-edge]").forEach((btn) => {
  btn.addEventListener("click", () => {
    state.ucEdge = btn.dataset.edge;
    state.activeSurface = "laptop";
    $("phoneCursor").classList.add("hidden");
    $("laptopCursor").classList.remove("hidden");
    $("stageReadout").textContent = "Active: Laptop";
    renderControlTiles();
  });
});

$("cameraToggleBtn").addEventListener("click", () => {
  state.camera = !state.camera;
  renderControlTiles();
  showToast(state.camera ? "Phone Webcam streaming to /dev/video10" : "Phone Webcam stopped");
});

$("cameraFlipBtn").addEventListener("click", () => {
  state.cameraFront = !state.cameraFront;
  renderControlTiles();
});

$("cameraMicBtn").addEventListener("click", () => {
  state.cameraMic = !state.cameraMic;
  renderControlTiles();
});

$("clipAutoToggle").addEventListener("change", (e) => {
  state.clipAuto = e.target.checked;
  renderControlTiles();
});

$("clipSyncBtn").addEventListener("click", () => {
  showToast("Clipboard pushed to Pixel 9");
});

document.querySelectorAll("[data-focus]").forEach((btn) => {
  btn.addEventListener("click", () => {
    state.focus = btn.dataset.focus;
    renderControlTiles();
    showToast(`Focus synced: ${btn.textContent}`);
  });
});

$("findPhoneBtn").addEventListener("click", () => {
  state.ringing = !state.ringing;
  renderControlTiles();
  showToast(state.ringing ? "Ringing Pixel 9…" : "Find My Phone stopped");
});

let transferTimer = null;
$("sendFileQuickBtn").addEventListener("click", () => {
  const bar = $("transferBar");
  const fill = $("transferFill");
  const pctEl = $("transferPct");
  bar.classList.remove("hidden");
  let pct = 0;
  clearInterval(transferTimer);
  transferTimer = setInterval(() => {
    pct = Math.min(100, pct + 18);
    fill.style.width = `${pct}%`;
    pctEl.textContent = `${pct}%`;
    if (pct >= 100) {
      clearInterval(transferTimer);
      showToast("IMG_4821.dng sent (SHA-256 verified)");
      setTimeout(() => bar.classList.add("hidden"), 1200);
    }
  }, 140);
});

// ---- Interactive Opposite-Edge Universal Control Demo ----
const laptopScreen = $("laptopScreen");
const phoneScreen = $("phoneScreen");
const laptopCursor = $("laptopCursor");
const phoneCursor = $("phoneCursor");

laptopScreen.addEventListener("mousemove", (e) => {
  const rect = laptopScreen.getBoundingClientRect();
  const relX = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  const relY = Math.max(0, Math.min(1, (e.clientY - rect.top) / rect.height));
  laptopCursor.style.left = `${(relX * 100).toFixed(1)}%`;
  laptopCursor.style.top = `${(relY * 100).toFixed(1)}%`;
  laptopCursor.classList.remove("hidden");

  if (state.ucEdge === "right" && relX >= 0.94) {
    // Laptop RIGHT edge -> Phone LEFT edge (opposite!)
    state.activeSurface = "phone";
    laptopCursor.classList.add("hidden");
    phoneCursor.classList.remove("hidden");
    phoneCursor.style.left = "6%";
    phoneCursor.style.top = `${(relY * 100).toFixed(1)}%`;
    $("stageReadout").textContent = "Handoff: Laptop RIGHT → Phone LEFT";
  } else if (state.ucEdge === "left" && relX <= 0.06) {
    // Laptop LEFT edge -> Phone RIGHT edge (opposite!)
    state.activeSurface = "phone";
    laptopCursor.classList.add("hidden");
    phoneCursor.classList.remove("hidden");
    phoneCursor.style.left = "94%";
    phoneCursor.style.top = `${(relY * 100).toFixed(1)}%`;
    $("stageReadout").textContent = "Handoff: Laptop LEFT → Phone RIGHT";
  } else {
    state.activeSurface = "laptop";
    phoneCursor.classList.add("hidden");
    $("stageReadout").textContent = "Active: Laptop";
  }
});

phoneScreen.addEventListener("mousemove", (e) => {
  const rect = phoneScreen.getBoundingClientRect();
  const relX = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  const relY = Math.max(0, Math.min(1, (e.clientY - rect.top) / rect.height));
  phoneCursor.classList.remove("hidden");
  laptopCursor.classList.add("hidden");
  phoneCursor.style.left = `${(relX * 100).toFixed(1)}%`;
  phoneCursor.style.top = `${(relY * 100).toFixed(1)}%`;

  if (state.ucEdge === "right" && relX <= 0.06) {
    $("stageReadout").textContent = "Returning: Phone LEFT → Laptop RIGHT";
  } else if (state.ucEdge === "left" && relX >= 0.94) {
    $("stageReadout").textContent = "Returning: Phone RIGHT → Laptop LEFT";
  } else {
    $("stageReadout").textContent = "Active: Pixel 9";
  }
});

// ---- Clipboard & 2FA Tab ----
function renderShelf() {
  const list = $("shelfList");
  list.innerHTML = "";
  state.shelf.forEach((item) => {
    const li = document.createElement("li");
    li.className = "shelf-item";
    const textSpan = document.createElement("span");
    textSpan.className = "shelf-text";
    textSpan.textContent = item.text;
    const originSpan = document.createElement("span");
    originSpan.className = "shelf-origin mono";
    originSpan.textContent = item.origin;
    li.append(textSpan, originSpan);
    list.appendChild(li);
  });
}

$("clipForm").addEventListener("submit", (e) => {
  e.preventDefault();
  const raw = $("clipInput").value.trim();
  if (!raw) return;
  state.shelf = pushClipboardShelf(state.shelf, { text: raw, origin: "Synced" });
  renderShelf();

  const otp = extractOtpCode("", raw);
  $("otpBanner").classList.toggle("hidden", !otp);
  if (otp) $("otpCodeValue").textContent = otp;

  const sensitive = isSensitiveClipboard(raw);
  $("secretNotice").classList.toggle("hidden", !sensitive);

  $("clipInput").value = "";
  showToast(otp ? `OTP ${otp} ready` : "Clipboard synced");
});

$("copyOtpBtn").addEventListener("click", () => {
  showToast(`Copied ${$("otpCodeValue").textContent}`);
});

$("clearShelfBtn").addEventListener("click", () => {
  state.shelf = [];
  renderShelf();
});

// ---- Phone Drive VFS Path Guard ----
const GRANTED_ROOTS = ["/storage/emulated/0/DCIM", "/storage/emulated/0/Download"];
function evaluateVfs(path) {
  const res = isVfsRequestSafe(path, GRANTED_ROOTS);
  const box = $("vfsResult");
  box.className = `vfs-result ${res.allowed ? "allowed" : "blocked"}`;
  $("vfsStatus").textContent = res.allowed ? "Allowed" : "Blocked";
  $("vfsDetail").textContent = res.allowed ? res.normalized : res.reason;
}

$("vfsForm").addEventListener("submit", (e) => {
  e.preventDefault();
  evaluateVfs($("vfsInput").value);
});

document.querySelectorAll(".path-chip").forEach((btn) => {
  btn.addEventListener("click", () => {
    $("vfsInput").value = btn.dataset.path;
    evaluateVfs(btn.dataset.path);
  });
});

// ---- Engine Benchmarks Tab ----
function renderBenchmarks() {
  const group = VERIFIED_BENCHMARK_GROUPS[state.activeBench];
  const grid = $("benchGrid");
  grid.innerHTML = "";

  group.metrics.forEach((metric) => {
    const delta = computeHybridDelta(metric);
    const widths = computeBarWidths(metric);

    const card = document.createElement("article");
    card.className = "bench-card";

    const top = document.createElement("div");
    top.className = "bench-top";
    const h3 = document.createElement("h3");
    h3.textContent = metric.title;
    const badge = document.createElement("span");
    badge.className = "bench-delta mono";
    badge.textContent = delta.label;
    top.append(h3, badge);
    card.appendChild(top);

    const rows = [
      ["Rust + Kotlin", metric.hybrid.value, widths.hybrid, "hybrid"],
      ["Pure Rust", metric.rust.value, widths.rust, "rust"],
      ["Pure Kotlin", metric.kotlin.value, widths.kotlin, "kotlin"],
    ];

    rows.forEach(([label, value, width, cls]) => {
      const row = document.createElement("div");
      row.className = "bar-row";

      const l = document.createElement("span");
      l.className = "bar-label";
      l.textContent = label;

      const track = document.createElement("div");
      track.className = "bar-track";
      const fill = document.createElement("div");
      fill.className = `bar-fill ${cls}`;
      fill.style.width = `${width.toFixed(1)}%`;
      track.appendChild(fill);

      const v = document.createElement("span");
      v.className = "bar-val mono";
      v.textContent = `${value} ${metric.unit}`;

      row.append(l, track, v);
      card.appendChild(row);
    });

    grid.appendChild(card);
  });
}

document.querySelectorAll("[data-bench]").forEach((btn) => {
  btn.addEventListener("click", () => {
    state.activeBench = btn.dataset.bench;
    document.querySelectorAll("[data-bench]").forEach((b) => {
      b.classList.toggle("active", b === btn);
    });
    renderBenchmarks();
  });
});

// ---- Initial Render ----
renderControlTiles();
renderShelf();
evaluateVfs($("vfsInput").value);
renderBenchmarks();
