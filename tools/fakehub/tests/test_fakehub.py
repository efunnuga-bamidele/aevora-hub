import asyncio
import json
import time

import pytest
from websockets.asyncio.client import connect

from aevora_shared import protocol as p
from fakehub import PAIRING_SECONDS, FakeHub


class Clock:
    def __init__(self):
        self.now = time.time()

    def __call__(self):
        return self.now


class FakeDevice:
    """Stands in for the Android Agent: its own key, pairing, heartbeats, signed results."""

    def __init__(self, payload, name="POCO X7"):
        self.payload, self.name = payload, name
        self.key = p.generate_key()
        self.guard = p.ReplayGuard()
        self.device_id = None
        self.ws = None

    async def __aenter__(self):
        self.ws = await connect(self.payload["hub_url"])
        return self

    async def __aexit__(self, *exc):
        await self.ws.close()

    async def recv(self):
        return p.parse_envelope(await asyncio.wait_for(self.ws.recv(), 5))

    async def pair(self, code=None):
        req = p.sign({"device_name": self.name, "device_kind": "phone",
                      "device_pubkey": p.public_b64(self.key),
                      "pairing_code": code or self.payload["pairing_code"]}, "PairRequest", self.key)
        await self.ws.send(p.envelope("pair_request", req))
        kind, msg = await self.recv()
        if kind == "pair_accept":
            assert p.verify(msg, "PairAccept", self.payload["hub_pubkey"])
            self.device_id = msg["device_id"]
        return kind, msg

    async def heartbeat(self, battery=77):
        hb = p.sign({"device": self.device_id, "battery": battery, "preset": "assistant",
                     "kill": False, "app_version": "0.1.0-test"}, "Heartbeat", self.key)
        await self.ws.send(p.envelope("heartbeat", hb))

    async def answer_one(self, signing_key=None):
        kind, req = await self.recv()
        assert kind == "action_request"
        assert p.verify(req, "ActionRequest", self.payload["hub_pubkey"])
        self.guard.accept(req)
        result = {"id": req["id"], "status": "done", "audit_ref": "dev-audit-1",
                  "result": {"tool": req["tool"], "category": req["category"], "tier": req["tier"]}}
        result = p.sign(result, "ActionResult", signing_key or self.key)
        await self.ws.send(p.envelope("action_result", result))
        return req


@pytest.fixture
async def hub(tmp_path):
    hub = FakeHub(tmp_path / "state", clock=Clock(), log=lambda *a: None)
    await hub.start()
    yield hub
    await hub.stop()


async def wait_for(predicate):
    for _ in range(200):
        if predicate():
            return
        await asyncio.sleep(0.01)
    raise AssertionError("condition not reached")


async def test_end_to_end(hub, tmp_path):
    payload = hub.new_pairing()
    assert payload["hub_url"].startswith("ws://127.0.0.1:")
    async with FakeDevice(payload) as device:
        kind, _ = await device.pair()
        assert kind == "pair_accept"
        stored = json.loads((tmp_path / "state" / "devices.json").read_text())
        assert stored[device.device_id]["pubkey"] == p.public_b64(device.key)

        await device.heartbeat(battery=64)
        await wait_for(lambda: device.device_id in hub.heartbeats)
        assert hub.heartbeats[device.device_id]["battery"] == 64

        sending = asyncio.create_task(hub.send(device.device_id, "reply_notification",
                                               {"key": "n1", "text": "On my way"}))
        req = await device.answer_one()
        result, ok = await asyncio.wait_for(sending, 5)
    assert ok
    assert req["category"] == "send" and req["tier"] == 3
    assert req["expires_at"] - req["issued_at"] == p.MAX_LIFETIME
    assert result["status"] == "done" and result["id"] == req["id"]
    assert result["result"] == {"tool": "reply_notification", "category": "send", "tier": 3}


async def test_result_with_wrong_signature_not_trusted(hub):
    async with FakeDevice(hub.new_pairing()) as device:
        await device.pair()
        sending = asyncio.create_task(hub.send(device.device_id, "device_status", {}))
        await device.answer_one(signing_key=p.generate_key())
        result, ok = await asyncio.wait_for(sending, 5)
    assert not ok and result["status"] == "done"


async def test_pairing_code_single_use(hub):
    payload = hub.new_pairing()
    async with FakeDevice(payload) as first:
        assert (await first.pair())[0] == "pair_accept"
    async with FakeDevice(payload, name="Tab S9 FE") as second:
        kind, msg = await second.pair()
    assert (kind, msg) == ("error", {"reason": "pairing refused"})
    assert len(hub.devices) == 1


async def test_pairing_code_expires(hub):
    payload = hub.new_pairing()
    hub.clock.now += PAIRING_SECONDS
    async with FakeDevice(payload) as device:
        kind, msg = await device.pair()
    assert (kind, msg) == ("error", {"reason": "pairing refused"})
    assert hub.devices == {}


async def test_pairing_code_valid_before_expiry(hub):
    payload = hub.new_pairing()
    hub.clock.now += PAIRING_SECONDS - 1
    async with FakeDevice(payload) as device:
        assert (await device.pair())[0] == "pair_accept"


async def test_paired_device_reconnects_with_heartbeat(hub):
    payload = hub.new_pairing()
    async with FakeDevice(payload) as device:
        await device.pair()
    async with connect(payload["hub_url"]) as ws:
        device.ws = ws
        await device.heartbeat()
        await wait_for(lambda: device.device_id in hub.links)
        sending = asyncio.create_task(hub.send(device.device_id, "open_app", {"app": "maps"}))
        await device.answer_one()
        assert (await asyncio.wait_for(sending, 5))[1]


async def test_unknown_or_forged_heartbeat_refused(hub):
    payload = hub.new_pairing()
    async with FakeDevice(payload) as device:
        await device.pair()
    async with connect(payload["hub_url"]) as ws:
        impostor = FakeDevice(payload)
        impostor.ws, impostor.device_id = ws, device.device_id  # right id, wrong key
        await impostor.heartbeat()
        assert await impostor.recv() == ("error", {"reason": "heartbeat refused"})


async def test_build_request_takes_category_and_tier_from_taxonomy(hub):
    req = hub.build_request("dev-test", "put_file", {"name": "notes.txt"})
    assert (req["category"], req["tier"]) == ("file_write", 2)
    assert p.verify(req, "ActionRequest", p.public_b64(hub.key))
    with pytest.raises(ValueError):
        hub.build_request("dev-test", "format_disk", {})


async def test_hub_key_persists(tmp_path):
    first = FakeHub(tmp_path, log=lambda *a: None)
    second = FakeHub(tmp_path, log=lambda *a: None)
    assert p.public_b64(first.key) == p.public_b64(second.key)
    assert (tmp_path / "hub_ed25519.b64").stat().st_mode & 0o077 == 0
