# Masach 2.2 — JPEG/PNG and verified MP4 transfer API contract

Status: **implemented in development hub for 2.2, still disabled in 2.0**
(`openapi.json` transfer paths keep `x-masach-enabled-in: "2.2"` and
`x-masach-enabled-in-2.0: false`). Supported media are verified JPEG/PNG
images and verified MP4 (`video/mp4`) with one H.264 video stream
(`avc1`/`avc3`) and zero or one AAC audio stream, up to 1080p30 SDR and
500 MiB. HEIC and every other container/codec (MOV/HEVC/HDR/4K, HTML, ZIP,
APK, playlists, animated images, DRM/external-reference/fragmented MP4) fail
closed. No client filename/extension is ever accepted or stored.

## Phone/browser endpoints

All browser endpoints require the exact HTTPS Host, `__Host-masach_session`
cookie, and on POST/PUT/DELETE exact `Origin` plus session-bound
`X-Masach-CSRF`; all responses are `Cache-Control: no-store` and errors use the
closed error envelope with fixed data-free reason codes (never media bytes,
file names, URLs, paths or hashes).

1. **Create** — `POST /v1/devices/{id}/transfers`
   - Request `TransferCreateRequest` (strict, no extra fields):
     `{protocolVersion:"1.0", kind:"image", mediaType:"image/jpeg"|"image/png",
     sizeBytes, sha256}` or
     `{protocolVersion:"1.0", kind:"video", mediaType:"video/mp4",
     sizeBytes, sha256}`.
   - Authorized: `room_owner` with `transfer.create` for the target device's
     room. `family_remote` is `403`. `guest_share` requires the existing
     `single_link_item` scope (`remainingItems<=1`,
     `requiresTvApprovalPerItem:true`) **plus explicit physical TV approval**
     (below); otherwise `403 forbidden` with `details.reason
     ="guest_approval_required"` and `approvalId`/`expiresAt`.
   - Target must be an active, unrevoked paired TV in the same room. Its
     hello/state `capabilities.transfers` must explicitly opt in:
     `supported=true` and `images=true` for image/jpeg|png, or
     `supported=true` and `video=true` for video/mp4. Missing/false `video` is
     an images-only TV and fails closed for video (`409 not_supported`) before
     quota/temp allocation. Missing `transfers` fails closed for all media.
   - Success `201 TransferCreateResponse` with server transfer id, quota and
     expiry; declared size reserves quota/disk before any file exists.
   - `image/heic`, GIF/WebP, `video/quicktime`, etc fail `415
     unsupported_media_type`; no temp file is created. Video above 500 MiB or
     image above 25 MiB fails `413` before file creation.
2. **Status/resume** — `GET /v1/transfers/{id}`
   - Same owner grant/session (or approved single-item guest) only; foreign
     room `404`; other grant `403`. Returns `TransferStatusResponse` with
     `receivedBytes == nextOffset` and target-bound receipt only when ready.
     Never returns content.
3. **Chunk upload** — `PUT /v1/transfers/{id}`
   - Same auth as status. Body is raw `application/octet-stream` (never form
     data/multipart). Required headers: `Content-Range: bytes start-end/total`
     with `start == nextOffset`, `total == sizeBytes`, chunk length `<=4 MiB`;
     `X-Masach-Chunk-SHA256: <64 lowercase hex>`.
   - Server verifies exact body length and per-chunk SHA-256 before appending;
     rejects gaps/overlaps/duplicate offsets with `409 conflict` and
     `details.expectedNextOffset`; hash mismatch `400`; oversized `413`; disk
     free space rechecked and partial writes rolled back.
   - Success `200 TransferChunkResponse` with new `nextOffset`; resume by
     reading status again and continuing from `nextOffset`.
