# TV-side 2.2 private-hub MP4 video receiver (SPEC M2/M3)

Isolated package under `remote/transfers/video/**` aligned with the final
`contracts/TRANSFERS-2.2.md` MP4 contract and current `hub/transfers` API.
It owns only video range streaming, Media3 playback, video wire/approval
session and video receiver state. Shared Home/socket/runtime files,
capabilities, Gradle and hub files are intentionally not modified; **the
video transfer capability remains disabled (`video=false`) until shared
integration and real device decoder/player verification pass.**

## What is enforced

- **Private hub only, never public URL policy:** `OkHttpVideoRangeTransport`
  derives its URL only from the paired `TransferReceiverBinding`/mTLS
  `TvClientIdentity` canonical origin and exact `/v1/transfers/{id}/content`
  path. It uses the TV client certificate, platform trust store and strict
  default hostname verification, disables redirects/SSL redirects, proxy,
  cookies, cache, retries and auth challenges, and checks the identity
  certificate validity window. It never imports or consults
  `PublicLinkValidator`, `GuardedStreamOpener`, `DefaultHttpDataSource`,
  `DefaultDataSource` or any public URL/DNS allow policy.
- **Exact bound receipt/device/room:** `VideoTransferWire` strictly parses the
  exact hub `transfer.ready` / `transfer.approval_required` video frames and
  receipt (only `video/mp4`, <=500 MiB, lowercase SHA-256, opaque IDs,
  `expiresAt > readyAt`, exact keys, duplicate/wrong-type/unknown field
  rejection). `VideoTransferServerSession` binds each frame to the
  authenticated socket `connectionId`/`targetInstanceId` and paired
  `roomId`/`deviceId`/`receipt.targetDeviceId`; `VideoTransferReceiverController`
  rechecks room/device/certificate window and local deadline before any
  player/network work.
- **Guest physical approval:** `transfer.approval_required` only creates a
  local 30 s prompt. `decideGuestApproval` rejects `NETWORK_COMMAND` with zero
  I/O and posts the exact physical decision over the hardened mTLS approval
  endpoint (`OkHttpTransferApprovalTransport`) only for `PHYSICAL_REMOTE`;
  approved/rejected digests are recorded only after the strict 200 response and
  epoch/connection recheck. A matching guest `transfer.ready` is offered as
  satisfied once; a pending matching digest fails closed `NOT_APPROVED`, a
  rejected digest fails `GUEST_APPROVAL_REJECTED`, and an unknown guest ready
  stays behind the controller's explicit physical `approveGuest` gate.
- **Strict range streaming aligned to final 206/416 contract:**
  every Media3 request is converted to one closed `Range: bytes=start-end`
  computed from the receipt size (no full-file/200 request). Responses must be
  `206 Partial Content` with exact single `Content-Range:
  bytes start-end/total` matching the requested start/end/total==receipt size,
  exact `Content-Length == end-start+1`, `Content-Type:
  application/octet-stream`, identity/absent encoding, `Accept-Ranges: bytes`
  if present, no `Location`/redirect and total/length inside 500 MiB limits.
  `200` (`RANGE_UNSUPPORTED`), `3xx`/`Location`, `416`, `401/403/404/409`,
  wrong/missing/duplicate headers, non-identity encoding and mismatched
  start/end/total/length fail closed before any bytes are read. Bodies are
  streamed directly through a bounded wrapper (no full buffering/temp file);
  an early EOF fails `CONTENT_LENGTH_MISMATCH` and extra bytes are never read.
- **No full buffering / moov-at-end / repeated seeks / cancellation:**
  `VideoHubRangeDataSource` reads only the requested range through the direct
  response stream. Media3 `ProgressiveMediaSource` can request tail/seek ranges
  (including `moov` at the end), then `mdat`/seek ranges; repeated single-range
  requests use the same plan/cancel signal until stop. Stop/failure cancels
  the plan signal (`call.cancel()`/response close), stops/releases ExoPlayer
  and ignores stale callbacks; repeated `seekBy`/`seekTo` calls issue new
  engine seeks and ranges.
