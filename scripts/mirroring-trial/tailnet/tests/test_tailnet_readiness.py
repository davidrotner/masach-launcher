"""Synthetic/offline tests for the read-only tailnet trial readiness wrapper.

No real Tailscale commands, private config reads, certificates, network,
devices, services, credentials, or JVM are used.  All fixtures are temporary
synthetic files; runtime roots are temporary directories under a synthetic
home directory.
"""
from __future__ import annotations

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

TOOL_DIR = Path(__file__).resolve().parents[1]
if str(TOOL_DIR) not in sys.path:
    sys.path.insert(0, str(TOOL_DIR))
REPO_ROOT = TOOL_DIR.parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

import tailnet_trial as tt  # noqa: E402
import tailnet_readiness as tr  # noqa: E402


def valid_config_dict(explicit_opt_in: bool = False):
    return {
        "schema": "masach-tailnet-trial/v1",
        "explicit_opt_in": explicit_opt_in,
        "nuc_host": "nuc-1.tail123.ts.net",
        "bind_port": 8454,
        "tailnet_ip": "100.100.1.2",
        "lan_ip": "192.168.1.20",
        "approved_peers": [
            {"label": "iphone", "address": "100.100.1.3", "network": "tailnet"},
            {"label": "tv", "address": "192.168.1.50", "network": "lan"},
        ],
        "lifetime_seconds": 900,
    }


def valid_status(trial: tt.TrialConfig):
    return {
        "BackendState": "Running",
        "Self": {
            "DNSName": trial.nuc_host + ".",
            "TailscaleIPs": [trial.tailnet_ip, "fd7a:115c:a1e0::1"],
            "Online": True,
        },
        "Peer": {
            "peer-1": {
                "TailscaleIPs": ["100.100.1.3"],
            }
        },
    }


def disjoint_funnel_status(trial: tt.TrialConfig):
    key = f"{trial.nuc_host}:8443"
    return {
        "AllowFunnel": {key: True},
        "TCP": {"8443": {"HTTPS": True}},
        "Web": {key: {"Handlers": {"/": {"Proxy": "http://127.0.0.1:8790"}}}},
    }


def write_json(path: Path, obj) -> Path:
    path.write_text(json.dumps(obj, ensure_ascii=False), encoding="utf-8")
    return path


