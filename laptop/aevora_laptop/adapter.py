"""The laptop's side of the Hub link: pairing, heartbeats, and answering ActionRequests.

The laptop dials out to the Hub (wss over the tailnet), like the phone; the Hub never connects
in. Every ActionRequest is checked in the order the Android agent uses: Hub signature, this
device, replay guard (lifetime, future, expired, link start, replayed), tool and category,
Guardian with the laptop's preset, then the laptop's own gates (kill switch, Agent on, no
banking/password window open), an approval notification when Guardian asks, and the gates again
right before the Agent runs the tool. The log holds request ids, tools and statuses only.
"""
import asyncio
import json
import logging
import time
from pathlib import Path

from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidHandshake

from aevora_shared import guardian
from aevora_shared import protocol as p

from . import VERSION, store
from .agent import INPUT_TOOLS, OFF_REASON, TOOLS, AgentClient, AgentError, AgentOff
from .approval import Approver, DesktopPrompter

log = logging.getLogger("aevora_laptop")

HEARTBEAT_SECONDS = 30
KILL_POLL_SECONDS = 1.0
WINDOW_CHECK_SECONDS = 10
POWER_SUPPLY = Path("/sys/class/power_supply")

INPUT_OFF = ("input tools are off on the laptop: they wait on the owner's ydotool decision "
             "(input_tools in config.toml)")
SENSITIVE_OPEN = "a banking, wallet, password or authenticator app is open on the laptop"
SWITCHED_OFF = "the laptop link is switched off (aevora-laptop off)"


class PairingError(Exception):
    pass


def battery_percent(root=POWER_SUPPLY):
    """Charge of the first battery under /sys/class/power_supply, or None (no battery)."""
    try:
        supplies = sorted(root.iterdir())
    except OSError:
        return None
    for supply in supplies:
        try:
            if (supply / "type").read_text().strip() != "Battery":
                continue
            return max(0, min(100, int((supply / "capacity").read_text().strip())))
        except (OSError, ValueError):
            continue
    return None


HIDDEN = "[hidden]"


def hide_secret_titles(content):
    """list_windows content with every window title that looks secret (on its own, or read with
    the app name) replaced by "[hidden]", as the Android Agent does for screen and notification
    text. Content that is not a window list is returned unchanged."""
    out = []
    for item in content:
        if item.get("type") == "text":
            try:
                windows = json.loads(item["text"])
            except (KeyError, TypeError, ValueError):
                windows = None
            if isinstance(windows, list) and all(isinstance(w, dict) for w in windows):
                for w in windows:
                    title, app = str(w.get("title", "")), str(w.get("app", ""))
                    if guardian.looks_secret(title) or guardian.looks_secret_joined(app, title):
                        w["title"] = HIDDEN
                item = {**item, "text": json.dumps(windows)}
        out.append(item)
    return out


def describe(tool, args):
    """The notification text: what will happen, exactly (shown on the laptop only, never logged)."""
    if tool == "screenshot":
        return "Take a screenshot of the whole screen (KDE asks again before it is taken)."
    if tool == "list_windows":
        return "List the open windows: titles, apps, positions."
    if tool == "focus_window":
        return f"Bring window {args.get('id')} to the front."
    if tool == "click":
        double = " double" if args.get("double") else ""
        return f"{args.get('button', 'left')}{double} click at {args.get('x')},{args.get('y')}."
    if tool == "type_text":
        return f"Type this text into the window in front:\n{args.get('text')}"
    if tool == "press_keys":
        return f"Press these keys: {args.get('keys')}"
    return tool


