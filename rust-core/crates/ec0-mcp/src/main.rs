//! `ec0-mcp` — Ultra-fast Rust Model Context Protocol (MCP) server for the ec0 ecosystem.
//!
//! Run with no arguments as a stdio MCP server for Claude Desktop, Claude Code, Cursor,
//! Windsurf, Codex, or any MCP-compatible AI agent.

mod bridge;
mod protocol;
mod server;

use std::env;
use std::process;

use bridge::LoopbackBridgeClient;
use protocol::{print_client_config, AGENT_INTEGRATION_GUIDE, SERVER_NAME, SERVER_VERSION};
use server::McpServer;

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if let Some(first) = args.first().map(String::as_str) {
        match first {
            "--version" | "-V" => {
                println!("{} {}", SERVER_NAME, SERVER_VERSION);
                return;
            }
            "--help" | "-h" => {
                println!(
                    "{} {} — Ultra-fast Rust MCP server for the ec0 Linux + Android ecosystem\n\n\
                     USAGE:\n  \
                       ec0-mcp                         Run MCP JSON-RPC 2.0 server over stdio\n  \
                       ec0-mcp --print-config <CLIENT> Print ready-to-paste config (claude|claude-code|cursor|windsurf|codex|generic)\n  \
                       ec0-mcp --print-guide           Print AI agent integration instructions\n  \
                       ec0-mcp --version               Show version\n\n\
                     ENV:\n  \
                       EC0_AGENT_BRIDGE_FILE           Override ~/.config/ec0/agent-bridge.json path\n  \
                       EC0_MCP_TIER                    Restrict tier further (read_only|standard|full_control)",
                    SERVER_NAME, SERVER_VERSION
                );
                return;
            }
            "--print-guide" => {
                println!("{}", AGENT_INTEGRATION_GUIDE);
                return;
            }
            "--print-config" => {
                let client = args.get(1).map(String::as_str).unwrap_or("claude");
                let bin = env::current_exe()
                    .ok()
                    .map(|p| p.display().to_string())
                    .unwrap_or_else(|| "ec0-mcp".to_string());
                println!("{}", print_client_config(client, &bin));
                return;
            }
            other => {
                eprintln!("Unknown option '{}'. Run `ec0-mcp --help`.", other);
                process::exit(2);
            }
        }
    }

    let client = LoopbackBridgeClient::from_env();
    let srv = McpServer::new(client);
    if let Err(err) = srv.run_stdio() {
        eprintln!("ec0-mcp fatal stdio error: {}", err);
        process::exit(1);
    }
}
