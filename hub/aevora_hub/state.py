"""Small persisted flags in <state_dir>: the Hub kill switch and the OAuth revocation time.

Both are files so the `aevora-hub off|on|revoke` commands, run as separate processes, take effect
in the running Hub at once: the Hub reads them on every call.
"""
import time
from pathlib import Path

from .keys import write_private

KILL_FILE = "hub_off"
REVOKED_FILE = "oauth_revoked_before"


def is_off(state_dir):
    return (Path(state_dir) / KILL_FILE).exists()


def set_off(state_dir, off, reason=None):
    """Switch the Hub off (optionally saying why, e.g. "moved") or back on."""
    path = Path(state_dir) / KILL_FILE
    if off:
        write_private(path, f"{int(time.time())}{' ' + reason if reason else ''}\n")
    else:
        path.unlink(missing_ok=True)


def off_reason(state_dir):
    """The reason given when the Hub was switched off, or None."""
    try:
        parts = (Path(state_dir) / KILL_FILE).read_text(encoding="utf-8").split(maxsplit=1)
    except FileNotFoundError:
        return None
    return parts[1].strip() if len(parts) > 1 else None


def revoke_all(state_dir, clock=time.time):
    """Void every OAuth token issued so far: tokens issued before this second are refused."""
    write_private(Path(state_dir) / REVOKED_FILE, f"{int(clock()) + 1}\n")


def revoked_before(state_dir):
    path = Path(state_dir) / REVOKED_FILE
    try:
        return int(path.read_text(encoding="utf-8").strip())
    except (FileNotFoundError, ValueError):
        return 0