def fake_statvfs(free_bytes: int = 8 * 1024 * 1024 * 1024):
    return lambda _path: SimpleNamespace(f_bavail=free_bytes // 4096, f_frsize=4096)


class ReadinessConfigTests(unittest.TestCase):
    def _environment(self, tmp: Path, *, explicit_opt_in: bool = False):
        home = tmp / "home"
        runtime_root = home / ".local/share/masach/tailnet-trial-runtime"
        runtime_root.mkdir(parents=True, mode=0o700)
        os.chmod(runtime_root, 0o700)
        cfg = write_json(tmp / "trial.json", valid_config_dict(explicit_opt_in))
        return home, runtime_root, cfg

    def test_false_opt_in_is_simulated_in_memory_without_touching_config(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp = Path(raw_tmp)
            home, runtime_root, cfg = self._environment(tmp, explicit_opt_in=False)
            # Put home under tmp for the synthetic test; runtime is explicitly
            # supplied below, so the production home-path rule is tested
            # separately with direct checks.
            before_bytes = cfg.read_bytes()
            before_stat = os.stat(cfg)
            before_entries = sorted(p.name for p in runtime_root.iterdir())
            result = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=valid_status(tt.validate_trial_config_dict(valid_config_dict(True))),
                serve_status={},
                tailscale_status_checked=True,
                serve_status_checked=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertTrue(result["ok"], result)
            self.assertTrue(result["read_only"])
            self.assertFalse(result["config"]["explicit_opt_in_on_disk"])
            self.assertTrue(result["config"]["explicit_opt_in_simulated_in_memory"])
            self.assertFalse(result["config"]["written"])
            self.assertIn(
                "explicit_opt_in_simulated_in_memory_for_readiness_only",
                result["warnings"],
            )
            self.assertEqual(cfg.read_bytes(), before_bytes)
            self.assertEqual(os.stat(cfg).st_mtime_ns, before_stat.st_mtime_ns)
            self.assertEqual(sorted(p.name for p in runtime_root.iterdir()), before_entries)
            self.assertFalse((runtime_root / "active-run.json").exists())

    def test_true_opt_in_is_validated_without_simulation(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp = Path(raw_tmp)
            home, runtime_root, cfg = self._environment(tmp, explicit_opt_in=True)
            trial = tt.validate_trial_config_dict(valid_config_dict(True))
            result = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=valid_status(trial),
                serve_status={},
                tailscale_status_checked=True,
                serve_status_checked=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertTrue(result["ok"], result)
            self.assertTrue(result["config"]["explicit_opt_in_on_disk"])
            self.assertFalse(result["config"]["explicit_opt_in_simulated_in_memory"])
            self.assertNotIn(
                "explicit_opt_in_simulated_in_memory_for_readiness_only",
                result["warnings"],
            )

    def test_non_bool_opt_in_rejected_and_start_still_requires_disk_opt_in(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp = Path(raw_tmp)
            bad = valid_config_dict(False)
            bad["explicit_opt_in"] = "false"
            bad_cfg = write_json(tmp / "bad.json", bad)
            with self.assertRaises(tt.TrialError) as ctx:
                tr.load_trial_config_for_readiness(bad_cfg)
            self.assertEqual(str(ctx.exception), "explicit_opt_in_true_required")

            # Start must still refuse explicit_opt_in=false on disk even with
            # --confirm-live-start, before any Tailscale command or write.
            false_cfg = write_json(tmp / "false.json", valid_config_dict(False))
            never_created = tmp / "never-created"
            env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
            result = subprocess.run(
                [
                    sys.executable,
                    str(TOOL_DIR / "tailnet_trial.py"),
                    "start",
                    "--config",
                    str(false_cfg),
                    "--confirm-live-start",
                    "--runtime-root",
                    str(never_created),
                ],
                capture_output=True,
                text=True,
                env=env,
                timeout=15,
            )
            self.assertEqual(result.returncode, 1, result.stderr + result.stdout)
            body = json.loads(result.stdout)
            self.assertFalse(body["started"])
            self.assertEqual(body["error"], "explicit_opt_in_true_required")
            self.assertFalse(body["live_side_effects_performed"])
            self.assertFalse(never_created.exists())


class ReadinessRuntimeRootTests(unittest.TestCase):
    def test_private_home_runtime_root_and_free_space_checks(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp = Path(raw_tmp)
            home = tmp / "home"
            home.mkdir()
            runtime_root = home / "runtime"
            runtime_root.mkdir(mode=0o700)
            info, blockers, warnings = tr.check_private_runtime_root(
                runtime_root,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertTrue(info["under_user_home"])
            self.assertTrue(info["private_0700"])
            self.assertTrue(info["sufficient_free_space"])
            self.assertEqual(blockers, [])
            self.assertEqual(warnings, [])

            info, blockers, _ = tr.check_private_runtime_root(
                runtime_root,
                home=home,
                statvfs_fn=fake_statvfs(free_bytes=1024),
            )
            self.assertFalse(info["sufficient_free_space"])
            self.assertIn("insufficient_free_space", blockers)

            os.chmod(runtime_root, 0o755)
            _, blockers, _ = tr.check_private_runtime_root(
                runtime_root,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertIn("runtime_root_permissions_not_0700", blockers)

            missing = home / "missing"
            _, blockers, _ = tr.check_private_runtime_root(
                missing,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertIn("runtime_root_missing", blockers)

            link = home / "link"
            link.symlink_to(runtime_root)
            _, blockers, _ = tr.check_private_runtime_root(
                link,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertIn("runtime_root_must_be_real_directory", blockers)

    def test_runtime_root_outside_home_or_in_tmp_is_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp = Path(raw_tmp)
            root = tmp / "rt"
            root.mkdir(mode=0o700)
            fake_home = tmp / "other-home"
            fake_home.mkdir(mode=0o700)
            _, blockers, _ = tr.check_private_runtime_root(
                root,
                home=fake_home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertIn("runtime_root_must_be_under_user_home", blockers)

            _, blockers, _ = tr.check_private_runtime_root(
                root,
                home=Path("/home/synthetic-example"),
                statvfs_fn=fake_statvfs(),
            )
            self.assertIn("runtime_root_under_tmp_forbidden", blockers)
            self.assertIn("runtime_root_must_be_under_user_home", blockers)

            _, blockers, _ = tr.check_private_runtime_root(
                "relative/runtime",
                home=Path("/home/synthetic-example"),
                statvfs_fn=fake_statvfs(),
            )
            self.assertIn("runtime_root_must_be_absolute", blockers)


class ReadinessApkAndPreflightTests(unittest.TestCase):
    def _setup(self, raw_tmp: str):
        tmp = Path(raw_tmp)
        home = tmp / "home"
        home.mkdir()
        runtime_root = home / "runtime"
        runtime_root.mkdir(mode=0o700)
        cfg = write_json(tmp / "trial.json", valid_config_dict(False))
        trial = tt.validate_trial_config_dict(valid_config_dict(True))
        return tmp, home, runtime_root, cfg, trial

    def test_optional_exact_apk_sha256_match_mismatch_and_validation(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp, home, runtime_root, cfg, trial = self._setup(raw_tmp)
            apk = tmp / "synthetic.apk"
            apk.write_bytes(b"synthetic-apk-content")
            expected = hashlib.sha256(apk.read_bytes()).hexdigest()

            result = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=valid_status(trial),
                serve_status={},
                tailscale_status_checked=True,
                serve_status_checked=True,
                apk_path=apk,
                expected_apk_sha256=expected.upper(),
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertTrue(result["ok"], result)
            self.assertTrue(result["apk"]["checked"])
            self.assertTrue(result["apk"]["exact_match"])
            self.assertEqual(result["apk"]["sha256"], expected)
            self.assertEqual(result["apk"]["expected_sha256"], expected)

            mismatch = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=valid_status(trial),
                serve_status={},
                tailscale_status_checked=True,
                serve_status_checked=True,
                apk_path=apk,
                expected_apk_sha256="0" * 64,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertFalse(mismatch["ok"])
            self.assertFalse(mismatch["apk"]["exact_match"])
            self.assertIn("apk_sha256_mismatch", mismatch["blockers"])

            without_apk = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=valid_status(trial),
                serve_status={},
                tailscale_status_checked=True,
                serve_status_checked=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertTrue(without_apk["ok"])
            self.assertFalse(without_apk["apk"]["checked"])
            self.assertIn("apk_sha256_check_not_requested", without_apk["warnings"])

            info, blockers, _ = tr.check_apk_sha256(apk, "abc")
            self.assertFalse(info["checked"])
            self.assertIn("apk_sha256_must_be_exact_64_hex", blockers)

            info, blockers, _ = tr.check_apk_sha256(None, expected)
            self.assertIn("apk_path_required_for_sha256_check", blockers)

            link = tmp / "link.apk"
            link.symlink_to(apk)
            _, blockers, _ = tr.check_apk_sha256(link, expected)
            self.assertIn("apk_not_regular_file", blockers)

    def test_scoped_disjoint_funnel_validation_is_explicit_and_unchanged(self) -> None:
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp, home, runtime_root, cfg, trial = self._setup(raw_tmp)
            status = valid_status(trial)
            serve = disjoint_funnel_status(trial)

            strict = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=status,
                serve_status=serve,
                tailscale_status_checked=True,
                serve_status_checked=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertFalse(strict["ok"])
            self.assertIn("funnel_forbidden", strict["blockers"])

            scoped = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=status,
                serve_status=serve,
                tailscale_status_checked=True,
                serve_status_checked=True,
                allow_disjoint_funnel=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertTrue(scoped["ok"], scoped)
            self.assertIn(
                "existing_disjoint_funnel_left_untouched",
                scoped["warnings"],
            )
            self.assertTrue(scoped["config"]["explicit_opt_in_simulated_in_memory"])

            bad = disjoint_funnel_status(trial)
            key = f"{trial.nuc_host}:8443"
            bad["Web"][key]["Handlers"]["/"]["Proxy"] = "http://127.0.0.1:8454"
            rejected = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=status,
                serve_status=bad,
                tailscale_status_checked=True,
                serve_status_checked=True,
                allow_disjoint_funnel=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertFalse(rejected["ok"])
            self.assertIn(
                "funnel_disjoint_scope_rejected:funnel_proxy_not_fixed_disjoint_loopback",
                rejected["blockers"],
            )

            foreground = {"Foreground": {"LocalPort": 8454}}
            conflict = tr.evaluate_readiness(
                cfg,
                runtime_root=runtime_root,
                tailscale_status=status,
                serve_status=foreground,
                tailscale_status_checked=True,
                serve_status_checked=True,
                allow_disjoint_funnel=True,
                home=home,
                statvfs_fn=fake_statvfs(),
            )
            self.assertFalse(conflict["ok"])
            self.assertIn("serve_port_8454_conflict", conflict["blockers"])


class ReadinessCliWrapperTests(unittest.TestCase):
    def test_shell_wrapper_cli_default_home_root_and_apk_mismatch(self) -> None:
        # Use a synthetic home on the home filesystem (not /tmp) so the real
        # default 1 GiB free-space check is exercised without a fixture hack.
        with tempfile.TemporaryDirectory(dir=str(Path.home())) as raw_tmp:
            tmp = Path(raw_tmp)
            home = tmp / "home"
            runtime_root = home / ".local/share/masach/tailnet-trial-runtime"
            runtime_root.mkdir(parents=True, mode=0o700)
            cfg = write_json(home / "trial.json", valid_config_dict(False))
            trial = tt.validate_trial_config_dict(valid_config_dict(True))
            status = write_json(home / "status.json", valid_status(trial))
            serve = write_json(home / "serve.json", {})
            apk = home / "synthetic.apk"
            apk.write_bytes(b"synthetic-apk-content")
            correct = hashlib.sha256(apk.read_bytes()).hexdigest()
            before_bytes = cfg.read_bytes()
            before_entries = sorted(p.name for p in runtime_root.iterdir())
            env = dict(os.environ, HOME=str(home), PYTHONDONTWRITEBYTECODE="1")

            ok = subprocess.run(
                [
                    "bash",
                    str(TOOL_DIR / "readiness.sh"),
                    "--config",
                    str(cfg),
                    "--tailscale-status-json",
                    str(status),
                    "--serve-status-json",
                    str(serve),
                    "--apk",
                    str(apk),
                    "--apk-sha256",
                    correct,
                ],
                capture_output=True,
                text=True,
                env=env,
                timeout=20,
            )
            self.assertEqual(ok.returncode, 0, ok.stderr + ok.stdout)
            body = json.loads(ok.stdout)
            self.assertEqual(body["schema"], tr.READINESS_SCHEMA)
            self.assertTrue(body["ok"])
            self.assertTrue(body["read_only"])
            self.assertEqual(
                body["runtime"]["runtime_root"],
                str(runtime_root),
            )
            self.assertTrue(body["runtime"]["under_user_home"])
            self.assertTrue(body["runtime"]["private_0700"])
            self.assertTrue(body["runtime"]["sufficient_free_space"])
            self.assertTrue(body["apk"]["exact_match"])
            self.assertFalse(body["config"]["written"])
            self.assertEqual(cfg.read_bytes(), before_bytes)
            self.assertEqual(sorted(p.name for p in runtime_root.iterdir()), before_entries)

            mismatch = subprocess.run(
                [
                    "bash",
                    str(TOOL_DIR / "readiness.sh"),
                    "--config",
                    str(cfg),
                    "--tailscale-status-json",
                    str(status),
                    "--serve-status-json",
                    str(serve),
                    "--apk",
                    str(apk),
                    "--apk-sha256",
                    "f" * 64,
                ],
                capture_output=True,
                text=True,
                env=env,
                timeout=20,
            )
            self.assertEqual(mismatch.returncode, 1)
            mismatch_body = json.loads(mismatch.stdout)
            self.assertFalse(mismatch_body["ok"])
            self.assertFalse(mismatch_body["apk"]["exact_match"])
            self.assertIn("apk_sha256_mismatch", mismatch_body["blockers"])
            self.assertEqual(cfg.read_bytes(), before_bytes)

            bad_hash = subprocess.run(
                [
                    "bash",
                    str(TOOL_DIR / "readiness.sh"),
                    "--config",
                    str(cfg),
                    "--apk",
                    str(apk),
                    "--apk-sha256",
                    "not-a-hash",
                ],
                capture_output=True,
                text=True,
                env=env,
                timeout=20,
            )
            self.assertEqual(bad_hash.returncode, 2)
            bad_body = json.loads(bad_hash.stdout)
            self.assertIn("apk_sha256_must_be_exact_64_hex", bad_body["blockers"])

    def test_readiness_shell_script_syntax_and_no_live_tailscale_import_path(self) -> None:
        result = subprocess.run(
            ["bash", "-n", str(TOOL_DIR / "readiness.sh")],
            capture_output=True,
            text=True,
            timeout=10,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        with tempfile.TemporaryDirectory() as raw_tmp:
            tmp = Path(raw_tmp)
            cfg = write_json(tmp / "trial.json", valid_config_dict(False))
            env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
            with mock.patch.object(tt, "inspect_tailscale_live", return_value=(None, None, [])) as live:
                import contextlib
                import io

                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    code = tr.main(
                        [
                            "--config",
                            str(cfg),
                            "--runtime-root",
                            str(tmp / "missing-root"),
                            "--live",
                        ]
                    )
                live.assert_called_once_with()
                self.assertEqual(code, 1)
                self.assertFalse(json.loads(out.getvalue())["ok"])


if __name__ == "__main__":
    unittest.main()
