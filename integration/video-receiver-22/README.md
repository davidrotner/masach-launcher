# Video receiver 2.2 integration (real Node remote upload + hub + actual Kotlin receiver)

Deterministic loopback-only cross-component harness that closes the Kotlin
video-receiver compatibility gap left by the earlier split tests:

- **Real remote upload path:** read-only reuse of
  `integration/video-22/remote_video_driver.mjs` and a temp snapshot of the
  actual `remote/assets/{api,domain,media,ui}.js` modules under Node talking to
  the real loopback hub with the owner session cookie/CSRF/Origin; real
  streaming SHA-256, chunk upload/resume and `runTransferUpload` polling.
- **Real hub + sandbox worker:** real `HubEnv` loopback HTTPS/WSS, temporary
  SQLite/data dir, ephemeral test PKI, real `hub/transfers/api.py`,
  `TransferStorageEngine` and bounded Bubblewrap/prlimit/ffprobe/ffmpeg MP4
  worker over the engine read-only FD (no synchronous validator/fallback).
- **Actual Kotlin receiver sources:** directly compiled (cached Kotlin compiler
  jars, no Gradle) actual `remote/pairing/**` and `remote/transfers/**`
  (excluding Compose/Media3 screen/engine) plus the actual
  `remote/transfers/video/**` pure classes:
  `VideoTransferWire`, `VideoTransferServerSession`,
  `VideoHubContentTransport.kt` (`OkHttpVideoRangeTransport`,
  `VideoRangeStreamOpener`, `VideoRangeResponseValidator`,
  `VideoRangeCalculator`), `VideoTransferReceiverController`,
  `VideoTransferPlaybackCallbacks`, `OkHttpTransferApprovalTransport`,
  `buildVideoMtlsClient`/`buildTransferMtlsClient` and `VideoPlaybackReporting`.
- **Synthetic playback engine only:** `android/VideoReceiver22Check.kt` supplies
  a test `VideoPlaybackEngine` that performs real closed single-range HTTP 206
  reads over the production OkHttp mTLS range transport and then emits
  synthetic track/size/duration/first-frame callbacks. There is **no Media3,
  Android runtime, decoder, codec or display** in this harness; synthetic
  callback dimensions/duration are not codec evidence.

## Run

```sh
./integration/video-receiver-22/run.sh -v
```

`run.sh` serializes targeted Kotlin compilation/test execution with
`flock /tmp/masach-night-gradle.lock` under `nice -n 5`, JDK21
(`/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64`), Android SDK
`/home/david/Android/Sdk` and `JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2`.
It performs no Gradle build and uses no devices/ADB, browser, external network,
production keys/services, commits or delegation.

Requirements (all local): Python with the hub's `aiohttp`, `cryptography` and
`jsonschema`; `node` 18+; the worker's local `ffmpeg`/`ffprobe`/`bwrap`/
`prlimit`; and the cached Kotlin compiler/stdlib/coroutines/OkHttp/Okio jars
plus `android-34.jar` used by `integration/transfers-22`. Synthetic MP4/source
fixtures are generated once under `/tmp/opencode` at test time.

## Asserted

- **Real remote upload + asynchronous verifying/status:** real Node driver
  `delayed` mode uploads the 4,300,000-byte moov-at-end MP4 while the real
  worker is deterministically gated. The server/Node observe `202 verifying`
  with `receipt:null`, no terminal state or WSS ready before release, then one
  worker call, one complete request with the loopback response dropped
  (`synthetic_lost_complete_response`), status reconciliation through real
  `GET /v1/transfers/{id}`, `stages` containing `verifying` once, 120 s video
  poll timeout, exact contract receipt keys/target/SHA/size, real WSS
  `transfer.ready` validation, and authenticated mutations with
  Origin/CSRF/Cookie. A second scenario uses real interrupted/resumed second
  chunk upload.
- **Strict Kotlin wire + exact target/binding:** the actual live WSS
  `transfer.ready` frame is parsed by actual `VideoTransferWire` strict exact-key
  parsing; actual `VideoTransferServerSession` offers it as `READY_TO_PLAY`
  with zero fetch/player work before `playPending`. Wrong room, wrong
  device/target, wrong connection, wrong instance frames and the actual frame
  presented to a second paired TV identity are rejected with exact
  `ROOM_MISMATCH`/`TARGET_DEVICE_MISMATCH`/`STALE_SESSION`, zero range
  requests/engine opens/temp files. Exact target device is asserted in parsed
  receipt and hub receipt schema.
