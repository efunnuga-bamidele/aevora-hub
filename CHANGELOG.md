# Changelog

All notable changes are listed here. Versions follow SemVer once the first release ships.

## Unreleased

## 0.1.6

- fix(hub): the `screenshot` tool returns the picture as an MCP image plus one text line, no longer the whole result with its ~1.5 MB of base64 as text, which stalled and truncated the Claude connection. A screenshot over 900 KB decoded is an error ("screenshot too large (N KB); update Aevora Agent on the device"). The Hub accepts `image_base64` + `format` and the legacy `png_base64`.
- fix(android): a screenshot is JPEG (quality 75), long side at most 1080 px (was PNG, 1280 px), and its result is `{package, width, height, format: "jpeg", image_base64}`. The checks around the capture are unchanged.

## 0.1.5

- fix(android): a large result (a screenshot is about 1 MB) no longer crashes the agent. Android Keystore's Ed25519 accepts only small inputs, so the device now signs its messages with signature scheme v2: `"aevora-sig-v2\n"` + SHA-256 of the canonical JSON (46 bytes). Update the Hub first: it accepts v2 and the old (legacy) signature, so 0.1.4 devices keep working.
- fix(android): nothing a tool or its answer throws can crash the agent (and switch off its accessibility service). The action is answered `error` with only the exception's class, e.g. "the device could not answer (SignatureException)"; if even that cannot be signed it is dropped and the Hub times out.
- feat(android): a "Last error" card on the main screen (time, tool and exception class only) with a Clear button.
- fix(hub): device signatures are accepted in scheme v2 or legacy.

## 0.1.4

- fix(android): after an approval card closes, the action waits (up to 3 s) for the screen to settle: a readable app window of another app in front and no agent window focused or active. HyperOS briefly reports the closing card, or no window at all, as in front, which refused approved actions. The checks after the wait are unchanged and still refuse if it never settles.
- fix(android): the agent starts again after an app update (`MY_PACKAGE_REPLACED`), unless the kill switch is on or the device is not paired.

## 0.1.3

- fix(android): the app in front is read from the accessibility window list (focused window first, then active; accessibility overlays ignored; no stale fallback). Unreadable windows mean "unknown" and the agent refuses, including for files, notifications and the ChatGPT hand-off.
- fix(android): a banking, wallet, password or authenticator app that is active beside the focused window still blocks every tool, and is never named in a refusal ("a protected app").
- fix(android): refusals about the app in front say what the device saw (package and window class names only).
- fix(android): the approval card closes and leaves its task however it ends (approved, denied, expired, cancelled, kill switch); taps and swipes never land on an agent window.
- fix(android): notification access shows "On, but not started" with a Restart reader button; the tool says "notification reader not started" in that case. The banking list keeps a Review button on the checklist.
- fix(laptop): pairing points at `aevora-hub pair laptop --kind laptop` on the Hub host, not the old admin page.
- feat(android): new app theme (brand purple, light and dark), status cards on the main screen, grouped setup checklist, and a restyled approval card (risk badge, arming bar, pinned Deny / Approve). Approval safety behaviour unchanged.

### Earlier unreleased items

