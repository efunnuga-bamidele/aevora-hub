"""One lock per state folder, held around every read-modify-write of the small state files.

MCP sync tools run in worker threads and `aevora-hub off|revoke|export|pair` run as other
processes, so the lock is two layers: a process-wide re-entrant lock (threads) and an exclusive
`fcntl.flock` on <state_dir>/.lock (processes). Hold it only around file work, never across an
await: on the event loop thread the re-entrant lock would let a second coroutine in.
"""
import fcntl
import os
import threading
from pathlib import Path

LOCK_FILE = ".lock"
_guard = threading.Lock()
_locks = {}


class StateLock:
    def __init__(self, state_dir):
        self.path = Path(state_dir) / LOCK_FILE
        self._rlock = threading.RLock()
        self._depth = 0  # changed only by the thread holding _rlock
        self._fd = None

    def __enter__(self):
        self._rlock.acquire()
        if self._depth == 0:
            try:
                fd = os.open(self.path, os.O_RDWR | os.O_CREAT, 0o600)
                fcntl.flock(fd, fcntl.LOCK_EX)
            except BaseException:
                self._rlock.release()
                raise
            self._fd = fd
        self._depth += 1
        return self

    def __exit__(self, *exc):
        self._depth -= 1
        if self._depth == 0:
            fd, self._fd = self._fd, None
            fcntl.flock(fd, fcntl.LOCK_UN)
            os.close(fd)
        self._rlock.release()


def state_lock(state_dir):
    """The one StateLock of this process for `state_dir`."""
    key = os.path.realpath(state_dir)
    with _guard:
        lock = _locks.get(key)
        if lock is None:
            lock = _locks[key] = StateLock(state_dir)
        return lock
