# Masach 2.2 JPEG/PNG + verified MP4 transfer API (hub/transfers)

This package owns the 2.2 temporary media transfer API, storage engine,
bounded offline image/video verification workers, optional HTTP Range content
reads and their contracts/tests. It is wired into the hub through
`hub/transfers/api.py` and minimal registration in `hub/service.py` /
`hub/web.py`.

**Implemented in 2.2:** verified JPEG/PNG images (<=25 MiB, <=50 MP) and
verified MP4/H.264/AAC video (<=500 MiB, <=1080p30 SDR, one H.264 stream plus
zero/one AAC), 4 MiB ordered/resumable chunks, target-bound receipts, paired
room TV mTLS fetch with single-range GET 200/206/416, WSS notifications,
explicit guest single-item TV approval, cancellation, revocation, stop and
disconnect cleanup and sweep cleanup. **Fail closed:** HEIC, MOV/HEVC/HDR/4K,
fragmented/DRM/external-reference MP4, HTML, APK/zip, GIF/WebP, animated PNG,
truncated/trailing files and decoder bombs are rejected with `415`/worker
rejection and their temporary bytes are deleted. No endpoint is enabled in 2.0
(the OpenAPI 2.2 reservation flags remain).

## Exact HTTP/WSS phone and TV API

Browser endpoints require the existing `__Host-masach_session` cookie, exact
Host, and on mutations exact `Origin` + `X-Masach-CSRF`; responses are
`Cache-Control: no-store`, JSON errors use the closed hub error envelope with
fixed reason codes only (never media bytes, file names, URLs, paths or hashes).

| Method | Path | Auth | Result |
|---|---|---|---|
| POST | `/v1/devices/{id}/transfers` | browser cookie, `room_owner` + `transfer.create`, or `guest_share` single-item after explicit TV approval | `201 TransferCreateResponse`; reserves quota/disk; capability-gated paired room TV (`supported+images` for images, explicit `supported+video` for MP4) |
| GET | `/v1/transfers/{id}` | same owner grant/session (or approved guest) | `200 TransferStatusResponse` incl. `nextOffset`/receipt; no media |
| PUT | `/v1/transfers/{id}` | same owner grant/session (or approved guest) | `200 TransferChunkResponse`; raw `application/octet-stream`, required `Content-Range: bytes start-end/total` + `X-Masach-Chunk-SHA256`; exact nextOffset, <=4 MiB, hash/body length verified |
| DELETE | `/v1/transfers/{id}` | same owner grant/session (or approved guest) | `200 TransferCancelResponse`; deletes partial/ready temp bytes; idempotent |
| POST | `/v1/transfers/{id}/complete` | same owner grant/session (or approved guest) | `202 TransferCompleteResponse`; explicit finish; full hash/size then quick `verifying` with `receipt:null`; one bounded image/video sandbox worker task outside event loop; clients poll status; `ready_for_target` only with target-bound receipt |
| GET | `/v1/transfers/{id}/content` | **TV mTLS client certificate only** (`tvMtls`) | `200` full / `206` single range / `416` malformed, multi-range or unsatisfiable; streamed verified bytes for target TV only; wrong target `403`, foreign room/unknown `404`, not-ready/verifying/expired/cancelled `409` |
| POST | `/v1/tv/transfers/approvals/{requestId}` | **TV mTLS client certificate only** | `200 TransferGuestApprovalDecisionResponse`; target TV physical remote approval (`physicalRemoteConfirmed:true`, `approvalChannel:"physical_remote_local_modal"`) for one guest request of image or video |

Unsupported methods/paths fail closed (`405`/`404` JSON); no form-encoded or
multipart chunk uploads; browser/no-cert content requests return `401`/`403`.

### Phone (browser) flow

- Create with strict JSON: image
  `{protocolVersion:"1.0", kind:"image", mediaType:"image/jpeg"|"image/png",
  sizeBytes, sha256}` or video
  `{protocolVersion:"1.0", kind:"video", mediaType:"video/mp4", sizeBytes,
  sha256}` (no filename/extra fields). Images max 25 MiB; MP4 max 500 MiB.
