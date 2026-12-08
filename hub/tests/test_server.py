import asyncio

import pytest
from fastmcp import Client

from aevora_hub import state
from aevora_hub.server import (DEVICE_TOOLS, HANDOFF_TOOLS, KIND_NOTE, NOT_YET_ON_DEVICES,
                               NOTE, OFF, TOOL_KINDS, build_server, device_tools)
from aevora_shared import guardian

from conftest import make_hub, paired

EXPECTED = sorted(["list_devices", "get_audit", "device_status", "list_notifications", "open_app",
                   "read_screen", "tap", "scroll", "back", "home", "type_text", "list_files",
                   "get_file", "put_file", "delete_file", "screenshot", "list_windows",
                   "focus_window", "click", "press_keys", "chatgpt_handoff", "chatgpt_reply",
                   "chatgpt_fullcontrol_status", "chatgpt_fullcontrol_request",
                   "chatgpt_fullcontrol_claim", "chatgpt_fullcontrol_record"])

VALID = {"open_app": {"package": "com.example"}, "tap": {"node_id": 1},
         "scroll": {"direction": "down"}, "type_text": {"node_id": 1, "text": "hi"},
         "get_file": {"path": "a.txt"}, "delete_file": {"path": "a.txt"},
         "put_file": {"path": "a.txt", "base64": "aGk="}, "focus_window": {"id": "{w}"},
         "click": {"x": 1, "y": 2}, "press_keys": {"keys": "ctrl+s"},
         "chatgpt_handoff": {"prompt": "hello"}, "chatgpt_reply": {"handoff_id": "abcdefgh"},
         "chatgpt_fullcontrol_request": {"scope": "minutes:15"},
         "chatgpt_fullcontrol_record": {"slot": "abcdefgh", "fallback_reason": "other"}}
NO_DEVICE_ARG = {"list_devices", "get_audit", "chatgpt_reply", "chatgpt_fullcontrol_status",
                 "chatgpt_fullcontrol_record"}


def _text(result):
    return result.content[0].text


async def test_tools_listed(mcp):
    async with Client(mcp) as client:
        tools = await client.list_tools()
    names = sorted(t.name for t in tools)
    print("MCP tools:", len(names), names)
    assert names == EXPECTED
    required = {t.name: t.input_schema["required"] for t in tools if t.name in DEVICE_TOOLS}
    assert all(r[0] == "device" for r in required.values())
    assert required["type_text"] == ["device", "text"]  # node_id: phone and tablet only
    assert required["click"] == ["device", "x", "y"]
    assert required["focus_window"] == ["device", "id"]
    assert required["put_file"] == ["device", "path", "base64"]
    assert required["tap"] == ["device"]
    for t in tools:
        assert t.description and "\n" not in t.description.strip(), t.name


def test_device_tools_follow_taxonomy():
    assert set(DEVICE_TOOLS) == set(guardian.TOOLS) - NOT_YET_ON_DEVICES - HANDOFF_TOOLS
    assert sorted(fn.__name__ for fn in device_tools(None)) == sorted(DEVICE_TOOLS)
    assert set(TOOL_KINDS) == set(DEVICE_TOOLS) | HANDOFF_TOOLS


def test_docstrings_name_the_device_kinds_a_tool_is_limited_to():
    for fn in device_tools(None):
        kinds, doc = TOOL_KINDS[fn.__name__], fn.__doc__
        note = KIND_NOTE.get(kinds)
        if note:
            assert doc.startswith(note), fn.__name__
        else:  # served by every kind: no "only" note that would mislead
            assert not any(doc.startswith(n) for n in KIND_NOTE.values()), fn.__name__


@pytest.fixture
async def short_hub(tmp_path):
    """A Hub whose requests expire in 1 s, so a request that wrongly reaches a silent device
    fails fast instead of waiting out the full lifetime."""
    hub = make_hub(tmp_path / "short", lifetime=1)
    await hub.link.start()
    yield hub
    await hub.link.stop()
    hub.audit.close()


