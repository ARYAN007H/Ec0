# Security Policy

## Supported Versions

Security fixes are applied to `main` and shipped in the latest tagged release for Linux (`.deb`, `.rpm`, AppImage), Android (`direct` and `play` flavors), and the `ec0-relay` / `ec0-mcp` / `ec0d` static binaries.

## Cryptographic Design & Threat Model

Before reporting a suspected cryptographic or protocol issue, please review:

- [Protocol Specification](docs/PROTOCOL_SPEC.md) — Wire framing, hybrid ML-KEM-768 + X25519 handshake, Ed25519 peer identity pinning, forward-secret session ratcheting, and peer revocation.
- [Threat Model](docs/THREAT_MODEL.md) — Explicit security boundaries for stolen devices, compromised relays, malicious paired peers, and local IPC/VFS isolation.

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Instead, report vulnerabilities privately via GitHub Security Advisories for this repository (`Security` -> `Advisories` -> `Report a vulnerability`), including:

1. Affected component (`rust-core`, `core`, `desktop`, `android-app`, or `ec0-relay`) and commit/release version.
2. Minimal reproduction steps or proof-of-concept test case.
3. Expected impact and any suggested mitigation.

We aim to acknowledge reports within 72 hours and provide a fix timeline after triage.

## Automated Security Checks

Continuous integration enforces:

- `cargo-audit` and `cargo-deny` against `rust-core/Cargo.lock`
- Native Rust JNI library enforcement (`EC0_REQUIRE_NATIVE_RUST=1`) in core test suites
- Nightly fuzzing of protocol envelope parsing and VFS path confinement
- Signed release checksums (`SHA256SUMS`) for published binaries
