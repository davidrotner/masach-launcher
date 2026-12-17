# Masach 2.2 bounded offline image verification worker

This package is the bounded offline verifier for the reserved Masach 2.2
transfer validation gate. It verifies **JPEG and PNG only**; everything else
fails closed. It is not wired into HTTP/WSS routes, and the hub process still
does not decode media.

## Files

- `entry.py` — self-contained worker entrypoint run inside the sandbox. It
  receives the object on stdin (a read-only file descriptor), validates the
  JPEG/PNG container structure, then invokes ImageMagick with `-regard-warnings`
  to force a full decode to raw pixels sent to `/dev/null`. It returns one
  small typed JSON object to stdout. It never receives a filename or path.
- `probe.py` — fixed-path diagnostic run inside the same sandbox for actual
  isolation proof (namespaces, UID/GID, capabilities, no-new-privs, network,
  read-only root, tmpfs, and resource limits).
- `sandbox.py` — builds the fixed, no-shell Bubblewrap + `prlimit` invocation,
  passes the read-only FD as stdin, enforces a bounded stdout read, wall
  timeout, and process-group kill. Missing tools or platforms fail closed.
- `validator.py` — hub-side `OfflineImageValidator` implementing
  `hub.transfers.validation.TransferValidator`, plus `verify_fd`,
  `verify_bytes`, `validate_context` and `make_validation_evidence`. No image
  decoder is imported or invoked in the hub process.
- `protocol.py` — strict typed worker result decoding (bounded bytes, exact
  keys, fixed reason vocabulary, no booleans for integers, duplicate-key and
  extra-field rejection).
- `limits.py` — frozen contract limits and bounded process limits.
- `__main__.py` — `python3 -m hub.transfers.worker probe` diagnostic.

## Isolation actually enforced

The parent runs only a fixed argv list (no shell) through `prlimit`, then
Bubblewrap:

- new user, pid, network, mount, ipc, uts and cgroup namespaces
  (`--unshare-all --unshare-user --disable-userns`), `--new-session`,
  `--die-with-parent`;
- UID/GID `65534`/`65534`, `--cap-drop ALL`, cleared environment, and
  Bubblewrap's no-new-privs setting;
- read-only binds only for `/usr`, `/lib`, `/lib64`, `/bin`, plus a fixed
  `/worker/entry.py` (or `probe.py`) bind; new `/proc`, minimal `/dev`, and a
  bounded `tmpfs` `/tmp` (128 MiB default). No `/home`, `/etc`, repo tree, or
  host temp directory is mounted;
- `prlimit`: `RLIMIT_CPU` 10 s, `RLIMIT_AS` 1 GiB, `RLIMIT_NOFILE` 32,
  `RLIMIT_FSIZE` `max_bytes + 4 MiB`, `RLIMIT_CORE` 0;
- parent wall timeout 15 s with process-group kill; ImageMagick resource
  limits (`thread=1`, bounded memory/map, `disk=0`, time, width/height/area);
  worker stdout read capped at 1024 bytes; stderr discarded;
- source media is passed only as a read-only stdin FD. `verify_fd` rejects
  non-regular or writable descriptors. The worker never emits media bytes,
  EXIF/GPS fields, filenames, URLs, or decoder stderr.

Missing Linux/Bubblewrap/`prlimit`/Python/ImageMagick dependencies return a
rejection (`sandbox_unavailable` / `dependency_missing`) without spawning a
decoder or falling back to in-process decoding. Encoder/decoder setup failures
also fail closed.

## What the worker verifies

- Declared media type must be `image/jpeg` or `image/png` and must match the
  actual signature. HTML, APK/ZIP, GIF, WebP, HEIC, MP4/other files are
  rejected.
- Declared size must equal the exact object length and stay within 25 MiB; the
  worker reads at most `max_bytes + 1` bytes.
- Pixel count must stay within 50 MP. Dimensions are checked before invoking
  the decoder, and decoder resource limits guard the full decode.
- PNG: signature, IHDR constraints/bit-depth/color/interlace, chunk bounds and
  CRCs, PLTE rules, contiguous IDAT, bounded streaming zlib verification of the
  exact expected scanline size, IEND length zero at exact end-of-file, and
  rejection of APNG (`acTL`/`fcTL`/`fdAT`), trailing bytes, truncation, and
  unknown critical chunks.
- JPEG: SOI, marker/segment bounds and lengths, SOF precision/dimensions,
  SOS/scan parsing with byte stuffing/restart handling, EOI at exact
  end-of-file, trailing bytes/truncation rejection. EXIF orientation is parsed
  only as an integer 1–8 and returned as `orientation`; no other metadata is
  read or emitted.
- Full decode: ImageMagick/libjpeg/libpng must decode the whole image to raw
  RGBA pixels written to `/dev/null` with warnings fatal. A structurally valid
  container with corrupt pixel/filter data is rejected as `decode_failed`;
  timeouts/resource kills fail closed as `decode_timeout`/`decoder_limited`.