@pytest.mark.parametrize("tool,args,kind,works_on", [
    ("list_windows", {}, "phone", "laptop"),
    ("focus_window", {"id": "{w}"}, "tablet", "laptop"),
    ("click", {"x": 1, "y": 2}, "phone", "laptop"),
    ("press_keys", {"keys": "ctrl+s"}, "tablet", "laptop"),
    ("read_screen", {}, "laptop", "phone and tablet"),
    ("open_app", {"package": "com.example"}, "laptop", "phone and tablet"),
    ("device_status", {}, "laptop", "phone and tablet"),
])
async def test_wrong_device_kind_refused_by_the_hub(short_hub, tool, args, kind, works_on):
    hub = short_hub
    device = await paired(hub, name="box", kind=kind)
    try:
        async with Client(build_server(hub)) as client:
            result = await client.call_tool(tool, {"device": "box", **args},
                                            raise_on_error=False)
        assert result.is_error
        assert _text(result).startswith(f"{tool} is not available on the box (a {kind})")
        assert f"works on {works_on} devices only" in _text(result)
        with pytest.raises(asyncio.TimeoutError):
            await device.recv(timeout=0.2)  # nothing reached the device
    finally:
        await device.ws.close()
    assert hub.audit.recent(1)[0]["status"] == "wrong_device_kind"


async def test_laptop_tool_reaches_a_laptop_with_its_args(hub, mcp):
    device = await paired(hub, name="laptop", kind="laptop")
    answering = asyncio.create_task(device.answer_one())
    try:
        async with Client(mcp) as client:
            result = await client.call_tool("click", {"device": "laptop", "x": 5, "y": 6,
                                                      "button": "right"})
        req = await answering
    finally:
        await device.ws.close()
    assert (req["tool"], req["args"]) == ("click", {"x": 5, "y": 6, "button": "right"})
    assert result.structured_content["status"] == "done"


@pytest.mark.parametrize("kind,args,error", [
    ("phone", {"text": "hi"}, "needs node_id"),
    ("tablet", {"text": "hi"}, "needs node_id"),
    ("laptop", {"text": "hi", "node_id": 2}, "leave out node_id"),
])
async def test_type_text_node_id_follows_the_device_kind(short_hub, kind, args, error):
    hub = short_hub
    device = await paired(hub, name="dev", kind=kind)
    try:
        async with Client(build_server(hub)) as client:
            result = await client.call_tool("type_text", {"device": "dev", **args},
                                            raise_on_error=False)
        assert result.is_error and error in _text(result)
        with pytest.raises(asyncio.TimeoutError):
            await device.recv(timeout=0.2)
    finally:
        await device.ws.close()


async def test_type_text_on_the_laptop_sends_text_only(hub, mcp):
    device = await paired(hub, name="laptop", kind="laptop")
    answering = asyncio.create_task(device.answer_one())
    try:
        async with Client(mcp) as client:
            await client.call_tool("type_text", {"device": "laptop", "text": "hello"})
        req = await answering
    finally:
        await device.ws.close()
    assert req["args"] == {"text": "hello"}



async def test_device_tool_round_trip_through_mcp(hub, mcp):
    device = await paired(hub)
    answering = asyncio.create_task(device.answer_one())
    try:
        async with Client(mcp) as client:
            result = await client.call_tool("device_status", {"device": "phone"})
            listed = await client.call_tool("list_devices", {})
            audit = await client.call_tool("get_audit", {"limit": 5})
        req = await answering
    finally:
        await device.ws.close()
    assert result.structured_content == {"device": "phone", "status": "done",
                                         "result": {"tool": "device_status", "echo": {}},
                                         "note": NOTE}
    assert req["tool"] == "device_status"
    assert listed.structured_content["result"][0]["device"] == "phone"
    assert listed.structured_content["result"][0]["online"] is True
    rows = audit.structured_content["result"]
    assert rows[0]["event"] == "tool_call" and rows[0]["request_id"] == req["id"]


async def test_kill_refuses_every_tool(tmp_path):
    from aevora_hub.server import build_server
    hub = make_hub(tmp_path / "s", lifetime=1)  # without the kill check this fails fast
    await hub.link.start()
    device = await paired(hub)
    state.set_off(hub.state_dir, True)
    try:
        async with Client(build_server(hub)) as client:
            for name in EXPECTED:
                if name == "chatgpt_fullcontrol_claim":
                    continue  # answers use ask_me when off (test_handoff)
                args = dict(VALID.get(name, {}))
                if name not in NO_DEVICE_ARG:
                    args["device"] = "phone"
                result = await client.call_tool(name, args, raise_on_error=False)
                assert result.is_error and _text(result) == OFF, name
        with pytest.raises(asyncio.TimeoutError):
            await device.recv(timeout=0.2)  # nothing reached the device
    finally:
        await device.ws.close()
        await hub.link.stop()
    state.set_off(hub.state_dir, False)
    assert not state.is_off(hub.state_dir)


