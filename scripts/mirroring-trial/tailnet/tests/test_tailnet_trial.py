"""Synthetic, offline tests for the mirroring-3.0 tailnet trial helper.

No real Tailscale commands, real certificates, network changes, non-loopback
listeners, devices, or secrets are used here.  The only socket test binds
127.0.0.1 on an ephemeral loopback port with freshly generated test PKI.
"""
from __future__ import annotations

import asyncio
import json
import os
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

TOOL_DIR = Path(__file__).resolve().parents[1]
if str(TOOL_DIR) not in sys.path:
    sys.path.insert(0, str(TOOL_DIR))
REPO_ROOT = TOOL_DIR.parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

import tailnet_trial as tt  # noqa: E402


def valid_config_dict(**overrides):
    raw = {
        "schema": "masach-tailnet-trial/v1",
        "explicit_opt_in": True,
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
    raw.update(overrides)
    return raw


def write_json(path: Path, obj) -> Path:
    path.write_text(json.dumps(obj, ensure_ascii=False), encoding="utf-8")
    return path


def valid_status(trial: tt.TrialConfig):
    return {
        "BackendState": "Running",
        "Self": {
            "DNSName": trial.nuc_host + ".",
            "TailscaleIPs": [trial.tailnet_ip, "fd7a:115c:a1e0::1"],
            "Online": True,
            "PublicKey": "sensitive-fixture-key-do-not-echo",
        },
        "Peer": {
            "nodekey:fixture-sensitive-peer-key": {
                "DNSName": "iphone.tail123.ts.net.",
                "TailscaleIPs": ["100.100.1.3"],
                "PublicKey": "sensitive-peer-key",
            }
        },
    }


def free_port() -> int:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def issue_client_cert(ca_cert_path: Path, ca_key_path: Path, cert_path: Path, key_path: Path, cn: str = "tv-test"):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

    ca_cert = x509.load_pem_x509_certificate(ca_cert_path.read_bytes())
    ca_key = serialization.load_pem_private_key(ca_key_path.read_bytes(), password=None)
    key = ec.generate_private_key(ec.SECP256R1())
    now = datetime.now(timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)]))
        .issuer_name(ca_cert.subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=1))
        .not_valid_after(now + timedelta(hours=1))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.CLIENT_AUTH]), critical=False)
        .sign(ca_key, hashes.SHA256())
    )
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    key_path.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    os.chmod(key_path, 0o600)


