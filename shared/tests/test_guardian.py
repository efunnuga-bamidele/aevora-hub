import re

import pytest

from aevora_shared import guardian as g

# Frozen copy of ECHO's guardian.py (TIERS and Preset.decide), so drift in either file fails here
# even where the ECHO checkout is absent. tools/sync_taxonomy.py checks the live file.
ECHO_TIERS = {
    "compute": 0,
    "read_memory": 1, "open": 1, "draft": 1,
    "create_event": 2, "write_memory": 2, "run_routine": 2, "web": 2,
    "tap": 3, "type_text": 3, "send": 3, "post": 3, "share": 3, "call": 3,
    "change_setting": 4, "install": 4, "location_share": 4, "delete": 4,
    "purchase": 5,
}
PRESET_IDS = ["conversation", "observer", "assistant", "operator", "autopilot"]
RANK = {"allow": 0, "ask_first": 1, "block": 2}


def echo_decide(preset, category):
    tier = ECHO_TIERS[category]
    if preset == "conversation":
        return "allow" if tier == 0 else "block"
    if preset == "observer":
        if tier == 0:
            return "allow"
        return "ask_first" if category == "read_memory" else "block"
    if preset == "operator":
        if tier <= 1 or category in ("tap", "type_text"):
            return "allow"
        return "ask_first"
    if preset == "autopilot":
        return "allow" if tier <= 2 else "ask_first"
    return "allow" if tier == 0 else "ask_first"


PERMISSIVE = {"id": "permissive", "rule": {"allow_max_tier": 5, "allow": [], "ask": [],
                                           "otherwise": "allow"}}


@pytest.fixture
def permissive(monkeypatch):
    """A preset that would allow everything: floors must still hold."""
    monkeypatch.setitem(g.PRESETS, "permissive", PERMISSIVE)
    return "permissive"


def test_original_categories_and_tiers_match_echo():
    echo = {c["id"]: c["tier"] for c in g.TAXONOMY["categories"] if c["origin"] == "echo"}
    assert echo == ECHO_TIERS


def test_hub_categories():
    hub = {c["name"]: c["tier"] for c in g.TAXONOMY["categories"] if c["origin"] == "hub"}
    assert hub == {"READ_DEVICE": 1, "FILE_WRITE": 2, "AI_HANDOFF": 3}


def test_presets_and_default():
    assert list(g.PRESETS) == PRESET_IDS
    assert g.DEFAULT_PRESET == "assistant"


@pytest.mark.parametrize("preset", PRESET_IDS)
@pytest.mark.parametrize("category", sorted(ECHO_TIERS))
def test_preset_rule_matches_echo(preset, category):
    assert g.preset_decision(category, preset) == echo_decide(preset, category)


@pytest.mark.parametrize("preset", PRESET_IDS)
@pytest.mark.parametrize("category", sorted(ECHO_TIERS))
def test_floors_only_tighten(preset, category):
    assert RANK[g.decide(category, preset)] >= RANK[echo_decide(preset, category)]


@pytest.mark.parametrize("preset", PRESET_IDS + ["permissive"])
@pytest.mark.parametrize("category", ["purchase", "change_setting", "install"])
def test_always_blocked(permissive, preset, category):
    assert g.decide(category, preset) == "block"


@pytest.mark.parametrize("category", ["send", "post", "share", "call"])
def test_send_floor_forces_ask_first(permissive, category):
    for preset in ("assistant", "operator", "autopilot", permissive):
        assert g.decide(category, preset) == "ask_first", preset
    for preset in ("conversation", "observer"):
        assert g.decide(category, preset) == "block"


def test_ai_handoff_needs_full_control_grant(permissive):
    for preset in ("assistant", "operator", "autopilot", permissive):
        assert g.decide("ai_handoff", preset) == "ask_first"
        assert g.decide("ai_handoff", preset, handoff_grant=True) == "allow"
    assert g.decide("ai_handoff", "conversation", handoff_grant=True) == "block"


@pytest.mark.parametrize("app", [
    "com.barclays.android.barclaysmobilebanking", "Revolut Pay", "org.keepassxc.KeePassXC",
    "com.google.android.apps.authenticator2", "kcm_users",
])
def test_sensitive_foreground_app_blocks_all_but_compute(permissive, app):
    assert g.is_sensitive_app(app)
    for category in ("open", "read_device", "tap", "type_text", "ai_handoff"):
        assert g.decide(category, permissive, foreground_app=app, handoff_grant=True) == "block"
    assert g.decide("compute", "assistant", foreground_app=app) == "allow"


@pytest.mark.parametrize("app", ["com.spotify.music", "Display settings", "Playlist", ""])
def test_ordinary_apps_not_sensitive(app):
    assert not g.is_sensitive_app(app)
    assert g.decide("open", "operator", foreground_app=app) == "allow"


