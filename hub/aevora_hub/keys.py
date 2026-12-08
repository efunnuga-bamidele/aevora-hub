"""The Hub's Ed25519 signing key, in <state_dir>/hub_key (mode 0600), made on first run."""
import os
from pathlib import Path

from aevora_shared import protocol as p


def write_private(path, text):
    """Create or replace a file readable by its owner only (never briefly wider)."""
    path = Path(path)
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as out:
        out.write(text)
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)


def load_or_create(state_dir):
    path = Path(state_dir) / "hub_key"
    if path.exists():
        return p.key_from_seed(p.b64u_decode(path.read_text(encoding="utf-8").strip()))
    key = p.generate_key()
    write_private(path, p.b64u_encode(key.private_bytes_raw()))
    return key
