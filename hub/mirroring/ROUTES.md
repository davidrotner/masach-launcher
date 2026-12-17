# Opt-in authenticated mirroring control-plane routes (3.0)

`hub/mirroring/routes.py` adds authenticated aiohttp control-plane endpoints
for the SPEC S1/S2 mirroring trial. It is **default-disabled**: the shared hub
starts without these routes, and `HubConfig.mirroring_trial_enabled` defaults
to `false`. Nothing enables them unless a caller explicitly invokes
`install_mirroring_routes(...)` on a hub network app, or explicitly calls
`install_mirroring_trial(...)` / sets `mirroring_trial_enabled: true` for the
combined trial + narrow Safari sender file registration described below.

This module coordinates authorization only. It carries no media, frames,
screens, recordings, microphone, or camera data through the hub. The actual iOS
sender and Android TV receiver/media transport are not implemented here, and
no mirroring capability is claimed.

## Precise installer API

```python
from hub.mirroring.routes import install_mirroring_routes

service = install_mirroring_routes(
    app,                          # real NetworkWeb(...).app() aiohttp Application
    hub,                          # real Hub instance used by that app
    config,                       # the same HubConfig
    *,
    coordinator=None,             # optional existing MirroringCoordinator
    clock=None,                   # optional monotonic clock callable
    monitor_interval_seconds=0.1, # revocation/logout monitor cadence, (0, 5]
)
```

- Call it **before** `HubServer.start()` (the installer appends startup/cleanup
  hooks; startup starts the revocation monitor and cleanup cancels it).
- `app` must be the real network application built by `NetworkWeb.app()` so the
  existing TLS-only, exact-`Host`, and `Origin` middleware runs first. The route
  module also rechecks TLS/`Host`/`Origin` fail-closed.
- Pass either `coordinator` or `clock`, not both. Tests can pass a fake
  monotonic clock to exercise the one-second probe cadence and five-second stop
  without sleeping. The returned `MirroringRouteService` exposes `.coordinator`
  for test observation.
- `install_mirroring_routes` raises `TypeError`/`ValueError` on invalid
  arguments and `RuntimeError` if called twice on the same app. It returns the
  service object.
- All state is in memory per installed service. There is no persistence,
  background media, or default registration.

### Isolated test-only registration

`hub/tests/test_mirroring_routes.py` installs the routes on `HubEnv`'s real
isolated loopback HTTPS hub with ephemeral synthetic PKI:

```python
env = HubEnv()
service = install_mirroring_routes(
    env.server.network_app,
    env.server.hub,
    env.server.config,
    clock=fake_clock,
    monitor_interval_seconds=0.01,
)
await env.start()
```

The default-disabled test starts a normal `HubEnv` without calling the
installer and verifies the mirroring paths return `404`.

## Authentication and binding

### Phone/browser routes

- Require the actual hub cookie `__Host-masach_session` authenticated through
  `hub.authenticate_session(token)`.
- Require an active `room_owner` grant for the exact TV device path and its
  room, including `device.read`, matching the live hub store/session/grant
  mapping. Family/guest grants are `403`; foreign devices/sessions are generic
  `404`.
- Mutations require exact `Origin == config.public_origin` and
  `X-Masach-CSRF == session csrfToken` in constant time, plus the middleware's
  exact `Host`/TLS checks.
- The phone identity used by the coordinator is derived server-side from the
  authenticated token hash, hub session ID, exact owner grant ID, room ID, and
  TV device ID. It is never accepted from a request body. Another browser
  session/owner in the same room is not bound to the session and receives
  generic `404`.
- Request bodies are closed JSON objects: roles, owners, device identities, or
  media keys are rejected with `400 invalid_request` and are never echoed.

### TV mTLS routes

- Require the real TV client certificate identity. `_tv_auth` extracts the peer
  certificate DER fingerprint and calls `hub.authenticate_tv(fingerprint)`
  (recovery certificates are not allowed). Browser cookies cannot authenticate
  these routes (`401`), and TV certificates cannot authenticate phone routes.
- The exact authenticated TV device ID and room must match the stored session
  binding; another TV or another room gets generic `404`/`403`. TV list/status
  responses expose only the TV party identity, not the phone identity.
- TV physical approval is accepted **only** on the TV mTLS approve endpoint.
  The server always supplies `TvApprovalSource.PHYSICAL_TV`; the body must be
  exactly:
  ```json
  {"protocolVersion":"3.0","physicalRemoteConfirmed":true,
   "approvalChannel":"physical_remote_local_modal"}
  ```
  A phone/browser cannot claim this approval, and extra fields such as
  `source`/`role`/`deviceId` are rejected.

