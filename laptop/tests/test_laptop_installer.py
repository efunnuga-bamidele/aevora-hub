"""Static checks on the laptop install scripts: valid bash, user-level only."""
import re
import subprocess
from pathlib import Path

import pytest

from aevora_laptop import store

LAPTOP = Path(__file__).resolve().parents[1]
SCRIPTS = [LAPTOP / "install-laptop.sh", LAPTOP / "uninstall-laptop.sh"]
FORBIDDEN = re.compile(r"\b(sudo|rpm-ostree|bootc|dnf|mkfs|parted|fdisk|mount)\b")


@pytest.mark.parametrize("script", SCRIPTS, ids=lambda s: s.name)
def test_script_is_valid_bash(script):
    subprocess.run(["bash", "-n", str(script)], check=True)


@pytest.mark.parametrize("script", SCRIPTS, ids=lambda s: s.name)
def test_script_never_touches_the_system(script):
    text = script.read_text(encoding="utf-8")
    found = [f"{script.name}:{n}: {line}" for n, line in enumerate(text.splitlines(), 1)
             if FORBIDDEN.search(line)]
    assert not found, "\n".join(found)
    assert "set -euo pipefail" in text
    assert '"$(id -u)" -eq 0' in text  # refuses to run as root


def test_installer_writes_a_user_unit_that_restarts_on_failure():
    text = (LAPTOP / "install-laptop.sh").read_text(encoding="utf-8")
    assert "systemctl --user daemon-reload" in text
    assert "Restart=on-failure" in text and "rivileged" not in text
    assert all("--user" in line for line in text.splitlines() if line.lstrip().startswith("systemctl"))
    # pip only ever runs inside the venv.
    assert all('"$VENV/bin/python" -m pip' in line for line in text.splitlines() if "pip " in line)


def test_example_config_parses(tmp_path):
    paths = store.Paths(tmp_path / "data", tmp_path / "config")
    paths.ensure()
    paths.config.write_text((LAPTOP / "config.example.toml").read_text(encoding="utf-8"))
    assert store.load_config(paths) == store.Config()
