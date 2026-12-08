"""Device protocol: canonical JSON, Ed25519 signatures, schema validation, replay guard.

The canonical form is documented in shared/protocol/README.md so the Kotlin side can produce the
same bytes. Keys and signatures are base64url without padding.
"""
import base64
import hashlib
import heapq
import json
import time
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from jsonschema import Draft202012Validator

SCHEMA_PATH = Path(__file__).resolve().parents[1] / "protocol" / "schema.json"
SCHEMA = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))

# The one signature field of each signed message.
SIG_FIELDS = {
    "ActionRequest": "hub_sig",
    "ActionResult": "device_sig",
    "Heartbeat": "sig",
    "PairRequest": "sig",
    "PairAccept": "hub_sig",
    "HandoffReply": "sig",
    "FullControlGrant": "sig",
}
# Envelope type -> message definition.
ENVELOPE_TYPES = {
    "pair_request": "PairRequest",
    "pair_accept": "PairAccept",
    "heartbeat": "Heartbeat",
    "action_request": "ActionRequest",
    "action_result": "ActionResult",
    "handoff_reply": "HandoffReply",
    "error": "Error",
}
MAX_LIFETIME = 120  # seconds an ActionRequest may live (issued_at to expires_at)
MAX_FUTURE_SKEW = 60  # seconds issued_at may be ahead of the device clock (the Heartbeat window too)
LINK_START_GRACE = 5  # seconds issued_at may be before the link session started


class ProtocolError(ValueError):
    """A message that does not match the schema or cannot be put in canonical form."""


# --- encoding --------------------------------------------------------------------------------
def b64u_encode(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def b64u_decode(text):
    return base64.b64decode(text + "=" * (-len(text) % 4), altchars=b"-_", validate=True)


def _reject_floats(value):
    if isinstance(value, float):
        raise ProtocolError("non-integer numbers are not allowed in signed messages")
    if isinstance(value, dict):
        for v in value.values():
            _reject_floats(v)
    elif isinstance(value, list):
        for v in value:
            _reject_floats(v)


def canonical(msg, sig_field=None):
    """UTF-8 JSON with sorted keys, no whitespace, the signature field left out."""
    body = {k: v for k, v in msg.items() if k != sig_field}
    _reject_floats(body)
    return json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False,
                      allow_nan=False).encode("utf-8")


# --- keys and signatures ---------------------------------------------------------------------
def generate_key():
    return Ed25519PrivateKey.generate()


def key_from_seed(seed):
    return Ed25519PrivateKey.from_private_bytes(seed)


def public_b64(private_key):
    raw = private_key.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
    return b64u_encode(raw)


# Signature scheme v2 (shared/protocol/README.md): Ed25519 over this ASCII prefix and the 32-byte
# SHA-256 of the canonical bytes, so the signer sees 46 bytes whatever the message size (Android
# Keystore's Ed25519 refuses inputs above about 16 KiB). The legacy scheme signs the canonical
# bytes themselves, which always begin with "{", so no legacy input can equal a v2 input.
SIG_V2_PREFIX = b"aevora-sig-v2\n"


def signed_bytes_v2(msg, sig_field):
    """The bytes a v2 signature covers: SIG_V2_PREFIX + SHA-256(canonical(msg, sig_field))."""
    return SIG_V2_PREFIX + hashlib.sha256(canonical(msg, sig_field)).digest()


def sign(msg, kind, private_key, v2=False):
    """Return a copy of msg with its signature field set (legacy scheme unless v2)."""
    field = SIG_FIELDS[kind]
    signed = {k: v for k, v in msg.items() if k != field}
    data = signed_bytes_v2(signed, field) if v2 else canonical(signed, field)
    signed[field] = b64u_encode(private_key.sign(data))
    return signed


def verify(msg, kind, public_key_b64):
    """True only if msg carries a valid v2 or legacy signature by public_key_b64."""
    field = SIG_FIELDS[kind]
    try:
        key = Ed25519PublicKey.from_public_bytes(b64u_decode(public_key_b64))
        sig = b64u_decode(msg[field])
        data = canonical(msg, field)
    except (KeyError, TypeError, ValueError):
        return False
    # v2 first (what devices send from 0.1.5), then legacy (0.1.4 devices, the Hub's own requests).
    for signed_bytes in (SIG_V2_PREFIX + hashlib.sha256(data).digest(), data):
        try:
            key.verify(sig, signed_bytes)
        except InvalidSignature:
            continue
        return True
    return False


# --- validation ------------------------------------------------------------------------------
_VALIDATORS = {
    name: Draft202012Validator({"$defs": SCHEMA["$defs"], "$ref": f"#/$defs/{name}"})
    for name in SCHEMA["$defs"]
}


def validate(msg, kind):
    error = next(iter(_VALIDATORS[kind].iter_errors(msg)), None)
    if error is not None:
        where = "/".join(str(p) for p in error.absolute_path) or kind
        raise ProtocolError(f"{kind} invalid at {where}: {error.message}")


def envelope(type_, msg):
    return json.dumps({"type": type_, "msg": msg}, ensure_ascii=False)


def parse_envelope(text):
    """Parse one socket frame; returns (type, msg) with msg validated against its definition."""
    try:
        frame = json.loads(text)
    except (TypeError, ValueError) as exc:
        raise ProtocolError("frame is not JSON") from exc
    validate(frame, "Envelope")
    validate(frame["msg"], ENVELOPE_TYPES[frame["type"]])
    return frame["type"], frame["msg"]


# --- replay guard ----------------------------------------------------------------------------
class ReplayError(Exception):
    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason  # lifetime | future | expired | before_link_start | replayed | full


class ReplayGuard:
    """Accepts each ActionRequest id once, while it is unexpired.

    Ids are remembered until their expires_at passes (after which the request is refused as
    expired anyway), so memory is bounded by `capacity`; when full, new requests are refused.
    A request issued more than MAX_FUTURE_SKEW seconds ahead of the clock is refused, and so is
    one issued more than LINK_START_GRACE seconds before `link_started_at` (the start of this
    link session, persisted by the device), since ids seen before a restart are forgotten.
    """

    def __init__(self, capacity=4096, clock=time.time, link_started_at=None):
        self._capacity = capacity
        self._clock = clock
        self.link_started_at = link_started_at
        self._seen = {}
        self._expiry = []  # heap of (expires_at, id)

    def accept(self, request):
        issued, expires, rid = request["issued_at"], request["expires_at"], request["id"]
        if not 0 <= expires - issued <= MAX_LIFETIME:
            raise ReplayError("lifetime")
        now = self._clock()
        if issued > now + MAX_FUTURE_SKEW:
            raise ReplayError("future")
        if now >= expires:
            raise ReplayError("expired")
        if self.link_started_at is not None and issued < self.link_started_at - LINK_START_GRACE:
            raise ReplayError("before_link_start")
        while self._expiry and self._expiry[0][0] <= now:
            _, old = heapq.heappop(self._expiry)
            self._seen.pop(old, None)
        if rid in self._seen:
            raise ReplayError("replayed")
        if len(self._seen) >= self._capacity:
            raise ReplayError("full")
        self._seen[rid] = expires
        heapq.heappush(self._expiry, (expires, rid))
