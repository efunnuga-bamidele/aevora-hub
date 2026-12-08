"""Check shared/guardian/taxonomy.json against ECHO's echo_core/guardian.py.

Usage: python tools/sync_taxonomy.py <path-to-guardian.py>

Compares the original (origin "echo") categories and tiers, the preset rule of every
preset x original category (ECHO's Preset.decide, before floors), the sensitive-app list and
the secret-text patterns. Prints "in sync" and exits 0, or lists the differences and exits 1.
"""
import importlib.util
import re
import sys
import types
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "shared"))
from aevora_shared import guardian as ours  # noqa: E402


def load_echo_guardian(path):
    """Import guardian.py by path inside a stand-in package, so `from . import paths` resolves
    without running echo_core/__init__.py."""
    path = Path(path).resolve()
    pkg = types.ModuleType("_echo_core_sync")
    pkg.__path__ = [str(path.parent)]
    sys.modules[pkg.__name__] = pkg
    spec = importlib.util.spec_from_file_location(f"{pkg.__name__}.guardian", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def _pattern(regex):
    return {"pattern": regex.pattern, "ignore_case": bool(regex.flags & re.I)}


def differences(echo):
    diffs = []
    theirs = {c.value: echo.TIERS[c] for c in echo.Category}
    mine = {c["id"]: c["tier"] for c in ours.TAXONOMY["categories"] if c["origin"] == "echo"}
    for cid in sorted(theirs.keys() | mine.keys()):
        if cid not in mine:
            diffs.append(f"category {cid}: in guardian.py, missing from taxonomy")
        elif cid not in theirs:
            diffs.append(f"category {cid}: marked origin echo but not in guardian.py")
        elif theirs[cid] != mine[cid]:
            diffs.append(f"category {cid}: tier {theirs[cid]} in guardian.py, {mine[cid]} in taxonomy")
    for c in ours.TAXONOMY["categories"]:
        if c["origin"] == "hub" and c["id"] in theirs:
            diffs.append(f"category {c['id']}: marked origin hub but exists in guardian.py")

    their_presets = {p.id for p in echo.PRESETS}
    if their_presets != set(ours.PRESETS):
        diffs.append(f"presets: guardian.py {sorted(their_presets)}, taxonomy {sorted(ours.PRESETS)}")
    if echo.DEFAULT_PRESET != ours.DEFAULT_PRESET:
        diffs.append(f"default preset: {echo.DEFAULT_PRESET} vs {ours.DEFAULT_PRESET}")
    for preset in echo.PRESETS:
        if preset.id not in ours.PRESETS:
            continue
        for cat in echo.Category:
            if cat.value not in mine:
                continue
            want = preset.decide(cat).value
            got = ours.preset_decision(cat.value, preset.id)
            if want != got:
                diffs.append(f"decide({preset.id}, {cat.value}): {want} in guardian.py, {got} here")

    if set(echo.SENSITIVE_APP_IDS) != ours.SENSITIVE_APP_IDS:
        diffs.append("sensitive app ids differ")
    pairs = [
        ("sensitive app name pattern", echo.SENSITIVE_APP_NAME, ours.SENSITIVE_APP_NAME),
        ("security settings pattern", echo.SECURITY_KCM, ours.SECURITY_SETTINGS),
        ("card shape pattern", echo.CARD_SHAPE, ours.CARD_SHAPE),
        ("IBAN pattern", echo.IBAN, ours.IBAN),
        ("secret word pattern", echo.SECRET_WORD, ours.SECRET_WORD),
        ("credential pattern", echo.CREDENTIAL, ours.CREDENTIAL),
    ]
    for label, theirs_re, ours_re in pairs:
        if _pattern(theirs_re) != _pattern(ours_re):
            diffs.append(f"{label} differs")
    return diffs


def main(argv):
    if len(argv) != 2:
        print(__doc__.strip().splitlines()[2], file=sys.stderr)
        return 2
    diffs = differences(load_echo_guardian(argv[1]))
    if diffs:
        print("\n".join(diffs))
        return 1
    print("in sync")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
