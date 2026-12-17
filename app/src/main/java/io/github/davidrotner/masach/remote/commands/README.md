# Masach Remote — TV command gate and dispatch policy (2.0)

This package is the independent TV-side guard for closed remote commands. It
has no Android framework, network, database or persistence dependencies and is
safe to use from the future WSS client and Home/player/update adapters.

## Integration API

```kotlin
val ports = CommandPorts(
    home = object : HomeControlPort { /* navigate/select/back/openApp */ },
    link = object : LinkControlPort { /* open -> LinkOpenResult */ },
    player = object : PlayerControlPort { /* stopPlayback */ },
    update = object : UpdateCommandPort { /* check/setMode/requestDownload, no install */ },
    localApproval = object : LocalApprovalModalPort { /* showGuestLinkApproval/dismiss */ },
)
val gate = CommandGate(
    config = CommandGateConfig(), // 10 min dedupe, bounded entries, <=120s local modal
    ports = ports,
    instanceId = hello.instanceId,
    role = grantRole,
    connectionId = helloAck.connectionId,
    initialState = HostState(
        foreground = ForegroundState.HOME,
        remote = RemoteControlStatus.ACTIVE,
        localApproval = LocalApprovalState.inactive(),
        playback = playbackProjection.snapshot,
        approvedPackages = visibleApprovedPackages,
        roomName = roomName,
    ),
)

// Feed every WSS server text frame; raw URLs/package names are validated and
// hidden from GateDecision/log strings.
val decision: GateDecision = gate.handle(frameText, now)
```

- `GateDecision.Command` / `GateDecision.Update` are terminal results. Encode
  `applied`/`rejected`/`cancelled` as the corresponding `command.result` /
  `update.result` WSS message. `duplicate=true` means the cached result was
  returned without re-dispatch.
- `GateDecision.AwaitingApproval` means a guest `openLink` opened the local
  modal; wait for `gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK/BACK, now)`
  or `gate.tick(now)` (returns `APPROVAL_EXPIRED` at the bounded deadline).
  Only Android physical remote key events may construct `PhysicalRemoteEvent`.
- `GateDecision.DuplicateConflict` maps to HTTP 409 / no execution.
- `GateDecision.RejectedUnparseable` means the frame was malformed or not a
  closed typed command; no sequence/dedupe state changed and no port ran.
- `GateDecision.Ignored` is returned for `command.cancel` that does not match a
  pending, not-yet-dispatched command.

### State and modal lifecycle

- Call `gate.updateHostState(HostState(...))` on every foreground, remote
  status, local approval, playback or approved-package change. Inconsistent
  combinations are rejected by `HostState` construction.
- **Before showing any local approval window** (pairing, guest link, update
  install, screenshot, restore) call `gate.onLocalApprovalModalOpened(kind, now)`.
  It immediately blocks remote control, clears pending commands (returned in
  `ModalOpenResult.cleared`) and latches the modal guard. Only `stopPlayback`
  remains dispatchable by the role that has `remote.control`.
- Call `gate.onLocalApprovalModalClosed(now)` when the local window closes.
  Pending guest-link approval is rejected `approval_rejected`; a new normal
  host snapshot resumes control.
- On connection loss call `gate.connectionClosed(now)`; the pending guest
  approval is cancelled. On a new WSS session call
  `gate.beginConnection(connectionId, instanceId, role, now)`: sequence resets
  per connection while the 10-minute requestId dedupe memory survives reconnect.
- `gate.onLocalApprovalModalOpened(...)` is also the clearing path when another
  local modal replaces a pending guest window.

### Permissions and update safety

- Role permissions mirror `contracts/v1/policies/constants.json`: owner has all
  closed actions and owner-only update requests; `family_remote` has
  `remote.control`/`remote.open_app` only (no `openLink`, updates, profile or
  sharing mutations); `guest_share` only `link.share` with
  `approvalMode=tv_physical_per_item` and physical remote approval per item.
- Closed commands are only `nav.left/right/up/down`, `select`, `back`,
  `openApp`, `openLink`, `stopPlayback`. Update commands are only `check`,
  `setMode`, `requestDownload`. `install` is not a typed action, not accepted
  by the parser and not a method on `UpdateCommandPort`.

### Playback result truth

- `LinkControlPort.open` returns only a `LinkDisposition` and `handedOff`;
  command results never carry a `"playing"` status.
- Keep a `PlaybackProjection` in the player/Home integration:
  `onLinkRouted(requestId, disposition)` produces `opening_link` for the
  built-in player or `handed_off_to_app` (with `firstFrameAt=null`) for service
  app/external browser. Only `onFirstFrameEvent(requestId,
  PlaybackRoute.BUILT_IN_PLAYER, at)` for the matching request changes the
  snapshot to `playing` with `firstFrameAt`; all other routes/events are
  ignored. pass `playbackProjection.snapshot` into `HostState`/`DeviceState`.

### Privacy

`LinkUrl.forDispatch()` is the only API that returns the raw URL and is meant
only for the narrow link port. `LinkUrl.toString()`, command/terminal/prompt
strings, parse errors and dedupe entries contain hashes/fingerprints only; the
gate does not log, persist or return raw links or package names.

## Offline verification

Unit tests under `app/src/test/java/io/github/davidrotner/masach/remote/commands/`
use fake ports and the real `contracts/v1` examples/policy fixtures. No network,
device, secrets or persistence are used.
