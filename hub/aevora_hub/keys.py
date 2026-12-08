"""The Hub's Ed25519 signing key, in <state_dir>/hub_key (mode 0600), made on first run."""
import contextlib
import os
import tempfile
from pathlib import Path

from aevora_shared import protocol as p


def write_private(path, text):
    """Create or replace a file readable by its owner only (never briefly wider)."""
    path = Path(path)
    # A unique temporary name per write (mkstemp creates it 0600), so two writers never share it.
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.", suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            out.write(text)
        os.replace(tmp, path)
    except BaseException:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(tmp)
        raise


def load_or_create(state_dir):
    path = Path(state_dir) / "hub_key"
    if path.exists():
        return p.key_from_seed(p.b64u_decode(path.read_text(encoding="utf-8").strip()))
    key = p.generate_key()
    write_private(path, p.b64u_encode(key.private_bytes_raw()))
    return key