## Endpoints

All control JSON bodies are at most 2048 bytes and require
`Content-Type: application/json`; `protocolVersion` is `"3.0"`. Error responses
use the existing hub `ApiError` vocabulary and never contain session IDs,
tokens, frames, or submitted secrets.

### Phone/browser (`Cookie` + active `room_owner` grant)

| Method | Path | Body | Result |
|---|---|---|---|
| POST | `/v1/devices/{id}/mirroring/sessions` | `{"protocolVersion":"3.0"}` | `201` new `pending_approval` session bound to exact phone/room/TV; `409` if room/TV/phone already busy |
| GET | `/v1/devices/{id}/mirroring/sessions/{sessionId}` | — | bound session snapshot |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/consent` | `{"protocolVersion":"3.0","consent":true}` | explicit phone consent (`true` boolean only) |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/start` | `{"protocolVersion":"3.0"}` | explicit start only after both approvals; `409` if missing/stopped |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/probe` | strict `mirroring.probe` wire frame | strict `mirroring.decision` or generic `mirroring.error` frame |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/stop` | `{"protocolVersion":"3.0"}` | stop from phone |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/lock` | `{"protocolVersion":"3.0"}` | local lock teardown |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/disconnect` | `{"protocolVersion":"3.0"}` | phone disconnect teardown |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/media-disconnect` | `{"protocolVersion":"3.0"}` | direct-media disconnect teardown |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/permission-revoked` | `{"protocolVersion":"3.0"}` | capture/permission revocation teardown |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/revoke` | `{"protocolVersion":"3.0"}` | owner authorization revocation teardown |

### TV mTLS

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/v1/tv/mirroring/sessions` | — | sessions bound to this exact TV/room |
| GET | `/v1/tv/mirroring/sessions/{sessionId}` | — | bound session snapshot |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/approve` | exact physical approval object above | record physical TV approval |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/probe` | strict `mirroring.probe` wire frame | strict `mirroring.decision` or generic `mirroring.error` frame |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/stop` | `{"protocolVersion":"3.0"}` | stop from TV |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/lock` | `{"protocolVersion":"3.0"}` | device lock teardown |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/disconnect` | `{"protocolVersion":"3.0"}` | TV disconnect teardown |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/media-disconnect` | `{"protocolVersion":"3.0"}` | direct-media disconnect teardown |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/permission-revoked` | `{"protocolVersion":"3.0"}` | permission revocation teardown |

Snapshots include `state`, `tvPhysicalApproved`, `iosConsentGranted`,
`canStart`, `mediaAllowed`, `stopRequired`, `clearFrame`, `stopCapture`,
`autoRestart: false`, `stopReason`, `tvDeviceId`, closed `constraints`
(`directEncryptedHomeLan: true`, `recording/microphone/camera/hubTransportsMedia/
autoRestart: false`), and an `identity` object for the caller's own party used to
construct wire probes (`sessionId`, `ownerId`, `roomId`, `party`, `deviceId`).

## Wire probes and timing

Probe endpoints read the raw bounded request body and pass it to
`MirroringWireServerAdapter.handle_probe` with an
`AuthenticatedMirroringPrincipal` built from the authenticated binding, never
from the frame. Frames must be strict `mirroring.probe` JSON (max 2048 UTF-8
bytes, exact keys, strict UTF-8/no duplicates/no coercion, IDs bounded);
unknown/media-like fields are `400`, oversized bodies are `413`. A frame whose
session/party/device/owner/room does not match the authenticated boundary
returns a generic `mirroring.error` (`code: denied`) without revealing whether
a session exists. Replayed/regressing sequences are denied without extending
the deadline.

The underlying coordinator enforces:

- 1-second probe cadence (`checkIntervalMillis: 1000`) and 5-second relative
  validity (`validForMillis: 5000`).
- Hub-side 5-second authorization timeout from either silent party, returning
  denied decisions with `stopLocal`, `clearFrame`, `stopCapture` true,
  `validForMillis: 0`, and `autoRestart: false`.
- Devices must still enforce their own local monotonic 5-second cutoff
  independently even if the hub is unreachable and direct media continues.

## Teardown, logout, revocation, and no restart

- Explicit stop/lock/disconnect/media-disconnect/permission-revoked/owner
  revoke endpoints immediately move the session to `stopped` with the matching
  coordinator reason and stop/clear/stop-capture flags.
- The installer's lightweight monitor plus per-request sync checks the exact
  live hub session/grant/device rows. Browser logout (`DELETE /v1/session`),
  grant revocation (browser/TV/console), session expiry, timed-grant expiry, and
  console device revocation stop every affected bound session with
  `authorization_revoked`. No shared hub file needed to be edited.
- `STOPPED` is terminal for that session: start returns `409`, probes return
  denied stop flags, and a new session request is required (with fresh explicit
  phone consent and fresh physical TV approval). No automatic restart exists.
- Terminal sessions are retained only within a bounded 64-session cap matching
  the trial receiver's `SignalingPolicy.MAX_TRIAL_SESSIONS`. The oldest stopped
  sessions are evicted first; pending/ready/active sessions and their route
  bindings are never evicted. `GET /v1/tv/mirroring/sessions` is capped at 64
  entries with non-terminal sessions prioritized, so an eligible active session
  is always discoverable. Retained stopped bindings keep their stop flags and
  reason; evicted session IDs return generic `404`/denied responses and are
  never resurrected or granted extended authorization. Signaling is cleared at
  stop/eviction.

## Logging, privacy, and limits

- The route module contains no logging or print calls and never includes
  tokens, CSRF values, raw request bodies, session IDs in errors, media, or
  frames in responses/logs. Responses use existing security/no-store headers.
- There is no upload, media relay, capture, recording, persistence, or storage.
- User environment note: the user currently has only an iPhone and no Mac.
  This server control-plane work does not build or verify an iOS sender,
  ScreenCaptureKit, Xcode signing, or Safari capture. The existing static Safari
  `getDisplayMedia()` capability page is an unverified probe, not capture
  evidence; no Safari capture or S1/S2/QA10 on-device result is claimed.

## Tests and remaining gates

Run serial, lightweight, local-only tests:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest hub.tests.test_mirroring_routes -v
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest hub.tests.test_mirroring -v
```

