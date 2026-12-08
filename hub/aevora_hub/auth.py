"""Connector sign-in: GitHub OAuth through FastMCP's GitHubProvider (an OAuthProxy), narrowed to
the GitHub login(s) in config, with `aevora-hub revoke` voiding every token issued before it.

FastMCP issues its own JWTs to Claude and keeps the GitHub token behind them. load_access_token
re-checks the GitHub token on every request (GitHubTokenVerifier calls api.github.com/user), so
the login check below runs per request, and so does the revocation check.
"""
import logging

from fastmcp.server.auth.providers.github import GitHubProvider

from . import state

log = logging.getLogger(__name__)
ACCESS_TOKEN_SECONDS = 3600  # short-lived connector tokens (design 4.2); refresh renews them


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

    async def load_refresh_token(self, client, refresh_token):
        if not self._issued_after_revocation(refresh_token, "refresh"):
            return None
        return await super().load_refresh_token(client, refresh_token)


def build_auth(cfg):
    client_id, client_secret = cfg.oauth_client()
    return HubGitHubProvider(
        allowed_logins=cfg.allowed_github_logins, state_dir=cfg.state_dir,
        client_id=client_id, client_secret=client_secret, base_url=cfg.public_base_url,
        fastmcp_access_token_expiry_seconds=ACCESS_TOKEN_SECONDS)
