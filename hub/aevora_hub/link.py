"""Device link: the WebSocket server devices dial out to (loopback; Tailscale serve publishes it).

Pairing uses one-time codes from `aevora-hub pair` in the Hub host's shell (pairing.py), each
bound to the name the owner chose (phone, tablet, laptop); this socket only redeems them. A Heartbeat is accepted only when signed by the paired key, within 60 s of the
Hub clock, and with a seq above the last accepted one (persisted, so this holds across restarts).
send_request signs an ActionRequest with the Hub key, waits until the request expires, and
trusts the ActionResult only if the device's signature verifies.
"""
import asyncio
import secrets
import time
import uuid
from pathlib import Path

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

from aevora_shared import guardian
from aevora_shared import protocol as p

from . import pairing
from .config import LOOPBACK

HEARTBEAT_SKEW = p.MAX_FUTURE_SKEW  # seconds a Heartbeat's issued_at may differ from the Hub clock
MAX_FRAME = 16 * 1024 * 1024        # screenshots and files come back as one frame


class LinkError(Exception):
    """A request that did not get a trusted answer; str() is the message for Claude."""


class DeviceUnknown(LinkError):
    pass


class DeviceOffline(LinkError):
    pass


class DeviceTimeout(LinkError):
    pass


class UntrustedResult(LinkError):
    pass


def _duration(seconds):
    if seconds % 60 == 0:
        n = seconds // 60
        return f"{n} minute{'s' if n != 1 else ''}"
    return f"{seconds} second{'s' if seconds != 1 else ''}"


