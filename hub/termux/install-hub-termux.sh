#!/usr/bin/env bash
# Install or update Aevora Hub in Termux on an Android tablet or phone, and start it.
#
#   bash ~/aevora-hub/hub/termux/install-hub-termux.sh
#
# Safe to run again (after a git pull, or to repair): every step checks before it acts.
# No root. Writes only under $HOME and $PREFIX:
#   ~/aevora-hub                                   the checkout (cloned or fast-forwarded)
#   ~/.local/share/aevora-hub-host/venv            Python venv (sees Termux's compiled packages)
#   ~/.config/aevora-hub/config.toml               from hub/config.example.toml, only if absent
#   ~/.config/aevora-hub/github-oauth.toml         empty 0600 secrets file, only if absent
#   ~/.local/state/aevora-hub/                     logs
#   ~/.termux/boot/aevora-hub                      Termux:Boot starter
#   $PREFIX/bin/aevora-hub                         link to the venv's command
#   $PREFIX/var/service/aevora-hub/                runit service (when termux-services is installed)
# Secrets are never written by this script: you put the GitHub OAuth client id and secret into
# the 0600 file yourself, on the device.
#
# Environment overrides: AEVORA_HUB_REPO_URL, AEVORA_HUB_BRANCH, AEVORA_HUB_DIR,
# AEVORA_HUB_SKIP_UPGRADE=1 (skip the Termux package upgrade).
set -euo pipefail

REPO_URL="${AEVORA_HUB_REPO_URL:-https://github.com/efunnuga-bamidele/aevora-hub.git}"
BRANCH="${AEVORA_HUB_BRANCH:-main}"
REPO="${AEVORA_HUB_DIR:-$HOME/aevora-hub}"
HOST_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/aevora-hub-host"
VENV="$HOST_DIR/venv"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/aevora-hub"
CONFIG="$CONFIG_DIR/config.toml"
SECRETS="$CONFIG_DIR/github-oauth.toml"
LOG_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/aevora-hub"
BOOT_DIR="$HOME/.termux/boot"
SERVICE_NAME="aevora-hub"

# Toolchain first: python-cryptography's install step pip-installs cffi, which compiles with
# clang. rust builds pydantic-core and watchfiles, which Termux does not package.
TOOL_PKGS=(python python-pip python-ensurepip-wheels git clang rust termux-services)
# Compiled Python packages Termux ships (packages/<name>/build.sh in termux/termux-packages);
# the venv uses them through --system-site-packages instead of building them.
PY_PKGS=(python-cryptography python-rpds-py)

