# Transfers 2.2 integration (real hub + worker + Kotlin receiver)

Deterministic local integration harness for the actual 2.2 transfer stack:

- real loopback HTTPS/WSS `HubServer` (`hub/tests/support.py` `HubEnv`,
  ephemeral test PKI, temporary SQLite/data dir, real session grants/CSRF);
- real `hub/transfers/api.py` + `TransferStorageEngine` + bounded sandbox
  `verify_fd` worker (Bubblewrap/prlimit/ImageMagick);
- synthetic deterministic PNG (1024x768) and JPEG (1200x900), each >1 MiB;
- directly-compiled actual Kotlin `remote/transfers/**` sources plus
  `android/TransferReceiverCheck.kt` (cached Kotlin compiler jars, no Gradle),
  consuming live server payload/receipt frames saved as fixtures and fetching
  the real hub content over real loopback TLS with mTLS
  `OkHttpTransferContentTransport` and `OkHttpTransferApprovalTransport`.

## Run

```sh
./integration/transfers-22/run.sh
# or
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 integration/transfers-22/test_transfers_22.py -v
```

Requirements: local Python (`aiohttp`, `cryptography`, `jsonschema`),
`magick`, `bwrap`, `prlimit`, JDK, Android platform jar
(`/home/david/Android/Sdk/platforms/android-34/android.jar`), and the Kotlin
compiler/stdlib/coroutines/OkHttp/Okio jars already in the local Gradle cache.
No network downloads, devices, production keys, or commit/delegation are used.
Set `MASACH_SKIP_KOTLIN` is **not** supported for this harness because the
Kotlin receiver is part of the required verification.

## Asserted

- **Wire alignment:** actual server `transfer.ready` includes
  `connectionId`, `targetInstanceId`, `deviceId`, `roomId`, `requesterRole`,
  `receipt`; actual `transfer.approval_required` and approval decision response
  validate against `ws-server.schema.json` / `transfer.schema.json`; Kotlin
  strict parsers accept those exact payloads.
- **Binding:** wrong `roomId`, top-level `deviceId`, receipt
  `targetDeviceId`, stale connection or instance are rejected with no network,
  no temp file, no decoder call and no displayed image.
- **Exact digests/sizes:** tampered receipt SHA-256 fails `DIGEST_MISMATCH`
  after fetching actual server bytes; wrong receipt size fails
  `SIZE_MISMATCH`; valid PNG/JPEG display exact dimensions, temp files are
  deleted before display, and state strings never leak digests.
- **Never upload/fetch-success == displayed:** after `offer`/receipt parsing the
  receiver is only `READY_TO_FETCH`; only verified `fetchPending()` reaches
  `DISPLAYING`. Midstream physical stop, stale decode completion after stop,
  and all failure paths end stopped/failed with no image and no temp files.
- **Guest no-preapproval fetch:** the real guest create returns
  `403 guest_approval_required`, the hub sends `transfer.approval_required`, and
  the Kotlin session cannot fetch; network-command approval is rejected with
  zero HTTP; only physical approval posts the exact mTLS decision body; the
  guest retries the identical create and only after real upload/complete/worker
  verification does the Kotlin receiver accept the `guest_share` ready frame,
  fetch over mTLS, display and clean up. Guest delivery consumes/revokes the
  grant and deletes hub temp bytes.
- **Cancellation/disconnect/revocation cleanup:** deterministic gated response
  around the real content response blocks midstream, physical stop cancels it,
  closes the response, deletes temp and never decodes; displayed real images
  are closed/cleared on connection-loss, pairing-revoked,
  authorization-revoked and lifecycle-stop hooks; stale decode never displays.
  Hub grant revocation deletes partial temp bytes immediately.
- **Lock/thread inspection:** Kotlin unit tests (direct targeted JUnit and/or
  targeted Gradle when run) assert a deliberately blocking `response.close()`
  never holds the controller monitor and stop returns promptly while a
  transport call is blocked.

## What is verified vs pending

Verified here: real loopback HTTP/WSS hub transfer endpoints, real storage
engine and sandbox worker (including >1 MiB FD path), real Kotlin receiver
wire parsing, real mTLS OkHttp content/approval transports, JVM ImageIO decode
of the synthetic images, deterministic cancellation/cleanup logic.

Pending / not claimed: Android `BitmapFactory`/Keystore/noBackupFilesDir on a
physical MIBOX4/LEAP-S1 or emulator, actual Android Compose fullscreen display,
Home/socket/UI wiring (shared files intentionally untouched; see the exact API
in `app/src/main/java/.../remote/transfers/README.md`), Safari/browser sender
UI, ring/phone-lock/disk-full on device, and QA09 visual/performance checks.
