"""Tests for the synthetic-only mirroring trial analyzer (stdlib unittest)."""
from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL_DIR = Path(__file__).resolve().parents[1]
if str(TOOL_DIR) not in sys.path:
    sys.path.insert(0, str(TOOL_DIR))

import analyze  # noqa: E402
import generate_synthetic  # noqa: E402


def synthetic_pass(model: str = "MIBOX4", profile: str = "720p30") -> dict:
    return generate_synthetic.build_synthetic_record(
        model=model, profile=profile, seed=11, scenario="pass"
    )


class AnalyzerMetricTests(unittest.TestCase):
    def test_synthetic_pass_both_models_is_labelled_synthetic(self) -> None:
        for model in ("MIBOX4", "LEAP-S1"):
            with self.subTest(model=model):
                record = synthetic_pass(model)
                self.assertTrue(record["synthetic"])
                report = analyze.analyze_record(record)
                self.assertEqual(report["verdict"], "PASS")
                self.assertTrue(report["synthetic"])
                self.assertEqual(report["evidence_kind"], analyze.EVIDENCE_SYNTHETIC)
                self.assertIn("SYNTHETIC", report["notice"])
                self.assertEqual(report["model"], model)
                self.assertEqual(report["failures"], [])
                self.assertEqual(report["insufficient"], [])

    def test_540p_meeting_all_other_gates_is_only_partial(self) -> None:
        report = analyze.analyze_record(synthetic_pass("LEAP-S1", "540p30"))
        self.assertEqual(report["verdict"], "PARTIAL")
        self.assertEqual(report["checks"][0]["id"], "LABEL.SYNTHETIC")
        self.assertEqual(report["checks"][0]["status"], "pass")

    def test_720p_with_540_dimensions_fails(self) -> None:
        record = synthetic_pass()
        record["profile"]["requested"] = "720p30"
        record["profile"]["width"] = 960
        record["profile"]["height"] = 540
        report = analyze.analyze_record(record)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("PROFILE_WIDTH" in item for item in report["failures"]))

    def test_first_frame_threshold_boundary_and_failure(self) -> None:
        boundary = synthetic_pass()
        boundary["session"]["approval_to_first_frame_ms"] = 5000
        self.assertEqual(analyze.analyze_record(boundary)["verdict"], "PASS")

        failed = synthetic_pass()
        failed["session"]["approval_to_first_frame_ms"] = 5001
        report = analyze.analyze_record(failed)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("S2.FIRST_FRAME" in item for item in report["failures"]))

    def test_latency_p95_uses_nearest_rank_and_threshold(self) -> None:
        self.assertEqual(analyze.nearest_rank_p95(list(range(1, 101))), 95)
        self.assertEqual(analyze.nearest_rank_p95([100.0] * 60), 100.0)

        boundary = synthetic_pass()
        # 60 samples: nearest-rank p95 is the 57th value (index 56).
        boundary["session"]["latency_samples_ms"] = [100.0] * 56 + [350.0] * 4
        self.assertEqual(analyze.analyze_record(boundary)["verdict"], "PASS")

        failed = synthetic_pass()
        failed["session"]["latency_samples_ms"] = [100.0] * 56 + [350.1] * 4
        report = analyze.analyze_record(failed)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("S2.LATENCY_P95" in item for item in report["failures"]))

    def test_audio_offset_max_abs_threshold(self) -> None:
        boundary = synthetic_pass()
        boundary["session"]["audio_offset_samples_ms"] = [-120.0, 120.0] + [0.0] * 58
        self.assertEqual(analyze.analyze_record(boundary)["verdict"], "PASS")

        failed = synthetic_pass()
        failed["session"]["audio_offset_samples_ms"] = [-120.1] + [0.0] * 59
        report = analyze.analyze_record(failed)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("S2.AUDIO_OFFSET" in item for item in report["failures"]))

    def test_duration_threshold(self) -> None:
        boundary = synthetic_pass()
        boundary["session"]["duration_ms"] = 1_200_000
        self.assertEqual(analyze.analyze_record(boundary)["verdict"], "PASS")

        failed = synthetic_pass()
        failed["session"]["duration_ms"] = 1_199_999
        report = analyze.analyze_record(failed)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("S2.DURATION" in item for item in report["failures"]))

    def test_measured_fps_floor(self) -> None:
        boundary = synthetic_pass()
        boundary["profile"]["measured_fps"] = 29.5
        self.assertEqual(analyze.analyze_record(boundary)["verdict"], "PASS")

        failed = synthetic_pass()
        failed["profile"]["measured_fps"] = 29.49
        report = analyze.analyze_record(failed)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("S2.MEASURED_FPS" in item for item in report["failures"]))

    def test_s1_validation_cleanup_and_no_auto_renew(self) -> None:
        gap = synthetic_pass()
        gap["s1"]["server_validation_max_gap_ms"] = 1001
        self.assertEqual(analyze.analyze_record(gap)["verdict"], "FAIL")

        cleanup = synthetic_pass()
        cleanup["s1"]["lock_cleanup_ms"] = 5001
        self.assertEqual(analyze.analyze_record(cleanup)["verdict"], "FAIL")

        renew = synthetic_pass()
        renew["s1"]["auto_renew_enabled"] = True
        report = analyze.analyze_record(renew)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(any("S1.NO_AUTO_RENEW" in item for item in report["failures"]))

    def test_s1_approval_indicators_and_stops_required_true(self) -> None:
        for key in (
            "picker_approved",
            "tv_approved",
            "indicator_on_ios",
            "indicator_on_tv",
            "stop_from_ios",
            "stop_from_tv",
        ):
            with self.subTest(key=key):
                record = synthetic_pass()
                record["s1"][key] = False
                self.assertEqual(analyze.analyze_record(record)["verdict"], "FAIL")

    def test_s2_and_qa10_scenarios_required_true(self) -> None:
        for section, key in (
            ("s2", "app_switch"),
            ("s2", "rotation_landscape"),
            ("s2", "rotation_portrait"),
            ("s2", "app_audio"),
            ("qa10", "server_only_disconnect"),
            ("qa10", "media_disconnect"),
            ("qa10", "exit_from_ios"),
            ("qa10", "exit_from_tv"),
        ):
            with self.subTest(section=section, key=key):
                record = synthetic_pass()
                record[section][key] = False
                self.assertEqual(analyze.analyze_record(record)["verdict"], "FAIL")

    def test_default_privacy_and_media_path_gates(self) -> None:
        for key, value in (
            ("recording_enabled", True),
            ("microphone_enabled", True),
            ("camera_enabled", True),
            ("external_content_transfer", True),
        ):
            with self.subTest(key=key):
                record = synthetic_pass()
                record["environment"][key] = value
                self.assertEqual(analyze.analyze_record(record)["verdict"], "FAIL")

        wrong_path = synthetic_pass()
        wrong_path["environment"]["media_path"] = "relay"
        self.assertEqual(analyze.analyze_record(wrong_path)["verdict"], "FAIL")

    def test_environment_versions_local_network_and_abi(self) -> None:
        bad_ios = synthetic_pass()
        bad_ios["environment"]["ios_version"] = "26.5"
        self.assertEqual(analyze.analyze_record(bad_ios)["verdict"], "FAIL")

        bad_xcode = synthetic_pass()
        bad_xcode["environment"]["xcode_version"] = "26.6"
        self.assertEqual(analyze.analyze_record(bad_xcode)["verdict"], "FAIL")

        denied = synthetic_pass()
        denied["environment"]["local_network_permission"] = "denied"
        self.assertEqual(analyze.analyze_record(denied)["verdict"], "FAIL")

        no_abi = synthetic_pass()
        no_abi["environment"]["receiver_abi_supported"] = False
        self.assertEqual(analyze.analyze_record(no_abi)["verdict"], "FAIL")


