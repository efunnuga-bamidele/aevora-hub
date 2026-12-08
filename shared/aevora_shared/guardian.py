"""Reference Guardian policy, read entirely from shared/guardian/taxonomy.json.

decide() applies the floors first (no preset can lift them), then the preset rule, then the tier
floor, then the caps for messages and the ChatGPT hand-off. Categories, tiers, presets, floors, the sensitive-app list
and the secret-text patterns all live in the JSON, so the Kotlin Guardian can load the same file.
"""
import json
import re
from pathlib import Path

TAXONOMY_PATH = Path(__file__).resolve().parents[1] / "guardian" / "taxonomy.json"
TAXONOMY = json.loads(TAXONOMY_PATH.read_text(encoding="utf-8"))

ALLOW, ASK_FIRST, BLOCK = TAXONOMY["decisions"]
CATEGORIES = {c["id"]: c for c in TAXONOMY["categories"]}
PRESETS = {p["id"]: p for p in TAXONOMY["presets"]}
DEFAULT_PRESET = TAXONOMY["default_preset"]
FLOORS = TAXONOMY["floors"]
TOOLS = TAXONOMY["tools"]
DESTINATION_ARGS = {t: frozenset(keys) for t, keys in TAXONOMY["secret_text"]["destination_args"].items()}


def _compile(spec):
    return re.compile(spec["pattern"], re.I if spec["ignore_case"] else 0)


_SENSITIVE = TAXONOMY["sensitive_apps"]
SENSITIVE_APP_IDS = frozenset(_SENSITIVE["ids"])
SENSITIVE_APP_NAME = _compile(_SENSITIVE["name_pattern"])
SECURITY_SETTINGS = _compile(_SENSITIVE["security_settings_pattern"])

_SECRET = TAXONOMY["secret_text"]
CARD_SHAPE = _compile(_SECRET["card_shape"])
IBAN = _compile(_SECRET["iban"])
SECRET_WORD = _compile(_SECRET["secret_word"])
CREDENTIAL = _compile(_SECRET["credential"])
OTP_PATTERNS = tuple(_compile(spec) for spec in _SECRET["otp_patterns"]["patterns"])

# (package pattern, tools, reason) per rule: Android screens the screen tools may not use.
SCREEN_OFF_LIMITS = tuple((_compile(r["packages"]), frozenset(r["tools"]), r["reason"])
                          for r in TAXONOMY["screen_off_limits"]["rules"])


def tier(category):
    return CATEGORIES[category]["tier"]


def is_sensitive_app(app_id, name=""):
    """Banking, wallet, password and authenticator apps (package/app id or display name)."""
    app_id = (app_id or "").removesuffix(".desktop")
    return (app_id in SENSITIVE_APP_IDS or bool(SECURITY_SETTINGS.match(app_id))
            or bool(SENSITIVE_APP_NAME.search(app_id)) or bool(SENSITIVE_APP_NAME.search(name or "")))


def screen_off_limits(tool, package):
    """Why `tool` may not run with `package` in front (or, for open_app, as its target), or None."""
    for packages, tools, reason in SCREEN_OFF_LIMITS:
        if tool in tools and packages.search(package or ""):
            return reason
    return None


def _luhn(digits):
    total = 0
    for i, d in enumerate(reversed(digits)):
        n = int(d) * (2 if i % 2 else 1)
        total += n - 9 if n > 9 else n
    return total % 10 == 0


def looks_secret(text):
    """Card numbers (Luhn-checked), IBANs, PINs and codes, one-time codes, API keys, private keys."""
    lo, hi = _SECRET["card_digits"]["min"], _SECRET["card_digits"]["max"]
    for m in CARD_SHAPE.finditer(text):
        digits = re.sub(r"\D", "", m.group())
        if lo <= len(digits) <= hi and _luhn(digits):
            return True
    return bool(IBAN.search(text) or SECRET_WORD.search(text) or CREDENTIAL.search(text)
                or any(p.search(text) for p in OTP_PATTERNS))


def redact_lines(text, mark="[hidden]"):
    """Text with every line that looks secret replaced by mark, and both lines of any adjacent
    pair that looks secret only when read together (a "password:" line and its value below).
    For long free text (a ChatGPT reply) where refusing the whole text over one line would lose
    the rest."""
    lines = text.split("\n")
    hide = [looks_secret(line) for line in lines]
    for i in range(len(lines) - 1):
        if not (hide[i] or hide[i + 1]) and looks_secret_joined(lines[i], lines[i + 1]):
            hide[i] = hide[i + 1] = True
    return "\n".join(mark if hidden else line for line, hidden in zip(lines, hide))


def looks_secret_joined(*parts):
    """looks_secret over text shown in parts (a title and its text, a label and its value), joined by newlines."""
    return looks_secret("\n".join(p for p in parts if p))


def _strings(value):
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for v in value.values():
            yield from _strings(v)
    elif isinstance(value, (list, tuple)):
        for v in value:
            yield from _strings(v)


def preset_decision(category, preset):
    """The preset rule alone (ECHO's Preset.decide), before any floor."""
    rule = PRESETS[preset]["rule"]
    if tier(category) <= rule["allow_max_tier"] or category in rule["allow"]:
        return ALLOW
    if category in rule["ask"]:
        return ASK_FIRST
    return rule["otherwise"]


def _floor_args(args, tool):
    """args without the destination keys of tool (a number being texted is not a secret)."""
    skip = DESTINATION_ARGS.get(tool, ())
    if not skip or not isinstance(args, dict):
        return args
    return {k: v for k, v in args.items() if k not in skip}


def decide(category, preset, *, foreground_app="", args=None, handoff_grant=False, tool=""):
    """Return "allow", "ask_first" or "block" for one action."""
    if category not in CATEGORIES:
        raise ValueError(f"unknown category: {category!r}")
    if preset not in PRESETS:
        raise ValueError(f"unknown preset: {preset!r}")
    if category in FLOORS["always_block"]:
        return BLOCK
    if (foreground_app and is_sensitive_app(foreground_app)
            and category not in FLOORS["sensitive_app_block_except"]):
        return BLOCK
    if FLOORS["secret_args_block"] and any(looks_secret(s) for s in _strings(_floor_args(args, tool))):
        return BLOCK
    decision = preset_decision(category, preset)
    if decision == BLOCK:
        return BLOCK
    if decision == ALLOW and tier(category) >= FLOORS["ask_at_or_above_tier"]:
        decision = ASK_FIRST  # ai_handoff with a grant is lifted again just below
    if category in FLOORS["never_allow"]:
        return ASK_FIRST
    if category in FLOORS["ask_unless_handoff_grant"]:
        return ALLOW if handoff_grant else ASK_FIRST
    return decision
