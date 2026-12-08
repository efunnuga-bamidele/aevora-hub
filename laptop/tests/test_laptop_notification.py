"""DesktopPrompter against a private session bus (dbus-daemon, unix socket) with a stand-in
freedesktop notification server. Skipped where dbus-daemon or jeepney is missing."""
import asyncio
import shutil
import subprocess
import threading

import pytest

jeepney = pytest.importorskip("jeepney")
from jeepney import DBusAddress, MessageType, new_method_return, new_signal  # noqa: E402
from jeepney.io.blocking import Proxy, open_dbus_connection  # noqa: E402
from jeepney.low_level import HeaderFields  # noqa: E402
from jeepney.bus_messages import message_bus  # noqa: E402

from aevora_laptop.approval import APPROVE, DENY, DesktopPrompter  # noqa: E402

NAME, PATH = DesktopPrompter.NAME, DesktopPrompter.PATH
pytestmark = pytest.mark.skipif(shutil.which("dbus-daemon") is None, reason="no dbus-daemon")


@pytest.fixture
def bus(monkeypatch):
    daemon = subprocess.Popen(["dbus-daemon", "--session", "--nofork", "--print-address"],
                              stdout=subprocess.PIPE, text=True)
    address = daemon.stdout.readline().strip()
    monkeypatch.setenv("DBUS_SESSION_BUS_ADDRESS", address)
    yield address
    daemon.terminate()
    daemon.wait(5)


class NotificationServer(threading.Thread):
    """Answers Notify with id 7, then sends ActionInvoked(7, answer) unless answer is None."""

    def __init__(self, answer):
        super().__init__(daemon=True)
        self.answer, self.closed, self.ready = answer, [], threading.Event()
        self.conn = open_dbus_connection(bus="SESSION")
        Proxy(message_bus, self.conn).RequestName(NAME)
        self.ready.set()

    def run(self):
        signals = DBusAddress(PATH, interface=NAME)
        while True:
            try:
                msg = self.conn.receive()
            except Exception:
                return
            if msg.header.message_type != MessageType.method_call:
                continue
            member = msg.header.fields.get(HeaderFields.member)
            if member == "Notify":
                self.conn.send(new_method_return(msg, "u", (7,)))
                if self.answer is not None:
                    self.conn.send(new_signal(signals, "ActionInvoked", "us", (99, APPROVE)))  # not ours
                    self.conn.send(new_signal(signals, "ActionInvoked", "us", (7, self.answer)))
            elif member == "CloseNotification":
                self.closed.append(msg.body[0])
                self.conn.send(new_method_return(msg))


@pytest.mark.parametrize("answer", [APPROVE, DENY])
async def test_answer_comes_from_the_notification(bus, answer):
    server = NotificationServer(answer)
    server.start()
    assert await DesktopPrompter().ask("title", "body", 5) == answer
    await asyncio.sleep(0.2)
    assert server.closed == [7]
    server.conn.close()


async def test_no_answer_closes_the_notification(bus):
    server = NotificationServer(None)
    server.start()
    assert await DesktopPrompter().ask("title", "body", 0.5) is None
    await asyncio.sleep(0.2)
    assert server.closed == [7]
    server.conn.close()
