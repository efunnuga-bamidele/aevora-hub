import asyncio
import json
import os
import stat
import time

import pytest
from websockets.exceptions import InvalidStatus

from aevora_shared import protocol as p
from aevora_hub import link as linkmod
from aevora_hub.link import DeviceOffline, DeviceTimeout, DeviceUnknown, UntrustedResult

from conftest import FakeDevice, make_hub, pair_payload, paired, wait_for


async def test_pair_heartbeat_and_round_trip(hub):
    device = await paired(hub, "phone")
    try:
        entry = json.loads((hub.state_dir / "devices.json").read_text())["phone"]
        assert entry["device_id"] == device.device_id
        assert entry["pubkey"] == p.public_b64(device.key)
        assert entry["label"] == "POCO X7" and entry["battery"] == 77
        assert entry["preset"] == "assistant" and hub.link.online("phone")

        sending = asyncio.create_task(hub.link.send_request("phone", "open_app",
                                                            {"package": "com.example"}))
        req = await device.answer_one()
        result = await asyncio.wait_for(sending, 5)
    finally:
        await device.ws.close()
    assert req["device"] == device.device_id and req["category"] == "open"
    assert req["expires_at"] - req["issued_at"] == p.MAX_LIFETIME
    assert result["id"] == req["id"] and result["status"] == "done"
    await wait_for(lambda: not hub.link.online("phone"))


async def test_forged_result_is_refused(hub):
    device = await paired(hub)
    try:
        sending = asyncio.create_task(hub.link.send_request("phone", "device_status", {}))
        await device.answer_one(signing_key=p.generate_key())
        with pytest.raises(UntrustedResult, match="signature"):
            await asyncio.wait_for(sending, 5)
    finally:
        await device.ws.close()


async def test_v2_signing_device_pairs_beats_and_answers_a_large_result(hub):
    """A 0.1.5 agent signs scheme v2 (digest): pairing, Heartbeat and a ~1.3 MiB result verify."""
    device = await paired(hub, "phone", v2=True)
    try:
        sending = asyncio.create_task(hub.link.send_request("phone", "device_status", {}))
        big = {"png_base64": "QUJD" * (350 * 1024)}  # 1.4 MB of base64, like a screenshot
        req = await device.answer_one(result=big)
        result = await asyncio.wait_for(sending, 5)
    finally:
        await device.ws.close()
    assert result["id"] == req["id"] and result["status"] == "done"
    assert result["result"] == big


async def test_forged_v2_result_is_refused(hub):
    device = await paired(hub, v2=True)
    try:
        sending = asyncio.create_task(hub.link.send_request("phone", "device_status", {}))
        await device.answer_one(signing_key=p.generate_key())
        with pytest.raises(UntrustedResult, match="signature"):
            await asyncio.wait_for(sending, 5)
    finally:
        await device.ws.close()


async def test_timeout_gives_clear_message(tmp_path):
    hub = make_hub(tmp_path / "s", lifetime=1)
    await hub.link.start()
    device = await paired(hub)
    try:
        with pytest.raises(DeviceTimeout, match="No answer on the phone within 1 second"):
            await hub.link.send_request("phone", "device_status", {})
        assert len(device.received) == 0 and not hub.link.pending
    finally:
        await device.ws.close()
        await hub.link.stop()


def test_two_minute_wording():
    assert linkmod._duration(p.MAX_LIFETIME) == "2 minutes"


async def test_offline_and_unknown_devices(hub):
    device = await paired(hub)
    await device.ws.close()
    await wait_for(lambda: not hub.link.online("phone"))
    with pytest.raises(DeviceOffline, match="phone is offline"):
        await hub.link.send_request("phone", "device_status", {})
    with pytest.raises(DeviceUnknown):
        await hub.link.send_request("laptop", "device_status", {})


async def test_disconnect_while_waiting(hub):
    device = await paired(hub)
    sending = asyncio.create_task(hub.link.send_request("phone", "device_status", {}))
    await device.recv()
    await device.ws.close()
    with pytest.raises(DeviceOffline, match="disconnected"):
        await asyncio.wait_for(sending, 5)


async def test_heartbeat_seq_persists_across_restart(tmp_path):
    hub = make_hub(tmp_path / "s")
    await hub.link.start()
    device = await paired(hub)
    await device.heartbeat(seq=5)
    await wait_for(lambda: hub.devices.get("phone")["last_seq"] == 5)
    await device.ws.close()
    await hub.link.stop()

    again = make_hub(tmp_path / "s")  # restart: same state dir, fresh process state
    await again.link.start()
    device.payload = dict(device.payload, hub_url=f"ws://127.0.0.1:{again.link.port}")
    try:
        await device.connect()
        await device.heartbeat(seq=5)
        assert await device.recv() == ("error", {"reason": "heartbeat replayed"})
        await device.connect()
        await device.heartbeat(seq=6, issued_at=time.time() - 120)
        assert await device.recv() == ("error", {"reason": "heartbeat out of time window"})
        await device.connect()
        await device.heartbeat(seq=6)
        await wait_for(lambda: again.link.online("phone"))
    finally:
        await device.ws.close()
        await again.link.stop()


async def test_pairing_code_single_use_and_bound_to_name(hub):
    payload = pair_payload(hub, "tablet")
    async with FakeDevice(payload, label="Tab S9 FE", kind="tablet") as first:
        assert (await first.pair())[0] == "pair_accept"
    async with FakeDevice(payload) as second:
        assert await second.pair() == ("error", {"reason": "pairing refused"})
    assert list(hub.devices.entries) == ["tablet"]
    assert hub.devices.get("tablet")["kind"] == "tablet"


async def test_browser_origin_refused(hub):
    payload = pair_payload(hub, "phone")
    with pytest.raises(InvalidStatus):
        await FakeDevice(payload).connect(origin="https://evil.example")


def test_hub_key_is_private(tmp_path):
    from aevora_hub.keys import load_or_create
    key = load_or_create(tmp_path)
    assert stat.S_IMODE(os.stat(tmp_path / "hub_key").st_mode) == 0o600
    assert p.public_b64(load_or_create(tmp_path)) == p.public_b64(key)
