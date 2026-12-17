# Remote updates bridge (`remote/updates`)

TV-side 2.0 owner-phone update bridge between authenticated per-room WSS
`update.command` frames and the existing application-scoped
`UpdateCoordinator` / `AndroidUpdateEngine`, plus strict outbound
`update.result` and `update.state` encoding for the v1 contracts.

This package does not open sockets, create a second sequence/dedupe tracker,
edit the engine, embed trust keys or expose a remote install path.

## Wiring API (for the future TV socket task)

1. Build the one shared `CommandGate` used for the whole TV WSS connection,
   passing `ports.update = OwnerPhoneUpdateCommandPort(engine)`:

```kotlin
val coordinator = (application as MasachApplication).updateEngine
val engine = AndroidOwnerPhoneUpdateEngine(applicationContext, coordinator)
val ports = CommandPorts(
    home = /* existing Home port */,
    link = /* existing Link port */,
    player = /* existing Player port */,
    update = OwnerPhoneUpdateCommandPort(engine), // check/setMode/requestDownload only
    localApproval = /* existing local modal port */,
)
val gate = CommandGate(
    ports = ports,
    instanceId = hello.instanceId,
    role = authenticatedRole,
    connectionId = helloAck.connectionId,
    initialState = hostState,
)
val bridge = RemoteUpdateBridge(
    identity = RemoteUpdateIdentity(
        deviceId = authenticatedDeviceId,
        roomId = authenticatedRoomId,
        channel = ContractChannel.fromWire(BuildConfig.RELEASE_CHANNEL) ?: error("channel"),
        gitRevision = BuildConfig.GIT_REVISION,
    ),
    engine = engine,
    commandGate = gate,
)
```

`AndroidUpdateEngine.applyModeAndSchedule(..., OWNER_PHONE)` is invoked only by
`AndroidOwnerPhoneUpdateEngine.applyModeAndSchedule`; keep the injected
coordinator the same application singleton used by `AndroidUpdateEngine` so the
engine mode and `UpdateJobScheduler` store/job stay synchronized.

2. For every inbound text frame that the socket identifies as an update
   command, call:

```kotlin
val session = RemoteUpdateSession(
    deviceId = connectionDeviceId,
    roomId = connectionRoomId,
    instanceId = connectionInstanceId,
    connectionId = connectionConnectionId,
    role = connectionGrantRole,
    authenticated = mtlsAuthenticated,
    active = !revoked && !closed,
    expiresAt = grantOrSessionExpiry, // optional; now >= expiresAt is rejected
)
when (val outcome = bridge.handleServerFrame(frameText, session, now)) {
    is RemoteUpdateInboundOutcome.Result -> sendText(outcome.message) // update.result
    is RemoteUpdateInboundOutcome.NotUpdateCommand -> gate.handle(frameText, now)
    is RemoteUpdateInboundOutcome.SessionRejected -> /* drop; no dispatch/state change */
    is RemoteUpdateInboundOutcome.Unparseable -> /* existing parse-failure handling */
    is RemoteUpdateInboundOutcome.DuplicateConflict -> /* existing 409/dedupe conflict path */
    is RemoteUpdateInboundOutcome.EncodingRejected -> /* fail closed; do not send */
    RemoteUpdateInboundOutcome.Ignored -> Unit
    RemoteUpdateInboundOutcome.UnexpectedDecision -> Unit
}
```

`UpdateSessionPolicy.check(identity, session, now)` is public for early socket
admission too. Only an authenticated, active, unexpired `room_owner` session
matching the bound TV device and room reaches the shared `CommandGate`.
Command expiry (5 s max), role/modal/foreground guards, target
connection/instance, per-connection shared sequence and 10-minute requestId
dedupe/conflict remain owned by `CommandGate` (same stream as `command`).
Unknown actions (including `install`) and extra/invalid params fail in
`CommandWireParser` before gate/engine mutation. A rejected/failed/unauthorized
frame never starts engine work.

3. Observe `coordinator.state` (the bridge reads the same flow) and on changes
   call `bridge.encodeUpdateState(session, now)`. Send
   `RemoteUpdateStateOutcome.Encoded.message` (`update.state`); `Unavailable`
   means the engine has no truthful initialized installed identity yet, so do
   not invent or reuse a stale state; `SessionRejected` must not be sent.

## Engine port

`RemoteUpdateEngine` deliberately contains only:

- `checkNow()` -> `UpdateCoordinator.checkNow(OWNER_PHONE)`
- `downloadUpdate()` -> `UpdateCoordinator.downloadUpdate(OWNER_PHONE)`
- `applyModeAndSchedule(mode)` ->
  `AndroidUpdateEngine.applyModeAndSchedule(context, mode, OWNER_PHONE)`

There is no install, permission, local-approval, delete, defer, retry or
arbitrary cancel method. `OwnerPhoneUpdateCommandPort` maps engine results:
concurrent `Deduplicated` operations become `update_busy`, already-downloaded/
no-verified-update become `download_not_needed`, missing trust anchor/
unsupported device become `not_supported`, and persistence/startup failures
become `update_unavailable`. Manual mode still permits an explicit owner check
request; automatic mode checks/daily scheduling and unmetered-only automatic
download remain engine/scheduler semantics (`applyModeAndSchedule` persists the
mode and cancels/schedules the job). Explicit `requestDownload` never bypasses
engine single-flight, and repeated requests cannot start a duplicate download.
Remote cancellation is not an action; download cancellation from the local/TV
engine is reported truthfully as `download.status:"cancelled"` with error
`cancelled` (and mode changes keep their existing coordinator cancellation
behavior).

## State projection and privacy

`UpdateStateProjector` maps `UpdateState` to `ContractUpdateState`:

- Requires `initialized` and a valid observed SemVer installed version/code;
  otherwise `Unavailable` (no invented state).
- `lastCheck.succeeded`/`UP_TO_DATE` only from engine verified check state;
  offline maps to `network_unavailable`/`verification_timeout`, missing trust
  anchor maps to `not_supported`, and failure never shows success.
- Missing trust anchor strips `availableUpdate` and download details.
- `availableUpdate` only from still-valid verified engine metadata newer than
  installed, stable channel, bounded size, tag `tv-v<versionName>`.
- `install.status:"verified"` and `verification.status:"verified"` require
  engine post-install confirmation AND live observed installed identity/version
  matching the confirmed target; otherwise unverified/awaiting_report/failed.
- Revision increments only when projected content changes; timestamps use the
  supplied clock/engine last-success epoch.
- `UpdateWireCodec` validates closed v1 fields and 64 KiB frame bound, emits
  compact UTF-8 JSON in fixture field order and never serializes release notes,
  URLs, paths, signed bytes, keys, pending request ids or local files.

## Offline verification

Focused tests under
`app/src/test/java/io/github/davidrotner/masach/remote/updates/` use synthetic
contract fixtures, fake ports and the real coordinator with local fake
transport/storage. No network, device, ADB, secrets or production keys.

## Handoff notes

- Owned paths only: `app/src/main/java/io/github/davidrotner/masach/remote/updates/**`
  and matching tests under `app/src/test/java/io/github/davidrotner/masach/remote/updates/**`.
- The future socket owner should provide `RemoteUpdateSession` from its
  authenticated mTLS/room connection and route all commands through one shared
  `CommandGate` as shown above. No socket or engine edits were made here.
- Outbound `update.state` reporting and `update.result` replies are ready to be
  sent as WSS text frames by the socket; do not send when `Unavailable` or
  `SessionRejected`.
- No production metadata trust anchor was added; missing anchor remains fail
  closed (`not_supported`/failed state, no network work).
