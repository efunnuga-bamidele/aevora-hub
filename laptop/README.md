# Aevora Hub: laptop adapter

Links Dele's Aevora laptop to Aevora Hub. It wraps **Aevora Agent** (`/usr/bin/aevora-agent-mcp`,
stdio MCP) with the official MCP Python client, and dials out to the Hub over the tailnet (wss),
like the phone. The Hub never connects in.

## What it can do

Only what Aevora Agent has, and only while you have switched Aevora Agent on for this session
(Control Centre tile, `aevora-agent on`). The adapter cannot switch it on. When it is off, every
request is answered "Aevora Agent is off on the laptop — switch it on there".

| Tool | Category · tier | Assistant (default) |
|---|---|---|
| `screenshot` | read_device · 1 | ask here, then KDE's own consent prompt |
| `list_windows` | read_device · 1 | ask |
| `focus_window` | open · 1 | ask |
| `click`, `type_text`, `press_keys` | tap / type_text · 3 | off until `input_tools = true`, then ask |

Before asking and again right before running, a request is refused while a banking, wallet,
password or authenticator window is open and not minimised (the Guardian's name check on each
window's app and title). There is no shell and no file, disk or settings tool.

## Approving

A notification with **Approve** and **Deny** appears. Approve counts only while the screen is
unlocked; no answer before the request expires (at most 2 minutes) is a denial. Each approval is
for that one request, exactly as shown. Typed text and keys are shown in the notification (kept
out of notification history) and never written to the log.

## Install

```bash
git clone https://github.com/efunnuga-bamidele/aevora-hub.git ~/aevora-hub
~/aevora-hub/laptop/install-laptop.sh
```

On the Hub host run `aevora-hub pair laptop --kind laptop` (in Termux on the tablet) and paste
the line of JSON it prints under the QR code when the installer asks. Get the line to the laptop
privately (Taildrop, say); it works once, within 10 minutes. The installer is user-level only: a venv in
`~/.local/share/aevora-hub-laptop/venv`, config in `~/.config/aevora-hub-laptop/config.toml`, a
systemd user unit `aevora-hub-laptop.service`. It does not change the system image and does not
need root. Keep the checkout where it is (the venv uses it); run the installer again after
`git pull`.

## Everyday

```bash
aevora-laptop status    # switch, pairing, preset, input tools
aevora-laptop off       # kill switch: drops the link and stays unlinked, across restarts
aevora-laptop on
journalctl --user -u aevora-hub-laptop
```

## Remove

`laptop/uninstall-laptop.sh` (keeps the device key and pairing) or `--purge` (deletes them too;
then remove `laptop` on the Hub as well).