Remaining before any real trial or registration:

- explicit owner approval to enable `mirroring_trial_enabled` in a real hub
  deployment and a defined client flow for showing the session to the TV;
- real iOS sender/ScreenCaptureKit/audio/consent UI, direct encrypted home-LAN
  media transport, Android TV receiver/media wiring, and physical device QA on
  MIBOX4 and LEAP-S1;
- actual S1/S2/QA10 measurements for both TV models, including 20-minute
  720p30/latency/audio-offset evidence and protected-screen behavior;
- no Mac/Xcode app build or Safari capture verification should be claimed
  until those are actually performed on approved hardware.

## Authenticated WebRTC signaling (SDP/ICE only)

`hub/mirroring/signaling.py` adds a bounded, in-memory, per-session signaling
store to the same opt-in `install_mirroring_routes(...)` installer. It is still
default-disabled and is not imported or registered by the shared hub. The hub
only stores SDP offer/answer and ICE candidate metadata; it never carries media
frames, records, captures, or accepts STUN/TURN servers.

### Endpoints

All signaling endpoints require the same existing authentication and exact
binding as the control endpoints, and only work while the coordinator session is
`active` with `mediaAllowed: true` and `stopRequired: false` (both approvals,
explicit iOS consent and explicit start already recorded). Pending/ready/stopped
sessions return `409 conflict`; foreign rooms/sessions remain generic `403/404`.
`POST` bodies require exact `Origin`, `X-Masach-CSRF`, `Content-Type:
application/json`, strict JSON with no duplicate keys and closed exact keys.

Phone/browser (`Cookie` + active `room_owner` grant):

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/v1/devices/{id}/mirroring/sessions/{sessionId}/signaling` | — | current bounded signaling snapshot |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/signaling/offer` | `{"protocolVersion":"3.0","type":"offer","sdp":"<SDP>"}` | stores the single sender offer (`200` snapshot); `409` if not active or already stored |
| POST | `/v1/devices/{id}/mirroring/sessions/{sessionId}/signaling/candidates` | `{"protocolVersion":"3.0","candidate":{"candidate":"candidate:...","sdpMid":"0","sdpMLineIndex":0}}` | adds one iOS candidate after the offer (`200` snapshot); exact duplicates are idempotent; 33rd distinct candidate gets `413` |

TV mTLS:

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/v1/tv/mirroring/sessions/{sessionId}/signaling` | — | current bounded signaling snapshot |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/signaling/answer` | `{"protocolVersion":"3.0","type":"answer","sdp":"<SDP>"}` | stores the single receiver answer after the offer (`200` snapshot); `409` if offer missing/duplicate/not active |
| POST | `/v1/tv/mirroring/sessions/{sessionId}/signaling/candidates` | same candidate object | adds one TV candidate after the answer (`200` snapshot); same duplicate/cap rules |

Snapshot response (exact keys):

