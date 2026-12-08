# Aevora Hub device protocol v1

`schema.json` (JSON Schema 2020-12) defines every message. Python reference:
`shared/aevora_shared/protocol.py`. The Kotlin side must produce the same bytes.

## Signing

Signed messages and their one signature field: ActionRequest `hub_sig`, ActionResult
`device_sig`, Heartbeat `sig`, PairRequest `sig` (device key), PairAccept `hub_sig`,
HandoffReply `sig` (device key), FullControlGrant `sig` (device key).
PairingPayload (the QR) and Error are unsigned.

- Algorithm: Ed25519 (RFC 8032, pure, no pre-hash) over the signed bytes of one of two schemes:
  - **v2** (devices from 0.1.5): the 14 ASCII bytes `aevora-sig-v2` plus a newline (`\n`),
    followed by the 32 raw bytes of SHA-256 over the canonical bytes below: 46 bytes whatever the
    message size. Android Keystore's Ed25519 refuses inputs above about 16 KiB, and a screenshot
    result is about 1 MB.
  - **legacy** (devices up to 0.1.4, and the Hub's own ActionRequest and PairAccept): the
    canonical bytes themselves.
- The device signs its kinds (ActionResult, Heartbeat, PairRequest, HandoffReply,
  FullControlGrant) with v2. The Hub signs its kinds legacy.
- Verifiers (the Hub for device messages, the device for Hub messages) accept a signature under
  either scheme. The two cannot be confused: canonical bytes are a JSON object and always begin
  with `{`, while v2 signed bytes begin with `a`.
- Parity: `shared/tests/fixtures/parity.json` `signature_v2_vectors` (one with a body over 1 MiB,
  built from its `fill`) and `handoff_vectors` (`signed` is v2, `signed_legacy` legacy).
- Public keys (32 bytes) and signatures (64 bytes): base64url, **no padding** (43 and 86 chars).
- Times: whole Unix seconds (integers). An ActionRequest lives at most 120 s
  (`expires_at - issued_at <= 120`); its `id` is accepted once.

## Canonical form

1. Drop the message's signature field (top level only). Every other field is signed.
2. Write JSON with:
   - object keys sorted by Unicode code point, at every depth (all protocol keys are ASCII);
     arrays keep their order;
   - no whitespace: `,` between items, `:` between key and value;
   - strings: non-ASCII characters as raw UTF-8, never `\u` escapes. Escape only `"` as `\"`,
     `\` as `\\`, U+0008 `\b`, U+000C `\f`, U+000A `\n`, U+000D `\r`, U+0009 `\t`, and every
     other U+0000 to U+001F as `\u00xx` (lowercase hex). `/`, U+007F and U+2028 stay raw;
   - numbers: integers only, plain decimal (`-` for negatives). Messages containing a
     non-integer number are refused, so float formatting never matters;
   - `true`, `false`, `null` as literals.
3. Encode as UTF-8. Legacy signs those bytes; v2 signs the prefix and their SHA-256 (above).

## Test vector (TEST ONLY)

The seed is the published RFC 8032 section 7.1 TEST 1 value. It is public and must never be
used for anything but this test. Asserted in `shared/tests/test_protocol.py`.

```text
seed (hex)          9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60
public (base64url)  11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo
kind                ActionRequest
```

Message (before signing):

```json
{"id": "req-0001-test", "device": "dev-test", "tool": "type_text",
 "args": {"text": "Olá \"Hub\"\n"}, "category": "type_text", "tier": 3,
 "issued_at": 1765152000, "expires_at": 1765152120}
```

Canonical bytes (UTF-8; `á` is `c3 a1`):

```text
{"args":{"text":"Olá \"Hub\"\n"},"category":"type_text","device":"dev-test","expires_at":1765152120,"id":"req-0001-test","issued_at":1765152000,"tier":3,"tool":"type_text"}
```

`hub_sig` (base64url):

```text
wEDRQw6hbSzwIc9lT25Atzb0whnDOcYGO_sKDZ7bfy2p6R7R4TNsCQJ7Oqke5FOShcVv1F66DnENMaNltqyaCw
```

## Heartbeat freshness

Heartbeat carries `issued_at` (Unix seconds) and `seq` (integer >= 0), both signed. The Hub keeps
the last accepted `seq` per paired device and refuses a Heartbeat whose `seq` is not above it, or
whose `issued_at` is more than 60 s from the Hub clock in either direction. A device must send a
higher `seq` each time (it may restart from a persisted counter, never from a lower one).

## ActionRequest refusals

The device's replay guard (`ReplayGuard`, same rules in Python and Kotlin) checks every signed
ActionRequest for this device before Guardian sees it, in this order:

| Reason | When | Device answers |
| --- | --- | --- |
| `lifetime` | `expires_at - issued_at` is negative or above 120 s | `blocked`, reason `lifetime` |
| `future` | `issued_at` is more than 60 s ahead of the device clock (the same 60 s a Heartbeat may be off the Hub clock) | `blocked`, reason `future` |
| `expired` | the device clock has reached `expires_at` | `expired`, reason `expired` |
| `before_link_start` | `issued_at` is more than 5 s before the current link session started (the device persists that time; ids seen before a restart are forgotten, so older requests are not run) | `blocked`, reason `before_link_start` |
| `replayed` | the id was already accepted and has not expired | nothing: dropped unanswered |
| `full` | 4096 unexpired ids are remembered | `blocked`, reason `full` |

A Hub that sees `future` or `before_link_start` should check its clock and issue a fresh request.

## Pairing binding

PairAccept is `{device_id, device_pubkey, device_name, hub_sig}`; the last two echo what the Hub
stored from the PairRequest. The device checks `hub_sig` against the Hub key from the QR and that
`device_pubkey` equals its own public key, and abandons pairing otherwise.

## Socket frames

Every frame is an Envelope `{"type": ..., "msg": {...}}`; `type` is one of `pair_request`,
`pair_accept`, `heartbeat`, `action_request`, `action_result`, `handoff_reply`, `error`. A new device sends
`pair_request`; a paired device starts with a `heartbeat`, which identifies it on that connection.

## Send to ChatGPT hand-off (DESIGN section 12)

Two device tools, sent as ordinary ActionRequests, and one new device-to-Hub message.

**`chatgpt_open`** (category `type_text`, so a card in every preset that allows it). Args
`{"handoff_id": <messageId>, "prompt": <string>}`. The device opens the ChatGPT app with the
prompt in the message box and shows "Prompt ready in ChatGPT, press Send" with a **Bring reply
back** button; it never presses Send. It answers the ActionRequest as usual (`done` once the prompt
is in the box, or `denied` and so on); `result` may be `{}`.

**`handoff_reply`** (Envelope type) carries a **HandoffReply**, sent when the owner taps Bring
reply back, on the connection the device is already identified on:

```json
{"handoff_id": "<from chatgpt_open args>", "device": "<this device's id>",
 "text": "<latest reply, up to 100000 chars>", "issued_at": <unix seconds>, "sig": "<device key>"}
```

The Hub checks, in order: the device id is the one this connection is identified as; `sig`
verifies with the paired key; `issued_at` is within 60 s of the Hub clock; `handoff_id` is waiting
on this device (one reply each, so a replay is ignored). A frame failing the schema (a missing
`sig`, say) closes the connection like any invalid frame; any other refusal is logged and the
message ignored. The reply is then accepted with every line that looks secret hidden: a line the
Guardian secret-text floor (`looks_secret`) flags on its own, and both lines of an adjacent pair
it flags only when read together, are replaced by `[hidden]`. The Hub sends nothing back.

**`fullcontrol_grant`** (category `ai_handoff`, tier 3: always a card). Args
`{"scope": "task:<id>" | "minutes:15|60|120|240"}`. The card shows the OpenAI Terms of Use warning
every time. If the owner approves, the ActionResult has status `done` and `result` is a
**FullControlGrant**, signed on its own with the device key:

```json
{"request_id": "<the ActionRequest id>", "device": "<this device's id>", "scope": "minutes:60",
 "issued_at": <unix seconds>, "expires_at": <at most issued_at + 4 h>, "daily_limit": 10,
 "sig": "<device key>"}
```

The device may narrow the scope (any valid scope is accepted) and sets `daily_limit` from its own
setting (default 10; Claude cannot change it). The Hub refuses a grant whose `sig`, `request_id` or
`device` does not match, whose `issued_at` is more than 60 s off its clock, or whose `expires_at`
is past or more than 4 h after `issued_at`; it re-verifies `sig` every time the grant is used. A
grant ends at `expires_at`, when the device reports `kill`, when the granting device's link drops
or it sends no Heartbeat for 90 s, and when the Hub is switched off, revoked or exported. On a kill
with its link open, the Android device sends one last signed Heartbeat with `kill: true` (next
`seq`, current `issued_at`), waits at most 1 s for it to be written, then closes the link and does
not reconnect while killed; with no link open it sends nothing, and the drop or 90 s rule applies.

**Full control is advisory on the Hub's side.** It is executed by Claude in Chrome on the laptop;
the slot gate (`chatgpt_fullcontrol_claim`) is something Claude is instructed to use, and the Hub
cannot block a browser click. Phones and tablets never send for Full control: a Send tap there is
an ordinary tier-3 `tap`, which always shows an approval card. No device counts or refuses slots.
