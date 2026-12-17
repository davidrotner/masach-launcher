"""Integration tests for explicit disabled-by-default mirroring trial registration.

Runs only against isolated loopback hubs with ephemeral synthetic PKI/SQLite.
The actual Safari sender JS API is exercised through Node with realistic
synthetic browser SDP/ICE fixtures; the TV side uses the real authenticated
mTLS endpoints.  No browser capture, device, external network, JVM/Gradle,
production service, deployment, keys, commits, or delegation is used.
"""
from __future__ import annotations

import asyncio
import json
import os
import shutil
import ssl
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

import aiohttp  # noqa: E402

from hub.config import (  # noqa: E402
    DEFAULT_MIRRORING_TRIAL_SAFARI_DIR,
    HubConfig,
    load_config,
)
from hub.mirroring import (  # noqa: E402
    MIRRORING_PROTOCOL_VERSION,
    SAFARI_TRIAL_DOCUMENT,
    SAFARI_TRIAL_FILES,
    SAFARI_TRIAL_PREFIX,
    TRIAL_SENDER_CSP,
    TRIAL_SENDER_PERMISSIONS_POLICY,
    SessionState,
    WireProbe,
    decode_decision,
    decode_error,
    encode_probe,
    install_mirroring_trial,
)
from hub.mirroring.trial import _TRIAL_APP_KEY  # noqa: E402
from hub.server import HubServer  # noqa: E402
from hub.tests.support import HubEnv, free_port  # noqa: E402
from hub.tls_dev import generate_test_pki  # noqa: E402
from hub.web import SECURITY_HEADERS  # noqa: E402

SAT_DRIVER = HERE / "safari_driver.mjs"
SAFARI_SOURCE_DIR = REPO_ROOT / "scripts" / "mirroring-trial" / "safari"
NORMAL_PERMISSIONS_POLICY = "camera=(), microphone=(), geolocation=()"
APPROVAL_BODY = {
    "protocolVersion": MIRRORING_PROTOCOL_VERSION,
    "physicalRemoteConfirmed": True,
    "approvalChannel": "physical_remote_local_modal",
}


class FakeMonotonicClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


def browser_offer_sdp() -> str:
    lines = [
        "v=0",
        "o=- 4611731400430051336 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "a=extmap-allow-mixed",
        "a=msid-semantic: WMS",
        "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98",
        "c=IN IP4 0.0.0.0",
        "a=rtcp:9 IN IP4 0.0.0.0",
        "a=ice-ufrag:iosUfrag1",
        "a=ice-pwd:iosPassword0123456789abcdef",
        "a=ice-options:trickle",
        "a=fingerprint:sha-256 " + ":".join(["AB"] * 32),
        "a=setup:actpass",
        "a=mid:0",
        "a=sendonly",
        "a=rtcp-mux",
        "a=rtcp-rsize",
        "a=rtpmap:96 H264/90000",
        "a=rtcp-fb:96 nack",
        "a=rtpmap:97 H264/90000",
        "a=rtcp-fb:97 nack",
        "a=rtpmap:98 rtx/90000",
        "a=fmtp:98 apt=97",
        "a=ssrc-group:FID 123456789 987654321",
        "a=ssrc:123456789 cname:ios-test",
        "a=ssrc:123456789 msid:stream1 track1",
        "a=ssrc:987654321 cname:ios-test",
        "a=ssrc:987654321 msid:stream1 track1",
    ]
    return "\r\n".join(lines) + "\r\n"


def receiver_answer_sdp() -> str:
    lines = [
        "v=0",
        "o=- 8765432109876543210 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "a=ice-options:trickle",
        "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98",
        "c=IN IP4 0.0.0.0",
        "a=rtcp:9 IN IP4 0.0.0.0",
        "a=ice-ufrag:tvUfrag1",
        "a=ice-pwd:tvPassword0123456789abcdef",
        "a=fingerprint:sha-256 " + ":".join(["CD"] * 32),
        "a=setup:active",
        "a=mid:0",
        "a=recvonly",
        "a=rtcp-mux",
        "a=rtpmap:96 H264/90000",
        "a=rtcp-fb:96 nack",
        "a=rtpmap:97 H264/90000",
        "a=rtpmap:98 rtx/90000",
        "a=fmtp:98 apt=97",
    ]
    return "\r\n".join(lines) + "\r\n"


def candidate(line: str, mid: str | None = "0", index: int | None = 0) -> dict[str, Any]:
    return {"candidate": line, "sdpMid": mid, "sdpMLineIndex": index}


IOS_CANDIDATES = [
    candidate(
        "candidate:1 1 udp 2122260223 iphone-trial-7f3a.local 54321 "
        "typ host generation 0 ufrag iosUfrag1 network-cost 10"
    ),
    candidate(
        "candidate:2 1 udp 2122260223 192.168.1.42 54322 "
        "typ host generation 0 ufrag iosUfrag1 network-cost 10"
    ),
    candidate(
        "candidate:3 1 udp 2122260223 fd12:3456:789a::42 54323 "
        "typ host generation 0 ufrag iosUfrag1 network-cost 10"
    ),
]
TV_CANDIDATES = [
    candidate(
        "candidate:1 1 udp 2122260223 192.168.1.77 60001 "
        "typ host generation 0 ufrag tvUfrag1 network-cost 50"
    ),
    candidate(
        "candidate:2 1 udp 2122260223 android-tv-trial-2b.local 60002 "
        "typ host generation 0 ufrag tvUfrag1 network-cost 50"
    ),
]


