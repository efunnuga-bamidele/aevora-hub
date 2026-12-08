"""Hub audit log: SQLite audit.db, one row per event, chained by hash so an edited row shows.

After each append the newest row's id and hash go to <state_dir>/audit_head (atomic replace), so
deleting the last row(s) shows too: the chain still links, but no longer ends at the head.

Like ECHO's log it holds generic words only (tool, category, decision, status, a short reason),
never tool arguments, message text, typed text or what a device returned.
"""
import hashlib
import json
import sqlite3
import threading
import time
from pathlib import Path

from .keys import write_private

COLUMNS = ("ts", "event", "device", "request_id", "tool", "category", "tier", "preset",
           "decision", "status", "reason")
GENESIS = "0" * 64
HEAD_FILE = "audit_head"


def _row_hash(prev_hash, values):
    body = json.dumps([prev_hash, *values], separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(body.encode("utf-8")).hexdigest()


class Audit:
    def __init__(self, state_dir, clock=time.time):
        self.path = Path(state_dir) / "audit.db"
        self.head_path = Path(state_dir) / HEAD_FILE
        self.clock = clock
        self.db = sqlite3.connect(self.path, check_same_thread=False, timeout=30)
        self.lock = threading.Lock()  # one connection, used from MCP worker threads too
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS audit (id INTEGER PRIMARY KEY AUTOINCREMENT, "
            "ts INTEGER NOT NULL, event TEXT NOT NULL, device TEXT, request_id TEXT, tool TEXT, "
            "category TEXT, tier INTEGER, preset TEXT, decision TEXT, status TEXT, reason TEXT, "
            "prev_hash TEXT NOT NULL, hash TEXT NOT NULL)")
        self.db.commit()

    def log(self, event, *, device=None, request_id=None, tool=None, category=None, tier=None,
            preset=None, decision=None, status=None, reason=None):
        values = [int(self.clock()), event, device, request_id, tool, category, tier, preset,
                  decision, status, (reason or None) and str(reason)[:120]]
        # BEGIN IMMEDIATE takes SQLite's write lock before the last hash is read, so another
        # process (the CLI) cannot append between that read and this insert; the thread lock
        # keeps this process's threads from sharing one transaction on the shared connection.
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                last = self.db.execute(
                    "SELECT hash FROM audit ORDER BY id DESC LIMIT 1").fetchone()
                prev = last[0] if last else GENESIS
                digest = _row_hash(prev, values)
                cur = self.db.execute(
                    f"INSERT INTO audit ({', '.join(COLUMNS)}, prev_hash, hash) "
                    f"VALUES ({', '.join('?' * (len(COLUMNS) + 2))})",
                    [*values, prev, digest])
                # Written while this transaction holds the write lock, so a reader that takes
                # the lock (export) sees the head and the rows agree.
                write_private(self.head_path, f"{cur.lastrowid} {digest}\n")
                self.db.commit()
            except BaseException:
                self.db.rollback()
                raise

    def recent(self, limit=50):
        with self.lock:
            rows = self.db.execute(
                f"SELECT id, {', '.join(COLUMNS)} FROM audit ORDER BY id DESC LIMIT ?",
                (max(1, min(int(limit), 500)),)).fetchall()
        return [dict(zip(("id", *COLUMNS), row)) for row in rows]

    def read_head(self):
        """The (id, hash) last written to audit_head, or None if there is none."""
        try:
            row_id, digest = self.head_path.read_text(encoding="utf-8").split()
            return int(row_id), digest
        except (FileNotFoundError, ValueError):
            return None

    def verify_chain(self):
        """True if every row's hash matches its contents and the row before it, and the last
        row is the one audit_head names (no head is fine only for an empty log)."""
        prev, last = GENESIS, None
        with self.lock:
            rows = self.db.execute(
                f"SELECT id, {', '.join(COLUMNS)}, prev_hash, hash FROM audit ORDER BY id"
            ).fetchall()
        for row in rows:
            values, prev_hash, digest = list(row[1:-2]), row[-2], row[-1]
            if prev_hash != prev or _row_hash(prev, values) != digest:
                return False
            prev, last = digest, (row[0], digest)
        return self.read_head() == last

    def close(self):
        self.db.close()
