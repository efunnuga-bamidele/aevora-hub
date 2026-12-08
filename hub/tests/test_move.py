import io
import secrets
import sqlite3
import tarfile

import pytest

from aevora_hub import cli, move, state
from aevora_hub.audit import Audit
from aevora_hub.devices import Devices
from aevora_hub.keys import load_or_create
from aevora_hub.move import BundleError

PASS = secrets.token_urlsafe(16)  # made per run: no passphrase lives in the source


def _hub_state(path):
    path.mkdir(parents=True)
    load_or_create(path)
    Devices(path).add("phone", "dev-1", "phone", "POCO X7", "pubkey-b64", 1)
    (path / "oauth" / "clients").mkdir(parents=True)
    (path / "oauth" / "clients" / "c1.json").write_text("encrypted")
    (path / "devices.json.tmp").write_text("half written")  # scratch: left out
    audit = Audit(path)
    audit.log("tool_call", device="phone", tool="tap", status="done")
    return audit


def _export(tmp_path):
    src = tmp_path / "old"
    audit = _hub_state(src)
    out = move.export_bundle(src, tmp_path / "hub.bundle", PASS, audit)
    audit.close()
    return src, out


def _tar(entries):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for name, data in entries:
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def test_round_trip(tmp_path):
    src, out = _export(tmp_path)
    assert out.stat().st_mode & 0o777 == 0o600
    dst = tmp_path / "new"
    assert move.import_bundle(out.read_bytes(), PASS, dst) is None
    for name in ("hub_key", "devices.json", "audit.db", "audit_head", "oauth/clients/c1.json"):
        assert (dst / name).read_bytes() == (src / name).read_bytes(), name
    assert not (dst / "devices.json.tmp").exists()
    assert dst.stat().st_mode & 0o777 == 0o700
    assert state.is_off(dst) and state.off_reason(dst) == move.MOVED  # stays off until `on`
    imported = Audit(dst)
    assert imported.verify_chain()
    assert imported.recent(1)[0]["reason"] == move.MOVED
    imported.close()


def test_export_marks_the_old_hub_off(tmp_path):
    src, _ = _export(tmp_path)
    assert state.is_off(src) and state.off_reason(src) == "moved"


def test_wrong_passphrase_refused(tmp_path):
    _, out = _export(tmp_path)
    with pytest.raises(BundleError, match="Wrong passphrase"):
        move.import_bundle(out.read_bytes(), PASS + "x", tmp_path / "new")
    assert not (tmp_path / "new").exists() or not any((tmp_path / "new").iterdir())


@pytest.mark.parametrize("where", [move.HEADER_LEN + 5, len(move.MAGIC) + 3, -1])
def test_tampered_bundle_refused(tmp_path, where):
    _, out = _export(tmp_path)
    blob = bytearray(out.read_bytes())
    blob[where] ^= 0x01  # a ciphertext byte, a salt byte, the tag
    with pytest.raises(BundleError):
        move.import_bundle(bytes(blob), PASS, tmp_path / "new")


def test_unknown_version_refused(tmp_path):
    _, out = _export(tmp_path)
    blob = bytearray(out.read_bytes())
    blob[len(move.MAGIC)] = 9
    with pytest.raises(BundleError, match="version 9"):
        move.import_bundle(bytes(blob), PASS, tmp_path / "new")


@pytest.mark.parametrize("name", ["../evil", "oauth/../../evil", "ABS/evil"])
def test_traversal_entry_refused(tmp_path, name):
    name = name.replace("ABS", str(tmp_path / "deep"))  # an absolute path, inside tmp_path
    target = tmp_path / "deep" / "new"
    blob = move.encrypt(_tar([("hub_key", b"k"), (name, b"x")]), PASS)
    with pytest.raises(BundleError, match="leaves the state folder"):
        move.import_bundle(blob, PASS, target)
    assert not (tmp_path / "deep" / "evil").exists() and not (tmp_path / "evil").exists()
    assert not target.exists()
    assert [p.name for p in (tmp_path / "deep").iterdir()] == []  # staging removed


def test_link_entry_refused(tmp_path):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        info = tarfile.TarInfo("hub_key")
        info.type, info.linkname = tarfile.SYMTYPE, "/etc/passwd"
        tar.addfile(info)
    with pytest.raises(BundleError, match="not a plain file"):
        move.import_bundle(move.encrypt(buf.getvalue(), PASS), PASS, tmp_path / "new")


def test_non_empty_target_needs_replace(tmp_path):
    _, out = _export(tmp_path)
    dst = tmp_path / "new"
    dst.mkdir()
    (dst / "hub_key").write_text("the new host's own key")
    with pytest.raises(BundleError, match="--replace"):
        move.import_bundle(out.read_bytes(), PASS, dst)
    aside = move.import_bundle(out.read_bytes(), PASS, dst, replace=True)
    assert (aside / "hub_key").read_text() == "the new host's own key"  # set aside, not deleted
    assert (dst / "hub_key").read_bytes() == (tmp_path / "old" / "hub_key").read_bytes()


def test_snapshot_waits_for_the_audit_write_lock(tmp_path):
    audit = _hub_state(tmp_path / "s")
    snap = move._audit_snapshot(tmp_path / "s")
    db = sqlite3.connect(":memory:")
    db.deserialize(snap["audit.db"])
    last = db.execute("SELECT id, hash FROM audit ORDER BY id DESC LIMIT 1").fetchone()
    assert snap["audit_head"].decode().split() == [str(last[0]), last[1]]
    audit.close()


def test_cli_export_and_import(tmp_path, monkeypatch, capsys):
    _hub_state(tmp_path / "old").close()
    answers = iter([PASS, PASS, PASS])
    monkeypatch.setattr(cli.getpass, "getpass", lambda prompt="": next(answers))
    for name, state_dir in (("old.toml", "old"), ("new.toml", "new")):
        (tmp_path / name).write_text(
            f'state_dir = "{tmp_path / state_dir}"\n'
            'public_base_url = "https://aevora-hub.example-tailnet.ts.net"\n')
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "old.toml"))
    cli.main(["export", str(tmp_path / "b.bundle")])
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "new.toml"))
    cli.main(["import", str(tmp_path / "b.bundle")])
    out = capsys.readouterr().out
    assert "switched off (moved)" in out
    assert "tailscale set --hostname=aevora-hub" in out and "aevora-hub on" in out
    assert state.is_off(tmp_path / "new")
    cli.main(["on"])
    assert not state.is_off(tmp_path / "new")


def test_cli_passphrase_mismatch_does_nothing(tmp_path, monkeypatch):
    _hub_state(tmp_path / "old").close()
    answers = iter([PASS, PASS + "-other"])
    monkeypatch.setattr(cli.getpass, "getpass", lambda prompt="": next(answers))
    (tmp_path / "c.toml").write_text(f'state_dir = "{tmp_path / "old"}"\n')
    monkeypatch.setenv("AEVORA_HUB_CONFIG", str(tmp_path / "c.toml"))
    with pytest.raises(SystemExit, match="differ"):
        cli.main(["export", str(tmp_path / "b.bundle")])
    assert not state.is_off(tmp_path / "old") and not (tmp_path / "b.bundle").exists()
