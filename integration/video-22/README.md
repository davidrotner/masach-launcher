# Video 2.2 integration (real hub + sandbox MP4 worker + remote JS + mTLS TV)

Deterministic, loopback-only cross-component test of the actual 2.2 MP4 video
transfer stack:

- real loopback HTTPS/WSS `HubServer` via the existing
  `hub/tests/support.py` `HubEnv` harness (ephemeral test PKI, temporary
  SQLite/data dir, real browser/TV pairing/session grants/CSRF, mTLS identity);
- real `hub/transfers/api.py` + `TransferStorageEngine` and the real bounded
  Bubblewrap/prlimit/ffprobe/ffmpeg MP4 sandbox worker (`verify_fd`), with no
  synchronous validator or fallback configured;
- the actual `remote/assets/{api,domain,media,ui}.js` modules imported by Node
  from a temporary `remote/` snapshot, talking to the real hub over ephemeral
  loopback TLS with Node WebCrypto/streaming SHA-256 and the real
  `hashFileIncremental`/`runTransferUpload` runner;
- an authenticated synthetic mTLS TV performing real full and single-range
  content GETs, including `moov`-at-end seeking and exact source byte equality.

## Run

```sh
./integration/video-22/run.sh
# or
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/video-22/test_video_22.py -v
```

Requirements (all local, no downloads): Python with the hub's existing
`aiohttp`/`cryptography`/`jsonschema`, `node` 18+ (tested on 24), and the
worker's existing local `ffmpeg`/`ffprobe`/`bwrap`/`prlimit`. No Gradle, JVM,
browser automation, device, external network, production service/key, commit
or delegation is used.

## Synthetic source

Generated once at test time under `/tmp/opencode` (when present), never
committed: a 0.25 s 64x48 H.264 baseline + AAC clip encoded with ffmpeg
`-threads 1`, `-filter_threads 1`, `-threads 1` and `OMP_NUM_THREADS=1`, then
padded with a top-level `free` box after `mdat` and before `moov` to exactly
4,300,000 bytes. That is a valid short `moov`-at-end MP4 larger than the
4,194,304-byte HTTP upload chunk cap, so the remote runner must send two
chunks. The real sandbox worker itself enforces single-thread ffmpeg/ffprobe
and bounded CPU/wall/memory/FD limits.

## Asserted

- **Explicit video capability required:** the paired main TV initially sends
  hello/state `transfers:{supported:true,images:true}` (no `video` key). The
  real remote domain returns `videoCapability.supported=false`,
  `canStartVideoTransfer=false`, policy `allowVideo=false`, rejects MP4
  preflight with reason `video`, renders no video input / “not offered” copy;
  the actual `api.createTransfer` video request against the real hub returns
  `409 not_supported` and creates zero temp files.
- **Authenticated owner hash/create/upload:** after the same paired TV
  reconnects with explicit `video:true`, Node uses the real owner session cookie
  and in-memory CSRF from `api.getSession`, validates the MP4 header through
  real `domain.validateMediaSelection`, hashes all 5 bounded 1 MiB slices with
  real `media.hashFileIncremental` (exact equality with Python SHA-256), and
  creates the transfer through real `api.createTransfer`/response validation.
- **Interrupted/resumed chunk:** `runTransferUpload` sends the first 4 MiB
  chunk through the real API to the real hub. The loopback fetch adapter then
  injects one local network failure before the second chunk is sent (no hub,
  worker, API or runner behavior is mocked); the runner returns paused at
  4,194,304 bytes. The real runner re-reads `GET /v1/transfers/{id}`, validates
  the status through real `deriveTransferStatusResponse`, sees
  `receivedBytes == nextOffset == 4,194,304`, state `uploading`, `receipt:
  null`, and resumes from `nextOffset` through the real API.
- **Verification:** resume uploads the remaining bytes, calls real complete;
  the hub verifies full SHA-256/size and quickly returns `202 verifying` with
  `receipt:null`, then runs the real sandbox MP4 worker in a tracked background
  task over the engine read-only FD. The real Node runner polls
  `GET /v1/transfers/{id}` (stages include `verifying`) until status returns
  `ready_for_target` with the exact target-bound receipt. The test also
  inspects engine state to confirm `_validator is None` and the recorded
  evidence came from `hub.transfers.video.OfflineVideoValidator` with width 64
  / height 48, exact source hash/size; the live WSS `transfer.ready` frame
  validates against `ws-server.schema.json` and matches the receipt. All
  POST/PUT/DELETE requests carried real Origin/CSRF/Cookie.
- **Deliberately delayed verifying:** the real worker call is wrapped with an
  event gate and the actual gateway status method is observed. The Node
  runner must receive a real `verifying` status with `receipt:null` before the
  test releases the worker; before release there is no terminal/ready status
  and temp bytes remain. The runner derives the video poll timeout from the
  transfer kind when `maxVerifyMs` is omitted (120 s vs 45 s wall, covering
  two queued workers plus margin). After release the same run reaches ready
  with one worker invocation and a valid WSS-ready receipt.
