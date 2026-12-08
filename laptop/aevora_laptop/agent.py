"""Aevora Agent (`aevora-agent-mcp`) through the official MCP Python client over stdio.

The adapter only wraps the Agent: it starts one `aevora-agent-mcp` per call, and the Agent itself
refuses every call unless Dele has switched it on for this session (`aevora-agent on`, the
Control Centre tile). The adapter cannot switch it on. Tool names and arguments are the ones
`aevora-agent-mcp` defines (TOOLS in desktop/shell/runtime/bin/aevora-agent-mcp, Aevora repo).
"""
import json
import os

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import get_default_environment, stdio_client

# Laptop tools, all served by aevora-agent-mcp.
READ_TOOLS = frozenset({"screenshot", "list_windows", "focus_window"})
INPUT_TOOLS = frozenset({"click", "type_text", "press_keys"})  # need ydotool: L4 decision
TOOLS = READ_TOOLS | INPUT_TOOLS
# Each tool's argument keys and JSON types, as in its inputSchema in aevora-agent-mcp (all
# optional except those it lists as required). The adapter passes args through unchanged; the
# Hub's typed tools must use these keys (hub/tests/test_arg_parity.py).
ARGS = {
    "screenshot": {},
    "list_windows": {},
    "focus_window": {"id": str},
    "click": {"x": int, "y": int, "button": str, "double": bool},
    "type_text": {"text": str},
    "press_keys": {"keys": str},
}

# aevora-agent-mcp answers every tools/call with this text (isError) while it is switched off.
AGENT_OFF_PREFIX = "Aevora Agent is off."
OFF_REASON = "Aevora Agent is off on the laptop — switch it on there"

# What the Agent needs from the session: its on-state lives in $XDG_RUNTIME_DIR and it talks to
# KWin and the portal on the session bus. Nothing else of the adapter's environment is passed.
SESSION_ENV = ("XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "WAYLAND_DISPLAY", "DISPLAY",
               "XDG_SESSION_ID", "XDG_CURRENT_DESKTOP", "LANG")


class AgentOff(Exception):
    """The Agent is switched off, or could not be started."""


class AgentError(Exception):
    """The Agent answered the call with an error; str() is its text."""


class AgentClient:
    def __init__(self, command):
        self.command = tuple(command)

    def _params(self):
        env = get_default_environment()
        env.update({k: os.environ[k] for k in SESSION_ENV if k in os.environ})
        return StdioServerParameters(command=self.command[0], args=list(self.command[1:]), env=env)

    async def call(self, tool, args, timeout):
        """MCP content items (as JSON) of one tools/call. Raises AgentOff or AgentError."""
        try:
            async with stdio_client(self._params()) as (read, write):
                async with ClientSession(read, write) as session:
                    try:
                        await session.initialize()
                    except Exception as exc:
                        raise AgentOff(OFF_REASON) from exc
                    result = await session.call_tool(tool, args, read_timeout_seconds=timeout)
        except OSError as exc:  # not installed, or cannot be started
            raise AgentOff(OFF_REASON) from exc
        content = [item.model_dump(mode="json", by_alias=True, exclude_none=True)
                   for item in result.content]
        if result.is_error:
            text = " ".join(c.get("text", "") for c in content if c.get("type") == "text").strip()
            if text.startswith(AGENT_OFF_PREFIX):
                raise AgentOff(OFF_REASON)
            raise AgentError(text[:300] or "the Aevora Agent reported an error")
        return content

    async def windows(self, timeout):
        """The open windows as list_windows reports them (dicts with app, title, minimized)."""
        content = await self.call("list_windows", {}, timeout)
        text = next((c["text"] for c in content if c.get("type") == "text"), "")
        try:
            windows = json.loads(text)
        except ValueError as exc:
            raise AgentError("list_windows did not return a window list") from exc
        if not isinstance(windows, list) or not all(isinstance(w, dict) for w in windows):
            raise AgentError("list_windows did not return a window list")
        return windows
