#!/usr/bin/env bash
# Install the Aevora Hub laptop adapter for the signed-in user only (safe to run again).
#
# Everything stays in the user's home: a Python venv in ~/.local/share/aevora-hub-laptop/venv,
# config in ~/.config/aevora-hub-laptop/, a systemd *user* unit. The system image, its packages
# and its storage are left exactly as they are, and no root rights are asked for.
set -euo pipefail

if [ "$(id -u)" -eq 0 ]; then
    echo "Run this as your own user, not as root: the adapter is a per-user install." >&2
    exit 1
fi

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/aevora-hub-laptop"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/aevora-hub-laptop"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT="aevora-hub-laptop.service"
VENV="$DATA_DIR/venv"
BIN_DIR="$HOME/.local/bin"
PYTHON="${PYTHON:-/usr/bin/python3}"

mkdir -p "$DATA_DIR" "$CONFIG_DIR" "$UNIT_DIR" "$BIN_DIR"
chmod 700 "$DATA_DIR" "$CONFIG_DIR"

# 1. The venv, with the adapter installed from this checkout (editable: the Guardian taxonomy and
#    protocol schema are read from the checkout, so keep it where it is).
if [ ! -x "$VENV/bin/python" ]; then
    "$PYTHON" -m venv "$VENV"
fi
"$VENV/bin/python" -m pip install --quiet --disable-pip-version-check --editable "$REPO[laptop]"
ln -sfn "$VENV/bin/aevora-laptop" "$BIN_DIR/aevora-laptop"

# 2. Config, kept if it is already there.
if [ ! -f "$CONFIG_DIR/config.toml" ]; then
    install -m 600 "$REPO/laptop/config.example.toml" "$CONFIG_DIR/config.toml"
fi

# 3. The systemd user unit (rewritten each time, so a moved venv path is picked up).
cat > "$UNIT_DIR/$UNIT.tmp" <<EOF
[Unit]
Description=Aevora Hub laptop adapter (links this laptop to Aevora Hub)
After=graphical-session.target
PartOf=graphical-session.target

[Service]
Type=simple
ExecStart=$VENV/bin/aevora-laptop run
Restart=on-failure
RestartSec=10
NoNewPrivileges=yes

[Install]
WantedBy=graphical-session.target
EOF
mv "$UNIT_DIR/$UNIT.tmp" "$UNIT_DIR/$UNIT"
systemctl --user daemon-reload

# 4. Pairing, then the service. It is enabled only once the laptop is paired.
if ! "$VENV/bin/aevora-laptop" status | grep -q '^paired=yes'; then
    if [ -t 0 ]; then
        echo "On the Hub host (Termux on the tablet), run: aevora-hub pair laptop --kind laptop — then paste the one-line pairing payload it prints."
        "$VENV/bin/aevora-laptop" pair
    else
        echo "Installed, not paired yet. Run 'aevora-laptop pair', then run this script again."
        exit 0
    fi
fi
systemctl --user enable "$UNIT"
systemctl --user restart "$UNIT"

echo
"$VENV/bin/aevora-laptop" status
echo "service=$(systemctl --user is-active "$UNIT" || true)"
