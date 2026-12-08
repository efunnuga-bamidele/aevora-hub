"""Hub audit log: SQLite audit.db, one row per event, chained by hash so an edited row shows.

Like ECHO's log it holds generic words only (tool, category, decision, status, a short reason),
never tool arguments, message text, typed text or what a device returned.
"""
import hashlib
import json
import sqlite3
import time
from pathlib import Path

COLUMNS = ("ts", "event", "device", "request_id", "tool", "category", "tier", "preset",
           "decision", "status", "reason")
GENESIS = "0" * 64


def _row_hash(prev_hash, values):
    body = json.dumps([prev_hash, *values], separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(body.encode("utf-8")).hexdigest()


class Audit:
    def __init__(self, state_dir, clock=time.time):
        self.path = Path(state_dir) / "audit.db"
        self.clock = clock
        self.db = sqlite3.connect(self.path, check_same_thread=False)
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
        with self.db:
            last = self.db.execute("SELECT hash FROM audit ORDER BY id DESC LIMIT 1").fetchone()
            prev = last[0] if last else GENESIS
            self.db.execute(
                f"INSERT INTO audit ({', '.join(COLUMNS)}, prev_hash, hash) "
                f"VALUES ({', '.join('?' * (len(COLUMNS) + 2))})",
                [*values, prev, _row_hash(prev, values)])

    def recent(self, limit=50):
        rows = self.db.execute(
            f"SELECT id, {', '.join(COLUMNS)} FROM audit ORDER BY id DESC LIMIT ?",
            (max(1, min(int(limit), 500)),)).fetchall()
        return [dict(zip(("id", *COLUMNS), row)) for row in rows]

    def verify_chain(self):
        """True if every row's hash matches its contents and the row before it."""
        prev = GENESIS
        for row in self.db.execute(
                f"SELECT {', '.join(COLUMNS)}, prev_hash, hash FROM audit ORDER BY id"):
            values, prev_hash, digest = list(row[:-2]), row[-2], row[-1]
            if prev_hash != prev or _row_hash(prev, values) != digest:
                return False
            prev = digest
        return True

    def close(self):
        self.db.close()
