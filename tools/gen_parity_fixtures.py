"""Write shared/tests/fixtures/parity.json from the Python reference.

The Kotlin core (android/app/src/test) reads this file and must reach the same canonical bytes,
signatures and Guardian decisions. shared/tests/test_parity_fixtures.py fails when the committed
file no longer matches what this script produces, so run it after changing the reference:

    python tools/gen_parity_fixtures.py
"""
import hashlib
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "shared"))

from aevora_shared import guardian as g  # noqa: E402
from aevora_shared import protocol as p  # noqa: E402

FIXTURE_PATH = ROOT / "shared" / "tests" / "fixtures" / "parity.json"

# TEST ONLY: RFC 8032 section 7.1 TEST 1 seed, public by design (see shared/protocol/README.md).
VECTOR_SEED_HEX = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
VECTOR_MESSAGE = {
    "id": "req-0001-test", "device": "dev-test", "tool": "type_text",
    "args": {"text": "Olá \"Hub\"\n"}, "category": "type_text", "tier": 3,
    "issued_at": 1765152000, "expires_at": 1765152120,
}

# TEST ONLY: RFC 8032 section 7.1 TEST 2 seed, public by design; stands in for a device key.
DEVICE_SEED_HEX = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"
# Device-signed hand-off messages (DESIGN section 12); the Kotlin side builds them from its own
# classes and must reach the same canonical bytes and signatures.
HANDOFF_MESSAGES = [
    ("HandoffReply", {"handoff_id": "0123456789abcdef0123456789abcdef", "device": "dev-test",
                      "text": "Olá \"Claude\"\n\tline two 😀 / end", "issued_at": 1765152000}),
    ("FullControlGrant", {"request_id": "req-0003-test", "device": "dev-test",
                          "scope": "minutes:60", "issued_at": 1765152000,
                          "expires_at": 1765155600, "daily_limit": 10}),
    ("FullControlGrant", {"request_id": "req-0004-test", "device": "dev-test",
                          "scope": "task:task_42-a", "issued_at": 1765152000,
                          "expires_at": 1765166400, "daily_limit": 0}),
]

# Signature scheme v2 vectors, device key (DEVICE_SEED_HEX): (kind, message, fill or None). A fill
# sets message["result"][field] = unit * repeat when the test builds the message, so the >= 1 MiB
# body is not stored in the fixture.
LARGE_FILL = {"field": "png_base64", "unit": "iVBORw0KGgoAAAANSUhEUgAA", "repeat": 48 * 1024}
V2_MESSAGES = [
    ("ActionResult", {"id": "req-0005-test", "status": "done", "audit_ref": "android-req-0005-test",
                      "result": {"package": "org.example.chat", "width": 576, "height": 1280,
                                 "png_base64": ""}}, LARGE_FILL),
    ("ActionResult", {"id": "req-0006-test", "status": "error", "audit_ref": "android-req-0006-test",
                      "result": {"reason": "the device could not answer (SignatureException)"}}, None),
    ("Heartbeat", {"device": "dev-test", "issued_at": 1765152000, "seq": 3, "battery": 64,
                   "preset": "assistant", "kill": False, "app_version": "0.1.5"}, None),
    ("PairRequest", {"device_name": "POCO X7", "device_kind": "phone",
                     "device_pubkey": "PUAXw-hDiVqStwqnTRt-vJyYLM8uxJaMwM1V8Sr0Zgw",
                     "pairing_code": "abcdefgh123"}, None),
]


def filled(msg, fill):
    """The message a v2 vector stands for: [msg] with its fill applied."""
    if fill is None:
        return msg
    return {**msg, "result": {**msg["result"], fill["field"]: fill["unit"] * fill["repeat"]}}


