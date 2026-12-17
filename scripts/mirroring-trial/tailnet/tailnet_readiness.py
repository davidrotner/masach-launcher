#!/usr/bin/env python3
"""Read-only morning readiness wrapper for the private tailnet 3.0 trial.

This helper is deliberately separate from ``tailnet_trial.py start``:

  * it never writes, chmods, creates or edits the trial config or runtime
    root, and never enables the trial on disk;
  * it can evaluate the existing private config while simulating
    ``explicit_opt_in: true`` in memory only, so readiness can be checked
    before the owner explicitly opts in;
  * it validates that the runtime root is an existing private 0700 directory
    strictly under the user's home directory (never the crowded /tmp), and
    that its filesystem has enough free space;
  * it optionally checks an APK's exact full SHA-256 when supplied as an
    argument;
  * it delegates live/fixture Tailscale, Serve/Funnel and scoped
    ``--allow-disjoint-existing-funnel`` validation to the existing helper.

It has no start command.  Live start still requires both
``explicit_opt_in: true`` in the config on disk and ``--confirm-live-start``
through the existing ``start.sh`` wrapper.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import sys
from pathlib import Path
from typing import Any, Callable

TOOL_DIR = Path(__file__).resolve().parent
if str(TOOL_DIR) not in sys.path:
    sys.path.insert(0, str(TOOL_DIR))

import tailnet_trial as tt  # noqa: E402

READINESS_SCHEMA = "masach-tailnet-trial-readiness/v1"
DEFAULT_RUNTIME_SUBDIR = Path(".local/share/masach/tailnet-trial-runtime")
MIN_FREE_BYTES = 1024 * 1024 * 1024
MAX_APK_BYTES = 512 * 1024 * 1024
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
TMP_FORBIDDEN_ROOTS = (Path("/tmp"), Path("/var/tmp"), Path("/dev/shm"))


def default_private_runtime_root(home: str | os.PathLike[str] | None = None) -> Path:
    base = Path.home() if home is None else Path(home)
    return base / DEFAULT_RUNTIME_SUBDIR


def _is_within(child: Path, parent: Path, *, allow_equal: bool = False) -> bool:
    try:
        child.relative_to(parent)
    except ValueError:
        return False
    return allow_equal or child != parent


def load_trial_config_for_readiness(
    path: str | os.PathLike[str],
) -> tuple[tt.TrialConfig, dict[str, Any]]:
    """Load the strict trial config; simulate opt-in in memory only if false."""
    raw = tt._load_strict_json(path, tt.MAX_TRIAL_CONFIG_BYTES)
    if not isinstance(raw, dict):
        raise tt.TrialError("config_must_be_object")
    on_disk = raw.get("explicit_opt_in")
    if on_disk is False:
        simulated = dict(raw)
        simulated["explicit_opt_in"] = True
        trial = tt.validate_trial_config_dict(simulated)
        info = {
            "explicit_opt_in_on_disk": False,
            "explicit_opt_in_simulated_in_memory": True,
            "written": False,
        }
        return trial, info
    trial = tt.validate_trial_config_dict(raw)
    info = {
        "explicit_opt_in_on_disk": on_disk is True,
        "explicit_opt_in_simulated_in_memory": False,
        "written": False,
    }
    return trial, info


def _existing_ancestor(path: Path) -> Path | None:
    current = path
    while True:
        try:
            os.lstat(current)
            return current
        except FileNotFoundError:
            parent = current.parent
            if parent == current:
                return None
            current = parent
        except OSError:
            return None


def check_private_runtime_root(
    path: str | os.PathLike[str],
    *,
    home: str | os.PathLike[str] | None = None,
    uid: int | None = None,
    min_free_bytes: int = MIN_FREE_BYTES,
    statvfs_fn: Callable[[Any], Any] | None = None,
) -> tuple[dict[str, Any], list[str], list[str]]:
    """Read-only validation of the private runtime root and free space."""
    blockers: list[str] = []
    warnings: list[str] = []
    if statvfs_fn is None:
        statvfs_fn = os.statvfs
    raw_root = Path(path)
    owner = os.getuid() if uid is None else uid
    home_path = Path.home() if home is None else Path(home)
    home_resolved = home_path.resolve(strict=False)
    root_lexical = Path(os.path.normpath(str(raw_root))) if raw_root.is_absolute() else raw_root
    root_resolved = raw_root.resolve(strict=False) if raw_root.is_absolute() else raw_root

    info: dict[str, Any] = {
        "runtime_root": str(raw_root),
        "under_user_home": False,
        "real_directory": False,
        "private_0700": False,
        "owned_by_user": False,
        "exists": False,
        "free_bytes": None,
        "min_free_bytes": min_free_bytes,
        "sufficient_free_space": False,
        "existing_ancestor": None,
    }

    if not raw_root.is_absolute():
        blockers.append("runtime_root_must_be_absolute")
        return info, blockers, warnings

    under_home = _is_within(root_resolved, home_resolved)
    info["under_user_home"] = under_home
    if not under_home:
        blockers.append("runtime_root_must_be_under_user_home")

    home_under_tmp = any(
        _is_within(home_resolved, tmp_root.resolve(strict=False), allow_equal=True)
        for tmp_root in TMP_FORBIDDEN_ROOTS
    )
    if not home_under_tmp:
        for forbidden in TMP_FORBIDDEN_ROOTS:
            forbidden_resolved = forbidden.resolve(strict=False)
            if _is_within(root_lexical, forbidden) or _is_within(root_resolved, forbidden_resolved):
                blockers.append("runtime_root_under_tmp_forbidden")
                break

    try:
        st = os.lstat(raw_root)
    except FileNotFoundError:
        blockers.append("runtime_root_missing")
        st = None
    except OSError:
        blockers.append("runtime_root_unreadable")
        st = None

    if st is not None:
        info["exists"] = True
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
            blockers.append("runtime_root_must_be_real_directory")
        else:
            info["real_directory"] = True
            if st.st_uid != owner:
                blockers.append("runtime_root_owner_mismatch")
            else:
                info["owned_by_user"] = True
            mode = stat.S_IMODE(st.st_mode)
            if mode == 0o700:
                info["private_0700"] = True
            else:
                blockers.append("runtime_root_permissions_not_0700")
            if not os.access(raw_root, os.W_OK | os.X_OK):
                blockers.append("runtime_root_not_writable")

    existing = _existing_ancestor(raw_root)
    if existing is not None:
        info["existing_ancestor"] = str(existing)
        try:
            stats = statvfs_fn(existing)
            free_bytes = int(stats.f_bavail) * int(stats.f_frsize)
        except OSError:
            blockers.append("runtime_root_free_space_unavailable")
        else:
            info["free_bytes"] = free_bytes
            if free_bytes >= min_free_bytes:
                info["sufficient_free_space"] = True
            else:
                blockers.append("insufficient_free_space")
    else:
        blockers.append("runtime_root_free_space_unavailable")

    blockers = list(dict.fromkeys(blockers))
    return info, blockers, warnings


def _sha256_file(path: Path) -> str:
    st = os.lstat(path)
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise tt.TrialError("apk_not_regular_file")
    if st.st_size <= 0:
        raise tt.TrialError("apk_empty")
    if st.st_size > MAX_APK_BYTES:
        raise tt.TrialError("apk_too_large")
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def check_apk_sha256(
    apk_path: str | os.PathLike[str] | None,
    expected_sha256: str | None,
) -> tuple[dict[str, Any], list[str], list[str]]:
    blockers: list[str] = []
    warnings: list[str] = []
    info: dict[str, Any] = {
        "checked": False,
        "sha256": None,
        "expected_sha256": expected_sha256,
        "exact_match": None,
    }
    expected_valid = True
    if expected_sha256 is not None:
        if not isinstance(expected_sha256, str) or not SHA256_RE.fullmatch(expected_sha256):
            expected_valid = False
            blockers.append("apk_sha256_must_be_exact_64_hex")
        if apk_path is None:
            blockers.append("apk_path_required_for_sha256_check")
    if apk_path is None:
        if expected_sha256 is None:
            warnings.append("apk_sha256_check_not_requested")
        return info, blockers, warnings
    if not expected_valid or (expected_sha256 is not None and apk_path is None):
        blockers = list(dict.fromkeys(blockers))
        return info, blockers, warnings
    if expected_sha256 is None:
        warnings.append("apk_sha256_not_provided")
    try:
        actual = _sha256_file(Path(apk_path))
    except FileNotFoundError:
        blockers.append("apk_unreadable")
        return info, blockers, warnings
    except tt.TrialError as exc:
        blockers.append(str(exc))
        return info, blockers, warnings
    except OSError:
        blockers.append("apk_unreadable")
        return info, blockers, warnings
    info["checked"] = True
    info["sha256"] = actual
    if expected_sha256 is not None:
        expected = expected_sha256.lower()
        info["expected_sha256"] = expected
        exact = actual == expected
        info["exact_match"] = exact
        if not exact:
            blockers.append("apk_sha256_mismatch")
    blockers = list(dict.fromkeys(blockers))
    return info, blockers, warnings


def evaluate_readiness(
    config_path: str | os.PathLike[str],
    *,
    runtime_root: str | os.PathLike[str] | None = None,
    tailscale_status: Any | None = None,
    serve_status: Any | None = None,
    tailscale_status_checked: bool = False,
    serve_status_checked: bool = False,
    allow_disjoint_funnel: bool = False,
    apk_path: str | os.PathLike[str] | None = None,
    expected_apk_sha256: str | None = None,
    min_free_bytes: int = MIN_FREE_BYTES,
    home: str | os.PathLike[str] | None = None,
    uid: int | None = None,
    statvfs_fn: Callable[[Any], Any] | None = None,
    repo_root: str | os.PathLike[str] = tt.REPO_ROOT,
) -> dict[str, Any]:
    trial, config_info = load_trial_config_for_readiness(config_path)
    root = Path(runtime_root) if runtime_root is not None else default_private_runtime_root(home)

    runtime_info, runtime_blockers, runtime_warnings = check_private_runtime_root(
        root,
        home=home,
        uid=uid,
        min_free_bytes=min_free_bytes,
        statvfs_fn=statvfs_fn,
    )
    apk_info, apk_blockers, apk_warnings = check_apk_sha256(apk_path, expected_apk_sha256)

    preflight = tt.evaluate_preflight(
        trial,
        tailscale_status=tailscale_status,
        serve_status=serve_status,
        tailscale_status_checked=tailscale_status_checked,
        serve_status_checked=serve_status_checked,
        allow_disjoint_funnel=allow_disjoint_funnel,
        runtime_root=root,
        repo_root=repo_root,
    )

    warnings: list[str] = []
    if config_info["explicit_opt_in_simulated_in_memory"]:
        warnings.append("explicit_opt_in_simulated_in_memory_for_readiness_only")
    warnings.extend(runtime_warnings)
    warnings.extend(apk_warnings)
    warnings.extend(preflight.get("warnings", []))

    blockers = list(
        dict.fromkeys(
            runtime_blockers
            + apk_blockers
            + list(preflight.get("blockers", []))
        )
    )
    warnings = list(dict.fromkeys(warnings))
    ok = not blockers and bool(preflight.get("ok")) and not any(
        b == "apk_sha256_must_be_exact_64_hex" or b == "apk_path_required_for_sha256_check"
        for b in blockers
    )
    return {
        "schema": READINESS_SCHEMA,
        "dry_run": True,
        "read_only": True,
        "ok": ok,
        "config": config_info,
        "runtime": runtime_info,
        "apk": apk_info,
        "start_consent": {
            "requires_explicit_opt_in_true_on_disk": True,
            "requires_confirm_live_start": True,
            "auto_enable_forbidden": True,
        },
        "preflight": preflight,
        "blockers": blockers,
        "warnings": warnings,
    }


def _print_json(obj: Any) -> None:
    print(json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True))


def _load_fixture(path: str, name: str) -> tuple[Any | None, list[str]]:
    try:
        return tt._load_strict_json(path, tt.MAX_STATUS_JSON_BYTES), []
    except tt.TrialError as exc:
        return None, [f"{name}_fixture_invalid:{exc}"]


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="tailnet_readiness.py",
        description="Read-only readiness wrapper for an existing private tailnet trial config",
    )
    parser.add_argument("--config", required=True)
    parser.add_argument("--runtime-root")
    parser.add_argument("--tailscale-status-json")
    parser.add_argument("--serve-status-json")
    parser.add_argument(
        "--live",
        action="store_true",
        help="run read-only tailscale status/serve commands",
    )
    parser.add_argument(
        "--allow-disjoint-existing-funnel",
        action="store_true",
        help="explicitly accept only the fixed unrelated existing Funnel mapping (strict default otherwise)",
    )
    parser.add_argument("--apk", help="optional APK path for exact SHA-256 verification")
    parser.add_argument(
        "--apk-sha256",
        help="optional expected exact full SHA-256 (64 hex characters) for --apk",
    )
    return parser


def _invalid_result(blockers: list[str]) -> dict[str, Any]:
    return {
        "schema": READINESS_SCHEMA,
        "dry_run": True,
        "read_only": True,
        "ok": False,
        "config": None,
        "runtime": None,
        "apk": None,
        "start_consent": {
            "requires_explicit_opt_in_true_on_disk": True,
            "requires_confirm_live_start": True,
            "auto_enable_forbidden": True,
        },
        "preflight": None,
        "blockers": blockers,
        "warnings": [],
    }


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    if args.live and (args.tailscale_status_json or args.serve_status_json):
        _print_json(_invalid_result(["live_flag_cannot_combine_with_fixture_paths"]))
        return 2

    extra_blockers: list[str] = []
    status_checked = False
    serve_checked = False
    tailscale_status: Any | None = None
    serve_status: Any | None = None
    if args.live:
        tailscale_status, serve_status, command_blockers = tt.inspect_tailscale_live()
        extra_blockers.extend(command_blockers)
        status_checked = tailscale_status is not None
        serve_checked = serve_status is not None
    else:
        if args.tailscale_status_json:
            tailscale_status, errs = _load_fixture(
                args.tailscale_status_json, "tailscale_status"
            )
            extra_blockers.extend(errs)
            status_checked = not errs
        if args.serve_status_json:
            serve_status, errs = _load_fixture(
                args.serve_status_json, "serve_status"
            )
            extra_blockers.extend(errs)
            serve_checked = not errs

    try:
        result = evaluate_readiness(
            args.config,
            runtime_root=args.runtime_root,
            tailscale_status=tailscale_status,
            serve_status=serve_status,
            tailscale_status_checked=status_checked,
            serve_status_checked=serve_checked,
            allow_disjoint_funnel=args.allow_disjoint_existing_funnel,
            apk_path=args.apk,
            expected_apk_sha256=args.apk_sha256,
        )
    except tt.TrialError as exc:
        _print_json(_invalid_result([f"invalid_config:{exc}"]))
        return 2

    if extra_blockers:
        result["blockers"] = list(dict.fromkeys(extra_blockers + result["blockers"]))
        result["ok"] = False
    if any(
        b in {"apk_sha256_must_be_exact_64_hex", "apk_path_required_for_sha256_check"}
        for b in result["blockers"]
    ):
        _print_json(result)
        return 2
    _print_json(result)
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