- Read status for `nextOffset`, PUT chunks in strict order with
  `Content-Range` and `X-Masach-Chunk-SHA256` (each <=4 MiB); for resume
  re-read status and continue at `nextOffset`.
- POST complete with `{protocolVersion, sha256, sizeBytes}`; it verifies the
  full hash/size and returns quickly `202 verifying` (`receipt:null`). Poll
  status with a bounded budget until `ready_for_target` (with target-bound
  receipt) or `rejected`/`expired`/`cancelled` (no receipt; temp bytes
  deleted). Repeating complete while verifying reuses the single background
  task; repeating complete on ready returns the same receipt without
  re-verifying. Lost complete responses reconcile through status rather than
  blindly repeating complete.
- Cancel with DELETE; repeated cancel returns the same `cancelledAt`.
- Phone sends no filename and receives no media path; status only returns
  metadata and the target-bound receipt.

### TV capability, notification and fetch/range flow

- TV hello/state capabilities must include
  `"transfers": {"supported": true, "images": true, "video": false}` for
  images-only TVs (or omit `video`), and explicit `"video": true` to accept
  video. Creation, guest approval decision and mTLS fetch recheck capability
  for that exact media type; missing/false fails closed (`409 not_supported`)
  even if the device is paired. Default is off for images-only TVs.
- After verified completion the hub sends WSS `transfer.ready` to the live
  target TV connection: `{type, protocolVersion, connectionId,
  targetInstanceId, deviceId, roomId, requesterRole, receipt}` (receipt is the
  target-bound `TransferReceipt`; `roomId`/`requesterRole` map to the TV
  receiver's authenticated `IncomingTransfer` envelope; owner is `room_owner`,
  guest is `guest_share`). Pending ready notifications are re-sent when the
  same paired TV reconnects and dropped on fetch/cancel/revoke/expiry/sweep/
  stop/disconnect.
- TV fetches bytes only via mTLS `GET /v1/transfers/{id}/content` using its
  client certificate; no browser or other room device can read content.
  `Content-Type: application/octet-stream`, `Cache-Control: no-store`, no
  filename/path.
  - No `Range` => `200`, full `Content-Length`, `Accept-Ranges: bytes`.
  - One `Range: bytes=start-end`, `bytes=start-` or `bytes=-suffix` =>
    `206`, exact `Content-Range: bytes start-end/<size>` and `Content-Length`,
    streamed in bounded 64 KiB chunks with positioned reads (no full buffering).
    Works for seeking and `moov`-at-end MP4 by reading tail/moov and mdat
    ranges; end past EOF is clamped.
  - Malformed/reversed/zero-suffix/overlong/multi-range/unsatisfiable ranges
    => `416`, `Content-Range: bytes */<size>`, `Accept-Ranges: bytes`,
    `no-store`, JSON error `invalid_request` with
    `details.reason="range_not_satisfiable"`.
  - Multiple range requests under the same video receipt are valid: never
    delete/consume video bytes, receipt or guest grant after the first range.
- **Cleanup/receipt triggers:** video bytes/receipt are deleted on owner/guest
  cancel, rejection, grant/session/device/room revocation, target TV WSS
  disconnect (current connection loss/heartbeat timeout; not on identity
  revoke-only replacement supersede), `stopPlayback` command or TV playback
  ending/stopping, unused/receipt expiry (15 min), absolute expiry (2 h),
  sweep or hub close/startup cleanup. Stop/disconnect cancels target-bound
  video records only (`state:"cancelled"`, receipt null), preserves paired
  device identity, and revokes/ends a guest single-item grant/session.
  JPEG/PNG keep their existing explicit-cancel/expiry behavior.
- **Guest single item (SPEC M1/T3):** `guest_share` with the existing
  `single_link_item` scope (`remainingItems<=1`, `requiresTvApprovalPerItem`)
  cannot upload directly. POST create rejects `403 forbidden` with
  `details.reason="guest_approval_required"`, `approvalId`, `expiresAt`, and
  sends the target TV WSS `transfer.approval_required` with `requestId`,
  `approvalMode:"tv_physical_per_item"`, mediaType/size/sha256 (no media bytes;
  video/mp4 accepted up to 500 MiB). The TV shows a physical remote local
  modal and calls mTLS `POST /v1/tv/transfers/approvals/{requestId}` with the
  decision; approval rechecks capability for that media type. The guest must
  retry the identical POST create once after approval to get `201`.
  Rejection/timeout denies without creating a transfer or temp file. After
  full image delivery, or video stop/disconnect/cancel/rejection/expiry, the
  guest grant/session are revoked and remainingItems consumed to 0; no repeat
  access. A second create fails closed. Multiple video ranges do not consume
  the guest early.