def _decision(body: dict[str, Any]) -> dict[str, Any]:
    encoded = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    decoded = decode_decision(encoded)
    return {
        "probe_id": decoded.probe_id,
        "session_id": decoded.session_id,
        "owner_id": decoded.owner_id,
        "room_id": decoded.room_id,
        "party": decoded.party,
        "device_id": decoded.device_id,
        "state": decoded.state,
        "allowed": decoded.allowed,
        "reason": decoded.reason,
        "sequence": decoded.sequence,
        "valid_for_millis": decoded.valid_for_millis,
        "check_interval_millis": decoded.check_interval_millis,
        "freshness_was_overdue": decoded.freshness_was_overdue,
        "stop_local": decoded.stop_local,
        "clear_frame": decoded.clear_frame,
        "stop_capture": decoded.stop_capture,
        "auto_restart": decoded.auto_restart,
    }


def _error(body: dict[str, Any]) -> dict[str, Any]:
    encoded = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    decoded = decode_error(encoded)
    return {"probe_id": decoded.probe_id, "code": decoded.code}


class NodeSenderDriver:
    """Owns one Node process executing the actual Safari sender JS API."""

    def __init__(self, env: HubEnv, cookie: str) -> None:
        self.env = env
        self.cookie = cookie
        self.proc: asyncio.subprocess.Process | None = None

    async def start(self) -> None:
        node = shutil.which("node")
        if not node:
            raise unittest.SkipTest("node is required for actual sender JS API integration")
        env = dict(os.environ)
        env["NODE_EXTRA_CA_CERTS"] = str(self.env.pki["ca_cert"])
        self.proc = await asyncio.create_subprocess_exec(
            node,
            str(SAT_DRIVER),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env=env,
        )
        result = await self.call("init", base=self.env.base, cookie=self.cookie)
        self.assertEqual_true(result.get("ready") is True)

    @staticmethod
    def assertEqual_true(value: bool) -> None:
        if not value:
            raise AssertionError("node driver initialization failed")

    async def raw(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        assert self.proc is not None and self.proc.stdin is not None
        assert self.proc.stdout is not None
        payload = json.dumps(
            {"cmd": cmd, **kwargs}, ensure_ascii=False, separators=(",", ":")
        ).encode("utf-8") + b"\n"
        self.proc.stdin.write(payload)
        await self.proc.stdin.drain()
        line = await asyncio.wait_for(self.proc.stdout.readline(), timeout=10)
        if not line:
            stderr = b""
            if self.proc.stderr is not None:
                stderr = await self.proc.stderr.read()
            raise AssertionError(f"node driver closed: {stderr.decode('utf-8', 'replace')}")
        return json.loads(line.decode("utf-8"))

    async def call(self, cmd: str, **kwargs: Any) -> Any:
        reply = await self.raw(cmd, **kwargs)
        if not reply.get("ok"):
            raise AssertionError(f"node driver {cmd} failed: {reply.get('error')}")
        return reply["result"]

    async def expect_error(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        reply = await self.raw(cmd, **kwargs)
        if reply.get("ok"):
            raise AssertionError(f"node driver {cmd} unexpectedly succeeded")
        return reply["error"]

    async def reinit(self, cookie: str) -> None:
        self.cookie = cookie
        result = await self.call("init", base=self.env.base, cookie=cookie)
        if result.get("ready") is not True:
            raise AssertionError("node driver reinitialization failed")

    async def close(self) -> None:
        proc = self.proc
        self.proc = None
        if proc is None:
            return
        try:
            if proc.stdin is not None:
                proc.stdin.close()
                await proc.stdin.wait_closed()
        except Exception:
            pass
        try:
            await asyncio.wait_for(proc.wait(), timeout=5)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass
            try:
                await asyncio.wait_for(proc.wait(), timeout=2)
            except Exception:
                pass


class TrialDisabledByDefaultTest(unittest.IsolatedAsyncioTestCase):
    async def test_default_hub_has_no_trial_routes_or_static_files_and_normal_headers(self) -> None:
        env = HubEnv()
        self.assertFalse(env.config.mirroring_trial_enabled)
        await env.start()
        try:
            tv = await env.enroll_tv("סלון")
            owner = await env.pair_browser(tv, "room_owner")
            for path in (
                "/mirroring-trial/safari/sender.html",
                "/mirroring-trial/safari/sender.mjs",
                "/mirroring-trial/safari/sender-api.mjs",
                "/mirroring-trial/safari/sender-core.mjs",
                "/mirroring-trial/safari/core.mjs",
                "/mirroring-trial/safari/styles.css",
                "/mirroring-trial/safari/",
                "/mirroring-trial/safari",
                "/mirroring-trial/",
                "/scripts/mirroring-trial/safari/sender.html",
            ):
                status, body, headers, _ = await env.request("GET", path)
                self.assertEqual(status, 404, (path, body))
                self.assertEqual(body["error"]["code"], "not_found")
                self.assertNotIn("sender", json.dumps(body, ensure_ascii=False))
                self.assertEqual(headers.get("Cache-Control"), "no-store")
                self.assertEqual(
                    headers.get("Permissions-Policy"), NORMAL_PERMISSIONS_POLICY
                )
                self.assertNotIn("display-capture", headers.get("Permissions-Policy", ""))
            status, body, _, _ = await env.request(
                "POST",
                f"/v1/devices/{tv['device_id']}/mirroring/sessions",
                cookie=owner["cookie"],
                origin=env.config.public_origin,
                csrf=owner["csrf"],
                json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
            )
            self.assertEqual(status, 404, body)
            self.assertNotIn(_TRIAL_APP_KEY, env.server.network_app)
            status, body, headers, _ = await env.request("GET", "/")
            self.assertEqual(status, 200)
            self.assertIn("synthetic ui", body)
            self.assertNotIn("data-mirroring", body)
            self.assertEqual(
                headers.get("Permissions-Policy"), NORMAL_PERMISSIONS_POLICY
            )
            self.assertEqual(
                headers.get("Content-Security-Policy"),
                SECURITY_HEADERS["Content-Security-Policy"],
            )
        finally:
            await env.stop()

    def test_load_config_defaults_disabled_and_parses_explicit_opt_in(self) -> None:
        with tempfile.TemporaryDirectory(prefix="masach-trial-config-") as tmp:
            root = Path(tmp)
            cfg_path = root / "config.json"
            base = {
                "public_origin": "https://hub.example.invalid",
                "bind_hosts": ["192.168.1.10"],
                "bind_port": 4711,
                "data_dir": str(root / "data"),
            }
            cfg_path.write_text(json.dumps(base), encoding="utf-8")
            config = load_config(cfg_path)
            self.assertFalse(config.mirroring_trial_enabled)
            self.assertEqual(
                config.mirroring_trial_safari_dir,
                DEFAULT_MIRRORING_TRIAL_SAFARI_DIR,
            )
            cfg_path.write_text(
                json.dumps(
                    {
                        **base,
                        "mirroring_trial_enabled": True,
                        "mirroring_trial_safari_dir": "safari-copy",
                    }
                ),
                encoding="utf-8",
            )
            enabled = load_config(cfg_path)
            self.assertTrue(enabled.mirroring_trial_enabled)
            self.assertEqual(
                enabled.mirroring_trial_safari_dir,
                (root / "safari-copy").resolve(),
            )
            cfg_path.write_text(
                json.dumps({**base, "mirroring_trial_enabled": "yes"}),
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                load_config(cfg_path)


class TrialStaticServingTest(unittest.IsolatedAsyncioTestCase):
    async def _install(self, env: HubEnv, *, safari_dir: Path | None = None) -> None:
        install_mirroring_trial(
            env.server.network_app,
            env.server.hub,
            env.server.config,
            clock=FakeMonotonicClock(),
            monitor_interval_seconds=0.01,
            safari_dir=safari_dir,
        )

    async def test_only_allowlisted_safari_files_served_with_narrow_headers(self) -> None:
        env = HubEnv()
        await self._install(env)
        await env.start()
        try:
            for name, expected_ct in SAFARI_TRIAL_FILES.items():
                expected_body = (SAFARI_SOURCE_DIR / name).read_text(encoding="utf-8")
                status, body, headers, _ = await env.request(
                    "GET", SAFARI_TRIAL_PREFIX + name
                )
                self.assertEqual(status, 200, (name, body))
                self.assertEqual(body, expected_body, name)
                self.assertEqual(headers.get("Content-Type"), expected_ct, name)
                self.assertEqual(headers.get("Cache-Control"), "no-store", name)
                self.assertEqual(headers.get("Strict-Transport-Security"), "max-age=31536000")
                self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")
                self.assertEqual(headers.get("Referrer-Policy"), "no-referrer")
                self.assertEqual(headers.get("X-Frame-Options"), "DENY")
                self.assertNotIn("Access-Control-Allow-Origin", headers)
                if name == SAFARI_TRIAL_DOCUMENT:
                    self.assertEqual(
                        headers.get("Permissions-Policy"),
                        TRIAL_SENDER_PERMISSIONS_POLICY,
                    )
                    self.assertIn("display-capture=(self)", headers["Permissions-Policy"])
                    self.assertIn("camera=()", headers["Permissions-Policy"])
                    self.assertIn("microphone=()", headers["Permissions-Policy"])
                    self.assertEqual(
                        headers.get("Content-Security-Policy"), TRIAL_SENDER_CSP
                    )
                    for directive in (
                        "default-src 'self'",
                        "script-src 'self'",
                        "style-src 'self'",
                        "connect-src 'self'",
                        "media-src 'self' blob:",
                        "object-src 'none'",
                        "base-uri 'none'",
                        "frame-ancestors 'none'",
                        "form-action 'none'",
                    ):
                        self.assertIn(directive, headers["Content-Security-Policy"])
                else:
                    self.assertEqual(
                        headers.get("Permissions-Policy"),
                        NORMAL_PERMISSIONS_POLICY,
                    )
                    self.assertEqual(
                        headers.get("Content-Security-Policy"),
                        SECURITY_HEADERS["Content-Security-Policy"],
                    )
            status, body, headers, _ = await env.request(
                "HEAD", SAFARI_TRIAL_PREFIX + SAFARI_TRIAL_DOCUMENT
            )
            self.assertEqual(status, 200)
            self.assertIn(body, (None, ""))
            self.assertEqual(
                headers.get("Content-Length"),
                str((SAFARI_SOURCE_DIR / SAFARI_TRIAL_DOCUMENT).stat().st_size),
            )
            self.assertIn("display-capture=(self)", headers.get("Permissions-Policy", ""))

            denied = (
                "index.html",
                "main.mjs",
                "README.md",
                "tests/sender.test.mjs",
                "tests/core.test.mjs",
                "",
                "sender.html/extra",
                ".hidden",
                "%2e%2e/README.md",
                "sender-api.mjs.map",
            )
            for rel in denied:
                status, body, _, _ = await env.request("GET", SAFARI_TRIAL_PREFIX + rel)
                self.assertEqual(status, 404, (rel, body))
                self.assertEqual(body["error"]["code"], "not_found")
            for path in (
                "/mirroring-trial",
                "/mirroring-trial/",
                "/mirroring-trial/safari",
                "/scripts/mirroring-trial/safari/sender.html",
                "/scripts/mirroring-trial/safari/tests/sender.test.mjs",
                "/docs/spec/MIRRORING-TRIAL.md",
                "/hub/mirroring/README.md",
                "/integration/mirroring-30/test_mirroring_30.py",
                "/trial/mirror-receiver/build.gradle.kts",
                "/safari/sender.html",
            ):
                status, body, _, _ = await env.request("GET", path)
                self.assertEqual(status, 404, (path, body))
                self.assertEqual(body["error"]["code"], "not_found")
            status, body, _, _ = await env.request(
                "POST", SAFARI_TRIAL_PREFIX + SAFARI_TRIAL_DOCUMENT, json_body={"x": 1}
            )
            self.assertIn(status, (404, 405), body)
            self.assertNotIn("synthetic", json.dumps(body, ensure_ascii=False))
            # Normal hub pages keep their original security policy.
            status, _, headers, _ = await env.request("GET", "/")
            self.assertEqual(status, 200)
            self.assertEqual(headers.get("Permissions-Policy"), NORMAL_PERMISSIONS_POLICY)
            self.assertEqual(
                headers.get("Content-Security-Policy"),
                SECURITY_HEADERS["Content-Security-Policy"],
            )
        finally:
            await env.stop()

    async def test_extra_files_directories_and_symlinks_are_not_exposed(self) -> None:
        with tempfile.TemporaryDirectory(prefix="masach-trial-files-") as tmp:
            root = Path(tmp)
            safari = root / "safari"
            safari.mkdir()
            for name in SAFARI_TRIAL_FILES:
                if name == "styles.css":
                    continue
                shutil.copyfile(SAFARI_SOURCE_DIR / name, safari / name)
            outside = root / "outside-secret.txt"
            outside.write_text("SECRET OUTSIDE", encoding="utf-8")
            os.symlink(str(outside), str(safari / "styles.css"))
            (safari / "sender.html.bak").write_text("SECRET BAK", encoding="utf-8")
            (safari / "README.md").write_text("SECRET README", encoding="utf-8")
            (safari / "tests").mkdir()
            (safari / "tests" / "sender.test.mjs").write_text(
                "SECRET TEST", encoding="utf-8"
            )
            env = HubEnv()
            await self._install(env, safari_dir=safari)
            await env.start()
            try:
                status, body, _, _ = await env.request(
                    "GET", SAFARI_TRIAL_PREFIX + "sender.html"
                )
                self.assertEqual(status, 200)
                self.assertIn("sender.mjs", body)
                for rel in (
                    "styles.css",
                    "README.md",
                    "sender.html.bak",
                    "tests/sender.test.mjs",
                    "tests/",
                ):
                    status, body, _, _ = await env.request(
                        "GET", SAFARI_TRIAL_PREFIX + rel
                    )
                    self.assertEqual(status, 404, (rel, body))
                    self.assertNotIn("SECRET", json.dumps(body, ensure_ascii=False))
                self.assertEqual(outside.read_text(encoding="utf-8"), "SECRET OUTSIDE")
            finally:
                await env.stop()

    async def test_installer_rejects_double_install_and_config_flag_registers_on_real_hub(self) -> None:
        with tempfile.TemporaryDirectory(prefix="masach-trial-enabled-") as tmp:
            root = Path(tmp)
            pki = generate_test_pki(root / "pki")
            port = free_port()
            remote = root / "remote"
            remote.mkdir()
            (remote / "index.html").write_text(
                "<!doctype html><title>index</title><body><p>normal</p></body>", encoding="utf-8"
            )
            config = HubConfig(
                public_origin=f"https://localhost:{port}",
                bind_hosts=("127.0.0.1",),
                bind_port=port,
                data_dir=root / "data",
                remote_dir=remote,
                tls_cert=pki["server_cert"],
                tls_key=pki["server_key"],
                client_ca_cert=pki["ca_cert"],
                client_ca_key=pki["ca_key"],
                mirroring_trial_enabled=True,
            )
            server = HubServer(config)
            self.assertIn(_TRIAL_APP_KEY, server.network_app)
            with self.assertRaises(RuntimeError):
                install_mirroring_trial(server.network_app, server.hub, config)
            await server.start()
            try:
                ssl_ctx = ssl.create_default_context(cafile=str(pki["ca_cert"]))
                async with aiohttp.ClientSession() as http:
                    async with http.get(f"https://localhost:{port}/", ssl=ssl_ctx) as resp:
                        self.assertIn('<body data-mirroring="enabled">', await resp.text())
                    async with http.get(
                        f"https://localhost:{port}"
                        + SAFARI_TRIAL_PREFIX
                        + SAFARI_TRIAL_DOCUMENT,
                        ssl=ssl_ctx,
                    ) as resp:
                        self.assertEqual(resp.status, 200)
                        self.assertIn("display-capture=(self)", resp.headers["Permissions-Policy"])
                        self.assertIn("media-src 'self' blob:", resp.headers["Content-Security-Policy"])
                        text = await resp.text()
                        self.assertIn("sender.mjs", text)
                    async with http.get(
                        f"https://localhost:{port}{SAFARI_TRIAL_PREFIX}README.md",
                        ssl=ssl_ctx,
                    ) as resp:
                        self.assertEqual(resp.status, 404)
                    async with http.post(
                        f"https://localhost:{port}/v1/devices/dev_missing/mirroring/sessions",
                        ssl=ssl_ctx,
                        json={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
                    ) as resp:
                        self.assertEqual(resp.status, 401)
                        body = await resp.json()
                        self.assertEqual(body["error"]["code"], "unauthenticated")
            finally:
                await server.stop()


class TrialHubIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        self.clock = FakeMonotonicClock()
        self.service = install_mirroring_trial(
            self.env.server.network_app,
            self.env.server.hub,
            self.env.server.config,
            clock=self.clock,
            monitor_interval_seconds=0.01,
        )
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.family = await self.env.pair_browser(self.tv, "family_remote")
        self.guest = await self.env.pair_browser(self.tv, "guest_share")
        self.node = NodeSenderDriver(self.env, self.owner["cookie"])
        await self.node.start()

    async def asyncTearDown(self) -> None:
        await self.node.close()
        await self.env.stop()

    async def _tv_request(
        self,
        method: str,
        path: str,
        *,
        json_body: dict[str, Any] | None = None,
        raw_data: bytes | None = None,
        content_type: str | None = None,
        ssl_ctx: ssl.SSLContext | None = None,
    ) -> tuple[int, Any, dict[str, str], list[str]]:
        return await self.env.request(
            method,
            path,
            ssl_ctx=ssl_ctx if ssl_ctx is not None else self.tv["ssl"],
            json_body=json_body,
            raw_data=raw_data,
            content_type=content_type,
        )

    async def _tv_approve(self, session_id: str) -> tuple[int, Any]:
        status, body, _, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/approve",
            json_body=APPROVAL_BODY,
        )
        return status, body

    async def _start_active(self) -> tuple[dict[str, Any], dict[str, Any]]:
        did = self.tv["device_id"]
        created = await self.node.call("create", deviceId=did)
        sid = created["sessionId"]
        status, approved = await self._tv_approve(sid)
        self.assertEqual(status, 200, approved)
        waiting = await self.node.call("status", deviceId=did, sessionId=sid)
        self.assertTrue(waiting["tvPhysicalApproved"])
        self.assertFalse(waiting["iosConsentGranted"])
        self.assertFalse(waiting["canStart"])
        self.assertTrue((await self.node.call("validateSession", payload=waiting))["ok"])
        consented = await self.node.call("consent", deviceId=did, sessionId=sid)
        self.assertTrue(consented["iosConsentGranted"])
        self.assertTrue(consented["canStart"])
        self.assertEqual(consented["state"], "ready")
        self.assertTrue((await self.node.call("validateSession", payload=consented))["ok"])
        started = await self.node.call("start", deviceId=did, sessionId=sid)
        self.assertEqual(started["state"], "active")
        self.assertTrue(started["mediaAllowed"])
        self.assertFalse(started["stopRequired"])
        self.assertTrue(
            (
                await self.node.call(
                    "validateSession", payload=started, options={"expectActive": True}
                )
            )["ok"]
        )
        return created, started

    async def _post_offer(self, session_id: str) -> dict[str, Any]:
        return await self.node.call(
            "offer",
            deviceId=self.tv["device_id"],
            sessionId=session_id,
            sdp=browser_offer_sdp(),
        )

    async def _wait_stopped(self, session_id: str) -> Any:
        for _ in range(200):
            try:
                snapshot = self.service.coordinator.get_session(
                    session_id=session_id,
                    owner_id=f"owner:{self.tv['room_id']}",
                    room_id=self.tv["room_id"],
                )
            except Exception:
                await asyncio.sleep(0.01)
                continue
            if snapshot.state is SessionState.STOPPED:
                return snapshot
            await asyncio.sleep(0.01)
        self.fail("session did not stop")

    async def test_actual_sender_api_node_driver_mtls_tv_signaling_probes_and_stop(self) -> None:
        env = self.env
        did = self.tv["device_id"]
        # Authorization boundaries remain enforced on the installed real hub.
        status, body, _, _ = await env.request(
            "POST",
            f"/v1/devices/{did}/mirroring/sessions",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 401, body)
        for who in (self.family, self.guest):
            status, body, _, _ = await env.request(
                "POST",
                f"/v1/devices/{did}/mirroring/sessions",
                cookie=who["cookie"],
                origin=env.config.public_origin,
                csrf=who["csrf"],
                json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
            )
            self.assertEqual(status, 403, body)
        status, body, _, _ = await env.request("GET", "/v1/tv/mirroring/sessions")
        self.assertEqual(status, 401, body)

        auth = await self.node.call("auth")
        self.assertEqual(auth["session"]["csrfToken"], self.owner["csrf"])
        self.assertEqual(
            auth["rooms"],
            [
                {
                    "deviceId": did,
                    "roomId": self.tv["room_id"],
                    "roomName": "סלון",
                }
            ],
        )
        invalid = await self.node.call("invalidPath")
        self.assertTrue(invalid["rejected"])
        self.assertEqual(invalid["code"], "invalid_id")

        created = await self.node.call("create", deviceId=did)
        self.assertEqual(created["state"], "pending_approval")
        self.assertEqual(created["identity"]["party"], "ios")
        self.assertFalse(created["mediaAllowed"])
        self.assertTrue(created["stopRequired"])
        self.assertFalse(created["autoRestart"])
        sid = created["sessionId"]
        identity = created["identity"]
        checked = await self.node.call("validateSession", payload=created)
        self.assertTrue(checked["ok"], checked)

        # Simulated authenticated mTLS TV sees only its bound session.
        status, tv_list, _, _ = await self._tv_request(
            "GET", "/v1/tv/mirroring/sessions"
        )
        self.assertEqual(status, 200, tv_list)
        self.assertEqual(tv_list["protocolVersion"], MIRRORING_PROTOCOL_VERSION)
        self.assertEqual(len(tv_list["sessions"]), 1)
        tv_status = tv_list["sessions"][0]
        self.assertEqual(tv_status["sessionId"], sid)
        self.assertEqual(tv_status["identity"]["party"], "tv")
        self.assertEqual(tv_status["identity"]["deviceId"], did)
        self.assertEqual(
            set(tv_status),
            {
                "protocolVersion",
                "sessionId",
                "state",
                "tvPhysicalApproved",
                "iosConsentGranted",
                "canStart",
                "mediaAllowed",
                "stopRequired",
                "clearFrame",
                "stopCapture",
                "autoRestart",
                "stopReason",
                "tvDeviceId",
                "constraints",
                "identity",
            },
        )
        self.assertEqual(
            set(tv_status["identity"]),
            {"sessionId", "ownerId", "roomId", "party", "deviceId"},
        )

        # Pending session cannot expose or accept signaling; phone cannot approve TV.
        error = await self.node.expect_error("signaling", deviceId=did, sessionId=sid)
        self.assertEqual(error["status"], 409)
        self.assertEqual(error["code"], "conflict")
        error = await self.node.expect_error(
            "offer", deviceId=did, sessionId=sid, sdp=browser_offer_sdp()
        )
        self.assertEqual(error["status"], 409)
        status, body, _, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/signaling/answer",
            json_body={
                "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                "type": "answer",
                "sdp": receiver_answer_sdp(),
            },
        )
        self.assertEqual(status, 409, body)
        status, body, _, _ = await env.request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/approve",
            cookie=self.owner["cookie"],
            origin=env.config.public_origin,
            csrf=self.owner["csrf"],
            json_body=APPROVAL_BODY,
        )
        self.assertEqual(status, 401, body)

        # Physical TV approval is mTLS-only; sender sees tvPhysicalApproved then
        # records explicit consent and explicit start.
        status, approved = await self._tv_approve(sid)
        self.assertEqual(status, 200, approved)
        self.assertTrue(approved["tvPhysicalApproved"])
        self.assertFalse(approved["iosConsentGranted"])
        self.assertFalse(approved["canStart"])
        self.assertFalse(approved["mediaAllowed"])
        waiting = await self.node.call("status", deviceId=did, sessionId=sid)
        self.assertTrue(waiting["tvPhysicalApproved"])
        self.assertFalse(waiting["iosConsentGranted"])
        self.assertTrue((await self.node.call("validateSession", payload=waiting))["ok"])
        consented = await self.node.call("consent", deviceId=did, sessionId=sid)
        self.assertTrue(consented["canStart"])
        self.assertEqual(consented["state"], "ready")
        started = await self.node.call("start", deviceId=did, sessionId=sid)
        self.assertEqual(started["state"], "active")
        self.assertTrue(started["mediaAllowed"])
        self.assertFalse(started["stopRequired"])
        self.assertFalse(started["clearFrame"])
        self.assertFalse(started["stopCapture"])
        self.assertFalse(started["autoRestart"])
        self.assertTrue(
            (
                await self.node.call(
                    "validateSession", payload=started, options={"expectActive": True}
                )
            )["ok"]
        )

        # Actual sender-api posts a realistic browser offer (sender-core validated).
        offer_sdp = browser_offer_sdp()
        snapshot = await self.node.call(
            "offer", deviceId=did, sessionId=sid, sdp=offer_sdp
        )
        self.assertEqual(snapshot["protocolVersion"], MIRRORING_PROTOCOL_VERSION)
        self.assertEqual(snapshot["offer"], offer_sdp)
        self.assertIsNone(snapshot["answer"])
        self.assertEqual(snapshot["revision"], 1)
        self.assertEqual(snapshot["iceCandidates"], {"ios": [], "tv": []})
        error = await self.node.expect_error(
            "offer", deviceId=did, sessionId=sid, sdp=offer_sdp
        )
        self.assertEqual(error["status"], 409)
        self.assertEqual(error["code"], "conflict")

        for index, item in enumerate(IOS_CANDIDATES):
            snapshot = await self.node.call(
                "candidate", deviceId=did, sessionId=sid, candidate=item
            )
            self.assertEqual(len(snapshot["iceCandidates"]["ios"]), index + 1)
            self.assertEqual(snapshot["revision"], 2 + index)
            self.assertEqual(snapshot["iceCandidates"]["ios"][-1]["candidate"], item["candidate"])
        dup = await self.node.call(
            "candidate", deviceId=did, sessionId=sid, candidate=IOS_CANDIDATES[0]
        )
        self.assertEqual(dup["revision"], snapshot["revision"])
        self.assertEqual(len(dup["iceCandidates"]["ios"]), len(IOS_CANDIDATES))

        # TV mTLS reads the bound signaling snapshot and posts a video-only answer.
        status, tv_view, tv_headers, _ = await self._tv_request(
            "GET", f"/v1/tv/mirroring/sessions/{sid}/signaling"
        )
        self.assertEqual(status, 200, tv_view)
        self.assertEqual(tv_headers.get("Cache-Control"), "no-store")
        self.assertEqual(tv_view["offer"], offer_sdp)
        self.assertIsNone(tv_view["answer"])
        self.assertEqual(
            [item["candidate"] for item in tv_view["iceCandidates"]["ios"]],
            [item["candidate"] for item in IOS_CANDIDATES],
        )
        answer_sdp = receiver_answer_sdp()
        status, answer_snapshot, _, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/signaling/answer",
            json_body={
                "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                "type": "answer",
                "sdp": answer_sdp,
            },
        )
        self.assertEqual(status, 200, answer_snapshot)
        self.assertEqual(answer_snapshot["answer"], answer_sdp)
        for index, item in enumerate(TV_CANDIDATES):
            status, answer_snapshot, _, _ = await self._tv_request(
                "POST",
                f"/v1/tv/mirroring/sessions/{sid}/signaling/candidates",
                json_body={
                    "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                    "candidate": item,
                },
            )
            self.assertEqual(status, 200, answer_snapshot)
            self.assertEqual(len(answer_snapshot["iceCandidates"]["tv"]), index + 1)

        sender_snapshot = await self.node.call(
            "signaling", deviceId=did, sessionId=sid
        )
        validated_sig = await self.node.call(
            "validateSignaling", snapshot=sender_snapshot
        )
        self.assertTrue(validated_sig["ok"], validated_sig)
        self.assertEqual(sender_snapshot["answer"], answer_sdp)
        self.assertEqual(
            [item["candidate"] for item in sender_snapshot["iceCandidates"]["tv"]],
            [item["candidate"] for item in TV_CANDIDATES],
        )
        answer_check = await self.node.call(
            "validateSdp", sdp=answer_sdp, kind="answer"
        )
        self.assertTrue(answer_check["ok"], answer_check)

        # Phone probe built and accepted by sender-core's actual guard, then TV
        # probe built by the shared wire adapter.
        guard_probe = await self.node.call(
            "guardProbe",
            deviceId=did,
            sessionId=sid,
            identity=identity,
            probeId="ios-1",
        )
        self.assertTrue(guard_probe["accepted"])
        self.assertEqual(guard_probe["state"], "active")
        self.assertEqual(guard_probe["sequence"], 1)
        phone_decision_body = guard_probe["response"]
        phone_decision = _decision(phone_decision_body)
        self.assertTrue(phone_decision["allowed"])
        self.assertEqual(phone_decision["probe_id"], "ios-1")
        self.assertEqual(phone_decision["party"], "ios")
        self.assertEqual(phone_decision["device_id"], identity["deviceId"])
        self.assertEqual(phone_decision["sequence"], 1)
        self.assertEqual(phone_decision["valid_for_millis"], 5000)
        self.assertEqual(phone_decision["check_interval_millis"], 1000)
        self.assertFalse(phone_decision["auto_restart"])
        replay_body = await self.node.call(
            "probe",
            deviceId=did,
            sessionId=sid,
            identity=identity,
            sequence=1,
            probeId="ios-replay",
        )
        self.assertEqual(
            _error(replay_body), {"probe_id": "ios-replay", "code": "denied"}
        )
        phone_decision_2 = _decision(
            await self.node.call(
                "probe",
                deviceId=did,
                sessionId=sid,
                identity=identity,
                sequence=2,
                probeId="ios-2",
            )
        )
        self.assertTrue(phone_decision_2["allowed"])
        self.assertEqual(phone_decision_2["sequence"], 2)

        tv_identity = tv_status["identity"]
        tv_frame = encode_probe(
            WireProbe(
                probe_id="tv-1",
                session_id=sid,
                owner_id=tv_identity["ownerId"],
                room_id=tv_identity["roomId"],
                party="tv",
                device_id=did,
                sequence=1,
            )
        )
        status, tv_decision_body, headers, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/probe",
            raw_data=tv_frame,
            content_type="application/json",
        )
        self.assertEqual(status, 200, tv_decision_body)
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        tv_decision = _decision(tv_decision_body)
        self.assertTrue(tv_decision["allowed"])
        self.assertEqual(tv_decision["party"], "tv")
        self.assertEqual(tv_decision["device_id"], did)
        self.assertEqual(tv_decision["sequence"], 1)
        status, replay_tv_body, _, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/probe",
            raw_data=tv_frame,
            content_type="application/json",
        )
        self.assertEqual(status, 200)
        self.assertEqual(
            _error(replay_tv_body), {"probe_id": "tv-1", "code": "denied"}
        )
        tv_frame_2 = encode_probe(
            WireProbe(
                probe_id="tv-2",
                session_id=sid,
                owner_id=tv_identity["ownerId"],
                room_id=tv_identity["roomId"],
                party="tv",
                device_id=did,
                sequence=2,
            )
        )
        status, tv_decision_2_body, _, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/probe",
            raw_data=tv_frame_2,
            content_type="application/json",
        )
        self.assertEqual(status, 200)
        self.assertTrue(_decision(tv_decision_2_body)["allowed"])

        # Phone stop through actual sender API clears signaling and is terminal.
        stopped = await self.node.call("stop", deviceId=did, sessionId=sid)
        self.assertEqual(stopped["state"], "stopped")
        self.assertEqual(stopped["stopReason"], "stopped_by_ios")
        self.assertTrue(stopped["stopRequired"])
        self.assertTrue(stopped["clearFrame"])
        self.assertTrue(stopped["stopCapture"])
        self.assertFalse(stopped["autoRestart"])
        self.assertTrue((await self.node.call("validateSession", payload=stopped))["ok"])
        self.assertIsNone(self.service.signaling.snapshot(sid))
        self.assertEqual(self.service.signaling.session_count(), 0)
        error = await self.node.expect_error("signaling", deviceId=did, sessionId=sid)
        self.assertEqual(error["status"], 409)
        status, body, _, _ = await self._tv_request(
            "GET", f"/v1/tv/mirroring/sessions/{sid}/signaling"
        )
        self.assertEqual(status, 409, body)
        error = await self.node.expect_error("start", deviceId=did, sessionId=sid)
        self.assertEqual(error["status"], 409)
        status, tv_final, _, _ = await self._tv_request(
            "GET", f"/v1/tv/mirroring/sessions/{sid}"
        )
        self.assertEqual(status, 200, tv_final)
        self.assertEqual(tv_final["state"], "stopped")
        self.assertEqual(tv_final["stopReason"], "stopped_by_ios")

    async def test_expiry_logout_grant_revoke_and_tv_teardown_cleanup(self) -> None:
        env = self.env
        did = self.tv["device_id"]
        await self.node.call("auth")

        # Authorization timeout/expiry clears signaling and stops terminal.
        created, started = await self._start_active()
        sid = created["sessionId"]
        await self._post_offer(sid)
        self.assertIsNotNone(self.service.signaling.snapshot(sid))
        self.clock.advance(5.1)
        expired = await self.node.call("status", deviceId=did, sessionId=sid)
        self.assertEqual(expired["state"], "stopped")
        self.assertEqual(expired["stopReason"], "authorization_timeout")
        self.assertTrue(expired["stopRequired"])
        self.assertTrue(expired["clearFrame"])
        self.assertTrue(expired["stopCapture"])
        self.assertFalse(expired["autoRestart"])
        self.assertTrue((await self.node.call("validateSession", payload=expired))["ok"])
        self.assertIsNone(self.service.signaling.snapshot(sid))
        self.assertEqual(self.service.signaling.session_count(), 0)
        error = await self.node.expect_error("signaling", deviceId=did, sessionId=sid)
        self.assertEqual(error["status"], 409)
        status, body, _, _ = await self._tv_request(
            "GET", f"/v1/tv/mirroring/sessions/{sid}/signaling"
        )
        self.assertEqual(status, 409, body)

        # Browser logout revokes the bound owner session and clears signaling.
        created, _ = await self._start_active()
        sid = created["sessionId"]
        await self._post_offer(sid)
        self.assertIsNotNone(self.service.signaling.snapshot(sid))
        status, body, _, _ = await env.request(
            "DELETE",
            "/v1/session",
            cookie=self.owner["cookie"],
            origin=env.config.public_origin,
            csrf=self.owner["csrf"],
        )
        self.assertEqual(status, 200, body)
        snap = await self._wait_stopped(sid)
        self.assertEqual(snap.stop_reason.value, "authorization_revoked")
        for _ in range(200):
            if self.service.signaling.snapshot(sid) is None:
                break
            await asyncio.sleep(0.01)
        self.assertIsNone(self.service.signaling.snapshot(sid))
        error = await self.node.expect_error("status", deviceId=did, sessionId=sid)
        self.assertIn(error["status"], (401, 403, 404))
        status, tv_view, _, _ = await self._tv_request(
            "GET", f"/v1/tv/mirroring/sessions/{sid}"
        )
        self.assertEqual(status, 200, tv_view)
        self.assertEqual(tv_view["state"], "stopped")
        self.assertEqual(tv_view["stopReason"], "authorization_revoked")

        # Grant revocation similarly stops and clears the active session.
        owner2 = await env.pair_browser(self.tv, "room_owner")
        await self.node.reinit(owner2["cookie"])
        auth2 = await self.node.call("auth")
        self.assertEqual(auth2["rooms"][0]["deviceId"], did)
        created, _ = await self._start_active()
        sid = created["sessionId"]
        await self._post_offer(sid)
        self.assertIsNotNone(self.service.signaling.snapshot(sid))
        status, body, _, _ = await self._tv_request(
            "DELETE",
            f"/v1/devices/{did}/grants/{owner2['grant']['grantId']}",
        )
        self.assertEqual(status, 200, body)
        snap = await self._wait_stopped(sid)
        self.assertEqual(snap.stop_reason.value, "authorization_revoked")
        for _ in range(200):
            if self.service.signaling.snapshot(sid) is None:
                break
            await asyncio.sleep(0.01)
        self.assertIsNone(self.service.signaling.snapshot(sid))
        error = await self.node.expect_error("status", deviceId=did, sessionId=sid)
        self.assertIn(error["status"], (401, 403, 404))

        # TV-side lock teardown clears signaling and cannot auto-restart.
        owner3 = await env.pair_browser(self.tv, "room_owner")
        await self.node.reinit(owner3["cookie"])
        await self.node.call("auth")
        created, _ = await self._start_active()
        sid = created["sessionId"]
        await self._post_offer(sid)
        status, locked, _, _ = await self._tv_request(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/lock",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 200, locked)
        self.assertEqual(locked["state"], "stopped")
        self.assertEqual(locked["stopReason"], "device_locked")
        self.assertIsNone(self.service.signaling.snapshot(sid))
        error = await self.node.expect_error("signaling", deviceId=did, sessionId=sid)
        self.assertEqual(error["status"], 409)
        error = await self.node.expect_error("start", deviceId=did, sessionId=sid)
        self.assertEqual(error["status"], 409)
        final = await self.node.call("status", deviceId=did, sessionId=sid)
        self.assertEqual(final["state"], "stopped")
        self.assertEqual(final["stopReason"], "device_locked")
        self.assertTrue((await self.node.call("validateSession", payload=final))["ok"])


if __name__ == "__main__":
    unittest.main()
