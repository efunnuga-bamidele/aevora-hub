# Aevora Hub: project state

Last updated: 8 Dec 2026 (end of Phase 2). Read this first in any new session.

## Decisions (Gate 1, 8 Dec 2026)

- Hub runs in Termux on the Galaxy Tab S9 FE (kept on charge at home), so it works while the laptop is off.
- Public front door: Tailscale Funnel through TailSocks (F-Droid). Everything else tailnet-only.
- Connector sign-in: GitHub OAuth, one allowed login.
- Repository: `efunnuga-bamidele/aevora-hub`. Created **private** on 8 Dec because this build session
  can only create private repositories; Dele intends it to be public and can switch it in
  GitHub Settings > General > Danger Zone > Change visibility.
- Send to ChatGPT hand-off: added to the design (section 12), Phase 3. Full control carries an
  OpenAI Terms of Use risk, noted in the design.

## Phases

| Phase | State |
|---|---|
| 1 Design | Done: `docs/DESIGN.md` |
| 2 Android Agent | Done 8 Dec 2026: protocol, Guardian parity, pairing, link, approval cards, notifications, screen tools, files, screenshot, release workflow; security review + re-review, three fix rounds (PRs #2–#8). Low leftovers tracked in an issue |
| 3 Hub | In progress. Slice (a) Hub core: PR #10 (`feat/hub-core`). Slice (b) on `feat/hub-move`: typed MCP tools with Kotlin arg parity, sign-in refused at the token step, OAuth state and audit head in `state_dir`, `aevora-hub export`/`import` to move the Hub (fixed `aevora-hub` tailnet name). Slice (d) on `feat/hub-termux`: laptop tools on the Hub (refused for the wrong device kind), Termux install + Termux:Boot scripts (`hub/termux/`), `docs/SETUP-HUB.md`; not yet tried on a device. Open: device-side cancel of an approval card when the Hub moves (needs a protocol message); the Hub host's own Android Agent cannot reach the tailnet device URL under TailSocks (needs a loopback pairing option) |
| 4 Tests + setup guide | Not started |

## Build environment note

The cloud build session cannot reach Google Maven, Maven Central, the Gradle plugin portal or the
Android SDK download site, so Android code is compiled and tested in GitHub Actions (`android.yml`).
Python parts (`shared/`, `tools/fakehub/`, `hub/`) are tested locally with pytest.

## Device notes

- Galaxy Tab S9 FE: test build installed 8 Dec; Keystore gives a hardware Ed25519 key.
- Not yet tried on a device: accessibility actions, approval card UI, system-window refusal on One UI / HyperOS.
