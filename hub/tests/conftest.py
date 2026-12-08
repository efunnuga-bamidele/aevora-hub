import asyncio
import time

import pytest
from websockets.asyncio.client import connect

from aevora_shared import protocol as p
from aevora_hub.audit import Audit
from aevora_hub.devices import Devices
from aevora_hub.keys import load_or_create
from aevora_hub.link import Link
from aevora_hub.pairing import issue
from aevora_hub.server import Hub, build_server


class FakeDevice:
    """Stands in for the Android Agent, using the Kotlin-parity Python protocol."""

    def __init__(self, payload, label="POCO X7", kind="phone", key=None, v2=False):
        self.payload, self.label, self.kind = payload, label, kind
        self.key = key or p.generate_key()
        self.v2 = v2  # sign as a 0.1.5+ agent does (signature scheme v2); else as 0.1.4 does
        self.guard = p.ReplayGuard()
        self.device_id = None
        self.ws = None
        self.seq = 0
        self.received = []

    async def connect(self, **kwargs):
        self.ws = await connect(self.payload["hub_url"], **kwargs)
        return self

    async def __aenter__(self):
        return await self.connect()

    async def __aexit__(self, *exc):
        await self.ws.close()

    async def recv(self, timeout=5):
        return p.parse_envelope(await asyncio.wait_for(self.ws.recv(), timeout))

    async def pair(self, code=None):
        req = p.sign({"device_name": self.label, "device_kind": self.kind,
                      "device_pubkey": p.public_b64(self.key),
                      "pairing_code": code or self.payload["pairing_code"]}, "PairRequest", self.key,
                     v2=self.v2)
        await self.ws.send(p.envelope("pair_request", req))
        kind, msg = await self.recv()
        if kind == "pair_accept":
            assert p.verify(msg, "PairAccept", self.payload["hub_pubkey"])
            assert msg["device_pubkey"] == p.public_b64(self.key)
            self.device_id = msg["device_id"]
        return kind, msg

    async def heartbeat(self, *, preset="assistant", battery=77, seq=None, issued_at=None):
        if seq is None:
            seq, self.seq = self.seq, self.seq + 1
        hb = p.sign({"device": self.device_id, "issued_at": int(issued_at or time.time()),
                     "seq": seq, "battery": battery, "preset": preset, "kill": False,
                     "app_version": "0.1.0-test"}, "Heartbeat", self.key, v2=self.v2)
        await self.ws.send(p.envelope("heartbeat", hb))

    async def answer_one(self, signing_key=None, status="done", result=None):
        kind, req = await self.recv()
        assert kind == "action_request"
        assert p.verify(req, "ActionRequest", self.payload["hub_pubkey"])
        self.guard.accept(req)
        self.received.append(req)
        result = p.sign({"id": req["id"], "status": status, "audit_ref": "dev-audit-1",
                         "result": result or {"tool": req["tool"], "echo": req["args"]}},
                        "ActionResult", signing_key or self.key, v2=self.v2)
        await self.ws.send(p.envelope("action_result", result))
        return req

    async def answer_forever(self):
        while True:
            await self.answer_one()


async def wait_for(predicate):
    for _ in range(300):
        if predicate():
            return
        await asyncio.sleep(0.01)
    raise AssertionError("condition not reached")


def make_hub(state_dir, lifetime=p.MAX_LIFETIME):
    state_dir.mkdir(parents=True, exist_ok=True)
    audit = Audit(state_dir)
    devices = Devices(state_dir)
    link = Link(devices, load_or_create(state_dir), audit, lifetime=lifetime)
    return Hub(state_dir, devices, audit, link)


def pair_payload(hub, name, **kw):
    """What `aevora-hub pair NAME` prints, for this test Hub's socket."""
    return issue(hub.state_dir, hub.link.key, name, device_url=hub.link.device_url,
                 port=hub.link.port, **kw)


@pytest.fixture
async def hub(tmp_path):
    hub = make_hub(tmp_path / "state")
    await hub.link.start()
    yield hub
    await hub.link.stop()
    hub.audit.close()


@pytest.fixture
def mcp(hub):
    return build_server(hub)  # auth=None: the test config has auth disabled


async def paired(hub, name="phone", preset="assistant", kind="phone", v2=False):
    """A FakeDevice of `kind` paired as `name` that has sent one Heartbeat (caller closes it)."""
    device = await FakeDevice(pair_payload(hub, name), kind=kind, v2=v2).connect()
    kind, _ = await device.pair()
    assert kind == "pair_accept"
    await device.heartbeat(preset=preset)
    await wait_for(lambda: hub.devices.get(name)["last_seq"] == 0)
    return device
