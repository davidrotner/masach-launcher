# Mirroring trial coordinator (3.0)

Pure Python, typed, in-memory authorization state machine for the SPEC S1/S2/QA10
mirroring trial. It is intentionally standalone:

- no endpoints, listeners, services, persistence, or device access are enabled by default;
- optional authenticated aiohttp control-plane routes live in `hub/mirroring/routes.py`
  and require an explicit opt-in installer call on the real hub network app
  ([route and installer documentation](ROUTES.md));
- bounded in-memory authenticated WebRTC SDP/ICE signaling lives in
  `hub/mirroring/signaling.py` behind the same opt-in installer; it stores only
  local video-only offer/answer and local ICE candidates and relays no media;
- no screen/media capture and no media transport or relay of any kind;
- no encryption keys, certificates, or bearer tokens;
- no logging (future callers must also avoid logging session IDs or credentials).

`hub/mirroring/coordinator.py`, `hub/mirroring/wire.py`,
`hub/mirroring/signaling.py`, and the opt-in `hub/mirroring/routes.py` are the
implementation files; tests live in `hub/tests/test_mirroring.py`,
`hub/tests/test_mirroring_routes.py`, and
`hub/tests/test_mirroring_signaling.py`.

## Enforced invariants

- **Explicit owner:** rooms are registered with an owner. Session creation,
  approvals, start, validation, teardown, and session views all require the
  matching owner/room/session tuple.
- **Device/room/session matching:** each TV and iOS device is registered to one
  room. The session binds one owner, one room, one TV device, and one iOS device.
  Every side operation must present the matching party and device ID. Foreign
  rooms or devices receive a generic denial without revealing whether a session
  exists.
- **Approval before start:** a session starts in `PENDING_APPROVAL`. It becomes
  `READY` only after both a physical TV confirmation (`TvApprovalSource.PHYSICAL_TV`)
  and an explicit `True` iOS consent are recorded. Remote/unknown TV approval
  sources and non-explicit consent are rejected. `start_session` is an explicit
  transition; approvals never auto-start.
- **One session at a time per room/TV/iOS:** requesting a second pending or
  active session in the same room, or reusing the same TV/iOS device, raises
  `ConcurrentSessionError`. Two different rooms can run independently.
- **No recording or hub media:** `MirroringConstraints` rejects recording,
  microphone, camera, non-direct/non-encrypted LAN media, media transported by
  the hub, and automatic restart. The coordinator has no media methods.
- **No automatic restart:** `STOPPED` is terminal. Start, approvals, and consent
  are rejected afterward. A new mirroring attempt requires a new session request,
  a fresh physical TV approval, and a fresh iOS consent.
- **Stale replay rejection:** each side's authorization checks carry a strictly
  increasing positive integer `sequence`. Reusing or regressing a sequence raises
  `StaleReplayError` and does not refresh authorization. Duplicate approvals,
  old starts, and old validation decisions are rejected/ignored as appropriate.
- **Teardown from either side:** stop, lock, permission revocation, disconnect
  (server or media), and owner authorization revocation all immediately move the
  session to `STOPPED` and return `stop_required`, `clear_frame`, and
  `stop_capture` true with `auto_restart` false. Repeated teardown is idempotent
  and preserves the first stop reason.
- **Bounded terminal retention:** the coordinator retains at most 64 sessions
  total by pruning the oldest `STOPPED` sessions first; pending, ready, and
  active sessions are never evicted. Route bindings for evicted sessions are
  dropped on sync and signaling is already cleared at stop. The authenticated
  TV list is capped at 64 entries (matching the trial receiver
  `SignalingPolicy.MAX_TRIAL_SESSIONS`) and prioritizes non-terminal sessions.
  Eviction only forgets old terminal history: retained stopped bindings keep
  their stop flags/reason, evicted IDs return generic not-found/denied, and
  cleanup never restarts a stopped session or extends authorization.

## Timing model

Constants in `coordinator.py`:

- `FRESHNESS_INTERVAL_SECONDS = 1.0`
- `AUTHORIZATION_TIMEOUT_SECONDS = 5.0`

