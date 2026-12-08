import hashlib
from pathlib import Path

import pytest

from aevora_shared import guardian
from aevora_shared import protocol as p

# TEST ONLY: RFC 8032 section 7.1 TEST 1 seed, public by design. Never use it for anything else.
TEST_VECTOR_SEED_HEX = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
TEST_VECTOR_PUBLIC = "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo"
TEST_VECTOR_MESSAGE = {
    "id": "req-0001-test", "device": "dev-test", "tool": "type_text",
    "args": {"text": "Olá \"Hub\"\n"}, "category": "type_text", "tier": 3,
    "issued_at": 1765152000, "expires_at": 1765152120,
}
TEST_VECTOR_CANONICAL = (
    '{"args":{"text":"Olá \\"Hub\\"\\n"},"category":"type_text","device":"dev-test",'
    '"expires_at":1765152120,"id":"req-0001-test","issued_at":1765152000,"tier":3,'
    '"tool":"type_text"}'
)
TEST_VECTOR_SIG = ("wEDRQw6hbSzwIc9lT25Atzb0whnDOcYGO_sKDZ7bfy2p6R7R4TNsCQJ7Oqke5FOShcVv1F66DnENM"
                   "aNltqyaCw")
README = Path(p.SCHEMA_PATH).with_name("README.md")


class Clock:
    def __init__(self, now=1_765_152_000):
        self.now = now

    def __call__(self):
        return self.now


def request(rid="req-0001-test", issued=1_765_152_000, lifetime=120):
    return {"id": rid, "device": "dev-test", "tool": "device_status", "args": {},
            "category": "compute", "tier": 0, "issued_at": issued,
            "expires_at": issued + lifetime}


def test_canonical_test_vector():
    key = p.key_from_seed(bytes.fromhex(TEST_VECTOR_SEED_HEX))
    assert p.public_b64(key) == TEST_VECTOR_PUBLIC
    signed = p.sign(TEST_VECTOR_MESSAGE, "ActionRequest", key)
    assert p.canonical(signed, "hub_sig") == TEST_VECTOR_CANONICAL.encode("utf-8")
    assert signed["hub_sig"] == TEST_VECTOR_SIG
    assert p.verify(signed, "ActionRequest", TEST_VECTOR_PUBLIC)
    p.validate(signed, "ActionRequest")


def test_readme_carries_the_same_vector():
    text = README.read_text(encoding="utf-8")
    for value in (TEST_VECTOR_SEED_HEX, TEST_VECTOR_PUBLIC, TEST_VECTOR_CANONICAL, TEST_VECTOR_SIG):
        assert value in text


def test_canonical_form_rules():
    msg = {"b": [2, 1], "a": {"z": True, "y": None}, "sig": "x", "é": "/\u007f\x01"}
    assert p.canonical(msg, "sig") == '{"a":{"y":null,"z":true},"b":[2,1],"é":"/\u007f\\u0001"}'.encode()
    with pytest.raises(p.ProtocolError):
        p.canonical({"battery": 0.5})


SAMPLES = {
    "ActionRequest": request(),
    "ActionResult": {"id": "req-0001-test", "status": "done", "result": {"ok": True},
                     "audit_ref": "a-1"},
    "Heartbeat": {"device": "dev-test", "issued_at": 1_765_152_000, "seq": 0, "battery": 80, "preset": "assistant", "kill": False,
                  "app_version": "0.1.0"},
    "PairAccept": {"device_id": "dev-test", "device_name": "POCO X7",
                   "device_pubkey": "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo"},
    "HandoffReply": {"handoff_id": "hand-0001-test", "device": "dev-test",
                     "text": "Olá, here is the reply", "issued_at": 1_765_152_000},
    "FullControlGrant": {"request_id": "req-0001-test", "device": "dev-test",
                         "scope": "minutes:60", "issued_at": 1_765_152_000,
                         "expires_at": 1_765_155_600, "daily_limit": 10},
}


