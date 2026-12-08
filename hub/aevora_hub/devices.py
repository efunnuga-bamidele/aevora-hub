"""Paired devices, in <state_dir>/devices.json, keyed by the owner's name for them (phone, tablet).

Each entry keeps the protocol device id and public key, and what the last accepted Heartbeat
said (seq, time, battery, preset, kill). The last seq is persisted so a replayed Heartbeat is
refused after a Hub restart too. Online status is the live link, held in memory by link.py.
"""
import json
import re
from pathlib import Path

from .keys import write_private

NAME = re.compile(r"^[a-z][a-z0-9-]{0,31}$")


class Devices:
    def __init__(self, state_dir):
        self.path = Path(state_dir) / "devices.json"
        self.entries = json.loads(self.path.read_text(encoding="utf-8")) if self.path.exists() else {}

    def save(self):
        write_private(self.path, json.dumps(self.entries, indent=2, sort_keys=True))

    def get(self, name):
        return self.entries.get(name)

    def name_of(self, device_id):
        for name, entry in self.entries.items():
            if entry["device_id"] == device_id:
                return name
        return None

    def add(self, name, device_id, kind, label, pubkey, paired_at):
        """Pair (or re-pair) `name`; an earlier device under that name is forgotten."""
        self.entries[name] = {"device_id": device_id, "kind": kind, "label": label,
                              "pubkey": pubkey, "paired_at": paired_at, "last_seq": -1,
                              "last_heartbeat": None, "battery": None, "preset": None,
                              "kill": None, "app_version": None}
        self.save()

    def record_heartbeat(self, name, hb, received_at):
        entry = self.entries[name]
        entry.update(last_seq=hb["seq"], last_heartbeat=received_at, battery=hb["battery"],
                     preset=hb["preset"], kill=hb["kill"], app_version=hb["app_version"])
        self.save()
