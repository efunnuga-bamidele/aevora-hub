import asyncio

import pytest
from fastmcp import Client

from aevora_hub import state
from aevora_hub.server import DESCRIPTIONS, DEVICE_TOOLS, NOT_YET_ON_DEVICES, NOTE, OFF
from aevora_shared import guardian

from conftest import make_hub, paired

EXPECTED = sorted(["list_devices", "get_audit", "device_status", "list_notifications", "open_app",
                   "read_screen", "tap", "scroll", "back", "home", "type_text", "list_files",
                   "get_file", "put_file", "delete_file", "screenshot"])


def _text(result):
    return result.content[0].text


async def test_tools_listed(mcp):
    async with Client(mcp) as client:
        tools = await client.list_tools()
    names = sorted(t.name for t in tools)
    print("MCP tools:", len(names), names)
    assert names == EXPECTED
    for t in tools:
        if t.name in DEVICE_TOOLS:
            assert t.input_schema["required"] == ["device"]


def test_device_tools_follow_taxonomy():
    assert set(DEVICE_TOOLS) == set(guardian.TOOLS) - NOT_YET_ON_DEVICES
    assert set(DESCRIPTIONS) == set(DEVICE_TOOLS)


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
                args = {} if name in ("list_devices", "get_audit") else {"device": "phone"}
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
    ("type_text", {"text": "4111 1111 1111 1111"}, "assistant"),  # card number: secret floor
    ("type_text", {"text": "my PIN is 4821"}, "autopilot"),
    ("open_app", {"package": "com.example"}, "conversation"),     # preset blocks above tier 0
])
async def test_hub_precheck_blocks_before_device(hub, mcp, tool, args, preset):
    device = await paired(hub, preset=preset)
    try:
        async with Client(mcp) as client:
            result = await client.call_tool(tool, {"device": "phone", "args": args},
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
