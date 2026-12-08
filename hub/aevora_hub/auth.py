"""Connector sign-in: GitHub OAuth through FastMCP's GitHubProvider (an OAuthProxy), narrowed to
the numeric GitHub user id(s) in config, with `aevora-hub revoke` voiding every token issued, and
every sign-in begun, before it.

FastMCP issues its own JWTs to Claude and keeps the GitHub token behind them. The check is the
numeric id (the `sub` claim GitHubTokenVerifier takes from api.github.com/user), never the login:
a login can be renamed and then registered by someone else. allowed_github_logins is only a label
for the log. An id not in the allowlist is refused at the token step (exchange_authorization_code,
before FastMCP stores the GitHub token or issues a JWT), and again on every request:
load_access_token re-checks the GitHub token, as does the revocation check. Claude's connector
callback is the only redirect URI accepted by default (allowed_client_redirect_uris in config).

FastMCP's OAuth state (client registrations, codes, encrypted GitHub tokens) lives in
<state_dir>/oauth/, Fernet-encrypted with a key derived from the GitHub client secret, so the
state dir holds everything the Hub keeps.
"""
import logging
from pathlib import Path

from cryptography.fernet import Fernet
from fastmcp.server.auth.jwt_issuer import derive_jwt_key
from fastmcp.server.auth.providers.github import GitHubProvider
from key_value.aio.stores.filetree import (
    FileTreeStore,
    FileTreeV1CollectionSanitizationStrategy,
    FileTreeV1KeySanitizationStrategy,
)
from key_value.aio.wrappers.encryption import FernetEncryptionWrapper
from fastmcp.server.auth.oauth_proxy.ui import create_error_html
from mcp.server.auth.provider import TokenError
from starlette.responses import HTMLResponse

from . import state

log = logging.getLogger(__name__)
ACCESS_TOKEN_SECONDS = 3600  # short-lived connector tokens (design 4.2); refresh renews them
OAUTH_DIR = "oauth"
NOT_ALLOWED = "This GitHub account is not allowed to use this Hub"
REVOKED = "This sign-in began before `aevora-hub revoke`; sign in again"


def id_allowed(claims, allowed_ids):
    """True only if the GitHub user id (`sub`, a decimal string) is in allowed_ids; an empty
    allowlist allows nobody. The login is not looked at."""
    sub = (claims or {}).get("sub")
    if not isinstance(sub, str) or not sub.isdecimal():
        return False
    return int(sub) in {int(i) for i in allowed_ids}


class HubGitHubProvider(GitHubProvider):
    def __init__(self, *, allowed_ids, state_dir, allowed_logins=(), **kwargs):
        if not [i for i in allowed_ids if int(i) > 0]:  # GitHub ids start at 1; 0 is the example
            raise ValueError("allowed_github_ids holds no GitHub user id: nobody could sign in")
        super().__init__(**kwargs)
        self.allowed_ids = [int(i) for i in allowed_ids]
        self.allowed_logins = list(allowed_logins)  # labels for the log only
        self.state_dir = state_dir

    def _refuse_log(self, claims):
        log.warning("refused sign-in by GitHub user id %s (login %s): not in allowed_github_ids "
                    "(allowed: %s)", (claims or {}).get("sub"), (claims or {}).get("login"),
                    ", ".join(self.allowed_logins) or "-")

    def _issued_after_revocation(self, token, use):
        try:
            payload = self.jwt_issuer.verify_token(token, expected_token_use=use)
        except Exception:  # invalid tokens are refused by the base class as well
            return False
        return int(payload.get("iat", 0)) >= state.revoked_before(self.state_dir)

    async def load_access_token(self, token):
        if not self._issued_after_revocation(token, "access"):
            return None
        access = await super().load_access_token(token)
        if access is None:
            return None
        if not id_allowed(access.claims, self.allowed_ids):
            self._refuse_log(access.claims)
            return None
        return access

    async def _handle_idp_callback(self, request):
        """GitHub's redirect back: a sign-in whose authorization began before `revoke` gets no
        code for Claude."""
        txn_id = request.query_params.get("state")
        txn = await self._transaction_store.get(key=txn_id) if txn_id else None
        if txn is not None and txn.created_at < state.revoked_before(self.state_dir):
            await self._transaction_store.delete(key=txn_id)
            log.warning("refused a sign-in that began before aevora-hub revoke")
            return HTMLResponse(create_error_html(error_title="Sign-in refused",
                                                  error_message=REVOKED), status_code=400)
        return await super()._handle_idp_callback(request)

    async def exchange_authorization_code(self, client, authorization_code):
        """Refuse a code made before `revoke`, or a GitHub user id outside the allowlist,
        before any token is stored or issued. Either way the code is spent."""
        code = await self._code_store.get(key=authorization_code.code)
        if code is not None:  # an unknown code: the base class refuses it
            if code.created_at < state.revoked_before(self.state_dir):
                await self._code_store.delete(key=authorization_code.code)
                log.warning("refused a sign-in code made before aevora-hub revoke")
                raise TokenError("invalid_grant", REVOKED)
            upstream = (code.idp_tokens or {}).get("access_token")
            access = await self._token_validator.verify_token(upstream) if upstream else None
            if access is None or not id_allowed(access.claims, self.allowed_ids):
                await self._code_store.delete(key=authorization_code.code)
                self._refuse_log(access.claims if access else None)
                raise TokenError("invalid_grant", NOT_ALLOWED)
        return await super().exchange_authorization_code(client, authorization_code)

    async def load_refresh_token(self, client, refresh_token):
        if not self._issued_after_revocation(refresh_token, "refresh"):
            return None
        return await super().load_refresh_token(client, refresh_token)


def oauth_storage(state_dir, client_secret):
    """FastMCP's own default store (encrypted FileTreeStore), placed in <state_dir>/oauth/."""
    path = Path(state_dir) / OAUTH_DIR
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    store = FileTreeStore(data_directory=path,
                          key_sanitization_strategy=FileTreeV1KeySanitizationStrategy(path),
                          collection_sanitization_strategy=FileTreeV1CollectionSanitizationStrategy(path))
    key = derive_jwt_key(high_entropy_material=client_secret, salt="aevora-hub-oauth-storage")
    return FernetEncryptionWrapper(key_value=store, fernet=Fernet(key=key),
                                   raise_on_decryption_error=False)


def build_auth(cfg):
    client_id, client_secret = cfg.oauth_client()
    return HubGitHubProvider(
        allowed_ids=cfg.allowed_github_ids, allowed_logins=cfg.allowed_github_logins,
        state_dir=cfg.state_dir, allowed_client_redirect_uris=cfg.allowed_client_redirect_uris,
        client_id=client_id, client_secret=client_secret, base_url=cfg.public_base_url,
        fastmcp_access_token_expiry_seconds=ACCESS_TOKEN_SECONDS,
        client_storage=oauth_storage(cfg.state_dir, client_secret))
