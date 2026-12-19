from __future__ import annotations

import asyncio
import json
import os
import ssl
import stat
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace

SCRIPTS_DIR = Path(__file__).resolve().parents[3]
PRIVATE_HUB_DIR = Path(__file__).resolve().parents[1]
TAILNET_DIR = SCRIPTS_DIR / "mirroring-trial" / "tailnet"
for p in (SCRIPTS_DIR, PRIVATE_HUB_DIR, TAILNET_DIR):
    if str(p) not in sys.path:
        sys.path.insert(0, str(p))

import private_hub as ph  # noqa: E402


def make_server_pki(directory: Path, host: str, *, days: int = 90) -> dict[str, Path]:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    directory.mkdir(parents=True, exist_ok=True)
    now = datetime.now(timezone.utc)
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, host)])
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(0x1234567890ABCDEF)
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=days))
        .add_extension(
            x509.SubjectAlternativeName([x509.DNSName(host)]), critical=False
        )
        .sign(key, hashes.SHA256())
    )
    cert_path = directory / "server_cert.pem"
    key_path = directory / "server_key.pem"
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    key_path.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    os.chmod(cert_path, 0o644)
    os.chmod(key_path, 0o600)
    return {"cert": cert_path, "key": key_path}


def valid_config_dict() -> dict:
    return {
        "schema": ph.SCHEMA,
        "explicit_opt_in": True,
        "nuc_host": "hub.example.ts.net",
        "bind_port": 8454,
        "tailnet_ip": "100.64.1.2",
        "lan_ip": "10.0.0.5",
        "approved_peers": [
            {"label": "iphone", "address": "100.64.1.3", "network": "tailnet"},
            {"label": "tv-living", "address": "10.0.0.20", "network": "lan"},
            {"label": "tv-bedroom", "address": "10.0.0.14", "network": "lan"},
        ],
    }


