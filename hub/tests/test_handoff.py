"""Send to ChatGPT hand-off on the Hub: Ask me, the Full control gate, the encrypted log, and
the Hub's locks under parallel tool calls."""
import asyncio
import json
import time

import pytest
from fastmcp import Client

from aevora_hub import cli, handoff, move, state
from aevora_hub.handoff import HandoffLog
from aevora_hub.server import build_server
from aevora_shared import protocol as p

from conftest import FakeDevice, make_hub, paired, wait_for

PROMPT = "Summarise the Bosch boiler Modbus map zx-marker-7731"
REPLY = "Here is the summary qv-reply-5520"


def _data(result):
    return result.structured_content if result.structured_content is not None else json.loads(
        result.content[0].text)


async def answer(device, result, status="done", signing_key=None):
    """Answer the next ActionRequest with `result` (a function of the request, or a value)."""
    kind, req = await device.recv()
    assert kind == "action_request" and p.verify(req, "ActionRequest", device.payload["hub_pubkey"])
    body = result(req) if callable(result) else result
    msg = p.sign({"id": req["id"], "status": status, "audit_ref": "dev-1", "result": body},
                 "ActionResult", signing_key or device.key)
    await device.ws.send(p.envelope("action_result", msg))
    return req


def grant_for(device, req, *, scope=None, daily_limit=10, seconds=3600, key=None, **override):
    now = int(time.time())
    grant = {"request_id": req["id"], "device": device.device_id,
             "scope": scope or req["args"]["scope"], "issued_at": now,
             "expires_at": now + seconds, "daily_limit": daily_limit}
    return p.sign(grant, "FullControlGrant", key or device.key) | override


async def send_reply(device, handoff_id, text, key=None, unsigned=False):
    msg = {"handoff_id": handoff_id, "device": device.device_id, "text": text,
           "issued_at": int(time.time())}
    if not unsigned:
        msg = p.sign(msg, "HandoffReply", key or device.key)
    await device.ws.send(p.envelope("handoff_reply", msg))


@pytest.fixture
async def setup(hub):
    device = await paired(hub)
    async with Client(build_server(hub)) as client:
        yield hub, device, client
    await device.ws.close()


async def open_handoff(client, device, prompt=PROMPT):
    call = asyncio.create_task(client.call_tool("chatgpt_handoff",
                                                {"prompt": prompt, "device": "phone"}))
    req = await answer(device, {})
    out = _data(await call)
    assert req["tool"] == "chatgpt_open" and req["category"] == "type_text"
    assert req["args"] == {"handoff_id": out["handoff_id"], "prompt": prompt}
    return out["handoff_id"]


async def get_grant(client, device, scope="minutes:60", **kw):
    call = asyncio.create_task(client.call_tool("chatgpt_fullcontrol_request",
                                                {"device": "phone", "scope": scope}))
    req = await answer(device, lambda r: grant_for(device, r, **kw))
    assert req["tool"] == "fullcontrol_grant" and req["category"] == "ai_handoff"
    return _data(await call)


async def claim(client, task_id="t1", prompt=PROMPT):
    return _data(await client.call_tool("chatgpt_fullcontrol_claim",
                                        {"task_id": task_id, "prompt": prompt}))


# --- Ask me ----------------------------------------------------------------------------------
async def test_ask_me_round_trip(setup):
    hub, device, client = setup
    hid = await open_handoff(client, device)
    waiting = asyncio.create_task(client.call_tool("chatgpt_reply", {"handoff_id": hid}))
    await send_reply(device, hid, REPLY)
    out = _data(await waiting)
    assert out["status"] == "reply" and out["reply"] == REPLY and "Outside content" in out["note"]
    [row] = hub.handoff.log.rows()
    assert (row["mode"], row["prompt"], row["reply"]) == ("ask_me", PROMPT, REPLY)
    rows = hub.audit.recent(20)
    assert any(r["event"] == "handoff_reply" and r["status"] == "done" for r in rows)
    assert all(PROMPT not in json.dumps(r) and REPLY not in json.dumps(r) for r in rows)
    # Collected once: the id is no longer waiting.
    again = await client.call_tool("chatgpt_reply", {"handoff_id": hid}, raise_on_error=False)
    assert again.is_error


