"""Moving the Hub to another host: an encrypted bundle of everything in <state_dir>.

The bundle holds the Hub key, paired devices, the audit log and its head, the kill and revocation
flags and FastMCP's OAuth state (and any later state files, such as rules or the ChatGPT log).
Format, version 1: MAGIC | version byte | 16-byte scrypt salt | 12-byte AES-GCM nonce |
AES-256-GCM(tar.gz of state_dir), with the header as associated data, so a changed header, a
wrong passphrase or any changed byte is refused. The key is scrypt(passphrase, salt).

export switches this Hub off with reason "moved" before packing, so two Hubs never answer at once;
a running Hub cancels its waiting requests within a second (server.Hub). import unpacks into a
fresh folder with every entry checked, and leaves the new Hub off until the owner runs
`aevora-hub on`.
"""
import io
import os
import shutil
import sqlite3
import tarfile
import tempfile
import time
from pathlib import Path, PurePosixPath

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.scrypt import Scrypt

from . import state
from .audit import HEAD_FILE
from .handoff import LOG_DB as HANDOFF_DB
from .handoff import void_grant
from .lock import LOCK_FILE
from .pairing import PAIRING_FILE

MAGIC = b"AEVHUB\x00"
VERSION = 1
SCRYPT = {1: {"n": 2 ** 15, "r": 8, "p": 1}}  # per version; never read from the file
SALT_LEN, NONCE_LEN = 16, 12
HEADER_LEN = len(MAGIC) + 1 + SALT_LEN + NONCE_LEN
MOVED = "moved"
AUDIT_DB = "audit.db"
SKIP_SUFFIXES = (".tmp", "-journal", "-wal", "-shm")  # half-written files and SQLite scratch
SKIP_DIRS = {"__pycache__"}
SKIP_NAMES = {LOCK_FILE, PAIRING_FILE}  # this host's lock and its unused pairing codes stay here
MIN_PASSPHRASE = 12


class BundleError(Exception):
    """The bundle cannot be made or loaded; str() says why, for the owner."""


def _key(passphrase, salt, version):
    return Scrypt(salt=salt, length=32, **SCRYPT[version]).derive(passphrase.encode("utf-8"))


def encrypt(data, passphrase):
    salt, nonce = os.urandom(SALT_LEN), os.urandom(NONCE_LEN)
    header = MAGIC + bytes([VERSION]) + salt + nonce
    return header + AESGCM(_key(passphrase, salt, VERSION)).encrypt(nonce, data, header)


def decrypt(blob, passphrase):
    if len(blob) < HEADER_LEN + 16 or not blob.startswith(MAGIC):
        raise BundleError("This is not an Aevora Hub bundle.")
    version = blob[len(MAGIC)]
    if version not in SCRYPT:
        raise BundleError(f"Bundle version {version} is not supported by this Hub.")
    header = blob[:HEADER_LEN]
    salt = header[len(MAGIC) + 1:len(MAGIC) + 1 + SALT_LEN]
    nonce = header[-NONCE_LEN:]
    try:
        return AESGCM(_key(passphrase, salt, version)).decrypt(nonce, blob[HEADER_LEN:], header)
    except InvalidTag:
        raise BundleError("Wrong passphrase, or the bundle was changed or damaged.") from None


def _audit_snapshot(state_dir):
    """audit.db and audit_head as one consistent pair: the write lock is held while both are
    read, and the Hub writes the head inside its insert transaction (audit.Audit.log)."""
    db_path, head_path = state_dir / AUDIT_DB, state_dir / HEAD_FILE
    if not db_path.exists():
        return {}
    db = sqlite3.connect(db_path, timeout=10)
    try:
        db.execute("BEGIN IMMEDIATE")
        out = {AUDIT_DB: db_path.read_bytes()}
        if head_path.exists():
            out[HEAD_FILE] = head_path.read_bytes()
        db.rollback()
    finally:
        db.close()
    return out


def _db_snapshot(path):
    """A SQLite file's bytes read while holding its write lock (no half-written transaction)."""
    if not path.exists():
        return {}
    db = sqlite3.connect(path, timeout=10)
    try:
        db.execute("BEGIN IMMEDIATE")
        data = path.read_bytes()
        db.rollback()
    finally:
        db.close()
    return {path.name: data}


