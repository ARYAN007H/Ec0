import test from "node:test";
import assert from "node:assert/strict";
import {
  extractOtpCode,
  isSensitiveClipboard,
  isVfsRequestSafe,
  isInsideCanonicalRoot,
  pushClipboardShelf,
  computeHybridDelta,
  computeBarWidths,
  CI_RUN_META,
  VERIFIED_BENCHMARK_GROUPS,
} from "./core-logic.mjs";

test("extractOtpCode matches Rust and Kotlin OtpCodeExtractor behavior", () => {
  assert.equal(extractOtpCode("Google", "G-482910 is your Google verification code."), "482910");
  assert.equal(extractOtpCode("Bank", "Your login OTP is 739-204. Do not share."), "739204");
  assert.equal(extractOtpCode("Security", "Copyright 2025 sign-in code: 819204"), "819204");
  assert.equal(extractOtpCode("Chat", "Meet me at 123456 tomorrow"), null);
  assert.equal(extractOtpCode("Release", "2026 verification passed"), null);
});

test("isSensitiveClipboard detects API tokens and secrets", () => {
  assert.equal(isSensitiveClipboard("sk-proj1234567890abcdef123456"), true);
  assert.equal(isSensitiveClipboard("password=supersecret"), true);
  assert.equal(isSensitiveClipboard("https://github.com/ARYAN007H/Ec0"), false);
});

test("isVfsRequestSafe blocks directory traversal, sibling bypass, and empty-root counterexample", () => {
  const roots = ["/storage/emulated/0/DCIM", "/storage/emulated/0/Download"];
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM/Camera/IMG_4821.dng", roots).allowed, true);
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM/../../etc/passwd", roots).allowed, false);
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM_evil/secret.txt", roots).allowed, false);
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM/\u0000evil", roots).allowed, false);
  // Counterexample #2 regressions: empty root must NEVER authorize paths; "/" must remain reflexive.
  assert.equal(isInsideCanonicalRoot("", "/etc/passwd"), false);
  assert.equal(isInsideCanonicalRoot("/etc", ""), false);
  assert.equal(isInsideCanonicalRoot("/", "/"), true);
  assert.equal(isInsideCanonicalRoot("/", "/etc/passwd"), true);
});

test("pushClipboardShelf deduplicates and caps at 20 items", () => {
  let shelf = [];
  for (let i = 0; i < 25; i++) {
    shelf = pushClipboardShelf(shelf, { text: `clip-${i}`, origin: "Android" });
  }
  assert.equal(shelf.length, 20);
  assert.equal(shelf[0].text, "clip-24");
  const same = pushClipboardShelf(shelf, { text: "clip-24", origin: "Android" });
  assert.equal(same.length, 20);
  assert.equal(same[0].text, "clip-24");
});

test("verified benchmark deltas and raw MiB sizes match Run #49145511099 without zip/raw mixing", () => {
  assert.equal(CI_RUN_META.hybridRunId, "49145511099");
  assert.equal(CI_RUN_META.ec0dIdleRssMiB, 0.97);

  const mlkem = VERIFIED_BENCHMARK_GROUPS.crypto.metrics.find((m) => m.id === "mlkem");
  const mlkemDelta = computeHybridDelta(mlkem);
  assert.equal(mlkemDelta.improved, true);
  assert.equal(mlkemDelta.label, "6.57× faster");

  const aead = VERIFIED_BENCHMARK_GROUPS.crypto.metrics.find((m) => m.id === "aead");
  const aeadDelta = computeHybridDelta(aead);
  assert.equal(aeadDelta.improved, true);
  assert.equal(aeadDelta.label, "2.92× faster");

  const ws = VERIFIED_BENCHMARK_GROUPS.crypto.metrics.find((m) => m.id === "ws_frame");
  const wsDelta = computeHybridDelta(ws);
  assert.equal(wsDelta.improved, true);
  assert.equal(wsDelta.label, "1.30× faster");

  const sha = VERIFIED_BENCHMARK_GROUPS.crypto.metrics.find((m) => m.id === "sha256");
  const shaDelta = computeHybridDelta(sha);
  assert.equal(shaDelta.improved, true);
  assert.equal(shaDelta.label, "6.45× faster");

  const ram = VERIFIED_BENCHMARK_GROUPS.footprint.metrics.find((m) => m.id === "idle_ram");
  assert.equal(ram.hybrid.value, 0.97);

  const apk = VERIFIED_BENCHMARK_GROUPS.packages.metrics.find((m) => m.id === "android_apk");
  const apkDelta = computeHybridDelta(apk);
  assert.equal(apk.unit, "MiB");
  assert.equal(apk.hybrid.value, 9.04);
  assert.equal(apk.rust.value, 3.92);
  assert.equal(apkDelta.improved, false);
  assert.equal(apkDelta.label, "+3.9%");

  const appimage = VERIFIED_BENCHMARK_GROUPS.packages.metrics.find((m) => m.id === "appimage");
  assert.equal(appimage.unit, "MiB");
  assert.equal(appimage.hybrid.value, 55.36);
  assert.equal(appimage.rust.value, 3.82);

  const widths = computeBarWidths(ws);
  assert.equal(widths.hybrid, 100);
  assert.ok(widths.kotlin > 0 && widths.kotlin < widths.hybrid);
});
