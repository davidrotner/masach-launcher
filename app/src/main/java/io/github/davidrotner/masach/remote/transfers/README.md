# TV-side 2.2 image receiver

Aligned with the final `hub/transfers/api.py` and `contracts/TRANSFERS-2.2.md`.
Only JPEG/PNG images are enabled; HEIC and video fail closed. Shared Home,
socket, manifest, Gradle and hub files are not modified by this package.

## What is enforced

- **Paired identity/room/device binding:** `TransferReceiverBinding.fromIdentity`
  copies `deviceId`, `roomId`, `roomName`, canonical `serverOrigin` and the
  certificate window from a verified `TvClientIdentity`. Every WSS
  `transfer.ready` is also checked against the authenticated socket
  `connectionId`/`targetInstanceId` (passed only after hello.ack), the frame's
  `roomId`/`deviceId` and the receipt's `targetDeviceId` before any offer,
  fetch or disk allocation.
- **Actual hub wire:** `TransferWire` strictly parses:
  - `transfer.ready` with exact keys `type, protocolVersion, connectionId,
    targetInstanceId, deviceId, roomId, requesterRole, receipt`;
  - `transfer.approval_required` with exact keys `type, protocolVersion,
    connectionId, targetInstanceId, requestId, role=guest_share, grantId,
    approvalMode=tv_physical_per_item, mediaType, sizeBytes, sha256`;
  - `POST /v1/tv/transfers/approvals/{requestId}` response
    `{protocolVersion, requestId, decision, decidedAt}`;
  - the target-bound `TransferReceipt` (JPEG/PNG only, <=25 MiB, lowercase
    SHA-256, `expiresAt > readyAt`). Duplicate JSON keys, wrong types, floats
    for integers, unknown top-level fields, bounded-depth/size limits and
    mismatched request/decision values fail closed.
- **Guest approval before any fetch:** `TransferServerSession` turns
  `transfer.approval_required` into a local prompt only. `decideGuestApproval`
  accepts only `PHYSICAL_REMOTE` (network commands are rejected without I/O),
  posts the exact body
  `{protocolVersion:"1.0", decision, physicalRemoteConfirmed:true,
  approvalChannel:"physical_remote_local_modal"}` over mTLS to the exact paired
  origin, parses the 200 response strictly and only then records the approved
  digest. The controller cannot fetch while waiting for guest approval.
  A `transfer.ready` with `requesterRole=guest_share` is offered already
  satisfied only when its exact media type/size/SHA-256 matches a locally
  approved digest; a still-pending matching approval is rejected
  (`NOT_APPROVED`), a rejected digest is rejected (`GUEST_APPROVAL_REJECTED`),
  and an unknown guest digest remains behind the controller's explicit local
  physical `approveGuest` gate. Prompts expire locally after 30 s (matching the
  hub default timing; the frame has no expiry field) and are cleared with
  pending cancel signals on disconnect/revocation/lifecycle stop.
- **Original hub only, auth-bound mTLS, no redirects:** both
  `OkHttpTransferContentTransport` (`GET /v1/transfers/{id}/content`) and
  `OkHttpTransferApprovalTransport` (`POST /v1/tv/transfers/approvals/{requestId}`)
  derive their URL only from the canonical paired origin, use the TV client key
  manager, platform trust store and strict default hostname verification, and
  disable redirects/SSL redirects, proxy, cookies, cache, retries and auth
  challenges. The controller rejects all 3xx, `Location`, non-identity
  encoding, non-`application/octet-stream` content type and missing/mismatched
  `Content-Length`.
- **Never equate receipt/upload/fetch success with display:** `offer()` only
  reaches `READY_TO_FETCH` (or `AWAITING_GUEST_APPROVAL`); only `fetchPending()`
  after exact bounded size + full SHA-256 + MIME/magic/dimension header parse +
  bounded decoder dimension match and temp deletion can transition to
  `DISPLAYING`. `TransferReceiverState.displaying` also requires a non-null
  decoded image.
- **Private no-backup temp + cleanup:** `PrivateTransferTempStore` root is a
  real non-symlink `0700` directory, files are `0600` random names without
  extension/client id, opened/deleted without following symlinks; production
  `AndroidNoBackupTransferTempStore` roots under `noBackupFilesDir/remote/transfers`.
  Temp bytes are deleted before display, on every failure/cancel/stop and on
  controller creation sweep. Stale fetch/decode completions after stop are
  closed and never displayed.