- **Lost complete response:** the loopback fetch adapter completes the real
  `POST .../complete` at the hub (202, background verification starts) then
  drops the response to Node. The runner does not resend complete: it
  reconciles via real `GET` status, polls `verifying`, and reaches the same
  exact receipt with exactly one complete request and one worker invocation;
  all POST/PUT/DELETE requests still carry real Origin/CSRF/Cookie.
- **No false displayed receipt:** after create/first chunk/before resume there
  is no receipt; the receipt has only the exact contract keys (no
  displayed/played field); the real rendered ready UI says the video has not
  been displayed or played and does not start automatically, contains no
  `<video>`, autoplay, blob URL or data-video URL. `transfer.ready` is treated
  only as verification/target-binding, not display acknowledgement.
- **Authenticated TV full/range reads and seek:** the synthetic mTLS TV fetches
  full `200` content equal byte-for-byte to the generated source with
  `application/octet-stream`, `Accept-Ranges: bytes`, `Cache-Control: no-store`,
  `X-Content-Type-Options: nosniff` and no filename/Content-Disposition.
  Single-range `206` checks cover a prefix, a range crossing the 4 MiB chunk
  boundary, the `moov`-at-end tail seek, an `mdat` seek, and two ranges that
  reassemble the entire source exactly. Malformed multi-range returns `416`
  with `Content-Range: bytes */size`, no media bytes and no cleanup. Repeated
  ranges leave the temp file and `ready_for_target` receipt intact.
- **Wrong-room denial:** a video-capable TV in another room using its real mTLS
  certificate gets `404 not_found` on content; that room's authenticated owner
  gets `404` on status, cancel and create targeting the main room's TV; a
  browser cookie without client cert gets `401` on content; temp bytes and
  source marker are not exposed and the main transfer remains intact.
- **Cleanup:** real `api.cancelTransfer` through Node (validated with
  `deriveTransferCancelResponse`/`deriveTransferStatusResponse`) returns
  `cancelled`; hub temp files are deleted; subsequent status has state
  `cancelled` and `receipt: null`; TV content fetch returns `409 conflict` and
  no marker/source bytes.

## Resolved in this batch (2026-12-16)

1. **Quick `202 verifying` + bounded status polling.** Hub `complete_transfer`
   now verifies full-file SHA-256/size off the event loop, returns `202
   verifying` with `receipt:null`, and runs one tracked background verification
   task. Repeating complete while verifying reuses that task (no duplicate
   worker); ready repeats return the same receipt. The real JS runner now
   exercises the `verifying` poll path against the real hub, including a
   deliberately gated worker.
2. **Verification timeout alignment.** `runTransferUpload` and
   `pollTransferVerification` derive their default poll budget from the
   transfer kind even for direct callers: images 30 s, video 120 s (2 x 45 s
   worst-case queued video wall + 30 s margin). Remote transfer requests now
   have bounded timeouts (`15 s` status, `60 s` mutate/complete). A lost
   complete response reconciles through status first, never blindly repeating
   complete; the real loopback test drops one complete response after the hub
   accepted it and reaches ready with one complete request and one worker call.
3. **Cancellation/concurrency safety.** Hub tracks verification tasks by
   transfer id, cancels them on cancel/revoke/logout/expiry/disconnect/stop/
   sweep/close, and refuses to submit late evidence once state is terminal.
   The single video worker slot and read-only source FD remain held until the
   actual worker thread finishes even when the task is cancelled/retried, so
   no second decode overlaps or resurrects receipts/notifications. Guest and
   image flows remain intact.

## Remaining cross-component gaps / constraints

1. **No display/playback acknowledgement.** `ready_for_target` and WSS
   `transfer.ready` prove verification and target binding only; there is no
   TV-to-hub/browser “displayed/played” receipt/endpoint. The browser honestly
   says not displayed/played; this integration uses a synthetic mTLS range
   client, not Android TV decoder/player UI or device display.
2. **Capability source split (structural note).** The browser device view reads
   `capabilities` from device hello (`capabilities_json`), while the hub
   transfer gateway checks current `state.capabilities` first
   (`state_json`). A TV that changed transfer capability only in state without
   reconnecting hello could make browser offering and hub enforcement disagree;
   this test keeps hello/state consistent (`video` omitted initially, then both
   explicitly true after reconnect).
3. **Guest video remains browser-unoffered.** Hub contracts/API support guest
   video after physical TV approval, but guest sessions/grants expose no
   device capability so the remote UI stays image-only; not exercised here.
4. **No media logging/privacy assertion in this harness.** Existing hub tests
   cover no-media logging/audit/SQLite marker checks; this integration focuses
   on the real remote/hub/worker/TV range flow and does not duplicate those
   broader hub lifecycle/guest/revocation suites.
5. **Worker threads cannot be killed by asyncio cancellation.** Cancelled
   verification discards its result and holds the semaphore/FD until the
   bounded worker thread exits; the worker's own 45 s wall / 30 s CPU subprocess
   bounds keep that wait finite. The delayed test releases its gate explicitly.