@pytest.mark.parametrize("kind", sorted(SAMPLES))
def test_signature_round_trip_and_tamper(kind):
    key, other = p.generate_key(), p.generate_key()
    signed = p.sign(SAMPLES[kind], kind, key)
    p.validate(signed, kind)
    assert p.verify(signed, kind, p.public_b64(key))
    assert not p.verify(signed, kind, p.public_b64(other))
    field = next(k for k in SAMPLES[kind] if k not in ("id", "status"))
    tampered = dict(signed, **{field: "tampered" if isinstance(signed[field], str) else 7})
    assert not p.verify(tampered, kind, p.public_b64(key))
    assert not p.verify(dict(signed, **{p.SIG_FIELDS[kind]: "A" * 86}), kind, p.public_b64(key))
    assert not p.verify({k: v for k, v in signed.items() if k != p.SIG_FIELDS[kind]}, kind,
                        p.public_b64(key))


class _RecordingKey:
    """Wraps a private key and records the length of every input it signs."""

    def __init__(self, key):
        self.key, self.inputs = key, []

    def sign(self, data):
        self.inputs.append(len(data))
        return self.key.sign(data)


@pytest.mark.parametrize("kind", sorted(SAMPLES))
def test_v2_and_legacy_signatures_both_verify(kind):
    key = p.generate_key()
    public = p.public_b64(key)
    v2 = p.sign(SAMPLES[kind], kind, key, v2=True)
    legacy = p.sign(SAMPLES[kind], kind, key)
    field = p.SIG_FIELDS[kind]
    assert v2[field] != legacy[field]
    p.validate(v2, kind)
    assert p.verify(v2, kind, public) and p.verify(legacy, kind, public)
    body = next(k for k in SAMPLES[kind] if k not in ("id", "status"))
    for signed in (v2, legacy):  # a tampered body fails under either scheme
        tampered = dict(signed, **{body: "tampered" if isinstance(signed[body], str) else 7})
        assert not p.verify(tampered, kind, public)
        assert not p.verify(signed, kind, p.public_b64(p.generate_key()))
    # A v2 signature over a different body does not verify this one.
    other = p.sign(dict(SAMPLES[kind], **{body: "other" if isinstance(SAMPLES[kind][body], str) else 8}),
                   kind, key, v2=True)
    assert not p.verify(dict(v2, **{field: other[field]}), kind, public)


def test_v2_signs_46_bytes_whatever_the_body_size():
    key = _RecordingKey(p.generate_key())
    big = {"id": "req-big", "status": "done", "audit_ref": "a-1",
           "result": {"png_base64": "QUJD" * (300 * 1024)}}  # 1.2 MB, over 1 MiB
    assert len(p.canonical(big)) >= 1024 * 1024
    signed = p.sign(big, "ActionResult", key, v2=True)
    assert key.inputs == [len(p.SIG_V2_PREFIX) + 32] == [46]
    assert p.verify(signed, "ActionResult", p.public_b64(key.key))
    assert p.signed_bytes_v2(signed, "device_sig") == (
        b"aevora-sig-v2\n" + hashlib.sha256(p.canonical(big)).digest())


def test_v2_prefix_cannot_collide_with_legacy_canonical_bytes():
    # Legacy signs the canonical bytes, which are a JSON object and so always begin with "{";
    # v2 inputs begin with "a" (the ASCII prefix). One signature cannot serve both schemes.
    assert p.SIG_V2_PREFIX == b"aevora-sig-v2\n" and p.SIG_V2_PREFIX.isascii()
    assert p.SIG_V2_PREFIX[:1] != b"{"
    for kind, msg in SAMPLES.items():
        assert p.canonical(msg, p.SIG_FIELDS[kind]).startswith(b"{")
    assert p.canonical({}) == b"{}"


def test_pair_request_signed_by_device_key():
    key = p.generate_key()
    req = p.sign({"device_name": "POCO X7", "device_kind": "phone",
                  "device_pubkey": p.public_b64(key), "pairing_code": "abcdefgh123"},
                 "PairRequest", key)
    p.validate(req, "PairRequest")
    assert p.verify(req, "PairRequest", req["device_pubkey"])


def test_schema_rejects_extra_fields_and_bad_values():
    signed = p.sign(request(), "ActionRequest", p.generate_key())
    with pytest.raises(p.ProtocolError):
        p.validate(dict(signed, extra=1), "ActionRequest")
    with pytest.raises(p.ProtocolError):
        p.validate(dict(signed, category="format_disk"), "ActionRequest")
    result = p.sign(dict(SAMPLES["ActionResult"], status="maybe"), "ActionResult", p.generate_key())
    with pytest.raises(p.ProtocolError):
        p.validate(result, "ActionResult")


