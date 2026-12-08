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


@pytest.mark.skipif(shutil.which("bash") is None, reason="needs bash")
@pytest.mark.parametrize("action,expected", [("start", "up aevora-hub"), ("stop", "down aevora-hub")])
def test_start_and_stop_drive_the_runit_service(tmp_path, action, expected):
    """The Agent's Start Hub / Stop Hub buttons run `aevora-hub-boot.sh start|stop`: with the
    runit service set up they bring it up or down with sv (a stand-in sv records the call)."""
    prefix, home = tmp_path / "usr", tmp_path / "home"
    service = prefix / "var" / "service" / "aevora-hub"
    (service / "supervise").mkdir(parents=True)
    (service / "supervise" / "ok").touch()
    (service / "run").write_text("#!/bin/sh\n")
    (service / "run").chmod(0o700)
    bindir = tmp_path / "bin"
    bindir.mkdir()
    calls = tmp_path / "sv-calls"
    (bindir / "sv").write_text(f'#!/bin/sh\necho "$*" >> "{calls}"\n')
    (bindir / "sv").chmod(0o700)
    env = {"PATH": f"{bindir}:/usr/bin:/bin", "HOME": str(home), "PREFIX": str(prefix)}
    done = subprocess.run(["bash", str(TERMUX / "aevora-hub-boot.sh"), action],
                          capture_output=True, text=True, env=env, timeout=30)
    assert done.returncode == 0, done.stderr
    assert calls.read_text().split("\n")[0] == expected