- **TV display/wallpaper (not in hub endpoints):** the TV receives JPEG/PNG
  bytes plus receipt metadata; applying EXIF orientation, showing full screen,
  and any owner-approved "save as wallpaper" retained copy remain TV/app work.
  The image worker returns orientation only to validation and never writes a
  retained copy; the temporary fetched object still contains original
  metadata, so a retained wallpaper copy must strip EXIF/GPS and apply
  orientation locally before storage (QA09). Hub never decodes pixels or logs
  media. Video is not transcoded/remuxed; TV/app owns playback controls and
  stop behavior within the cleanup triggers above.

## Engine/worker enforcement (actual code)

- **Authorization binding:** each transfer is one media item immutably bound to
  owner `room_id`/`grant_id`/`session_id` and one active target device in the
  same room. `family_remote` denied; `guest_share` allowed only with valid scope
  and server-set `guest_approved` after explicit TV physical approval. Foreign
  rooms/devices return generic `404`; content only for the mTLS target device in
  the receipt.
- **Quotas/free space:** declared size reserves quota (`2 GiB` temp, `1 GiB`
  free reserve, one active upload/room, two/home) before file creation; every
  chunk rechecks free space and rolls back on write failure. Request/response
  contracts are validated against `contracts/v1/schemas/transfer.schema.json`.
- **Storage:** dedicated private `data_dir/incoming-transfers` (not backed up),
  real directory not symlink, `0700`, server-derived hex names, `0600`,
  `O_NOFOLLOW`; startup/close/purge/sweep remove leftovers/symlinks; files never
  named by client input and paths are never returned.
- **Completion verification:** `complete_transfer` streams the full sha256
  (bounded reads) and rejects declared metadata/hash/size mismatches, deleting
  temp bytes. For valid input the engine enters `verifying` and the API
  returns `202` with `receipt:null` immediately, starting at most one tracked
  background verification task per transfer (retries reattach; no duplicate
  worker). The task opens `VerificationSource` (read-only FD + engine's actual
  full-file sha256/size), runs the bounded worker off the event loop in the
  executor, and builds `ValidationEvidence` from `source.sha256`/
  `source.size_bytes` (never client fields). Images call
  `hub.transfers.worker.verify_fd`; video calls `hub.transfers.video.verify_fd`
  over the full FD with an `asyncio.Semaphore` bounded concurrency (default 1
  full decode at a time) so one CPU is not oversubscribed. The concurrency slot
  and read-only FD remain held until the worker thread actually exits even if
  the verification task is cancelled; late evidence is never submitted. The
  engine gate rechecks exact transfer id/hash/size/media type and state
  (`verifying`) before creating the receipt. Cancel/revoke/logout/expiry/
  disconnect/stop/sweep/close cancel tracked verification tasks and delete
  bytes, preventing resurrection or orphan work. No synchronous validator is
  configured; the hub process never decodes media. >1 MiB objects use the FD
  path directly (no 1 MiB prefix fallback). Missing sandbox/dependency, worker
  timeout or worker exception rejects and deletes temp bytes.
- **Video worker bounds:** H.264 (avc1/avc3) 8-bit yuv420p/yuvj420p
  progressive baseline/main/high/extended + zero/one AAC (mp4a), orientation-
  aware <=1920x1080, <=30 fps, SDR, self-contained non-fragmented MP4 <=500 MiB
  with moov <=16 MiB; sandbox CPU 30 s, wall 45 s, decode timeout 30 s, 1 GiB
  address space, 64 FDs, 16 MiB file-write ceiling, 64 MiB tmpfs, <=1 KiB
  worker output, single-thread ffmpeg/ffprobe, Bubblewrap namespaces with
  UID/GID 65534, no network, no `/home`/repo mount, read-only stdin FD. Clips
  over budget fail closed (`worker_timeout`); measure/calibrate on the target
  NUC.