async def test_forged_reply_ignored_then_genuine_accepted(setup):
    hub, device, client = setup
    hid = await open_handoff(client, device)
    await send_reply(device, hid, "forged text", key=p.generate_key())
    out = _data(await client.call_tool("chatgpt_reply", {"handoff_id": hid, "wait_seconds": 1}))
    assert out["status"] == "no_reply_yet"
    assert hub.audit.recent(1)[0]["reason"] == "signature"
    await send_reply(device, hid, REPLY)
    out = _data(await client.call_tool("chatgpt_reply", {"handoff_id": hid, "wait_seconds": 5}))
    assert out["reply"] == REPLY


async def test_unsigned_reply_refused(setup):
    hub, device, client = setup
    hid = await open_handoff(client, device)
    await send_reply(device, hid, "unsigned text", unsigned=True)
    kind, msg = await device.recv()
    assert kind == "error"  # fails the schema: the connection is closed
    await wait_for(lambda: not hub.link.online("phone"))
    out = _data(await client.call_tool("chatgpt_reply", {"handoff_id": hid, "wait_seconds": 1}))
    assert out["status"] == "no_reply_yet"


async def test_reply_for_another_devices_handoff_refused(hub):
    phone, tablet = await paired(hub, "phone"), await paired(hub, "tablet", kind="tablet")
    try:
        async with Client(build_server(hub)) as client:
            hid = await open_handoff(client, phone)
            await send_reply(tablet, hid, REPLY)
            await wait_for(lambda: hub.audit.recent(1)[0]["reason"] == "not_waiting")
            out = _data(await client.call_tool("chatgpt_reply",
                                               {"handoff_id": hid, "wait_seconds": 1}))
            assert out["status"] == "no_reply_yet"
    finally:
        await phone.ws.close()
        await tablet.ws.close()


async def test_secret_lines_in_reply_are_hidden(setup):
    hub, device, client = setup
    hid = await open_handoff(client, device)
    await send_reply(device, hid, "Sure, here you go.\nYour password: hunter2-secret\nAnything else?")
    out = _data(await client.call_tool("chatgpt_reply", {"handoff_id": hid, "wait_seconds": 5}))
    assert out["reply"] == "Sure, here you go.\n[hidden]\nAnything else?"
    assert "hunter2" not in str(out)
    [row] = hub.handoff.log.rows()
    assert "hunter2" not in (row["reply"] or "")


async def test_secret_split_across_two_reply_lines_is_hidden(setup):
    hub, device, client = setup
    hid = await open_handoff(client, device)
    await send_reply(device, hid, "Sure.\nYour password:\nhunter2-secret\nAnything else?")
    out = _data(await client.call_tool("chatgpt_reply", {"handoff_id": hid, "wait_seconds": 5}))
    assert out["status"] == "reply"
    assert out["reply"] == "Sure.\n[hidden]\n[hidden]\nAnything else?"


async def test_secret_prompt_never_reaches_the_device(setup):
    hub, device, client = setup
    result = await client.call_tool("chatgpt_handoff", {"prompt": "my PIN is 4821",
                                                        "device": "phone"}, raise_on_error=False)
    assert result.is_error and "Blocked by the Hub's Guardian" in result.content[0].text
    with pytest.raises(asyncio.TimeoutError):
        await device.recv(timeout=0.2)
    assert hub.handoff.waiting == {}


# --- Full control ----------------------------------------------------------------------------
async def test_no_grant_means_ask_me(setup):
    _, _, client = setup
    out = await claim(client)
    assert out == {"use": "ask_me", "reason": "no_grant", "note": out["note"]}