- **Real Kotlin mTLS range reads + moov-at-end byte equality:** the synthetic
  engine opens real `VideoRangeStreamOpener` requests through
  `OkHttpVideoRangeTransport` (ephemeral test CA injected only through the
  existing `buildVideoMtlsClient` internal constructor seam; production
  platform-trust constructor unchanged) to the exact paired-origin
  `/v1/transfers/{id}/content` endpoint. It verifies closed `206` responses via
  actual validator and byte equality against the real source for:
  prefix `0-65535`, `moov`-at-end tail `moovStart-(size-1)`, `mdat` seek,
  cross-4MiB-chunk range, and two ranges reassembling the complete source
  (`0..chunk-1` + `chunk..size-1`). Every read checks exact `Content-Range`,
  `Content-Length`, `Content-Type: application/octet-stream`,
  `Accept-Ranges: bytes`, `Cache-Control: no-store`, no extra bytes, and no
  full-object request; no temp/download file is created.
- **First-frame truth:** after `playPending` and completed range reads but
  before synthetic callbacks the controller remains `OPENING`/not playing and
  emits no first-frame callback; synthetic tracks/size/duration also leave it
  `OPENING`/not playing; only the synthetic `onFirstFrameRendered` callback
  moves it to `PLAYING` with `playing=true`, `firstFrameRendered=true`, and
  exactly one callback per generation (duplicate ignored). Pause/resume and
  seek forward/back call the engine with exact bounded positions. Stale
  first-frame/ended/error callbacks after stop are ignored and state strings
  never leak the source digest.
- **Revoke/stop cleanup:** Kotlin controller physical stop,
  connection-lost, pairing-revoked, authorization-revoked and lifecycle-stop
  stop playback with the exact reason, invoke the matching stopped callback,
  call engine stop, leave no active range/temp file and ignore stale callbacks.
  Hub-side cleanup is verified for real Node `cancel`, owner `stopPlayback`
  command, console owner-grant revocation and TV WSS disconnect: hub temp files
  disappear, status is `cancelled` with `receipt:null`, content returns real
  `409 conflict` without marker bytes; Kotlin receiver using the pre-cleanup
  frame fails closed `FAILED CONFLICT` with a failed callback and no false
  first frame/playing.
- **Cancellation:** deterministic gated response stream (adapted from the
  transfers-22 `GatedInputStream`/`GatedResponse` seam) blocks actual Kotlin
  mTLS range streaming after 16 KiB while controller is `OPENING`. Physical
  stop cancels the real plan signal/stream, reader finishes with
  `VideoTransferFailureCode.CANCELLED`, opens no frame/error callback, closes
  the wrapped response, leaves no active range/temp file, and state is
  `STOPPED PHYSICAL_STOP`.
- **Guest physical approval (video):** real guest `POST /devices/{id}/transfers`
  returns `403 guest_approval_required` with zero temp files and real WSS
  `transfer.approval_required` validates against schema. Actual Kotlin
  `VideoTransferServerSession` creates only a local prompt: early
  `playPending` is `NOT_READY`, `NETWORK_COMMAND` approval is rejected
  `GUEST_APPROVAL_SOURCE_NOT_PHYSICAL` with zero HTTP/range calls, and only
  `PHYSICAL_REMOTE` approval posts the exact decision over real mTLS
  `OkHttpTransferApprovalTransport` (real hub `200`). After guest retry
  create/upload/complete (`202 verifying`, receipt null until ready), the real
  guest `transfer.ready` is accepted once with `guestApprovalGranted=true`,
  `GUEST_SHARE`, actual range reads incl. moov-at-end byte equality, synthetic
  first-frame truth and physical stop. Video reads do not consume the grant;
  real owner `stopPlayback` cleanup deletes temp bytes/cancels transfer/revokes
  the guest grant/session, and content returns `409 conflict`.

## Honest limits and exact notes

- **No codec/Media3/device claims:** Media3 ExoPlayer,
  `AndroidMedia3VideoEngine`/`VideoHubRangeDataSource`, `AudioTrack`/H.264/AAC
  decode, `SurfaceView`/`PlayerView` rendering, Android Keystore, Compose/Home
  or `AndroidVideoRuntimeDelegate` wiring are not compiled or executed here.
  Synthetic callbacks only drive the real controller/session state machine.
- **Ephemeral loopback origin trust:** production `ServerOrigin.parse` rejects
  `localhost`, and `OkHttpVideoRangeTransport`'s production constructor uses
  platform trust. This harness uses the existing internal
  `ServerOrigin.forLoopbackTest` + `buildVideoMtlsClient`/
  `buildTransferMtlsClient` test seams with an ephemeral CA trust manager, as
  `integration/transfers-22` does. Production trust/origin policy is unchanged.
- **Guest video sender UI:** the remote browser UI intentionally does not offer
  guest video (no guest device capability exposure); the guest leg therefore
  drives the guest create/chunk/complete/status API directly in Python after
  the Kotlin physical approval, while owner uploads use the real Node remote
  runner.
- **Hub cleanup command ack:** the stop-command cleanup test drains the real
  hub `command` envelope on the TV WSS and replies with a synthetic applied
  `command.result` (no Android runtime), after Kotlin's own stop/callback path
  was verified.
- **No real keys/devices/network:** only ephemeral test PKI and synthetic MP4
  fixtures generated locally; no production services or external network.
