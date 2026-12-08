"""The laptop adapter against the real Hub link (hub/aevora_hub/link.py), in-process over loopback,
with the real MCP client talking to a stand-in aevora-agent-mcp over stdio."""
import asyncio
import json
import sys
from pathlib import Path

import pytest

from aevora_shared import protocol as p
from aevora_hub.audit import Audit
from aevora_hub.devices import Devices
from aevora_hub.keys import load_or_create
from aevora_hub.link import Link
from aevora_hub.pairing import issue
from aevora_laptop import store
from aevora_laptop.adapter import Laptop, PairingError, pair
from aevora_laptop.agent import OFF_REASON, AgentClient

from laptop_fakes import approver, paths_in

FAKE_AGENT = Path(__file__).with_name("fake_agent_mcp.py")


async def wait_for(predicate, seconds=5):
    for _ in range(int(seconds / 0.01)):
        if predicate():
            return
        await asyncio.sleep(0.01)
    raise AssertionError("condition not reached")


@pytest.fixture
async def link(tmp_path):
    state = tmp_path / "hub"
    state.mkdir()
    audit = Audit(state)
    link = Link(Devices(state), load_or_create(state), audit)
    await link.start()
    yield link
    await link.stop()
    audit.close()


@pytest.fixture
def agent_state(tmp_path):
    folder = tmp_path / "agent"
    folder.mkdir()
    return folder


async def paired_laptop(tmp_path, link, agent_state, **kw):
    paths = paths_in(tmp_path / "laptop")
    config = store.Config(device_name="Aevora test laptop",
                          agent_command=(sys.executable, str(FAKE_AGENT), str(agent_state)))
    device_id = await pair(paths, config, json.dumps(issue(link.state_dir, link.key, "laptop", port=link.port)))
    laptop = Laptop(paths, config, agent=AgentClient(config.agent_command), approver=approver(),
                    battery=lambda: 64, **kw)
    return laptop, device_id


def linked(link):
    """Online over the adapter's own link (the pairing connection has gone and a Heartbeat came)."""
    return link.online("laptop") and link.devices.get("laptop")["last_seq"] >= 0


def calls(agent_state):
    path = agent_state / "calls.jsonl"
    lines = path.read_text().splitlines() if path.exists() else []
    return [json.loads(line)["tool"] for line in lines]


async def test_pair_heartbeat_and_round_trip(tmp_path, link, agent_state):
    laptop, device_id = await paired_laptop(tmp_path, link, agent_state, heartbeat_seconds=0.2)
    entry = link.devices.get("laptop")
    assert entry["device_id"] == device_id and entry["kind"] == "laptop"
    assert entry["pubkey"] == p.public_b64(laptop.key) and entry["label"] == "Aevora test laptop"
    assert (laptop.paths.key.stat().st_mode & 0o777) == 0o600
    (agent_state / "on").touch()
    running = asyncio.create_task(laptop.run())
    try:
        await wait_for(lambda: link.online("laptop") and link.devices.get("laptop")["last_seq"] >= 1)
        entry = link.devices.get("laptop")
        assert entry["battery"] == 64 and entry["preset"] == "assistant"
        result = await link.send_request("laptop", "screenshot", {})
    finally:
        running.cancel()
        await asyncio.gather(running, return_exceptions=True)
    assert result["status"] == "done"
    assert result["result"]["content"] == [{"type": "image", "data": "iVBORw0KGgo=",
                                            "mimeType": "image/png"}]
    # Two window checks (before the approval and before running), then the tool itself, once.
    assert calls(agent_state) == ["list_windows", "list_windows", "screenshot"]
    assert int(laptop.paths.seq.read_text()) > link.devices.get("laptop")["last_seq"]


async def test_agent_off_answers_error(tmp_path, link, agent_state):
    laptop, _ = await paired_laptop(tmp_path, link, agent_state)
    running = asyncio.create_task(laptop.run())
    try:
        await wait_for(lambda: linked(link))
        result = await link.send_request("laptop", "list_windows", {})
    finally:
        running.cancel()
        await asyncio.gather(running, return_exceptions=True)
    assert result["status"] == "error"
    assert result["result"] == {"reason": "Aevora Agent is off on the laptop — switch it on there"}
    assert OFF_REASON == result["result"]["reason"]
    assert laptop.approver.prompter.shown == [] and calls(agent_state) == []


async def test_agent_not_installed_answers_error(tmp_path, link, agent_state):
    laptop, _ = await paired_laptop(tmp_path, link, agent_state)
    laptop.agent = AgentClient(("/nonexistent/aevora-agent-mcp",))
    running = asyncio.create_task(laptop.run())
    try:
        await wait_for(lambda: linked(link))
        result = await link.send_request("laptop", "screenshot", {})
    finally:
        running.cancel()
        await asyncio.gather(running, return_exceptions=True)
    assert result["status"] == "error" and result["result"]["reason"] == OFF_REASON


async def test_kill_switch_blocks_connecting(tmp_path, link, agent_state):
    laptop, _ = await paired_laptop(tmp_path, link, agent_state, kill_poll=0.05)
    store.set_off(laptop.paths, True)
    running = asyncio.create_task(laptop.run())
    try:
        await asyncio.sleep(0.5)
        assert not linked(link) and link.devices.get("laptop")["last_seq"] == -1
        store.set_off(laptop.paths, False)  # back on: it connects
        await wait_for(lambda: linked(link))
        store.set_off(laptop.paths, True)  # off while connected: the link drops and stays down
        await wait_for(lambda: not link.online("laptop"))
        seq = link.devices.get("laptop")["last_seq"]
        await asyncio.sleep(0.3)
        assert not link.online("laptop") and link.devices.get("laptop")["last_seq"] == seq
    finally:
        running.cancel()
        await asyncio.gather(running, return_exceptions=True)


async def test_pairing_refuses_bad_payload_and_reused_code(tmp_path, link, agent_state):
    paths = paths_in(tmp_path / "other")
    config = store.Config()
    with pytest.raises(PairingError):
        await pair(paths, config, "not json")
    payload = json.dumps(issue(link.state_dir, link.key, "laptop", port=link.port))
    await pair(paths, config, payload)
    with pytest.raises(PairingError, match="refused"):
        await pair(paths_in(tmp_path / "third"), config, payload)  # the code works once