# (name, message, signature field or None). Each must survive a JSON round trip unchanged.
CANONICAL_CASES = [
    ("empty", {}, None),
    ("flat_sorted", {"b": 1, "a": 2, "c": 3}, None),
    ("nested_sorted", {"z": {"y": {"x": 1, "w": 2}, "a": 0}, "a": [3, 2, 1]}, None),
    ("array_order_kept", {"list": [3, 1, 2, "b", "a"]}, None),
    ("array_of_objects", {"l": [{"b": 1, "a": 2}, {"d": [], "c": {}}]}, None),
    ("literals", {"t": True, "f": False, "n": None}, None),
    ("integers", {"zero": 0, "neg": -42, "big": 9007199254740993, "huge": 10 ** 30,
                  "negbig": -(10 ** 25)}, None),
    ("escapes_basic", {"s": "quote \" backslash \\ slash /"}, None),
    ("escapes_named", {"s": "\b\f\n\r\t"}, None),
    ("escapes_control", {"s": "".join(chr(c) for c in range(0x20))}, None),
    ("del_and_c1_raw", {"s": "\u007f\u0080\u0085\u009f"}, None),
    ("line_separators_raw", {"s": "  "}, None),
    ("latin1", {"s": "Olá ñ ü ß Ø"}, None),
    ("cjk", {"s": "日本語のテキスト", "k": "中文"}, None),
    ("emoji_supplementary", {"s": "ok 😀 🚀 𝄞"}, None),
    ("rtl_and_combining", {"s": "مرحبا שלום é"}, None),
    ("bom_and_nbsp", {"s": "﻿ ​"}, None),
    ("unicode_keys", {"é": 1, "e": 2, "z": 3, "É": 4}, None),
    ("keys_bmp_vs_supplementary", {"￿": 1, "😀": 2, "": 3, "a": 4}, None),
    ("keys_prefix", {"ab": 1, "a": 2, "abc": 3, "b": 4, "": 5}, None),
    ("keys_case", {"B": 1, "a": 2, "A": 3, "b": 4, "_": 5, "0": 6}, None),
    ("deep_nesting", {"a": {"b": {"c": {"d": {"e": {"f": [[[{"g": "deep"}]]]}}}}}}, None),
    ("empty_containers", {"o": {}, "l": [], "s": ""}, None),
    ("mixed_array", {"m": [1, "1", True, None, {"k": "v"}, [0]]}, None),
    ("sig_dropped", {"id": "x", "hub_sig": "AAAA", "z": 1}, "hub_sig"),
    ("sig_dropped_device", {"device_sig": "AAAA", "status": "done", "result": {"ok": True}},
     "device_sig"),
    ("sig_only_top_level", {"sig": "top", "inner": {"sig": "kept"}, "list": [{"sig": "kept"}]},
     "sig"),
    ("sig_absent", {"id": "x", "tier": 0}, "hub_sig"),
    ("sig_field_none_keeps_all", {"hub_sig": "kept", "a": 1}, None),
    ("action_request", {"id": "req-0002-test", "device": "dev-test", "tool": "type_text",
                        "args": {"text": "hello\tworld", "n": [1, 2]}, "category": "type_text",
                        "tier": 3, "issued_at": 1765152000, "expires_at": 1765152060,
                        "hub_sig": "x" * 86}, "hub_sig"),
    ("heartbeat_null_battery", {"device": "dev-test", "issued_at": 1765152000, "seq": 7,
                                "battery": None, "preset": "assistant", "kill": False,
                                "app_version": "0.1.0", "sig": "y" * 86}, "sig"),
    ("action_result_any_result", {"id": "req-0002-test", "status": "done",
                                  "result": [{"title": "Café", "n": -1}, "x"],
                                  "audit_ref": "a-1", "device_sig": "z" * 86}, "device_sig"),
    ("pair_request", {"device_name": "Galaxy Tab S9 FE", "device_kind": "tablet",
                      "device_pubkey": "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo",
                      "pairing_code": "abcdefgh123", "sig": "s" * 86}, "sig"),
    ("pair_accept", {"device_id": "dev-test", "device_name": "POCO X7 «phone»",
                     "device_pubkey": "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo",
                     "hub_sig": "h" * 86}, "hub_sig"),
    ("long_string", {"s": "abc" * 200}, None),
    ("whitespace_in_strings", {"s": "  leading and trailing  "}, None),
    ("json_lookalike_string", {"s": "{\"a\":1}"}, None),
    ("numeric_string_keys", {"10": "a", "2": "b", "1": "c"}, None),
]

