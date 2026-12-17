# Mirroring 3.0 wire integration handoff (2026-12-16)

## Scope

Owned changes only:

- `integration/mirroring-30/**` (tests, deterministic vectors, Kotlin harness,
  README, run script, this handoff)
- Protocol/guard/controller adapters in `hub/mirroring/coordinator.py`,
  `hub/mirroring/wire.py`, `hub/mirroring/__init__.py`, `hub/mirroring/README.md`
- Protocol/guard/controller adapters in
  `app/src/main/java/io/github/davidrotner/masach/remote/mirroring/{MirroringModels,MirroringReceiverGuard,MirroringReceiverController,MirroringWire,AndroidMirroringReceiver}.kt`
- Handoff section appended to `docs/agent/CURRENT_STATE.md`

No shared endpoints, server files, network/device actions, secrets, commits,
delegation, Gradle, or live services were used.

## Design

- Strict bounded closed JSON wire format (`mirroring-30`, protocol `3.0`):
  `mirroring.probe`, `mirroring.decision`, `mirroring.error` (`denied` only).
  Max 2048 bytes, depth 32, strict UTF-8, duplicate/trailing/coercion rejection,
  ASCII ID regex, bounded sequence/validity/check interval, semantic allowed/
  denied/autoRestart rules. No absolute monotonic or wall-clock fields.
- Hub adapter `MirroringWireServerAdapter` requires explicit
  `AuthenticatedMirroringPrincipal`; mismatches/coordinator errors return a
  generic bounded `denied` error without identifiers. Device adapters require
  explicit authenticated binding and validate every identity field before
  touching guard state.
- Both `EndpointCutoffGuard` and `MirroringReceiverGuard` now register local
  probe send time (`begin_probe` / `beginProbe` / controller `prepareProbe`) and
  bind matching decisions to pending probe id+sequence. Deadline is measured
  from local probe send time, never delayed reply receipt; expired delayed
  replies stop `authorization_timeout`. Old/duplicate/unknown probe replies are
  rejected without extending. Legacy probe-less direct guard calls remain
  compatible for existing unit tests; wire integration always uses probe-bound
  path.
- Fixed Python guard mismatches: NaN/Infinity validity previously could create
  an unbounded deadline; now fails closed as `invalid_validity`. Python guard
  also now stops at initial 5-second deadline even before first decision,
  matching Android.

## Verification

Run:

```sh
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/mirroring-30/test_mirroring_30.py -v
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest hub.tests.test_mirroring -v
```

- `integration/mirroring-30/test_mirroring_30.py`: 9 tests pass, including
  Python+targeted Kotlin exact wire vectors (7 encode/decode valid + 37 invalid),
  shared guard vectors (7 scenarios/57 steps, exact Python/Kotlin parity with
  independent local clocks), coordinator/server/endpoint integration, wrong
  room/identity, duplicate/old generation, expiry, revocation, continuous
  frames/lost packets, authenticated boundary, and no-server-media checks.
- Targeted Kotlin compiled directly with cached Kotlin compiler jars
  (`/tmp/opencode/masach-mirroring-30-kotlin`), no Gradle; includes
  `MirroringWireCheckKt regressions` (old/duplicate generation rejects, surface
  mask then media teardown ordering, permission revoke teardown).
- Existing `hub.tests.test_mirroring`: 9 tests pass unchanged.

## Mismatches found/fixed within scope

1. Delayed decision replies extended authorization from receipt time in both
   Python and Kotlin guards. Both now bind probe send time and cap at
   `probe_send + min(5s, valid_for)`.
2. Python guard accepted NaN valid_for_seconds (unbounded deadline) and did not
   stop at initial timeout before any decision. Both fixed; stdlib finite check.
3. Android guard had no probe/sequence issue tracking; controller/Android
   receiver now expose `prepareProbe` and guard tracks pending probe id+sequence.
4. Kotlin strict parser initially accepted one extra nesting level for empty
   nested arrays (`[]`); added depth checks in `parseArray`/`parseObject` and a
   cross-language depth vector. Python added matching depth scan.

## Still needed (no capability claim)

Real authenticated hub endpoints, iOS sender/ScreenCaptureKit/audio, direct
encrypted LAN media transport/decoder, Android connection/session/media wiring
from `onProbeRequired` to `prepareProbe`/`offerDecision`/`onMediaFrame`, and
actual MIBOX4/LEAP-S1 device verification + SPEC S1/S2/QA10 measurement. No
mirroring capability is claimed.

---

## Explicit trial registration + narrow Safari file serving handoff (2026-12-16)

### Implemented (owned files only)

- `hub/mirroring/trial.py` (+ `hub/mirroring/__init__.py` exports): explicit
  `install_mirroring_trial(app, hub, config, *, coordinator=None, clock=None,
  monitor_interval_seconds=0.1, safari_dir=None)`. Installs the existing
  authenticated 3.0 control/signaling routes and fixed literal same-origin
  GET/HEAD routes for only the six files required by `sender.html`:
  `/mirroring-trial/safari/{sender.html,styles.css,sender.mjs,sender-api.mjs,sender-core.mjs,core.mjs}`.
  Allowlist is compiled into code; directories/listings, tests, README/docs,
  other Safari files (`index.html`, `main.mjs`), traversal/encoded paths, extra
  files, hidden files, and symlinked files/root return `404`. Handlers recheck
  TLS/Host/Origin fail-closed. No media, logging, persistence, or capture code.
