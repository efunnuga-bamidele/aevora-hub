import time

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


# --- refusal at the token step, and OAuth state under <state_dir>/oauth --------------------

from mcp.server.auth.provider import AuthorizationCode, TokenError  # noqa: E402
from mcp.shared.auth import OAuthClientInformationFull  # noqa: E402

from aevora_hub import auth as authmod  # noqa: E402
from aevora_hub.config import Config  # noqa: E402
from fastmcp.server.auth.oauth_proxy.models import ClientCode  # noqa: E402


def _patch_verifier(provider, login):
    async def verify(token):  # stands in for api.github.com/user (no network in tests)
        return AccessToken(token=token, client_id="1", scopes=["user"], claims={"login": login})
    provider._token_validator.verify_token = verify


async def _code(provider):
    await provider._code_store.put(key="code-1", value=ClientCode(
        code="code-1", client_id="c", redirect_uri="http://127.0.0.1/cb", code_challenge="x",
        code_challenge_method="S256", scopes=["user"], expires_at=time.time() + 300,
        created_at=time.time(), idp_tokens={"access_token": "gho_test", "token_type": "bearer",
                                            "scope": "user"}))
    client = OAuthClientInformationFull(client_id="c", redirect_uris=["http://127.0.0.1/cb"])
    code = AuthorizationCode(code="code-1", scopes=["user"], expires_at=time.time() + 300,
                             client_id="c", code_challenge="x",
                             redirect_uri="http://127.0.0.1/cb",
                             redirect_uri_provided_explicitly=True)
    return client, code


async def test_token_step_refuses_other_login(provider):
    _patch_verifier(provider, "someone-else")
    client, code = await _code(provider)
    with pytest.raises(TokenError) as err:
        await provider.exchange_authorization_code(client, code)
    assert err.value.error_description == authmod.NOT_ALLOWED
    assert await provider._code_store.get(key="code-1") is None  # the code is spent
    with pytest.raises(TokenError):  # and cannot be retried
        await provider.exchange_authorization_code(client, code)


async def test_token_step_issues_for_allowed_login(provider):
    _patch_verifier(provider, "Dele-Example")
    client, code = await _code(provider)
    token = await provider.exchange_authorization_code(client, code)
    assert token.access_token


async def test_oauth_state_lives_under_state_dir(tmp_path, monkeypatch):
    import fastmcp
    monkeypatch.setattr(fastmcp.settings, "home", tmp_path / "fastmcp-home")
    monkeypatch.setenv("AEVORA_HUB_GITHUB_CLIENT_ID", "test-client")
    monkeypatch.setenv("AEVORA_HUB_GITHUB_CLIENT_SECRET", "test-secret-not-real")
    cfg = Config(public_base_url="https://hub.invalid", state_dir=tmp_path / "state",
                 allowed_github_logins=["dele-example"])
    provider = authmod.build_auth(cfg)
    provider.set_mcp_path("/mcp")
    await provider.register_client(OAuthClientInformationFull(
        client_id="claude-client-1", redirect_uris=["http://127.0.0.1/cb"]))
    files = [f for f in (tmp_path / "state" / authmod.OAUTH_DIR).rglob("*") if f.is_file()]
    assert files, "nothing written under <state_dir>/oauth"
    assert not any(b"redirect_uris" in f.read_bytes() for f in files)  # stored encrypted
    assert not (tmp_path / "fastmcp-home" / "oauth-proxy").exists()
    assert (await provider.get_client("claude-client-1")).client_id == "claude-client-1"
