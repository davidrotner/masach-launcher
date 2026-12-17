# Masach 2.2 bounded offline MP4 video verification worker

This package implements the **MP4 video branch** of the Masach 2.2 transfer
validation gate (SPEC M2/M3). It is wired into the 2.2 hub transfer gateway in
`hub/transfers/api.py` for `video/mp4` only when the paired target TV
explicitly advertises `capabilities.transfers.supported=true` and `video=true`
(images-only TVs default off and get `409 not_supported`). The gateway runs
`verify_fd` over the engine's full read-only verification FD outside the event
loop with bounded concurrency (default 1 full decode at a time) and exposes
single-range mTLS content GET 200/206/416 with stop/disconnect/expiry/revoke
cleanup. JPEG/PNG remain owned by `hub/transfers/worker/**`; `/v1/transfers`
paths stay disabled in 2.0.

The hub process never imports or runs a media decoder in-process. It resolves
existing local vetted tools (`/usr/bin/ffprobe`, `/usr/bin/ffmpeg`, plus
Bubblewrap/prlimit/Python), launches one fixed no-shell subprocess inside a
no-network sandbox over a read-only stdin FD, and strictly decodes one small
typed JSON result. Missing any tool or platform prerequisite fails closed.

## Supported and rejected

**Accepted:** ISO-BMFF/MP4 with a valid self-contained `ftyp`/`moov`/`mdat`
structure (including `moov` after `mdat` and bounded top-level `free`), exact
size `<= 500 MiB` (`524,288,000` bytes, `VIDEO_MAX_BYTES`), exactly one H.264
video stream (`avc1`/`avc3`, 8-bit `yuv420p`/`yuvj420p`, baseline/main/high/
extended profile) up to 1080p30 orientation-aware (`1920x1080` or
`1080x1920`; progressive; max 30 fps), SDR color tags, and zero or one AAC
audio stream (`mp4a`). The whole clip is decoded once inside the sandbox with
single-thread ffmpeg to the null muxer; decode errors/timeouts fail closed.

**Rejected fail closed:** wrong/mismatched declared size, over 500 MiB,
non-regular/writable source FD, non-MP4/HTML/APK/ZIP/HEIC/AVIF/MOV/quicktime
or unknown brands, playlists/HLS (`#EXTM3U`) and DASH/XML manifests, trailing
or truncated data, malformed boxes, fragmented/streaming MP4 (`moof`/`mvex`/
`sidx`/`styp`...), external data references (`dref` `url ` flags/strings,
`data_reference_index != 1`), DRM/encryption boxes (`pssh`, `encv`, `enca`,
`sinf`, `schm`, `tenc`, `senc`, ...), unexpected streams (multiple/extra
video or audio, subtitles/data/timecode/attached pictures), non-H.264 video,
non-AAC audio, unsupported pixel formats/bit depths/profiles, interlaced
video, >30 fps, >1080p dimensions, and HDR/Dolby Vision indicators
(PQ/HLG/SMPTE-428 transfer, BT.2020 primaries/colorspace, mastering/content
light metadata, DOVI side data/boxes).

## Sandbox actually enforced

`hub/transfers/video/sandbox.py` runs only a fixed argv list through `prlimit`
and Bubblewrap:

- new user, pid, network, mount, ipc, uts and cgroup namespaces
  (`--unshare-all --unshare-user --disable-userns`), `--new-session`,
  `--die-with-parent`, `--clearenv`;
- UID/GID `65534`/`65534`, `--cap-drop ALL`, read-only binds only for `/usr`,
  `/lib`, `/lib64`, `/bin`, the narrow Debian `/etc/alternatives` symlink
  directory (needed by ffmpeg's libblas/liblapack symlinks; no other `/etc`
  content), and the fixed `/worker/worker_entry.py` or `/worker/probe.py`;
  new `/proc`, minimal `/dev`, bounded tmpfs `/tmp`; no `/home`, repo tree or
  host temp directory;
- `prlimit`: CPU 30 s, address space 1 GiB, `nofile` 64, `fsize` 16 MiB,
  `core` 0; parent wall timeout 45 s with process-group kill; ffprobe stdout
  cap 64 KiB inside the worker, ffmpeg output cap 1 KiB, final worker stdout
  cap 1 KiB; ffmpeg/ffprobe forced to `mov` demuxer with
  `-protocol_whitelist file`, `-threads 1`, `-filter_threads 1` and
  `OMP_NUM_THREADS=1`;
- source is passed only as a read-only stdin FD; no media path, filename,
  metadata tags, decoded samples or decoder stderr enters the hub result.