class FailClosedTests(unittest.TestCase):
    def test_missing_label_is_insufficient_even_if_metrics_pass(self) -> None:
        record = synthetic_pass()
        del record["synthetic"]
        report = analyze.analyze_record(record)
        self.assertEqual(report["verdict"], "INSUFFICIENT")
        self.assertIsNone(report["synthetic"])
        self.assertIn("UNKNOWN", report["evidence_kind"])

    def test_declared_real_record_is_not_mislabelled_synthetic(self) -> None:
        record = synthetic_pass()
        record["synthetic"] = False
        report = analyze.analyze_record(record)
        self.assertEqual(report["verdict"], "PASS")
        self.assertFalse(report["synthetic"])
        self.assertEqual(report["evidence_kind"], analyze.EVIDENCE_REAL)

    def test_too_few_or_missing_samples_are_insufficient(self) -> None:
        too_few = synthetic_pass()
        too_few["session"]["latency_samples_ms"] = [100.0] * 59
        report = analyze.analyze_record(too_few)
        self.assertEqual(report["verdict"], "INSUFFICIENT")
        self.assertTrue(any("S2.LATENCY_SAMPLES" in item for item in report["insufficient"]))

        missing_audio = synthetic_pass()
        del missing_audio["session"]["audio_offset_samples_ms"]
        self.assertEqual(analyze.analyze_record(missing_audio)["verdict"], "INSUFFICIENT")

    def test_missing_sections_and_fields_are_insufficient(self) -> None:
        for section in ("environment", "profile", "session", "s1", "s2", "qa10"):
            with self.subTest(section=section):
                record = synthetic_pass()
                del record[section]
                self.assertEqual(
                    analyze.analyze_record(record)["verdict"], "INSUFFICIENT"
                )

        missing_cleanup = synthetic_pass()
        del missing_cleanup["s1"]["server_loss_cleanup_ms"]
        self.assertEqual(
            analyze.analyze_record(missing_cleanup)["verdict"], "INSUFFICIENT"
        )

        missing_bool = synthetic_pass()
        del missing_bool["qa10"]["exit_from_ios"]
        self.assertEqual(
            analyze.analyze_record(missing_bool)["verdict"], "INSUFFICIENT"
        )

    def test_wrong_types_and_nonfinite_numbers_fail_closed(self) -> None:
        wrong_type = synthetic_pass()
        wrong_type["schema"] = 1
        self.assertEqual(analyze.analyze_record(wrong_type)["verdict"], "INSUFFICIENT")

        bad_model = synthetic_pass()
        bad_model["model"] = "OTHER"
        self.assertEqual(analyze.analyze_record(bad_model)["verdict"], "FAIL")

        bad_number = synthetic_pass()
        bad_number["session"]["duration_ms"] = "1200000"
        self.assertEqual(analyze.analyze_record(bad_number)["verdict"], "INSUFFICIENT")

        negative = synthetic_pass()
        negative["session"]["approval_to_first_frame_ms"] = -1
        self.assertEqual(analyze.analyze_record(negative)["verdict"], "FAIL")

        bad_sample = synthetic_pass()
        bad_sample["session"]["latency_samples_ms"][0] = "x"
        self.assertEqual(analyze.analyze_record(bad_sample)["verdict"], "FAIL")

    def test_fail_precedes_insufficient(self) -> None:
        record = synthetic_pass()
        record["session"]["approval_to_first_frame_ms"] = 6000
        record["session"]["latency_samples_ms"] = []
        report = analyze.analyze_record(record)
        self.assertEqual(report["verdict"], "FAIL")
        self.assertTrue(report["insufficient"])

    def test_scenarios_generate_expected_verdicts(self) -> None:
        for scenario, expected in (
            ("pass", "PASS"),
            ("fail-latency", "FAIL"),
            ("fail-audio", "FAIL"),
            ("fail-first-frame", "FAIL"),
            ("fail-cleanup", "FAIL"),
            ("fail-duration", "FAIL"),
            ("insufficient-samples", "INSUFFICIENT"),
        ):
            with self.subTest(scenario=scenario):
                record = generate_synthetic.build_synthetic_record(
                    "MIBOX4", "720p30", 3, scenario
                )
                self.assertEqual(analyze.analyze_record(record)["verdict"], expected)

    def test_generator_is_deterministic_and_never_real(self) -> None:
        first = generate_synthetic.build_synthetic_record("LEAP-S1", "720p30", 9)
        second = generate_synthetic.build_synthetic_record("LEAP-S1", "720p30", 9)
        self.assertEqual(first, second)
        self.assertTrue(first["synthetic"])
        self.assertIn("SYNTHETIC", first["notice"])
        self.assertEqual(first["environment"]["receiver_abi"], "armeabi-v7a")
        other_model = generate_synthetic.build_synthetic_record("MIBOX4", "720p30", 9)
        self.assertEqual(
            other_model["environment"]["receiver_abi"], "synthetic-abi-unrecorded"
        )


