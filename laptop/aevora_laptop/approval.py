"""Approval on the laptop: a KDE notification with Approve and Deny, and single-use grants.

The notification goes through the freedesktop Notifications API on the session bus (jeepney, pure
Python, installed in the adapter's venv). `notify-send --wait` was not used: it cannot close its
notification when the request expires (killing it leaves a live Approve button on screen), it
does not show which program sent the answer, and libnotify's tool is not guaranteed on the image.
Here the notification is closed at expiry, and only ActionInvoked signals from the notification
server's own bus name, for this notification's id, count.

Approve counts only while the graphical session is unlocked (logind LockedHint = no). No answer
by expiry is a denial. An approval yields a Grant bound to the request id, tool and canonical
args, used once. Nothing here logs the args (typed text, keys).
"""
import asyncio
import hashlib
import html
import logging
import os

from aevora_shared import protocol as p

log = logging.getLogger("aevora_laptop")

APPROVE, DENY = "approve", "deny"
LOGINCTL = "/usr/bin/loginctl"
BUSY = "another approval is waiting on the laptop"


def _digest(request_id, tool, args):
    return hashlib.sha256(p.canonical({"id": request_id, "tool": tool, "args": args})).hexdigest()


class Grant:
    """Permission to run one approved request, exactly as it was shown."""

    def __init__(self, request):
        self.request_id = request["id"]
        self.digest = _digest(request["id"], request["tool"], request["args"])


class Grants:
    def __init__(self):
        self._live = {}

    def issue(self, request):
        grant = Grant(request)
        self._live[grant.request_id] = grant
        return grant

    def consume(self, grant, request):
        """True once, for the request the grant was issued for, with the same tool and args."""
        if grant is None or self._live.get(grant.request_id) is not grant:
            return False
        if _digest(request["id"], request["tool"], request["args"]) != grant.digest:
            return False
        del self._live[grant.request_id]
        return True

    def clear(self):
        self._live.clear()


async def _loginctl(*args):
    try:
        proc = await asyncio.create_subprocess_exec(LOGINCTL, *args, stdout=asyncio.subprocess.PIPE,
                                                    stderr=asyncio.subprocess.DEVNULL)
    except OSError:
        return ""
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), 5)
    except TimeoutError:
        proc.kill()
        await proc.wait()
        return ""
    return out.decode("utf-8", "replace").strip() if proc.returncode == 0 else ""


async def session_locked():
    """True unless logind says the graphical session is unlocked. A systemd user service has no
    XDG_SESSION_ID of its own, so the user's display session is asked for then."""
    session = os.environ.get("XDG_SESSION_ID") or await _loginctl(
        "show-user", str(os.getuid()), "-p", "Display", "--value")
    if not session:
        return True
    return await _loginctl("show-session", session, "-p", "LockedHint", "--value") != "no"


class DesktopPrompter:
    """Shows one notification and returns APPROVE, DENY or None (closed, or no answer in time)."""

    NAME = "org.freedesktop.Notifications"
    PATH = "/org/freedesktop/Notifications"

    async def ask(self, title, body, timeout):
        from jeepney import DBusAddress, MatchRule, message_bus, new_method_call
        from jeepney.io.asyncio import Proxy, open_dbus_router

        server = DBusAddress(self.PATH, bus_name=self.NAME, interface=self.NAME)
        async with open_dbus_router(bus="SESSION") as router:
            bus = Proxy(message_bus, router)
            (owner,) = await bus.GetNameOwner(self.NAME)
            rules = [MatchRule(type="signal", sender=owner, interface=self.NAME, path=self.PATH,
                               member=member) for member in ("ActionInvoked", "NotificationClosed")]
            for rule in rules:
                await bus.AddMatch(rule)
            queue = asyncio.Queue()
            with router.filter(rules[0], queue=queue), router.filter(rules[1], queue=queue):
                hints = {"urgency": ("y", 2), "transient": ("b", True),
                         "desktop-entry": ("s", "aevora-hub-laptop")}
                reply = await router.send_and_get_reply(new_method_call(
                    server, "Notify", "susssasa{sv}i",
                    ("Aevora Hub", 0, "dialog-question", title, html.escape(body),
                     [APPROVE, "Approve", DENY, "Deny"], hints, int(timeout * 1000))))
                (nid,) = reply.body
                try:
                    return await asyncio.wait_for(self._answer(queue, nid), timeout)
                except TimeoutError:
                    return None
                finally:
                    await router.send(new_method_call(server, "CloseNotification", "u", (nid,)))

    @staticmethod
    async def _answer(queue, nid):
        from jeepney.low_level import HeaderFields

        while True:
            msg = await queue.get()
            if msg.body[0] != nid:
                continue
            if msg.header.fields.get(HeaderFields.member) == "ActionInvoked":
                return msg.body[1] if msg.body[1] in (APPROVE, DENY) else None
            return None  # closed or dismissed


class Approver:
    def __init__(self, prompter, locked=session_locked, clock=None):
        import time
        self.prompter, self.locked = prompter, locked
        self.clock = clock or time.time
        self.grants = Grants()
        self._busy = False

    async def ask(self, request, title, body):
        """(Grant, None) when Dele approved on the unlocked laptop, else (None, reason)."""
        if self._busy:
            return None, BUSY
        remaining = request["expires_at"] - self.clock()
        if remaining <= 0:
            return None, "the request expired before it could be shown"
        self._busy = True
        try:
            try:
                choice = await asyncio.wait_for(self.prompter.ask(title, body, remaining), remaining)
            except TimeoutError:
                choice = None
        finally:
            self._busy = False
        if choice is None:
            return None, "no answer on the laptop before the request expired"
        if choice != APPROVE:
            return None, "denied on the laptop"
        if await self.locked():
            return None, "approved while the laptop was locked"
        return self.grants.issue(request), None