```json
{"protocolVersion":"3.0","offer":null,"answer":null,"revision":0,
 "iceCandidates":{"ios":[],"tv":[]}}
```

`offer`/`answer` are `null` or the validated SDP string. Each candidate object is
exactly `{"candidate":"candidate:...","sdpMid":"0"|null,"sdpMLineIndex":0|null}`.
The snapshot contains no session IDs, tokens, CSRF values, owner/device IDs,
media, frames, or logs. Offer and answer are accepted once; a new attempt needs
a fresh session with fresh physical TV approval and iOS consent (no automatic
restart).

### Bounds and rejection policy

- Body limits: SDP JSON request at most 40960 UTF-8 bytes; candidate JSON request
  at most 4096 UTF-8 bytes; SDP at most 32768 UTF-8 bytes (line at most 2048);
  candidate line at most 1024 UTF-8 bytes. Oversized bodies/SDP/candidate get
  `413 payload_too_large`; wrong content type gets `415`; invalid schema/fields
  get `400 invalid_request`. Submitted invalid values (for example an extra
  `media` sentinel) are never echoed.
- SDP must be video-only direct WebRTC: first line `v=0`, required `o=/s=/t=`,
  exactly one `m=video` media section, no `m=audio`, no `m=application`/data
  channel, required `a=ice-ufrag:`, `a=ice-pwd:` and
  `a=fingerprint:sha-256 ` lines, and no `a=crypto:`. Every embedded
  `a=candidate:` line must pass the local candidate policy; at most 32 embedded
  candidates.
- ICE candidate policy (mirrored by the Safari sender client): UDP `host`
  candidates with component `1`, priority `1..2147483647`, port `1..65535`, and
  an address that is RFC1918 IPv4 (`10/8`, `172.16/12`, `192.168/16`), IPv6 ULA
  (`fc00::/7`), or a bounded mDNS `.local` hostname. Rejected: public/global,
  loopback, link-local, CGNAT `100.64/10`, multicast, unspecified, non-`.local`
  hostnames, `srflx`, `prflx`, `relay`, TCP/TLS, `raddr`/`rport`/`tcptype`, and
  unknown extensions. Optional bounded extensions allowed: `generation`,
  `ufrag`, `network-cost`, `network-id`. `sdpMid` is `0`/bounded token or null;
  `sdpMLineIndex` is `0` or null; at least one must be present. This rejects
  third-party STUN/TURN and unsupported paths fail closed.
- Per-session storage is in memory only: one offer, one answer, at most 32
  distinct candidates per party. No storage/disk/logging exists. The store is
  cleared immediately on stop/lock/disconnect/media-disconnect/permission-revoked/
  revoke teardown, authorization timeout/expiry, browser logout, grant
  revocation, or device revocation; the monitor and every request also prune
  non-active sessions.

### Exact receiver API for the TV (not implemented here)

A future Android TV receiver must use the existing TV mTLS endpoints and local
WebRTC stack; no receiver/media code is added by this change. Exact sequence:

1. Authenticate with the TV client certificate (mTLS) and identify the session
   through `GET /v1/tv/mirroring/sessions` or
   `GET /v1/tv/mirroring/sessions/{sessionId}`. Only sessions bound to this
   exact TV/room are visible.
2. After local physical remote confirmation on the TV (never remotely), send the
   exact approval body to `POST /v1/tv/mirroring/sessions/{sessionId}/approve`:
   `{"protocolVersion":"3.0","physicalRemoteConfirmed":true,"approvalChannel":"physical_remote_local_modal"}`.
   The page/browser cannot supply this approval.
3. Wait until the owner phone records explicit consent and starts the session
   (`state: "active"`, `mediaAllowed: true`, `stopRequired: false`). Do not create
   a receiver before this state.
4. Create the real receiver `RTCPeerConnection` with `{iceServers: []}` (no
   STUN/TURN), receive only video, reject/never accept audio or recording, and
   never route media through the hub. Poll
   `GET /v1/tv/mirroring/sessions/{sessionId}/signaling` for the phone offer.
5. Validate the offer with the same bounds/policy. `setRemoteDescription(offer)`,
   create an answer, `setLocalDescription(answer)`, then
   `POST /v1/tv/mirroring/sessions/{sessionId}/signaling/answer` with the answer
   object. For each local ICE candidate validate it locally, dedupe, stay within
   32 candidates, and `POST .../signaling/candidates` after the answer. Reject
   unsupported/public/relay/TCP candidates fail-closed.
6. Poll the signaling snapshot for `iceCandidates.ios`, validate each, and
   `addIceCandidate` only those from the bound phone party. Do not accept media
   frames as authorization.
