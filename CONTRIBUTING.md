# Contributing to ec0

Thank you for contributing to ec0.

## Development Prerequisites

- **JDK 17+** for Kotlin Multiplatform, Compose Desktop, and Android builds
- **Rust stable** (`rustup`) for `rust-core/` (`ec0-crypto`, `ec0-ffi`, `ec0-relay`, `ec0-daemon`)
- **Android SDK (API 35)** for `:android-app` builds and unit tests
- **Node.js 18+** for `web/` preview tests

## Local Verification Checklist

Before opening a pull request, verify all relevant suites pass locally:

```bash
# 1. Rust workspace tests and lints
cd rust-core
cargo test --workspace
cargo clippy --workspace --all-targets
cd ..

# 2. Kotlin Multiplatform, UI, Desktop, and Android tests
./gradlew :ui:jvmTest :core:jvmTest :desktop:jvmTest :android-app:testDirectDebugUnitTest :android-app:testPlayDebugUnitTest

# 3. Web preview tests
node --test web/core-logic.test.mjs
```

## Coding & Architecture Guidelines

- **Protocol & Crypto Changes**: Any change to handshake framing, key derivation, AEAD construction, or revocation must update `docs/PROTOCOL_SPEC.md` and `docs/THREAT_MODEL.md` in the same pull request, and preserve deterministic `CanonicalJson` integer-only serialization.
- **Native Rust Acceleration**: New hot-path or security-critical routines belong in `rust-core/crates/ec0-crypto` or `ec0-protocol`, exposed via `ec0-ffi` and `NativeAccelerator` with a pure-Kotlin fallback for non-native test environments.
- **Dual Android Flavors**: Permissions restricted on Google Play (such as broad SMS or package query capabilities) must be scoped cleanly between `android-app/src/direct/` and `android-app/src/play/` manifests.
- **Tests**: Bug fixes and new features should include deterministic unit or loopback integration tests rather than manual-only verification.

## Pull Request Process

1. Branch from `main` with a descriptive branch name (e.g., `fix/relay-reconnect-backoff` or `feat/wayland-portal-input`).
2. Keep commits focused and free of unrelated formatting churn or local IDE artifacts.
3. Ensure GitHub Actions CI passes all required checks before requesting review.
