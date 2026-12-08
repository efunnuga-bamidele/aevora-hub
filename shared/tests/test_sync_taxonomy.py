from pathlib import Path

import pytest

import sync_taxonomy

ECHO_GUARDIAN = Path(
    "/home/claude/efunnuga-bamidele/aevora_/desktop/shell/runtime/echo/echo_core/guardian.py")
needs_echo = pytest.mark.skipif(not ECHO_GUARDIAN.exists(), reason="ECHO checkout not present")


@needs_echo
def test_in_sync_with_echo(capsys):
    assert sync_taxonomy.main(["sync_taxonomy.py", str(ECHO_GUARDIAN)]) == 0
    assert capsys.readouterr().out.strip() == "in sync"


@needs_echo
def test_reports_drift(tmp_path, capsys):
    source = ECHO_GUARDIAN.read_text()
    assert "Category.COMPUTE: 0," in source
    (tmp_path / "guardian.py").write_text(source.replace("Category.COMPUTE: 0,", "Category.COMPUTE: 1,"))
    (tmp_path / "paths.py").write_text("")
    assert sync_taxonomy.main(["sync_taxonomy.py", str(tmp_path / "guardian.py")]) == 1
    out = capsys.readouterr().out
    assert "category compute: tier 1 in guardian.py, 0 in taxonomy" in out
    assert "decide(conversation, compute)" in out


@needs_echo
def test_reports_tier_floor_drift_and_missing(tmp_path, capsys):
    source = ECHO_GUARDIAN.read_text()
    assert "plan.tier >= 3" in source
    (tmp_path / "paths.py").write_text("")
    (tmp_path / "guardian.py").write_text(source.replace("plan.tier >= 3", "plan.tier >= 4"))
    assert sync_taxonomy.main(["sync_taxonomy.py", str(tmp_path / "guardian.py")]) == 1
    assert "tier floor: 4 in guardian.py, 3 in taxonomy" in capsys.readouterr().out
    (tmp_path / "guardian.py").write_text(source.replace("plan.tier >= 3", "plan.level"))
    assert sync_taxonomy.main(["sync_taxonomy.py", str(tmp_path / "guardian.py")]) == 1
    assert "`plan.tier >= <number>` expected" in capsys.readouterr().out


@needs_echo
def test_reports_destination_args_drift(tmp_path, capsys):
    source = ECHO_GUARDIAN.read_text()
    old = 'DESTINATION_ARGS = {"phone.sms": ("number",), "phone.call": ("number",)}'
    assert old in source
    (tmp_path / "paths.py").write_text("")
    (tmp_path / "guardian.py").write_text(source.replace(old, 'DESTINATION_ARGS = {"phone.sms": ("number",)}'))
    assert sync_taxonomy.main(["sync_taxonomy.py", str(tmp_path / "guardian.py")]) == 1
    assert "destination args" in capsys.readouterr().out