- `hub/config.py` / `hub/web.py` minimal hook: `HubConfig.mirroring_trial_enabled`
  defaults `False`; `mirroring_trial_safari_dir` defaults to
  `scripts/mirroring-trial/safari` and can be configured; `load_config` parses
  both with strict boolean validation. `NetworkWeb.app()` calls
  `install_mirroring_trial` only when `mirroring_trial_enabled` is explicitly
  true. Default hub remains 404 on all trial API/static paths; concurrent
  transfer code/routes are untouched.
- Headers inspected against actual `sender.html`/JS: normal security headers
  preserved on all allowlisted files. Only `sender.html` gets
  `Permissions-Policy: camera=(), microphone=(), geolocation=(),
  display-capture=(self)` and CSP retaining every normal directive plus
  `media-src 'self' blob:` / `form-action 'none'` matching its meta policy;
  scripts/styles/connections remain same-origin only. Other trial files and
  normal hub pages keep the original policy (no `display-capture` addition).
  HTTPS is required by the real hub TLS listener and rechecked by the route.
- `integration/mirroring-30/test_mirroring_trial_registration.py` +
  `safari_driver.mjs` + `run.sh`: 7 serial integration tests. Covers disabled
  default 404 + normal headers, config defaults/opt-in parsing, explicit config
  hook registration, full allowlist/header/denial/symlink/traversal checks,
  double-install rejection, and real loopback hub + actual unmodified Safari
  sender JS API (`createSenderApi`) via Node + sender-core validators
  (`SenderAuthorizationGuard`, session/signaling/SDP/candidate) + simulated
  authenticated mTLS TV. Uses realistic video-only browser offer and receiver
  answer SDP fixtures plus RFC1918/ULA/mDNS `.local` candidates; exercises
  auth/role boundaries, consent/physical approval ordering, offer/answer/ICE
  exchange, phone/TV probes + replay denial, expiry timeout, logout, grant
  revoke, TV lock teardown, signaling cleanup, and no auto-restart. No live
  browser/capture, external network, production service/deployment, devices,
  JVM/Gradle, real keys, commits, or delegation.

### Receiver source review (read-only, no edits)

Reviewed `trial/mirror-receiver/src/main/**` and shared
`app/.../remote/mirroring/**`. Static contract shape matches hub status keys
(`TrialSessionStatus`/`SignalingPolicy` required 15 keys, status list wrapper,
signaling snapshot, approval/probe/answer/candidate request encodings), but
interoperability gaps remain:

1. `trial/mirror-receiver/src/main/AndroidManifest.xml` declares
   `.TrialReceiverActivity`, yet no such Kotlin source exists in the tree; the
   trial receiver has no runnable activity/UI/lifecycle or entry point.
2. `TrialHubClient`/`SignalingPolicy`/`AndroidTrialHubTransport`/enrollment
   primitives exist, but nothing wires them to `AndroidMirroringReceiver` or
   WebRTC: no `PeerConnectionFactory`/`SurfaceViewRenderer`/gated `VideoSink`/
   `MirroringMediaTeardown` implementation, no signaling poll/answer/candidate
   loop, no probe scheduling from `onProbeRequired` through
   `TrialHubClient.postProbe` + `WireDecisionMapper` into `prepareProbe`
   /`offerDecision`, no status-to-`MirroringReceiverBinding` construction, and
   no media track/session teardown wiring (no media transport/decoder exists).
3. Hub `GET /v1/tv/mirroring/sessions` returns all bindings (including
   stopped sessions indefinitely, no list cap/pruning), while receiver
   `SignalingPolicy.parseSessionList` rejects lists over 64 entries; a
   long-lived hub could eventually emit >64 retained sessions and fail the
   receiver's list parse.
4. Hub Python and sender JS validate SDP fingerprint lines case-insensitively
   (`line.lower()` / `toLowerCase()`), while receiver Kotlin
   `SignalingPolicy.validateSdp` requires exact lowercase
   `a=fingerprint:sha-256 `; an uppercase algorithm token would be accepted/sent
   by one side and rejected by the receiver.
5. The trial module still lacks its own focused unit tests and an enrollment
   import/UI flow; `AndroidTrialHubTransport` also depends on the platform trust
   store only (no injected trust for test PKI), so loopback synthetic-PKI tests
   would need a test transport.

### Verification run

- `PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/mirroring-30/test_mirroring_trial_registration.py -v`
  — 7 tests OK (serial, local loopback, Node 24 actual sender JS API).
- `PYTHONDONTWRITEBYTECODE=1 MASACH_SKIP_KOTLIN=1 nice -n 5 python3 integration/mirroring-30/test_mirroring_30.py -v`
  — Python tests OK, 3 Kotlin tests skipped intentionally (no JVM run).
- `PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 -m unittest hub.tests.test_mirroring hub.tests.test_mirroring_routes hub.tests.test_mirroring_signaling hub.tests.test_static hub.tests.test_security -v`
  — 40 OK; `hub.tests.test_transfer_api` — 5 OK preserved.
- `node --test scripts/mirroring-trial/safari/tests/core.test.mjs scripts/mirroring-trial/safari/tests/sender.test.mjs`
  — 26 pass.
- No capability claim: no live browser/Safari capture, no devices, no JVM/Gradle,
  no external network, no production deployment/services, no real keys,
  commits, or delegation.
