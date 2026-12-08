"""aevora-laptop: link this Aevora laptop to Aevora Hub.

  aevora-laptop pair     paste the one-line pairing payload from the Hub host (aevora-hub pair laptop --kind laptop)
  aevora-laptop run      stay linked to the Hub (the systemd user service runs this)
  aevora-laptop off      kill switch: drop the link and stay unlinked, across restarts
  aevora-laptop on       allow the link again
  aevora-laptop status   print the switch, pairing, preset and input setting
"""
import asyncio
import logging
import sys

from . import store
from .adapter import Laptop, PairingError, pair


def _status(paths, config):
    pairing = store.load_pairing(paths)
    print(f"laptop={'off' if store.is_off(paths) else 'on'}")
    print(f"paired={'yes' if pairing else 'no'}" + (f" hub={pairing['hub_url']}" if pairing else ""))
    print(f"preset={config.effective_preset}")
    print(f"input_tools={'on' if config.input_tools else 'off'}")
    return 0


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    command = argv[0] if len(argv) == 1 else ""
    paths = store.Paths.default()
    config = store.load_config(paths)
    if command == "status":
        return _status(paths, config)
    if command in ("on", "off"):
        store.set_off(paths, command == "off")
        print(f"laptop={command}")
        return 0
    if command == "pair":
        if sys.stdin.isatty():
            print("On the Hub host (Termux on the tablet), run: aevora-hub pair laptop --kind laptop\nthen paste the one-line pairing payload it prints, and press Enter:")
        try:
            device_id = asyncio.run(pair(paths, config, sys.stdin.readline()))
        except (PairingError, OSError) as exc:
            print(f"Pairing failed: {exc}", file=sys.stderr)
            return 1
        print(f"Paired as {device_id}.")
        return 0
    if command == "run":
        logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
        try:
            asyncio.run(Laptop(paths, config).run())
        except PairingError as exc:
            print(str(exc), file=sys.stderr)
            return 1
        return 0
    print(__doc__.split("\n", 2)[2], end="", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