async def pair(paths, config, payload_text):
    """Pair with the Hub from the pasted pairing payload; returns the device id."""
    try:
        payload = json.loads(payload_text)
        p.validate(payload, "PairingPayload")
    except (ValueError, p.ProtocolError) as exc:
        raise PairingError("that is not a pairing payload from the Hub host (aevora-hub pair)") from exc
    if payload["expires_at"] <= time.time():
        raise PairingError("the pairing code has expired: run aevora-hub pair on the Hub host for a new one")
    key = store.load_or_create_key(paths)
    mine = p.public_b64(key)
    req = p.sign({"device_name": config.device_name, "device_kind": "laptop",
                  "device_pubkey": mine, "pairing_code": payload["pairing_code"]},
                 "PairRequest", key)
    async with connect(payload["hub_url"], open_timeout=20) as ws:
        await ws.send(p.envelope("pair_request", req))
        kind, msg = p.parse_envelope(await asyncio.wait_for(ws.recv(), 20))
    if (kind != "pair_accept" or not p.verify(msg, "PairAccept", payload["hub_pubkey"])
            or msg["device_pubkey"] != mine):
        raise PairingError("the Hub refused pairing (or its answer did not check out)")
    store.save_pairing(paths, payload["hub_url"], payload["hub_pubkey"], msg["device_id"])
    return msg["device_id"]


