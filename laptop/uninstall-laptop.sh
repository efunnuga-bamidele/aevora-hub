#!/usr/bin/env bash
# Remove the Aevora Hub laptop adapter for the signed-in user.
#   uninstall-laptop.sh           stop and remove the service, venv and command; keep the
#                                 device key, pairing and config (reinstalling needs no new pairing)
#   uninstall-laptop.sh --purge   also delete the device key, pairing and config
set -euo pipefail

if [ "$(id -u)" -eq 0 ]; then
    echo "Run this as your own user, not as root." >&2
    exit 1
fi

DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/aevora-hub-laptop"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/aevora-hub-laptop"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT="aevora-hub-laptop.service"
VENV="$DATA_DIR/venv"
BIN_LINK="$HOME/.local/bin/aevora-laptop"

PURGE=no
case "${1:-}" in
    "") ;;
    --purge) PURGE=yes ;;
    *) echo "usage: $0 [--purge]" >&2; exit 2 ;;
esac

if [ -f "$UNIT_DIR/$UNIT" ]; then
    systemctl --user disable --now "$UNIT" || true
    rm -f "$UNIT_DIR/$UNIT"
    systemctl --user daemon-reload || true
fi
if [ -L "$BIN_LINK" ] && [ "$(readlink "$BIN_LINK")" = "$VENV/bin/aevora-laptop" ]; then
    rm -f "$BIN_LINK"
fi
rm -rf "${VENV:?}"

if [ "$PURGE" = yes ]; then
    rm -rf "${DATA_DIR:?}" "${CONFIG_DIR:?}"
    echo "Removed, with the device key, pairing and config. Remove 'laptop' on the Hub as well."
else
    echo "Removed. Kept the device key and pairing in $DATA_DIR and config in $CONFIG_DIR."
fi