# Messages the canonical form must refuse (non-integer numbers anywhere).
REFUSED_CASES = [
    ("float_top", {"battery": 0.5}),
    ("float_whole", {"n": 1.0}),
    ("float_nested", {"a": {"b": [1, 2, 3.25]}}),
    ("float_exponent", {"n": 1e20}),
    ("float_negative", {"n": -0.0}),
]

SENSITIVE_APP = "com.barclays.android.barclaysmobilebanking"
PLAIN_ARGS = {"text": "see you at 5", "parts": [{"text": "pin the tab"}]}
SECRET_ARGS = {"text": "card 4111 1111 1111 1111"}

APP_CASES = [
    "", "com.spotify.music", "Display settings", "Playlist", "com.whatsapp",
    SENSITIVE_APP, "Revolut Pay", "org.keepassxc.KeePassXC", "org.keepassxc.KeePassXC.desktop",
    "com.google.android.apps.authenticator2", "kcm_users", "kcm_kwallet5", "kcm_users_extra",
    "KCM_FIREWALL", "1password", "com.paypal.android.p2pmobile", "com.spotify.payments",
    "Repay helper", "Google Wallet", "SECRET notes", "polkit-agent", "bitwarden",
    "my.vault.app", "Ваш банк wallet", "Passwort", "PASSWD tool",
]

SECRET_TEXT_CASES = [
    "see you at 5", "card 4111 1111 1111 1111", "card 4111 1111 1111 1112",
    "4111-1111-1111-1111", "4111111111111111", "41111111111111111111111",
    "378282246310005", "1234 5678 9012", "GB82 WEST 1234 5698 7654 32", "GB82WEST12345698765432",
    "gb82 west 1234 5698 7654 32", "my pin is 4821", "PIN: 1234", "pin the tab",
    "the one-time code: 993311", "One time code is 1", "verification code = abc",
    "password:hunter2", "passcode is", "sk-" + "A1b2C3d4" * 3, "sk-short",
    "ghp_" + "a" * 20, "AIza" + "B" * 20, "-----BEGIN RSA PRIVATE KEY-----", "token=abc123",
    "Token = x", "secret=", "café 4111 1111 1111 1111 ok",
    "٤١١١١١١١١١١١١١١١",
    "\U0001d7d2\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf"
    "\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf\U0001d7cf",
    "PIN is 1234", "pin　:　1234",
    "G-482913 is your Google verification code.", "482913 is your WhatsApp code",
    "Your code: 482913", "Your Monzo login code is 482913", "PIN 4821", "code is 482913",
    "OTP 123-456", "Use 2FA token 1234 5678", "Code:482913", "one-time passcode ٤٨٢٩١٣",
    "Meeting at 1430", "£25.00", "+44 7700 900123", "Call 0800 123 4567 to verify",
    "Your code expires on 2026-12-08", "verify payment of £1250.00", "Postcode NE31 1AB",
    "Meeting at 14:30, PIN reminder",
    "Verification code\n482913", "Code\n482913", "O seu código é 482913", "CÓDIGO: 482913",
    "codigo 482913", "Sua senha: 4821", "Use 482913 to sign in", "Use 4821 to log in",
    "Your login code\n\n4821", "one time password 482913", "Your code is 4 8 2 9 1 3",
    "Log in at 14:30", "Sign in by 2026-12-08", "Code 4 8 2", "1 2 3 4 5 6 7 8 9 0 code",
]