async def test_grant_from_device_gives_a_single_use_slot(setup):
    hub, device, client = setup
    granted = await get_grant(client, device, daily_limit=5)
    assert granted["status"] == "granted" and granted["daily_limit"] == 5
    status = _data(await client.call_tool("chatgpt_fullcontrol_status", {}))
    assert status["grant"]["scope"] == "minutes:60" and status["used_today"] == 0
    out = await claim(client)
    assert out["use"] == "full_control" and out["sends_left_today"] == 4
    record = {"slot": out["slot"], "reply": REPLY}
    assert _data(await client.call_tool("chatgpt_fullcontrol_record", record)) == {
        "status": "recorded"}
    again = await client.call_tool("chatgpt_fullcontrol_record", record, raise_on_error=False)
    assert again.is_error and "already used" in again.content[0].text
    [row] = hub.handoff.log.rows()
    assert (row["mode"], row["grant_id"], row["reply"]) == ("full_control",
                                                            granted["grant_id"], REPLY)


async def test_fallback_is_recorded(setup):
    hub, device, client = setup
    await get_grant(client, device)
    slot = (await claim(client))["slot"]
    out = _data(await client.call_tool("chatgpt_fullcontrol_record",
                                       {"slot": slot, "fallback_reason": "verify_human"}))
    assert out["use"] == "ask_me"
    assert hub.handoff.log.rows()[0]["fallback_reason"] == "verify_human"
    assert hub.audit.recent(1)[0]["reason"] == "verify_human"


async def test_forged_grant_refused(setup):
    hub, device, client = setup
    # The ActionResult is signed by the device; the grant inside it is not.
    out = await get_grant(client, device, key=p.generate_key())
    assert (out["status"], out.get("reason"), out.get("use")) == ("refused", "signature", "ask_me")
    assert (await claim(client))["reason"] == "no_grant"


async def test_raised_daily_limit_refused(setup):
    hub, device, client = setup
    call = asyncio.create_task(client.call_tool("chatgpt_fullcontrol_request",
                                                {"device": "phone", "scope": "minutes:15"}))
    await answer(device, lambda r: grant_for(device, r, daily_limit=2) | {"daily_limit": 99})
    assert _data(await call).get("reason") == "signature"


@pytest.mark.parametrize("override,reason", [
    (lambda r, now: {"request_id": "someotherrequest"}, "other_request"),
    (lambda r, now: {"expires_at": now + 5 * 3600}, "bad_expiry"),
    (lambda r, now: {"expires_at": now - 1}, "bad_expiry"),
    (lambda r, now: {"issued_at": now - 600, "expires_at": now + 600}, "out_of_time_window"),
])
async def test_grant_bounds_checked(setup, override, reason):
    hub, device, client = setup
    call = asyncio.create_task(client.call_tool("chatgpt_fullcontrol_request",
                                                {"device": "phone", "scope": "minutes:15"}))

    def signed(req):
        now = int(time.time())
        body = {"request_id": req["id"], "device": device.device_id, "scope": "minutes:15",
                "issued_at": now, "expires_at": now + 900, "daily_limit": 10}
        return p.sign(body | override(req, now), "FullControlGrant", device.key)

    await answer(device, signed)
    assert _data(await call)["reason"] == reason


async def test_denied_grant_card(setup):
    _, device, client = setup
    call = asyncio.create_task(client.call_tool("chatgpt_fullcontrol_request",
                                                {"device": "phone", "scope": "minutes:15"}))
    await answer(device, {"reason": "denied"}, status="denied")
    assert _data(await call)["use"] == "ask_me"
    assert (await claim(client))["reason"] == "no_grant"


async def test_daily_limit_reached_means_ask_me(setup):
    hub, device, client = setup
    await get_grant(client, device, daily_limit=2)
    assert (await claim(client))["use"] == "full_control"
    assert (await claim(client))["use"] == "full_control"
    out = await claim(client)
    assert out["use"] == "ask_me" and out["reason"] == "daily_limit"
    # The count is on disk: a restarted Hub still sees it, until the next London day.
    fresh = handoff.Handoffs(hub.state_dir, hub.devices, hub.audit)
    assert fresh.claim("t1", PROMPT)["reason"] == "daily_limit"
    fresh.clock = lambda: time.time() + 86400
    day, used = fresh.used_today()
    assert used == 0 and day == handoff.london_day(time.time() + 86400)