class ConfigAndPlanTests(unittest.TestCase):
    def test_valid_config_builds_exact_plan_and_hub_config(self) -> None:
        trial = tt.validate_trial_config_dict(valid_config_dict())
        with tempfile.TemporaryDirectory() as tmp:
            runtime_dir = Path(tmp) / "run-test"
            hub_config = tt.build_hub_config_dict(trial, runtime_dir)
            tt.validate_generated_hub_config(hub_config, trial, runtime_dir)
            self.assertEqual(hub_config["public_origin"], "https://nuc-1.tail123.ts.net:8454")
            self.assertEqual(hub_config["bind_hosts"], ["100.100.1.2", "192.168.1.20"])
            self.assertEqual(hub_config["bind_port"], 8454)
            self.assertTrue(hub_config["mirroring_trial_enabled"])
            self.assertNotEqual(hub_config["client_ca_cert"], hub_config["tls_cert"])
            self.assertNotEqual(hub_config["client_ca_key"], hub_config["tls_key"])
            self.assertTrue(hub_config["client_ca_cert"].startswith(str(runtime_dir)))

            config_file = Path(tmp) / "hub-config.json"
            write_json(config_file, hub_config)
            from hub.config import HubConfig, load_config

            loaded = load_config(config_file)
            self.assertIsInstance(loaded, HubConfig)
            self.assertEqual(loaded.public_origin, "https://nuc-1.tail123.ts.net:8454")
            self.assertEqual(loaded.bind_hosts, ("100.100.1.2", "192.168.1.20"))
            self.assertTrue(loaded.mirroring_trial_enabled)

    def test_generated_hub_config_validation_rejects_tampering(self) -> None:
        trial = tt.validate_trial_config_dict(valid_config_dict())
        with tempfile.TemporaryDirectory() as tmp:
            runtime_dir = Path(tmp) / "run-test"
            base = tt.build_hub_config_dict(trial, runtime_dir)
            bad_cases = []
            c = json.loads(json.dumps(base))
            c["mirroring_trial_enabled"] = False
            bad_cases.append(c)
            c = json.loads(json.dumps(base))
            c["bind_hosts"] = ["0.0.0.0", trial.lan_ip]
            bad_cases.append(c)
            c = json.loads(json.dumps(base))
            c["bind_hosts"] = ["::", trial.lan_ip]
            bad_cases.append(c)
            c = json.loads(json.dumps(base))
            c["extra"] = True
            bad_cases.append(c)
            c = json.loads(json.dumps(base))
            c["client_ca_cert"] = c["tls_cert"]
            bad_cases.append(c)
            c = json.loads(json.dumps(base))
            c["bind_port"] = 443
            bad_cases.append(c)
            for case in bad_cases:
                with self.subTest(case=case):
                    with self.assertRaises(tt.TrialError):
                        tt.validate_generated_hub_config(case, trial, runtime_dir)

    def test_invalid_configs_fail_closed(self) -> None:
        base = valid_config_dict()
        cases = []
        c = dict(base); c["explicit_opt_in"] = False; cases.append(c)
        c = dict(base); c["secret"] = "never-allowed"; cases.append(c)
        c = dict(base); c["bind_port"] = 443; cases.append(c)
        c = dict(base); c["bind_port"] = True; cases.append(c)
        c = dict(base); c["nuc_host"] = "nuc-1.example.com"; cases.append(c)
        c = dict(base); c["nuc_host"] = "NUC-1.tail123.ts.net"; cases.append(c)
        c = dict(base); c["nuc_host"] = "*.tail123.ts.net"; cases.append(c)
        c = dict(base); c["nuc_host"] = "nuc-1.tail123.ts.net."; cases.append(c)
        c = dict(base); c["tailnet_ip"] = "192.168.1.20"; cases.append(c)
        c = dict(base); c["tailnet_ip"] = "8.8.8.8"; cases.append(c)
        c = dict(base); c["tailnet_ip"] = "127.0.0.1"; cases.append(c)
        c = dict(base); c["lan_ip"] = "100.100.1.9"; cases.append(c)
        c = dict(base); c["lan_ip"] = "172.32.0.1"; cases.append(c)
        c = dict(base); c["lan_ip"] = "127.0.0.1"; cases.append(c)
        c = dict(base); c["lan_ip"] = "192.168.1.20"; c["tailnet_ip"] = "100.100.1.20"; c["approved_peers"] = [
            {"label": "tv", "address": "192.168.1.50", "network": "lan"}
        ]; c["lan_ip"] = "100.100.1.20"; cases.append(c)
        c = dict(base); c["lan_ip"] = c["tailnet_ip"]; cases.append(c)
        c = dict(base); c["approved_peers"] = []; cases.append(c)
        c = dict(base); c["approved_peers"] = [{"label": "all", "address": "0.0.0.0", "network": "lan"}]; cases.append(c)
        c = dict(base); c["approved_peers"] = [{"label": "subnet", "address": "192.168.1.0/24", "network": "lan"}]; cases.append(c)
        c = dict(base); c["approved_peers"] = [{"label": "small", "address": "10.0.0.5", "network": "tailnet"}]; cases.append(c)
        c = dict(base); c["approved_peers"] = [
            {"label": "iphone", "address": "100.100.1.3", "network": "tailnet"},
            {"label": "tv", "address": "192.168.1.50", "network": "lan"},
            {"label": "tv2", "address": "192.168.1.50", "network": "lan"},
        ]; cases.append(c)
        c = dict(base); c["approved_peers"][0]["address"] = c["tailnet_ip"]; cases.append(c)
        c = dict(base); c["lifetime_seconds"] = 59; cases.append(c)
        c = dict(base); c["lifetime_seconds"] = 3601; cases.append(c)
        c = dict(base); c["lifetime_seconds"] = 900.0; cases.append(c)
        c = dict(base); del c["explicit_opt_in"]; cases.append(c)
        for case in cases:
            with self.subTest(case=case):
                with self.assertRaises(tt.TrialError):
                    tt.validate_trial_config_dict(case)

    def test_strict_json_loader_rejects_duplicates_nan_oversize_symlink(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            p = root / "dup.json"
            p.write_text('{"a":1,"a":2}', encoding="utf-8")
            with self.assertRaises(tt.TrialError):
                tt._load_strict_json(p, 1024)
            p2 = root / "nan.json"
            p2.write_text('{"x": NaN}', encoding="utf-8")
            with self.assertRaises(tt.TrialError):
                tt._load_strict_json(p2, 1024)
            p3 = root / "big.json"
            p3.write_text("{" + '"x":"' + "a" * 100 + '"}', encoding="utf-8")
            with self.assertRaises(tt.TrialError):
                tt._load_strict_json(p3, 32)
            link = root / "link.json"
            link.symlink_to(p)
            with self.assertRaises(tt.TrialError):
                tt._load_strict_json(link, 1024)

    def test_example_config_is_opt_out_until_user_enables_it(self) -> None:
        example = TOOL_DIR / "config.example.json"
        with self.assertRaises(tt.TrialError):
            tt.load_trial_config(example)


class PreflightAndConflictTests(unittest.TestCase):
    def setUp(self) -> None:
        self.trial = tt.validate_trial_config_dict(valid_config_dict())

    def test_preflight_without_live_checks_is_read_only_dry_run_with_warning(self) -> None:
        result = tt.evaluate_preflight(self.trial)
        self.assertTrue(result["ok"])
        self.assertTrue(result["dry_run"])
        self.assertFalse(result["live_checks_performed"])
        self.assertIn("live_tailscale_status_not_checked", result["warnings"])
        self.assertIn("live_tailscale_serve_status_not_checked", result["warnings"])
        plan = result["plan"]
        self.assertEqual(plan["public_origin"], "https://nuc-1.tail123.ts.net:8454")
        self.assertEqual(plan["bind_hosts"], ["100.100.1.2", "192.168.1.20"])
        self.assertEqual(plan["tailscale_cert_argv"][:2], ["tailscale", "cert"])
        self.assertEqual(plan["tailscale_cert_argv"][-1], self.trial.nuc_host)
        self.assertTrue(plan["tailscale_cert_only_on_explicit_start"])
        self.assertFalse(plan["tailscale_serve_or_funnel_changes"])
        self.assertFalse(plan["existing_services_modified"])
        self.assertEqual(plan["funnel"], "forbidden and never enabled")
        self.assertIn("no wildcard", plan["listener"])

    def test_preflight_with_fixtures_passes_and_does_not_echo_status_details(self) -> None:
        result = tt.evaluate_preflight(
            self.trial,
            tailscale_status=valid_status(self.trial),
            serve_status={},
            tailscale_status_checked=True,
            serve_status_checked=True,
        )
        self.assertTrue(result["ok"], result)
        self.assertTrue(result["live_checks_performed"])
        self.assertEqual(result["blockers"], [])
        dumped = json.dumps(result, ensure_ascii=False)
        self.assertNotIn("sensitive-fixture-key-do-not-echo", dumped)
        self.assertNotIn("sensitive-peer-key", dumped)
        self.assertNotIn("nodekey:fixture-sensitive-peer-key", dumped)

    def test_tailscale_status_mismatches_block(self) -> None:
        status = valid_status(self.trial)
        status["BackendState"] = "Stopped"
        result = tt.evaluate_preflight(
            self.trial, tailscale_status=status, serve_status={},
            tailscale_status_checked=True, serve_status_checked=True,
        )
        self.assertFalse(result["ok"])
        self.assertIn("tailscale_backend_not_running", result["blockers"])

        status = valid_status(self.trial)
        status["Self"]["DNSName"] = "other.tail123.ts.net."
        result = tt.evaluate_preflight(
            self.trial, tailscale_status=status, serve_status={},
            tailscale_status_checked=True, serve_status_checked=True,
        )
        self.assertIn("nuc_host_mismatch_with_tailscale_self", result["blockers"])

        status = valid_status(self.trial)
        status["Self"]["TailscaleIPs"] = ["100.100.1.99"]
        result = tt.evaluate_preflight(
            self.trial, tailscale_status=status, serve_status={},
            tailscale_status_checked=True, serve_status_checked=True,
        )
        self.assertIn("tailnet_ip_not_assigned_to_self", result["blockers"])

        status = valid_status(self.trial)
        status["Peer"] = {}
        result = tt.evaluate_preflight(
            self.trial, tailscale_status=status, serve_status={},
            tailscale_status_checked=True, serve_status_checked=True,
        )
        self.assertIn("approved_tailnet_peer_not_visible:iphone", result["blockers"])
        self.assertIn("tailscale_peers_unavailable", result["blockers"])

    def test_serve_funnel_and_port_8454_conflicts_are_blocked(self) -> None:
        conflict_cases = [
            ({"TCP": {"8454": {"HTTPS": True}}}, "serve_port_8454_conflict"),
            ({"Web": {"nuc-1.tail123.ts.net:8454": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:9000"}}}}}, "serve_port_8454_conflict"),
            ({"Web": {"nuc-1.tail123.ts.net:443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:8454"}}}}}, "serve_port_8454_conflict"),
            ({"AllowFunnel": {"nuc-1.tail123.ts.net:443": True}}, "funnel_forbidden"),
            ({"Funnel": True}, "funnel_forbidden"),
            (
                {
                    "Foreground": {
                        "nuc-1.tail123.ts.net:8454": {
                            "Handlers": {"/": {"Proxy": "http://127.0.0.1:9000"}}
                        }
                    }
                },
                "serve_port_8454_conflict",
            ),
            (
                {
                    "Foreground": {
                        "nuc-1.tail123.ts.net:443": {
                            "Handlers": {"/": {"Proxy": "http://127.0.0.1:8454"}}
                        }
                    }
                },
                "serve_port_8454_conflict",
            ),
            ({"Foreground": {"LocalPort": 8454}}, "serve_port_8454_conflict"),
            ({"Foreground": {"Host": "nuc-1.tail123.ts.net:443", "Funnel": True}}, "funnel_forbidden"),
        ]
        for serve, expected in conflict_cases:
            with self.subTest(serve=serve):
                result = tt.evaluate_preflight(
                    self.trial,
                    tailscale_status=valid_status(self.trial),
                    serve_status=serve,
                    tailscale_status_checked=True,
                    serve_status_checked=True,
                )
                self.assertFalse(result["ok"])
                self.assertIn(expected, result["blockers"])

        other = {"TCP": {"8443": {"HTTPS": True}}, "Web": {"nuc-1.tail123.ts.net:8443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:9000"}}}}}
        result = tt.evaluate_preflight(
            self.trial, tailscale_status=valid_status(self.trial),
            serve_status=other, tailscale_status_checked=True, serve_status_checked=True,
        )
        self.assertTrue(result["ok"], result)
        self.assertIn("tailscale_serve_other_entries_present_left_untouched", result["warnings"])
        self.assertFalse(tt._scan_serve_8454({}))

    def _disjoint_funnel_status(self):
        host = self.trial.nuc_host
        return {
            "TCP": {
                "8443": {"HTTPS": True},
                "8446": {"HTTPS": True},
            },
            "Web": {
                f"{host}:8443": {
                    "Handlers": {"/": {"Proxy": "http://127.0.0.1:8790"}}
                },
                f"{host}:8446": {
                    "Handlers": {"/": {"Proxy": "http://127.0.0.1:8787"}}
                },
            },
            "AllowFunnel": {f"{host}:8443": True},
        }

    def test_strict_default_still_blocks_funnel_and_explicit_scope_accepts_exact_disjoint_mapping(self) -> None:
        serve = self._disjoint_funnel_status()
        strict = tt.evaluate_preflight(
            self.trial,
            tailscale_status=valid_status(self.trial),
            serve_status=serve,
            tailscale_status_checked=True,
            serve_status_checked=True,
        )
        self.assertFalse(strict["ok"])
        self.assertIn("funnel_forbidden", strict["blockers"])
        self.assertNotIn("existing_disjoint_funnel_left_untouched", strict["warnings"])

        scoped = tt.evaluate_preflight(
            self.trial,
            tailscale_status=valid_status(self.trial),
            serve_status=serve,
            tailscale_status_checked=True,
            serve_status_checked=True,
            allow_disjoint_funnel=True,
        )
        self.assertTrue(scoped["ok"], scoped)
        self.assertEqual(scoped["blockers"], [])
        self.assertIn("existing_disjoint_funnel_left_untouched", scoped["warnings"])
        self.assertIn(
            "tailscale_serve_other_entries_present_left_untouched",
            scoped["warnings"],
        )
        plan = scoped["plan"]
        self.assertEqual(plan["bind_port"], 8454)
        self.assertEqual(
            plan["bind_hosts"],
            [self.trial.tailnet_ip, self.trial.lan_ip],
        )
        self.assertEqual(plan["funnel"], "forbidden and never enabled")
        self.assertIn("no wildcard", plan["listener"])
        self.assertEqual(len(plan["approved_peers"]), 2)
        dumped = json.dumps(scoped, ensure_ascii=False)
        self.assertNotIn("sensitive-fixture-key-do-not-echo", dumped)
        self.assertNotIn("sensitive-peer-key", dumped)

    def test_explicit_disjoint_funnel_scope_rejects_nonfixed_or_ambiguous_configs(self) -> None:
        host = self.trial.nuc_host
        base = self._disjoint_funnel_status()

        def clone():
            return json.loads(json.dumps(base))

        cases = []
        c = clone()
        c["AllowFunnel"] = {f"{host}:8454": True}
        c["TCP"]["8454"] = {"HTTPS": True}
        c["Web"][f"{host}:8454"] = {
            "Handlers": {"/": {"Proxy": "http://127.0.0.1:8790"}}
        }
        cases.append(("trial_listen_port", c, "funnel_trial_port_forbidden"))

        for label, proxy in (
            ("proxy_to_trial_port", "http://127.0.0.1:8454"),
            ("proxy_arbitrary_loopback_port", "http://127.0.0.1:9000"),
            ("proxy_localhost_alias", "http://localhost:8790"),
            ("proxy_path_suffix_alias", "http://127.0.0.1:8790/admin"),
            ("proxy_other_loopback_ip", "http://127.0.0.2:8790"),
            ("proxy_https_scheme", "https://127.0.0.1:8790"),
        ):
            c = clone()
            c["Web"][f"{host}:8443"]["Handlers"]["/"]["Proxy"] = proxy
            cases.append((label, c, "funnel_proxy_not_fixed_disjoint_loopback"))

        c = clone()
        c["AllowFunnel"] = {f"{host}:8442": True}
        c["TCP"]["8442"] = {"HTTPS": True}
        c["Web"][f"{host}:8442"] = {
            "Handlers": {"/": {"Proxy": "http://127.0.0.1:8790"}}
        }
        cases.append(("arbitrary_listen_port", c, "funnel_port_not_in_fixed_disjoint_allowlist"))

        c = clone()
        other_host = "other.tail123.ts.net"
        c["AllowFunnel"] = {f"{other_host}:8443": True}
        c["Web"][f"{other_host}:8443"] = c["Web"].pop(f"{host}:8443")
        cases.append(("other_host", c, "funnel_host_not_exact_trial_host"))

        c = clone()
        wildcard_key = f"*.tail123.ts.net:8443"
        c["AllowFunnel"] = {wildcard_key: True}
        c["Web"][wildcard_key] = c["Web"].pop(f"{host}:8443")
        cases.append(("wildcard_host", c, "wildcard_entry_forbidden"))

        for label, handlers in (
            ("path_alias", {"/api": {"Proxy": "http://127.0.0.1:8790"}}),
            ("path_wildcard", {"/*": {"Proxy": "http://127.0.0.1:8790"}}),
            (
                "multiple_handlers",
                {
                    "/": {"Proxy": "http://127.0.0.1:8790"},
                    "/api": {"Proxy": "http://127.0.0.1:8790"},
                },
            ),
        ):
            c = clone()
            c["Web"][f"{host}:8443"]["Handlers"] = handlers
            cases.append((label, c, "funnel_handler_path_not_exact_root"))

        c = clone()
        c["Web"][f"{host}:8443"]["Handlers"]["/"]["Path"] = "/"
        cases.append(("handler_extra_field", c, "funnel_handler_not_exact_proxy"))

        c = clone()
        c["Web"][f"{host}:8443"]["Extra"] = True
        cases.append(("web_unknown_field", c, "funnel_web_unknown_fields"))

        c = clone()
        c["TCP"]["8443"] = {"HTTPS": True, "HTTP": True}
        cases.append(("tcp_http_plus_https", c, "funnel_tcp_not_exact_https_only"))

        c = clone()
        c["TCP"].pop("8443")
        cases.append(("tcp_missing", c, "funnel_tcp_entry_missing_or_invalid"))

        c = clone()
        c["AllowFunnel"][f"{host}:8443"] = "true"
        cases.append(("allow_funnel_non_bool", c, "allow_funnel_value_not_exact_true"))

        c = clone()
        c["AllowFunnel"][f"{host}:8442"] = True
        cases.append(("multiple_allow_funnel_entries", c, "allow_funnel_not_single_fixed_mapping"))

        c = clone()
        c["Foreground"] = {
            f"{host}:8443": {
                "Handlers": {"/": {"Proxy": "http://127.0.0.1:8790"}}
            }
        }
        cases.append(("foreground_present", c, "foreground_present"))

        c = clone()
        c["Web"][f"{host}:8443"]["Handlers"]["/"]["Funnel"] = True
        cases.append(("nested_funnel_key", c, "nested_funnel_key_forbidden"))

        c = clone()
        c["Services"] = {}
        cases.append(("unknown_top_level_key", c, "unknown_top_level_key"))

        c = clone()
        c["Funnel"] = True
        cases.append(("alternate_funnel_key", c, "unknown_funnel_key"))

        c = clone()
        c["Web"][f"{host}:8446"]["Handlers"]["/"]["Foreground"] = True
        cases.append(("nested_foreground_key", c, "nested_foreground_key_forbidden"))

        for label, serve, reason in cases:
            with self.subTest(case=label):
                result = tt.evaluate_preflight(
                    self.trial,
                    tailscale_status=valid_status(self.trial),
                    serve_status=serve,
                    tailscale_status_checked=True,
                    serve_status_checked=True,
                    allow_disjoint_funnel=True,
                )
                self.assertFalse(result["ok"])
                self.assertIn("funnel_forbidden", result["blockers"])
                self.assertIn(f"funnel_disjoint_scope_rejected:{reason}", result["blockers"])

        # A conflicting rule aimed at the trial port is still blocked by the
        # independent 8454 scanner even when the Funnel mapping itself matches.
        c = clone()
        c["Web"][f"{host}:8444"] = {
            "Handlers": {"/": {"Proxy": "http://127.0.0.1:8454"}}
        }
        result = tt.evaluate_preflight(
            self.trial,
            tailscale_status=valid_status(self.trial),
            serve_status=c,
            tailscale_status_checked=True,
            serve_status_checked=True,
            allow_disjoint_funnel=True,
        )
        self.assertFalse(result["ok"])
        self.assertIn("serve_port_8454_conflict", result["blockers"])

    def test_cli_preflight_exit_codes_and_conflicts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = write_json(root / "config.json", valid_config_dict())
            status = write_json(root / "status.json", valid_status(self.trial))
            serve = write_json(root / "serve.json", {})
            conflict = write_json(root / "serve-conflict.json", {"TCP": {"8454": {"HTTPS": True}}})
            script = TOOL_DIR / "tailnet_trial.py"
            env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
            ok = subprocess.run(
                [sys.executable, str(script), "preflight", "--config", str(cfg),
                 "--tailscale-status-json", str(status), "--serve-status-json", str(serve)],
                capture_output=True, text=True, env=env, timeout=15,
            )
            self.assertEqual(ok.returncode, 0, ok.stderr + ok.stdout)
            body = json.loads(ok.stdout)
            self.assertTrue(body["ok"])
            self.assertTrue(body["live_checks_performed"])

            blocked = subprocess.run(
                [sys.executable, str(script), "preflight", "--config", str(cfg),
                 "--tailscale-status-json", str(status), "--serve-status-json", str(conflict)],
                capture_output=True, text=True, env=env, timeout=15,
            )
            self.assertEqual(blocked.returncode, 1)
            self.assertIn("serve_port_8454_conflict", json.loads(blocked.stdout)["blockers"])

            disjoint = write_json(root / "serve-disjoint.json", self._disjoint_funnel_status())
            strict_funnel = subprocess.run(
                [sys.executable, str(script), "preflight", "--config", str(cfg),
                 "--tailscale-status-json", str(status), "--serve-status-json", str(disjoint)],
                capture_output=True, text=True, env=env, timeout=15,
            )
            self.assertEqual(strict_funnel.returncode, 1)
            self.assertIn("funnel_forbidden", json.loads(strict_funnel.stdout)["blockers"])

            scoped_funnel = subprocess.run(
                [sys.executable, str(script), "preflight", "--config", str(cfg),
                 "--tailscale-status-json", str(status), "--serve-status-json", str(disjoint),
                 "--allow-disjoint-existing-funnel"],
                capture_output=True, text=True, env=env, timeout=15,
            )
            self.assertEqual(scoped_funnel.returncode, 0, scoped_funnel.stderr + scoped_funnel.stdout)
            scoped_body = json.loads(scoped_funnel.stdout)
            self.assertTrue(scoped_body["ok"])
            self.assertIn(
                "existing_disjoint_funnel_left_untouched",
                scoped_body["warnings"],
            )

            bad_disjoint = self._disjoint_funnel_status()
            bad_host = self.trial.nuc_host
            bad_disjoint["Web"][f"{bad_host}:8443"]["Handlers"]["/"]["Proxy"] = "http://127.0.0.1:8454"
            bad_path = write_json(root / "serve-disjoint-bad.json", bad_disjoint)
            rejected_scoped = subprocess.run(
                [sys.executable, str(script), "preflight", "--config", str(cfg),
                 "--tailscale-status-json", str(status), "--serve-status-json", str(bad_path),
                 "--allow-disjoint-existing-funnel"],
                capture_output=True, text=True, env=env, timeout=15,
            )
            self.assertEqual(rejected_scoped.returncode, 1)
            self.assertIn("funnel_disjoint_scope_rejected:funnel_proxy_not_fixed_disjoint_loopback",
                          json.loads(rejected_scoped.stdout)["blockers"])

            bad = write_json(root / "bad.json", valid_config_dict(explicit_opt_in=False))
            invalid = subprocess.run(
                [sys.executable, str(script), "preflight", "--config", str(bad)],
                capture_output=True, text=True, env=env, timeout=15,
            )
            self.assertEqual(invalid.returncode, 2)
            self.assertFalse(json.loads(invalid.stdout)["ok"])

    def test_start_script_refuses_without_explicit_confirmation_without_side_effects(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "never-created"
            result = subprocess.run(
                ["bash", str(TOOL_DIR / "start.sh"), "--config", str(Path(tmp) / "missing.json"),
                 "--runtime-root", str(root)],
                capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(result.returncode, 2, result.stderr + result.stdout)
            body = json.loads(result.stdout)
            self.assertFalse(body["started"])
            self.assertEqual(body["reason"], "explicit_confirmation_required")
            self.assertFalse(body["live_side_effects_performed"])
            self.assertFalse(root.exists())

    def test_shell_scripts_pass_bash_syntax_check(self) -> None:
        for name in ("preflight.sh", "start.sh", "cleanup.sh"):
            result = subprocess.run(
                ["bash", "-n", str(TOOL_DIR / name)],
                capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(result.returncode, 0, result.stderr)


class EphemeralCertificateTests(unittest.TestCase):
    def test_ephemeral_client_ca_is_separate_bounded_and_never_overwritten(self) -> None:
        from cryptography import x509

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            one = tt.generate_ephemeral_client_ca(
                root / "a" / "ca.pem", root / "a" / "ca.key", lifetime_seconds=900
            )
            two = tt.generate_ephemeral_client_ca(
                root / "b" / "ca.pem", root / "b" / "ca.key", lifetime_seconds=900
            )
            cert_one = x509.load_pem_x509_certificate(one["ca_cert"].read_bytes())
            cert_two = x509.load_pem_x509_certificate(two["ca_cert"].read_bytes())
            import hashlib
            from cryptography.hazmat.primitives import serialization

            self.assertNotEqual(
                hashlib.sha256(cert_one.public_bytes(serialization.Encoding.DER)).hexdigest(),
                hashlib.sha256(cert_two.public_bytes(serialization.Encoding.DER)).hexdigest(),
            )
            self.assertEqual(stat.S_IMODE(os.stat(one["ca_key"]).st_mode), 0o600)
            constraints = cert_one.extensions.get_extension_for_class(x509.BasicConstraints).value
            self.assertTrue(constraints.ca)
            self.assertEqual(constraints.path_length, 0)
            span = cert_one.not_valid_after_utc - cert_one.not_valid_before_utc
            self.assertLessEqual(span, timedelta(seconds=900 + 300 + 180))
            self.assertGreater(span, timedelta(seconds=900))
            with self.assertRaises(tt.TrialError):
                tt.generate_ephemeral_client_ca(
                    one["ca_cert"], one["ca_key"], lifetime_seconds=900
                )
            # The key was not read by the helper's validation paths; mode is
            # enforced only by stat when checking a server key.
            key = root / "server.key"
            key.write_text("synthetic-key-placeholder", encoding="ascii")
            os.chmod(key, 0o644)
            tt.validate_server_key_file_stat(key)
            self.assertEqual(stat.S_IMODE(os.stat(key).st_mode), 0o600)
            link = root / "server-link.key"
            link.symlink_to(key)
            with self.assertRaises(tt.TrialError):
                tt.validate_server_key_file_stat(link)

    def test_server_certificate_validation_requires_exact_host_and_bounded_validity(self) -> None:
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import NameOID
        from hub.tls_dev import generate_test_pki

        trial = tt.validate_trial_config_dict(valid_config_dict())
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pki = generate_test_pki(root / "pki", hostname=trial.nuc_host, ip=trial.tailnet_ip)
            tt.validate_tailscale_server_certificate(pki["server_cert"], trial)

            # Wrong-host certificate built synthetically in the test.
            def build_cert(dns_name: str, not_after_delta: timedelta) -> Path:
                key = ec.generate_private_key(ec.SECP256R1())
                now = datetime.now(timezone.utc)
                name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, dns_name)])
                cert = (
                    x509.CertificateBuilder()
                    .subject_name(name)
                    .issuer_name(name)
                    .public_key(key.public_key())
                    .serial_number(x509.random_serial_number())
                    .not_valid_before(now - timedelta(minutes=1))
                    .not_valid_after(now + not_after_delta)
                    .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
                    .add_extension(x509.SubjectAlternativeName([x509.DNSName(dns_name)]), critical=False)
                    .sign(key, hashes.SHA256())
                )
                path = root / f"{dns_name.replace('*', 'wild').replace('.', '_')}.pem"
                path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
                return path

            with self.assertRaises(tt.TrialError):
                tt.validate_tailscale_server_certificate(
                    build_cert("other.tail123.ts.net", timedelta(days=1)), trial
                )
            with self.assertRaises(tt.TrialError):
                tt.validate_tailscale_server_certificate(
                    build_cert("*.tail123.ts.net", timedelta(days=1)), trial
                )
            with self.assertRaises(tt.TrialError):
                tt.validate_tailscale_server_certificate(
                    build_cert(trial.nuc_host, timedelta(seconds=60)), trial
                )


