import time

import pytest
from fastmcp.server.auth.auth import AccessToken
from fastmcp.server.auth.providers.github import GitHubProvider
from key_value.aio.stores.memory import MemoryStore

from aevora_hub import cli, state
from aevora_hub.auth import HubGitHubProvider, id_allowed

OWNER_ID = 4242  # a made-up GitHub user id for the tests


def test_id_allowlist():
    assert id_allowed({"sub": "4242", "login": "anything"}, [4242])
    assert not id_allowed({"sub": "4243", "login": "dele-example"}, [4242])
    assert not id_allowed({"login": "dele-example"}, [4242])
    assert not id_allowed({"sub": "4242x"}, [4242])
    assert not id_allowed({"sub": "4242"}, [])


@pytest.fixture
def provider(tmp_path):
    provider = HubGitHubProvider(allowed_ids=[OWNER_ID], allowed_logins=["dele-example"],
                                 state_dir=tmp_path,
                                 client_id="test-client", client_secret="test-secret-not-real",
                                 base_url="https://hub.invalid", client_storage=MemoryStore())
    provider.set_mcp_path("/mcp")  # as http_app does; makes the JWT issuer
    return provider


def _claims(login, user_id):
    return {"sub": str(user_id), "login": login}  # what GitHubTokenVerifier puts in claims


def _patch_upstream(monkeypatch, login, user_id=OWNER_ID):
    async def fake(self, token):  # stands in for the GitHub API check (no network in tests)
        return AccessToken(token=token, client_id="1", scopes=["user"],
                           claims=_claims(login, user_id))
    monkeypatch.setattr(GitHubProvider, "load_access_token", fake)


def _token(provider):
    return provider.jwt_issuer.issue_access_token(client_id="c", scopes=["user"], jti="j1")


async def test_provider_refuses_other_id(provider, monkeypatch):
    _patch_upstream(monkeypatch, "someone-else", 777)
    assert await provider.load_access_token(_token(provider)) is None


async def test_provider_refuses_matching_login_with_other_id(provider, monkeypatch):
    """A login renamed and re-registered by someone else: same login, different id."""
    _patch_upstream(monkeypatch, "dele-example", 777)
    assert await provider.load_access_token(_token(provider)) is None


async def test_provider_accepts_allowed_id_under_any_login(provider, monkeypatch):
    _patch_upstream(monkeypatch, "dele-renamed")
    assert (await provider.load_access_token(_token(provider))).claims["login"] == "dele-renamed"


async def test_revoke_voids_earlier_tokens(provider, monkeypatch, tmp_path):
    _patch_upstream(monkeypatch, "dele-example")
    token = _token(provider)
    state.revoke_all(tmp_path)
    assert await provider.load_access_token(token) is None


