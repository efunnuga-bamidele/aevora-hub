#!/data/data/com.termux/files/usr/bin/bash
# Start Aevora Hub in Termux: at boot (Termux:Boot runs ~/.termux/boot/aevora-hub, which runs
# this with "boot"), or by hand.
#
#   aevora-hub-boot.sh boot        wake lock, then start the Hub (runit service if
#                                  termux-services is set up, else the restart loop)
#   aevora-hub-boot.sh start-loop  start the restart loop in the background (one copy only)
#   aevora-hub-boot.sh stop-loop   stop the restart loop and its Hub
#   aevora-hub-boot.sh loop        the restart loop itself, in the foreground
#   aevora-hub-boot.sh start       start the Hub now: the runit service if it is set up, else
#                                  the restart loop (the Agent's "Start Hub" button runs this)
#   aevora-hub-boot.sh stop        stop the Hub until the next boot or start (the Agent's
#                                  "Stop Hub" button runs this)
#
# No root. Writes only the log and pid files under ~/.local/state/aevora-hub/.
set -uo pipefail

PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
HUB="${XDG_DATA_HOME:-$HOME/.local/share}/aevora-hub-host/venv/bin/aevora-hub"
LOG_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/aevora-hub"
LOG="$LOG_DIR/hub.log"
PIDFILE="$LOG_DIR/loop.pid"
SERVICE="$PREFIX/var/service/aevora-hub"
MAX_LOG_BYTES=$((5 * 1024 * 1024))
SELF="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"

mkdir -p "$LOG_DIR"

note() { printf '%s aevora-hub-boot: %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*" >> "$LOG"; }

wake_lock() {
    command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock
    return 0
}

loop_pid() {
    # The pid in the pid file, only if that process is still this loop (pids are reused).
    local pid
    [ -f "$PIDFILE" ] || return 1
    pid="$(cat "$PIDFILE" 2>/dev/null)"
    [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null || return 1
    tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -q 'aevora-hub-boot\.sh loop' || return 1
    echo "$pid"
}

rotate_log() {
    local size
    size="$(wc -c < "$LOG" 2>/dev/null || echo 0)"
    if [ "$size" -gt "$MAX_LOG_BYTES" ]; then
        mv -f "$LOG" "$LOG.1"
    fi
}

run_loop() {
    [ -x "$HUB" ] || { note "no $HUB: run install-hub-termux.sh"; exit 1; }
    local child=0 delay=5 started rc
    trap 'note "stopping"; [ "$child" -gt 0 ] && kill "$child" 2>/dev/null; wait; rm -f "$PIDFILE"; exit 0' TERM INT
    echo "$$" > "$PIDFILE"
    while true; do
        rotate_log
        note "starting the Hub"
        started="$(date +%s)"
        "$HUB" serve >> "$LOG" 2>&1 &
        child=$!
        wait "$child"
        rc=$?
        child=0
        # A Hub that ran for 5 minutes was healthy: start again quickly. One that keeps dying
        # (bad config, port in use) waits longer each time, up to 5 minutes.
        if [ $(( $(date +%s) - started )) -ge 300 ]; then
            delay=5
        else
            delay=$(( delay * 2 > 300 ? 300 : delay * 2 ))
        fi
        note "the Hub exited (code $rc); starting again in ${delay}s"
        sleep "$delay" &
        child=$!
        wait "$child"
        child=0
    done
}

start_loop() {
    local pid
    if pid="$(loop_pid)"; then
        echo "The Aevora Hub loop is already running (pid $pid). Log: $LOG"
        return 0
    fi
    nohup "$PREFIX/bin/bash" "$SELF" loop > /dev/null 2>&1 &
    echo "$!" > "$PIDFILE"  # now, so a second start right after this sees it
    echo "Aevora Hub started in a restart loop (pid $!). Log: $LOG"
}

stop_loop() {
    local pid
    if pid="$(loop_pid)"; then
        kill "$pid" && echo "Stopped the Aevora Hub loop (pid $pid)."
    fi
    rm -f "$PIDFILE"
}

boot() {
    wake_lock
    if [ -x "$SERVICE/run" ] && [ ! -e "$SERVICE/down" ] && command -v sv >/dev/null 2>&1 \
            && [ -f "$PREFIX/etc/profile.d/start-services.sh" ]; then
        note "boot: starting termux-services (runit starts the aevora-hub service)"
        # shellcheck disable=SC1091  # Termux's own file: sets SVDIR and starts runsvdir
        . "$PREFIX/etc/profile.d/start-services.sh"
    elif [ -e "$SERVICE/down" ]; then
        note "boot: the aevora-hub service is disabled ($SERVICE/down); not starting it"
    else
        note "boot: no runit service; starting the restart loop"
        start_loop > /dev/null
    fi
}

have_service() {
    [ -x "$SERVICE/run" ] && command -v sv >/dev/null 2>&1
}

start_hub() {
    wake_lock
    if have_service; then
        export SVDIR="$PREFIX/var/service"
        command -v service-daemon >/dev/null 2>&1 && service-daemon start >/dev/null 2>&1
        for _ in $(seq 1 10); do
            [ -e "$SERVICE/supervise/ok" ] && break
            sleep 1
        done
        if sv up aevora-hub; then
            note "start: runit service up"
            echo "Aevora Hub started (runit). Log: ${LOG_DIR}/sv/current"
        else
            echo "runit is not running yet. Close Termux completely (type exit in every session)"
            echo "and open it again; then tap Start Hub again."
            return 1
        fi
    else
        start_loop
    fi
}

stop_hub() {
    if have_service; then
        export SVDIR="$PREFIX/var/service"
        sv down aevora-hub && note "stop: runit service down" \
            && echo "Aevora Hub stopped. It starts again at the next boot (sv-disable aevora-hub keeps it off)."
    fi
    stop_loop
}

case "${1:-boot}" in
    boot) boot ;;
    loop) run_loop ;;
    start-loop) wake_lock; start_loop ;;
    stop-loop) stop_loop ;;
    start) start_hub ;;
    stop) stop_hub ;;
    *) echo "usage: $(basename "$0") [boot|start|stop|start-loop|stop-loop|loop]" >&2; exit 2 ;;
esac
