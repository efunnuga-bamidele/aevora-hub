"""The Hub's typed MCP tools and the Android Agent's tool handlers must use the same arg keys.

The Kotlin side is read with simple regexes over the handler sources: ScreenTools reads args with
string(args, "k") / int(args, "k"), FilesTool with args["k"], HubLink with req.args["k"]. Each
Kotlin function that reads args is mapped to the tool(s) it serves; a new reading function with
no entry in FUNCTION_TOOLS fails the test, so it cannot be missed.
"""
import inspect
import re
import types
import typing
from pathlib import Path

from aevora_hub.server import DEVICE_TOOLS, device_tools

LINK = Path(__file__).resolve().parents[2] / "android/app/src/main/java/org/aevora/agent/link"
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


def test_python_tool_args_match_kotlin_handlers():
    kotlin, python = kotlin_args(), python_args()
    assert set(python) == set(DEVICE_TOOLS)
    for tool in DEVICE_TOOLS:
        expected = kotlin.get(tool, {})
        assert set(python[tool]) == set(expected), tool
        for key, kotlin_type in expected.items():
            if kotlin_type is not None:
                assert python[tool][key] is kotlin_type, f"{tool}.{key}"