While `ACTIVE`, both TV and iOS must poll `check_authorization` with a fresh
sequence. Each allowed decision returns `valid_for_seconds = 5.0`,
`check_interval_seconds = 1.0`, a local-monotonic deadline, and a next-check due
time. A check gap over 1 second is flagged with `freshness_was_overdue` but is
still accepted while the 5-second authorization deadline has not passed.
`tick()` or any state access expires an `ACTIVE` session when either side has
gone five seconds without an allowed check (`StopReason.AUTHORIZATION_TIMEOUT`).
The clock is injectable (`MirroringCoordinator(clock=...)`); tests use a fake
monotonic clock and never sleep.

## Receiver must independently enforce the 5-second cutoff

**The TV receiver (and the iOS sender) must stop on its own 5-second local
monotonic deadline even if the hub is unreachable and direct encrypted media is
still arriving.** The hub state machine cannot enforce anything on a device it
cannot reach, and media frames must never extend authorization.

`EndpointCutoffGuard` is the reference pure-Python guard for a future receiver:

1. **Wire-bound path (required for integration):** before sending a probe call
   `begin_probe(probe_id)` to record the local send time, then call
   `accept_decision(decision, probe_id=...)` only for the matching reply. The
   deadline is `probe_send_monotonic + min(5s, valid_for_seconds)`; a delayed
   reply can never extend past five seconds from probe send, and a reply that
   arrives at/after that deadline stops as `authorization_timeout` rather than
   being accepted. Replies for old/duplicate/unknown probes are rejected without
   extending. The legacy no-probe `accept_decision(decision)` call measures
   from local receipt and exists only for direct unit compatibility.
2. Poll/validate through the hub at the 1-second cadence (`refresh_due`).
3. Before rendering/accepting any frame, require `media_allowed()` to be true.
   At 5 seconds without a fresh allowed decision (including before the first
   decision), `should_cutoff()` becomes true, the guard latches `stopped`, stops
   the capture/receiver pipeline, releases the frame, and clears the TV surface.
4. Any local lock, permission revocation, disconnect, or stop must call
   `stop(reason)` and clear the frame immediately. A stopped guard refuses new
   decisions; recovery requires a brand-new session with new physical TV approval
   and iOS consent (never an automatic reconnection/restart).
5. Stale/replayed decisions (`sequence <= last accepted`) are rejected without
   extending the deadline. Non-finite/non-positive server validity fails closed
   as `invalid_validity`.

## Strict bounded common wire adapter (`wire.py`)

`hub/mirroring/wire.py` is a pure control-plane adapter around the coordinator
and `EndpointCutoffGuard`; it adds no endpoint, socket, persistence, media
capture, media relay, credentials, or logging. The matching Android codec and
receiver adapter live in
`app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringWire.kt`.

- **Messages:** `mirroring.probe`, `mirroring.decision`, and generic
  `mirroring.error` (`code: denied`). All are closed exact-key JSON objects,
  max 2048 UTF-8 bytes, max depth 32, ASCII IDs `[A-Za-z0-9._:-]{1,64}`,
  bounded positive sequence `1..2147483647`, and bounded relative validity
  (`validForMillis` 0..5000) / check interval (1..1000 ms). Duplicate keys,
  invalid UTF-8, extra/missing fields, unknown enums, type coercions, forbidden
  `autoRestart: true`, and inconsistent allowed/denied semantics fail closed.
- **No shared monotonic origin:** absolute hub monotonic fields remain local to
  the coordinator and are never serialized. The wire carries only relative
  durations. Endpoints measure deadlines on their own monotonic clock from the
  local probe send time. `checkIntervalMillis` is bounded/advisory; device
  polling stays at most 1 second and frames never extend authorization.
- **Authenticated transport boundary required:** callers must supply an
  `AuthenticatedMirroringPrincipal` (hub) or `AuthenticatedMirroringEndpoint`
  (device) constructed by the real authenticated transport, never decoded from
  a frame. Probe/decision identities must match that boundary; mismatches return
  generic denial or are rejected without changing deadlines. The wire format
  itself does not authenticate anything and must only be used inside an
  authenticated, encrypted control channel.
- **No server media:** no media/frame/recording fields or methods exist. The
  JSON schema rejects extra fields (including media-like keys), and the
  coordinator constraints still forbid hub media transport, recording,
  microphone, camera, and automatic restart.