def pack(state_dir):
    """tar.gz bytes of state_dir: regular files and folders only, scratch files left out."""
    state_dir = Path(state_dir)
    audit = _audit_snapshot(state_dir) | _db_snapshot(state_dir / HANDOFF_DB)
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        def add(name, data):
            info = tarfile.TarInfo(name)
            info.size, info.mode, info.mtime = len(data), 0o600, int(time.time())
            tar.addfile(info, io.BytesIO(data))

        for name, data in audit.items():
            add(name, data)
        for root, dirs, files in os.walk(state_dir):
            dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS
                             and not os.path.islink(os.path.join(root, d)))
            rel_root = Path(root).relative_to(state_dir)
            for d in dirs:
                info = tarfile.TarInfo((rel_root / d).as_posix())
                info.type, info.mode = tarfile.DIRTYPE, 0o700
                tar.addfile(info)
            for f in sorted(files):
                rel = (rel_root / f).as_posix()
                path = Path(root) / f
                if rel in audit or f.endswith(SKIP_SUFFIXES) or rel in SKIP_NAMES \
                        or path.is_symlink() or not path.is_file():
                    continue
                add(rel, path.read_bytes())
    return buf.getvalue()


def _escapes(name):
    """True if a bundle entry name could land outside the target folder."""
    path = PurePosixPath(name)
    return (not name or "\\" in name or path.is_absolute()
            or any(p in ("", ".", "..") for p in path.parts))


def unpack(data, target):
    """Extract tar.gz `data` into the empty folder `target`; refuse anything unsafe."""
    target = Path(target)
    root = target.resolve()
    try:
        tar = tarfile.open(fileobj=io.BytesIO(data), mode="r:gz")
    except tarfile.TarError:
        raise BundleError("The bundle's contents are not readable.") from None
    with tar:
        for member in tar.getmembers():
            dest = target / member.name
            if _escapes(member.name) or not dest.resolve().is_relative_to(root):
                raise BundleError(f"Refused bundle entry {member.name!r}: its path leaves the "
                                  "state folder.")
            if member.isdir():
                dest.mkdir(mode=0o700, parents=True, exist_ok=True)
            elif member.isfile():
                dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
                with os.fdopen(fd, "wb") as out:
                    shutil.copyfileobj(tar.extractfile(member), out)
            else:
                raise BundleError(f"Refused bundle entry {member.name!r}: not a plain file.")


def export_bundle(state_dir, out, passphrase, audit):
    """Switch this Hub off (reason "moved"), then write the encrypted bundle to `out` (0600)."""
    state_dir, out = Path(state_dir), Path(out)
    if out.exists():
        raise BundleError(f"{out} already exists; choose a new file name.")
    if not (state_dir / "hub_key").exists():
        raise BundleError(f"{state_dir} has no Hub key: nothing to export.")
    state.set_off(state_dir, True, MOVED)
    audit.log("kill", status="off", reason=MOVED)
    if void_grant(state_dir):  # a Full control grant never moves with the Hub
        audit.log("handoff_grant", status="ended", reason=MOVED)
    blob = encrypt(pack(state_dir), passphrase)
    fd = os.open(out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(blob)
    return out


def import_bundle(blob, passphrase, state_dir, replace=False):
    """Load a bundle into state_dir, left switched off. Returns where an existing state dir was
    moved aside (with replace), or None. Nothing is deleted."""
    state_dir = Path(state_dir)
    if state_dir.exists() and any(state_dir.iterdir()) and not replace:
        raise BundleError(f"{state_dir} is not empty. Use --replace to set it aside and load "
                          "the bundle in its place.")
    data = decrypt(blob, passphrase)
    state_dir.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{state_dir.name}.import-", dir=state_dir.parent))
    try:
        unpack(data, staging)
        if not (staging / "hub_key").is_file():
            raise BundleError("The bundle has no Hub key.")
        if not state.is_off(staging):
            state.set_off(staging, True, MOVED)
    except BaseException:
        shutil.rmtree(staging)
        raise
    aside = None
    if state_dir.exists():
        if any(state_dir.iterdir()):
            aside = state_dir.with_name(f"{state_dir.name}.replaced-{int(time.time())}")
            os.rename(state_dir, aside)
        else:
            state_dir.rmdir()
    os.rename(staging, state_dir)
    os.chmod(state_dir, 0o700)
    return aside
