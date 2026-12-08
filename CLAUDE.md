# Working rules for Aevora Hub

Owner: Dele. Read `PROJECT_STATE.md` first, then the parts of `docs/DESIGN.md` your task names.

## Hard rules

- No tool on any device may touch disks, partitions, formatting or mounting.
- Money: PURCHASE is blocked everywhere; no payment tool exists.
- Messages: SEND, POST, SHARE, CALL always need an approval card on the device, in every preset.
  The only exception is the ChatGPT hand-off in Full control, inside a grant approved on the device.
- Banking, wallet, password and authenticator apps: the agent refuses to read or act while one is
  in the foreground.
- No secrets in the repo or in chat. Real values go in git-ignored local config; commit `.env.example` only.
- Guardian categories and tiers come from `shared/guardian/taxonomy.json`. Do not invent new
  categories in code; add them to the taxonomy with a test.

## Git

- Branches `feat/`, `fix/`, `chore/`, `release/`; Conventional Commits.
- Never push to `main` directly; open a pull request.

## Checks

- Python: `python -m pytest -q` from the repo root (pytest only; no network in tests).
- Android: compiled and tested in GitHub Actions (`.github/workflows/android.yml`); this cloud
  session cannot download the Android SDK or Google/Gradle Maven artifacts.
