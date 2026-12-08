"""Files the laptop adapter keeps: device key, heartbeat seq, pairing, kill switch, config.

Everything is user-level: data in ~/.local/share/aevora-hub-laptop/ (0700), config in
~/.config/aevora-hub-laptop/config.toml. Nothing outside the owner's home is read or written.
"""
import json
import os
import tomllib
from dataclasses import dataclass
from pathlib import Path

from aevora_shared import guardian
from aevora_shared import protocol as p

APP = "aevora-hub-laptop"
DEFAULT_AGENT_COMMAND = ("/usr/bin/aevora-agent-mcp",)  # docs/AEVORA-AGENT.md in the Aevora repo


def _xdg(var, fallback):
    value = os.environ.get(var)
    return Path(value) if value and os.path.isabs(value) else Path.home() / fallback


@dataclass(frozen=True)
class Paths:
    data_dir: Path
    config_dir: Path

    @classmethod
    def default(cls):
        return cls(_xdg("XDG_DATA_HOME", ".local/share") / APP, _xdg("XDG_CONFIG_HOME", ".config") / APP)

    @property
    def key(self):
        return self.data_dir / "device_key"

    @property
    def seq(self):
        return self.data_dir / "seq"

    @property
    def pairing(self):
        return self.data_dir / "pairing.json"

    @property
    def off(self):
        return self.data_dir / "off"

    @property
    def config(self):
        return self.config_dir / "config.toml"

    def ensure(self):
        for folder in (self.data_dir, self.config_dir):
            folder.mkdir(parents=True, exist_ok=True)
            folder.chmod(0o700)


def _write_private(path, data):
    """Write bytes to path atomically, readable by the owner only."""
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, data)
        os.fsync(fd)
    finally:
        os.close(fd)
    os.replace(tmp, path)


# --- device key ------------------------------------------------------------------------------
def load_or_create_key(paths):
    """The laptop's Ed25519 key, made on first use.

    Kept as a 0600 file in a 0700 folder, not in a hardware store: the laptop's TPM 2.0 has no
    Ed25519 (its curves are NIST P-256 and BN-256), and reaching it from a user process would need
    tpm2 packages layered onto the image and access to /dev/tpmrm0, which this user-level install
    does not change. KWallet / Secret Service would hold the same bytes behind the login, so it
    would not make the key non-exportable either. The key never leaves the laptop.
    """
    paths.ensure()
    if paths.key.exists():
        if paths.key.stat().st_mode & 0o077:
            paths.key.chmod(0o600)
        return p.key_from_seed(paths.key.read_bytes())
    key = p.generate_key()
    from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat
    _write_private(paths.key, key.private_bytes(Encoding.Raw, PrivateFormat.Raw, NoEncryption()))
    return key


# --- heartbeat seq ---------------------------------------------------------------------------
def next_seq(paths):
    """The next Heartbeat seq; the one after it is on disk before this one is used."""
    try:
        seq = int(paths.seq.read_text(encoding="ascii"))
    except (FileNotFoundError, ValueError):
        seq = 0
    _write_private(paths.seq, str(seq + 1).encode("ascii"))
    return seq


# --- pairing ---------------------------------------------------------------------------------
def save_pairing(paths, hub_url, hub_pubkey, device_id):
    data = {"hub_url": hub_url, "hub_pubkey": hub_pubkey, "device_id": device_id}
    _write_private(paths.pairing, json.dumps(data).encode("utf-8"))


def load_pairing(paths):
    try:
        return json.loads(paths.pairing.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None


# --- kill switch -----------------------------------------------------------------------------
def is_off(paths):
    return paths.off.exists()


def set_off(paths, off):
    paths.ensure()
    if off:
        _write_private(paths.off, b"off\n")
    else:
        paths.off.unlink(missing_ok=True)


# --- config ----------------------------------------------------------------------------------
@dataclass(frozen=True)
class Config:
    device_name: str = "Aevora laptop"
    preset: str = guardian.DEFAULT_PRESET
    # Operator and Autopilot need the advanced setting on the device, as on Android.
    advanced: bool = False
    # click, type_text and press_keys: off until Dele decides on ydotool (L4) and sets this.
    input_tools: bool = False
    agent_command: tuple = DEFAULT_AGENT_COMMAND

    @property
    def effective_preset(self):
        if self.preset not in guardian.PRESETS:
            return guardian.DEFAULT_PRESET
        if guardian.PRESETS[self.preset]["advanced"] and not self.advanced:
            return guardian.DEFAULT_PRESET
        return self.preset


def load_config(paths):
    try:
        raw = tomllib.loads(paths.config.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return Config()
    known = {k: raw[k] for k in ("device_name", "preset", "advanced", "input_tools") if k in raw}
    if "agent_command" in raw:
        known["agent_command"] = tuple(str(a) for a in raw["agent_command"])
    return Config(**known)