@pytest.mark.parametrize("url,ok", [
    ("wss://hub.tail1234.ts.net:8443/agent", True), ("ws://127.0.0.1:8765", True),
    ("ws://localhost:8765", True), ("ws://100.64.0.1:8765", False), ("https://hub", False),
])
def test_pairing_payload_requires_wss_off_loopback(url, ok):
    payload = {"hub_url": url, "hub_pubkey": TEST_VECTOR_PUBLIC, "pairing_code": "abcdefgh123",
               "expires_at": 1}
    if ok:
        p.validate(payload, "PairingPayload")
    else:
        with pytest.raises(p.ProtocolError):
            p.validate(payload, "PairingPayload")


def test_schema_enums_match_taxonomy():
    defs = p.SCHEMA["$defs"]
    assert defs["category"]["enum"] == [c["id"] for c in guardian.TAXONOMY["categories"]]
    assert defs["preset"]["enum"] == [pr["id"] for pr in guardian.TAXONOMY["presets"]]


def test_envelope_round_trip():
    hb = p.sign(SAMPLES["Heartbeat"], "Heartbeat", p.generate_key())
    assert p.parse_envelope(p.envelope("heartbeat", hb)) == ("heartbeat", hb)
    with pytest.raises(p.ProtocolError):
        p.parse_envelope(p.envelope("heartbeat", {"device": "dev-test"}))
    with pytest.raises(p.ProtocolError):
        p.parse_envelope("not json")


def make_guard():
    return p.ReplayGuard(clock=Clock(1_765_152_010))


def test_replay_refused():
    guard = make_guard()
    guard.accept(request())
    with pytest.raises(p.ReplayError) as err:
        guard.accept(request())
    assert err.value.reason == "replayed"


def test_expired_refused():
    guard = p.ReplayGuard(clock=Clock(1_765_152_120))
    with pytest.raises(p.ReplayError) as err:
        guard.accept(request())
    assert err.value.reason == "expired"


def test_over_long_expiry_refused():
    guard = make_guard()
    guard.accept(request("req-ok-120s", lifetime=120))
    for lifetime in (121, 3600, -1):
        with pytest.raises(p.ReplayError) as err:
            guard.accept(request(f"req-long-{lifetime}", lifetime=lifetime))
        assert err.value.reason == "lifetime"


def test_future_dated_refused():
    guard = make_guard()  # clock at 1_765_152_010
    guard.accept(request("req-skew-60s", issued=1_765_152_070))
    for issued in (1_765_152_071, 1_765_152_010 + 10 * 86400):
        with pytest.raises(p.ReplayError) as err:
            guard.accept(request(f"req-future-{issued}", issued=issued))
        assert err.value.reason == "future"


def test_request_from_before_link_start_refused_after_restart():
    clock = Clock(1_765_152_010)
    before = p.ReplayGuard(clock=clock, link_started_at=1_765_152_000)
    old = request("req-old-0001", issued=1_765_152_010)
    before.accept(old)
    clock.now += 30  # restart: a new guard has forgotten every id; the link start is new
    after = p.ReplayGuard(clock=clock, link_started_at=clock.now)
    with pytest.raises(p.ReplayError) as err:
        after.accept(old)
    assert err.value.reason == "before_link_start"
    after.accept(request("req-grace-0001", issued=clock.now - 5))
    after.accept(request("req-fresh-0001", issued=clock.now))


def test_memory_is_bounded():
    clock = Clock(1_765_152_010)
    guard = p.ReplayGuard(capacity=2, clock=clock)
    guard.accept(request("req-a-0001"))
    guard.accept(request("req-b-0001"))
    with pytest.raises(p.ReplayError) as err:
        guard.accept(request("req-c-0001"))
    assert err.value.reason == "full"
    clock.now += 120  # the first two have expired and are forgotten
    guard.accept(request("req-d-0001", issued=clock.now))
    assert len(guard._seen) == 1
