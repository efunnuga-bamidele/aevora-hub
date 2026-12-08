# Aevora Hub: project state

Last updated: 8 Dec 2026. Read this first in any new session.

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
| 2 Android Agent | In progress: slice (a) shared protocol + fake Hub, then app shell, pairing, link, status, notifications |
| 3 Hub | Not started |
| 4 Tests + setup guide | Not started |

## Build environment note

The cloud build session cannot reach Google Maven, Maven Central, the Gradle plugin portal or the
Android SDK download site, so Android code is compiled and tested in GitHub Actions (`android.yml`).
Python parts (`shared/`, `tools/fakehub/`, `hub/`) are tested locally with pytest.
