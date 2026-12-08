"""Laptop approvals and gates: Guardian, the approval notification, the lock, single-use grants."""
import json
import logging

from aevora_shared import guardian
from aevora_shared import protocol as p
from aevora_laptop import store
from aevora_laptop.adapter import INPUT_OFF, SENSITIVE_OPEN, Laptop
from aevora_laptop.agent import INPUT_TOOLS, OFF_REASON, TOOLS
from aevora_laptop.approval import DENY

from laptop_fakes import FakeAgent, approver, paths_in, signed_request

DEVICE = "dev-laptop-test"


def make_laptop(tmp_path, *, agent=None, answer="approve", locked=False, input_tools=False,
                preset="assistant"):
    paths = paths_in(tmp_path)
    hub_key = p.generate_key()
    store.save_pairing(paths, "ws://127.0.0.1:1", p.public_b64(hub_key), DEVICE)
    config = store.Config(preset=preset, input_tools=input_tools)
    laptop = Laptop(paths, config, agent=agent or FakeAgent(), approver=approver(answer, locked))
    return laptop, hub_key


def check(laptop, result, status, reason=None):
    assert p.verify(result, "ActionResult", p.public_b64(laptop.key))
    assert result["status"] == status, result
    if reason is not None:
        assert result["result"]["reason"] == reason


def test_laptop_tools_are_in_the_taxonomy_with_existing_categories():
    expected = {"screenshot": "read_device", "list_windows": "read_device", "focus_window": "open",
                "click": "tap", "type_text": "type_text", "press_keys": "type_text"}
    assert {t: guardian.TOOLS[t] for t in TOOLS} == expected
    assert set(expected.values()) <= set(guardian.CATEGORIES)
    assert INPUT_TOOLS == {"click", "type_text", "press_keys"}


async def test_approved_while_unlocked_executes_once(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent)
    issued, ask = [], laptop.approver.ask

    async def spy(*args):
        grant, why = await ask(*args)
        issued.append(grant)
        return grant, why

    laptop.approver.ask = spy
    req = signed_request(hub_key, DEVICE, "focus_window", {"id": "{01234567-89ab-cdef-0123-456789abcdef}"})
    check(laptop, await laptop.answer(req), "done")
    assert agent.calls == [("focus_window", req["args"])]
    assert laptop.approver.prompter.shown  # the notification was shown
    # The grant was used: the same request cannot run on it again.
    check(laptop, await laptop.execute(req, guardian.ASK_FIRST, issued[0]), "blocked",
          "the approval does not match this request")
    assert len(agent.calls) == 1


async def test_approved_while_locked_is_not_executed(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent, locked=True)
    req = signed_request(hub_key, DEVICE, "screenshot", {})
    check(laptop, await laptop.answer(req), "denied", "approved while the laptop was locked")
    assert agent.calls == []


async def test_no_answer_by_expiry_is_denied(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent, answer=None)
    req = signed_request(hub_key, DEVICE, "list_windows", {}, lifetime=1)
    check(laptop, await laptop.answer(req), "denied",
          "no answer on the laptop before the request expired")
    assert agent.calls == []


async def test_deny_is_denied(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent, answer=DENY)
    check(laptop, await laptop.answer(signed_request(hub_key, DEVICE, "screenshot", {})),
          "denied", "denied on the laptop")
    assert agent.calls == []


async def test_grant_for_other_args_is_refused(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent, input_tools=True)
    req = signed_request(hub_key, DEVICE, "click", {"x": 10, "y": 20})
    grant, why = await laptop.approver.ask(req, "t", "b")
    assert grant is not None and why is None
    changed = dict(req, args={"x": 900, "y": 20})
    check(laptop, await laptop.execute(changed, guardian.ASK_FIRST, grant), "blocked",
          "the approval does not match this request")
    assert agent.calls == []
    check(laptop, await laptop.execute(req, guardian.ASK_FIRST, grant), "done")
    assert agent.calls == [("click", {"x": 10, "y": 20})]


