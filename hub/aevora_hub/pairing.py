"""One-time pairing codes, issued only by `aevora-hub pair` in the Hub host's own shell.

No HTTP or WebSocket route issues a code: on Android every app with INTERNET permission can reach
the Hub's loopback ports, so a code from a port would let any app pair, or re-pair over, a device.
<state_dir> is private to the Hub's user (Termux's app sandbox on Android), so only a shell there
can mint one. The device socket reads <state_dir>/pairing_codes.json (0600) when a PairRequest
arrives. Codes are stored as SHA-256 digests, are single use, expire after 10 minutes, and are
bound to a name and optionally a device kind. A name that is already paired is refused unless the
code was made with --replace; the old key is then dropped only when the new pairing completes.
"""
import hashlib
import json
import secrets
import time
from pathlib import Path

from aevora_shared import protocol as p

from .config import LOOPBACK
from .devices import NAME, Devices
from .keys import write_private
from .lock import state_lock

PAIRING_SECONDS = 600
PAIRING_FILE = "pairing_codes.json"
KINDS = ("phone", "tablet", "laptop")


class PairingRefused(Exception):
    """No code was issued; str() says why, for the owner."""


def _digest(code):
    return hashlib.sha256(code.encode("utf-8")).hexdigest()


def _load(state_dir, now):
    """The unexpired codes (digest -> entry)."""
    try:
        codes = json.loads((Path(state_dir) / PAIRING_FILE).read_text(encoding="utf-8"))
    except (FileNotFoundError, ValueError):
        return {}
    return {d: e for d, e in codes.items() if now < e.get("expires_at", 0)}


def _save(state_dir, codes):
    path = Path(state_dir) / PAIRING_FILE
    if codes:
        write_private(path, json.dumps(codes, sort_keys=True))
    else:
        path.unlink(missing_ok=True)


def issue(state_dir, key, name, *, device_url="", port, kind=None, local=False, replace=False,
          clock=time.time):
    """A PairingPayload for `name`. local=True gives ws://127.0.0.1:<port>, for the Hub host's own
    Agent, which cannot reach the tailnet device URL from the same host."""
    if not NAME.match(name):
        raise PairingRefused("Use a short lower-case name, like phone, tablet or laptop.")
    if kind is not None and kind not in KINDS:
        raise PairingRefused(f"--kind must be one of {', '.join(KINDS)}.")
    now = int(clock())
    with state_lock(state_dir):
        if Devices(state_dir).get(name) is not None and not replace:
            raise PairingRefused(
                f"A device is already paired as {name!r}. To pair a new device under that name "
                "run this again with --replace (the old device is dropped only when the new "
                "one finishes pairing), or choose another name.")
        codes = _load(state_dir, now)
        code = secrets.token_urlsafe(12)
        codes[_digest(code)] = {"name": name, "kind": kind, "replace": bool(replace),
                                "expires_at": now + PAIRING_SECONDS}
        _save(state_dir, codes)
    local_url = f"ws://{LOOPBACK}:{port}"
    payload = {"hub_url": local_url if local else (device_url or local_url),
               "hub_pubkey": p.public_b64(key), "pairing_code": code,
               "expires_at": now + PAIRING_SECONDS}
    p.validate(payload, "PairingPayload")
    return payload


def take(state_dir, code, clock=time.time):
    """The entry for `code` (name, kind, replace), removed so it works once; None if unknown or
    expired."""
    with state_lock(state_dir):
        codes = _load(state_dir, int(clock()))
        entry = codes.pop(_digest(code), None)
        _save(state_dir, codes)
    return entry