class Laptop:
    def __init__(self, paths, config, *, agent=None, approver=None, clock=time.time,
                 heartbeat_seconds=HEARTBEAT_SECONDS, kill_poll=KILL_POLL_SECONDS,
                 battery=battery_percent):
        self.paths, self.config, self.clock = paths, config, clock
        self.key = store.load_or_create_key(paths)
        self.pairing = store.load_pairing(paths)
        self.agent = agent or AgentClient(config.agent_command)
        self.approver = approver or Approver(DesktopPrompter(), clock=clock)
        self.heartbeat_seconds, self.kill_poll, self.battery = heartbeat_seconds, kill_poll, battery
        self.guard = p.ReplayGuard(clock=clock, link_started_at=int(clock()))

    @property
    def preset(self):
        return self.config.effective_preset

    # --- results -----------------------------------------------------------------------------
    def _finish(self, req, decision, status, body):
        log.info("request %s tool=%s decision=%s status=%s", req["id"], req["tool"], decision, status)
        return p.sign({"id": req["id"], "status": status, "result": body,
                       "audit_ref": f"laptop-{req['id']}"}, "ActionResult", self.key)

    def _refuse(self, req, decision, status, reason):
        return self._finish(req, decision, status, {"reason": reason})

    # --- requests ----------------------------------------------------------------------------
    async def answer(self, msg):
        """The signed ActionResult for one ActionRequest, or None when it is dropped unanswered."""
        if not self.pairing or not p.verify(msg, "ActionRequest", self.pairing["hub_pubkey"]):
            log.warning("dropped action request: hub signature does not verify")
            return None
        if msg["device"] != self.pairing["device_id"]:
            log.warning("dropped action request for another device")
            return None
        try:
            self.guard.accept(msg)
        except p.ReplayError as exc:
            if exc.reason == "replayed":
                log.warning("dropped replayed action request %s", msg["id"])
                return None
            status = "expired" if exc.reason == "expired" else "blocked"
            return self._refuse(msg, "none", status, exc.reason)
        tool = msg["tool"]
        category = guardian.TOOLS.get(tool)
        if category is None:
            return self._refuse(msg, "none", "blocked", "unknown tool")
        if category != msg["category"]:
            return self._refuse(msg, "none", "blocked", "category does not match the tool")
        decision = guardian.decide(category, self.preset, args=msg["args"], tool=tool)
        if decision == guardian.BLOCK:
            return self._refuse(msg, decision, "blocked", "blocked by the device guardian")
        if tool not in TOOLS:
            return self._refuse(msg, decision, "blocked", "not available on the laptop")
        if tool in INPUT_TOOLS and not self.config.input_tools:
            return self._refuse(msg, decision, "blocked", INPUT_OFF)
        refused = await self._gate(msg, decision)
        if refused:
            return refused
        grant = None
        if decision == guardian.ASK_FIRST:
            grant, why = await self.approver.ask(msg, "Aevora Hub: approve on this laptop?",
                                                 describe(tool, msg["args"]))
            if grant is None:
                return self._refuse(msg, decision, "denied", why)
        return await self.execute(msg, decision, grant)

    async def _gate(self, req, decision):
        """A refusal (signed result) from the kill switch, the Agent being off, or a sensitive
        window open; checked before any approval and again right before the tool runs."""
        if store.is_off(self.paths):
            return self._refuse(req, decision, "denied", SWITCHED_OFF)
        try:
            windows = await self.agent.windows(WINDOW_CHECK_SECONDS)
        except AgentOff:
            return self._refuse(req, decision, "error", OFF_REASON)
        except Exception:  # KWin did not answer: the windows are unknown, so nothing runs
            return self._refuse(req, decision, "blocked", "could not check the open windows on the laptop")
        for window in windows:
            if not window.get("minimized") and guardian.is_sensitive_app(
                    str(window.get("app", "")), str(window.get("title", ""))):
                return self._refuse(req, decision, "blocked", SENSITIVE_OPEN)
        return None

    async def execute(self, req, decision, grant):
        """Run one request through the Agent; an asked-for request needs its own unused grant."""
        if decision == guardian.ASK_FIRST and not self.approver.grants.consume(grant, req):
            return self._refuse(req, decision, "blocked", "the approval does not match this request")
        refused = await self._gate(req, decision)
        if refused:
            return refused
        remaining = req["expires_at"] - self.clock()
        if remaining <= 0:
            return self._refuse(req, decision, "expired", "expired")
        try:
            content = await self.agent.call(req["tool"], req["args"], remaining)
        except AgentOff:
            return self._refuse(req, decision, "error", OFF_REASON)
        except AgentError as exc:
            return self._refuse(req, decision, "error", str(exc))
        except Exception:
            return self._refuse(req, decision, "error", "the Aevora Agent did not answer in time")
        if req["tool"] == "list_windows":
            content = hide_secret_titles(content)
        return self._finish(req, decision, "done", {"content": content})

    # --- link --------------------------------------------------------------------------------
    async def _heartbeat(self, ws):
        hb = p.sign({"device": self.pairing["device_id"], "issued_at": int(self.clock()),
                     "seq": store.next_seq(self.paths), "battery": self.battery(),
                     "preset": self.preset, "kill": False, "app_version": VERSION},
                    "Heartbeat", self.key)
        await ws.send(p.envelope("heartbeat", hb))

    async def _beat(self, ws):
        while True:
            await asyncio.sleep(self.heartbeat_seconds)
            await self._heartbeat(ws)

    async def _watch_kill(self, ws):
        while not store.is_off(self.paths):
            await asyncio.sleep(self.kill_poll)
        log.info("switched off: closing the link")
        await ws.close()

    async def _reply(self, ws, msg):
        result = await self.answer(msg)
        if result is not None:
            try:
                await ws.send(p.envelope("action_result", result))
            except ConnectionClosed:
                pass

    async def session(self, ws):
        """One connection: identify with a Heartbeat, then answer requests until it closes."""
        self.guard = p.ReplayGuard(clock=self.clock, link_started_at=int(self.clock()))
        await self._heartbeat(ws)
        tasks = {asyncio.create_task(self._beat(ws)), asyncio.create_task(self._watch_kill(ws))}
        try:
            async for text in ws:
                try:
                    kind, msg = p.parse_envelope(text)
                except p.ProtocolError:
                    log.warning("dropped a frame that is not protocol v1")
                    continue
                if kind == "error":
                    log.warning("the Hub closed the link: %s", msg["reason"])
                    return
                if kind == "action_request":
                    task = asyncio.create_task(self._reply(ws, msg))
                    tasks.add(task)
                    task.add_done_callback(tasks.discard)
        except ConnectionClosed:
            pass
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            self.approver.grants.clear()

    async def run(self):
        """Stay linked to the Hub until cancelled; while switched off, do not connect at all."""
        if not self.pairing:
            raise PairingError("not paired: run `aevora-laptop pair` first")
        delay = 1
        while True:
            if store.is_off(self.paths):
                await asyncio.sleep(self.kill_poll)
                continue
            try:
                async with connect(self.pairing["hub_url"], open_timeout=20) as ws:
                    delay = 1
                    await self.session(ws)
            except (OSError, InvalidHandshake, ConnectionClosed, TimeoutError) as exc:
                log.warning("link to the Hub failed: %s", type(exc).__name__)
            if not store.is_off(self.paths):
                await asyncio.sleep(delay)
                delay = min(delay * 2, 60)
