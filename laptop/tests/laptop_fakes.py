"""Shared stand-ins for the laptop adapter tests."""
import asyncio
import time

from aevora_shared import guardian
from aevora_shared import protocol as p
from aevora_laptop import store
from aevora_laptop.agent import OFF_REASON, AgentOff
from aevora_laptop.approval import APPROVE, Approver


class FakeAgent:
    """In-process Agent: records the tools it ran (list_windows checks are not counted)."""

    def __init__(self, windows=(), on=True):
        self.window_list, self.on, self.calls = list(windows), on, []

    async def windows(self, timeout):
        if not self.on:
            raise AgentOff(OFF_REASON)
        return self.window_list

    async def call(self, tool, args, timeout):
        if not self.on:
            raise AgentOff(OFF_REASON)
        self.calls.append((tool, args))
        return [{"type": "text", "text": f"{tool} done"}]


class FakePrompter:
    """Answers every notification with `answer`; answer=None never answers (waits forever)."""

    def __init__(self, answer=APPROVE):
        self.answer, self.shown = answer, []

    async def ask(self, title, body, timeout):
        self.shown.append(body)
        if self.answer is None:
            await asyncio.Event().wait()
        return self.answer


def approver(answer=APPROVE, locked=False):
    async def is_locked():
        return locked
    return Approver(FakePrompter(answer), locked=is_locked)


def paths_in(tmp_path):
    paths = store.Paths(tmp_path / "data", tmp_path / "config")
    paths.ensure()
    return paths


def signed_request(hub_key, device_id, tool, args, *, lifetime=p.MAX_LIFETIME, rid=None):
    now = int(time.time())
    category = guardian.TOOLS[tool]
    req = {"id": rid or f"req-{tool}-{time.monotonic_ns()}", "device": device_id, "tool": tool,
           "args": args, "category": category, "tier": guardian.tier(category),
           "issued_at": now, "expires_at": now + lifetime}
    return p.sign(req, "ActionRequest", hub_key)
