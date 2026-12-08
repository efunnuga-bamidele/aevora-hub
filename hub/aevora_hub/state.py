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


def set_off(state_dir, off):
    path = Path(state_dir) / KILL_FILE
    if off:
        write_private(path, f"{int(time.time())}\n")
    else:
        path.unlink(missing_ok=True)


def revoke_all(state_dir, clock=time.time):
    """Void every OAuth token issued so far: tokens issued before this second are refused."""
    write_private(Path(state_dir) / REVOKED_FILE, f"{int(clock()) + 1}\n")


def revoked_before(state_dir):
    path = Path(state_dir) / REVOKED_FILE
    try:
        return int(path.read_text(encoding="utf-8").strip())
    except (FileNotFoundError, ValueError):
        return 0