@pytest.mark.parametrize("text", [
    "card 4111 1111 1111 1111", "GB82 WEST 1234 5698 7654 32", "my pin is 4821",
    "the one-time code: 993311", "sk-" + "A1b2C3d4" * 3, "token=abc123",
])
def test_secret_text_blocks(permissive, text):
    assert g.looks_secret(text)
    args = {"to": "Janet", "parts": [{"text": text}]}
    assert g.decide("type_text", permissive, args=args) == "block"
    assert g.decide("compute", "assistant", args=args) == "block"


@pytest.mark.parametrize("text", ["see you at 5", "card 4111 1111 1111 1112", "pin the tab"])
def test_ordinary_text_not_secret(text):
    assert not g.looks_secret(text)
    # not blocked as a secret; the tier-3 floor still makes operator ask
    assert g.decide("type_text", "operator", args={"text": text}) == "ask_first"


OTP_TEXTS = [
    "G-482913 is your Google verification code.", "482913 is your WhatsApp code",
    "Your code: 482913", "Your Monzo login code is 482913", "PIN 4821", "code is 482913",
    "OTP 123-456", "Use 2FA token 1234 5678",
    # across a line break, Portuguese, sign-in wording, spaced digits
    "Verification code\n482913", "Code\n482913", "O seu código é 482913", "codigo 482913",
    "Sua senha: 4821", "Use 482913 to sign in", "Use 4821 to log in", "Your login code\n\n4821",
    "one time password 482913", "Your code is 4 8 2 9 1 3",
]
NOT_OTP_TEXTS = [
    "Meeting at 1430", "£25.00", "+44 7700 900123", "Call 0800 123 4567 to verify",
    "Your code expires on 2026-12-08", "verify payment of £1250.00", "Postcode NE31 1AB",
    "Log in at 14:30", "Sign in by 2026-12-08", "Code 4 8 2", "1 2 3 4 5 6 7 8 9 0 code",
]


@pytest.mark.parametrize("text", OTP_TEXTS)
def test_one_time_codes_are_secret_in_either_order(text):
    assert g.looks_secret(text)


@pytest.mark.parametrize("text", NOT_OTP_TEXTS)
def test_times_prices_dates_and_phone_numbers_are_not_codes(text):
    assert not g.looks_secret(text)


@pytest.mark.parametrize("parts", [("Verification code", "482913"), ("482913", "is your WhatsApp code"),
                                   ("O seu código", "482913"), ("Card", "4111 1111 1111 1111")])
def test_text_shown_in_parts_is_checked_joined(parts):
    assert not any(g.looks_secret(p) for p in parts if p != "4111 1111 1111 1111")
    assert g.looks_secret_joined(*parts)


@pytest.mark.parametrize("parts", [("Chat", "Meeting at 1430"), ("Code", ""), ("", "£25.00"), ()])
def test_ordinary_parts_joined_are_not_secret(parts):
    assert not g.looks_secret_joined(*parts)


def test_otp_patterns_are_hub_origin_and_echo_patterns_unchanged():
    assert g.TAXONOMY["secret_text"]["otp_patterns"]["origin"] == "hub"
    assert not g.SECRET_WORD.search("482913 is your WhatsApp code")  # ECHO's, as ported


SETTINGS_FAMILY = [
    "com.android.settings", "com.samsung.android.settings", "com.google.android.packageinstaller",
    "com.android.packageinstaller", "com.miui.packageinstaller", "com.android.vending",
    "com.google.android.permissioncontroller", "com.android.permissioncontroller",
    "com.google.android.gms", "com.miui.securitycenter",
    "com.sec.android.app.samsungapps", "com.xiaomi.mipicks",  # Galaxy Store, Xiaomi GetApps
    "com.android.vpndialogs", "com.android.certinstaller", "com.lbe.security.miui",  # VPN, certificates, MIUI permissions
    "com.xiaomi.market", "com.android.settings.intelligence",  # Xiaomi store, Settings search
]


@pytest.mark.parametrize("package", SETTINGS_FAMILY)
def test_settings_install_and_permission_screens_refuse_acting_tools(package):
    for tool in ("open_app", "tap", "scroll", "type_text"):
        assert g.screen_off_limits(tool, package) == "settings, install and permission screens are off-limits"
    for tool in ("read_screen", "back", "home"):
        assert g.screen_off_limits(tool, package) is None


def test_systemui_refuses_acting_tools():
    # the screen-capture consent and the USB dialogs are SystemUI windows
    for tool in ("open_app", "tap", "scroll", "type_text"):
        assert g.screen_off_limits(tool, "com.android.systemui") == "settings, install and permission screens are off-limits"
    for tool in ("back", "home"):
        assert g.screen_off_limits(tool, "com.android.systemui") is None


@pytest.mark.parametrize("package", ["com.android.systemui", "com.android.keyguard"])
def test_notification_shade_and_lock_screen_refuse_reads(package):
    for tool in ("read_screen", "screenshot"):
        assert g.screen_off_limits(tool, package) == "notification shade and lock screen are off-limits"


