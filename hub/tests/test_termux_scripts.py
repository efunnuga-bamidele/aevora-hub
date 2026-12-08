"""The Termux scripts (hub/termux/*.sh) parse with bash -n and never name a privilege or disk
tool: no root on the Hub host, and no tool may touch disks, partitions or mounting."""
import re
import shutil
import subprocess
from pathlib import Path

import pytest

TERMUX = Path(__file__).resolve().parents[1] / "termux"
SCRIPTS = sorted(TERMUX.glob("*.sh"))
FORBIDDEN = re.compile(r"\b(su|sudo|mkfs|parted|fdisk|mount|dd)\b")


def test_the_termux_scripts_exist():
    assert {s.name for s in SCRIPTS} >= {"install-hub-termux.sh", "aevora-hub-boot.sh"}


@pytest.mark.skipif(shutil.which("bash") is None, reason="needs bash")
@pytest.mark.parametrize("script", SCRIPTS, ids=lambda s: s.name)
def test_bash_syntax(script):
    done = subprocess.run(["bash", "-n", str(script)], capture_output=True, text=True)
    assert done.returncode == 0, done.stderr


@pytest.mark.parametrize("script", SCRIPTS, ids=lambda s: s.name)
def test_no_privilege_or_disk_tools(script):
    hits = [f"{script.name}:{n}: {line.strip()}"
            for n, line in enumerate(script.read_text(encoding="utf-8").splitlines(), 1)
            if FORBIDDEN.search(line)]
    assert not hits, hits


def test_the_word_check_catches_them():
    for line in ("sudo pkg install", "su -c id", "mount /sdcard", "dd if=/dev/zero of=x"):
        assert FORBIDDEN.search(line), line
    for line in ("supervise/ok", "add", "amount", "sv up aevora-hub", "pseudo"):
        assert not FORBIDDEN.search(line), line