4. **Complete** — `POST /v1/transfers/{id}/complete`
   - Same auth. Body `TransferCompleteRequest`
     `{protocolVersion, sha256, sizeBytes}` (strict).
   - Server verifies actual full-file SHA-256/size (rejects metadata/hash/size
     mismatch and deletes temp bytes). On a valid complete it transitions to
     `verifying` and returns quickly with `202 TransferCompleteResponse`
     `{state:"verifying", receipt:null}` while one background verification
     task runs the private read-only FD through the bounded no-network sandbox
     worker **outside the event loop**. Evidence is bound to the engine's
     actual full hash/size and exact transfer id, media type, width/height <=50
     MP for images or <=1080p30 SDR for video. JPEG/PNG use the image worker;
     MP4 uses the `hub/transfers/video` worker over the full read-only FD (no
     1 MiB prefix fallback, no synchronous validator/fallback). Video
     verification uses bounded concurrency, default 1 full decode at a time,
     so one CPU is not oversubscribed.
   - Clients poll `GET /v1/transfers/{id}` with bounded timing until status
     moves from `verifying` to `ready_for_target` with the exact target-bound
     `TransferReceipt` (bound to `targetDeviceId`/transfer/hash/size/expiry),
     or to `rejected`/`expired`/`cancelled` with `receipt:null` and temp
     deletion. Fake HTML/truncated/trailing/animated/decoder bomb/HEIC/
     unsupported MP4 containers or codecs fail closed. Repeating complete
     while verifying attaches to the existing task (no duplicate worker);
     repeating complete on a ready transfer is idempotent and returns the same
     receipt without re-verifying. If the complete response is lost, clients
     reconcile through status instead of blindly repeating complete; if status
     still reports an incomplete upload they may retry complete later.
   - Verification cancellation is terminal-safe: cancel, grant/session/device/
     room revoke, logout/expiry, playback stop/disconnect, sweep/expiry or hub
     close cancels the verification task and deletes bytes; a late worker
     result is discarded and can never resurrect a receipt/notification. The
     video concurrency slot and read-only source FD stay held until the actual
     worker thread exits, even under cancellation/retry.
5. **Cancel** — `DELETE /v1/transfers/{id}`
   - Same auth. Deletes partial/ready temp bytes immediately, clears pending
     notification/guest metadata, returns `200 TransferCancelResponse`;
     repeated cancel is idempotent (same `cancelledAt`). Other terminal states
     conflict `409`.

## TV mTLS endpoints and WSS hooks

1. **Fetch/range** — `GET /v1/transfers/{id}/content`
   - Security `tvMtls` only (client certificate identity, no browser cookie or
     query token). The authenticated device must be a paired, unrevoked TV in
     the same room as the transfer, match `receipt.targetDeviceId`, and
     advertise the transfer capability for that exact media type
     (`supported=true` plus `images=true` for images or explicit `video=true`
     for video; video is rechecked on every fetch).
   - Without a `Range` header: `200` with `Content-Type:
     application/octet-stream`, `Content-Length`, `Accept-Ranges: bytes`,
     `Cache-Control: no-store`; no filename/path. Body is streamed in bounded
     64 KiB chunks with positioned reads, never loaded wholly into RAM.
   - Exactly **one** HTTP byte range is supported:
     - `Range: bytes=start-end` (end past EOF is clamped),
     - `Range: bytes=start-`,
     - `Range: bytes=-suffix`.
     A satisfiable range returns `206 Partial Content` with
     `Content-Range: bytes start-end/<size>`, `Content-Length: <range length>`,
     `Accept-Ranges: bytes`, `Cache-Control: no-store`, and only that byte
     slice streamed in bounded chunks. Seeking MP4 files (including
     `moov`-at-end by requesting the tail range, then mdat/seek ranges) works
     without downloading or buffering the whole clip. A satisfiable range that
     covers the whole file still uses `206`.
   - Malformed, reversed, zero-suffix, overlong, multiple/comma ranges
     (`bytes=0-1,3-4`), or unsatisfiable ranges (start >= size) return `416`
     with `Content-Range: bytes */<size>`, `Accept-Ranges: bytes`, `no-store`
     and a closed JSON error envelope (`code:"invalid_request"`,
     `details.reason:"range_not_satisfiable"`). No media bytes are returned.
   - Wrong target `403`; foreign room/unknown `404`; verifying/not-ready/
     cancelled/expired `409`; missing/invalid cert `401`.
   - **Receipt and range semantics:** video temp bytes and its target-bound
     ready receipt remain valid across multiple single-range GETs under the
     same receipt. The first range never deletes/consumes the transfer, the
     receipt or a guest grant; status still reports `ready_for_target` with the
     same receipt until an explicit cleanup trigger. For images, a full `200`
     guest fetch still consumes/revokes the one-time guest item and deletes
     bytes as before; a partial image range does not consume it early.
   - **Cleanup triggers:** temporary bytes are retained until cancel,
     rejection, grant/session/device/room revocation, TV WSS disconnect,
     `stopPlayback` command or TV playback ending/stopping, unused/receipt
     expiry (15 min), absolute expiry (2 h), sweep, or hub close/startup cleanup.
     Video cleanup on stop/disconnect cancels only target-bound video records
     (deletes bytes, clears receipt/notification; guest item grant/session is
     revoked); JPEG/PNG explicit-cancel/expiry semantics remain unchanged. A
     disconnect does not revoke the paired device identity—it may reconnect
     for new transfers. Mid-stream expiry/revoke stops reads without pretending
     success.