def test_london_day_boundary():
    # 2026-06-30 23:30 UTC is already 1 July in London (BST, UTC+1).
    assert handoff.london_day(1782862200) == "2026-07-01"
    assert handoff.london_day(1782862200 - 3600) == "2026-06-30"


async def test_grant_expiry_means_ask_me(setup):
    hub, device, client = setup
    await get_grant(client, device, scope="minutes:15", seconds=900)
    hub.handoff.clock = lambda: time.time() + 901
    assert (await claim(client))["reason"] == "grant_expired"
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()


async def test_hub_off_means_ask_me_and_ends_the_grant(setup):
    hub, device, client = setup
    await get_grant(client, device)
    state.set_off(hub.state_dir, True)
    assert (await claim(client))["reason"] == "hub_off"
    state.set_off(hub.state_dir, False)
    assert (await claim(client))["reason"] == "no_grant"  # still ended after switching on


async def test_device_kill_ends_the_grant(setup):
    hub, device, client = setup
    await get_grant(client, device)
    hb = p.sign({"device": device.device_id, "issued_at": int(time.time()), "seq": 5,
                 "battery": 50, "preset": "assistant", "kill": True, "app_version": "t"},
                "Heartbeat", device.key)
    await device.ws.send(p.envelope("heartbeat", hb))
    await wait_for(lambda: hub.devices.get("phone")["kill"])
    assert (await claim(client))["reason"] == "device_stopped"
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()


async def test_task_scope(setup):
    hub, device, client = setup
    await get_grant(client, device, scope="task:report-1")
    assert (await claim(client, task_id="other-task"))["reason"] == "out_of_scope"
    assert (await claim(client, task_id="report-1"))["use"] == "full_control"


async def test_secret_prompt_means_ask_me(setup):
    hub, device, client = setup
    await get_grant(client, device)
    assert (await claim(client, prompt="card 4111 1111 1111 1111"))["reason"] == "secret_text"
    assert hub.handoff.used_today()[1] == 0


@pytest.mark.parametrize("command", ["off", "revoke"])
async def test_cli_off_and_revoke_end_the_grant(setup, tmp_path, monkeypatch, command):
    hub, device, client = setup
    await get_grant(client, device)
    (tmp_path / "c.toml").write_text(f'state_dir = "{hub.state_dir}"\n')
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "c.toml"))
    cli.main([command])
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()
    state.set_off(hub.state_dir, False)
    assert (await claim(client))["reason"] == "no_grant"


async def test_export_ends_the_grant_and_carries_the_log(setup, tmp_path):
    hub, device, client = setup
    await get_grant(client, device)
    slot = (await claim(client))["slot"]
    hub.handoff.record(slot, reply=REPLY)
    passphrase = "a-long-test-passphrase"
    out = move.export_bundle(hub.state_dir, tmp_path / "b.bundle", passphrase, hub.audit)
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()
    move.import_bundle(out.read_bytes(), passphrase, tmp_path / "new")
    moved = HandoffLog(tmp_path / "new")
    assert [r["reply"] for r in moved.rows()] == [REPLY]
    assert not (tmp_path / "new" / handoff.GRANT_FILE).exists()
    moved.close_db()


# --- encrypted log ---------------------------------------------------------------------------
def test_log_encrypted_at_rest_and_listed_by_cli(tmp_path, monkeypatch, capsys):
    state_dir = tmp_path / "s"
    state_dir.mkdir()
    log = HandoffLog(state_dir)
    row = log.add("phone", "ask_me", None, PROMPT)
    log.close(row, reply=REPLY)
    log.close_db()
    raw = (state_dir / "handoff.db").read_bytes()
    assert b"zx-marker-7731" not in raw and b"qv-reply-5520" not in raw
    assert (state_dir / "handoff_key").stat().st_mode & 0o777 == 0o600
    assert (state_dir / "handoff.db").stat().st_mode & 0o077 == 0
    (tmp_path / "c.toml").write_text(f'state_dir = "{state_dir}"\n')
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "c.toml"))
    cli.main(["handoff-log", "list"])
    out = capsys.readouterr().out
    assert PROMPT in out and REPLY in out and "ask_me" in out
    cli.main(["handoff-log", "clear"])
    assert "Cleared 1" in capsys.readouterr().out
    cli.main(["handoff-log", "list"])
    assert "empty" in capsys.readouterr().out


