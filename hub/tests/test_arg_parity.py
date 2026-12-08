"""The Hub's typed MCP tools must use the arg keys the devices read: the Android Agent's tool
handlers for phone and tablet tools, Aevora Agent's tool schemas (ARGS in the laptop adapter) for
laptop tools.

The Kotlin side is read with simple regexes over the handler sources: ScreenTools reads args with
string(args, "k") / int(args, "k"), FilesTool with args["k"], HubLink with req.args["k"]. Each
Kotlin function that reads args is mapped to the tool(s) it serves; a new reading function with
no entry in FUNCTION_TOOLS fails the test, so it cannot be missed.
"""
import ast
import inspect
import os
import re
import types
import typing
from pathlib import Path

import pytest

from aevora_hub.server import ANDROID, DEVICE_TOOLS, LAPTOP, TOOL_KINDS, device_tools
from aevora_laptop import agent as laptop_agent

ROOT = Path(__file__).resolve().parents[2]
LINK = ROOT / "android/app/src/main/java/org/aevora/agent/link"
ADAPTER = ROOT / "laptop/aevora_laptop/adapter.py"
# Optional: a checkout of the Aevora repo, to check ARGS against aevora-agent-mcp itself.
AEVORA_SRC_ENV = "AEVORA_SRC"
AGENT_MCP = "desktop/shell/runtime/bin/aevora-agent-mcp"
JSON_TYPES = {"string": str, "integer": int, "boolean": bool}
SOURCES = ("ScreenTools.kt", "FilesTool.kt", "HubLink.kt")
FILE_TOOLS = ("list_files", "get_file", "put_file", "delete_file")
FUNCTION_TOOLS = {
    "openApp": ("open_app",), "offLimitsTarget": ("open_app",),
    "tap": ("tap",), "aimTap": ("tap",),
    "scroll": ("scroll",),
    "typeText": ("type_text",), "aimTypeText": ("type_text",),
    "prepare": FILE_TOOLS, "preparePut": ("put_file",),
    "alwaysAsk": ("put_file",),
}
FUN = re.compile(r"^\s*(?:private |internal )?fun (\w+)\(", re.M)
READ = re.compile(r'\b(string|int)\(args, "(\w+)"\)|\bargs\["(\w+)"\]')
KOTLIN_TYPES = {"string": str, "int": int}


def kotlin_args():
    """{tool: {key: python type or None}} from the Kotlin handler sources."""
    found, unmapped = {}, []
    for name in SOURCES:
        text = (LINK / name).read_text(encoding="utf-8")
        starts = list(FUN.finditer(text))
        for i, m in enumerate(starts):
            body = text[m.end():starts[i + 1].start() if i + 1 < len(starts) else len(text)]
            reads = READ.findall(body)
            if not reads:
                continue
            if m.group(1) not in FUNCTION_TOOLS:
                unmapped.append(f"{name}:{m.group(1)}")
                continue
            for tool in FUNCTION_TOOLS[m.group(1)]:
                for accessor, key, raw_key in reads:
                    found.setdefault(tool, {})[key or raw_key] = KOTLIN_TYPES.get(accessor)
    assert not unmapped, f"Kotlin functions reading args with no tool mapping: {unmapped}"
    return found


def _base(annotation):
    """int from int, int | None, Annotated[int, ...] | None; str from Literal['a', 'b']."""
    if typing.get_origin(annotation) is typing.Annotated:
        return _base(typing.get_args(annotation)[0])
    if typing.get_origin(annotation) in (typing.Union, types.UnionType):
        return _base(next(a for a in typing.get_args(annotation) if a is not type(None)))
    if typing.get_origin(annotation) is typing.Literal:
        return type(typing.get_args(annotation)[0])
    return annotation


def python_args():
    out = {}
    for fn in device_tools(None):
        params = inspect.signature(fn, eval_str=True).parameters
        out[fn.__name__] = {n: _base(p.annotation) for n, p in params.items() if n != "device"}
    return out


def test_kotlin_sources_were_read():
    kotlin = kotlin_args()
    assert {"open_app", "tap", "scroll", "type_text", "put_file"} <= set(kotlin)
    assert set(kotlin["put_file"]) == {"path", "base64", "overwrite"}


def expected_args():
    """{tool: {key: type or None}}: the Kotlin keys for tools phones and tablets serve, plus
    the laptop's ARGS keys for tools the laptop serves."""
    kotlin, out = kotlin_args(), {}
    for tool in DEVICE_TOOLS:
        out[tool] = {}
        if TOOL_KINDS[tool] & ANDROID:
            out[tool].update(kotlin.get(tool, {}))
        if TOOL_KINDS[tool] & LAPTOP:
            for key, kind in laptop_agent.ARGS[tool].items():
                assert out[tool].get(key) in (None, kind), f"{tool}.{key} differs by device"
                out[tool][key] = kind
    return out


def test_python_tool_args_match_device_handlers():
    expected, python = expected_args(), python_args()
    assert set(python) == set(DEVICE_TOOLS)
    for tool in DEVICE_TOOLS:
        assert set(python[tool]) == set(expected[tool]), tool
        for key, device_type in expected[tool].items():
            if device_type is not None:
                assert python[tool][key] is device_type, f"{tool}.{key}"


def test_laptop_tools_match_the_adapter():
    on_laptop = {t for t, kinds in TOOL_KINDS.items() if kinds & LAPTOP}
    assert on_laptop == set(laptop_agent.TOOLS) == set(laptop_agent.ARGS)
    python = python_args()
    for tool in on_laptop:  # what the laptop takes is a subset of the Hub tool's parameters
        assert set(laptop_agent.ARGS[tool]) <= set(python[tool]), tool


def test_laptop_adapter_reads_only_known_keys():
    """describe() in the adapter shows the args on the approval notification: its keys must be
    ones Aevora Agent takes."""
    text = ADAPTER.read_text(encoding="utf-8")
    blocks = re.findall(r'if tool == "(\w+)":(.*?)(?=\n    if |\n    return tool)', text, re.S)
    assert {t for t, _ in blocks} >= {"focus_window", "click", "type_text", "press_keys"}
    for tool, body in blocks:
        keys = set(re.findall(r"args\.get\('(\w+)'", body))
        assert keys <= set(laptop_agent.ARGS[tool]), tool


def _agent_mcp_args(source):
    """{tool: {key: type}} from the TOOLS list of aevora-agent-mcp, read with ast (not run)."""
    tree = ast.parse(source)
    tools = next(n.value for n in tree.body if isinstance(n, ast.Assign)
                 and any(getattr(t, "id", None) == "TOOLS" for t in n.targets))
    out = {}
    for entry in tools.elts:
        name, call = entry.elts[0].value, entry.elts[2]
        props = call.args[0] if call.args else ast.Dict(keys=[], values=[])
        out[name] = {}
        for key, value in zip(props.keys, props.values):
            spec = dict(zip((k.value for k in value.keys), value.values))
            out[name][key.value] = JSON_TYPES[spec["type"].value]
    return out


@pytest.mark.skipif(not os.environ.get(AEVORA_SRC_ENV),
                    reason=f"set {AEVORA_SRC_ENV} to an Aevora checkout to check aevora-agent-mcp")
def test_laptop_args_match_aevora_agent_mcp():
    source = (Path(os.environ[AEVORA_SRC_ENV]) / AGENT_MCP).read_text(encoding="utf-8")
    assert _agent_mcp_args(source) == laptop_agent.ARGS
