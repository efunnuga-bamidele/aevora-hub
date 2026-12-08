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
