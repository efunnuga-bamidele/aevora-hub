"""GET /health on the admin port: what the Aevora Agent's setup checklist reads on the Hub host.
Counts and flags only. Any app on the Hub host can reach this loopback port, so the answer never
carries a device name, a key or a grant detail."""
from starlette.testclient import TestClient

from aevora_hub import state
from aevora_hub.admin import build_admin

from conftest import paired, wait_for

FIELDS = {"version", "uptime_s", "off", "devices_online", "devices_total"}


class Clock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def client(hub, clock=None):
    return TestClient(build_admin(hub, ["testserver"], **({"clock": clock} if clock else {})))


async def test_health_shape_with_no_devices(hub):
    clock = Clock()
    page = client(hub, clock)
    clock.now += 125.9
    response = page.get("/health")
    assert response.status_code == 200
    assert response.headers["cache-control"] == "no-store"
    body = response.json()
    assert set(body) == FIELDS
    assert body["uptime_s"] == 125
    assert body["off"] is False
    assert (body["devices_online"], body["devices_total"]) == (0, 0)
    assert isinstance(body["version"], str) and body["version"]


async def test_health_counts_devices_and_never_names_them(hub):
    phone = await paired(hub, "dele-phone-secretname")
    tablet = await paired(hub, "galaxy-tab-other", kind="tablet")
    await tablet.ws.close()
    await wait_for(lambda: not hub.link.online("galaxy-tab-other"))
    try:
        body_text = client(hub).get("/health").text
        body = client(hub).get("/health").json()
        assert set(body) == FIELDS
        assert (body["devices_online"], body["devices_total"]) == (1, 2)
        for name in ("dele-phone-secretname", "galaxy-tab-other", "phone", "tablet"):
            assert name not in body_text
        assert "pubkey" not in body_text and "grant" not in body_text
    finally:
        await phone.ws.close()


async def test_health_reports_the_off_switch(hub):
    state.set_off(hub.state_dir, True)
    assert client(hub).get("/health").json()["off"] is True
    state.set_off(hub.state_dir, False)
    assert client(hub).get("/health").json()["off"] is False


async def test_health_is_get_only_and_host_checked(hub):
    page = client(hub)
    for method in ("POST", "PUT", "DELETE"):
        assert page.request(method, "/health").status_code == 405
    assert page.get("/health", headers={"Host": "evil.example"}).status_code == 400