class ConfigValidationTest(unittest.TestCase):
    def test_valid_config_parses_to_immutable_dataclasses(self) -> None:
        cfg = ph.validate_config_dict(valid_config_dict())
        self.assertEqual(cfg.nuc_host, "hub.example.ts.net")
        self.assertEqual(cfg.bind_port, 8454)
        self.assertEqual(cfg.tailnet_ip, "100.64.1.2")
        self.assertEqual(cfg.lan_ip, "10.0.0.5")
        self.assertEqual([p.label for p in cfg.approved_peers], ["iphone", "tv-living", "tv-bedroom"])

    def test_owner_persistence_requires_explicit_duration(self):
        self.assertEqual(ph.validate_config_dict(valid_config_dict()).owner_session_days, 0)
        for days in (-1, 1, 7):
            config = ph.validate_config_dict(dict(valid_config_dict(), owner_session_days=days))
            self.assertEqual(config.owner_session_days, days)
        for invalid in (True, None, "7", -2, 90):
            with self.assertRaises(ph.PrivateHubError):
                ph.validate_config_dict(dict(valid_config_dict(), owner_session_days=invalid))

    def test_invalid_config_matrix_fails_closed(self) -> None:
        base = valid_config_dict()
        mutations = {
            "missing_keys": lambda d: d.pop("approved_peers"),
            "extra_keys": lambda d: d.__setitem__("extra", 1),
            "schema": lambda d: d.__setitem__("schema", "wrong"),
            "opt_in_false": lambda d: d.__setitem__("explicit_opt_in", False),
            "opt_in_truthy": lambda d: d.__setitem__("explicit_opt_in", 1),
            "port": lambda d: d.__setitem__("bind_port", 8443),
            "port_bool": lambda d: d.__setitem__("bind_port", True),
            "host_ip": lambda d: d.__setitem__("nuc_host", "10.0.0.5"),
            "host_port": lambda d: d.__setitem__("nuc_host", "hub.example:8454"),
            "host_wildcard": lambda d: d.__setitem__("nuc_host", "*.example.ts.net"),
            "host_upper": lambda d: d.__setitem__("nuc_host", "Hub.Example.ts.net"),
            "host_trailing_dot": lambda d: d.__setitem__("nuc_host", "hub.example.ts.net."),
            "host_single_label": lambda d: d.__setitem__("nuc_host", "hub"),
            "tailnet_not_tailnet": lambda d: d.__setitem__("tailnet_ip", "10.0.0.2"),
            "tailnet_not_canonical": lambda d: d.__setitem__("tailnet_ip", "100.064.1.2"),
            "lan_public": lambda d: d.__setitem__("lan_ip", "8.8.8.8"),
            "lan_loopback": lambda d: d.__setitem__("lan_ip", "127.0.0.1"),
            "peer_empty": lambda d: d.__setitem__("approved_peers", []),
            "peer_too_many": lambda d: d.__setitem__(
                "approved_peers",
                [{"label": f"p{i}", "address": f"10.0.1.{i}", "network": "lan"} for i in range(1, 18)],
            ),
            "peer_network_mismatch": lambda d: d["approved_peers"][0].__setitem__("network", "lan"),
            "peer_loopback": lambda d: d["approved_peers"][1].__setitem__("address", "127.0.0.5"),
            "peer_duplicate_address": lambda d: d["approved_peers"][2].__setitem__("address", "10.0.0.20"),
            "peer_duplicate_label": lambda d: d["approved_peers"][2].__setitem__("label", "TV-LIVING"),
            "peer_bad_label": lambda d: d["approved_peers"][0].__setitem__("label", "bad label"),
            "peer_nuc_address": lambda d: d["approved_peers"][1].__setitem__("address", "10.0.0.5"),
        }
        for name, mutate in mutations.items():
            with self.subTest(name=name):
                data = json.loads(json.dumps(base))
                mutate(data)
                with self.assertRaises(ph.PrivateHubError):
                    ph.validate_config_dict(data)

    def test_init_config_writes_private_file_and_refuses_overwrite(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "state"
            paths = ph.state_paths(state)
            ph.ensure_state_dirs(paths)
            ph.write_initial_config(paths["config"], valid_config_dict())
            self.assertEqual(stat.S_IMODE(os.stat(paths["config"]).st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(os.stat(state).st_mode), 0o700)
            self.assertEqual(ph.load_config(paths["config"]).nuc_host, "hub.example.ts.net")
            with self.assertRaises(ph.PrivateHubError):
                ph.write_initial_config(paths["config"], valid_config_dict())

    def test_symlink_state_dir_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            real = Path(tmp) / "real"
            real.mkdir(mode=0o700)
            link = Path(tmp) / "link"
            link.symlink_to(real)
            with self.assertRaises(ph.PrivateHubError):
                ph.ensure_state_dirs(ph.state_paths(link))


class PersistentStateTest(unittest.TestCase):
    def test_prepare_creates_persistent_ca_token_and_hub_config(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "state"
            paths = ph.state_paths(state)
            ph.ensure_state_dirs(paths)
            ph.write_initial_config(paths["config"], valid_config_dict())
            make_server_pki(paths["pki"], "hub.example.ts.net", days=90)

            cfg, loaded_paths = ph.prepare_files(state)
            ca_cert = paths["client_ca_cert"].read_bytes()
            ca_key = paths["client_ca_key"].read_bytes()
            token = paths["console_token"].read_bytes()
            hub_config = json.loads(paths["hub_config"].read_text(encoding="utf-8"))

            self.assertEqual(stat.S_IMODE(os.stat(paths["client_ca_key"]).st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(os.stat(paths["console_token"]).st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(os.stat(paths["hub_config"]).st_mode), 0o600)
            self.assertEqual(hub_config["public_origin"], "https://hub.example.ts.net:8454")
            self.assertEqual(hub_config["bind_hosts"], ["100.64.1.2", "10.0.0.5"])
            self.assertEqual(hub_config["bind_port"], 8454)
            self.assertIs(hub_config["mirroring_trial_enabled"], True)
            self.assertEqual(
                hub_config["timing"]["cert_validity_seconds"],
                ph.TLS_CLIENT_CERT_VALIDITY_SECONDS,
            )

            # Second prepare keeps the same CA, token and database identity.
            ph.prepare_files(state)
            self.assertEqual(paths["client_ca_cert"].read_bytes(), ca_cert)
            self.assertEqual(paths["client_ca_key"].read_bytes(), ca_key)
            self.assertEqual(paths["console_token"].read_bytes(), token)

            from hub.config import load_config as load_hub_config
            loaded = load_hub_config(paths["hub_config"])
            self.assertEqual(loaded.bind_hosts, ("100.64.1.2", "10.0.0.5"))
            self.assertEqual(loaded.timing.cert_validity_seconds, ph.TLS_CLIENT_CERT_VALIDITY_SECONDS)
            self.assertTrue(loaded.mirroring_trial_enabled)

    def test_server_cert_refresh_skips_fresh_and_renews_expiring(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "state"
            paths = ph.state_paths(state)
            ph.ensure_state_dirs(paths)
            ph.write_initial_config(paths["config"], valid_config_dict())
            cfg = ph.load_config(paths["config"])
            make_server_pki(paths["pki"], cfg.nuc_host, days=90)

            calls: list[list[str]] = []

            def runner(argv):
                calls.append(argv)
                return SimpleNamespace(returncode=1)

            fresh = ph.ensure_server_certificate(cfg, paths, runner=runner)
            self.assertFalse(fresh["renewed"])
            self.assertEqual(calls, [])

            # Replace with a cert expiring within the renewal window.
            make_server_pki(paths["pki"], cfg.nuc_host, days=5)
            old_cert = paths["server_cert"].read_bytes()
            old_key = paths["server_key"].read_bytes()
            with self.assertRaises(ph.PrivateHubError) as ctx:
                ph.ensure_server_certificate(cfg, paths, runner=runner)
            self.assertIn("tailscale_cert_failed", str(ctx.exception))
            self.assertEqual(len(calls), 1)
            self.assertIn(cfg.nuc_host, calls[0][-1])
            self.assertEqual(paths["server_cert"].read_bytes(), old_cert)
            self.assertEqual(paths["server_key"].read_bytes(), old_key)
            leftovers = [p.name for p in paths["pki"].iterdir() if p.name.startswith(".")]
            self.assertEqual(leftovers, [])

            def good_runner(argv):
                cert_file = next(a.split("=", 1)[1] for a in argv if a.startswith("--cert-file="))
                key_file = next(a.split("=", 1)[1] for a in argv if a.startswith("--key-file="))
                gen_dir = Path(tmp) / "gen"
                made = make_server_pki(gen_dir, cfg.nuc_host, days=90)
                Path(cert_file).write_bytes(made["cert"].read_bytes())
                Path(key_file).write_bytes(made["key"].read_bytes())
                return SimpleNamespace(returncode=0)

            renewed = ph.ensure_server_certificate(cfg, paths, runner=good_runner)
            self.assertTrue(renewed["renewed"])
            self.assertEqual(stat.S_IMODE(os.stat(paths["server_key"]).st_mode), 0o600)
            self.assertTrue(ph.server_cert_status(paths["server_cert"], paths["server_key"], cfg.nuc_host)["ok"])

    def test_server_cert_wrong_host_and_mismatched_key_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            pki = Path(tmp) / "pki"
            paths = {
                "server_cert": pki / "server_cert.pem",
                "server_key": pki / "server_key.pem",
            }
            make_server_pki(pki, "other.example.ts.net", days=90)
            status = ph.server_cert_status(paths["server_cert"], paths["server_key"], "hub.example.ts.net")
            self.assertFalse(status["ok"])
            self.assertEqual(status["reason"], "server_cert_host_mismatch")

            # Replace key with an unrelated key; mismatch must fail closed.
            other = Path(tmp) / "other"
            make_server_pki(other, "hub.example.ts.net", days=90)
            paths["server_key"].write_bytes((other / "server_key.pem").read_bytes())
            status = ph.server_cert_status(paths["server_cert"], paths["server_key"], "hub.example.ts.net")
            self.assertFalse(status["ok"])
            self.assertIn(status["reason"], ("server_cert_host_mismatch", "server_cert_key_mismatch"))

    def test_live_topology_checks_host_tailnet_ip_and_lan_ip(self) -> None:
        cfg = ph.validate_config_dict(valid_config_dict())
        status = {
            "Self": {
                "DNSName": "hub.example.ts.net.",
                "TailscaleIPs": ["100.64.1.2", "fd00::1"],
            }
        }
        ip_text = "2: enp8s0    inet 10.0.0.5/24 brd 10.0.0.255 scope global enp8s0\n"
        result = ph.verify_live_topology(
            cfg,
            status_raw=json.dumps(status).encode(),
            ip_addr_raw=ip_text.encode(),
        )
        self.assertEqual(result["nuc_host"], "hub.example.ts.net")

        with self.assertRaises(ph.PrivateHubError):
            ph.verify_live_topology(
                cfg,
                status_raw=json.dumps({"Self": {"DNSName": "wrong.ts.net.", "TailscaleIPs": ["100.64.1.2"]}}).encode(),
                ip_addr_raw=ip_text.encode(),
            )
        with self.assertRaises(ph.PrivateHubError):
            ph.verify_live_topology(
                cfg,
                status_raw=json.dumps({"Self": {"DNSName": "hub.example.ts.net.", "TailscaleIPs": ["100.64.9.9"]}}).encode(),
                ip_addr_raw=ip_text.encode(),
            )
        with self.assertRaises(ph.PrivateHubError):
            ph.verify_live_topology(cfg, status_raw=json.dumps(status).encode(), ip_addr_raw=b"inet 10.0.0.6/24\n")

    def test_renew_cert_no_op_when_fresh(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "state"
            paths = ph.state_paths(state)
            ph.ensure_state_dirs(paths)
            ph.write_initial_config(paths["config"], valid_config_dict())
            make_server_pki(paths["pki"], "hub.example.ts.net", days=90)
            res = ph.renew_cert(state)
            self.assertFalse(res["renewed"])
            self.assertFalse(res["restarted"])
            self.assertGreater(res["days_left"], 30)


class LoopbackServerTest(unittest.TestCase):
    def test_peer_guard_denies_unlisted_source_and_trial_files_are_served(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp) / "state"
            paths = ph.state_paths(state)
            ph.ensure_state_dirs(paths)
            ph.write_initial_config(paths["config"], valid_config_dict())
            make_server_pki(paths["pki"], "hub.example.ts.net", days=90)
            ph.prepare_files(state)
            hub_config = json.loads(paths["hub_config"].read_text(encoding="utf-8"))

            from hub.config import HubConfig, Timing
            import tailnet_trial as tt
            import socket as sock_mod

            def free_port() -> int:
                s = sock_mod.socket()
                s.bind(("127.0.0.1", 0))
                port = s.getsockname()[1]
                s.close()
                return port

            async def run_case(allowed: list[str], expected_status: int, path: str = "/") -> str:
                port = free_port()
                cfg = HubConfig(
                    public_origin=f"https://hub.example.ts.net:{port}",
                    bind_hosts=("127.0.0.1",),
                    bind_port=port,
                    data_dir=paths["data"],
                    remote_dir=Path(hub_config["remote_dir"]),
                    contracts_dir=Path(hub_config["contracts_dir"]),
                    tls_cert=paths["server_cert"],
                    tls_key=paths["server_key"],
                    client_ca_cert=paths["client_ca_cert"],
                    client_ca_key=paths["client_ca_key"],
                    console_socket=paths["console_socket"],
                    console_token_file=paths["console_token"],
                    timing=Timing(cert_validity_seconds=ph.TLS_CLIENT_CERT_VALIDITY_SECONDS),
                    mirroring_trial_enabled=True,
                    mirroring_trial_safari_dir=Path(hub_config["mirroring_trial_safari_dir"]),
                )
                server = tt.make_trial_hub_server(cfg, allowed, allow_loopback_for_tests=True)
                await server.start()
                try:
                    import aiohttp

                    ctx = ssl.create_default_context()
                    ctx.check_hostname = False
                    ctx.verify_mode = ssl.CERT_NONE
                    async with aiohttp.ClientSession() as http:
                        # Host header/origin must match the configured public host.
                        async with http.get(
                            f"https://127.0.0.1:{port}{path}",
                            headers={"Host": f"hub.example.ts.net:{port}"},
                            ssl=ctx,
                        ) as resp:
                            body = await resp.text()
                            self.assertEqual(resp.status, expected_status)
                            return body
                finally:
                    await server.stop()

            body = asyncio.run(run_case(["127.0.0.1"], 200, "/"))
            self.assertIn("data-mirroring", body)
            body = asyncio.run(run_case(["127.0.0.1"], 200, "/mirroring-trial/safari/sender.html"))
            self.assertIn("שידור", body)
            body = asyncio.run(run_case(["127.0.0.2"], 403, "/"))
            self.assertIn("peer_not_allowed", body)

            # Persistent CA and database survive; second server start reuses same files.
            ca_before = paths["client_ca_cert"].read_bytes()
            self.assertTrue((paths["data"] / "hub.sqlite3").is_file())
            asyncio.run(run_case(["127.0.0.1"], 200, "/"))
            self.assertEqual(paths["client_ca_cert"].read_bytes(), ca_before)


if __name__ == "__main__":
    unittest.main()
