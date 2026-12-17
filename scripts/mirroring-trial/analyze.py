#!/usr/bin/env python3
"""Offline, fail-closed analyzer for Masach mirroring trial records.

This tool evaluates a single JSON trial record against the numeric and
behavioral gates of SPEC S1, S2 and QA10.  It never captures, connects to a
device, decrypts media, or proves that a real trial happened.  Synthetic
records are always labelled as synthetic and are not device evidence.

Exit codes:
  0  PASS
  1  FAIL
  2  INSUFFICIENT (including malformed input)
  3  PARTIAL (540p fallback met all thresholds; does not satisfy full S2)
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path
from typing import Any

SCHEMA = "masach-mirroring-trial/v1"
MODELS = ("MIBOX4", "LEAP-S1")
PROFILES = {
    "720p30": {"width": 1280, "height": 720, "nominal_fps": 30, "partial": False},
    "540p30": {"width": 960, "height": 540, "nominal_fps": 30, "partial": True},
}

# SPEC S1/S2 gates.
S2_DURATION_MS = 20 * 60 * 1000
S2_MAX_FIRST_FRAME_MS = 5000.0
S2_MAX_LATENCY_P95_MS = 350.0
S2_MAX_AUDIO_OFFSET_MS = 120.0
S1_MAX_VALIDATION_GAP_MS = 1000.0
S1_MAX_CLEANUP_MS = 5000.0

# Local evidence guardrails (documented in MIRRORING-TRIAL.md and README).
MIN_SAMPLES = 60
MIN_MEASURED_FPS = 29.5

SYNTHETIC_NOTICE = (
    "SYNTHETIC TIMING DATA — not a real capture, not device evidence, "
    "not proof of receiver/iOS support."
)
REAL_NOTICE = (
    "Declared real-capture record; this offline tool does not authenticate "
    "the capture, devices, network path, or absence of external transfer."
)
EVIDENCE_SYNTHETIC = "SYNTHETIC — NOT DEVICE EVIDENCE"
EVIDENCE_REAL = "REAL-CAPTURE DECLARED — NOT AUTHENTICATED BY TOOL"

EXIT_CODES = {"PASS": 0, "FAIL": 1, "INSUFFICIENT": 2, "PARTIAL": 3}


class Checks:
    def __init__(self) -> None:
        self.items: list[dict[str, str]] = []

    def add(self, check_id: str, status: str, detail: str) -> None:
        self.items.append({"id": check_id, "status": status, "detail": detail})

    def result(self) -> list[dict[str, str]]:
        return self.items


def _is_number(value: Any) -> bool:
    return (
        isinstance(value, (int, float))
        and not isinstance(value, bool)
        and math.isfinite(float(value))
    )


def _section(record: dict[str, Any], name: str) -> dict[str, Any]:
    value = record.get(name)
    return value if isinstance(value, dict) else {}


def _get(mapping: dict[str, Any], *keys: str) -> Any:
    current: Any = mapping
    for key in keys:
        if not isinstance(current, dict) or key not in current:
            return None
        current = current[key]
    return current


def _require_bool(
    checks: Checks,
    mapping: dict[str, Any],
    key: str,
    check_id: str,
    expected: bool = True,
) -> None:
    value = mapping.get(key)
    if not isinstance(value, bool):
        checks.add(
            check_id,
            "missing",
            f"{key} must be an explicit boolean (got {type(value).__name__}: {value!r})",
        )
        return
    if value is expected:
        checks.add(check_id, "pass", f"{key}={str(value).lower()}")
    else:
        checks.add(
            check_id,
            "fail",
            f"{key}={str(value).lower()}, expected {str(expected).lower()}",
        )


def _require_string(
    checks: Checks,
    mapping: dict[str, Any],
    key: str,
    check_id: str,
    *,
    equals: str | None = None,
    prefix: str | None = None,
    allowed: tuple[str, ...] | None = None,
    nonempty: bool = True,
) -> None:
    value = mapping.get(key)
    if not isinstance(value, str) or (nonempty and not value.strip()):
        checks.add(check_id, "missing", f"{key} is missing or not a non-empty string")
        return
    if equals is not None and value != equals:
        checks.add(check_id, "fail", f"{key}={value!r}, expected {equals!r}")
    elif prefix is not None and not value.startswith(prefix):
        checks.add(check_id, "fail", f"{key}={value!r}, expected prefix {prefix!r}")
    elif allowed is not None and value not in allowed:
        checks.add(check_id, "fail", f"{key}={value!r}, expected one of {allowed}")
    else:
        checks.add(check_id, "pass", f"{key}={value!r}")


def _require_number(
    checks: Checks,
    mapping: dict[str, Any],
    key: str,
    check_id: str,
    *,
    minimum: float | None = None,
    maximum: float | None = None,
    nonnegative: bool = True,
) -> float | None:
    value = mapping.get(key)
    if not _is_number(value):
        checks.add(check_id, "missing", f"{key} is missing or not a finite number")
        return None
    number = float(value)
    if nonnegative and number < 0:
        checks.add(check_id, "fail", f"{key}={number} is negative")
        return None
    if minimum is not None and number < minimum:
        checks.add(check_id, "fail", f"{key}={number} < minimum {minimum}")
        return None
    if maximum is not None and number > maximum:
        checks.add(check_id, "fail", f"{key}={number} > maximum {maximum}")
        return None
    checks.add(check_id, "pass", f"{key}={number}")
    return number


def nearest_rank_p95(values: list[float]) -> float:
    ordered = sorted(values)
    index = math.ceil(0.95 * len(ordered)) - 1
    return ordered[max(0, index)]


def _require_samples(
    checks: Checks,
    values: Any,
    field: str,
    check_id: str,
) -> list[float] | None:
    if not isinstance(values, list):
        checks.add(check_id, "missing", f"{field} is missing or not a list")
        return None
    if len(values) < MIN_SAMPLES:
        checks.add(
            check_id,
            "missing",
            f"{field} has {len(values)} samples; at least {MIN_SAMPLES} required",
        )
        return None
    parsed: list[float] = []
    for index, value in enumerate(values):
        if not _is_number(value):
            checks.add(
                check_id,
                "fail",
                f"{field}[{index}] is not a finite number: {value!r}",
            )
            return None
        parsed.append(float(value))
    return parsed


def analyze_record(record: Any) -> dict[str, Any]:
    checks = Checks()
    if not isinstance(record, dict):
        record = {}

    # Label / identity.
    synthetic_value = record.get("synthetic")
    if not isinstance(synthetic_value, bool):
        synthetic = None
        checks.add(
            "LABEL.SYNTHETIC",
            "missing",
            "synthetic must be an explicit boolean; cannot tell synthetic from real",
        )
        evidence_kind = "UNKNOWN — LABEL MISSING"
    else:
        synthetic = synthetic_value
        checks.add(
            "LABEL.SYNTHETIC",
            "pass",
            f"synthetic={str(synthetic_value).lower()}",
        )
        evidence_kind = EVIDENCE_SYNTHETIC if synthetic else EVIDENCE_REAL

    schema = record.get("schema")
    if not isinstance(schema, str):
        checks.add("RECORD.SCHEMA", "missing", "schema is missing")
    elif schema != SCHEMA:
        checks.add("RECORD.SCHEMA", "fail", f"unsupported schema {schema!r}")
    else:
        checks.add("RECORD.SCHEMA", "pass", f"schema={schema}")

    model = record.get("model")
    if not isinstance(model, str) or not model.strip():
        checks.add("RECORD.MODEL", "missing", "model is missing")
    elif model not in MODELS:
        checks.add("RECORD.MODEL", "fail", f"model={model!r} not in {MODELS}")
    else:
        checks.add("RECORD.MODEL", "pass", f"model={model}")

    env = _section(record, "environment")
    if not isinstance(record.get("environment"), dict):
        checks.add("ENV.SECTION", "missing", "environment object is missing")
    _require_string(
        checks, env, "ios_version", "S1.IOS_VERSION", prefix="27."
    )
    _require_string(
        checks, env, "xcode_version", "S1.XCODE_VERSION", prefix="27."
    )
    _require_string(checks, env, "signing", "S1.SIGNING")
    _require_string(
        checks,
        env,
        "local_network_permission",
        "S1.LOCAL_NETWORK",
        equals="allowed",
    )
    _require_string(checks, env, "receiver_abi", "S1.RECEIVER_ABI")
    _require_bool(
        checks,
        env,
        "receiver_abi_supported",
        "S1.RECEIVER_ABI_SUPPORTED",
        expected=True,
    )
    _require_bool(
        checks,
        env,
        "server_coordination",
        "S1.SERVER_COORDINATION",
        expected=True,
    )
    _require_string(
        checks,
        env,
        "media_path",
        "S1.MEDIA_PATH",
        equals="direct_encrypted_home_lan",
    )
    _require_bool(
        checks,
        env,
        "external_content_transfer",
        "QA10.NO_EXTERNAL_TRANSFER",
        expected=False,
    )
    _require_bool(
        checks, env, "recording_enabled", "S1.NO_RECORDING_DEFAULT", expected=False
    )
    _require_bool(
        checks, env, "microphone_enabled", "S1.NO_MICROPHONE_DEFAULT", expected=False
    )
    _require_bool(
        checks, env, "camera_enabled", "S1.NO_CAMERA_DEFAULT", expected=False
    )

    # Profile / S2 stream quality.
    profile = _section(record, "profile")
    if not isinstance(record.get("profile"), dict):
        checks.add("PROFILE.SECTION", "missing", "profile object is missing")
    requested = profile.get("requested")
    profile_spec: dict[str, Any] | None = None
    if not isinstance(requested, str) or not requested.strip():
        checks.add("S2.PROFILE", "missing", "profile.requested is missing")
    elif requested not in PROFILES:
        checks.add(
            "S2.PROFILE",
            "fail",
            f"profile.requested={requested!r} not in {tuple(PROFILES)}",
        )
    else:
        profile_spec = PROFILES[requested]
        checks.add("S2.PROFILE", "pass", f"requested={requested}")

    for field in ("width", "height", "nominal_fps"):
        value = profile.get(field)
        if profile_spec is None:
            checks.add(
                f"S2.PROFILE_{field.upper()}",
                "missing",
                "cannot validate profile dimensions without requested profile",
            )
        elif not _is_number(value):
            checks.add(
                f"S2.PROFILE_{field.upper()}",
                "missing",
                f"profile.{field} is missing or not finite",
            )
        elif float(value) != float(profile_spec[field]):
            checks.add(
                f"S2.PROFILE_{field.upper()}",
                "fail",
                f"profile.{field}={value}, expected {profile_spec[field]} for {requested}",
            )
        else:
            checks.add(
                f"S2.PROFILE_{field.upper()}",
                "pass",
                f"profile.{field}={value}",
            )

    measured_fps = _require_number(
        checks,
        profile,
        "measured_fps",
        "S2.MEASURED_FPS",
        minimum=MIN_MEASURED_FPS,
    )

    session = _section(record, "session")
    if not isinstance(record.get("session"), dict):
        checks.add("SESSION.SECTION", "missing", "session object is missing")

    duration_ms = _require_number(
        checks,
        session,
        "duration_ms",
        "S2.DURATION",
        minimum=float(S2_DURATION_MS),
    )
    first_frame_ms = _require_number(
        checks,
        session,
        "approval_to_first_frame_ms",
        "S2.FIRST_FRAME",
        maximum=S2_MAX_FIRST_FRAME_MS,
    )

    latency_values = _require_samples(
        checks,
        session.get("latency_samples_ms"),
        "session.latency_samples_ms",
        "S2.LATENCY_SAMPLES",
    )
    latency_p95_ms: float | None = None
    if latency_values is not None:
        if any(value < 0 for value in latency_values):
            checks.add(
                "S2.LATENCY_SAMPLES",
                "fail",
                "session.latency_samples_ms contains a negative sample",
            )
        else:
            checks.add(
                "S2.LATENCY_SAMPLES",
                "pass",
                f"{len(latency_values)} finite non-negative samples",
            )
            latency_p95_ms = nearest_rank_p95(latency_values)
            if latency_p95_ms <= S2_MAX_LATENCY_P95_MS:
                checks.add(
                    "S2.LATENCY_P95",
                    "pass",
                    f"nearest-rank p95={latency_p95_ms}ms <= {S2_MAX_LATENCY_P95_MS}ms",
                )
            else:
                checks.add(
                    "S2.LATENCY_P95",
                    "fail",
                    f"nearest-rank p95={latency_p95_ms}ms > {S2_MAX_LATENCY_P95_MS}ms",
                )
    else:
        checks.add(
            "S2.LATENCY_P95",
            "missing",
            "cannot compute latency p95 without sufficient samples",
        )

    audio_values = _require_samples(
        checks,
        session.get("audio_offset_samples_ms"),
        "session.audio_offset_samples_ms",
        "S2.AUDIO_SAMPLES",
    )
    audio_max_abs_ms: float | None = None
    if audio_values is not None:
        if any(not math.isfinite(value) for value in audio_values):
            checks.add(
                "S2.AUDIO_SAMPLES",
                "fail",
                "session.audio_offset_samples_ms contains a non-finite sample",
            )
        else:
            checks.add(
                "S2.AUDIO_SAMPLES",
                "pass",
                f"{len(audio_values)} finite samples",
            )
            audio_max_abs_ms = max(abs(value) for value in audio_values)
            if audio_max_abs_ms <= S2_MAX_AUDIO_OFFSET_MS:
                checks.add(
                    "S2.AUDIO_OFFSET",
                    "pass",
                    f"max |offset|={audio_max_abs_ms}ms <= {S2_MAX_AUDIO_OFFSET_MS}ms",
                )
            else:
                checks.add(
                    "S2.AUDIO_OFFSET",
                    "fail",
                    f"max |offset|={audio_max_abs_ms}ms > {S2_MAX_AUDIO_OFFSET_MS}ms",
                )
    else:
        checks.add(
            "S2.AUDIO_OFFSET",
            "missing",
            "cannot evaluate audio offset without sufficient samples",
        )

    # S1 approval, stop, server validity and cleanup gates.
    s1 = _section(record, "s1")
    if not isinstance(record.get("s1"), dict):
        checks.add("S1.SECTION", "missing", "s1 object is missing")
    for key, check_id in (
        ("picker_approved", "S1.PICKER_APPROVED"),
        ("tv_approved", "S1.TV_APPROVED"),
        ("indicator_on_ios", "S1.INDICATOR_IOS"),
        ("indicator_on_tv", "S1.INDICATOR_TV"),
        ("stop_from_ios", "S1.STOP_FROM_IOS"),
        ("stop_from_tv", "S1.STOP_FROM_TV"),
    ):
        _require_bool(checks, s1, key, check_id, expected=True)
    _require_bool(
        checks, s1, "auto_renew_enabled", "S1.NO_AUTO_RENEW", expected=False
    )
    _require_number(
        checks,
        s1,
        "server_validation_max_gap_ms",
        "S1.SERVER_VALIDATION_GAP",
        maximum=S1_MAX_VALIDATION_GAP_MS,
    )
    cleanup_values: list[float] = []
    for key, check_id in (
        ("server_loss_cleanup_ms", "S1.SERVER_LOSS_CLEANUP"),
        ("media_loss_cleanup_ms", "S1.MEDIA_LOSS_CLEANUP"),
        ("lock_cleanup_ms", "S1.LOCK_CLEANUP"),
        ("permission_revoke_cleanup_ms", "S1.PERMISSION_REVOKE_CLEANUP"),
    ):
        value = _require_number(
            checks,
            s1,
            key,
            check_id,
            maximum=S1_MAX_CLEANUP_MS,
        )
        if value is not None:
            cleanup_values.append(value)
    cleanup_max_ms = max(cleanup_values) if len(cleanup_values) == 4 else None

    # S2 scenario gates and observations.
    s2 = _section(record, "s2")
    if not isinstance(record.get("s2"), dict):
        checks.add("S2.SECTION", "missing", "s2 object is missing")
    for key, check_id in (
        ("synthetic_video_on_tv", "S2.SYNTHETIC_VIDEO"),
        ("app_switch", "S2.APP_SWITCH"),
        ("rotation_landscape", "S2.ROTATION_LANDSCAPE"),
        ("rotation_portrait", "S2.ROTATION_PORTRAIT"),
        ("app_audio", "S2.APP_AUDIO"),
    ):
        _require_bool(checks, s2, key, check_id, expected=True)

    protected_observation = s2.get("protected_content_observation")
    if not isinstance(protected_observation, str) or not protected_observation.strip():
        protected_observation = "not_recorded"

    # QA10 gates.
    qa10 = _section(record, "qa10")
    if not isinstance(record.get("qa10"), dict):
        checks.add("QA10.SECTION", "missing", "qa10 object is missing")
    for key, check_id in (
        ("server_only_disconnect", "QA10.SERVER_ONLY_DISCONNECT"),
        ("media_disconnect", "QA10.MEDIA_DISCONNECT"),
        ("exit_from_ios", "QA10.EXIT_FROM_IOS"),
        ("exit_from_tv", "QA10.EXIT_FROM_TV"),
    ):
        _require_bool(checks, qa10, key, check_id, expected=True)

    items = checks.result()
    failures = [
        f"{item['id']}: {item['detail']}" for item in items if item["status"] == "fail"
    ]
    insufficient = [
        f"{item['id']}: {item['detail']}"
        for item in items
        if item["status"] == "missing"
    ]
    if failures:
        verdict = "FAIL"
    elif insufficient:
        verdict = "INSUFFICIENT"
    elif profile_spec is not None and profile_spec["partial"]:
        verdict = "PARTIAL"
    else:
        verdict = "PASS"

    return {
        "schema": SCHEMA,
        "synthetic": synthetic,
        "evidence_kind": evidence_kind,
        "notice": SYNTHETIC_NOTICE if synthetic else REAL_NOTICE,
        "model": model if isinstance(model, str) else None,
        "profile": requested if isinstance(requested, str) else None,
        "verdict": verdict,
        "metrics": {
            "duration_ms": duration_ms,
            "approval_to_first_frame_ms": first_frame_ms,
            "latency_p95_ms": latency_p95_ms,
            "latency_samples": len(latency_values) if latency_values is not None else 0,
            "audio_offset_max_abs_ms": audio_max_abs_ms,
            "audio_offset_samples": len(audio_values) if audio_values is not None else 0,
            "measured_fps": measured_fps,
            "server_validation_max_gap_ms": (
                float(s1["server_validation_max_gap_ms"])
                if _is_number(s1.get("server_validation_max_gap_ms"))
                else None
            ),
            "cleanup_max_ms": cleanup_max_ms,
            "protected_content_observation": protected_observation,
        },
        "checks": items,
        "failures": failures,
        "insufficient": insufficient,
    }


def analyze_file(path: Path) -> dict[str, Any]:
    try:
        with path.open("r", encoding="utf-8") as handle:
            data = json.load(handle)
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        return analyze_record(
            {
                "schema": None,
                "synthetic": None,
                "model": None,
                "_load_error": str(exc),
            }
        ) | {
            "failures": [],
            "insufficient": [f"INPUT: cannot read JSON record {path}: {exc}"],
            "verdict": "INSUFFICIENT",
        }
    return analyze_record(data)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Offline fail-closed analyzer for SPEC S1/S2/QA10 mirroring trial "
            "records. Synthetic records are labelled and are not device evidence."
        )
    )
    parser.add_argument("record", type=Path, help="trial JSON record to analyze")
    parser.add_argument(
        "--output",
        type=Path,
        help="optional path for the JSON report (default: stdout)",
    )
    args = parser.parse_args(argv)

    report = analyze_file(args.record)
    text = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.write_text(text, encoding="utf-8")
    else:
        sys.stdout.write(text)
    return EXIT_CODES[report["verdict"]]


if __name__ == "__main__":
    raise SystemExit(main())