# Text shown in parts (a notification's title and text, a screen label and its value).
SECRET_JOINED_CASES = [
    ["Verification code", "482913"], ["482913", "is your WhatsApp code"], ["O seu código", "482913"],
    ["Chat", "Meeting at 1430"], ["Code", ""], ["", "£25.00"], [],
]

SCREEN_PACKAGES = [
    "com.android.settings", "com.samsung.android.settings", "com.google.android.packageinstaller",
    "com.miui.packageinstaller", "com.android.vending", "com.google.android.permissioncontroller",
    "com.google.android.gms", "com.miui.securitycenter", "com.sec.android.app.samsungapps", "com.xiaomi.mipicks",
    "com.android.systemui", "com.android.keyguard", "com.android.vpndialogs", "com.android.certinstaller",
    "com.lbe.security.miui", "com.xiaomi.market", "com.android.settings.intelligence", "com.xiaomi.marketplace",
    "COM.ANDROID.SETTINGS", "com.whatsapp", "com.google.android.gms.maps", "org.example.settingsapp", "",
]


def _luhn_phone():
    """A 13-digit +234 number that passes the card Luhn check (as in test_guardian.py)."""
    for n in range(10 ** 8, 10 ** 8 + 1000):
        number = f"+234{n}0"[:14]
        for last in range(10):
            candidate = number[:-1] + str(last)
            if g._luhn(candidate[1:]):
                return candidate
    raise AssertionError("no Luhn-valid number found")


def _decision(category, preset, app="", args=None, tool="", grant=False):
    return {"category": category, "preset": preset, "foreground_app": app, "args": args,
            "tool": tool, "handoff_grant": grant,
            "decision": g.decide(category, preset, foreground_app=app, args=args,
                                 handoff_grant=grant, tool=tool)}