- **No unsupported codecs/DRM or false playing:** `VideoPlaybackPolicy`
  accepts exactly one H.264 (`video/avc`) video track plus zero/one AAC
  (`audio/mp4a-latm`) audio track, orientation-aware <=1920x1080, <=30 fps,
  SDR, no DRM/extra/subtitle/data tracks, decoder-supported. Media3 uses
  `ProgressiveMediaSource` with a fail-closed default source factory and
  `DrmSessionManager.DRM_UNSUPPORTED`; `onTracksChanged`/`onVideoSizeChanged`
  fail closed before playing. State `playing` is true only in `PLAYING` and
  only after the engine's real `onRenderedFirstFrame` for the current
  generation. First frame before accepted tracks fails closed.
- **Auth loss / lifecycle stop:** `onConnectionLost`, `onPairingRevoked`,
  `onAuthorizationRevoked`, `onLifecycleStop`, `onPhysicalStop` and expiry/
  certificate `tick` stop the receiver, cancel in-flight range calls, release
  the player and publish cleared state. Range/player `401`/`403`/TLS/identity
  errors stop playback (`FAILED` + engine stop); no retry/fallback.
- **Truthful callbacks/StateFlow:** `AndroidVideoTransferReceiver.state` and
  `VideoTransferServerSession.guestApproval` expose redacted state/prompts;
  `VideoTransferPlaybackCallbacks` emits exact first-frame/ended/failed/stopped
  events outside controller locks. Hooks never contain URL/digest/media bytes.

## Final contract alignment (hub/transfers)

- Supported video: verified MP4/H.264/AAC <=1080p30 SDR <=500 MiB; hub rejects
  others before receipt. Receiver only handles `video/mp4`.
- mTLS fetch: no `Range` -> 200; exactly one satisfiable
  `Range: bytes=start-end` / `bytes=start-` / `bytes=-suffix` -> `206` with
  `Content-Range: bytes start-end/total`, `Content-Length`, `Accept-Ranges:
  bytes`, `Cache-Control: no-store`; malformed/multi/unsatisfiable -> `416`
  with `Content-Range: bytes */total` JSON error. Our adapter always sends a
  closed range and expects exact matching 206 (clamped/closed range still 206).
- Video receipt/temp bytes survive multiple single-range GETs; repeat seeks
  and `moov`-at-end work. Cleanup triggers include cancel, rejection,
  grant/session/device/room revocation, TV WSS disconnect, `stopPlayback`
  command, TV playback ending/stopping, expiry/sweep. Shared runtime must
  report playback opening/playing/ended/failed/stopped to the coordinator so
  hub `on_tv_state_changed`/`on_stop_playback` can clean target video bytes.

## Exact integration API for shared Home/socket/runtime owner

Shared files still need these edits (not made here; **keep `video=false` until
integration and real device verification are complete**):

1. **Capability (disabled now):** leave
   `TvTransferCapabilities(supported = true, images = true, video = false)`
   in `AndroidRemoteRuntime.kt` and all hello/state capability serialization.
   Hub requires explicit `supported=true && video=true` for video create/
   approval/fetch; images-only falls closed `409 not_supported`. Only after
   wiring + real device H.264/AAC 1080p30 playback/first-frame QA passes, set
   `video=true` for this receiver.
2. **Socket parsing/hooks (`remote/socket`):**
   - Add `SocketServerMessage.VideoTransfer(val event: VideoTransferServerEvent)`
     and `TvSocketHooks.onVideoTransferEvent(event: VideoTransferServerEvent) {}`.
   - In `SocketWireParser.parseServerMessage`, for `type` `transfer.ready` /
     `transfer.approval_required`, call
     `VideoTransferWire.parseServerEventIfVideo(text)` first. If non-null route
     as `VideoTransfer`; if null fall through to the existing image
     `TransferWire.parseServerEvent(text)`. Map `VideoTransferFormatException`
     to `SocketParseFailure.INVALID_FIELD`.
   - In `TvSocketClient.handleConnectedMessageLocked`, reject video events while
     `HELLO_PENDING`; verify `event.connectionId == connectionId &&
     event.targetInstanceId == instanceId` (stale reject otherwise);
     `touchActivityLocked`; call `hooks.onVideoTransferEvent(event)`.