- **Revocation/cleanup:** cancel, grant revoke, session logout/expiry, console
  device revoke, target/room hooks, TV disconnect/heartbeat loss,
  stopPlayback/playback end, unused/receipt expiry, abandoned 10 min, absolute
  2 h, startup cleanup, hub close and periodic hub sweep call engine hooks and
  remove partial/ready bytes immediately. Guest approval/grant metadata and
  pending notifications are cleared in the same paths.
- **Range streaming:** `GET /content` supports no Range (`200`) or exactly one
  byte range (`206`) with `Content-Range`/`Content-Length`/`Accept-Ranges:
  bytes`; malformed/multi/unsatisfiable ranges return `416` with `Content-Range:
  bytes */<size>`. Engine `ContentHandle.read(offset,length)` uses positioned
  `pread` and web streams <=64 KiB chunks, rechecking state/expiry/target/
  revocation per read; no full-file buffering. Video receipt/bytes are not
  consumed on first range; stop/disconnect/cancel/expiry/revoke cleans them.
- **Logging:** no logging call in this package or gateway; audit rows are only
  `occurred_at/action_id/action_type/result` (`transfer.create`,
  `transfer.complete`, `transfer.cancel`, `transfer.content`,
  `transfer.guest_approval`); errors/reasons are fixed data-free codes. Media
  bytes, file names, URLs, paths and hashes are never logged or put in errors.

## Throughput/time-limit reference

Measured locally (ephemeral loopback TLS/SQLite, one nice'd process, synthetic
0.25 s 64x48 H.264/AAC clip padded with a free box to 1,350,000 bytes,
`moov`-at-end): create 2.0 ms; single-chunk 1.35 MB upload 9.6 ms (~134 MiB/s
loopback); full read-only-FD sandbox verification complete 245 ms; `moov` tail
range (1,465 bytes) 7.9 ms; 64 KiB range 2.1 ms; full 1.35 MB GET 11.9 ms
(~108 MiB/s); cancel 2.6 ms. These are synthetic local reference numbers, not
real Wi-Fi/TV/phone throughput; the 500 MiB size cap, 4 MiB chunk, 30 s CPU /
45 s wall decode budget and default 1-video-verification concurrency are the
practical constraints. Larger/complex clips can fail closed on the decode
budget rather than skip validation.

## Remaining honest gaps / QA09

- HEIC conversion is not enabled (fail closed `415`); MOV/HEVC/HDR/4K/video
  remux/transcode are not enabled and fail closed.
- Rotated JPEG orientation is parsed by the image worker (integer 1–8) but not
  returned in receipt/status and no EXIF/GPS stripping or retained copy is done
  by the hub; target TV/app must handle orientation and privacy on any retained
  copy (QA09). MP4 metadata stripping/transcoding is not done.
- Phone lock, physical TV playback guidance, TV range-player UI and real
  devices/Safari/NUC deployment remain outside this hub batch; tests here use
  synthetic files on ephemeral loopback with temporary TLS/SQLite and local
  sandbox workers.
- Server reset currently deletes temp media via `Hub.close()`/next startup
  cleanup; there is no separate reset CLI/API in this batch.

## Tests

```sh
python3 -m unittest hub.tests.test_transfer_api hub.tests.test_transfer_video_api hub.tests.test_transfer_storage hub.tests.test_transfer_worker hub.tests.test_transfer_video -v
python3 contracts/validate.py
python3 -m unittest discover -s contracts/tests -v
```

`test_transfer_video_api.py` is lightweight serial loopback coverage using a
real synthetic >1 MiB `moov`-at-end MP4 generated locally with ffmpeg: strict
video capability opt-in/default-off, owner/guest auth and room isolation,
full read-only-FD worker verification off the event loop with bounded
concurrency, 200/206 ranges including seeking/moov tail and malformed/multi/
unsatisfiable 416 cases, no premature deletion after first range/receipt
semantics, guest video physical approval and multi-range grant lifetime,
stop/disconnect/expiry cleanup preserving JPEG/PNG, worker rejection/exception
and no-media-log checks.