7. Poll authorization every at most 1 second using the strict
   `mirroring.probe` frame with the TV `identity` from the session payload via
   `POST /v1/tv/mirroring/sessions/{sessionId}/probe`; validate the strict
   `mirroring.decision`. Compute the local deadline from the local probe send
   monotonic time: `min(probeSend + 5000ms, probeSend + validForMillis)`.
   Independently stop locally at 5 seconds without an allowed decision even if
   the hub is unreachable and direct media keeps arriving; see
   `EndpointCutoffGuard` and the existing `wire.py` receiver adapter.
8. On any denied decision (lock/revoke/disconnect/timeout/stop flags), HTTP
   `401/403/404/409`, stopped status, local timeout, track end, or media failure:
   clear the TV frame immediately, stop receiver capture, close the peer
   connection, and require a fresh session/approval/consent for any retry. No
   automatic restart. Report local stop/lock/disconnect/media-disconnect/
   permission-revoked through the matching TV teardown endpoint when appropriate.
9. Honest limitations: the TV receiver, media pipeline, 720p30/20-minute S2
   measurements, ARM/ABI support, background behavior, protected/DRM content
   (may stay black), and audio (not in this trial, `audio:false`) are not
   implemented or verified here. No AirPlay or platform mirroring is claimed.

### Safari no-Mac sender trial

The opt-in static sender trial lives in
[`scripts/mirroring-trial/safari/sender.html`](../../scripts/mirroring-trial/safari/sender.html)
and uses the phone endpoints above. The original `index.html`/`main.mjs` remain
the default local-preview-only trial; `sender.html` is separate and requires
same-origin existing owner cookie/CSRF authentication, explicit separate send
consent, an owner room from `/v1/session`, TV physical approval observed
through status polling, and a separate click before `getDisplayMedia`/WebRTC.
Safari capabilities fail closed if secure context, `getDisplayMedia`, or
`RTCPeerConnection` is missing. See the Safari README for exact limitations.

#### Explicit disabled-by-default hub registration and narrow file serving

`hub/mirroring/trial.py` exposes
`install_mirroring_trial(app, hub, config, *, coordinator=None, clock=None,
monitor_interval_seconds=0.1, safari_dir=None)`. It installs the same
authenticated control/signaling routes plus fixed literal same-origin GET/HEAD
routes for only the six files required by the sender document:

- `/mirroring-trial/safari/sender.html`
- `/mirroring-trial/safari/styles.css`
- `/mirroring-trial/safari/sender.mjs`
- `/mirroring-trial/safari/sender-api.mjs`
- `/mirroring-trial/safari/sender-core.mjs`
- `/mirroring-trial/safari/core.mjs`

Nothing is registered by default: `HubConfig.mirroring_trial_enabled` is
`false`, `NetworkWeb.app()` calls the installer only when that flag is
explicitly true, and a default hub returns `404` on every trial API and static
path. `HubConfig.mirroring_trial_safari_dir` defaults to the repository's
`scripts/mirroring-trial/safari` directory and may be overridden in config;
only the six allowlisted regular files relative to that directory can be read.
Directories, directory listings, hidden files, tests, README/docs, other
safari files (`index.html`, `main.mjs`), traversal/encoded paths, extra files,
and symlinks (file or root) return `404` and are never served. Requests use the
real hub HTTPS listener with its exact `Host`/`Origin` middleware; the handler
rechecks TLS/Host/Origin fail-closed.

The sender HTML response preserves all normal hub security headers
(`Cache-Control: no-store`, HSTS, `X-Content-Type-Options`, `Referrer-Policy`,
`X-Frame-Options`, no CORS) and restricts CSP to same-origin scripts/styles/
connections plus `media-src 'self' blob:` and `form-action 'none'` matching the
document's own meta policy; its `Permissions-Policy` is
`camera=(), microphone=(), geolocation=(), display-capture=(self)` so only the
trial document at the approved same origin is allowed display capture. The
other allowlisted static files keep the normal hub security headers unchanged
(including the normal policy without `display-capture`). No other page or
route gains display-capture permission.

### Signaling tests

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest hub.tests.test_mirroring_signaling -v
PYTHONDONTWRITEBYTECODE=1 python3 integration/mirroring-30/test_mirroring_trial_registration.py -v
node --test scripts/mirroring-trial/safari/tests/core.test.mjs scripts/mirroring-trial/safari/tests/sender.test.mjs
```

These are synthetic validation/UI-logic tests and isolated loopback route tests
only; no browser, real capture, devices, external network, or S1/S2/QA10 claim.
