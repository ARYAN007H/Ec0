import test from "node:test";
import assert from "node:assert/strict";
import {
  extractOtpCode,
  isSensitiveClipboard,
  isVfsRequestSafe,
  pushClipboardShelf,
  computeHybridDelta,
  computeBarWidths,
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

test("isVfsRequestSafe blocks directory traversal and sibling prefix bypass", () => {
  const roots = ["/storage/emulated/0/DCIM", "/storage/emulated/0/Download"];
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM/Camera/IMG_4821.dng", roots).allowed, true);
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM/../../etc/passwd", roots).allowed, false);
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM_evil/secret.txt", roots).allowed, false);
  assert.equal(isVfsRequestSafe("/storage/emulated/0/DCIM/\u0000evil", roots).allowed, false);
});

test("pushClipboardShelf deduplicates and caps at 20 items", () => {
  let shelf = [];
  for (let i = 0; i < 25; i++) {
    shelf = pushClipboardShelf(shelf, { text: `clip-${i}`, origin: "Android" });
  }
  assert.equal(shelf.length, 20);
  assert.equal(shelf[0].text, "clip-24");
  // Duplicate top entry does not grow or reorder
  const same = pushClipboardShelf(shelf, { text: "clip-24", origin: "Android" });
  assert.equal(same.length, 20);
  assert.equal(same[0].text, "clip-24");
});

test("verified benchmark deltas and bar widths stay honest and bounded", () => {
  const aead = VERIFIED_BENCHMARK_GROUPS.crypto.metrics.find((m) => m.id === "aead");
  const delta = computeHybridDelta(aead);
  assert.equal(delta.improved, true);
  assert.equal(delta.label, "4.98× faster");

  const apk = VERIFIED_BENCHMARK_GROUPS.packages.metrics.find((m) => m.id === "android_apk");
  const apkDelta = computeHybridDelta(apk);
  assert.equal(apkDelta.improved, false);
  assert.match(apkDelta.label, /^\+4\.6%$/);

  const widths = computeBarWidths(aead);
  assert.equal(widths.hybrid, 100);
  assert.ok(widths.kotlin > 0 && widths.kotlin < widths.hybrid);
});