- **No blocking I/O under controller lock:** all transport calls, response
  closes, decoder calls, temp creation/deletion and image closes happen outside
  the controller monitor. Stop hooks publish the cleared state/closed image
  synchronously and cancel the call signal (OkHttp `call.cancel()`); the worker
  thread performs the blocking response close. `fetchPending()`,
  `decideGuestApproval()`, and approval/content HTTP must run on a worker, not
  the Android main thread.

## Exact Home/socket wiring API

Shared files still need the following integration (not edited here):

1. **Socket model/parser (`remote/socket`):**
   - In `SocketModels.kt` add `TvTransferCapabilities(supported=true,
     images=true, video=false)` to `TvDeviceCapabilities` and simplify
     `SocketMessages.capabilitiesJson` to emit
     `"transfers":{"supported":true,"images":true,"video":false}` in both
     hello and every state frame. Without it the hub fails create/fetch with
     `409 not_supported`.
   - Add `SocketServerMessage.Transfer(val event: TransferServerEvent)` and in
     `SocketWireParser.parseServerMessage` route `"transfer.ready"` /
     `"transfer.approval_required"` to
     `TransferWire.parseServerEvent(text)` (map `TransferFormatException` to
     `SocketParseFailure.INVALID_FIELD`). In `TvSocketClient`:
     `handleConnectedMessageLocked` must verify `event.connectionId ==
     connectionId && event.targetInstanceId == instanceId` (reject stale
     otherwise), `touchActivityLocked`, then call new
     `TvSocketHooks.onTransferEvent(event)`; reject it while `HELLO_PENDING`.
2. **Runtime glue (`ui/remotehome/AndroidRemoteRuntime.kt`):**
   - When `repository.createMtlsIdentity()` succeeds, build once per session:
     ```kotlin
     val binding = TransferReceiverBinding.fromIdentity(identity)
     val transferController = TransferReceiverController(
         binding = binding,
         transport = OkHttpTransferContentTransport(identity),
         tempStore = AndroidNoBackupTransferTempStore(appContext),
         decoder = AndroidTransferImageDecoder(),
         clock = clock,
     )
     val transferSession = TransferServerSession(
         binding = binding,
         controller = transferController,
         approvalTransport = OkHttpTransferApprovalTransport(identity),
         clock = clock,
     )
     ```
     Expose `val transferState = transferController.state` and
     `val transferGuestApproval = transferSession.guestApproval` as
     `StateFlow`s (separate from link guest approval).
   - Hooks: `onHelloAck` -> `transferSession.attachConnection(ack.connectionId,
     ack.instanceId)` on `serialExecutor` before/after coordinator ack;
     `onTransferEvent(event)` -> `serialExecutor.execute {
     transferSession.onServerEvent(event, now()) }`; if the outcome is
     `Offered(ReadyToFetch)` submit `transferController.fetchPending()` on a
     worker executor (never the socket lock/main thread). `onUnavailable` ->
     `transferSession.onConnectionLost()`; `onRevoked`, local unpair and
     `handleServerRevoked` -> `transferSession.onPairingRevoked()`; explicit
     grant revocation -> `transferSession.onAuthorizationRevoked()`;
     `onActivityStopped` / `stopCurrentForBackground` /
     `discardCurrentSession` -> `transferSession.onLifecycleStop()` (or
     `onConnectionLost` when the socket closes).
   - Timer: call `transferSession.tick(now())` on a worker every 1 s while a
     pending guest prompt or active transfer exists (for 30 s prompt expiry,
     receipt deadline and certificate expiry).
3. **Home UI/input (`ui/HomeScreen.kt`, `remote/commands/CommandModels.kt`,
   `ui/remotehome/RemoteHomeState.kt`):**
   - Render `TransferFullscreenImage(controller = transferController,
     onStopped = ...)` at the top of Home; suppress normal Home input while
     `transferState.displaying` or an approval prompt is visible. Physical Back
     on the image calls `transferSession.onPhysicalStop()` (the composable's
     BackHandler/dispose/ON_STOP hooks already call `onLifecycleStop`).
   - Add a local-only transfer guest approval overlay bound to
     `transferGuestApproval`. Add a closed `LocalApprovalKind.TRANSFER_GUEST`
     and `RemoteHomeBlockReason.TransferGuestApproval` so
     `RemoteHomeRegistration.notifyLocalApprovalModalOpened/Closed` pauses and
     clears network commands while the prompt is open. Route only physical
     remote OK (repeatCount 0) to a worker:
     `transferSession.decideGuestApproval(prompt.requestId,
     TransferApprovalDecision.APPROVE, TransferApprovalSource.PHYSICAL_REMOTE)`
     and Back to `REJECT`; network commands must never call it.
   - No upload/browser sender exists on the TV; no wallpaper-save retained copy
     exists here.