say() { printf '\n==> %s\n' "$*"; }
warn() { printf 'WARNING: %s\n' "$*" >&2; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# --- 0. Where are we -------------------------------------------------------------------------
[ -n "${PREFIX:-}" ] && [ -d "$PREFIX" ] && command -v pkg >/dev/null 2>&1 \
    || die "this is not Termux (no \$PREFIX or pkg). On a laptop, follow docs/SETUP-HUB.md."
case "$PREFIX" in */com.termux/*) ;; *) die "unexpected \$PREFIX $PREFIX: run inside Termux";; esac
[ "$(id -u)" != 0 ] || die "do not run this as root; run it as the normal Termux user"

# --- 1. Termux packages ----------------------------------------------------------------------
export DEBIAN_FRONTEND=noninteractive
APT_OPTS=(-y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold)
say "Updating Termux package lists"
apt-get update
if [ "${AEVORA_HUB_SKIP_UPGRADE:-0}" != 1 ]; then
    say "Upgrading installed Termux packages (keeps your changed config files)"
    apt-get "${APT_OPTS[@]}" full-upgrade
fi
say "Installing: ${TOOL_PKGS[*]}"
apt-get "${APT_OPTS[@]}" install "${TOOL_PKGS[@]}"
say "Installing Termux's compiled Python packages: ${PY_PKGS[*]}"
apt-get "${APT_OPTS[@]}" install "${PY_PKGS[@]}"

# --- 2. The checkout -------------------------------------------------------------------------
if [ -d "$REPO/.git" ]; then
    say "Updating $REPO"
    if [ -n "$(git -C "$REPO" status --porcelain --untracked-files=no)" ]; then
        warn "$REPO has local changes; not pulling. Using it as it is."
    else
        git -C "$REPO" fetch origin "$BRANCH"
        current="$(git -C "$REPO" rev-parse --abbrev-ref HEAD)"
        if [ "$current" = "$BRANCH" ]; then
            git -C "$REPO" merge --ff-only "origin/$BRANCH" \
                || warn "could not fast-forward $BRANCH; using the checkout as it is"
        else
            warn "$REPO is on branch $current, not $BRANCH; not switching it. Using it as it is."
        fi
    fi
elif [ -e "$REPO" ]; then
    die "$REPO exists but is not a git checkout; move it away or set AEVORA_HUB_DIR"
else
    say "Cloning $REPO_URL ($BRANCH) into $REPO"
    echo "If GitHub asks for a password, the repository is still private: give your GitHub"
    echo "user name and a read-only fine-grained token (see docs/SETUP-HUB.md). It is not stored."
    git clone --branch "$BRANCH" "$REPO_URL" "$REPO"
fi
[ -f "$REPO/pyproject.toml" ] && [ -f "$REPO/hub/config.example.toml" ] \
    || die "$REPO does not look like the aevora-hub repository"

# --- 3. The venv -----------------------------------------------------------------------------
want="$(python -c 'import sys; print("%d.%d" % sys.version_info[:2])')"
if [ -x "$VENV/bin/python" ]; then
    have="$("$VENV/bin/python" -c 'import sys; print("%d.%d" % sys.version_info[:2])' 2>/dev/null || true)"
    if [ "$have" != "$want" ]; then
        say "Termux Python is now $want (venv had ${have:-a broken Python}): recreating the venv"
        rm -rf -- "$VENV"
    fi
fi
if [ ! -x "$VENV/bin/python" ]; then
    say "Creating the venv in $VENV (with Termux's site-packages visible)"
    mkdir -p "$HOST_DIR"
    python -m venv --system-site-packages "$VENV"
fi

say "Installing Aevora Hub into the venv (the first time compiles pydantic-core and"
echo "    watchfiles with Rust: expect 20 to 60 minutes; keep the screen on and the charger in)"
# maturin (the Rust build tool pip uses for them) wants the Android API level on Android.
ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-$(getprop ro.build.version.sdk 2>/dev/null || true)}"
[ -n "$ANDROID_API_LEVEL" ] && export ANDROID_API_LEVEL
"$VENV/bin/python" -m pip install --disable-pip-version-check -e "$REPO[hub]"

for pair in cryptography:python-cryptography rpds:python-rpds-py; do
    mod="${pair%%:*}" pkgname="${pair#*:}"
    where="$("$VENV/bin/python" -c "import $mod, os; print(os.path.dirname($mod.__file__))")"
    case "$where" in
        "$PREFIX"/lib/*) echo "    $mod: from Termux ($where)";;
        *) warn "$mod was built into the venv ($where), not taken from Termux. It works, but" \
                "check that $pkgname is installed: pkg install $pkgname";;
    esac
done
"$VENV/bin/aevora-hub" --help >/dev/null || die "the aevora-hub command does not run"
ln -sfn "$VENV/bin/aevora-hub" "$PREFIX/bin/aevora-hub"

# --- 4. Config (never overwritten) -----------------------------------------------------------
mkdir -p "$CONFIG_DIR"
chmod 700 "$CONFIG_DIR"
if [ ! -e "$CONFIG" ]; then
    say "Writing $CONFIG from the example: edit it before the Hub can start"
    umask_was="$(umask)"; umask 077
    sed "s|^# oauth_secret_file = .*|oauth_secret_file = \"$SECRETS\"|" \
        "$REPO/hub/config.example.toml" > "$CONFIG"
    umask "$umask_was"
else
    echo "    $CONFIG exists; left as it is"
fi
if [ ! -e "$SECRETS" ]; then
    umask_was="$(umask)"; umask 077
    cat > "$SECRETS" <<'EOF'
# GitHub OAuth app credentials for Aevora Hub. Owner-only (chmod 600). Never commit or share.
# Fill in the two lines below on this device, without the leading "# ".
# client_id = "..."
# client_secret = "..."
EOF
    umask "$umask_was"
fi
chmod 600 "$CONFIG" "$SECRETS"

# --- 5. Start-on-boot and the service --------------------------------------------------------
mkdir -p "$LOG_DIR" "$BOOT_DIR"
BOOT_SCRIPT="$REPO/hub/termux/aevora-hub-boot.sh"
cat > "$BOOT_DIR/aevora-hub" <<EOF
#!$PREFIX/bin/sh
# Termux:Boot starter for Aevora Hub (written by install-hub-termux.sh).
exec "$PREFIX/bin/bash" "$BOOT_SCRIPT" boot
EOF
chmod 700 "$BOOT_DIR/aevora-hub"

if command -v termux-wake-lock >/dev/null 2>&1; then
    termux-wake-lock || warn "termux-wake-lock failed; Android may pause the Hub"
else
    warn "termux-wake-lock not found; Android may pause the Hub"
fi

configured=1
if grep -qE 'example-tailnet|your-github-login' "$CONFIG"; then
    configured=0
fi
if ! grep -qE '^[[:space:]]*client_secret[[:space:]]*=' "$SECRETS" \
        && [ -z "${AEVORA_HUB_GITHUB_CLIENT_SECRET:-}" ]; then
    configured=0
fi

if [ -d "$PREFIX/var/service" ] && command -v sv >/dev/null 2>&1; then
    say "Setting up the runit service $SERVICE_NAME (termux-services)"
    bash "$BOOT_SCRIPT" stop-loop || true
    svc="$PREFIX/var/service/$SERVICE_NAME"
    mkdir -p "$svc/log"
    cat > "$svc/run" <<EOF
#!$PREFIX/bin/sh
exec 2>&1
exec "$VENV/bin/aevora-hub" serve
EOF
    cat > "$svc/finish" <<EOF
#!$PREFIX/bin/sh
# Pause before runit starts the Hub again, so a bad config does not spin.
sleep 10
EOF
    cat > "$svc/log/run" <<EOF
#!$PREFIX/bin/sh
mkdir -p "$LOG_DIR/sv"
exec svlogd -tt "$LOG_DIR/sv"
EOF
    chmod 700 "$svc/run" "$svc/finish" "$svc/log/run"
    export SVDIR="$PREFIX/var/service" LOGDIR="$PREFIX/var/log"
    if [ "$configured" = 1 ]; then
        rm -f "$svc/down"
        service-daemon start >/dev/null 2>&1 || true
        for _ in $(seq 1 15); do
            [ -e "$svc/supervise/ok" ] && break
            sleep 1
        done
        # restart, not up: after a git pull the running Hub must pick up the new code
        if sv restart "$SERVICE_NAME" >/dev/null 2>&1; then
            echo "    started. Status: sv status $SERVICE_NAME   Log: $LOG_DIR/sv/current"
        else
            warn "runit is not running yet. Close Termux completely (type exit in every"
            warn "session) and open it again; the Hub then starts by itself."
        fi
    else
        touch "$svc/down"
    fi
else
    say "termux-services is not installed: using the restart loop instead"
    if [ "$configured" = 1 ]; then
        bash "$BOOT_SCRIPT" start-loop
    fi
fi

# --- 6. What next ----------------------------------------------------------------------------
if [ "$configured" = 0 ]; then
    cat <<EOF

Installed, but NOT started: finish the setup first (docs/SETUP-HUB.md, steps 5 to 7).
  1. Edit $CONFIG
     (your tailnet name, your GitHub login).
  2. Put the GitHub OAuth client id and secret in $SECRETS
     (nano $SECRETS) - on this device only, never in a chat.
  3. Run this script again: bash $REPO/hub/termux/install-hub-termux.sh
EOF
else
    cat <<EOF

Aevora Hub is installed and starting. Logs: $LOG_DIR/
Check it: aevora-hub status   (and the log above for "Aevora Hub: MCP 127.0.0.1:...")
EOF
fi