3. **Runtime glue (`ui/remotehome/AndroidRemoteRuntime.kt`):** after
   `repository.createMtlsIdentity()` succeeds, build once per session:
   ```kotlin
   val videoBinding = TransferReceiverBinding.fromIdentity(identity)
   val videoReceiver = AndroidVideoTransferReceiver(
       context = appContext,
       identity = identity,
       clock = clock,
       callbacks = videoCallbacks,
   )
   val videoSession = VideoTransferServerSession(
       binding = videoBinding,
       controller = videoReceiver.controller,
       approvalTransport = OkHttpTransferApprovalTransport(identity, clock),
       clock = clock,
   )
   ```
   Expose `videoReceiver.state: StateFlow<VideoTransferReceiverState>` and
   `videoSession.guestApproval: StateFlow<VideoGuestApprovalPrompt?>` separately
   from image transfer state/prompt.
   - `onHelloAck` -> serial executor
     `videoSession.attachConnection(ack.connectionId, ack.instanceId)`.
   - `onVideoTransferEvent(event)` -> serial executor
     `videoSession.onServerEvent(event, now())`. If outcome is
     `Offered(ReadyToPlay)` call `videoReceiver.controller.playPending(now())`
     on the **Android main thread** (Media3 requirement; never on socket lock/
     worker). If `Offered(AwaitingGuestApproval)` show local physical gate;
     physical OK calls `videoReceiver.controller.approveGuest(transferId,
     PHYSICAL_REMOTE)` then `playPending` on main. `GuestApprovalPrompted`
     shows the local prompt. Blocking approval network
     (`videoSession.decideGuestApproval(...)`) runs on a worker/serial executor,
     never on main and never under a controller lock.
   - `onUnavailable` -> `videoSession.onConnectionLost()`; `onRevoked`, local
     unpair and `handleServerRevoked` -> `videoSession.onPairingRevoked()`;
     explicit grant revocation -> `videoSession.onAuthorizationRevoked()`;
     `onActivityStopped` / `stopCurrentForBackground` / `discardCurrentSession`
     -> `videoSession.onLifecycleStop()`. On runtime disposal call
     `videoReceiver.release()`.
   - Timer: every 1 s while `videoSession.guestApproval.value != null` or
     `videoReceiver.state.value.active` or controller `nextExpiryAt != null`,
     call `videoSession.tick(now())` (no engine calls; safe off main). It
     expires prompts, enforces receipt/certificate deadlines and stops playback.
   - Input/approval: add a distinct local-only kind
     `LocalApprovalKind.TRANSFER_VIDEO_GUEST` and
     `RemoteHomeBlockReason.VideoTransferGuestApproval`; while the video guest
     prompt/modal is open call `RemoteHomeRegistration.notifyLocalApprovalModalOpened/Closed`
     so network commands pause/clear. Route only physical remote OK
     (`repeatCount == 0`) to worker
     `videoSession.decideGuestApproval(prompt.requestId,
     TransferApprovalDecision.APPROVE, TransferApprovalSource.PHYSICAL_REMOTE)` and
     Back to `REJECT`; network commands must never call it.
   - `stopPlayback` command: extend the runtime's `PlayerControlPort.stopPlayback()`
     implementation (currently only `LinkDispatcher`) so if
     `videoReceiver.state.value.active` (or a video prompt is active) it calls
     `videoSession.onPhysicalStop()` and returns `Stopped` truthfully; otherwise
     keep the existing link player result. Do not report success for a video
     that was not active.
