"""Hub configuration from ~/.config/aevora-hub/config.toml (path overridable by AEVORA_HUB_CONFIG).

The repo carries hub/config.example.toml only. The OAuth client id and secret never live in the
config file itself: they come from environment variables or from a 0600 file the config names.
"""
import os
import stat
import tomllib
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import urlsplit

LOOPBACK = "127.0.0.1"  # every listener binds here; Tailscale serve/Funnel publish them
DEFAULT_CONFIG = Path("~/.config/aevora-hub/config.toml")
CLIENT_ID_ENV = "AEVORA_HUB_GITHUB_CLIENT_ID"
CLIENT_SECRET_ENV = "AEVORA_HUB_GITHUB_CLIENT_SECRET"
# Claude's connector callback for claude.ai, Desktop, mobile and Cowork (Anthropic's connector
# authentication docs). Claude Code would need its loopback redirects added by hand.
CLAUDE_CALLBACK = "https://claude.ai/api/mcp/auth_callback"


class ConfigError(ValueError):
    pass


@dataclass
class Config:
    public_base_url: str = ""          # https://aevora-hub.<tailnet>.ts.net (Funnel: /mcp + OAuth)
    device_url: str = ""               # wss://aevora-hub.<tailnet>.ts.net:<port> (tailnet only)
    admin_url: str = ""                # https://aevora-hub.<tailnet>.ts.net:<port> (tailnet only)
    mcp_port: int = 8710
    device_port: int = 8711
    admin_port: int = 8712
    state_dir: Path = Path("~/.local/share/aevora-hub")
    allowed_github_ids: list[int] = field(default_factory=list)      # who may sign in
    allowed_github_logins: list[str] = field(default_factory=list)   # labels for the log only
    allowed_client_redirect_uris: list[str] = field(default_factory=lambda: [CLAUDE_CALLBACK])
    oauth_secret_file: Path | None = None  # TOML with client_id / client_secret, mode 0600

    @property
    def public_host(self):
        return urlsplit(self.public_base_url).hostname or ""

    @property
    def admin_host(self):
        return urlsplit(self.admin_url).hostname or ""

    def oauth_client(self):
        """(client_id, client_secret) from env vars, else from the 0600 secret file."""
        cid, secret = os.environ.get(CLIENT_ID_ENV), os.environ.get(CLIENT_SECRET_ENV)
        if cid and secret:
            return cid, secret
        if self.oauth_secret_file is None:
            raise ConfigError(f"set {CLIENT_ID_ENV} and {CLIENT_SECRET_ENV}, or oauth_secret_file")
        path = self.oauth_secret_file
        if stat.S_IMODE(path.stat().st_mode) & 0o077:
            raise ConfigError(f"{path} must be readable by its owner only (chmod 600)")
        data = tomllib.loads(path.read_text(encoding="utf-8"))
        try:
            return data["client_id"], data["client_secret"]
        except KeyError as exc:
            raise ConfigError(f"{path} lacks {exc.args[0]}") from None


def config_path():
    return Path(os.environ.get("AEVORA_HUB_CONFIG") or DEFAULT_CONFIG).expanduser()


def load(path=None):
    path = Path(path) if path else config_path()
    data = tomllib.loads(path.read_text(encoding="utf-8")) if path.exists() else {}
    known = set(Config.__dataclass_fields__)
    unknown = set(data) - known
    if unknown:
        raise ConfigError(f"unknown config keys: {', '.join(sorted(unknown))}")
    cfg = Config(**data)
    cfg.state_dir = Path(cfg.state_dir).expanduser()
    if cfg.oauth_secret_file is not None:
        cfg.oauth_secret_file = Path(cfg.oauth_secret_file).expanduser()
    cfg.allowed_github_logins = [str(x) for x in cfg.allowed_github_logins]
    try:
        cfg.allowed_github_ids = [int(x) for x in cfg.allowed_github_ids]
    except (TypeError, ValueError):
        raise ConfigError("allowed_github_ids must be numbers (your GitHub user id)") from None
    cfg.allowed_client_redirect_uris = [str(x) for x in cfg.allowed_client_redirect_uris]
    return cfg