- Worker output is strict typed JSON:
  - accepted: `version`, `status`, `mediaType`, `width`, `height`,
    `orientation`, `bytes`;
  - rejected: `version`, `status`, `reason` from a fixed safe vocabulary.

## Integration with the current engine and hub

The engine's `ValidationContext.read_prefix` still clamps at 1 MiB for the
legacy synchronous adapter (`OfflineImageValidator`), which fails closed with
`source_truncated` above 1 MiB. The actual 2.2 HTTP API does not use that
prefix path: `TransferStorageEngine.open_verification_source(actor, id)`
returns a read-only engine-owned FD plus the engine's actual full-file SHA-256
and size while `verifying`; `hub/transfers/api.py` runs `verify_fd` in a worker
thread (`asyncio.to_thread`) and submits evidence built from those actual
bindings to `submit_validation_result`. This supports the full 25 MiB contract
including >1 MiB images with no in-process decode and no bypass of the worker.

```python
from hub.transfers.worker import verify_fd, make_validation_evidence

source = engine.open_verification_source(actor, transfer_id)
try:
    result = verify_fd(source.fd, source.media_type,
                       declared_size=source.size_bytes)
    evidence = make_validation_evidence(
        result,
        transfer_id=source.transfer_id,
        sha256=source.sha256,
        size_bytes=source.size_bytes,
        media_type=source.media_type,
    )
finally:
    source.close()
final = engine.submit_validation_result(evidence)
```

`test_direct_readonly_fd_evidence_flow_for_large_image` and
`hub/tests/test_transfer_api.py` exercise this flow against verifying temp
objects (including >1 MiB synthetic PNG). Rejected evidence deletes temporary
content through the engine rejection path. Endpoints are registered only in the
2.2 hub API and video/HEIC remain unsupported fail-closed.

## Unsupported honestly

- **HEIC**: not a contract `MediaType` here and no decoder validation was
  performed; rejected/unsupported, no conversion.
- **Video (MP4/H.264/AAC)**: not implemented in this worker. The existing
  `SafeHeaderValidator` remains only a bounded header pre-check; no full
  codec/1080p30 SDR/range-streaming verification is claimed.
- **Animated formats**: APNG is rejected as `animated_image`; GIF/WebP etc.
  are rejected as unsupported signatures.
- **EXIF/GPS removal / retained copy**: the worker returns only orientation
  and never writes a retained image. A future "save as wallpaper" copy still
  needs target/app-side orientation application and metadata stripping for
  QA09; this worker proves decode/dimensions/orientation only.

## Actual isolation proof (synthetic files only)

Command run locally, with only synthetic in-memory PNG/JPEG bytes:

```sh
python3 -m hub.transfers.worker probe
```

Captured output from this host (`Linux nuc-1 6.12.118+deb13-amd64`, Python
3.13.5, Bubblewrap 0.12.0, ImageMagick 7.1.1-43):

```json
{"capEff":"0000000000000000","etcVisible":false,"gid":65534,"homeVisible":false,"namespaces":{"cgroup":"4026533113","ipc":"4026533111","net":"4026533114","pid":"4026533112","user":"4026533174","uts":"4026533110"},"networkBlocked":true,"networkErrno":101,"noNewPrivs":"1","pid":2,"rlimits":{"as":[1073741824,1073741824],"core":[0,0],"cpu":[10,10],"fsize":[30408704,30408704],"nofile":[32,32]},"rootEntries":["bin","dev","lib","lib64","proc","tmp","usr","worker"],"rootWriteBlocked":true,"tmpWritable":true,"uid":65534,"version":1}
```

Meaning of the proof fields: UID/GID 65534, `CapEff` all zero, `NoNewPrivs`
1, all six namespace inodes differ from the host (asserted in tests),
`networkBlocked:true` with `errno 101` (`ENETUNREACH`) from a TEST-NET-1
connect attempt inside the isolated network namespace (no packet leaves the
host), root read-only write probe blocked, `/home` and `/etc` not visible,
only bounded tmpfs `/tmp` writable, and CPU/address-space/FD/file-size/core
limits applied.

Synthetic verification through the same sandbox in that run:

- valid synthetic 4×3 PNG (73 bytes) → accepted, `width=4`, `height=3`,
  `orientation=1`;
- valid synthetic 4×3 JPEG (286 bytes) → accepted, `width=4`, `height=3`,
  `orientation=1`;
- truncated PNG → `truncated_png`; JPEG with one trailing byte → `trailing_data`.

## Tests

```sh
python3 -m unittest hub.tests.test_transfer_worker -v
```

14 serial `unittest` tests cover decode acceptance/rejection, animated/bomb/
trailing/truncated/MIME cases, read-only FD and size limits, strict typed
output, missing-sandbox/dependency fail-closed behavior, metadata/log
non-leakage, actual Linux isolation proof, engine validator integration, the
1 MiB prefix fail-closed path, and the direct FD evidence/submit flow. No
Gradle, devices, external network, live services, secrets, system installs,
privilege changes, or commits are used.
