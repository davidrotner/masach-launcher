# Mirroring trial tooling — synthetic only

This directory contains offline tooling for the SPEC S1/S2/QA10 mirroring
trial. It performs **no capture**, touches **no device/ADB/service**, and makes
**no capability claim**. The runbook is
[`docs/spec/MIRRORING-TRIAL.md`](../../docs/spec/MIRRORING-TRIAL.md).

## Files

- `generate_synthetic.py` — deterministic **synthetic timing source**. Emits a
  JSON trial record with synthetic samples/scenario flags, clearly labelled
  `"synthetic": true`. It does not generate video/audio media or simulate a
  device; it only provides known input for the analyzer.
- `analyze.py` — offline fail-closed analyzer for one trial record per model.
  Computes S1/S2/QA10 metrics and never treats missing/malformed fields as pass.
- `tests/test_trial.py` — unit/CLI tests using synthetic records only.

## Run from the repository root

```sh
python3 scripts/mirroring-trial/generate_synthetic.py \
  --model MIBOX4 --profile 720p30 --seed 1 \
  --out /tmp/opencode/synthetic-mibox4.json

python3 scripts/mirroring-trial/analyze.py /tmp/opencode/synthetic-mibox4.json

python3 -m unittest discover -s scripts/mirroring-trial/tests -v
```

Synthetic PASS/PARTIAL output only verifies analyzer behavior. It is **not**
QA10 evidence and must never be cited as proof of iOS, receiver ABI, network,
or Android TV support.

## Record format (`masach-mirroring-trial/v1`)

One record represents one model run. Required top-level keys:

| Key | Required content |
|---|---|
| `schema` | `masach-mirroring-trial/v1` |
| `synthetic` | explicit boolean (`true` for generated records; tool labels both kinds) |
| `model` | `MIBOX4` or `LEAP-S1` |
| `environment` | `ios_version` (`27.x`), `xcode_version` (`27.x`), `signing`, `local_network_permission: "allowed"`, `receiver_abi`, `receiver_abi_supported: true`, `server_coordination: true`, `media_path: "direct_encrypted_home_lan"`, `external_content_transfer: false`, `recording_enabled: false`, `microphone_enabled: false`, `camera_enabled: false` |
| `profile` | `requested` (`720p30`/`540p30`), matching `width`/`height`/`nominal_fps`, `measured_fps` |
| `session` | `duration_ms`, `approval_to_first_frame_ms`, `latency_samples_ms`, `audio_offset_samples_ms` |
| `s1` | approval/indicator/stop booleans true, `auto_renew_enabled: false`, `server_validation_max_gap_ms`, `server_loss_cleanup_ms`, `media_loss_cleanup_ms`, `lock_cleanup_ms`, `permission_revoke_cleanup_ms` |
| `s2` | `synthetic_video_on_tv`, `app_switch`, `rotation_landscape`, `rotation_portrait`, `app_audio` true; optional `protected_content_observation` string |
| `qa10` | `server_only_disconnect`, `media_disconnect`, `exit_from_ios`, `exit_from_tv` true |

No secrets, device identifiers, team IDs, network addresses, or personal
content belong in a record.

## Gates and fail-closed behavior

SPEC thresholds: 20-minute duration (1,200,000 ms); first frame ≤5000 ms;
glass-to-glass latency p95 ≤350 ms (nearest-rank); audio A/V offset max |x|
≤120 ms; validation gap ≤1000 ms; cleanup after server/media/lock/permission
loss ≤5000 ms. 720p30 requires 1280×720 at 30 fps; 540p30 is 960×540 and can
only produce `PARTIAL` if every other gate passes.

Local guardrails: at least 60 latency samples and 60 audio-offset samples;
`measured_fps` ≥29.5. Missing/short samples or fields are `INSUFFICIENT`, not
pass. Any explicit false/failed measurement is `FAIL`. Verdict precedence:
`FAIL` > `INSUFFICIENT` > `PARTIAL` > `PASS`. Exit codes: 0 PASS, 1 FAIL,
2 INSUFFICIENT/malformed, 3 PARTIAL. Only PASS is success.
