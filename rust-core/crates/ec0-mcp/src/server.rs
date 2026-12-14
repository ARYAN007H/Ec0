//! Core MCP JSON-RPC 2.0 server dispatcher and stdio transport loop.

use std::io::{self, BufRead, Write};

use serde_json::{json, Value};

use crate::bridge::{BridgeError, BridgeTransport};
use crate::protocol::{
    is_supported_by_headless_ec0d, prompt_definitions, render_prompt, required_tier_for_tool,
    resource_definitions, tool_definitions, JsonRpcRequest, JsonRpcResponse, PermissionTier,
    AGENT_INTEGRATION_GUIDE, PROTOCOL_VERSION, SERVER_NAME, SERVER_VERSION,
};

pub struct McpServer<T: BridgeTransport> {
    transport: T,
}

impl<T: BridgeTransport> McpServer<T> {
    pub fn new(transport: T) -> Self {
        Self { transport }
    }

    /// Runs the standard MCP stdio JSON-RPC 2.0 newline-delimited message loop
    /// with a strict 4 MiB per-message byte cap to prevent unbounded memory DoS.
    pub fn run_stdio(&self) -> io::Result<()> {
        const MAX_STDIO_LINE_BYTES: usize = 4 * 1024 * 1024;
        let stdin = io::stdin();
        let stdout = io::stdout();
        let mut reader = io::BufReader::new(stdin.lock());
        let mut out = io::BufWriter::new(stdout.lock());
        let mut buf = Vec::with_capacity(4096);

        loop {
            buf.clear();
            let mut exceeded = false;
            loop {
                let available = reader.fill_buf()?;
                if available.is_empty() {
                    if buf.is_empty() {
                        return Ok(());
                    }
                    break;
                }
                if let Some(nl_pos) = available.iter().position(|&b| b == b'\n') {
                    let take_len = nl_pos;
                    if buf.len() + take_len <= MAX_STDIO_LINE_BYTES {
                        buf.extend_from_slice(&available[..take_len]);
                    } else {
                        exceeded = true;
                    }
                    reader.consume(nl_pos + 1);
                    break;
                } else {
                    let chunk_len = available.len();
                    if !exceeded && buf.len() + chunk_len <= MAX_STDIO_LINE_BYTES {
                        buf.extend_from_slice(available);
                    } else {
                        exceeded = true;
                    }
                    reader.consume(chunk_len);
                }
            }
            if exceeded {
                let err_resp = JsonRpcResponse::err(
                    Value::Null,
                    -32600,
                    "Request line exceeds 4 MiB maximum size",
                );
                let encoded = serde_json::to_string(&err_resp).unwrap_or_default();
                writeln!(out, "{}", encoded)?;
                out.flush()?;
                continue;
            }
            let Ok(line) = String::from_utf8(buf.clone()) else {
                let err_resp = JsonRpcResponse::err(Value::Null, -32700, "Invalid UTF-8 request");
                let encoded = serde_json::to_string(&err_resp).unwrap_or_default();
                writeln!(out, "{}", encoded)?;
                out.flush()?;
                continue;
            };
            let trimmed = line.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Some(resp) = self.handle_raw_line(trimmed) {
                let encoded = serde_json::to_string(&resp)
                    .unwrap_or_else(|_| r#"{"jsonrpc":"2.0","id":null,"error":{"code":-32603,"message":"Serialization error"}}"#.to_string());
                writeln!(out, "{}", encoded)?;
                out.flush()?;
            }
        }
    }

    /// Handles a single JSON-RPC request line. Returns `None` for notifications (no `id`).
    pub fn handle_raw_line(&self, line: &str) -> Option<JsonRpcResponse> {
        let req: JsonRpcRequest = match serde_json::from_str(line) {
            Ok(r) => r,
            Err(e) => {
                return Some(JsonRpcResponse::err(
                    Value::Null,
                    -32700,
                    format!("Parse error: {}", e),
                ));
            }
        };

        // JSON-RPC notifications have no id and must not receive a response.
        let id = req.id.clone()?;
        Some(self.dispatch(id, &req.method, &req.params))
    }

    pub fn dispatch(&self, id: Value, method: &str, params: &Value) -> JsonRpcResponse {
        match method {
            "initialize" => JsonRpcResponse::ok(
                id,
                json!({
                    "protocolVersion": PROTOCOL_VERSION,
                    "capabilities": {
                        "tools": { "listChanged": false },
                        "resources": { "subscribe": false, "listChanged": false },
                        "prompts": { "listChanged": false }
                    },
                    "serverInfo": {
                        "name": SERVER_NAME,
                        "version": SERVER_VERSION
                    },
                    "instructions": AGENT_INTEGRATION_GUIDE
                }),
            ),
            "ping" => JsonRpcResponse::ok(id, json!({})),
            "tools/list" => {
                let tier = self
                    .transport
                    .current_tier()
                    .unwrap_or(PermissionTier::Standard);
                let headless = self.transport.is_headless_ec0d();
                let filtered: Vec<Value> = tool_definitions()
                    .as_array()
                    .cloned()
                    .unwrap_or_default()
                    .into_iter()
                    .filter(|tool| {
                        let Some(name) = tool.get("name").and_then(Value::as_str) else {
                            return false;
                        };
                        if headless && !is_supported_by_headless_ec0d(name) {
                            return false;
                        }
                        required_tier_for_tool(name)
                            .map(|req| req <= tier)
                            .unwrap_or(false)
                    })
                    .collect();
                JsonRpcResponse::ok(id, json!({ "tools": filtered }))
            }
            "tools/call" => self.handle_tool_call(id, params),
            "resources/list" => {
                JsonRpcResponse::ok(id, json!({ "resources": resource_definitions() }))
            }
            "resources/read" => self.handle_resource_read(id, params),
            "prompts/list" => JsonRpcResponse::ok(id, json!({ "prompts": prompt_definitions() })),
            "prompts/get" => self.handle_prompt_get(id, params),
            other => JsonRpcResponse::err(id, -32601, format!("Method not found: {}", other)),
        }
    }

    fn handle_tool_call(&self, id: Value, params: &Value) -> JsonRpcResponse {
        let Some(name) = params.get("name").and_then(Value::as_str) else {
            return JsonRpcResponse::err(id, -32602, "Missing required parameter 'name'");
        };
        let args = params
            .get("arguments")
            .cloned()
            .unwrap_or_else(|| json!({}));

        match self.transport.invoke(name, args) {
            Ok(data) => {
                let pretty =
                    serde_json::to_string_pretty(&data).unwrap_or_else(|_| data.to_string());
                JsonRpcResponse::ok(
                    id,
                    json!({
                        "content": [{ "type": "text", "text": pretty }],
                        "isError": false
                    }),
                )
            }
            Err(err) => {
                let is_invalid_tool = matches!(err, BridgeError::InvalidArgument(ref s) if s.starts_with("Unknown tool"));
                if is_invalid_tool {
                    JsonRpcResponse::err(id, -32602, err.to_string())
                } else {
                    JsonRpcResponse::ok(
                        id,
                        json!({
                            "content": [{ "type": "text", "text": err.to_string() }],
                            "isError": true
                        }),
                    )
                }
            }
        }
    }

    fn handle_resource_read(&self, id: Value, params: &Value) -> JsonRpcResponse {
        let Some(uri) = params.get("uri").and_then(Value::as_str) else {
            return JsonRpcResponse::err(id, -32602, "Missing required parameter 'uri'");
        };

        if uri == "ec0://agent-guide" {
            return JsonRpcResponse::ok(
                id,
                json!({
                    "contents": [{
                        "uri": uri,
                        "mimeType": "text/markdown",
                        "text": AGENT_INTEGRATION_GUIDE
                    }]
                }),
            );
        }

        let (mapped_tool, default_args) = match uri {
            "ec0://status" => ("ec0_get_status", json!({})),
            "ec0://status-bar" => ("ec0_get_status_bar", json!({})),
            "ec0://devices" => ("ec0_list_devices", json!({})),
            "ec0://clipboard" => ("ec0_get_clipboard", json!({})),
            "ec0://notifications" => ("ec0_list_notifications", json!({})),
            "ec0://pocket-shelf" => ("ec0_pocket_shelf", json!({"action": "list"})),
            "ec0://audit" => ("ec0_mcp_audit", json!({"action": "list"})),
            _ => return JsonRpcResponse::err(id, -32002, format!("Unknown resource URI: {}", uri)),
        };

        match self.transport.invoke(mapped_tool, default_args) {
            Ok(data) => JsonRpcResponse::ok(
                id,
                json!({
                    "contents": [{
                        "uri": uri,
                        "mimeType": "application/json",
                        "text": serde_json::to_string_pretty(&data).unwrap_or_else(|_| data.to_string())
                    }]
                }),
            ),
            Err(err) => JsonRpcResponse::err(id, -32000, err.to_string()),
        }
    }

    fn handle_prompt_get(&self, id: Value, params: &Value) -> JsonRpcResponse {
        let Some(name) = params.get("name").and_then(Value::as_str) else {
            return JsonRpcResponse::err(id, -32602, "Missing required parameter 'name'");
        };
        let args = params
            .get("arguments")
            .cloned()
            .unwrap_or_else(|| json!({}));
        match render_prompt(name, &args) {
            Some(prompt) => JsonRpcResponse::ok(id, prompt),
            None => JsonRpcResponse::err(id, -32602, format!("Unknown prompt '{}'", name)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bridge::{enforce_tool_policy, LoopbackBridgeClient};
    use crate::protocol::{print_client_config, PermissionTier};
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::thread;

    struct MockBridge {
        tier: PermissionTier,
    }

    impl BridgeTransport for MockBridge {
        fn current_tier(&self) -> Result<PermissionTier, BridgeError> {
            Ok(self.tier)
        }

        fn invoke(&self, action: &str, params: Value) -> Result<Value, BridgeError> {
            enforce_tool_policy(action, &params, self.tier)?;
            Ok(json!({ "echoAction": action, "echoParams": params }))
        }
    }

    #[test]
    fn initialize_and_list_catalogs_work() {
        let srv = McpServer::new(MockBridge {
            tier: PermissionTier::Standard,
        });

        let init = srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"#)
            .expect("response");
        assert!(init.error.is_none());
        assert_eq!(init.result.as_ref().unwrap()["serverInfo"]["name"], "ec0-mcp");

        let tools = srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#)
            .expect("tools");
        let list = tools.result.unwrap()["tools"].as_array().unwrap().clone();
        assert!(list.len() >= 23, "Expected >= 23 MCP tools, got {}", list.len());

        let guide = srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"ec0://agent-guide"}}"#,
            )
            .expect("guide");
        assert!(guide.result.unwrap()["contents"][0]["text"]
            .as_str()
            .unwrap()
            .contains("ec0 AI Agent Integration Guide"));

        // Notifications without id must return None
        assert!(srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#)
            .is_none());
    }

    #[test]
    fn permission_tiers_and_security_validators_block_unsafe_calls() {
        let standard_srv = McpServer::new(MockBridge {
            tier: PermissionTier::Standard,
        });

        // Standard tier permits clipboard sync
        let clip_ok = standard_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"ec0_send_clipboard","arguments":{"text":"hello phone"}}}"#,
            )
            .unwrap();
        assert_eq!(clip_ok.result.as_ref().unwrap()["isError"], false);

        // Standard tier blocks Full Control tools like ec0_remote_input and ec0_send_sms
        let input_blocked = standard_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"ec0_remote_input","arguments":{"action":"tap","x_permille":500,"y_permille":500}}}"#,
            )
            .unwrap();
        assert_eq!(input_blocked.result.as_ref().unwrap()["isError"], true);
        assert!(input_blocked.result.unwrap()["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("PERMISSION_DENIED"));

        // Blocks javascript: URL handoff
        let bad_url = standard_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"ec0_handoff_url","arguments":{"url":"javascript:alert(1)"}}}"#,
            )
            .unwrap();
        assert_eq!(bad_url.result.as_ref().unwrap()["isError"], true);

        // Blocks remote path traversal
        let bad_path = standard_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"ec0_list_remote_files","arguments":{"remote_path":"/../../etc"}}}"#,
            )
            .unwrap();
        assert_eq!(bad_path.result.as_ref().unwrap()["isError"], true);

        // Read-only tier blocks even clipboard writes
        let ro_srv = McpServer::new(MockBridge {
            tier: PermissionTier::ReadOnly,
        });
        let ro_blocked = ro_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"ec0_send_clipboard","arguments":{"text":"blocked"}}}"#,
            )
            .unwrap();
        assert_eq!(ro_blocked.result.as_ref().unwrap()["isError"], true);
    }

    #[test]
    fn loopback_ipc_client_authenticates_and_roundtrips() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let secret_token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

        let expected_token = secret_token.to_string();
        let server_thread = thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            let mut line = String::new();
            let mut reader = BufReader::new(sock.try_clone().unwrap());
            reader.read_line(&mut line).unwrap();
            let req: Value = serde_json::from_str(&line).unwrap();
            assert_eq!(req["token"], expected_token);
            assert_eq!(req["action"], "ec0_list_devices");
            let resp = json!({
                "ok": true,
                "data": {
                    "devices": [{ "deviceId": "pixel-9", "alias": "Pixel 9 Pro", "connected": true, "batteryPct": 88 }]
                }
            });
            writeln!(sock, "{}", resp).unwrap();
        });

        let tmp_file = std::env::temp_dir().join(format!("ec0-mcp-test-{}.json", port));
        std::fs::write(
            &tmp_file,
            serde_json::to_string(&json!({
                "host": "127.0.0.1",
                "port": port,
                "token": secret_token,
                "permissionTier": "standard",
                "pid": 1234
            }))
            .unwrap(),
        )
        .unwrap();

        let client = LoopbackBridgeClient::with_path(tmp_file.clone(), None);
        let srv = McpServer::new(client);
        let resp = srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":99,"method":"tools/call","params":{"name":"ec0_list_devices","arguments":{}}}"#,
            )
            .unwrap();
        assert_eq!(resp.result.as_ref().unwrap()["isError"], false);
        assert!(resp.result.unwrap()["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("Pixel 9 Pro"));

        let _ = std::fs::remove_file(&tmp_file);
        server_thread.join().unwrap();
    }

    #[test]
    fn client_config_generators_render_valid_snippets() {
        let claude = print_client_config("claude", "/usr/local/bin/ec0-mcp");
        let parsed: Value = serde_json::from_str(&claude).unwrap();
        assert_eq!(
            parsed["mcpServers"]["ec0"]["command"],
            "/usr/local/bin/ec0-mcp"
        );
        assert!(print_client_config("claude-code", "ec0-mcp").contains("claude mcp add ec0"));
        assert!(print_client_config("codex", "ec0-mcp").contains("[mcp_servers.ec0]"));
    }

    #[test]
    fn tools_list_respects_permission_tier_and_rejects_unknown_params() {
        let ro_srv = McpServer::new(MockBridge {
            tier: PermissionTier::ReadOnly,
        });
        let ro_tools = ro_srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","id":20,"method":"tools/list"}"#)
            .unwrap()
            .result
            .unwrap()["tools"]
            .as_array()
            .unwrap()
            .len();
        assert_eq!(ro_tools, 10, "ReadOnly tier must expose 10 inspection tools");

        let std_srv = McpServer::new(MockBridge {
            tier: PermissionTier::Standard,
        });
        let std_tools = std_srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","id":21,"method":"tools/list"}"#)
            .unwrap()
            .result
            .unwrap()["tools"]
            .as_array()
            .unwrap()
            .len();
        assert_eq!(std_tools, 33, "Standard tier must expose 33 tools");

        let full_srv = McpServer::new(MockBridge {
            tier: PermissionTier::FullControl,
        });
        let full_tools = full_srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","id":22,"method":"tools/list"}"#)
            .unwrap()
            .result
            .unwrap()["tools"]
            .as_array()
            .unwrap()
            .len();
        assert_eq!(full_tools, 39, "FullControl tier must expose all 39 tools");

        // Unknown parameter keys must be rejected instead of silently ignored
        let bad_ring = std_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":23,"method":"tools/call","params":{"name":"ec0_ring_device","arguments":{"active":false}}}"#,
            )
            .unwrap();
        assert_eq!(bad_ring.result.as_ref().unwrap()["isError"], true);
        assert!(bad_ring.result.unwrap()["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("Unknown parameter 'active'"));

        let bad_vfs_key = std_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":24,"method":"tools/call","params":{"name":"ec0_list_remote_files","arguments":{"path":"/../../etc/passwd"}}}"#,
            )
            .unwrap();
        assert_eq!(bad_vfs_key.result.as_ref().unwrap()["isError"], true);

        // Sleep focus mode is accepted consistently
        let sleep_ok = std_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":25,"method":"tools/call","params":{"name":"ec0_set_focus_mode","arguments":{"mode":"sleep"}}}"#,
            )
            .unwrap();
        assert_eq!(sleep_ok.result.as_ref().unwrap()["isError"], false);

        // ReadOnly/Standard agents can read audit feed but CANNOT self-approve or weaken policy
        let audit_list_ok = ro_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":26,"method":"tools/call","params":{"name":"ec0_mcp_audit","arguments":{"action":"list"}}}"#,
            )
            .unwrap();
        assert_eq!(audit_list_ok.result.as_ref().unwrap()["isError"], false);

        let audit_self_approve_blocked = std_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":27,"method":"tools/call","params":{"name":"ec0_mcp_audit","arguments":{"action":"approve","approval_id":"deadbeef"}}}"#,
            )
            .unwrap();
        assert_eq!(
            audit_self_approve_blocked.result.as_ref().unwrap()["isError"],
            true
        );
        assert!(audit_self_approve_blocked.result.unwrap()["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("PERMISSION_DENIED"));

        // New status-bar resource works out of the box
        let bar_res = ro_srv
            .handle_raw_line(
                r#"{"jsonrpc":"2.0","id":28,"method":"resources/read","params":{"uri":"ec0://status-bar"}}"#,
            )
            .unwrap();
        assert!(bar_res.error.is_none());

        // Headless ec0d mode filters tools/list to the 21 tools ec0d actually implements
        struct HeadlessMockBridge;
        impl BridgeTransport for HeadlessMockBridge {
            fn current_tier(&self) -> Result<PermissionTier, BridgeError> {
                Ok(PermissionTier::FullControl)
            }
            fn is_headless_ec0d(&self) -> bool {
                true
            }
            fn invoke(&self, action: &str, params: Value) -> Result<Value, BridgeError> {
                enforce_tool_policy(action, &params, PermissionTier::FullControl)?;
                Ok(json!({ "echoAction": action }))
            }
        }
        let headless_srv = McpServer::new(HeadlessMockBridge);
        let headless_tools = headless_srv
            .handle_raw_line(r#"{"jsonrpc":"2.0","id":29,"method":"tools/list"}"#)
            .unwrap()
            .result
            .unwrap()["tools"]
            .as_array()
            .unwrap()
            .len();
        assert_eq!(
            headless_tools, 21,
            "Headless ec0d mode must advertise only its 21 natively supported tools"
        );
    }
}
