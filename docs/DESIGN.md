# Aevora Hub — Phase 1 design (draft for Gate 1 and Gate 2)

Status: **proposal, not built.** Nothing is coded or pushed until Dele says yes.
Date: 8 Dec 2026. Base: `aevora_` at `adde21f` (Release thirteen merge).

## 0. In one paragraph

Aevora Hub is one remote MCP connector that Claude can use from any chat (phone, tablet, PC).
Claude calls the Hub over HTTPS; the Hub checks who is calling, applies the per-device rules,
writes the audit row, and passes the request over your private Tailscale network to the device
that should act. Each device runs a small agent that **makes the final decision itself** and shows
a Guardian approval card on its own screen for anything risky. Phones and the tablet dial out to
the Hub, so they never open a port.

## 1. What I found that shapes the design

| # | Finding | Effect on the design |
|---|---|---|
| F1 | Claude's custom connectors are called **from Anthropic's cloud**, not from your phone. A Tailscale-only (private) address is unreachable for Claude. | The Hub needs **one public HTTPS front door** (just `/mcp` and the sign-in paths). Everything else stays private on the tailnet. |
| F2 | Claude's private-network option (MCP tunnels) is an Enterprise-only research preview. | Not available on Max. Use Tailscale Funnel or Cloudflare Tunnel instead (option B). |
| F3 | A public connector must have real sign-in. Claude supports OAuth (its own published client identity, or automatic registration). | Hub uses OAuth with **only your account allowed** (option C). |
| F4 | Today's Aevora Agent (`aevora-agent-mcp`) is **stdio only**, off by default, switched on per session by you; input tools wait on the ydotool decision (L4). | The Hub **wraps** it through a small laptop adapter. It cannot switch the Agent on for you, and click/type stay off until L4 is a yes. |
| F5 | ECHO's Guardian already has the right taxonomy: categories, tiers 0–5, presets, floors, single-use HMAC grants bound to exact arguments, kill switch, `audit.db`. It was ported *from* an Android Guardian, so it maps back cleanly. | Hub and Android Agent **reuse the same categories, tiers and floors** (one shared JSON taxonomy generated from `echo_core/guardian.py`). |
| F6 | Android: a sideloaded app that uses Accessibility hits "Restricted settings" (one-time manual allow). Samsung **Auto Blocker** blocks sideloaded installs. HyperOS (POCO X7) kills background services unless Autostart is on and battery is "No restrictions". | Covered in the setup guide; the app checks these on start and tells you which one is missing. |
| F7 | If the Hub lives on the laptop, phone and tablet are unreachable while the laptop sleeps. | Option A: start on the laptop, packaged as one container so it can move to an always-on box later. |
| F8 | The session's git proxy served `aevora_` **as a public repository**, while `PROJECT_STATE.md` says private. | Please check the repo's visibility. It decides where Hub code should live (Gate question 4). |

## 2. Options (Gate 1)

**A. Where the Hub runs**

| Option | Cost | For | Against |
|---|---|---|---|
| **A1 Laptop** (podman Quadlet, user service) — *recommended to start* | £0 | Simplest; laptop adapter is local; nothing new to buy | Phone/tablet control stops when the laptop sleeps |
| A2 Always-on mini box (Raspberry Pi 5 or similar) | ~£60–90 once | Always reachable; laptop can sleep | One more box to keep updated |
| A3 Small VPS | ~£4/month | Always on, no hardware | Your device control plane lives on rented hardware; more hardening |

**B. Public front door**

