# Mirroring 3.0 control-plane integration (test-only)

Lightweight integration tests and protocol adapters for the existing Python
mirroring coordinator (`hub/mirroring/coordinator.py`) and the existing Android
mirroring receiver guard/controller/surface teardown
(`app/src/main/java/io/github/davidrotner/masach/remote/mirroring/`).

This directory owns test/vector/harness files. The protocol adapters live in
`hub/mirroring/wire.py` and
`app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringWire.kt`.
The explicit, disabled-by-default real-hub registration and narrow Safari
sender file serving live in `hub/mirroring/trial.py` (with the opt-in config
flag hook in `hub/config.py` / `hub/web.py`). No server media, live external
network, devices, secrets, or Gradle were added.

## Explicit trial registration integration

`test_mirroring_trial_registration.py` exercises the opt-in real-hub installer
against isolated loopback HTTPS hubs with ephemeral synthetic PKI/SQLite:

- default hub has no trial API/static routes (`404`) and keeps normal security
  headers;
- explicit install / `mirroring_trial_enabled: true` serves only the six
  fixed Safari sender files under `/mirroring-trial/safari/`, denies
  scripts/tests/docs/directories/traversal/symlinks/extra files, and applies
  `display-capture=(self)` plus the narrow blob-media CSP only to `sender.html`
  while preserving normal headers;
- `safari_driver.mjs` runs the actual unmodified Safari sender JS API
  (`createSenderApi`) and sender-core validators (`SenderAuthorizationGuard`,
  `validateSessionPayload`, `validateSignalingSnapshot`, candidate/SDP
  validators) via Node against the real loopback hub;
- the phone side uses that actual sender JS API with realistic video-only
  browser offer/answer and local ICE fixtures while a simulated authenticated
  mTLS TV approves physically, fetches signaling, posts answer/candidates, and
  probes with strict wire frames;
- authorization boundaries, expiry, logout, grant revoke, TV lock teardown,
  signaling cleanup, no auto-restart, and disabled-by-default config are
  covered. No live browser/capture, external network, production service,
  deployment, devices, JVM/Gradle, real keys, commits, or delegation are used.

`test_mirroring_30.py` remains the wire/guard cross-language suite; set
`MASACH_SKIP_KOTLIN=1` for a Python-only run when JVM runs are out of scope.

## Run

```sh
./integration/mirroring-30/run.sh
```

or:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 integration/mirroring-30/test_mirroring_30.py -v
```

The Python tests always run (stdlib only). The cross-language tests compile only
the four JVM-safe Android mirroring files (`MirroringModels.kt`,
`MirroringReceiverGuard.kt`, `MirroringReceiverController.kt`,
`MirroringWire.kt`) plus `android/MirroringWireCheck.kt` with the Kotlin
compiler jars already present in the local Gradle cache, into an ephemeral
`/tmp/opencode` cache. They do not compile `AndroidMirroringReceiver.kt` (Android
framework imports) or run Gradle. Set `MASACH_SKIP_KOTLIN=1` to run the Python
part alone when memory is constrained; otherwise the targeted Kotlin run is
used when the local compiler jars and Java are available.

## Strict bounded common wire format

Both languages implement the same closed schema and deterministic canonical
encoding (`vectors/wire-vectors.json` has exact base64 frames, valid decode
cases, and 37 bounded rejection vectors):

- `mirroring.probe`: `protocolVersion` (`3.0`), `type`, `probeId`, `sessionId`,
  `ownerId`, `roomId`, `party` (`tv|ios`), `deviceId`, `sequence` (1..2147483647).
- `mirroring.decision`: probe identity + `state`, `allowed`, `reason`,
  `sequence`, `validForMillis` (0..5000), `checkIntervalMillis` (1..1000),
  `freshnessWasOverdue`, `stopLocal`, `clearFrame`, `stopCapture`,
  `autoRestart`. Allowed decisions require `active`/`active`, all stop flags
  false, validForMillis >= 1. Denied decisions require non-active state,
  non-active reason, all stop flags true, validForMillis == 0. `autoRestart`
  must be false.
- `mirroring.error`: `probeId`, `code: denied` only (generic identity/sequence/
  access failure; contains no session/device identifiers).

Bounds enforced identically: max 2048 UTF-8 bytes, max JSON depth 32, strict
UTF-8, closed exact keys, no duplicate keys/trailing data/NaN/Infinity, no
type coercion (booleans/floats/strings are not integers), ASCII ID regex
`[A-Za-z0-9._:-]{1,64}`, fixed enums. Absolute hub monotonic fields are never
serialized: there is **no shared monotonic origin** and no wall clock.

## Authenticated transport boundary and no server media

`MirroringWireServerAdapter.handle_probe(principal, frame)` requires an explicit
`AuthenticatedMirroringPrincipal` from the authenticated hub transport;
`MirroringWireEndpointAdapter` / `MirroringWireReceiverAdapter` require an
explicit authenticated local binding. These contexts are never decoded from a
wire frame; mismatched owner/room/device/party/session are rejected (hub returns
generic `denied`, device rejects without touching the deadline). Wire frames
carry no credentials and no media. Unknown/media-like fields are rejected.
There are no server media capture/transport/relay methods or fields, and the
existing coordinator constraints still forbid hub media, recording, microphone,
camera, and automatic restart.

## Semantics covered

- **Delayed replies:** endpoint records local probe send time; deadline is
  `probe_send_local + min(5 s, validForMillis)`, never receipt time. A reply
  arriving at/after that deadline stops as `authorization_timeout`; it cannot
  extend authorization past 5 seconds from probe send.
- **Lost probes/replies + continuous frames:** lost probes leave the existing
  deadline unchanged; media frames never extend authorization; both hub and
  endpoint independently stop on their own clocks (tested with independent
  server/endpoint clocks). Continuous frames stop at the local cutoff.
- **Duplicate/old generation:** per-party sequence strictly increases; old or
  duplicate decisions are rejected without extending; replies for superseded
  probes are `STALE_PROBE`; session IDs are retired on stop and require a new
  session; Kotlin controller rejects old session/generation media callbacks.
- **Expiry and revocation:** hub `tick()` timeout and owner
  `revoke_authorization` produce denied decisions (`authorization_timeout` /
  `authorization_revoked`) with stop flags and validFor 0, stopping immediately;
  Kotlin controller performs synchronous main-thread surface mask then media
  teardown.
- **Wrong room/identity:** hub authenticates owner/room/party/device against the
  probe, coordinator rejects cross-room/cross-device access, and the device
  rejects foreign room/owner/device/party/session decisions without consuming a
  pending probe or changing the deadline.
- **Malformed/non-finite validity:** both reference guards fail closed
  (`invalid_validity`); Python now rejects NaN/Infinity instead of accepting an
  unbounded deadline.

## Files

- `vectors/wire-vectors.json` — deterministic cross-language canonical encode/
  decode and bounded invalid-frame vectors.
- `vectors/guard-vectors.json` — deterministic local-monotonic scenario vectors
  (probe send/decision arrival/media checks) run by both the Python reference
  endpoint adapter and the actual Kotlin guard/controller/wire adapter.
- `android/MirroringWireCheck.kt` — direct target compiler harness; vectors,
  guard scenarios, and Kotlin controller generation/teardown regressions.
- `test_mirroring_30.py` — Python vectors/regressions plus actual coordinator +
  server adapter + endpoint guard integration with fake clocks.
- `test_mirroring_trial_registration.py` / `safari_driver.mjs` — real loopback
  hub + actual Safari sender JS API via Node + simulated authenticated mTLS TV
  integration for explicit disabled-by-default trial registration and narrow
  same-origin Safari file serving.

## Deliberately not implemented here / remaining wiring

There is no mirroring capability claim. Still required before any trial:

- Real authenticated hub endpoints and a real iOS sender; wire the existing
  authenticated mTLS/session boundary into the adapters, persist session state,
  and close/deny on auth loss.
- Real direct LAN media transport/encryption/decoder and iOS ScreenCaptureKit
  sender (including audio/consent/picker flows); this repo still has no media
  capture, codec, transport, or Android receiver media integration.
- Android endpoint wiring from `onProbeRequired` / `AndroidMirroringReceiver.
  prepareProbe` to the authenticated hub connection, wiring the decoded
  decision frames into `offerDecision`, and media callbacks into
  `onMediaFrame` with lifecycle/lock/permission hooks.
- On-device/emulator verification on MIBOX4 and LEAP-S1 (ABI/ARM32 support,
  performance/memory) and the SPEC S1/S2/QA10 measurements. None of the current
  tests touch devices, real networks, or media.
