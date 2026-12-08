"""Stand-in for aevora-agent-mcp (Aevora repo, desktop/shell/runtime/bin/aevora-agent-mcp) in tests.

Same wire behaviour: MCP over stdio, one JSON-RPC message per line; initialize and tools/list
always answer; every tools/call is refused with the Agent's off text unless `<state>/on` exists.
list_windows returns `<state>/windows.json` (default []); every call that runs is appended to
`<state>/calls.jsonl` so tests can count executions.

Usage: python fake_agent_mcp.py <state-dir>
"""
import json
import sys
from pathlib import Path

STATE = Path(sys.argv[1])
OFF_MESSAGE = ("Aevora Agent is off. The owner can switch it on for this session in the "
               "Control Centre (Aevora Agent tile).")
TOOLS = ["screenshot", "list_windows", "focus_window", "click", "type_text", "press_keys"]


def call(params):
    name, args = params.get("name"), params.get("arguments") or {}
    if not (STATE / "on").exists():
        return {"content": [{"type": "text", "text": OFF_MESSAGE}], "isError": True}
    if name not in TOOLS:
        return {"content": [{"type": "text", "text": f"unknown tool {name}"}], "isError": True}
    with open(STATE / "calls.jsonl", "a", encoding="utf-8") as log:
        log.write(json.dumps({"tool": name, "args": args}) + "\n")
    if name == "list_windows":
        windows = STATE / "windows.json"
        return {"content": [{"type": "text", "text": windows.read_text() if windows.exists() else "[]"}],
                "isError": False}
    if name == "screenshot":
        return {"content": [{"type": "image", "data": "iVBORw0KGgo=", "mimeType": "image/png"}],
                "isError": False}
    return {"content": [{"type": "text", "text": f"{name} done"}], "isError": False}


def handle(method, params):
    if method == "initialize":
        return {"protocolVersion": "2025-06-18", "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "aevora-agent", "version": "1.0"}}
    if method == "tools/list":
        return {"tools": [{"name": n, "description": n, "inputSchema": {"type": "object"}} for n in TOOLS]}
    if method == "tools/call":
        return call(params)
    if method == "ping":
        return {}
    return None


for raw in sys.stdin:
    if not raw.strip():
        continue
    message = json.loads(raw)
    if "id" not in message or "method" not in message:
        continue
    result = handle(message["method"], message.get("params") or {})
    reply = ({"jsonrpc": "2.0", "id": message["id"], "result": result} if result is not None else
             {"jsonrpc": "2.0", "id": message["id"], "error": {"code": -32601, "message": "not found"}})
    sys.stdout.write(json.dumps(reply) + "\n")
    sys.stdout.flush()