| Option | Cost | Notes |
|---|---|---|
| **B1 Tailscale Funnel** — *recommended* | £0 (all plans) | Same tool as the tailnet. Ports 443/8443/10000 only, HTTPS only, bandwidth-limited (fine for MCP's small JSON messages). URL is `https://<host>.<tailnet>.ts.net/mcp`. |
| B2 Cloudflare Tunnel | £0 + a domain (~£8/year) | More edge controls (WAF, Access). One more account and DNS to manage. |

**C. Sign-in for the connector**

| Option | Effort | Notes |
|---|---|---|
| **C1 GitHub OAuth, allowlist = your login only** — *recommended* | Low | FastMCP's GitHub OAuth proxy works with Claude's connector sign-in. No passwords stored by us. |
| C2 Self-hosted identity (Pocket ID / Authelia with passkey) | Medium–high | Fully yours, passkey-only. More to run and patch. |

**D. Android app**: Kotlin + Jetpack Compose, **one APK** for phone and tablet (tablet layout on
large screens), minSdk 31, installed from a GitHub Release with a SHA-256 checksum check.
Hub: **Python + FastMCP** (same language as ECHO, so the Guardian taxonomy and audit code are shared).

## 3. Architecture

```mermaid
flowchart LR
  C["Claude chat<br/>(phone · tablet · PC)"] -->|"HTTPS MCP + OAuth"| AC[Anthropic cloud]
  AC -->|"public HTTPS :443 /mcp only"| F["Tailscale Funnel<br/>(TailSocks on the tablet)"]
  F --> H["Aevora Hub in Termux on Tab S9 FE<br/>router · policy · audit · kill"]
  GH[GitHub OAuth] -.->|"sign-in, your login only"| H
  LA["Laptop adapter → aevora-agent-mcp<br/>(owner switches on)"] -->|"tailnet WSS, dials out, device-signed"| H
  P["Android Agent · POCO X7"] -->|"tailnet WSS, dials out, device-signed"| H
  T["Android Agent · Tab S9 FE"] -->|"tailnet WSS, dials out, device-signed"| H
  P --- PC["Guardian card on phone"]
  T --- TC["Guardian card on tablet"]
```

Request path for a risky action (for example, reply to a WhatsApp notification):

```mermaid
sequenceDiagram
  participant Claude
  participant Hub
  participant Phone as Android Agent (phone)
  participant You
  Claude->>Hub: tools/call reply_notification(device=phone, key, text)
  Hub->>Hub: OAuth ok · device online · pre-check SEND tier 3 → ask
  Hub->>Phone: ActionRequest (hub-signed, expires 120 s)
  Phone->>Phone: verify signature · floors · preset → ASK_FIRST
  Phone->>You: Guardian card: app, recipient, exact text
  You->>Phone: Approve
  Phone->>Phone: single-use grant bound to exact args → act
  Phone->>Hub: ActionResult (device-signed) + audit ref
  Hub->>Claude: "Sent on phone after your approval"
```

If nobody answers the card within 120 s the action is **denied**, and Claude is told
"waiting for approval on the phone timed out".

## 4. Security model

1. **Smallest public surface.** Only `/mcp` and the OAuth endpoints go through Funnel. The admin
   page, pairing and device sockets listen on the tailnet address only. Per-token rate limits.
2. **Who may call.** OAuth sign-in; the Hub accepts exactly one GitHub login. Short-lived tokens.
   `aevora-hub revoke` voids every token at once.
3. **Which devices are real.** Pairing by a QR code shown on the Hub's tailnet-only admin page and
   scanned on the device. The device makes an Ed25519 key pair in Android Keystore (cannot be
   exported); the Hub keeps the public key. Every request is signed by the Hub and every result by
   the device; request ids are single use, so replays are refused. Tailscale ACL: devices may reach
   the Hub's port, nothing else; the Hub never connects *into* a phone.
4. **Decided twice, final word on the device.** The Hub pre-checks (fast refusal), and the device
   decides again with its own copy of the rules. A compromised Hub still cannot skip a phone card.
5. **Same Guardian.** Categories and tiers as in `echo_core/guardian.py` (0 harmless … 5 never).
   Default preset on devices: **Assistant** (everything above tier 0 is reviewed). Operator needs
   the advanced setting *on the device*.
6. **Floors no preset can lift** (your rules made concrete):
   - **Money:** PURCHASE (tier 5) is blocked; no payment tool exists.
   - **Banking, wallet, password and authenticator apps:** the agent refuses to read or act while
     one is in the foreground (ECHO's package list + name heuristic, ported).
   - **Messages:** SEND, POST, SHARE and CALL are **always** an on-device card showing recipient and
     exact text, in every preset, with a single-use grant bound to that exact text.
   - **Disks and partitions:** no such tool exists on any device; the laptop adapter has a fixed
     tool allowlist and no shell.
   - **Device security:** settings changes, install/uninstall, accessibility or device-admin
     changes, factory reset: blocked in v1.
   - **Secret-looking text** (card numbers by Luhn, one-time codes): redacted from screen reads and
     never typed.
7. **Kill switches.** Phone/tablet: "Stop" on the persistent notification and a Quick Settings tile
   (stops the service, voids grants, logs it). Hub: `aevora-hub off` and a Control Centre tile.
   Laptop: the existing `aevora-agent off`. Claude side: the connector toggle in chat.
8. **Audit.** Hub `audit.db` uses ECHO's columns plus `device`, `request_id` and a hash chain
   (`prev_hash`) so edits show. Devices keep their own log and sync it. Like ECHO, the log holds
   generic words only, never message text or what was typed.
9. **Secrets never in chat or git.** OAuth client secret and Hub signing key live in
   `~/.config/aevora-hub/` (0600), passed by systemd credentials; the repo has `.env.example` only.
   Device keys never leave the device.
10. **Untrusted content.** Notification text and screen text can carry instructions aimed at Claude.
    Every result is marked as device content; the on-device card is the backstop.

## 5. What each device exposes (v1)

**Hub:** `list_devices` (online, battery, preset), `get_audit` (recent rows).

**Laptop** (through Aevora Agent, only while you have switched it on): `screenshot` (KDE's own
consent prompt), `list_windows`, `focus_window`. `click`, `type_text`, `press_keys` appear only
after the L4 ydotool decision.

**Phone and tablet:**

| Tool | Category · tier | Default (Assistant) |
|---|---|---|
| `device_status` | COMPUTE · 0 | allow |
| `list_notifications` | READ · 1 | ask; sensitive apps hidden |
| `open_app` | OPEN · 1 | ask |
| `read_screen` (accessibility text) | READ · 1 | ask; refused over sensitive apps |
| `screenshot` | READ · 1 | ask |
| `tap`, `scroll`, `back`, `home` | TAP · 3 | ask |
| `type_text` | TYPE_TEXT · 3 | ask, exact text on card |
| `list_files`, `get_file` (Aevora Share folder only) | READ · 1 | ask |
| `put_file` (Aevora Share folder only) | WRITE · 2 | ask |
| `reply_notification` | SEND · 3 | **always** ask (floor) |
| `delete_file` (Aevora Share only) | DELETE · 4 | always ask |
| settings, install, payments | 4–5 | blocked |

Files use one folder you pick once (Android's storage picker), not "all files" access.

## 6. Contracts

```text
ActionRequest  { id, device, tool, args, category, tier, issued_at, expires_at, hub_sig }
ActionResult   { id, status: done|denied|blocked|expired|error, result, device_sig, audit_ref }
Heartbeat      { device, battery, preset, kill: bool, app_version, sig }
```

One `shared/protocol/schema.json` and one `shared/guardian/taxonomy.json` feed both the Python
and Kotlin code, with a test that fails if either drifts from `guardian.py`.

## 7. File tree (proposed)

```text
aevora-hub/                       # new repo, or hub/ in aevora_ (Gate question 4)
  hub/aevora_hub/  server.py router.py policy.py audit.py devices.py pairing.py laptop_adapter.py
  hub/tests/
  hub/Containerfile  hub/aevora-hub.container (Quadlet)
  android/app/src/main/java/org/aevora/agent/
    service/  AgentService.kt  AgentAccessibilityService.kt  NotificationService.kt
    link/     HubLink.kt  Signing.kt
    guardian/ Guardian.kt  Floors.kt  Grants.kt  AuditLog.kt
    ui/       ApprovalActivity.kt  PairingScreen.kt  KillTile.kt
  shared/protocol/schema.json  shared/guardian/taxonomy.json
  docs/  SETUP.md  RUNBOOK.md  ADR/0001-hub-host.md 0002-front-door.md 0003-sign-in.md 0004-device-trust.md
  .github/workflows/  ci.yml (lint, test)  release-apk.yml (signed APK + checksum)
  PROJECT_STATE.md  CHANGELOG.md  README.md  .env.example
```

## 8. Phases, effort and usage

| Phase | Work | Agent runs | Your time | Running cost |
|---|---|---|---|---|
| 1 Design | This document | 0 | Read, answer 4 questions | £0 |
| 2 Android Agent | 3 slices: (a) app shell, pairing, tailnet link, status, notifications; (b) accessibility actions, approval cards, floors; (c) files, kill switch, signed release | 3 builder + 1 security review | ~1 h: install APK, allow restricted settings, test on both | £0 |
| 3 Hub | 2 slices: (a) MCP server, GitHub sign-in, Funnel, device router, audit; (b) laptop adapter, per-device rules, kill | 2 builder + 1 security review | ~45 min: GitHub OAuth app, `tailscale funnel`, add connector | £0 (A1) |
| 4 Tests + guide | Fake-device end-to-end tests, `SETUP.md` | 1 lighter run | Follow the guide once | £0 |

About **8 agent runs** in total, one at a time, each sized to finish well inside its context budget,
spread over 2–3 days so Max 5x limits stay comfortable. Phase 2 starts by fixing the protocol schema
and a tiny fake Hub, so the app can be tested before the real Hub exists.

## 9. Tests

- **Hub (pytest):** policy matrix (every category × preset × floor), signature checks, replay and
  expiry refusal, only-your-login sign-in, kill switch refuses all calls, audit hash chain.
- **Android (JUnit + Robolectric):** floors, grants bound to exact args, signature checks, card
  timeout = deny, kill tile voids grants.
- **End to end:** a fake device client drives the Hub; manual checklist on the POCO X7 and Tab S9 FE.

## 10. Risks and open points

- Funnel hostnames appear in public certificate logs, so the URL is findable: sign-in and rate
  limits must hold on their own (they are designed to).
- Accessibility can be switched off by HyperOS or One UI updates; the app shows a clear banner.
- Google Play Protect will warn about a sideloaded accessibility app; expected, and explained in
  the guide.
- KDE Connect stays as it is for ECHO's phone hand-offs; the Hub does not use it (no on-phone
  approval, no accessibility).
- L4 (ydotool) remains your separate decision for laptop input.

## 11. Decisions (Gate 1, Dele, 8 Dec 2026)

Requirement: keep working while the laptop is away, asleep or off; completely free; no usage caps.

| Decision | Choice | Why | Trade-off accepted |
|---|---|---|---|
| Hub host | **Tab S9 FE**, Hub in Termux, kept on charge at home | Stays on when the laptop is off; £0 | Android may stop Termux: battery Unrestricted, Samsung "Never sleeping apps", start-on-boot script; Hub shows its uptime in `list_devices` |
| Front door | **Tailscale Funnel via TailSocks** (F-Droid, no VPN slot needed) | Free with no domain; the official Android app cannot run Funnel | Third-party build terminates TLS, so it can see short-lived OAuth tokens. It **cannot** forge device signatures or answer approval cards. Pin the version and check the F-Droid signature |
| Sign-in | GitHub OAuth, your login only | Low effort, nothing stored | Depends on your GitHub account's 2FA |
| Code | New **public** repo `efunnuga-bamidele/aevora-hub` | Your choice | gitleaks secret scan in CI; tailnet name, Hub URL and GitHub login live only in local config |
| Laptop | Laptop adapter dials out to the Hub like the phone | Symmetric; the Hub never connects into any device | Laptop tools simply show "offline" while it sleeps |
| Phone | Agent only, not a host | Moves networks; HyperOS stops background apps; battery | — |

Fallback if the tablet proves unreliable: the Hub is one portable folder, so it can move to the laptop
(official Funnel) or a free cloud VM without code changes.

"No usage caps" does not lift the safety floors: money stays blocked and every message still needs your
approval on the device, as set in the rules.

Added effort: one small slice in Phase 3 (Termux packaging, start-on-boot, TailSocks setup in `SETUP.md`).

## 12. Send to ChatGPT hand-off (Dele, 8 Dec 2026)

One Hub feature with a **Send mode** toggle. No OpenAI API. The ChatGPT app must be installed and
signed in on the device used for "Ask me"; Google Chrome with Claude in Chrome on the laptop for
"Full control".

### Ask me (default, ordinary use of ChatGPT)

1. Claude calls `chatgpt_handoff(prompt, device?)`.
2. The Android Agent opens the ChatGPT app with the prompt in the message box (share intent; if the
   app ignores it, paste into the box through accessibility). Card: "Prompt ready, press Send".
   The agent never presses Send in this mode.
3. When the reply is ready, Dele taps ChatGPT's own **Copy** button, then **Bring back** on the
   Aevora card or notification.
4. Bring back opens a small Aevora window (Android only lets the app in front read the clipboard),
   shows the first lines for a glance, and on **Send to Claude** passes the text to the Hub.
   Claude collects it with `chatgpt_reply(handoff_id)`, which waits up to 10 minutes.
5. Clipboard text is read once, only at that tap; secret-looking text is refused, as everywhere.

Guardian: OPEN + TYPE_TEXT for step 2; READ_DEVICE for step 4, approved by the tap itself.

### Full control (off by default)

Claude in Chrome on the laptop types the prompt on chatgpt.com, presses Send, waits for the reply,
reads it and continues.

- **Turning it on** shows a warning on the device, every time: *Full control conflicts with OpenAI's
  terms (no automatic or programmatic extraction of output) and could put your ChatGPT account at
  risk.* Dele must confirm each time; there is no "don't ask again".
- **Grant**, chosen on that card: *for this task* (one task id) or *for a set time* (15 min, 1 h,
  2 h, 4 h max). Kill switch and expiry end it. Off again afterwards.
- **Daily auto-send limit**: default 10, changed only on the device.
- **Log**: every prompt and reply, encrypted at rest on the tablet, 30 days, viewable and clearable
  on the device, never committed. `audit.db` keeps its usual generic row.
- **Fallback to Ask me** when anything is unexpected: message box, Send button or reply area not
  found, a sign-in or "verify you are human" page, a rate-limit message, or no finished reply within
  120 s. Claude stops and switches to Ask me; it never solves CAPTCHAs.

How the Hub keeps Full control honest. Claude in Chrome acts in the browser directly, so its clicks
do not pass through the Hub. The Hub is therefore a gate Claude must use, not a wall:

| Tool | What it does |
|---|---|
| `chatgpt_fullcontrol_claim(task_id, prompt)` | Returns a single-use send slot only if a grant is active, the daily count is under the limit and the prompt passes the floors; otherwise returns "use Ask me" |
| `chatgpt_fullcontrol_record(slot, reply or fallback_reason)` | Writes the log row and closes the slot |

The connector's instructions tell Claude to send nothing in Full control without a slot. Limits:
the Hub cannot stop a Claude in Chrome click that skips the gate, and Full control works only while
the laptop is on with Chrome open. (A Hub-enforced alternative, the Android Agent driving the
ChatGPT app on the tablet, remains possible later.)

To check in Phase 3: Claude in Chrome needs Google Chrome itself, not Chromium or other
Chromium-based browsers. On Aevora that means Chrome installed so its native messaging works
(an RPM in the image rather than a Flatpak).

### Effort

+1 builder slice in Phase 3 (hand-off tools, Bring back window, warning and grant card, encrypted
log), covered by the existing security review. Total about 9 agent runs.