@pytest.mark.parametrize("package", ["com.whatsapp", "com.google.android.gms.maps", "org.example.settingsapp", ""])
def test_ordinary_apps_are_not_off_limits(package):
    for tool in ("open_app", "tap", "scroll", "type_text", "read_screen", "screenshot"):
        assert g.screen_off_limits(tool, package) is None


def test_off_limits_rules_name_known_tools():
    for rule in g.TAXONOMY["screen_off_limits"]["rules"]:
        assert set(rule["tools"]) <= set(g.TOOLS), rule["id"]


def test_no_disk_category():
    pattern = re.compile(r"disk|partition|format|mount", re.I)
    for c in g.TAXONOMY["categories"]:
        assert not pattern.search(c["name"]) and not pattern.search(c["id"]), c


def test_tools_map_to_known_categories():
    assert g.TOOLS and set(g.TOOLS.values()) <= set(g.CATEGORIES)


def test_chatgpt_handoff_tools():
    """DESIGN section 12: Ask me puts the prompt in ChatGPT's box (OPEN + TYPE_TEXT; tier 3, so a
    card in every preset that allows it); the Full control grant card is AI_HANDOFF, and a grant
    request itself is never lifted to allow (only an active grant does that)."""
    assert g.TOOLS["chatgpt_open"] == "type_text"
    assert g.TOOLS["fullcontrol_grant"] == "ai_handoff"
    for preset in g.PRESETS:
        assert g.decide("type_text", preset, tool="chatgpt_open") in (g.ASK_FIRST, g.BLOCK)
        assert g.decide("ai_handoff", preset, tool="fullcontrol_grant") in (g.ASK_FIRST, g.BLOCK)
    assert g.decide("type_text", "assistant", tool="chatgpt_open",
                    args={"prompt": "my password is hunter2"}) == g.BLOCK


def test_floor_ids_are_known_categories():
    floors = g.FLOORS
    for key in ("always_block", "sensitive_app_block_except", "never_allow",
                "ask_unless_handoff_grant"):
        assert set(floors[key]) <= set(g.CATEGORIES), key


def test_unknown_category_or_preset_refused():
    with pytest.raises(ValueError):
        g.decide("format_disk", "assistant")
    with pytest.raises(ValueError):
        g.decide("compute", "yolo")


@pytest.mark.parametrize("category", ["tap", "type_text"])
def test_tier3_floor_lowers_operator_allow_to_ask_first(category):
    assert g.preset_decision(category, "operator") == "allow"
    assert g.decide(category, "operator") == "ask_first"


def test_tier2_still_allowed_under_autopilot():
    assert g.decide("create_event", "autopilot") == "allow"


def test_tier3_floor_data_matches_echo():
    assert g.FLOORS["ask_at_or_above_tier"] == 3


def test_ai_handoff_grant_is_exempt_from_tier_floor():
    assert g.tier("ai_handoff") >= g.FLOORS["ask_at_or_above_tier"]
    assert g.decide("ai_handoff", "operator", handoff_grant=True) == "allow"
    assert g.decide("ai_handoff", "operator") == "ask_first"


def _luhn_phone():
    for n in range(10 ** 8, 10 ** 8 + 1000):
        number = f"+234{n}0"[:14]  # +234 and 9 digits: 13 digits
        for last in range(10):
            candidate = number[:-1] + str(last)
            if g._luhn(candidate[1:]):
                return candidate
    raise AssertionError("no Luhn-valid number found")


def test_destination_number_is_not_a_secret_for_phone_tools():
    number = _luhn_phone()
    assert len(number) == 14 and g.looks_secret(number)
    args = {"number": number, "text": "on my way"}
    assert g.decide("send", "assistant", args=args, tool="phone.sms") == "ask_first"
    assert g.decide("send", "assistant", args=args, tool="") == "block"
    assert g.decide("call", "assistant", args={"number": number}, tool="phone.call") == "ask_first"


def test_card_number_in_text_still_blocked_for_phone_tools():
    number = _luhn_phone()
    card = "4111 1111 1111 1111"
    args = {"number": number, "text": f"my card is {card}"}
    assert g.decide("send", "assistant", args=args, tool="phone.sms") == "block"


def test_redact_lines_hides_only_secret_lines():
    from aevora_shared.guardian import redact_lines
    text = "Plan for Tuesday\nYour code: 482913\nMeeting at 1430"
    assert redact_lines(text) == "Plan for Tuesday\n[hidden]\nMeeting at 1430"
    assert redact_lines("nothing secret here") == "nothing secret here"


def test_redact_lines_hides_a_secret_split_across_two_lines():
    from aevora_shared.guardian import looks_secret, redact_lines
    text = "Here it is.\nYour password:\nhunter2-secret\nBye"
    assert not any(looks_secret(line) for line in text.split("\n"))  # no line alone is caught
    assert redact_lines(text) == "Here it is.\n[hidden]\n[hidden]\nBye"
    assert redact_lines("Your one-time code is\n482913\nthanks") == "[hidden]\n[hidden]\nthanks"