class Link:
    def __init__(self, devices, key, audit, *, device_url="", port=0, clock=time.time,
                 lifetime=p.MAX_LIFETIME):
        self.devices, self.key, self.audit = devices, key, audit
        self.state_dir = Path(devices.path).parent
        self.device_url, self.port, self.clock, self.lifetime = device_url, port, clock, lifetime
        self.links = {}    # name -> websocket
        self.pending = {}  # request id -> (name, websocket, Future)
        self.on_handoff_reply = None  # (name, HandoffReply) -> None; set by the Hub
        self.on_disconnect = None     # name -> None, when a device's current link drops
        self.server = None

    # --- server ------------------------------------------------------------------------------
    async def start(self):
        # origins=[None]: devices send no Origin header; a browser always does, so a web page
        # cannot open this socket from the Hub host (cross-site WebSocket hijacking).
        self.server = await serve(self._handler, LOOPBACK, self.port, origins=[None],
                                  max_size=MAX_FRAME)
        self.port = self.server.sockets[0].getsockname()[1]

    async def stop(self):
        self.server.close()
        await self.server.wait_closed()

    def online(self, name):
        return name in self.links

    # --- pairing -----------------------------------------------------------------------------
    def _pair(self, req):
        """The name the device is now paired under, or None."""
        if not p.verify(req, "PairRequest", req["device_pubkey"]):
            return None
        entry = pairing.take(self.state_dir, req["pairing_code"], self.clock)  # single use
        if entry is None:
            return None
        name = entry["name"]
        if entry["kind"] and req["device_kind"] != entry["kind"]:
            self.audit.log("pair", device=name, status="refused", reason="wrong_kind")
            return None
        replaced = self.devices.get(name) is not None
        if replaced and not entry["replace"]:
            self.audit.log("pair", device=name, status="refused", reason="name_taken")
            return None
        device_id = f"dev-{secrets.token_hex(8)}"
        self.devices.add(name, device_id, req["device_kind"], req["device_name"],
                         req["device_pubkey"], int(self.clock()))
        self.audit.log("pair", device=name, status="done", reason="replaced" if replaced else None)
        return name

    def _pair_accept(self, name):
        entry = self.devices.get(name)
        return p.sign({"device_id": entry["device_id"], "device_pubkey": entry["pubkey"],
                       "device_name": entry["label"]}, "PairAccept", self.key)

    def _heartbeat_name(self, msg, current):
        """The device name a Heartbeat is accepted for, or (None, reason)."""
        name = self.devices.name_of(msg["device"])
        entry = name and self.devices.get(name)
        if not entry or (current and name != current):
            return None, "heartbeat refused"
        if not p.verify(msg, "Heartbeat", entry["pubkey"]):
            return None, "heartbeat refused"
        if abs(msg["issued_at"] - self.clock()) > HEARTBEAT_SKEW:
            return None, "heartbeat out of time window"
        if msg["seq"] <= entry["last_seq"]:
            return None, "heartbeat replayed"
        return name, None

    # --- connection --------------------------------------------------------------------------
    async def _refuse(self, ws, reason):
        await ws.send(p.envelope("error", {"reason": reason[:200]}))
        await ws.close()

    async def _handler(self, ws):
        name = None
        try:
            async for text in ws:
                try:
                    kind, msg = p.parse_envelope(text)
                except p.ProtocolError as exc:
                    return await self._refuse(ws, str(exc))
                if kind == "pair_request" and name is None:
                    name = self._pair(msg)
                    if name is None:
                        return await self._refuse(ws, "pairing refused")
                    await ws.send(p.envelope("pair_accept", self._pair_accept(name)))
                    self._attach(name, ws)
                elif kind == "heartbeat":
                    accepted, reason = self._heartbeat_name(msg, name)
                    if accepted is None:
                        return await self._refuse(ws, reason)
                    name = accepted
                    self.devices.record_heartbeat(name, msg, int(self.clock()))
                    self._attach(name, ws)
                elif kind == "action_result" and name is not None:
                    self._result(name, ws, msg)
                elif kind == "handoff_reply" and name is not None and self.on_handoff_reply:
                    self.on_handoff_reply(name, msg)
                else:
                    return await self._refuse(ws, f"unexpected {kind}")
        except ConnectionClosed:
            pass
        finally:
            if name and self.links.get(name) is ws:
                del self.links[name]
                if self.on_disconnect:
                    self.on_disconnect(name)
            self._fail_pending(ws, DeviceOffline(f"The {name} disconnected before answering. "
                                                 "Do not retry unless the user asks."))

    def _attach(self, name, ws):
        old = self.links.get(name)
        self.links[name] = ws
        if old is not None and old is not ws:
            self._fail_pending(old, DeviceOffline(f"The {name} reconnected before answering."))

    def _fail_pending(self, ws, error):
        for rid, (_, sock, future) in list(self.pending.items()):
            if sock is ws and not future.done():
                future.set_exception(error)

    def _result(self, name, ws, msg):
        entry = self.pending.get(msg["id"])
        if entry is None or entry[0] != name or entry[1] is not ws or entry[2].done():
            return  # unknown, late or someone else's: ignored
        future = entry[2]
        if not p.verify(msg, "ActionResult", self.devices.get(name)["pubkey"]):
            future.set_exception(UntrustedResult(
                f"The answer from the {name} failed its signature check and was discarded."))
            return
        future.set_result(msg)

    # --- requests ----------------------------------------------------------------------------
    def build_request(self, name, tool, args):
        entry = self.devices.get(name)
        category = guardian.TOOLS[tool]
        now = int(self.clock())
        req = {"id": uuid.uuid4().hex, "device": entry["device_id"], "tool": tool, "args": args,
               "category": category, "tier": guardian.tier(category), "issued_at": now,
               "expires_at": now + self.lifetime}
        req = p.sign(req, "ActionRequest", self.key)
        p.validate(req, "ActionRequest")
        return req

    async def send_request(self, name, tool, args):
        """Send one signed ActionRequest to `name`; return its verified ActionResult."""
        if self.devices.get(name) is None:
            raise DeviceUnknown(f"No device is paired as {name!r}.")
        ws = self.links.get(name)
        if ws is None:
            raise DeviceOffline(f"The {name} is offline (not connected to the Hub).")
        req = self.build_request(name, tool, args)
        future = asyncio.get_running_loop().create_future()
        self.pending[req["id"]] = (name, ws, future)
        try:
            try:
                await ws.send(p.envelope("action_request", req))
            except ConnectionClosed:
                raise DeviceOffline(f"The {name} disconnected before the request was sent.") from None
            wait = max(0.0, req["expires_at"] - self.clock())
            try:
                return await asyncio.wait_for(future, wait)
            except TimeoutError:
                raise DeviceTimeout(
                    f"No answer on the {name} within {_duration(self.lifetime)}; the request "
                    "has expired and was not carried out. Do not retry unless the user asks."
                ) from None
        finally:
            self.pending.pop(req["id"], None)
