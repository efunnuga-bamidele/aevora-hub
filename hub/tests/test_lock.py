"""The state lock (threads and processes) and write_private under concurrent writers."""
import os
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor

from aevora_hub.keys import write_private
from aevora_hub.lock import state_lock

HOLDER = """
import sys, time
from aevora_hub.lock import state_lock
with state_lock(sys.argv[1]):
    print("held", flush=True)
    time.sleep(0.6)
"""


def test_lock_is_held_across_processes(tmp_path):
    env = {**os.environ, "PYTHONPATH": os.pathsep.join(p for p in sys.path if p)}
    child = subprocess.Popen([sys.executable, "-c", HOLDER, str(tmp_path)],
                             stdout=subprocess.PIPE, text=True, env=env)
    try:
        assert child.stdout.readline().strip() == "held"
        start = time.monotonic()
        with state_lock(tmp_path):
            waited = time.monotonic() - start
    finally:
        child.wait(timeout=10)
    assert waited > 0.3


def test_lock_is_reentrant_in_one_thread(tmp_path):
    with state_lock(tmp_path), state_lock(tmp_path):
        pass
    with state_lock(tmp_path):  # fully released above
        pass


def test_write_private_from_many_threads(tmp_path):
    target = tmp_path / "count.json"
    values = [f"value {i}\n" for i in range(200)]
    with ThreadPoolExecutor(16) as pool:
        list(pool.map(lambda v: write_private(target, v), values))
    assert target.read_text() in values
    assert target.stat().st_mode & 0o777 == 0o600
    assert [f.name for f in tmp_path.iterdir()] == ["count.json"]  # no temporary file left