4. **Home UI/input (`ui/HomeScreen.kt`, `ui/remotehome/RemoteHomeState.kt`):**
   - Render `VideoTransferFullscreenPlayer(receiver = videoReceiver,
     onStopped = ...)` at the top of Home; suppress normal Home navigation/
     launch input while `videoReceiver.state.collectAsState().active` or a video
     guest prompt is visible.
   - While active player session: physical OK/DPAD_CENTER ->
     `videoReceiver.controller.handleRemoteKey(VideoRemoteKey.PLAY_PAUSE)` (or
     `togglePlayPause`), Left -> `SEEK_BACK`, Right -> `SEEK_FORWARD`, Back ->
     `videoSession.onPhysicalStop()` (composable BackHandler also stops). Route
     these only through controller methods; never inject raw key events.
   - `VideoTransferFullscreenPlayer` handles `ON_PAUSE` -> pause, `ON_STOP`/
     dispose -> `controller.onLifecycleStop()`, fullscreen black `PlayerView`
     Fit, no controller chrome.
5. **First-frame/playback reporting callbacks (hub cleanup):** wire
   `VideoTransferPlaybackCallbacks` to the shared coordinator/socket:
   ```kotlin
   val videoCallbacks = object : VideoTransferPlaybackCallbacks {
       override fun onFirstFrame(transferId: String, at: Instant) {
           // serialExecutor: report built-in player PLAYING with
           // requestId=transferId, firstFrameAt=at (only after this callback;
           // never from offer/playPending/onTracksChanged).
       }
       override fun onEnded(transferId: String) {
           // serialExecutor: report ENDED (firstFrameAt=null) so hub
           // on_tv_state_changed cleans target video temp bytes.
       }
       override fun onStopped(transferId: String?, reason: VideoTransferStopReason) {
           // serialExecutor: report ENDED/IDLE (truthful stop; no fake success)
           // so hub cleans video bytes on stop/lifecycle/disconnect.
       }
       override fun onFailed(transferId: String?, failure: VideoTransferFailureCode) {
           // serialExecutor: report FAILED with safe mapped errorCode,
           // firstFrameAt=null; hub cleans target video bytes.
       }
   }
   ```
   Existing `RemoteSessionCoordinator` has `onFirstFrame(requestId, at)`,
   `onPlaybackStopped()`, `onPlaybackFailed(code)` but its playback projection
   currently only opens via `onLinkRouted(...)`. To report a video transfer,
   shared owner must extend that projection (or add an equivalent coordinator
   method) to enter built-in-player `opening_link` with `requestId = transferId`
   on `ReadyToPlay/playPending` before first frame, then call
   `onFirstFrame(transferId, at)` from `onFirstFrame`. On `onEnded`/`onStopped`
   call `onPlaybackStopped()` (projection becomes `ended` with
   `firstFrameAt=null`); on `onFailed` call `onPlaybackFailed(<safe code>)`.
   All coordinator/socket state calls run on the same serial executor; none
   may claim `playing` before `onFirstFrame`.
6. **No upload/retained copy:** TV remains receiver-only; no browser sender,
   no wallpaper/retained copy for video.

## Remaining real device requirements (not verified here)

- Real MIBOX4/LEAP-S1 hardware H.264/AAC 1080p30 SDR decoder + Media3 1.4.1
  ExoPlayer rendering/audio; `VideoTransferFullscreenPlayer` surface,
  orientation/letterbox, pause/seek/end/Back/return to same tile.
- Real Android Keystore mTLS identity against the actual hub/domain cert,
  default hostname verification, range `206`/`416`, redirect/200 rejection,
  mid-stream auth/revocation/network loss stop and cleanup.
- Real `moov`-at-end seeking, repeated seeks, cancellation during blocked range
  calls, memory/no-full-buffering measurement, first-frame latency/performance.
- Real physical remote guest approval modal/flow and hub `transfer.ready` video
  frame; capability `video=true` only after wiring + device QA.
- Shared Home/socket/runtime integration and full Android Gradle/lint build
  remain for the shared owner; this batch verified isolated synthetic/fake
  JVM tests and targeted Kotlin compilation only (no device/network/services/
  keys/commits/delegation).
