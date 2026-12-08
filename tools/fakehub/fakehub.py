"""Fake Aevora Hub: a small WebSocket server for testing device agents against the protocol.

    python tools/fakehub/fakehub.py [--host 127.0.0.1] [--port 8765] [--state-dir .scratch/fakehub]

Prints a pairing payload (and a terminal QR if the optional `qrcode` package is installed),
pairs devices with one-time codes (10 minutes), keeps paired device public keys in
<state-dir>/devices.json, logs Heartbeats, and reads commands from stdin:

    send <device_id> <tool> <json-args>   sign and send an ActionRequest, print the result
    pair                                  print a fresh pairing payload
    devices                               list paired devices
    quit

With --script FILE it reads no stdin: see use_script (used by the Android CI end-to-end test).

It does not apply the Guardian: it sends whatever you ask, so the device's own floors can be
tested. It prints what the reference policy would decide, for comparison.
"""
import argparse
import asyncio
import ipaddress
import json
import secrets
import ssl
import sys
import time
import uuid
from pathlib import Path

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "shared"))
from aevora_shared import guardian  # noqa: E402
from aevora_shared import protocol as p  # noqa: E402

PAIRING_SECONDS = 600
HEARTBEAT_SKEW = 60  # seconds a Heartbeat's issued_at may differ from the Hub clock


