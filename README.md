# Aevora Hub

One Claude connector that can act on Dele's devices: the Aevora laptop, a POCO X7 phone and a
Galaxy Tab S9 FE tablet. Every risky action is approved on the device that performs it.

- Design and decisions: [`docs/DESIGN.md`](docs/DESIGN.md)
- Where things stand: [`PROJECT_STATE.md`](PROJECT_STATE.md)
- Changes: [`CHANGELOG.md`](CHANGELOG.md)

## Layout

| Path | What |
|---|---|
| `shared/` | Protocol schema and the Guardian taxonomy shared by Hub and Android Agent |
| `android/` | Android Agent (Kotlin, one APK for phone and tablet) |
| `hub/` | Aevora Hub (Python, FastMCP), runs in Termux on the tablet |
| `tools/fakehub/` | A small fake Hub for testing the Android Agent before the real Hub exists |

## Ground rules

- No tool on any device touches disks or partitions.
- Nothing that moves money is automated. Nothing that sends a message runs without approval on the device.
- No secrets in this repository: real values live in local config files that are git-ignored.
  CI runs a secret scan on every push.

## Status

Phase 2 (Android Agent) in progress. Not ready for use.