class PeerGuardAndLoopbackIntegrationTests(unittest.IsolatedAsyncioTestCase):
    def test_allowlist_rejects_wildcard_loopback_and_public(self) -> None:
        accepted = tt.normalize_peer_allowlist(["100.100.1.3", "192.168.1.50"])
        self.assertEqual(accepted, frozenset({"100.100.1.3", "192.168.1.50"}))
        self.assertEqual(tt._normalize_remote("::ffff:127.0.0.1"), "127.0.0.1")
        for bad in ([], ["*"], ["192.168.1.0/24"], ["127.0.0.1"], ["8.8.8.8"], ["0.0.0.0"]):
            with self.subTest(bad=bad):
                with self.assertRaises(tt.TrialError):
                    tt.normalize_peer_allowlist(bad)
        self.assertEqual(
            tt.normalize_peer_allowlist(["127.0.0.1"], allow_loopback_for_tests=True),
            frozenset({"127.0.0.1"}),
        )

    async def test_loopback_only_https_peer_scoped_mtls_and_bounded_lifetime(self) -> None:
        import aiohttp
        from hub.config import HubConfig, Timing
        from hub.tls_dev import generate_test_pki

        trial = tt.validate_trial_config_dict(valid_config_dict())
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            server_pki = generate_test_pki(root / "server-pki", hostname="localhost", ip="127.0.0.1")
            client_ca = tt.generate_ephemeral_client_ca(
                root / "client-ca" / "ca.pem",
                root / "client-ca" / "ca.key",
                lifetime_seconds=900,
            )
            other_ca = tt.generate_ephemeral_client_ca(
                root / "other-ca" / "ca.pem",
                root / "other-ca" / "ca.key",
                lifetime_seconds=900,
            )
            port = free_port()
            base = f"https://localhost:{port}"
            config = HubConfig(
                public_origin=base,
                bind_hosts=("127.0.0.1",),
                bind_port=port,
                data_dir=root / "data",
                remote_dir=REPO_ROOT / "remote",
                contracts_dir=REPO_ROOT / "contracts" / "v1",
                tls_cert=server_pki["server_cert"],
                tls_key=server_pki["server_key"],
                client_ca_cert=client_ca["ca_cert"],
                client_ca_key=client_ca["ca_key"],
                timing=Timing(),
                mirroring_trial_enabled=True,
                mirroring_trial_safari_dir=REPO_ROOT / "scripts" / "mirroring-trial" / "safari",
            )
            server = tt.make_trial_hub_server(
                config, ["127.0.0.1"], allow_loopback_for_tests=True
            )
            await server.start()
            try:
                bound = server.bound_tcp_addresses()
                self.assertEqual(bound, [("127.0.0.1", port)])
                browser_ssl = ssl.create_default_context(cafile=str(server_pki["ca_cert"]))
                connector = aiohttp.TCPConnector(ssl=browser_ssl, family=socket.AF_INET)
                async with aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar(), connector=connector) as http:
                    async with http.get(base + "/mirroring-trial/safari/sender.html") as resp:
                        self.assertEqual(resp.status, 200)
                        text = await resp.text()
                        self.assertIn("html", text.lower())
                        self.assertIn("display-capture=(self)", resp.headers.get("Permissions-Policy", ""))

                    # Original exact Origin/Host are enforced, never rewritten.
                    async with http.get(
                        base + "/mirroring-trial/safari/sender.html",
                        headers={"Origin": config.public_origin},
                    ) as resp:
                        self.assertEqual(resp.status, 200)
                    async with http.get(
                        base + "/mirroring-trial/safari/sender.html",
                        headers={"Origin": "https://evil.example"},
                    ) as resp:
                        self.assertEqual(resp.status, 403)
                        self.assertEqual((await resp.json())["error"]["code"], "origin_not_allowed")
                    async with http.get(
                        base + "/mirroring-trial/safari/sender.html",
                        headers={"Host": "evil.example"},
                    ) as resp:
                        self.assertEqual(resp.status, 403)
                        self.assertEqual((await resp.json())["error"]["code"], "host_not_allowed")

                # Source peer outside the explicit allowlist is rejected.
                bad_connector = aiohttp.TCPConnector(
                    ssl=browser_ssl, family=socket.AF_INET, local_addr=("127.0.0.2", 0)
                )
                async with aiohttp.ClientSession(connector=bad_connector) as http:
                    async with http.get(base + "/mirroring-trial/safari/sender.html") as resp:
                        self.assertEqual(resp.status, 403)
                        self.assertEqual((await resp.json())["error"]["code"], "peer_not_allowed")

                # TV mTLS accepts a certificate from the separate ephemeral
                # client CA (reaches app-level device auth) ...
                client_cert = root / "client-cert.pem"
                client_key = root / "client-key.pem"
                issue_client_cert(client_ca["ca_cert"], client_ca["ca_key"], client_cert, client_key)
                tv_ssl = ssl.create_default_context(cafile=str(server_pki["ca_cert"]))
                tv_ssl.load_cert_chain(str(client_cert), str(client_key))
                tv_connector = aiohttp.TCPConnector(ssl=tv_ssl, family=socket.AF_INET)
                async with aiohttp.ClientSession(connector=tv_connector) as http:
                    async with http.get(base + "/v1/tv/mirroring/sessions") as resp:
                        self.assertIn(resp.status, (401, 403))
                        body = await resp.json()
                        self.assertIn("error", body)

                # ... and rejects a client certificate from an unrelated CA.
                bad_client_cert = root / "bad-client-cert.pem"
                bad_client_key = root / "bad-client-key.pem"
                issue_client_cert(
                    other_ca["ca_cert"], other_ca["ca_key"], bad_client_cert, bad_client_key
                )
                bad_tv_ssl = ssl.create_default_context(cafile=str(server_pki["ca_cert"]))
                bad_tv_ssl.load_cert_chain(str(bad_client_cert), str(bad_client_key))
                bad_tv_connector = aiohttp.TCPConnector(ssl=bad_tv_ssl, family=socket.AF_INET)
                import logging

                asyncio_logger = logging.getLogger("asyncio")
                previous_level = asyncio_logger.level
                asyncio_logger.setLevel(logging.CRITICAL)
                try:
                    with self.assertRaises((aiohttp.ClientError, ssl.SSLError, OSError)):
                        async with aiohttp.ClientSession(connector=bad_tv_connector) as http:
                            async with http.get(base + "/v1/tv/mirroring/sessions"):
                                pass
                finally:
                    asyncio_logger.setLevel(previous_level)
            finally:
                await server.stop()

            # Bounded lifetime: a loopback test server with a short test timer
            # serves briefly and then stops on its own.
            port2 = free_port()
            config2 = HubConfig(
                public_origin=f"https://localhost:{port2}",
                bind_hosts=("127.0.0.1",),
                bind_port=port2,
                data_dir=root / "data2",
                remote_dir=REPO_ROOT / "remote",
                contracts_dir=REPO_ROOT / "contracts" / "v1",
                tls_cert=server_pki["server_cert"],
                tls_key=server_pki["server_key"],
                client_ca_cert=client_ca["ca_cert"],
                client_ca_key=client_ca["ca_key"],
                timing=Timing(),
                mirroring_trial_enabled=True,
                mirroring_trial_safari_dir=REPO_ROOT / "scripts" / "mirroring-trial" / "safari",
            )
            server2 = tt.make_trial_hub_server(
                config2, ["127.0.0.1"], allow_loopback_for_tests=True
            )
            task = asyncio.create_task(tt.serve_until_stop(server2, 0.35))
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline and not server2.bound_tcp_addresses():
                await asyncio.sleep(0.02)
            self.assertTrue(server2.bound_tcp_addresses())
            browser_ssl2 = ssl.create_default_context(cafile=str(server_pki["ca_cert"]))
            async with aiohttp.ClientSession(
                connector=aiohttp.TCPConnector(ssl=browser_ssl2, family=socket.AF_INET)
            ) as http:
                async with http.get(f"https://localhost:{port2}/mirroring-trial/safari/sender.html") as resp:
                    self.assertEqual(resp.status, 200)
            await asyncio.wait_for(task, timeout=2.0)
            self.assertEqual(server2.bound_tcp_addresses(), [])
            with self.assertRaises((aiohttp.ClientError, OSError)):
                async with aiohttp.ClientSession(
                    connector=aiohttp.TCPConnector(ssl=browser_ssl2, family=socket.AF_INET)
                ) as http:
                    async with http.get(f"https://localhost:{port2}/mirroring-trial/safari/sender.html"):
                        pass
            _ = trial