async def test_input_tools_are_off_by_default(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent)
    for tool, args in (("click", {"x": 1, "y": 1}), ("type_text", {"text": "hi"}),
                       ("press_keys", {"keys": "ctrl+s"})):
        check(laptop, await laptop.answer(signed_request(hub_key, DEVICE, tool, args)),
              "blocked", INPUT_OFF)
    assert agent.calls == [] and laptop.approver.prompter.shown == []


async def test_sensitive_window_open_blocks_before_asking(tmp_path):
    agent = FakeAgent(windows=[{"app": "org.keepassxc.KeePassXC", "title": "KeePassXC",
                                "minimized": False}])
    laptop, hub_key = make_laptop(tmp_path, agent=agent)
    check(laptop, await laptop.answer(signed_request(hub_key, DEVICE, "screenshot", {})),
          "blocked", SENSITIVE_OPEN)
    assert agent.calls == [] and laptop.approver.prompter.shown == []


async def test_agent_off_is_an_error_before_asking(tmp_path):
    laptop, hub_key = make_laptop(tmp_path, agent=FakeAgent(on=False))
    check(laptop, await laptop.answer(signed_request(hub_key, DEVICE, "screenshot", {})),
          "error", OFF_REASON)
    assert laptop.approver.prompter.shown == []


async def test_typed_text_never_reaches_the_log(tmp_path, caplog):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent, input_tools=True)
    text = "meet at the depot at nine"
    with caplog.at_level(logging.DEBUG):
        result = await laptop.answer(signed_request(hub_key, DEVICE, "type_text", {"text": text}))
    check(laptop, result, "done")
    assert agent.calls == [("type_text", {"text": text})]
    assert caplog.records and text not in caplog.text


async def test_forged_and_replayed_requests_are_dropped(tmp_path):
    agent = FakeAgent()
    laptop, hub_key = make_laptop(tmp_path, agent=agent)
    forged = signed_request(p.generate_key(), DEVICE, "screenshot", {})
    assert await laptop.answer(forged) is None
    req = signed_request(hub_key, DEVICE, "screenshot", {})
    check(laptop, await laptop.answer(req), "done")
    assert await laptop.answer(req) is None  # replayed
    assert len(agent.calls) == 1


async def test_request_from_before_link_start_is_blocked(tmp_path):
    laptop, hub_key = make_laptop(tmp_path)
    old = signed_request(hub_key, DEVICE, "screenshot", {})
    laptop.guard = p.ReplayGuard(link_started_at=old["issued_at"] + 30)
    check(laptop, await laptop.answer(old), "blocked", "before_link_start")


def test_advanced_presets_need_the_advanced_setting():
    assert store.Config(preset="operator").effective_preset == "assistant"
    assert store.Config(preset="operator", advanced=True).effective_preset == "operator"
    assert store.Config(preset="nonsense").effective_preset == guardian.DEFAULT_PRESET


async def test_list_windows_hides_secret_looking_titles(tmp_path):
    windows = [{"id": "{1}", "app": "org.kde.konsole", "title": "notes - Konsole"},
               {"id": "{2}", "app": "firefox", "title": "Your one-time code is 482913"},
               {"id": "{3}", "app": "kate", "title": "password: hunter2-secret"}]

    class WindowAgent(FakeAgent):
        async def call(self, tool, args, timeout):
            self.calls.append((tool, args))
            return [{"type": "text", "text": json.dumps(windows)}]

    laptop, hub_key = make_laptop(tmp_path, agent=WindowAgent(), preset="trusted")
    req = signed_request(hub_key, DEVICE, "list_windows", {})
    result = await laptop.answer(req)
    check(laptop, result, "done")
    shown = json.loads(result["result"]["content"][0]["text"])
    assert [w["title"] for w in shown] == ["notes - Konsole", "[hidden]", "[hidden]"]
    assert "482913" not in json.dumps(result) and "hunter2" not in json.dumps(result)
