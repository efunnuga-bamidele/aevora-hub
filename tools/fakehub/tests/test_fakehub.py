import asyncio
import json
import time

import pytest
from websockets.asyncio.client import connect

from aevora_shared import protocol as p
from fakehub import PAIRING_SECONDS, FakeHub, load_script, use_script


class Clock:
    def __init__(self):
        self.now = time.time()

    def __call__(self):
        return self.now


class HubRefused(Exception):
    """The device abandons pairing: the PairAccept is not for this device."""


class FakeDevice:
    """Stands in for the Android Agent: its own key, pairing, heartbeats, signed results."""

    def __init__(self, payload, name="POCO X7"):
        self.payload, self.name = payload, name
        self.key = p.generate_key()
        self.guard = p.ReplayGuard()
        self.device_id = None
        self.ws = None
        self.seq = 0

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
            if not p.verify(msg, "PairAccept", self.payload["hub_pubkey"]):
                raise HubRefused("bad hub signature")
            if msg["device_pubkey"] != p.public_b64(self.key):
                raise HubRefused("PairAccept names a different device key")
            self.device_id = msg["device_id"]
        return kind, msg

    async def heartbeat(self, battery=77, *, seq=None, issued_at=None):
        if seq is None:
            seq, self.seq = self.seq, self.seq + 1
        hb = p.sign({"device": self.device_id, "issued_at": int(issued_at or time.time()),
                     "seq": seq, "battery": battery, "preset": "assistant",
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


async def test_pair_accept_echoes_stored_key_and_name(hub):
    async with FakeDevice(hub.new_pairing()) as device:
        kind, msg = await device.pair()
    assert kind == "pair_accept"
    assert msg["device_pubkey"] == p.public_b64(device.key) and msg["device_name"] == "POCO X7"


async def test_pair_accept_with_other_pubkey_refused_by_device(hub, monkeypatch):
    other = p.public_b64(p.generate_key())

    def swapped(device_id):
        info = hub.devices[device_id]
        return p.sign({"device_id": device_id, "device_pubkey": other,
                       "device_name": info["name"]}, "PairAccept", hub.key)

    monkeypatch.setattr(hub, "_pair_accept", swapped)
    async with FakeDevice(hub.new_pairing()) as device:
        with pytest.raises(HubRefused, match="different device key"):
            await device.pair()


async def _paired(hub):
    payload = hub.new_pairing()
    async with FakeDevice(payload) as device:
        await device.pair()
    return payload, device


async def test_heartbeat_replay_refused(hub):
    payload, device = await _paired(hub)
    async with connect(payload["hub_url"]) as ws:
        device.ws = ws
        await device.heartbeat(seq=5)
        await wait_for(lambda: hub.last_seq.get(device.device_id) == 5)
    async with connect(payload["hub_url"]) as ws:
        device.ws = ws
        await device.heartbeat(seq=5)  # the same signed bytes again would be refused alike
        assert await device.recv() == ("error", {"reason": "heartbeat replayed"})
    async with connect(payload["hub_url"]) as ws:
        device.ws = ws
        await device.heartbeat(seq=4)
        assert await device.recv() == ("error", {"reason": "heartbeat replayed"})
    assert hub.last_seq[device.device_id] == 5


async def test_stale_and_future_heartbeat_refused(hub):
    payload, device = await _paired(hub)
    now = int(hub.clock())
    for issued_at in (now - 62, now + 62):
        async with connect(payload["hub_url"]) as ws:
            device.ws = ws
            await device.heartbeat(issued_at=issued_at)
            assert await device.recv() == ("error", {"reason": "heartbeat out of time window"})
    assert device.device_id not in hub.last_seq


async def test_fresh_higher_seq_accepted(hub):
    payload, device = await _paired(hub)
    hub.clock.now = float(int(hub.clock.now))  # whole seconds: the 60 s edge is inclusive
    async with connect(payload["hub_url"]) as ws:
        device.ws = ws
        await device.heartbeat(seq=1, issued_at=int(hub.clock()) - 60)
        await wait_for(lambda: hub.last_seq.get(device.device_id) == 1)
        await device.heartbeat(seq=2, issued_at=int(hub.clock()) + 60)
        await wait_for(lambda: hub.last_seq.get(device.device_id) == 2)


async def test_script_mode_sends_steps_after_first_heartbeat(hub, tmp_path):
    script = tmp_path / "script.txt"
    script.write_text("# CI\n\ndevice_status {}\nopen_app {\"app\": \"maps\"}\n")
    use_script(hub, load_script(script))
    payload = json.loads((tmp_path / "state" / "pairing.json").read_text())
    async with FakeDevice(payload) as device:
        await device.pair()
        await device.heartbeat()
        first = await device.answer_one()
        second = await device.answer_one()
        lines_path = tmp_path / "state" / "results.jsonl"
        await wait_for(lambda: lines_path.exists() and len(lines_path.read_text().splitlines()) == 2)
    lines = [json.loads(x) for x in lines_path.read_text().splitlines()]
    assert [(first["tool"], first["args"]), (second["tool"], second["args"])] == [
        ("device_status", {}), ("open_app", {"app": "maps"})]
    assert [(x["device"], x["tool"], x["signature_ok"], x["result"]["status"]) for x in lines] == [
        (device.device_id, "device_status", True, "done"), (device.device_id, "open_app", True, "done")]