Deterministic cross-language codec and local-clock guard vectors plus Python/
Kotlin regression tests live in `integration/mirroring-30/`.

## Integration surface

The opt-in authenticated route module (`routes.py`, documented in
[ROUTES.md](ROUTES.md)) and future TV/iOS clients map onto:

- `register_room`, `register_tv_device`, `register_ios_device`
- `request_session`
- `approve_tv_physical` (only after local physical input on the TV)
- `consent_ios` (only after explicit local iOS system picker consent)
- `start_session`
- `check_authorization` (1-second polls, per-side sequence)
- `stop_session`, `lock_session`, `report_permission_revoked`,
  `disconnect_session`, `report_media_disconnect`, `revoke_authorization`
- `tick`, `get_session`
- `EndpointCutoffGuard` on the device side
- `MirroringWireServerAdapter` / `MirroringWireEndpointAdapter` for the bounded
  control-plane frames only

## Authenticated WebRTC signaling and Safari sender trial

`hub/mirroring/signaling.py` provides bounded in-memory per-session signaling
(one video-only DTLS/ICE SDP offer, one answer, at most 32 local host candidates
per party) exposed only through the opt-in routes. Signaling requires an active
3.0 session after both approvals plus explicit start, existing owner cookie/CSRF
for the phone and existing TV mTLS for the receiver. Candidate policy allows only
RFC1918 IPv4, IPv6 ULA, or mDNS `.local` UDP host candidates; public/loopback/
link-local/CGNAT/multicast, `srflx`/`prflx`/`relay`, TCP and unsupported SDP
audio/application paths fail closed. No STUN/TURN, media relay, logging, or
persistence exists. Teardown, expiry/timeout, logout, grant revoke, and device
revoke clear stored signaling immediately; there is no automatic restart.

The separate Safari opt-in sender page under
`scripts/mirroring-trial/safari/sender.html` preserves the original local
preview page as default and requires separate explicit send consent, current
owner room authentication, physical TV approval, local candidate validation,
`iceServers: []`, no mic/camera/audio/recording/storage/logging, and independent
local 5-second authorization cutoff. Its exact receiver API and honest Safari
limitations are documented in [ROUTES.md](ROUTES.md) and the Safari README.

`hub/mirroring/trial.py` provides the explicit, disabled-by-default
`install_mirroring_trial(...)` registration on the real hub network app, also
reachable only when `HubConfig.mirroring_trial_enabled` is explicitly set true.
It composes the authenticated control/signaling routes with fixed same-origin
routes for only the six files required by `sender.html`
(`/mirroring-trial/safari/{sender.html,styles.css,sender.mjs,sender-api.mjs,sender-core.mjs,core.mjs}`).
No directories, listings, tests, docs, extra files, or symlinks are exposed;
the sender document keeps normal security headers and adds only same-origin
`display-capture=(self)` and the blob media source already declared by its CSP
meta tag. The default hub stays 404 on all trial paths, and no receiver, media
pipeline, or device/S1/S2/QA10 capability is claimed.

No default endpoint, transport, capture, media, or persistence code is enabled
here. The optional opt-in authenticated control-plane installer and endpoint
contract are documented separately in [ROUTES.md](ROUTES.md). Tests and host
selection remain future work and no mirroring capability is claimed.

## Tests

```sh
python3 -m unittest hub.tests.test_mirroring -v
python3 -m unittest hub.tests.test_mirroring_routes -v
python3 -m unittest hub.tests.test_mirroring_signaling -v
python3 integration/mirroring-30/test_mirroring_30.py -v
python3 integration/mirroring-30/test_mirroring_trial_registration.py -v
node --test scripts/mirroring-trial/safari/tests/core.test.mjs scripts/mirroring-trial/safari/tests/sender.test.mjs
```

The suites are serial, use local stdlib `unittest` plus the isolated loopback
`HubEnv` with ephemeral synthetic PKI for route tests, and use fake monotonic
clocks. They cover approval/consent gating, owner/device/room/session matching,
two rooms, concurrent-session rejection, stale replay, 1-second freshness,
independent 5-second cutoff, teardown from either side, logout/grant/device
revocation, Host/Origin/CSRF/room-owner/TV-mTLS auth, default-disabled
registration, and no restart/recording/hub-media.