Defaults live in `VideoLimits` and are bounded: `max_bytes = VIDEO_MAX_BYTES`
(500 MiB), `max_long_side = 1920`, `max_short_side = 1080`, `max_fps = 30`,
`cpu_seconds = 30`, `wall_timeout_seconds = 45`, `memory_bytes = 1 GiB`,
`max_output_bytes = 1024`, `decode_timeout_seconds = 30`. Long/high-complexity
clips that exceed the decode budget fail closed rather than skipping checks;
calibrate these limits on the deployment NUC after measurement.

## Integration API (wired in 2.2 gateway + standalone helpers)

Use the existing `ValidationEvidence` gate and the engine's read-only FD for
the full 500 MiB contract:

```python
from hub.transfers import MediaType, ValidationEvidence
from hub.transfers.video import (
    OfflineVideoValidator,
    VideoLimits,
    make_validation_evidence,
    verify_source,
    verify_fd,
    verify_bytes,
    run_video_probe,
)

# 1. Engine synchronous validation for small <=1 MiB clips:
#    engine = TransferStorageEngine(temp_dir, validator=OfflineVideoValidator())
#    (offline video validator rejects non-video types as unsupported_media_type;
#     route video/mp4 here and image/jpeg|png to OfflineImageValidator)

# 2. Full-size <=500 MiB flow: complete with validator=None -> VERIFYING,
#    then use the engine-owned read-only FD:
with engine.open_verification_source(actor, transfer_id) as source:
    result = verify_source(source)  # or verify_fd(source.fd, source.media_type,
                                     #              declared_size=source.size_bytes)
    evidence = make_validation_evidence(
        result,
        transfer_id=source.transfer_id,
        sha256=source.sha256,
        size_bytes=source.size_bytes,
        media_type=source.media_type,
    )
final = engine.submit_validation_result(evidence)
# accepted -> READY_FOR_TARGET + target-bound receipt with width/height;
# rejected -> REJECTED and temporary bytes deleted by existing engine path.

# 3. Offline helpers/diagnostics:
result = verify_bytes(mp4_bytes, MediaType.VIDEO_MP4,
                      limits=VideoLimits(), tools=None)
probe = run_video_probe(limits=VideoLimits())
```

`OfflineVideoValidator.validate(context)` reads at most the existing engine's
1 MiB `read_prefix`; a larger clip returns `source_truncated` rather than
accepting a partial object. Use `verify_source`/`verify_fd` with
`open_verification_source` for up to 500 MiB.

## Actual support boundary and remaining gates

- Supported and wired in 2.2: MP4/H.264/AAC up to 1080p30 SDR (<=500 MiB),
  structural checks, bounded full decode over the engine read-only FD off the
  event loop with default 1-video-verification concurrency, strict receiver
  capability opt-in, guest physical approval for video, target mTLS
  single-range content GET 200/206/416 without full buffering (seeking and
  moov-at-end), target-bound receipt and stop/disconnect/expiry/revoke cleanup.
- Not implemented here (fail closed): HEIC conversion/decoder validation,
  MOV/HEVC/HDR/4K playback or remux, image validation (existing image worker
  owns JPEG/PNG), TV receiver playback UI, production device QA09 and real
  network/device calibration.
- External references/DRM/playlists/unsafe formats are rejected rather than
  sanitized or remuxed; no automatic conversion or network fetch occurs.
- Bounded execution/time constraints: video sandbox CPU 30 s, wall 45 s,
  decode timeout 30 s, address space 1 GiB, 64 FDs, 16 MiB file-write ceiling,
  64 MiB tmpfs, <=1 KiB stdout, single-thread ffmpeg/ffprobe. Clips exceeding
  the budget fail closed (`worker_timeout`), not silently accepted. Measured
  local loopback reference for a synthetic 0.25 s 64x48 clip padded to
  1,350,000 bytes (`moov`-at-end): ~245 ms full sandbox verification, ~134
  MiB/s single-chunk loopback upload, ~108 MiB/s loopback full GET; these are
  synthetic local numbers, not real Wi-Fi/TV/phone throughput.

## Tests and proof

```sh
PYTHONDONTWRITEBYTECODE=1 nice -n 5 python3 -m unittest hub.tests.test_transfer_video hub.tests.test_transfer_video_api -v
```

Tests generate lightweight synthetic short clips locally with ffmpeg (no
network/downloads/JVM/devices/services/keys), cover valid H.264/AAC, 1080p30
portrait/landscape, `moov`-after-`mdat`, size/FD/media-type contracts,
unsupported codecs/dimensions/fps/HDR/extra streams, unsafe containers,
DRM/external references/playlists/corruption, strict protocol output, missing
tools fail-closed without spawn, actual Linux namespace/UID/limit/no-network
proof via `run_video_probe`, parent output/timeout bounds, engine
synchronous + direct-FD evidence flows, and real loopback HTTP/WSS transfer
flow including >1 MiB `moov`-at-end MP4, ranges 200/206/416, capability
opt-in, guest approval, cleanup and bounded concurrency.