class CleanupTests(unittest.TestCase):
    def _make_run(self, root: Path, run_id: str = "0123456789abcdef"):
        run_dir = root / f"run-{run_id}"
        run_dir.mkdir(mode=0o700)
        (run_dir / tt.RUN_MARKER_NAME).write_text(run_id + "\n", encoding="ascii")
        (run_dir / "pki").mkdir()
        (run_dir / "pki" / "client_ca_key.pem").write_text("synthetic", encoding="ascii")
        state = {
            "schema": tt.STATE_SCHEMA,
            "run_id": run_id,
            "pid": 99999999,
            "pid_start_time": "1",
            "run_dir": str(run_dir),
            "lifetime_seconds": 900,
            "expires_at": "2026-12-16T22:00:00Z",
        }
        state_path = root / "active-run.json"
        write_json(state_path, state)
        os.chmod(state_path, 0o600)
        return run_dir, state_path, state

    def test_cleanup_dead_run_is_idempotent_and_scoped(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "rt"
            root.mkdir(mode=0o700)
            run_dir, state_path, _ = self._make_run(root)
            result = tt.cleanup_recorded_run(root)
            self.assertTrue(result["cleaned"])
            self.assertTrue(result["stale_pid_skipped"])
            self.assertTrue(result["runtime_dir_removed"])
            self.assertFalse(run_dir.exists())
            self.assertFalse(state_path.exists())
            result2 = tt.cleanup_recorded_run(root)
            self.assertFalse(result2["cleaned"])
            self.assertEqual(result2["reason"], "no_active_run")

    def test_cleanup_refuses_symlink_outside_path_and_bad_marker(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "rt"
            root.mkdir(mode=0o700)
            run_id = "0123456789abcdef"
            outside = Path(tmp) / "outside"
            outside.mkdir()
            link = root / f"run-{run_id}"
            link.symlink_to(outside)
            state = {
                "schema": tt.STATE_SCHEMA,
                "run_id": run_id,
                "pid": 99999999,
                "pid_start_time": "1",
                "run_dir": str(link),
                "lifetime_seconds": 900,
                "expires_at": "2026-12-16T22:00:00Z",
            }
            state_path = root / "active-run.json"
            write_json(state_path, state)
            with self.assertRaises(tt.TrialError):
                tt.cleanup_recorded_run(root)
            self.assertTrue(outside.exists())

            link.unlink()
            state["run_dir"] = str(outside / f"run-{run_id}")
            write_json(state_path, state)
            with self.assertRaises(tt.TrialError):
                tt.cleanup_recorded_run(root)
            self.assertTrue(outside.exists())

            run_dir, state_path, _ = self._make_run(root)
            (run_dir / tt.RUN_MARKER_NAME).write_text("ffffffffffffffff\n", encoding="ascii")
            with self.assertRaises(tt.TrialError):
                tt.cleanup_recorded_run(root)
            self.assertTrue(run_dir.exists())
            self.assertTrue(state_path.exists())

    def test_cleanup_terminates_only_matching_recorded_process(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "rt"
            root.mkdir(mode=0o700)
            run_id = "0123456789abcdef"
            run_dir, state_path, state = self._make_run(root, run_id)
            proc = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(60)", "tailnet_trial.py", "start"]
            )
            try:
                start_time = tt.read_process_start_time(proc.pid)
                self.assertIsNotNone(start_time)
                state["pid"] = proc.pid
                state["pid_start_time"] = start_time
                write_json(state_path, state)
                result = tt.cleanup_recorded_run(root, kill_timeout=3.0)
                self.assertTrue(result["cleaned"])
                self.assertTrue(result["process_terminated"])
                self.assertFalse(result["stale_pid_skipped"])
                proc.wait(timeout=3)
                self.assertFalse(run_dir.exists())
                self.assertFalse(state_path.exists())
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=3)

            # PID reuse/wrong start-time is never killed.
            run_dir2, state_path2, state2 = self._make_run(root, "fedcba9876543210")
            proc2 = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(60)", "tailnet_trial.py", "start"]
            )
            try:
                state2["pid"] = proc2.pid
                state2["pid_start_time"] = "0"
                write_json(state_path2, state2)
                result2 = tt.cleanup_recorded_run(root, kill_timeout=0.2)
                self.assertFalse(result2["process_terminated"])
                self.assertTrue(result2["stale_pid_skipped"])
                self.assertIsNone(proc2.poll())
                self.assertFalse(run_dir2.exists())
            finally:
                if proc2.poll() is None:
                    proc2.terminate()
                    proc2.wait(timeout=3)

    def test_cleanup_cli_returns_json_and_errors_on_invalid_state(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "rt"
            root.mkdir(mode=0o700)
            run_id = "0123456789abcdef"
            run_dir, state_path, _ = self._make_run(root, run_id)
            env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
            ok = subprocess.run(
                [sys.executable, str(TOOL_DIR / "tailnet_trial.py"), "cleanup",
                 "--runtime-root", str(root)],
                capture_output=True, text=True, env=env, timeout=10,
            )
            self.assertEqual(ok.returncode, 0, ok.stderr + ok.stdout)
            self.assertTrue(json.loads(ok.stdout)["cleaned"])
            self.assertFalse(run_dir.exists())

            bad_state = write_json(state_path, {"schema": tt.STATE_SCHEMA, "extra": 1})
            bad = subprocess.run(
                [sys.executable, str(TOOL_DIR / "tailnet_trial.py"), "cleanup",
                 "--runtime-root", str(root)],
                capture_output=True, text=True, env=env, timeout=10,
            )
            self.assertEqual(bad.returncode, 1)
            self.assertFalse(json.loads(bad.stdout)["cleaned"])
            self.assertTrue(bad_state.exists())

    def test_state_validation_rejects_bad_fields(self) -> None:
        good = {
            "schema": tt.STATE_SCHEMA,
            "run_id": "0123456789abcdef",
            "pid": 123,
            "pid_start_time": "456",
            "run_dir": "/tmp/x/run-0123456789abcdef",
            "lifetime_seconds": 900,
            "expires_at": "2026-12-16T22:00:00Z",
        }
        tt.validate_state_dict(good)
        for mutate in (
            lambda d: d.update(pid=True),
            lambda d: d.update(run_id="../../bad"),
            lambda d: d.update(pid_start_time="-1"),
            lambda d: d.update(run_dir="relative"),
            lambda d: d.update(lifetime_seconds=10),
            lambda d: d.update(extra=True),
        ):
            bad = dict(good)
            mutate(bad)
            with self.assertRaises(tt.TrialError):
                tt.validate_state_dict(bad)


if __name__ == "__main__":
    unittest.main()
