# Changelog

All notable changes are listed here. Versions follow SemVer once the first release ships.

## Unreleased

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