2. **Ready notification** — hub → TV WSS message `transfer.ready`
   (`TransferReadyMessage` in `ws-server.schema.json`):
   `{type:"transfer.ready", protocolVersion:"1.0", connectionId,
   targetInstanceId, deviceId, roomId, requesterRole, receipt}` (owner
   `room_owner` / guest `guest_share`; matches the TV receiver's
   `IncomingTransfer` envelope fields). Sent to the live target TV when
   verification completes; pending ready receipts are re-sent on reconnect and
   pruned on fetch/cancel/revoke/expiry/sweep. For video, stop/disconnect
   cleanup removes both bytes and pending notification.
3. **Guest approval request** — hub → TV WSS message
   `transfer.approval_required` (`TransferApprovalRequiredMessage`):
   `{type, protocolVersion, connectionId, targetInstanceId, requestId,
   role:"guest_share", grantId, approvalMode:"tv_physical_per_item",
   mediaType, sizeBytes, sha256}`. Sent when an unapproved guest attempts
   create; no transfer/temp file exists yet. `mediaType` is
   `image/jpeg|image/png` (max 25 MiB) or `video/mp4` (max 500 MiB).
4. **Guest physical decision** — `POST /v1/tv/transfers/approvals/{requestId}`
   - `tvMtls` only; only the exact addressed target TV/room can decide and it
     must still advertise capability for the pending media type (including
     explicit `video=true` for video).
   - Request `TransferGuestApprovalDecisionRequest`:
     `{protocolVersion:"1.0", decision:"approve"|"reject",
     physicalRemoteConfirmed:true, approvalChannel:"physical_remote_local_modal"}`.
   - Response `200 TransferGuestApprovalDecisionResponse`
     `{protocolVersion, requestId, decision, decidedAt}`. Approve lets the guest
     retry the identical create once (`201`); reject/expiry denies without
     creating a transfer. Guest scope is reserved to `remainingItems=0` on
     creation and its grant/session are revoked after delivery/stop/cancel/
     rejection/expiry; no repeat access. For guest video, multiple ranges
     under the same receipt do not consume the grant; stop/disconnect/cancel/
     expiry does.
5. **Capability and hub announcement** — `DeviceCapabilities.transfers` is
   optional; absence fails closed. `HelloAckMessage.hubCapabilities.transfers =
   true` announces hub support. TV must advertise it in hello/state. An
   images-only TV sends `{supported:true, images:true, video:false}` (or omits
   `video`) and never receives video; a video-capable receiver opts in with
   `video:true`.

## Retention, limits, concurrency and time constraints

- Limits: 25 MiB / 50 MP image, 500 MiB MP4, 4 MiB chunk, 2 GiB temp quota,
  1 GiB reserved free disk, 1 active upload/room, 2/home, absolute expiry 2 h,
  abandoned upload deletion 10 min, unused ready temp deletion 15 min, member
  cleanup sweep contract interval 300 s (plus lazy checks on operations/reads);
  private non-backed-up `data_dir/incoming-transfers` `0700`, files `0600`,
  server-derived names, `O_NOFOLLOW`, startup/close cleanup.
- Video verification worker bounds (defaults in `VideoLimits`): max 500 MiB
  (524,288,000 bytes), H.264 only baseline/main/high/extended 8-bit
  yuv420p/yuvj420p progressive, orientation-aware <=1920x1080, <=30 fps, SDR,
  zero/one AAC stream; `moov` atom <=16 MiB; sandbox CPU 30 s, wall 45 s,
  decode timeout 30 s, address space 1 GiB, 64 FDs, 16 MiB file-write ceiling,
  core 0, 64 MiB tmpfs, <=1 KiB worker output, single-thread ffmpeg (`-threads
  1`, `-filter_threads 1`, `OMP_NUM_THREADS=1`), Bubblewrap user/pid/net/mount/
  ipc/uts/cgroup namespaces with UID/GID 65534, all capabilities dropped, no
  `/home`/repo mount, read-only source stdin FD, no decoder in the hub
  process. Clips longer/more complex than the 30 s CPU / 45 s wall budget fail
  closed (`worker_timeout`) rather than skipping decode; calibrate/measure on
  the deployment NUC.
