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
| 3 Hub | Approved by Dele 8 Dec 2026 to start after the Phase 2 review; includes moving the Hub between tablet, phone, laptop or cloud (export/import, fixed `aevora-hub` tailnet name) |
| 4 Tests + setup guide | Not started |

## Build environment note

The cloud build session cannot reach Google Maven, Maven Central, the Gradle plugin portal or the
Android SDK download site, so Android code is compiled and tested in GitHub Actions (`android.yml`).
Python parts (`shared/`, `tools/fakehub/`, `hub/`) are tested locally with pytest.

## Device notes

- Galaxy Tab S9 FE: test build installed 8 Dec; Keystore gives a hardware Ed25519 key.
- Not yet tried on a device: accessibility actions, approval card UI, system-window refusal on One UI / HyperOS.