class FakeHub:
    def __init__(self, state_dir, host="127.0.0.1", port=0, *, clock=time.time, tls=None,
                 log=print):
        self.state_dir = Path(state_dir)
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.host, self.port, self.clock, self.tls, self.log = host, port, clock, tls, log
        self.key = self._load_key()
        self.devices = self._load_devices()
        self.codes = {}       # pairing code -> expires_at
        self.links = {}       # device_id -> websocket
        self.heartbeats = {}  # device_id -> last Heartbeat
        self.last_seq = {}    # device_id -> seq of the last accepted Heartbeat (memory only)
        self.pending = {}     # request id -> (device_id, Future)
        self._tasks = set()
        self.server = None
        self.on_link = None   # async callback(device_id) after a connection's first Heartbeat

    # --- state -------------------------------------------------------------------------------
    def _load_key(self):
        path = self.state_dir / "hub_ed25519.b64"
        if path.exists():
            return p.key_from_seed(p.b64u_decode(path.read_text().strip()))
        key = p.generate_key()
        path.touch(mode=0o600)
        path.write_text(p.b64u_encode(key.private_bytes_raw()))
        return key

    def _load_devices(self):
        path = self.state_dir / "devices.json"
        return json.loads(path.read_text()) if path.exists() else {}

    def _save_devices(self):
        (self.state_dir / "devices.json").write_text(json.dumps(self.devices, indent=2))

    # --- pairing -----------------------------------------------------------------------------
    @property
    def url(self):
        host = f"[{self.host}]" if ":" in self.host else self.host
        return f"{'wss' if self.tls else 'ws'}://{host}:{self.port}"

    def new_pairing(self):
        code = secrets.token_urlsafe(9)
        expires = int(self.clock()) + PAIRING_SECONDS
        self.codes[code] = expires
        payload = {"hub_url": self.url, "hub_pubkey": p.public_b64(self.key),
                   "pairing_code": code, "expires_at": expires}
        p.validate(payload, "PairingPayload")
        return payload

    def _take_code(self, code):
        expires = self.codes.pop(code, None)  # single use, even when expired
        return expires is not None and self.clock() < expires

    def _pair(self, req):
        if not p.verify(req, "PairRequest", req["device_pubkey"]):
            return None
        if not self._take_code(req["pairing_code"]):
            return None
        device_id = f"dev-{secrets.token_hex(4)}"
        self.devices[device_id] = {"name": req["device_name"], "kind": req["device_kind"],
                                   "pubkey": req["device_pubkey"], "paired_at": int(self.clock())}
        self._save_devices()
        self.log(f"paired {device_id} ({req['device_kind']} '{req['device_name']}')")
        return device_id

    def _pair_accept(self, device_id):
        info = self.devices[device_id]
        return p.sign({"device_id": device_id, "device_pubkey": info["pubkey"],
                       "device_name": info["name"]}, "PairAccept", self.key)

    def _heartbeat_refusal(self, msg):
        """Why a signed Heartbeat is refused (replayed seq, clock skew), or None."""
        if abs(msg["issued_at"] - self.clock()) > HEARTBEAT_SKEW:
            return "heartbeat out of time window"
        if msg["seq"] <= self.last_seq.get(msg["device"], -1):
            return "heartbeat replayed"
        return None

    # --- server ------------------------------------------------------------------------------
    async def start(self):
        self.server = await serve(self._handler, self.host, self.port, ssl=self.tls)
        self.port = self.server.sockets[0].getsockname()[1]

    async def stop(self):
        self.server.close()
        await self.server.wait_closed()

    async def _refuse(self, ws, reason):
        self.log(f"refused: {reason}")
        await ws.send(p.envelope("error", {"reason": reason[:200]}))
        await ws.close()

    async def _handler(self, ws):
        device = None
        announced = False
        try:
            async for text in ws:
                try:
                    kind, msg = p.parse_envelope(text)
                except p.ProtocolError as exc:
                    return await self._refuse(ws, str(exc))
                if kind == "pair_request" and device is None:
                    device = self._pair(msg)
                    if device is None:
                        return await self._refuse(ws, "pairing refused")
                    await ws.send(p.envelope("pair_accept", self._pair_accept(device)))
                    self.links[device] = ws
                elif kind == "heartbeat":
                    info = self.devices.get(msg["device"])
                    if (info is None or (device and msg["device"] != device)
                            or not p.verify(msg, "Heartbeat", info["pubkey"])):
                        return await self._refuse(ws, "heartbeat refused")
                    reason = self._heartbeat_refusal(msg)
                    if reason:
                        return await self._refuse(ws, reason)
                    device = msg["device"]
                    self.links[device] = ws
                    self.last_seq[device] = msg["seq"]
                    self.heartbeats[device] = msg
                    self.log(f"heartbeat {device}: battery {msg['battery']} preset "
                             f"{msg['preset']} kill {msg['kill']} app {msg['app_version']}")
                    if self.on_link and not announced:
                        announced = True
                        task = asyncio.create_task(self.on_link(device))
                        self._tasks.add(task)
                        task.add_done_callback(self._tasks.discard)
                elif kind == "action_result" and device is not None:
                    entry = self.pending.get(msg["id"])
                    if entry is None or entry[0] != device:
                        self.log(f"ignored result for unknown request {msg['id']}")
                        continue
                    del self.pending[msg["id"]]
                    ok = p.verify(msg, "ActionResult", self.devices[device]["pubkey"])
                    if not entry[1].done():
                        entry[1].set_result((msg, ok))
                else:
                    return await self._refuse(ws, f"unexpected {kind}")
        except ConnectionClosed:
            pass
        finally:
            if device and self.links.get(device) is ws:
                del self.links[device]

    # --- actions -----------------------------------------------------------------------------
    def build_request(self, device_id, tool, args):
        if tool not in guardian.TOOLS:
            raise ValueError(f"unknown tool {tool!r}; known: {', '.join(sorted(guardian.TOOLS))}")
        category = guardian.TOOLS[tool]
        now = int(self.clock())
        req = {"id": uuid.uuid4().hex, "device": device_id, "tool": tool, "args": args,
               "category": category, "tier": guardian.tier(category),
               "issued_at": now, "expires_at": now + p.MAX_LIFETIME}
        req = p.sign(req, "ActionRequest", self.key)
        p.validate(req, "ActionRequest")
        return req

    async def send(self, device_id, tool, args, timeout=p.MAX_LIFETIME + 10):
        """Send a signed ActionRequest; return (ActionResult, signature_ok)."""
        ws = self.links.get(device_id)
        if ws is None:
            raise LookupError(f"{device_id} is not connected")
        req = self.build_request(device_id, tool, args)
        future = asyncio.get_running_loop().create_future()
        self.pending[req["id"]] = (device_id, future)
        try:
            await ws.send(p.envelope("action_request", req))
            return await asyncio.wait_for(future, timeout)
        finally:
            self.pending.pop(req["id"], None)


# --- command line ------------------------------------------------------------------------------
def show_pairing(payload):
    text = json.dumps(payload, separators=(",", ":"))
    print(f"pairing payload (valid {PAIRING_SECONDS // 60} min):\n{text}", flush=True)
    try:
        import qrcode
    except ImportError:
        return
    qr = qrcode.QRCode(border=1)
    qr.add_data(text)
    qr.print_ascii(invert=True)