- feat(android): Setup checklist screen (from the main screen; opens once after the first launch): green / amber / red rows with a reason and one fix button for the apps the setup needs (Termux, Termux:Boot, Termux:API, TailSocks `io.github.bropines.tailscaled`, Tailscale, ChatGPT; store pages only, no install permission), notification access, accessibility, screen lock, battery optimisation, banking picklist, pairing and the link; re-checked on resume and every 10 s.
- feat(android): on the Hub host, the checklist reads `http://127.0.0.1:8712/health` and offers four tap-only Termux buttons (Install / update Hub, Start Hub, Stop Hub, Hub status) that send Termux's RUN_COMMAND with a fixed allow-list of commands; a source-scan test keeps the sender out of everything the Hub can reach.
- feat(hub): `GET /health` on the admin port (version, uptime, off, devices online and paired; no names); `aevora-hub-boot.sh start|stop` for the runit service or the restart loop.
- feat(hub): typed MCP device tools (`open_app(device, package)`, `tap(device, node_id|x,y)`, `put_file(device, path, base64, overwrite)` and the rest) with the exact arg names the Android handlers read, checked by a Kotlin-to-Python parity test; a waiting request is cancelled when the Hub is switched off.
- feat(hub): a GitHub login outside `allowed_github_logins` is refused at the token step, not only on use; FastMCP's OAuth state lives encrypted in `<state_dir>/oauth/`; the audit log keeps its newest row id and hash in `<state_dir>/audit_head`, so a deleted last row is detected.
- feat(hub): `aevora-hub export FILE` switches the Hub off ("moved") and writes a passphrase-encrypted bundle (scrypt, AES-256-GCM) of its state; `aevora-hub import FILE [--replace]` loads it with checked extraction, leaves the Hub off until `aevora-hub on`, and prints the Tailscale steps.
- fix(android): acting tools refused on SystemUI, VPN, certificate, MIUI permission, Xiaomi Market and Settings-search screens, and while a system window is active; `screenshot` always asks; one-time codes caught across line breaks, title and text together, screen labels and their values, Portuguese and sign-in wording, spaced digits and codes in edit fields; kill returns at once; an obscured Approve says what is covering it.
- fix(protocol): an ActionRequest may be issued up to 60 s ahead of the device clock (was 30 s), the same window as a Heartbeat.
- feat(android): Aevora Share folder tools `list_files`, `get_file`, `put_file`, `delete_file` over a folder the owner picks with the Storage Access Framework (persisted grant, no broad storage permission); paths stay inside the folder (absolute, `..` and percent-encoded `..` refused); 5 MB limit, base64; `put_file` replaces a file only with `overwrite=true`, shown on the card; `delete_file` deletes files only and always asks.
- feat(android): `screenshot` through the accessibility service, PNG at most 1280 px on the long side; refused while a sensitive app or the agent is in front, re-checked right before and after the capture; card "Take a screenshot of <app>".
- feat(android): the pairing box enables Pair only for a pairing code, and says "That isn't a pairing code. Scan the QR shown on your Hub." for anything else.
- ci: signed release APK and GitHub release from `release/vX.Y.Z` branches (`release.yml`, `docs/RELEASE.md`); signing only from GitHub secrets.
- feat(android): on-device approval cards for Guardian `ask_first` (heads-up "Approvals" notification, optional full-screen intent; Approve only when unlocked; single-use Keystore-HMAC grants bound to request id, tool and exact args; 120 s no-answer deny; one card at a time, 5 queued, then "busy"; generic audit log).
- feat(android): `list_notifications` through a NotificationListenerService, hiding sensitive apps and redacting secret-looking text.
- feat(android): banking and payment apps picklist (launcher apps only), joined with the taxonomy heuristic wherever Guardian checks for sensitive apps.
- fix(android): a Stop or kill that arrives while the agent service is starting leaves no link open.
- ci(android): the debug APK is uploaded as `aevora-agent-debug`, with its SHA-256 in the job summary.
- docs: Phase 1 design (`docs/DESIGN.md`), project state, README.
- ci: secret scan (gitleaks) on every push and pull request.
- feat: shared Guardian taxonomy (`shared/guardian/taxonomy.json`), device protocol schema with Ed25519 signing and replay guard, and a fake Hub for device testing (`tools/fakehub`).
- fix(guardian): tier-3 floor (actions others can see are always reviewed, except an approved Full-control hand-off) ported from ECHO into the taxonomy and `decide()`; `sync_taxonomy.py` checks it.
- fix(guardian): a phone number being texted or called is a destination, not a secret (`destination_args`, `decide(tool=...)`); the message text is still checked.
- fix(protocol): Heartbeat carries signed `issued_at` and `seq`; the fake Hub refuses replays and clock skew over 60 s.
- fix(protocol): PairAccept carries `device_pubkey` and `device_name`; the device refuses unless the key is its own.