@pytest.mark.parametrize("ids", [[], [0]])
def test_empty_allowlist_refused(tmp_path, ids):
    with pytest.raises(ValueError):
        HubGitHubProvider(allowed_ids=ids, allowed_logins=["dele-example"], state_dir=tmp_path,
                          client_id="x",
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


def _patch_verifier(provider, login, user_id=OWNER_ID):
    async def verify(token):  # stands in for api.github.com/user (no network in tests)
        return AccessToken(token=token, client_id="1", scopes=["user"],
                           claims=_claims(login, user_id))
    provider._token_validator.verify_token = verify


async def _code(provider, created_at=None):
    await provider._code_store.put(key="code-1", value=ClientCode(
        code="code-1", client_id="c", redirect_uri="http://127.0.0.1/cb", code_challenge="x",
        code_challenge_method="S256", scopes=["user"], expires_at=time.time() + 300,
        created_at=created_at or time.time(), idp_tokens={"access_token": "gho_test", "token_type": "bearer",
                                            "scope": "user"}))
    client = OAuthClientInformationFull(client_id="c", redirect_uris=["http://127.0.0.1/cb"])
    code = AuthorizationCode(code="code-1", scopes=["user"], expires_at=time.time() + 300,
                             client_id="c", code_challenge="x",
                             redirect_uri="http://127.0.0.1/cb",
                             redirect_uri_provided_explicitly=True)
    return client, code


@pytest.mark.parametrize("login", ["someone-else", "dele-example"])
async def test_token_step_refuses_other_id(provider, login):
    _patch_verifier(provider, login, 777)
    client, code = await _code(provider)
    with pytest.raises(TokenError) as err:
        await provider.exchange_authorization_code(client, code)
    assert err.value.error_description == authmod.NOT_ALLOWED
    assert await provider._code_store.get(key="code-1") is None  # the code is spent
    with pytest.raises(TokenError):  # and cannot be retried
        await provider.exchange_authorization_code(client, code)


async def test_token_step_issues_for_allowed_id(provider):
    _patch_verifier(provider, "Dele-Example")
    client, code = await _code(provider)
    token = await provider.exchange_authorization_code(client, code)
    assert token.access_token


async def test_code_made_before_revoke_gives_no_token(provider, tmp_path):
    _patch_verifier(provider, "dele-example")
    client, code = await _code(provider, created_at=time.time() - 5)
    state.revoke_all(tmp_path)
    with pytest.raises(TokenError) as err:
        await provider.exchange_authorization_code(client, code)
    assert err.value.error_description == authmod.REVOKED
    assert await provider._code_store.get(key="code-1") is None


async def test_sign_in_begun_before_revoke_gets_no_code(provider, tmp_path):
    from fastmcp.server.auth.oauth_proxy.models import OAuthTransaction
    from starlette.requests import Request
    await provider._transaction_store.put(key="txn-1", value=OAuthTransaction(
        txn_id="txn-1", client_id="c", client_redirect_uri="http://127.0.0.1/cb",
        client_state="s", code_challenge="x", code_challenge_method="S256", scopes=["user"],
        created_at=time.time() - 5))
    state.revoke_all(tmp_path)
    request = Request({"type": "http", "method": "GET", "path": "/auth/callback", "headers": [],
                       "query_string": b"code=gh-code&state=txn-1"})
    response = await provider._handle_idp_callback(request)
    assert response.status_code == 400 and b"revoke" in response.body
    assert await provider._transaction_store.get(key="txn-1") is None


def test_redirect_uris_default_to_claude_callback(tmp_path, monkeypatch):
    from aevora_hub.config import CLAUDE_CALLBACK, load
    (tmp_path / "c.toml").write_text('allowed_github_ids = [4242]\n')
    cfg = load(tmp_path / "c.toml")
    assert cfg.allowed_client_redirect_uris == [CLAUDE_CALLBACK] == [
        "https://claude.ai/api/mcp/auth_callback"]
    assert cfg.allowed_github_ids == [4242]
    monkeypatch.setenv("AEVORA_HUB_GITHUB_CLIENT_ID", "test-client")
    monkeypatch.setenv("AEVORA_HUB_GITHUB_CLIENT_SECRET", "test-secret-not-real")
    cfg.public_base_url, cfg.state_dir = "https://hub.invalid", tmp_path / "state"
    provider = authmod.build_auth(cfg)
    assert provider._validate_client_redirect_uri(CLAUDE_CALLBACK)
    assert not provider._validate_client_redirect_uri("https://evil.example/api/mcp/auth_callback")
    assert not provider._validate_client_redirect_uri("http://127.0.0.1:3118/callback")


def test_github_ids_must_be_numbers(tmp_path):
    from aevora_hub.config import ConfigError, load
    (tmp_path / "c.toml").write_text('allowed_github_ids = ["dele-example"]\n')
    with pytest.raises(ConfigError, match="numbers"):
        load(tmp_path / "c.toml")


async def test_oauth_state_lives_under_state_dir(tmp_path, monkeypatch):
    import fastmcp
    monkeypatch.setattr(fastmcp.settings, "home", tmp_path / "fastmcp-home")
    monkeypatch.setenv("AEVORA_HUB_GITHUB_CLIENT_ID", "test-client")
    monkeypatch.setenv("AEVORA_HUB_GITHUB_CLIENT_SECRET", "test-secret-not-real")
    cfg = Config(public_base_url="https://hub.invalid", state_dir=tmp_path / "state",
                 allowed_github_ids=[OWNER_ID], allowed_github_logins=["dele-example"])
    provider = authmod.build_auth(cfg)
    provider.set_mcp_path("/mcp")
    from mcp.server.auth.provider import RegistrationError
    with pytest.raises(RegistrationError):  # only Claude's callback may register
        await provider.register_client(OAuthClientInformationFull(
            client_id="other-client", redirect_uris=["http://127.0.0.1/cb"]))
    await provider.register_client(OAuthClientInformationFull(
        client_id="claude-client-1", redirect_uris=["https://claude.ai/api/mcp/auth_callback"]))
    files = [f for f in (tmp_path / "state" / authmod.OAUTH_DIR).rglob("*") if f.is_file()]
    assert files, "nothing written under <state_dir>/oauth"
    assert not any(b"redirect_uris" in f.read_bytes() for f in files)  # stored encrypted
    assert not (tmp_path / "fastmcp-home" / "oauth-proxy").exists()
    assert (await provider.get_client("claude-client-1")).client_id == "claude-client-1"


async def test_callback_query_never_reaches_the_log(capfd):
    """The Hub's uvicorn settings: an OAuth callback's ?code= is in no log record or output."""
    import asyncio
    import logging

    import uvicorn
    from starlette.applications import Starlette
    from starlette.responses import PlainTextResponse
    from starlette.routing import Route

    secret = "gh-code-zq81-not-real"
    app = Starlette(routes=[Route("/auth/callback", lambda r: PlainTextResponse("ok"))])
    config = cli.uvicorn_config(app, 0)
    config.load()  # sets up uvicorn's logging as `serve` does

    class Capture(logging.Handler):
        def __init__(self):
            super().__init__(logging.DEBUG)
            self.lines = []

        def emit(self, record):
            self.lines.append(record.getMessage() + " " + repr(record.args))

    capture = Capture()
    loggers = [logging.getLogger(n) for n in ("", "uvicorn", "uvicorn.access", "uvicorn.error")]
    for lg in loggers:
        lg.addHandler(capture)
    server = uvicorn.Server(config)
    running = asyncio.create_task(server.serve())
    try:
        while not server.started:
            await asyncio.sleep(0.01)
        port = server.servers[0].sockets[0].getsockname()[1]
        reader, writer = await asyncio.open_connection("127.0.0.1", port)
        writer.write(f"GET /auth/callback?code={secret}&state=t HTTP/1.1\r\nHost: x\r\n"
                     "Connection: close\r\n\r\n".encode())
        assert b"200 OK" in await reader.read()
        writer.close()
    finally:
        server.should_exit = True
        await running
        for lg in loggers:
            lg.removeHandler(capture)
    out = capfd.readouterr()
    assert secret not in " ".join(capture.lines) + out.out + out.err