class CliTests(unittest.TestCase):
    def test_cli_exit_codes_and_synthetic_label(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmpdir = Path(tmp)
            cases = (
                ("MIBOX4", "720p30", "pass", 0, "PASS"),
                ("LEAP-S1", "540p30", "pass", 3, "PARTIAL"),
                ("LEAP-S1", "720p30", "fail-latency", 1, "FAIL"),
                ("MIBOX4", "720p30", "insufficient-samples", 2, "INSUFFICIENT"),
            )
            for index, (model, profile, scenario, code, verdict) in enumerate(cases):
                with self.subTest(scenario=scenario, profile=profile):
                    record_path = tmpdir / f"record-{index}.json"
                    generated = subprocess.run(
                        [
                            sys.executable,
                            str(TOOL_DIR / "generate_synthetic.py"),
                            "--model",
                            model,
                            "--profile",
                            profile,
                            "--scenario",
                            scenario,
                            "--seed",
                            str(index + 1),
                            "--out",
                            str(record_path),
                        ],
                        check=False,
                        capture_output=True,
                        text=True,
                    )
                    self.assertEqual(generated.returncode, 0, generated.stderr)
                    analyzed = subprocess.run(
                        [
                            sys.executable,
                            str(TOOL_DIR / "analyze.py"),
                            str(record_path),
                        ],
                        check=False,
                        capture_output=True,
                        text=True,
                    )
                    self.assertEqual(analyzed.returncode, code, analyzed.stderr)
                    report = json.loads(analyzed.stdout)
                    self.assertEqual(report["verdict"], verdict)
                    self.assertTrue(report["synthetic"])
                    self.assertEqual(report["evidence_kind"], analyze.EVIDENCE_SYNTHETIC)

    def test_cli_malformed_json_is_insufficient(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "bad.json"
            bad.write_text("{not json", encoding="utf-8")
            result = subprocess.run(
                [sys.executable, str(TOOL_DIR / "analyze.py"), str(bad)],
                check=False,
                capture_output=True,
                text=True,
            )
            self.assertEqual(result.returncode, 2)
            report = json.loads(result.stdout)
            self.assertEqual(report["verdict"], "INSUFFICIENT")


if __name__ == "__main__":
    unittest.main()
