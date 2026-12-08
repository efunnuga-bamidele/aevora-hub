"""Connector sign-in: GitHub OAuth through FastMCP's GitHubProvider (an OAuthProxy), narrowed to
the GitHub login(s) in config, with `aevora-hub revoke` voiding every token issued before it.

FastMCP issues its own JWTs to Claude and keeps the GitHub token behind them. A login not in
the allowlist is refused at the token step (exchange_authorization_code, before FastMCP stores
the GitHub token or issues a JWT), and again on every request: load_access_token re-checks the
GitHub token (GitHubTokenVerifier calls api.github.com/user), as does the revocation check.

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
from mcp.server.auth.provider import TokenError

from . import state

log = logging.getLogger(__name__)
ACCESS_TOKEN_SECONDS = 3600  # short-lived connector tokens (design 4.2); refresh renews them
OAUTH_DIR = "oauth"
NOT_ALLOWED = "This GitHub account is not allowed to use this Hub"


def login_allowed(login, allowed):
    """GitHub logins are case-insensitive; an empty allowlist allows nobody."""
    if not isinstance(login, str) or not login:
        return False
    return login.casefold() in {a.casefold() for a in allowed if a}


class HubGitHubProvider(GitHubProvider):
    def __init__(self, *, allowed_logins, state_dir, **kwargs):
        if not [a for a in allowed_logins if a]:
            raise ValueError("allowed_github_logins is empty: nobody could sign in")
        super().__init__(**kwargs)
        self.allowed_logins = list(allowed_logins)
        self.state_dir = state_dir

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
        login = (access.claims or {}).get("login")
        if not login_allowed(login, self.allowed_logins):
            log.warning("refused sign-in by a GitHub login not in allowed_github_logins")
            return None
        return access

    async def exchange_authorization_code(self, client, authorization_code):
        """Refuse a login outside the allowlist before any token is stored or issued."""
        code = await self._code_store.get(key=authorization_code.code)
        if code is not None:  # an unknown code: the base class refuses it
            upstream = (code.idp_tokens or {}).get("access_token")
            access = await self._token_validator.verify_token(upstream) if upstream else None
            if access is None or not login_allowed((access.claims or {}).get("login"),
                                                   self.allowed_logins):
                await self._code_store.delete(key=authorization_code.code)
                log.warning("refused sign-in by a GitHub login not in allowed_github_logins")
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
        allowed_logins=cfg.allowed_github_logins, state_dir=cfg.state_dir,
        client_id=client_id, client_secret=client_secret, base_url=cfg.public_base_url,
        fastmcp_access_token_expiry_seconds=ACCESS_TOKEN_SECONDS,
        client_storage=oauth_storage(cfg.state_dir, client_secret))
