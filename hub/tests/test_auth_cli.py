import pytest
from fastmcp.server.auth.auth import AccessToken
from fastmcp.server.auth.providers.github import GitHubProvider
from key_value.aio.stores.memory import MemoryStore

from aevora_hub import cli, state
from aevora_hub.auth import HubGitHubProvider, login_allowed


def test_login_allowlist():
    assert login_allowed("Dele-Example", ["dele-example"])
    assert not login_allowed("someone-else", ["dele-example"])
    assert not login_allowed(None, ["dele-example"])
    assert not login_allowed("dele-example", [])


@pytest.fixture
def provider(tmp_path):
    provider = HubGitHubProvider(allowed_logins=["dele-example"], state_dir=tmp_path,
                                 client_id="test-client", client_secret="test-secret-not-real",
                                 base_url="https://hub.invalid", client_storage=MemoryStore())
    provider.set_mcp_path("/mcp")  # as http_app does; makes the JWT issuer
    return provider


def _patch_upstream(monkeypatch, login):
    async def fake(self, token):  # stands in for the GitHub API check (no network in tests)
        return AccessToken(token=token, client_id="1", scopes=["user"], claims={"login": login})
    monkeypatch.setattr(GitHubProvider, "load_access_token", fake)


def _token(provider):
    return provider.jwt_issuer.issue_access_token(client_id="c", scopes=["user"], jti="j1")


async def test_provider_refuses_other_login(provider, monkeypatch):
    _patch_upstream(monkeypatch, "someone-else")
    assert await provider.load_access_token(_token(provider)) is None


async def test_provider_accepts_allowed_login(provider, monkeypatch):
    _patch_upstream(monkeypatch, "Dele-Example")
    assert (await provider.load_access_token(_token(provider))).claims["login"] == "Dele-Example"


async def test_revoke_voids_earlier_tokens(provider, monkeypatch, tmp_path):
    _patch_upstream(monkeypatch, "dele-example")
    token = _token(provider)
    state.revoke_all(tmp_path)
    assert await provider.load_access_token(token) is None


def test_empty_allowlist_refused(tmp_path):
    with pytest.raises(ValueError):
        HubGitHubProvider(allowed_logins=[], state_dir=tmp_path, client_id="x",
                          client_secret="test-secret-not-real", base_url="https://hub.invalid",
                          client_storage=MemoryStore())


def test_no_auth_needs_loopback_and_dev_env():
    with pytest.raises(SystemExit, match="not a loopback"):
        cli.check_no_auth("100.64.0.1", {"AEVORA_HUB_DEV": "1"})
    with pytest.raises(SystemExit, match="AEVORA_HUB_DEV=1"):
        cli.check_no_auth("127.0.0.1", {})
    cli.check_no_auth("127.0.0.1", {"AEVORA_HUB_DEV": "1"})


def test_no_auth_serve_refused_without_env(tmp_path, monkeypatch):
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "none.toml"))
    monkeypatch.delenv("AEVORA_HUB_DEV", raising=False)
    monkeypatch.setenv("HOME", str(tmp_path))
    with pytest.raises(SystemExit, match="AEVORA_HUB_DEV"):
        cli.main(["serve", "--no-auth"])


def test_off_on_status_cli(tmp_path, monkeypatch, capsys):
    cfg = tmp_path / "config.toml"
    cfg.write_text(f'state_dir = "{tmp_path / "state"}"\n')
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(cfg))
    cli.main(["off"])
    assert state.is_off(tmp_path / "state")
    cli.main(["status"])
    cli.main(["on"])
    assert not state.is_off(tmp_path / "state")
    cli.main(["revoke"])
    assert state.revoked_before(tmp_path / "state") > 0
    out = capsys.readouterr().out
    assert "switched off" in out and "switched on" in out
