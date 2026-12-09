# AI Studio snapshot import — provenance & decisions

Part of this tree was derived from an AI Studio export of the project,
`ec0-dec-9-2026-7-10-04-pm.zip` (content-identical to
`ec0-dec-9-2026-7-09-28-pm.zip`). The export was **not** a separate
implementation: it was PR #40 (`rework/ecosystem-parity-v1`, head `c3dc18c`)
plus a handful of post-PR edits. This note records what was adopted, and what
was deliberately rejected, so future work does not re-import the bad parts.

## Adopted

- **Version alignment** — desktop `ec0 1.0.0 (ML-KEM-768 + X25519 + Ed25519)`
  and Android `versionCode 2` / `versionName 1.0.0`. PR #40 shipped the
  post-quantum engine but still reported `0.2.0` / `0.1.0`.
- **UI bug fixes**
  - `ScreenshotPreviewUi` now implements `equals`/`hashCode` over
    `previewBytes` (`contentEquals` / `contentHashCode`); the generated data
    class used reference equality for `ByteArray`.
  - The screenshot HUD bitmap cache key uses `previewBytes.contentHashCode()`
    instead of `previewBytes.size`, so a same-size, different image is
    re-decoded.
- **Duplicate call banner removed** — `HomePanel` no longer renders its own
  `IncomingCallBanner`; `Ec0AppScaffold` already shows the global
  `LiveCallContinuityHud` for the same calls. Dead imports were dropped too.
- **APK slimming** — English-only resources, extra `META-INF` packaging
  excludes, and dropping the desktop-only `io.grpc` / `protobuf` /
  `synergy-proto` transitive dependencies from `:android-app`. Verified:
  neither `:android-app` nor `:ui` references those packages; only
  `core/jvmMain` does, and Android never invokes those paths.
- **README refresh** — accurate highlights, repository layout, and build/test
  commands.
- **`.aistudio/` is gitignored** — the export carries ~37 MB of implementation
  plans and temporary MP4s that must never be committed.

## Deliberately rejected (do not re-import)

| Snapshot change | Why it was rejected |
|---|---|
| `release` build type with `minifyEnabled`/`shrinkResources` and an **empty** `proguard-rules.pro` | R8 would strip kotlinx.serialization, Ktor, zxing and Compose reflective metadata; release builds would crash. |
| Release APK signed with the **debug** keystore | Production signing must stay separate from the committed CI debug key. |
| Snapshot omitted `android-app/debug.keystore` | `signingConfigs.debug.storeFile` points at it; the omission breaks `:android-app:assembleDebug` and therefore CI. The keystore is retained. |
| Removal of the Google Maven mirror in `settings.gradle.kts` | The mirror was added in `0f8bb1f` for Maven Central 429 resilience; removing it re-opens CI flakiness. Mirrors remain. |
| `VfsLoopbackWebDavMount` executor 4 → 2 threads | Halves concurrent loopback WebDAV request handling with no stated fix; the 4-thread pool is kept. |
| `org.gradle.toolchains.foojay-resolver-convention` plugin | Tooling-only convenience that adds a plugin-resolution network dependency; CI pins JDK 17 via `setup-java`. |
| `server.js` AI Studio landing-page preview server | Sandbox scaffolding, not product code. The existing docs preview server stays. |
| `.aistudio/` artifacts | Build/sandbox output; now gitignored. |

## AppImage

Compose Multiplatform 1.9.3 has no AppImage target — Linux packaging supports
only `Deb` and `Rpm` (`TargetFormat.AppImage` exists in the enum but only
produces the raw jpackage app image). The CI `Build AppImage` step therefore
wraps `desktop/build/compose/binaries/main/app/ec0` with `appimagetool` and
publishes `ec0-1.0.0-x86_64.AppImage` as the `ec0-appimage` artifact.