async def _send_and_print(hub, device_id, tool, args):
    preset = hub.heartbeats.get(device_id, {}).get("preset", guardian.DEFAULT_PRESET)
    try:
        hint = guardian.decide(guardian.TOOLS[tool], preset, args=args)
        print(f"reference policy ({preset}): {hint}; sending", flush=True)
        result, ok = await hub.send(device_id, tool, args)
    except (ValueError, LookupError, TimeoutError, ConnectionClosed) as exc:
        print(f"send failed: {exc!r}", flush=True)
        return
    if ok:
        print(json.dumps(result, indent=2, ensure_ascii=False), flush=True)
    else:
        print(f"signature failed on result {result['id']}: not trusted", flush=True)


async def command_loop(hub):
    loop = asyncio.get_running_loop()
    tasks = set()
    while line := await loop.run_in_executor(None, sys.stdin.readline):
        parts = line.strip().split(maxsplit=3)
        if not parts:
            continue
        if parts[0] in ("quit", "exit"):
            break
        if parts[0] == "pair":
            show_pairing(hub.new_pairing())
        elif parts[0] == "devices":
            for did, info in hub.devices.items():
                hb = hub.heartbeats.get(did, {})
                state = "online" if did in hub.links else "offline"
                print(f"{did}  {info['kind']}  {info['name']}  {state}  battery {hb.get('battery')}")
        elif parts[0] == "send" and len(parts) >= 3:
            try:
                args = json.loads(parts[3]) if len(parts) == 4 else {}
            except ValueError as exc:
                print(f"args are not JSON: {exc}")
                continue
            if not isinstance(args, dict):
                print("args must be a JSON object")
                continue
            task = asyncio.create_task(_send_and_print(hub, parts[1], parts[2], args))
            tasks.add(task)
            task.add_done_callback(tasks.discard)
        else:
            print("commands: send <device_id> <tool> <json-args> | pair | devices | quit")


def load_script(path):
    """Lines of `<tool> <json-args>`; blank lines and # comments skipped."""
    steps = []
    for line in Path(path).read_text().splitlines():
        if line.strip() and not line.lstrip().startswith("#"):
            tool, _, args = line.strip().partition(" ")
            steps.append((tool, json.loads(args or "{}")))
    return steps


def use_script(hub, steps):
    """Non-interactive mode (CI): write the pairing payload to <state-dir>/pairing.json; after each
    connection's first Heartbeat send every step and append one line per result to
    <state-dir>/results.jsonl: {device, tool, result, signature_ok}."""
    (hub.state_dir / "pairing.json").write_text(json.dumps(hub.new_pairing()))

    async def on_link(device_id):
        for tool, args in steps:
            try:
                result, ok = await hub.send(device_id, tool, args)
            except (LookupError, TimeoutError, ConnectionClosed) as exc:
                result, ok = {"error": repr(exc)}, False
            with open(hub.state_dir / "results.jsonl", "a") as out:
                out.write(json.dumps({"device": device_id, "tool": tool, "result": result,
                                      "signature_ok": ok}) + "\n")

    hub.on_link = on_link


def _is_loopback(host):
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return host == "localhost"


async def _run(args):
    tls = None
    if args.tls_cert:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(args.tls_cert, args.tls_key)
    hub = FakeHub(args.state_dir, args.host, args.port, tls=tls)
    await hub.start()
    print(f"fake hub listening on {hub.url}; state in {hub.state_dir}", flush=True)
    show_pairing(hub.new_pairing())
    try:
        if args.script:
            use_script(hub, load_script(args.script))
            await asyncio.Event().wait()  # runs until the process is stopped
        else:
            await command_loop(hub)
    finally:
        await hub.stop()


def main(argv=None):
    parser = argparse.ArgumentParser(description="Fake Aevora Hub for device testing.")
    parser.add_argument("--host", default="127.0.0.1", help="bind address (tailnet IP later)")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--state-dir", default=".scratch/fakehub")
    parser.add_argument("--tls-cert", help="certificate chain (PEM) to serve wss://")
    parser.add_argument("--tls-key", help="private key (PEM) for --tls-cert")
    parser.add_argument("--script", help="file of `<tool> <json-args>` lines to send to each "
                        "device after its first heartbeat; no stdin (see use_script)")
    args = parser.parse_args(argv)
    if bool(args.tls_cert) != bool(args.tls_key):
        parser.error("--tls-cert and --tls-key go together")
    if not args.tls_cert and not _is_loopback(args.host):
        parser.error("devices require wss:// off loopback; pass --tls-cert and --tls-key")
    asyncio.run(_run(args))


if __name__ == "__main__":
    main()