def build():
    key = p.key_from_seed(bytes.fromhex(VECTOR_SEED_HEX))
    signed = p.sign(VECTOR_MESSAGE, "ActionRequest", key)
    vector = {
        "seed_hex": VECTOR_SEED_HEX, "public": p.public_b64(key), "kind": "ActionRequest",
        "sig_field": "hub_sig", "message": VECTOR_MESSAGE,
        "canonical": p.canonical(signed, "hub_sig").decode("utf-8"), "signed": signed,
    }

    device_key = p.key_from_seed(bytes.fromhex(DEVICE_SEED_HEX))
    handoff = []
    for kind, msg in HANDOFF_MESSAGES:
        p.validate({**msg, "sig": "x" * 86}, kind)
        signed = p.sign(msg, kind, device_key, v2=True)  # what the agent sends from 0.1.5
        p.validate(signed, kind)
        handoff.append({"kind": kind, "seed_hex": DEVICE_SEED_HEX, "public": p.public_b64(device_key),
                        "sig_field": "sig", "message": msg,
                        "canonical": p.canonical(signed, "sig").decode("utf-8"), "signed": signed,
                        "signed_legacy": p.sign(msg, kind, device_key)})

    v2 = []
    for kind, msg, fill in V2_MESSAGES:
        field = p.SIG_FIELDS[kind]
        full = filled(msg, fill)
        signed = p.sign(full, kind, device_key, v2=True)
        p.validate(signed, kind)
        data = p.canonical(full, field)
        assert fill is None or len(data) >= 1024 * 1024, "the large vector must be >= 1 MiB"
        v2.append({"kind": kind, "seed_hex": DEVICE_SEED_HEX, "public": p.public_b64(device_key),
                   "sig_field": field, "message": msg, "fill": fill, "canonical_length": len(data),
                   "canonical_sha256": hashlib.sha256(data).hexdigest(),
                   "signed_bytes_hex": p.signed_bytes_v2(full, field).hex(),
                   "sig_v2": signed[field], "sig_legacy": p.sign(full, kind, device_key)[field]})

    canonical = []
    for name, msg, field in CANONICAL_CASES:
        assert json.loads(json.dumps(msg)) == msg, name
        canonical.append({"name": name, "sig_field": field, "input": msg,
                          "canonical": p.canonical(msg, field).decode("utf-8")})
    refused = []
    for name, msg in REFUSED_CASES:
        try:
            p.canonical(msg)
        except p.ProtocolError:
            refused.append({"name": name, "input": msg})
        else:
            raise AssertionError(f"{name} was not refused")

    decisions = []
    for preset in g.PRESETS:
        for category in g.CATEGORIES:
            for app in ("", SENSITIVE_APP):
                for args in (PLAIN_ARGS, SECRET_ARGS):
                    for grant in (False, True):
                        decisions.append(_decision(category, preset, app, args, "", grant))
    phone = _luhn_phone()
    for preset in g.PRESETS:
        for tool, category, args in [
            ("phone.sms", "send", {"number": phone, "text": "on my way"}),
            ("", "send", {"number": phone, "text": "on my way"}),
            ("reply_notification", "send", {"number": phone, "text": "on my way"}),
            ("phone.call", "call", {"number": phone}),
            ("phone.sms", "send", {"number": phone, "text": "my card is 4111 1111 1111 1111"}),
            ("phone.sms", "send", {"to": phone, "text": "on my way"}),
            ("phone.call", "call", {"number": [phone]}),
        ]:
            decisions.append(_decision(category, preset, "", args, tool))
    for preset in g.PRESETS:
        for app in ("", "com.whatsapp", SENSITIVE_APP):
            for grant in (False, True):
                decisions.append(_decision("ai_handoff", preset, app, {"prompt": "summarise"},
                                           "", grant))
    decisions.append(_decision("type_text", "operator", "", None))
    decisions.append(_decision("type_text", "operator", "", {}))

    return {
        "generated_by": "tools/gen_parity_fixtures.py; do not edit by hand",
        "signature_vector": vector,
        "handoff_vectors": handoff,
        "signature_v2_vectors": v2,
        "canonical": canonical,
        "canonical_refused": refused,
        "sensitive_apps": [{"app": a, "sensitive": g.is_sensitive_app(a)} for a in APP_CASES],
        "secret_text": [{"text": t, "secret": g.looks_secret(t)} for t in SECRET_TEXT_CASES],
        "secret_joined": [{"parts": parts, "secret": g.looks_secret_joined(*parts)} for parts in SECRET_JOINED_CASES],
        "screen_off_limits": [{"tool": t, "package": pkg, "reason": g.screen_off_limits(t, pkg)}
                              for pkg in SCREEN_PACKAGES for t in sorted(g.TOOLS)],
        "decisions": decisions,
        "unknown": [{"category": "format_disk", "preset": "assistant"},
                    {"category": "compute", "preset": "yolo"}],
    }


def render():
    data = build()
    lines = ["{"]
    keys = list(data)
    for i, key in enumerate(keys):
        sep = "," if i < len(keys) - 1 else ""
        value = data[key]
        if isinstance(value, list):
            lines.append(f"  {json.dumps(key)}: [")
            for j, item in enumerate(value):
                comma = "," if j < len(value) - 1 else ""
                lines.append("    " + json.dumps(item, ensure_ascii=False) + comma)
            lines.append(f"  ]{sep}")
        else:
            lines.append(f"  {json.dumps(key)}: {json.dumps(value, ensure_ascii=False)}{sep}")
    lines.append("}")
    return "\n".join(lines) + "\n"


def main():
    FIXTURE_PATH.parent.mkdir(parents=True, exist_ok=True)
    FIXTURE_PATH.write_text(render(), encoding="utf-8")
    print(f"wrote {FIXTURE_PATH.relative_to(ROOT)}")


if __name__ == "__main__":
    main()