@pytest.mark.parametrize("tool,args,preset", [
    ("type_text", {"node_id": 3, "text": "4111 1111 1111 1111"}, "assistant"),  # secret floor
    ("type_text", {"node_id": 3, "text": "my PIN is 4821"}, "autopilot"),
    ("open_app", {"package": "com.example"}, "conversation"),     # preset blocks above tier 0
])
async def test_hub_precheck_blocks_before_device(hub, mcp, tool, args, preset):
    device = await paired(hub, preset=preset)
    try:
        async with Client(mcp) as client:
            result = await client.call_tool(tool, {"device": "phone", **args},
                                            raise_on_error=False)
        assert result.is_error and "Blocked by the Hub's Guardian" in _text(result)
        with pytest.raises(asyncio.TimeoutError):
            await device.recv(timeout=0.2)
    finally:
        await device.ws.close()
    assert hub.audit.recent(1)[0]["status"] == "blocked_by_hub"


def test_purchase_floor_reaches_the_hub_precheck():
    # No device tool is a purchase; the floor the pre-check applies still blocks one in every preset.
    assert all(guardian.decide("purchase", pr) == guardian.BLOCK for pr in guardian.PRESETS)


async def test_offline_and_unknown_through_mcp(hub, mcp):
    device = await paired(hub)
    await device.ws.close()
    async with Client(mcp) as client:
        for _ in range(100):
            if not hub.link.online("phone"):
                break
            await asyncio.sleep(0.01)
        offline = await client.call_tool("screenshot", {"device": "phone"}, raise_on_error=False)
        unknown = await client.call_tool("screenshot", {"device": "laptop"}, raise_on_error=False)
    assert offline.is_error and "The phone is offline" in _text(offline)
    assert unknown.is_error and "No device is paired as 'laptop'" in _text(unknown)


async def test_timeout_through_mcp(tmp_path):
    from aevora_hub.server import build_server
    hub = make_hub(tmp_path / "s", lifetime=1)
    await hub.link.start()
    device = await paired(hub)
    try:
        async with Client(build_server(hub)) as client:
            result = await client.call_tool("home", {"device": "phone"}, raise_on_error=False)
    finally:
        await device.ws.close()
        await hub.link.stop()
    assert result.is_error and "No answer on the phone within 1 second" in _text(result)
    assert "Do not retry unless the user asks" in _text(result)


async def test_typed_args_reach_the_device_as_its_args_object(hub, mcp):
    device = await paired(hub)
    answering = asyncio.create_task(device.answer_one())
    try:
        async with Client(mcp) as client:
            result = await client.call_tool("tap", {"device": "phone", "x": 10, "y": 20})
        req = await answering
    finally:
        await device.ws.close()
    assert req["args"] == {"x": 10, "y": 20}  # unset node_id is left out, not sent as null
    assert result.structured_content["status"] == "done"


async def test_wrong_arg_type_refused_before_the_device(hub, mcp):
    device = await paired(hub)
    try:
        async with Client(mcp) as client:
            result = await client.call_tool("scroll", {"device": "phone", "direction": "sideways"},
                                            raise_on_error=False)
        assert result.is_error
        with pytest.raises(asyncio.TimeoutError):
            await device.recv(timeout=0.2)
    finally:
        await device.ws.close()


async def test_switching_off_cancels_a_pending_request(hub, mcp):
    device = await paired(hub)  # never answers: the request waits on its approval card
    try:
        async with Client(mcp) as client:
            call = asyncio.create_task(client.call_tool("home", {"device": "phone"},
                                                        raise_on_error=False))
            await device.recv()  # the request reached the device and is pending
            state.set_off(hub.state_dir, True)
            result = await asyncio.wait_for(call, 5)
    finally:
        await device.ws.close()
    assert result.is_error and "the pending request was cancelled" in _text(result)
    assert hub.link.pending == {}
    assert hub.audit.recent(1)[0]["status"] == "cancelled_hub_off"