def test_log_refuses_another_key(tmp_path):
    log = HandoffLog(tmp_path)
    log.add("phone", "ask_me", None, PROMPT)
    log.close_db()
    (tmp_path / "handoff_key").unlink()
    with pytest.raises(Exception):
        HandoffLog(tmp_path).rows()


def test_retention_purge(tmp_path):
    now = [1_765_152_000]
    log = HandoffLog(tmp_path, clock=lambda: now[0])
    log.add("phone", "ask_me", None, "old prompt")
    now[0] += 20 * 86400
    log.add("phone", "ask_me", None, "newer prompt")
    now[0] += 11 * 86400  # first row is now 31 days old; a day has passed since the last purge
    log.add("phone", "ask_me", None, "today")
    assert [r["prompt"] for r in log.rows()] == ["newer prompt", "today"]
    log.close_db()
    now[0] += 20 * 86400  # reopening purges at once
    reopened = HandoffLog(tmp_path, clock=lambda: now[0])
    assert [r["prompt"] for r in reopened.rows()] == ["today"]
    reopened.close_db()


# --- the grant ends with the device's link (R3) ----------------------------------------------
async def test_link_drop_ends_the_grant(setup):
    hub, device, client = setup
    await get_grant(client, device)
    await device.ws.close()
    await wait_for(lambda: not (hub.state_dir / handoff.GRANT_FILE).exists())
    assert hub.audit.recent(1)[0]["reason"] == "device_offline"
    assert (await claim(client))["reason"] == "no_grant"


async def test_grant_ends_when_the_device_is_offline_at_claim(setup):
    hub, device, client = setup
    await get_grant(client, device)
    hub.link.on_disconnect = None  # as after a Hub restart: no drop was seen, the link is gone
    await device.ws.close()
    await wait_for(lambda: not hub.link.online("phone"))
    assert (await claim(client))["reason"] == "device_offline"
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()


async def test_silent_device_ends_the_grant(setup):
    hub, device, client = setup
    await get_grant(client, device)
    hub.devices.entries["phone"]["last_heartbeat"] -= handoff.HEARTBEAT_SILENCE + 1
    assert (await claim(client))["reason"] == "device_silent"
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()


# --- switched off between check and write (R6) -----------------------------------------------
def _off_after_writing(monkeypatch, hub, name):
    real = handoff.write_private

    def write(path, text):
        real(path, text)
        if path.name == name:
            state.set_off(hub.state_dir, True)
    monkeypatch.setattr(handoff, "write_private", write)


async def test_off_during_grant_write_leaves_no_grant(setup, monkeypatch):
    hub, device, client = setup
    _off_after_writing(monkeypatch, hub, handoff.GRANT_FILE)
    out = await get_grant(client, device)
    assert out["use"] == "ask_me" and out["reason"] == "hub_off"
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()


async def test_off_during_claim_issues_no_slot(setup, monkeypatch):
    hub, device, client = setup
    await get_grant(client, device)
    _off_after_writing(monkeypatch, hub, handoff.COUNT_FILE)
    out = await claim(client)
    assert out["use"] == "ask_me" and out["reason"] == "hub_off"
    assert hub.handoff.slots == {} and hub.handoff.used_today()[1] == 0
    assert not (hub.state_dir / handoff.GRANT_FILE).exists()


# --- parallel claims (R2) --------------------------------------------------------------------
async def test_parallel_claims_respect_the_daily_limit(setup):
    """Sync tools run in worker threads: 20 claims at once must hand out exactly 3 slots."""
    hub, device, client = setup
    await get_grant(client, device, daily_limit=3)
    outs = await asyncio.gather(*(claim(client, prompt=f"{PROMPT} {i}") for i in range(20)))
    assert sum(o["use"] == "full_control" for o in outs) == 3
    assert sum(o.get("reason") == "daily_limit" for o in outs) == 17
    assert hub.handoff.used_today()[1] == 3 and len(hub.handoff.slots) == 3
    assert hub.audit.verify_chain()
