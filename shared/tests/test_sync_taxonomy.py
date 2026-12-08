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
