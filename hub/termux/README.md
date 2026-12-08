# Aevora Hub in Termux

Runs the Hub on an Android tablet or phone. The step-by-step guide for setting up a device is
[`docs/SETUP-HUB.md`](../../docs/SETUP-HUB.md); this page says what the scripts do.

| File | What it does |
|---|---|
| `install-hub-termux.sh` | Installs or updates everything, then starts the Hub once the config is filled in. Safe to run again. |
| `aevora-hub-boot.sh` | Starts the Hub: `boot` (what Termux:Boot runs), `start` and `stop` (runit service if set up, else the restart loop; the Agent's Start Hub and Stop Hub buttons run these), `start-loop`, `stop-loop`, `loop`. |

## What the installer does

1. Checks it runs in Termux as the normal user (it never uses root).
2. `apt-get update`, a full upgrade that keeps your changed config files (skip it with
   `AEVORA_HUB_SKIP_UPGRADE=1`), then installs `python python-pip python-ensurepip-wheels git
   clang rust termux-services`, and then `python-cryptography python-rpds-py`.
3. Clones the repository into `~/aevora-hub`, or fast-forwards it if it is clean and on the
   branch (`main` by default; `AEVORA_HUB_BRANCH`, `AEVORA_HUB_REPO_URL`, `AEVORA_HUB_DIR` change
   this).
4. Makes the venv `~/.local/share/aevora-hub-host/venv` with `--system-site-packages`, so
   Termux's compiled `cryptography` (with `cffi`) and `rpds-py` are used rather than rebuilt.
   It makes the venv again if Termux's Python version changes. Then
   `pip install -e ~/aevora-hub[hub]`. Termux has no package for `pydantic-core` or
   `watchfiles`, so pip compiles them with Rust the first time (20 to 60 minutes).
   `ANDROID_API_LEVEL` is set from `getprop` for that build. Links `$PREFIX/bin/aevora-hub`.
5. Writes `~/.config/aevora-hub/config.toml` from `hub/config.example.toml` **only if it does not
   exist**, with `oauth_secret_file` pointing at `~/.config/aevora-hub/github-oauth.toml`, which
   it creates empty (mode 600) only if absent. It never writes a secret.
6. Writes `~/.termux/boot/aevora-hub` (Termux:Boot runs it at start-up) and takes
   `termux-wake-lock`.
7. Starts the Hub, but only when the config no longer holds the example values and the secrets
   file has a `client_secret`:
   - with termux-services: the runit service `$PREFIX/var/service/aevora-hub` (`run` runs
     `aevora-hub serve`; `finish` waits 10 s before runit starts it again; the log goes through
     `svlogd` into `~/.local/state/aevora-hub/sv/current`);
   - without it: a restart loop (`aevora-hub-boot.sh start-loop`), one copy only, backing off
     from 5 s to 5 minutes while the Hub keeps failing; log `~/.local/state/aevora-hub/hub.log`.

Everything it writes is under `$HOME` or `$PREFIX`. It does not touch shared storage.

## Everyday commands

```sh
sv status aevora-hub                 # runit: is it running?
sv restart aevora-hub                # after editing the config
sv down aevora-hub                   # stop until the next boot
sv-disable aevora-hub                # stop and do not start at boot
tail -f ~/.local/state/aevora-hub/sv/current
aevora-hub status                    # switched on or off (the Hub's own kill switch)
aevora-hub pair phone                # one-time pairing code (QR + text line) for a device
aevora-hub pair tablet --local       # ... for the Agent on this Hub device (127.0.0.1)
aevora-hub pair phone --replace      # a new device under a name already paired
```

Pairing codes come only from `aevora-hub pair` in Termux: the admin page is read-only, and no
port gives out a code (any Android app can reach the Hub's loopback ports). A code works once,
within 10 minutes, for the name given. See step 9 of `docs/SETUP-HUB.md`.

Without termux-services: `bash ~/aevora-hub/hub/termux/aevora-hub-boot.sh stop-loop` (or
`start-loop`), log in `~/.local/state/aevora-hub/hub.log`.

## Updating

```sh
cd ~/aevora-hub && git pull --ff-only
bash ~/aevora-hub/hub/termux/install-hub-termux.sh   # reinstalls and restarts the Hub
```

## Not checked on a device yet

These scripts were written and syntax-checked off-device. See the list at the end of
`docs/SETUP-HUB.md` for what to confirm the first time.
