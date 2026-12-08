"""The committed Kotlin parity fixture must be what the Python reference produces today."""
import gen_parity_fixtures as gen


def test_parity_fixture_is_fresh():
    committed = gen.FIXTURE_PATH.read_text(encoding="utf-8")
    assert committed == gen.render(), (
        "shared/tests/fixtures/parity.json is stale: run python tools/gen_parity_fixtures.py")


def test_parity_fixture_covers_the_full_matrix():
    data = gen.build()
    combos = {(d["preset"], d["category"]) for d in data["decisions"]}
    assert combos == {(p, c) for p in gen.g.PRESETS for c in gen.g.CATEGORIES}
    assert {d["decision"] for d in data["decisions"]} == set(gen.g.TAXONOMY["decisions"])


def test_handoff_vectors_verify_with_the_reference():
    data = gen.build()
    kinds = [v["kind"] for v in data["handoff_vectors"]]
    assert set(kinds) == {"HandoffReply", "FullControlGrant"}
    for v in data["handoff_vectors"]:
        assert gen.p.verify(v["signed"], v["kind"], v["public"])
        assert gen.p.canonical(v["message"]).decode("utf-8") == v["canonical"]


def test_handoff_vectors_are_v2_and_legacy_still_verifies():
    for v in gen.build()["handoff_vectors"]:
        key = gen.p.key_from_seed(bytes.fromhex(v["seed_hex"]))
        assert v["signed"] == gen.p.sign(v["message"], v["kind"], key, v2=True)
        assert v["signed_legacy"] != v["signed"]
        assert gen.p.verify(v["signed_legacy"], v["kind"], v["public"])


def test_signature_v2_vectors_verify_with_the_reference():
    vectors = gen.build()["signature_v2_vectors"]
    assert max(v["canonical_length"] for v in vectors) >= 1024 * 1024
    for v in vectors:
        full = gen.filled(v["message"], v["fill"])
        field = v["sig_field"]
        assert bytes.fromhex(v["signed_bytes_hex"]) == gen.p.signed_bytes_v2(full, field)
        assert len(bytes.fromhex(v["signed_bytes_hex"])) == 46
        for sig in (v["sig_v2"], v["sig_legacy"]):
            assert gen.p.verify({**full, field: sig}, v["kind"], v["public"])
            assert not gen.p.verify({**full, field: sig, "tampered": 1}, v["kind"], v["public"])