- Hub-side video verification concurrency is bounded to **1 concurrent full
  decode** by default (`DEFAULT_VIDEO_VERIFICATION_CONCURRENCY=1`), off the
  event loop in the worker executor; additional completions wait for the slot.
  The slot is retained until the worker thread actually finishes even when the
  awaiting verification task is cancelled by cancel/revoke/stop/expiry/close.
- Verification timeout alignment: the hub complete call returns `202
  verifying` after full-file hash/size (not after worker decode), and status
  polling is bounded client-side. Remote `media.js` derives its default poll
  budget from the transfer kind even for direct callers: images `30 s`, video
  `120 s` (`2 x 45 s` worst-case queued video worker wall plus `30 s` margin
  for scheduling, polling and bounded status requests). Transfer API requests
  have explicit bounded timeouts too (`15 s` status, `60 s` mutations/complete)
  so a stalled fetch cannot hang a runner; lost complete responses reconcile
  via status and never duplicate verification.
- Measured local loopback reference (ephemeral test PKI/SQLite, synthetic
  0.25 s 64x48 H.264/AAC clip padded with a `free` box to 1,350,000 bytes and
  `moov`-at-end, one nice'd process/one CPU, not real Wi-Fi/device):
  create 2.0 ms, single-chunk 1.35 MB upload 9.6 ms (~134 MiB/s loopback TLS),
  full read-only-FD sandbox verification complete 245 ms, `moov` tail range
  (1,465 bytes) 7.9 ms, 64 KiB range 2.1 ms, full 1.35 MB GET 11.9 ms
  (~108 MiB/s), cancel 2.6 ms. These are local synthetic measurements, not a
  guarantee for larger/high-complexity clips, phone Wi-Fi, or server load;
  the 30 s/45 s worker budget and single video concurrency slot are the
  practical ceiling.

## Revocation and privacy

- Revocation hooks: grant revoke, session logout/expiry, console device revoke,
  target/room hooks, TV disconnect, stopPlayback/playback stop, hub close and
  sweep delete temp bytes immediately, cancel bound transfers and cancel their
  background verification tasks without resurrection of ready receipts or
  notifications.
- No media logging: no hub logger calls in transfers; errors/audit contain only
  fixed reason/action codes; audit rows contain only time/random id/action/
  result. Media bytes, file names, paths, URLs and hashes are not logged.
- QA09 honesty: rotated JPEG orientation is parsed by the image worker (1–8)
  but not returned in receipt/status, and the hub performs no EXIF/GPS stripping
  or retained copy; TV/app must apply orientation and strip location metadata
  before any owner-approved retained wallpaper copy. Video is not transcoded,
  remuxed or stripped; no EXIF/GPS handling exists for MP4 in the hub; phone
  lock, real TV display/player UI and devices are outside hub tests.

## Contract/test files

- Schemas: `v1/schemas/transfer.schema.json`, `common.schema.json`
  (`DeviceCapabilities.transfers`), `ws-server.schema.json`
  (`TransferReadyMessage`, `TransferApprovalRequiredMessage`,
  `HubCapabilities.transfers`), `audit.schema.json`.
- Examples/manifest: `ws-server-transfer-ready.json`,
  `ws-server-transfer-ready-video.json`,
  `ws-server-transfer-approval-required.json`,
  `ws-server-transfer-approval-required-video.json`,
  `transfer-create-request-video.json`,
  `transfer-guest-approval-decision-request.json`,
  `transfer-guest-approval-decision-response.json`,
  `ws-client-hello-transfers-2.2.json`.
- Hub tests: `hub/tests/test_transfer_api.py`,
  `test_transfer_video_api.py`, `test_transfer_video.py`,
  `test_transfer_storage.py`, `test_transfer_worker.py`.
- Contract tests: `contracts/tests/test_transfer_contract.py`; run
  `python3 contracts/validate.py`.
