#!/usr/bin/env bash
# Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
#
# Installs the statically linked Rust `ec0-mcp` binary into ~/.local/bin/ec0-mcp
# and prints ready-to-paste configuration snippets for Claude, Cursor, Windsurf, and Codex.

set -euo pipefail

DEST_DIR="${HOME}/.local/bin"
DEST_BIN="${DEST_DIR}/ec0-mcp"
mkdir -p "${DEST_DIR}"

if [ -x "/opt/ec0/lib/app/resources/ec0-mcp" ]; then
  ln -sf "/opt/ec0/lib/app/resources/ec0-mcp" "${DEST_BIN}"
  echo "Linked bundled ec0-mcp -> ${DEST_BIN}"
elif [ -x "rust-core/target/release/ec0-mcp" ]; then
  cp "rust-core/target/release/ec0-mcp" "${DEST_BIN}"
  chmod +x "${DEST_BIN}"
  echo "Installed local release build -> ${DEST_BIN}"
elif [ -x "rust-core/target/x86_64-unknown-linux-musl/release/ec0-mcp" ]; then
  cp "rust-core/target/x86_64-unknown-linux-musl/release/ec0-mcp" "${DEST_BIN}"
  chmod +x "${DEST_BIN}"
  echo "Installed local musl release build -> ${DEST_BIN}"
else
  echo "Downloading latest static musl ec0-mcp binary from GitHub Releases..."
  curl -fsSL -o "${DEST_BIN}" \
    "https://github.com/ARYAN007H/Ec0/releases/latest/download/ec0-mcp-linux-x86_64-musl"
  chmod +x "${DEST_BIN}"
  echo "Downloaded -> ${DEST_BIN}"
fi

echo ""
"${DEST_BIN}" --version
echo ""
echo "=== Claude Code (1-line CLI) ==="
"${DEST_BIN}" --print-config claude-code
echo ""
echo "=== Claude Desktop / Cursor JSON ==="
"${DEST_BIN}" --print-config claude
echo ""
BRIDGE_FILE="${XDG_CONFIG_HOME:-${HOME}/.config}/ec0/agent-bridge.json"
if [ -f "${BRIDGE_FILE}" ]; then
  echo "Bridge status: ACTIVE (${BRIDGE_FILE} found)"
else
  echo "Bridge status: Start the ec0 desktop app to activate ${BRIDGE_FILE}"
fi
