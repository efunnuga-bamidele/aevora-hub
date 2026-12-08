"""Pairing codes come only from `aevora-hub pair` in the Hub's shell: no HTTP route issues one,
an existing name needs --replace, and the old key goes only when the new pairing completes."""
import json
import stat

import pytest
from fastmcp import Client
from starlette.testclient import TestClient

from aevora_shared import protocol as p
from aevora_hub import cli, pairing
from aevora_hub.admin import build_admin
from aevora_hub.server import build_server

from conftest import FakeDevice, make_hub, pair_payload, paired, wait_for


@pytest.fixture
def cli_config(tmp_path, monkeypatch):
    state_dir = tmp_path / "state"
    (tmp_path / "c.toml").write_text(
        f'state_dir = "{state_dir}"\n'
        'device_url = "wss://aevora-hub.example-tailnet.ts.net:8711"\n')
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "c.toml"))
    return state_dir


def _payload(out):
    return json.loads(out.strip().splitlines()[-1])


def test_cli_prints_a_payload_and_a_terminal_qr(cli_config, capsys):
    cli.main(["pair", "phone"])
    out = capsys.readouterr().out
    payload = _payload(out)
    p.validate(payload, "PairingPayload")
    assert payload["hub_url"] == "wss://aevora-hub.example-tailnet.ts.net:8711"
    assert "█" in out or "▀" in out or "▄" in out  # qrcode's ASCII blocks
    cli.main(["pair", "tablet", "--local"])
    assert _payload(capsys.readouterr().out)["hub_url"] == "ws://127.0.0.1:8711"


def test_cli_refuses_an_existing_name_without_replace(cli_config, capsys):
    cli_config.mkdir(parents=True)
    (cli_config / "devices.json").write_text(json.dumps({"phone": {
        "device_id": "dev-1", "kind": "phone", "label": "old", "pubkey": "x", "paired_at": 1,
        "last_seq": -1, "last_heartbeat": None, "battery": None, "preset": None, "kill": None,
        "app_version": None}}))
    with pytest.raises(SystemExit, match="already paired as 'phone'.*--replace"):
        cli.main(["pair", "phone"])
    assert not (cli_config / pairing.PAIRING_FILE).exists()
    cli.main(["pair", "phone", "--replace"])
    assert "replaces the device" in capsys.readouterr().out


def test_codes_are_stored_hashed_and_private(tmp_path):
    payload = pairing.issue(tmp_path, p.generate_key(), "phone", port=8711)
    path = tmp_path / pairing.PAIRING_FILE
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert payload["pairing_code"] not in path.read_text()


def test_codes_work_once_and_expire(tmp_path):
    now = [1_765_152_000]
    clock = lambda: now[0]  # noqa: E731
    key = p.generate_key()
    first = pairing.issue(tmp_path, key, "phone", port=1, clock=clock)["pairing_code"]
    second = pairing.issue(tmp_path, key, "tablet", port=1, clock=clock)["pairing_code"]
    assert pairing.take(tmp_path, first, clock)["name"] == "phone"
    assert pairing.take(tmp_path, first, clock) is None  # single use
    now[0] += pairing.PAIRING_SECONDS
    assert pairing.take(tmp_path, second, clock) is None  # 10 minutes


async def test_local_payload_pairs_over_loopback(tmp_path):
    hub = make_hub(tmp_path / "s")
    hub.link.device_url = "wss://aevora-hub.example-tailnet.ts.net:8711"
    await hub.link.start()
    try:
        assert pair_payload(hub, "phone")["hub_url"].startswith("wss://")
        payload = pair_payload(hub, "tablet", local=True)
        assert payload["hub_url"] == f"ws://127.0.0.1:{hub.link.port}"
        device = await FakeDevice(payload, kind="tablet").connect()
        assert (await device.pair())[0] == "pair_accept"
        await device.ws.close()
    finally:
        await hub.link.stop()
        hub.audit.close()


async def test_socket_refuses_a_code_for_a_name_paired_meanwhile(hub):
    """Two codes for an unpaired name: the second cannot re-pair over the first device."""
    first, second = pair_payload(hub, "phone"), pair_payload(hub, "phone")
    async with FakeDevice(first) as device:
        assert (await device.pair())[0] == "pair_accept"
    key = hub.devices.get("phone")["pubkey"]
    async with FakeDevice(second) as intruder:
        assert await intruder.pair() == ("error", {"reason": "pairing refused"})
    assert hub.devices.get("phone")["pubkey"] == key
    assert hub.audit.recent(1)[0]["reason"] == "name_taken"


async def test_replace_drops_the_old_key_only_when_the_new_pairing_completes(hub):
    old = await paired(hub)
    old_key = hub.devices.get("phone")["pubkey"]
    payload = pair_payload(hub, "phone", replace=True)
    await old.heartbeat()  # the old device still works while the code waits
    await wait_for(lambda: hub.devices.get("phone")["last_seq"] == 1)
    assert hub.devices.get("phone")["pubkey"] == old_key
    async with FakeDevice(payload) as new:
        assert (await new.pair())[0] == "pair_accept"
        assert hub.devices.get("phone")["pubkey"] == p.public_b64(new.key)
    await old.heartbeat()
    assert (await old.recv())[0] == "error"  # the old key is gone
    await old.ws.close()


async def test_code_bound_to_a_kind(hub):
    payload = pair_payload(hub, "tablet", kind="tablet")
    async with FakeDevice(payload, kind="phone") as device:
        assert await device.pair() == ("error", {"reason": "pairing refused"})
    assert hub.devices.get("tablet") is None


async def test_no_admin_route_issues_a_pairing_code(hub):
    """Every route and method of the admin app: none mints a code or changes anything."""
    app = build_admin(hub, ["testserver"])
    page = TestClient(app)
    for route in app.routes:
        assert route.methods <= {"GET", "HEAD"}, route.path
        for method in ("GET", "POST", "PUT", "DELETE"):
            response = page.request(method, route.path, data={"name": "phone", "loopback": "1"})
            assert "pairing_code" not in response.text
    for path in ("/pair", "/pairing"):
        assert page.post(path, data={"name": "phone"}).status_code == 404
    assert not (hub.state_dir / pairing.PAIRING_FILE).exists()
    assert "aevora-hub pair" in page.get("/").text


async def test_no_mcp_tool_issues_a_pairing_code(hub):
    async with Client(build_server(hub)) as client:
        names = [t.name for t in await client.list_tools()]
    assert not [n for n in names if "pair" in n]
