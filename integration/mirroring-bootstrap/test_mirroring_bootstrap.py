"""Isolated end-to-end harness for the newest trial mirror receiver bootstrap.

Runs the actual trial/mirror-receiver Kotlin sources (bootstrap, owner-phone
pairing controller, TrialHubClient, AndroidTrialHubTransport) on a targeted JVM
driver against a real hub on an isolated loopback HTTPS listener with ephemeral
synthetic PKI/SQLite, plus the actual unmodified Safari sender JS API via Node.

Only hardware/keystore are faked and only ephemeral local trust is injected via
the existing internal test seams / constructor seams. No production trust,
production app code, Gradle, browser, device, external network, persistent
service, real secret, commit, or delegation is used.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import os
import shutil
import socket
import ssl
import stat
import subprocess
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
from aiohttp.abc import AbstractResolver  # noqa: E402
from cryptography.hazmat.primitives import hashes, serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec, utils as ec_utils  # noqa: E402

from hub.config import HubConfig  # noqa: E402
from hub.crypto import b64url_encode, pairing_transcript  # noqa: E402
from hub.mirroring.trial import install_mirroring_trial  # noqa: E402
from hub.server import HubServer  # noqa: E402
from hub.tls_dev import generate_test_pki  # noqa: E402

HOSTNAME = "hub.masach.test"
WRONG_HOSTNAME = "wrong.masach.test"
WRONG_CA_HOSTNAME = "wrongca.masach.test"
COOKIE_NAME = "__Host-masach_session"
NODE_DRIVER = HERE / "node_safari_driver.mjs"
KOTLIN_DRIVER = HERE / "android" / "TrialBootstrapIntegrationDriver.kt"
JAVA_HOME = Path(os.environ.get(
    "MASACH_BOOTSTRAP_JAVA_HOME",
    "/tmp/opencode/jdk21/usr/lib/jvm/java-21-openjdk-amd64",
))
ANDROID_SDK = Path(os.environ.get("ANDROID_SDK_ROOT", "/home/david/Android/Sdk"))
ANDROID_JAR = ANDROID_SDK / "platforms" / "android-34" / "android.jar"

KOTLIN_SOURCES = [
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/AndroidPairingKeyStore.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/HubLanRoute.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingCrypto.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingErrors.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingIdentity.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingJson.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingModels.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingTransport.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/PairingValidation.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/TvPairingClient.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/TvPairingSessions.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing/TvPairingStorage.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringModels.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringReceiverGuard.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringReceiverController.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringWire.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/SignalingPolicy.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/TrialHubClient.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/AndroidTrialHubTransport.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/TrialLanRoute.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/TrialOkHttpRouting.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/TrialBootstrap.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/TrialOwnerPairing.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/PhysicalApprovalPolicy.kt",
    REPO_ROOT / "trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/WireDecisionMapper.kt",
    HERE / "android" / "HarnessBuildConfig.kt",
    HERE / "android" / "AppHarnessBuildConfig.kt",
    KOTLIN_DRIVER,
]

_KOTLIN_CACHE: dict[str, Any] | None = None


class FakeMonotonicClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


class StaticResolver(AbstractResolver):
    def __init__(self, mapping: dict[str, str]) -> None:
        self.mapping = mapping

    async def resolve(self, host: str, port: int = 0, family: int = socket.AF_INET) -> list[dict[str, Any]]:
        if host not in self.mapping:
            raise OSError(f"unmapped_host:{host}")
        return [{
            "family": socket.AF_INET,
            "type": socket.SOCK_STREAM,
            "proto": 0,
            "flags": socket.AI_NUMERICHOST,
            "hostname": host,
            "host": self.mapping[host],
            "port": port,
            "socktype": socket.SOCK_STREAM,
        }]

    async def close(self) -> None:
        return None


def free_port() -> int:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def gen_browser_key() -> tuple[ec.EllipticCurvePrivateKey, dict[str, str]]:
    key = ec.generate_private_key(ec.SECP256R1())
    nums = key.public_key().public_numbers()
    jwk = {
        "kty": "EC",
        "crv": "P-256",
        "x": b64url_encode(nums.x.to_bytes(32, "big")),
        "y": b64url_encode(nums.y.to_bytes(32, "big")),
    }
    return key, jwk


def sign_proof(key: ec.EllipticCurvePrivateKey, message: bytes) -> dict[str, str]:
    der = key.sign(message, ec.ECDSA(hashes.SHA256()))
    r, s = ec_utils.decode_dss_signature(der)
    return {"alg": "ES256", "signature": b64url_encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))}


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
        "typ host generation 0 ufrag iosUfrag1 network-cost 10",
        mid="0",
        index=None,
    ),
]
TV_CANDIDATES = [
    candidate(
        "candidate:1 1 udp 2122260223 192.168.1.77 60001 "
        "typ host generation 0 ufrag tvUfrag1 network-cost 50"
    ),
    candidate(
        "candidate:2 1 udp 2122260223 android-tv-trial-2b.local 60002 "
        "typ host generation 0 ufrag tvUfrag1 network-cost 50",
        mid=None,
        index=0,
    ),
]


def _gradle_cache_root() -> Path:
    return Path.home() / ".gradle/caches/modules-2/files-2.1"


def _find_jar(module: str, artifact: str, preferred_version: str | None = None) -> Path | None:
    root = _gradle_cache_root() / module / artifact
    candidates = sorted(root.glob("*/*/*.jar")) if root.exists() else []
    if preferred_version:
        matching = [p for p in candidates if p.parent.parent.name == preferred_version]
        if matching:
            # Prefer the regular stdlib jar over the `-all` variant when both exist.
            regular = [p for p in matching if not p.name.endswith("-all.jar")]
            return (regular or matching)[-1]
    if candidates:
        return candidates[-1]
    return None


def _nice_prefix() -> list[str]:
    nice = shutil.which("nice")
    return [nice, "-n", "5"] if nice else []


def create_ephemeral_truststore(ca_cert: Path, target: Path, password: str) -> None:
    keytool = JAVA_HOME / "bin" / "keytool"
    if not keytool.is_file():
        raise unittest.SkipTest(f"JDK keytool missing at {keytool}")
    proc = subprocess.run(
        [
            str(keytool), "-importcert", "-noprompt",
            "-alias", "masach-ephemeral-hub-ca",
            "-file", str(ca_cert),
            "-keystore", str(target),
            "-storetype", "PKCS12",
            "-storepass", password,
        ],
        capture_output=True,
        text=True,
        timeout=60,
    )
    if proc.returncode != 0 or not target.is_file():
        raise RuntimeError(
            "failed to create ephemeral test truststore:\n"
            f"{proc.stdout}\n{proc.stderr}"
        )
    try:
        os.chmod(target, 0o600)
    except OSError:
        pass


def ensure_kotlin_harness() -> dict[str, Any]:
    global _KOTLIN_CACHE
    if os.environ.get("MASACH_SKIP_KOTLIN") == "1":
        raise unittest.SkipTest("MASACH_SKIP_KOTLIN=1")
    if _KOTLIN_CACHE is not None:
        return _KOTLIN_CACHE
    java = JAVA_HOME / "bin" / "java"
    if not java.is_file():
        raise unittest.SkipTest(f"JDK21 java missing at {java}")
    if not ANDROID_JAR.is_file():
        raise unittest.SkipTest(f"Android platform jar missing at {ANDROID_JAR}")
    compiler = _find_jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.0.21")
    if compiler is None:
        raise unittest.SkipTest("kotlin-compiler-embeddable 2.0.21 not present in local Gradle cache")
    version = compiler.parent.parent.name
    stdlib = _find_jar("org.jetbrains.kotlin", "kotlin-stdlib", version)
    script_runtime = _find_jar("org.jetbrains.kotlin", "kotlin-script-runtime", version)
    daemon = _find_jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", version)
    coroutines = _find_jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm")
    annotations = _find_jar("org.jetbrains", "annotations")
    trove = _find_jar("org.jetbrains.intellij.deps", "trove4j")
    okhttp = _find_jar("com.squareup.okhttp3", "okhttp", "4.12.1")
    okio = _find_jar("com.squareup.okio", "okio-jvm", "3.6.0")
    if okhttp is None:
        okhttp = _find_jar("com.squareup.okhttp3", "okhttp-jvm", "4.12.1")
    parts = [compiler, stdlib, script_runtime, daemon, coroutines, annotations, trove]
    if any(p is None or not p.is_file() for p in parts[:4]) or stdlib is None:
        raise unittest.SkipTest("targeted Kotlin compiler jars unavailable")
    if okhttp is None or okio is None or not okhttp.is_file() or not okio.is_file():
        raise unittest.SkipTest("OkHttp/Okio jars unavailable in local Gradle cache")
    compiler_cp = ":".join(str(p) for p in parts if p is not None and p.is_file())
    digest = hashlib.sha256()
    digest.update(version.encode("utf-8"))
    digest.update(ANDROID_JAR.read_bytes()[:4096])
    digest.update(okhttp.read_bytes())
    digest.update(okio.read_bytes())
    for source in KOTLIN_SOURCES:
        digest.update(source.relative_to(REPO_ROOT).as_posix().encode("utf-8"))
        digest.update(b"\0")
        digest.update(source.read_bytes())
        digest.update(b"\0")
    key = digest.hexdigest()[:24]
    work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else Path(tempfile.gettempdir())
    cache_root = work_base / "masach-mirroring-bootstrap-kotlin"
    cache_root.mkdir(parents=True, exist_ok=True)
    build_dir = cache_root / key
    out_dir = build_dir / "classes"
    main_class_file = out_dir / "io/github/davidrotner/masach/trial/mirroring/TrialBootstrapIntegrationDriverKt.class"
    if not main_class_file.is_file():
        temp_build = Path(tempfile.mkdtemp(prefix="build-", dir=str(cache_root)))
        temp_classes = temp_build / "classes"
        temp_classes.mkdir()
        compile_cp = f"{stdlib}:{ANDROID_JAR}:{okhttp}:{okio}"
        cmd = [
            *_nice_prefix(), str(java), "-XX:ActiveProcessorCount=2",
            "-cp", compiler_cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-reflect",
            "-no-stdlib",
            "-jvm-target", "17",
            "-cp", compile_cp,
            "-d", str(temp_classes),
            *[str(p) for p in KOTLIN_SOURCES],
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=240)
        if proc.returncode != 0:
            shutil.rmtree(temp_build, ignore_errors=True)
            raise RuntimeError(
                "failed to compile targeted trial bootstrap Kotlin harness:\n"
                f"{proc.stdout}\n{proc.stderr}"
            )
        try:
            os.replace(temp_build, build_dir)
        except OSError:
            shutil.rmtree(temp_build, ignore_errors=True)
    if not main_class_file.is_file():
        raise RuntimeError(f"Kotlin harness main class missing at {main_class_file}")
    _KOTLIN_CACHE = {
        "cp": f"{out_dir}:{stdlib}:{ANDROID_JAR}:{okhttp}:{okio}",
        "java": str(java),
        "main": "io.github.davidrotner.masach.trial.mirroring.TrialBootstrapIntegrationDriverKt",
    }
    return _KOTLIN_CACHE


class BootstrapHubEnv:
    """Isolated loopback HTTPS hub with synthetic public hostname mapped locally."""

    def __init__(self, *, enabled: bool) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-mirroring-bootstrap-")
        self.root = Path(self.tmp.name)
        self.pki = generate_test_pki(self.root / "pki", hostname=HOSTNAME, ip="127.0.0.1")
        self.port = free_port()
        self.remote = self.root / "remote"
        self.remote.mkdir()
        (self.remote / "index.html").write_text(
            "<!doctype html><title>הבית</title><p>synthetic</p>", encoding="utf-8"
        )
        (self.remote / "pair.html").write_text(
            "<!doctype html><title>pair</title><p>pair placeholder</p>", encoding="utf-8"
        )
        self.config = HubConfig(
            public_origin=f"https://{HOSTNAME}:{self.port}",
            bind_hosts=("127.0.0.1",),
            bind_port=self.port,
            data_dir=self.root / "data",
            remote_dir=self.remote,
            tls_cert=self.pki["server_cert"],
            tls_key=self.pki["server_key"],
            client_ca_cert=self.pki["ca_cert"],
            client_ca_key=self.pki["ca_key"],
            mirroring_trial_enabled=False,
        )
        self.server = HubServer(self.config)
        self.sni_records: list[str] = []
        def _record_sni(_sslobj: Any, server_name: str | None, _ctx: Any) -> None:
            self.sni_records.append(server_name or "")
            return None
        self.server.ssl_context.sni_callback = _record_sni
        self.truststore_password = "ephemeral-test-only"
        self.truststore = self.root / "kotlin-truststore.p12"
        create_ephemeral_truststore(self.pki["ca_cert"], self.truststore, self.truststore_password)
        self.clock = FakeMonotonicClock()
        self.service = None
        if enabled:
            self.service = install_mirroring_trial(
                self.server.network_app,
                self.server.hub,
                self.config,
                clock=self.clock,
                monitor_interval_seconds=0.01,
            )
        self.base = f"https://{HOSTNAME}:{self.port}"
        self.browser_ssl = ssl.create_default_context(cafile=str(self.pki["ca_cert"]))
        self.console_token = self.config.effective_console_token_file.read_text(encoding="utf-8").strip()
        self.hosts_file = self.root / "hosts"
        self.hosts_file.write_text(
            f"127.0.0.1 {HOSTNAME} {WRONG_HOSTNAME} {WRONG_CA_HOSTNAME}\n",
            encoding="utf-8",
        )
        self.http: aiohttp.ClientSession | None = None
        self.console_http: aiohttp.ClientSession | None = None

    async def start(self) -> None:
        await self.server.start()
        connector = aiohttp.TCPConnector(resolver=StaticResolver({HOSTNAME: "127.0.0.1"}))
        self.http = aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar(), connector=connector)
        self.console_http = aiohttp.ClientSession(
            connector=aiohttp.UnixConnector(path=str(self.config.effective_console_socket))
        )

    async def stop(self) -> None:
        if self.http is not None:
            await self.http.close()
            self.http = None
        if self.console_http is not None:
            await self.console_http.close()
            self.console_http = None
        await self.server.stop()
        self.tmp.cleanup()

    async def request(
        self,
        method: str,
        path: str,
        *,
        cookie: str | None = None,
        origin: str | None = None,
        csrf: str | None = None,
        json_body: Any | None = None,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, Any, dict[str, str], list[str]]:
        assert self.http is not None
        hdrs = dict(headers or {})
        if cookie is not None:
            hdrs["Cookie"] = f"{COOKIE_NAME}={cookie}"
        if origin is not None:
            hdrs["Origin"] = origin
        if csrf is not None:
            hdrs["X-Masach-CSRF"] = csrf
        kwargs: dict[str, Any] = {"headers": hdrs, "ssl": self.browser_ssl}
        if json_body is not None:
            kwargs["json"] = json_body
        async with self.http.request(method, self.base + path, **kwargs) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return (
                resp.status,
                body,
                resp.headers.copy(),
                resp.headers.getall("Set-Cookie", []),
            )

    async def console(
        self,
        method: str,
        path: str,
        *,
        json_body: Any | None = None,
    ) -> tuple[int, Any]:
        assert self.console_http is not None
        headers = {"X-Masach-Console-Session": self.console_token}
        kwargs: dict[str, Any] = {"headers": headers}
        if json_body is not None:
            kwargs["json"] = json_body
        async with self.console_http.request(method, "http://localhost" + path, **kwargs) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return resp.status, body

    async def console_invitation(self, room_name: str) -> dict[str, Any]:
        status, inv = await self.console(
            "POST",
            "/v1/console/invitations",
            json_body={"protocolVersion": "1.0", "roomName": room_name},
        )
        if status != 201:
            raise AssertionError(f"console invitation failed: {status} {inv}")
        return inv

    async def console_pending_claims(self) -> list[dict[str, Any]]:
        status, body = await self.console("GET", "/v1/console/pairing-claims")
        if status != 200:
            raise AssertionError(f"console pending claims failed: {status} {body}")
        return list(body["claims"])

    async def console_approve(self, claim_id: str, verification_number: str) -> dict[str, Any]:
        status, body = await self.console(
            "POST",
            f"/v1/console/pairing-claims/{claim_id}/decision",
            json_body={
                "protocolVersion": "1.0",
                "decision": "approve",
                "verificationNumber": verification_number,
            },
        )
        if status != 200:
            raise AssertionError(f"console approve failed: {status} {body}")
        return body

    async def browser_challenge(self) -> dict[str, Any]:
        status, body, _, _ = await self.request(
            "POST",
            "/v1/pairings/challenges",
            origin=self.config.public_origin,
            json_body={"protocolVersion": "1.0", "purpose": "browser_claim"},
        )
        if status != 201:
            raise AssertionError(f"browser challenge failed: {status} {body}")
        return body

    async def browser_claim(self, code: str, challenge: dict[str, Any]) -> tuple[dict[str, Any], Any]:
        key, jwk = gen_browser_key()
        transcript = pairing_transcript(
            challenge["challengeId"], challenge["nonce"], challenge["purpose"], code
        )
        status, body, _, _ = await self.request(
            "POST",
            "/v1/pairings/claim",
            origin=self.config.public_origin,
            json_body={
                "protocolVersion": "1.0",
                "kind": "browser",
                "code": code,
                "challengeId": challenge["challengeId"],
                "clientPublicKey": jwk,
                "proof": sign_proof(key, transcript),
            },
        )
        if status != 202:
            raise AssertionError(f"browser claim failed: {status} {body}")
        return body, key

    async def browser_claim_status(
        self, claim_id: str, poll_secret: str
    ) -> tuple[int, Any, list[str]]:
        status, body, _, cookies = await self.request(
            "POST",
            f"/v1/pairings/claims/{claim_id}/status",
            origin=self.config.public_origin,
            json_body={"protocolVersion": "1.0", "pollSecret": poll_secret},
        )
        return status, body, cookies

    async def session_for_cookie(self, cookie: str) -> dict[str, Any]:
        status, body, _, _ = await self.request("GET", "/v1/session", cookie=cookie)
        if status != 200:
            raise AssertionError(f"session read failed: {status} {body}")
        return body


class KotlinDriver:
    def __init__(self, env: BootstrapHubEnv, storage_dir: Path) -> None:
        self.env = env
        self.storage_dir = storage_dir
        self.storage_file = storage_dir / "mirroring-trial-pairing" / "identity.json"
        self.proc: asyncio.subprocess.Process | None = None
        self.harness: dict[str, Any] | None = None

    async def start(self) -> None:
        self.harness = ensure_kotlin_harness()
        self.storage_dir.mkdir(parents=True, exist_ok=True)
        cmd = [
            *_nice_prefix(),
            self.harness["java"],
            "-XX:ActiveProcessorCount=2",
            "-Xmx256m",
            f"-Djdk.net.hosts.file={self.env.hosts_file}",
            f"-Djavax.net.ssl.trustStore={self.env.truststore}",
            "-Djavax.net.ssl.trustStoreType=PKCS12",
            f"-Djavax.net.ssl.trustStorePassword={self.env.truststore_password}",
            "-cp",
            self.harness["cp"],
            self.harness["main"],
            "--ca-file",
            str(self.env.pki["ca_cert"]),
            "--storage-dir",
            str(self.storage_dir),
        ]
        self.proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        reply = await self.call("ping")
        if reply.get("ready") is not True:
            raise AssertionError(f"driver not ready: {reply}")

    async def raw(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        assert self.proc is not None and self.proc.stdin is not None and self.proc.stdout is not None
        payload = json.dumps({"cmd": cmd, **kwargs}, ensure_ascii=False, separators=(",", ":")).encode("utf-8") + b"\n"
        self.proc.stdin.write(payload)
        await self.proc.stdin.drain()
        line = await asyncio.wait_for(self.proc.stdout.readline(), timeout=20)
        if not line:
            stderr = b""
            if self.proc.stderr is not None:
                stderr = await self.proc.stderr.read()
            raise AssertionError(f"Kotlin driver closed: {stderr.decode('utf-8', 'replace')}")
        return json.loads(line.decode("utf-8"))

    async def call(self, cmd: str, **kwargs: Any) -> Any:
        reply = await self.raw(cmd, **kwargs)
        if not reply.get("ok"):
            raise AssertionError(f"Kotlin driver {cmd} failed: {reply.get('error')}")
        return reply["result"]

    async def expect_error(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        reply = await self.raw(cmd, **kwargs)
        if reply.get("ok"):
            raise AssertionError(f"Kotlin driver {cmd} unexpectedly succeeded: {reply.get('result')}")
        return reply["error"]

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


class NodeSenderDriver:
    def __init__(self, env: BootstrapHubEnv, cookie: str) -> None:
        self.env = env
        self.cookie = cookie
        self.proc: asyncio.subprocess.Process | None = None

    async def start(self) -> None:
        node = shutil.which("node")
        if not node:
            raise unittest.SkipTest("node is required for actual Safari sender JS API")
        self.proc = await asyncio.create_subprocess_exec(
            node,
            str(NODE_DRIVER),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        result = await self.call(
            "init",
            base=self.env.base,
            cookie=self.cookie,
            caFile=str(self.env.pki["ca_cert"]),
        )
        if result.get("ready") is not True:
            raise AssertionError("Node sender driver initialization failed")

    async def raw(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        assert self.proc is not None and self.proc.stdin is not None and self.proc.stdout is not None
        payload = json.dumps({"cmd": cmd, **kwargs}, ensure_ascii=False, separators=(",", ":")).encode("utf-8") + b"\n"
        self.proc.stdin.write(payload)
        await self.proc.stdin.drain()
        line = await asyncio.wait_for(self.proc.stdout.readline(), timeout=20)
        if not line:
            stderr = b""
            if self.proc.stderr is not None:
                stderr = await self.proc.stderr.read()
            raise AssertionError(f"Node sender driver closed: {stderr.decode('utf-8', 'replace')}")
        return json.loads(line.decode("utf-8"))

    async def call(self, cmd: str, **kwargs: Any) -> Any:
        reply = await self.raw(cmd, **kwargs)
        if not reply.get("ok"):
            raise AssertionError(f"Node sender driver {cmd} failed: {reply.get('error')}")
        return reply["result"]

    async def expect_error(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        reply = await self.raw(cmd, **kwargs)
        if reply.get("ok"):
            raise AssertionError(f"Node sender driver {cmd} unexpectedly succeeded: {reply.get('result')}")
        return reply["error"]

    async def reinit(self, cookie: str) -> None:
        self.cookie = cookie
        result = await self.call(
            "init",
            base=self.env.base,
            cookie=cookie,
            caFile=str(self.env.pki["ca_cert"]),
        )
        if result.get("ready") is not True:
            raise AssertionError("Node sender driver reinitialization failed")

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


async def bootstrap_tv(driver: KotlinDriver, env: BootstrapHubEnv, room_name: str) -> dict[str, Any]:
    invitation = await env.console_invitation(room_name)
    started = await driver.call(
        "bootstrap_start", origin=env.base, code=invitation["code"]
    )
    assert started["state"] == "pending"
    assert started["hasPending"] is True
    assert started["storagePresent"] is False
    assert driver.storage_file.exists() is False
    assert started["keyCount"] == 1
    verification = started["verificationNumber"]

    claims = await env.console_pending_claims()
    matching = [
        c for c in claims
        if c["verificationNumber"] == verification
        and c["roomName"] == room_name
        and c["status"] == "pending_console_approval"
    ]
    assert len(matching) == 1, claims
    claim_id = matching[0]["claimId"]
    decision = await env.console_approve(claim_id, verification)
    assert decision["status"] == "approved"

    paired = await driver.call("bootstrap_poll")
    assert paired["state"] == "paired", paired
    assert paired["roomName"] == room_name
    assert paired["serverBaseUrl"] == env.base
    assert paired["storagePresent"] is True
    assert paired["keyCount"] == 1
    assert paired["identityRoomId"] == paired["roomId"]
    assert paired["identityDeviceId"] == paired["deviceId"]
    assert driver.storage_file.is_file()
    mode = stat.S_IMODE(driver.storage_file.stat().st_mode)
    assert mode & 0o077 == 0, oct(mode)
    stored_text = driver.storage_file.read_text(encoding="utf-8")
    assert "PRIVATE KEY" not in stored_text
    assert "publicKeyJwk" in stored_text

    # Prove the saved FilePairingStorage record + fake Keystore key reload on a fresh controller.
    reloaded = await driver.call("bootstrap_reload")
    assert reloaded["state"] == "paired", reloaded
    assert reloaded["deviceId"] == paired["deviceId"]
    assert reloaded["roomId"] == paired["roomId"]
    assert reloaded["keyAlias"] == paired["keyAlias"]
    assert reloaded["identityFingerprint"] == paired["identityFingerprint"]
    return reloaded


async def pair_owner_phone(
    driver: KotlinDriver,
    env: BootstrapHubEnv,
    *,
    exercise_dismiss: bool = False,
) -> dict[str, Any]:
    created = await driver.call("owner_create_session")
    assert created["requestedRole"] == "room_owner"
    assert created["fixedUrl"] == f"{env.base}/pair"
    assert created["maxAttempts"] == 5
    assert created["events"] == []
    waiting = await driver.call("owner_poll")
    assert waiting["kind"] == "waiting"
    assert waiting["status"] == "open"

    challenge = await env.browser_challenge()
    claim, _ = await env.browser_claim(created["code"], challenge)
    assert claim["verificationNumber"] == created["verificationNumber"]
    assert claim["status"] == "pending_physical_approval"
    claim_id = claim["claimId"]
    poll_secret = claim["pollSecret"]

    polled = await driver.call("owner_poll")
    assert polled["kind"] == "claim_pending", polled
    assert polled["claim"]["claimId"] == claim_id
    assert polled["claim"]["requestedRole"] == "room_owner"
    assert polled["claim"]["roomId"] == created["roomId"]
    assert polled["claim"]["verificationNumber"] == created["verificationNumber"]

    presented = await driver.call("owner_present")
    assert presented["kind"] == "active"
    assert presented["claimId"] == claim_id
    assert presented["verificationNumber"] == created["verificationNumber"]
    assert presented["events"] == ["open:pairing"]

    if exercise_dismiss:
        dismissed = await driver.call("owner_dismiss")
        assert dismissed["hasActiveClaim"] is False
        assert dismissed["events"] == ["open:pairing", "close:pairing:dismissed"]
        # Dismissal is the default-deny path: no decision reached the hub.
        status_code, status_body, _ = await env.browser_claim_status(claim_id, poll_secret)
        assert status_code == 200
        assert status_body["status"] == "pending_physical_approval", status_body
        polled_again = await driver.call("owner_poll")
        assert polled_again["kind"] == "claim_pending"
        presented_again = await driver.call("owner_present")
        assert presented_again["events"] == [
            "open:pairing", "close:pairing:dismissed", "open:pairing"
        ]

    approved = await driver.call("owner_approve")
    assert approved["status"] == "approved", approved
    assert approved["claimId"] == claim_id
    assert approved["grantId"] is not None
    assert approved["hasActiveClaim"] is False
    assert approved["events"][-1] == "close:pairing:approved"

    closed = await driver.call("owner_poll")
    assert closed["kind"] == "closed"
    assert closed["status"] == "consumed"
    assert closed["currentSessionPresent"] is False

    status_code, status_body, set_cookies = await env.browser_claim_status(claim_id, poll_secret)
    assert status_code == 200, (status_code, status_body)
    assert status_body["status"] == "approved", status_body
    assert len(set_cookies) == 1, set_cookies
    cookie_header = set_cookies[0]
    cookie = cookie_header.split(";", 1)[0].split("=", 1)[1]
    session = await env.session_for_cookie(cookie)
    csrf = session["csrfToken"]
    # Select the grant created by this TV's physical approval explicitly.
    grant = next(
        g for g in session["grants"]
        if g["grantId"] == approved["grantId"]
        and g["role"] == "room_owner"
        and g["status"] == "active"
        and "device.read" in g["permissions"]
        and g["room"]["id"] == created["roomId"]
        and g["room"]["name"] == created["roomName"]
    )
    return {
        "cookie": cookie,
        "csrf": csrf,
        "session": session,
        "grant": grant,
        "pairing_session": created,
    }


def assert_decision_allowed(decision: dict[str, Any], *, probe_id: str, sequence: int,
                            session_id: str, owner_id: str, room_id: str,
                            device_id: str, party: str) -> None:
    assert decision["type"] == "mirroring.decision", decision
    assert decision["protocolVersion"] == "3.0"
    assert decision["probeId"] == probe_id
    assert decision["sessionId"] == session_id
    assert decision["ownerId"] == owner_id
    assert decision["roomId"] == room_id
    assert decision["party"] == party
    assert decision["deviceId"] == device_id
    assert decision["state"] == "active"
    assert decision["allowed"] is True
    assert decision["reason"] == "active"
    assert decision["sequence"] == sequence
    assert decision["validForMillis"] == 5000
    assert decision["checkIntervalMillis"] == 1000
    assert decision["freshnessWasOverdue"] is False
    assert decision["stopLocal"] is False
    assert decision["clearFrame"] is False
    assert decision["stopCapture"] is False
    assert decision["autoRestart"] is False


class MirroringBootstrapIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        ensure_kotlin_harness()

    async def _close_drivers(self, *drivers: Any) -> None:
        for driver in reversed(drivers):
            if driver is not None:
                try:
                    await driver.close()
                except Exception:
                    pass

    async def test_lan_route_exact_host_and_dns_isolation(self) -> None:
        env = BootstrapHubEnv(enabled=False)
        await env.start()
        kotlin = KotlinDriver(env, env.root / "driver-lan-route")
        try:
            await kotlin.start()
            host = "nuc.tailnet.test"
            lan_ip = "192.168.1.50"
            check = await kotlin.call("lan_route_check", host=host, lanIp=lan_ip)
            self.assertEqual(check["route"], {
                "host": host,
                "lanIp": lan_ip,
                "port": 8454,
                "originBaseUrl": f"https://{host}:8454",
            })
            self.assertTrue(check["matchesExactOrigin"])
            self.assertTrue(check["matchesExactHostPort"])
            self.assertFalse(check["matchesOtherHost"])
            self.assertFalse(check["matchesOtherPort"])
            self.assertTrue(check["routeAppliesExact"])
            self.assertFalse(check["routeAppliesOtherHost"])
            self.assertFalse(check["routeAppliesOtherPort"])
            self.assertEqual(check["exactLookupCount"], 1)
            self.assertEqual(check["exactLookupHostName"], host)
            self.assertEqual(check["exactLookupAddress"], [192, 168, 1, 50])
            self.assertEqual(check["fallbackAfterExact"], [])
            self.assertEqual(check["fallbackAll"], ["other.masach.test"])
            self.assertEqual(check["otherLookupAddress"], [198, 51, 100, 9])
            self.assertEqual(check["exactUrlHost"], host)
            self.assertEqual(check["exactUrlPort"], 8454)
            self.assertFalse(check["exactUrlContainsLanIp"])
            self.assertTrue(check["buildConfigRouteAbsent"])

            for key in ("pairingExact", "mtlsExact"):
                flags = check[key]
                self.assertTrue(flags["dnsIsRoute"], key)
                self.assertFalse(flags["dnsIsSystem"], key)
                self.assertFalse(flags["followRedirects"], key)
                self.assertFalse(flags["followSslRedirects"], key)
                self.assertTrue(flags["proxyNoProxy"], key)
                self.assertTrue(flags["cacheNull"], key)
                self.assertTrue(flags["noCookies"], key)
                self.assertFalse(flags["retryOnConnectionFailure"], key)
            for key in ("pairingOtherHost", "pairingOtherPort", "pairingNoRoute", "mtlsOtherPort"):
                flags = check[key]
                self.assertTrue(flags["dnsIsSystem"], key)
                self.assertFalse(flags["dnsIsRoute"], key)
                self.assertFalse(flags["followRedirects"], key)
                self.assertFalse(flags["followSslRedirects"], key)
                self.assertTrue(flags["proxyNoProxy"], key)
                self.assertTrue(flags["cacheNull"], key)
                self.assertTrue(flags["noCookies"], key)
                self.assertFalse(flags["retryOnConnectionFailure"], key)

            normalized = await kotlin.call(
                "lan_route_parse", host=host.upper(), lanIp=lan_ip
            )
            self.assertEqual(normalized["host"], host)

            self.assertIsNone(await kotlin.call("lan_route_properties", host=None, lanIp=None))
            for bad in (
                {"host": host, "lanIp": None},
                {"host": None, "lanIp": lan_ip},
                {"host": "", "lanIp": lan_ip},
                {"host": host, "lanIp": ""},
            ):
                error = await kotlin.expect_error("lan_route_properties", **bad)
                self.assertEqual(error["kind"], "TrialLanRouteException", error)

            for bad_host in (
                "", "localhost", "nuc", "192.168.1.10", "1.2.3.4",
                "https://nuc.tailnet.test", "nuc.tailnet.test:8454",
                "nuc.tailnet.test/path", "nuc..tailnet.test", ".nuc.tailnet.test",
                "nuc.tailnet.test.", "-nuc.tailnet.test", "nuc-.tailnet.test",
                "nuc_tailnet.test", "*.nuc.tailnet.test", " nuc.tailnet.test",
                "nuc.tailnet.test ", "nuc.tailnet.test\n", "bücher.example",
                "example.123", "[::1]", "nuc.tailnet.test,other.tailnet.test",
                "a" * 64 + ".example",
            ):
                error = await kotlin.expect_error("lan_route_parse", host=bad_host, lanIp=lan_ip)
                self.assertEqual(error["kind"], "TrialLanRouteException", (bad_host, error))
            for bad_ip in (
                "", "127.0.0.1", "169.254.1.1", "100.64.0.1",
                "172.15.255.255", "172.32.0.1", "192.167.255.255",
                "10.0.0", "10.0.0.1/24", "10.0.0.1:8454", "010.0.0.1",
                "256.0.0.1", "0.0.0.0", "224.0.0.1", "::1", "fd00::1",
                "192.168.1.10,10.0.0.1", "192.168.1.10 ", "example.com",
            ):
                error = await kotlin.expect_error("lan_route_parse", host=host, lanIp=bad_ip)
                self.assertEqual(error["kind"], "TrialLanRouteException", (bad_ip, error))
            for valid_ip in (
                "10.0.0.1", "10.255.255.254", "172.16.0.1",
                "172.31.255.254", "192.168.0.1", "192.168.255.254",
            ):
                parsed = await kotlin.call("lan_route_parse", host=host, lanIp=valid_ip)
                self.assertEqual(parsed["lanIp"], valid_ip)
        finally:
            await kotlin.close()
            await env.stop()

    async def test_okhttp_host_sni_wrong_host_wrong_ca_and_mtls_enforcement(self) -> None:
        env = BootstrapHubEnv(enabled=True)
        await env.start()
        kotlin = KotlinDriver(env, env.root / "driver-tls")
        wrong_ca_server = None
        loop = asyncio.get_running_loop()
        previous_exception_handler = loop.get_exception_handler()
        try:
            await kotlin.start()
            env.sni_records.clear()
            paired = await bootstrap_tv(kotlin, env, "חדר אימות")
            self.assertEqual(set(env.sni_records), {HOSTNAME})
            self.assertNotIn("127.0.0.1", env.sni_records)

            env.sni_records.clear()
            session = await kotlin.call("owner_create_session")
            self.assertEqual(set(env.sni_records), {HOSTNAME})
            await kotlin.call("owner_cancel")
            self.assertEqual(session["fixedUrl"], f"{env.base}/pair")

            env.sni_records.clear()
            listed = await kotlin.call("hub_list_sessions")
            self.assertEqual(listed["sessions"], [])
            self.assertEqual(set(env.sni_records), {HOSTNAME})

            # Wrong hostname: trusted test CA cert presented for hub.masach.test
            # must be rejected by OkHttp platform hostname verification, while
            # SNI still carries the exact requested hostname (never the IP).
            wrong_origin = f"https://{WRONG_HOSTNAME}:{env.port}"
            env.sni_records.clear()
            wrong_pairing = await kotlin.expect_error("pairing_probe", origin=wrong_origin)
            self.assertEqual(wrong_pairing["kind"], "PairingException", wrong_pairing)
            self.assertEqual(wrong_pairing["reason"], "insecure_transport", wrong_pairing)
            self.assertEqual(set(env.sni_records), {WRONG_HOSTNAME})

            env.sni_records.clear()
            wrong_hub = await kotlin.expect_error("hub_probe_origin", origin=wrong_origin)
            self.assertEqual(wrong_hub["kind"], "TrialTransportException", wrong_hub)
            self.assertEqual(wrong_hub["failure"], "TLS", wrong_hub)
            self.assertEqual(set(env.sni_records), {WRONG_HOSTNAME})

            # Unknown CA (separate ephemeral PKI) must fail platform trust;
            # production transport has no TrustAll/custom hostname verifier.
            wrong_ca_pki = generate_test_pki(
                env.root / "wrong-ca-pki", hostname=WRONG_CA_HOSTNAME, ip="127.0.0.1"
            )
            wrong_ca_sni: list[str] = []
            wrong_ca_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            wrong_ca_ctx.load_cert_chain(
                certfile=str(wrong_ca_pki["server_cert"]),
                keyfile=str(wrong_ca_pki["server_key"]),
            )
            wrong_ca_ctx.verify_mode = ssl.CERT_NONE
            def _record_wrong_ca_sni(_sslobj: Any, server_name: str | None, _ctx: Any) -> None:
                wrong_ca_sni.append(server_name or "")
                return None
            wrong_ca_ctx.sni_callback = _record_wrong_ca_sni

            async def _wrong_ca_handler(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
                try:
                    await asyncio.wait_for(reader.read(1024), 1)
                    writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
                    await writer.drain()
                except Exception:
                    pass
                finally:
                    writer.close()
                    try:
                        await writer.wait_closed()
                    except Exception:
                        pass

            # Client aborting the untrusted handshake is expected; silence
            # asyncio's server-side handshake error log for this negative case.
            loop.set_exception_handler(lambda _loop, _context: None)
            wrong_ca_server = await asyncio.start_server(
                _wrong_ca_handler, "127.0.0.1", 0, ssl=wrong_ca_ctx
            )
            wrong_ca_port = wrong_ca_server.sockets[0].getsockname()[1]
            wrong_ca_origin = f"https://{WRONG_CA_HOSTNAME}:{wrong_ca_port}"
            wrong_ca_error = await kotlin.expect_error("pairing_probe", origin=wrong_ca_origin)
            self.assertEqual(wrong_ca_error["kind"], "PairingException", wrong_ca_error)
            self.assertEqual(wrong_ca_error["reason"], "insecure_transport", wrong_ca_error)
            self.assertEqual(set(wrong_ca_sni), {WRONG_CA_HOSTNAME})

            # mTLS enforcement: client refuses requiresMtls without a key;
            # hub rejects actual TV routes without a client certificate (both
            # raw TLS browser context and actual Kotlin AndroidTrialHubTransport).
            missing_key = await kotlin.expect_error("pairing_mtls_without_key", origin=env.base)
            self.assertEqual(missing_key["kind"], "PairingException", missing_key)
            self.assertEqual(missing_key["reason"], "pairing_missing", missing_key)

            status, body, _, _ = await env.request("GET", "/v1/tv/mirroring/sessions")
            self.assertEqual(status, 401, body)
            self.assertEqual(body["error"]["code"], "unauthenticated", body)

            no_cert = await kotlin.expect_error("hub_list_sessions_no_cert")
            self.assertEqual(no_cert["kind"], "TrialTransportException", no_cert)
            self.assertEqual(no_cert["failure"], "HTTP", no_cert)
            self.assertEqual(no_cert["httpStatus"], 401, no_cert)
            self.assertEqual(env.server.hub.connections, {})
        finally:
            if wrong_ca_server is not None:
                wrong_ca_server.close()
                try:
                    await wrong_ca_server.wait_closed()
                except Exception:
                    pass
            loop.set_exception_handler(previous_exception_handler)
            await kotlin.close()
            await env.stop()

    async def test_disabled_by_default_hub_fails_closed_for_real_kotlin_and_sender(self) -> None:
        env = BootstrapHubEnv(enabled=False)
        await env.start()
        storage_dir = env.root / "driver-kotlin"
        kotlin = KotlinDriver(env, storage_dir)
        node = None
        try:
            self.assertFalse(env.config.mirroring_trial_enabled)
            await kotlin.start()
            paired = await bootstrap_tv(kotlin, env, "חדר ניהול")
            owner = await pair_owner_phone(kotlin, env, exercise_dismiss=False)

            node = NodeSenderDriver(env, owner["cookie"])
            await node.start()
            auth = await node.call("auth")
            self.assertEqual(
                auth["rooms"],
                [{
                    "deviceId": paired["deviceId"],
                    "roomId": paired["roomId"],
                    "roomName": "חדר ניהול",
                }],
            )

            # Safari sender API sees the trial route itself as missing (default-off).
            error = await node.expect_error("create", deviceId=paired["deviceId"])
            self.assertEqual(error["status"], 404, error)
            self.assertEqual(error["code"], "not_found", error)

            # Actual Kotlin TrialHubClient/AndroidTrialHubTransport maps missing route fail-closed.
            kotlin_error = await kotlin.expect_error("hub_list_sessions")
            self.assertEqual(kotlin_error["kind"], "TrialTransportException", kotlin_error)
            self.assertEqual(kotlin_error["failure"], "HTTP", kotlin_error)
            self.assertEqual(kotlin_error["httpStatus"], 404, kotlin_error)

            for path in (
                "/mirroring-trial/safari/sender.html",
                "/mirroring-trial/safari/sender-api.mjs",
                "/mirroring-trial/safari/sender-core.mjs",
            ):
                status, body, headers, _ = await env.request("GET", path)
                self.assertEqual(status, 404, (path, body))
                self.assertEqual(body["error"]["code"], "not_found")
                self.assertEqual(headers.get("Cache-Control"), "no-store")
                self.assertNotIn("display-capture", headers.get("Permissions-Policy", ""))

            # No normal TV WSS connection was created or needed by any client.
            self.assertEqual(env.server.hub.connections, {})
        finally:
            await self._close_drivers(node, kotlin)
            await env.stop()

    async def test_trial_bootstrap_owner_physical_and_sender_protocol_end_to_end(self) -> None:
        env = BootstrapHubEnv(enabled=True)
        await env.start()
        storage_dir = env.root / "driver-kotlin"
        kotlin = KotlinDriver(env, storage_dir)
        node = None
        try:
            await kotlin.start()
            paired = await bootstrap_tv(kotlin, env, "סלון ניסוי")
            tv_device = paired["deviceId"]
            tv_room = paired["roomId"]
            identity = await kotlin.call("hub_client_identity")
            self.assertEqual(identity["deviceId"], tv_device)
            self.assertEqual(identity["roomId"], tv_room)
            self.assertEqual(identity["roomName"], "סלון ניסוי")
            self.assertEqual(identity["serverBaseUrl"], env.base)

            owner = await pair_owner_phone(kotlin, env, exercise_dismiss=True)
            node = NodeSenderDriver(env, owner["cookie"])
            await node.start()
            auth = await node.call("auth")
            self.assertEqual(auth["session"]["csrfToken"], owner["csrf"])
            self.assertEqual(
                auth["rooms"],
                [{
                    "deviceId": tv_device,
                    "roomId": tv_room,
                    "roomName": "סלון ניסוי",
                }],
            )

            policy = await kotlin.call("physical_policy")
            self.assertEqual(policy["EXPLICIT_APPROVE"], "SEND_PHYSICAL_APPROVAL")
            self.assertEqual(policy["EXPLICIT_REJECT"], "SEND_EXPLICIT_REJECT")
            self.assertEqual(policy["DISMISS"], "NO_ACTION")
            self.assertEqual(policy["BACK"], "NO_ACTION")
            self.assertEqual(policy["TIMEOUT"], "NO_ACTION")
            self.assertEqual(
                json.loads(policy["approvalRequestBody"]),
                {
                    "protocolVersion": "3.0",
                    "physicalRemoteConfirmed": True,
                    "approvalChannel": "physical_remote_local_modal",
                },
            )

            created = await node.call("create", deviceId=tv_device)
            sid = created["sessionId"]
            self.assertEqual(created["state"], "pending_approval")
            self.assertEqual(created["identity"]["party"], "ios")
            self.assertFalse(created["tvPhysicalApproved"])
            self.assertFalse(created["iosConsentGranted"])
            self.assertFalse(created["canStart"])
            self.assertFalse(created["mediaAllowed"])
            self.assertTrue(created["stopRequired"])
            self.assertFalse(created["autoRestart"])
            checked = await node.call("validateSession", payload=created)
            self.assertTrue(checked["ok"], checked)

            # No normal TV WSS connection is opened anywhere in this harness.
            self.assertEqual(env.server.hub.connections, {})

            # Actual Kotlin TrialHubClient discovers its bound session over mTLS without WSS.
            listed = await kotlin.call("hub_list_sessions")
            self.assertEqual(len(listed["sessions"]), 1)
            discovered = listed["sessions"][0]
            self.assertEqual(discovered["sessionId"], sid)
            self.assertEqual(discovered["state"], "pending_approval")
            self.assertEqual(discovered["tvDeviceId"], tv_device)
            self.assertEqual(discovered["roomId"], tv_room)
            self.assertEqual(discovered["ownerId"], f"owner:{tv_room}")
            self.assertFalse(discovered["tvPhysicalApproved"])
            self.assertFalse(discovered["iosConsentGranted"])
            self.assertFalse(discovered["canStart"])
            self.assertFalse(discovered["mediaAllowed"])
            self.assertTrue(discovered["stopRequired"])
            self.assertIsNone(discovered["stopReason"])

            # Pending sessions must not expose signaling; phone cannot approve TV.
            pending_sig_error = await node.expect_error("signaling", deviceId=tv_device, sessionId=sid)
            self.assertEqual(pending_sig_error["status"], 409)
            kotlin_sig_error = await kotlin.expect_error("hub_get_signaling", sessionId=sid)
            self.assertEqual(kotlin_sig_error["kind"], "TrialTransportException")
            self.assertEqual(kotlin_sig_error["failure"], "HTTP")
            self.assertEqual(kotlin_sig_error["httpStatus"], 409)

            status, body, _, _ = await env.request(
                "POST",
                f"/v1/tv/mirroring/sessions/{sid}/approve",
                cookie=owner["cookie"],
                origin=env.config.public_origin,
                csrf=owner["csrf"],
                json_body={
                    "protocolVersion": "3.0",
                    "physicalRemoteConfirmed": True,
                    "approvalChannel": "physical_remote_local_modal",
                },
            )
            self.assertEqual(status, 401, body)

            approved = await kotlin.call("hub_approve_physical", sessionId=sid)
            self.assertEqual(approved["sessionId"], sid)
            self.assertTrue(approved["tvPhysicalApproved"])
            self.assertFalse(approved["iosConsentGranted"])
            self.assertFalse(approved["canStart"])
            self.assertFalse(approved["mediaAllowed"])
            self.assertEqual(approved["state"], "pending_approval")

            waiting = await node.call("status", deviceId=tv_device, sessionId=sid)
            self.assertTrue(waiting["tvPhysicalApproved"])
            self.assertFalse(waiting["iosConsentGranted"])
            self.assertFalse(waiting["canStart"])
            self.assertFalse(waiting["mediaAllowed"])
            self.assertTrue((await node.call("validateSession", payload=waiting))["ok"])

            start_early = await node.expect_error("start", deviceId=tv_device, sessionId=sid)
            self.assertEqual(start_early["status"], 409)
            self.assertEqual(start_early["code"], "conflict")

            consented = await node.call("consent", deviceId=tv_device, sessionId=sid)
            self.assertTrue(consented["tvPhysicalApproved"])
            self.assertTrue(consented["iosConsentGranted"])
            self.assertTrue(consented["canStart"])
            self.assertFalse(consented["mediaAllowed"])
            self.assertTrue(consented["stopRequired"])
            self.assertEqual(consented["state"], "ready")
            self.assertTrue((await node.call("validateSession", payload=consented))["ok"])

            # Ready is still not active: signaling remains blocked until explicit start.
            ready_sig_error = await node.expect_error("signaling", deviceId=tv_device, sessionId=sid)
            self.assertEqual(ready_sig_error["status"], 409)
            ready_kotlin_error = await kotlin.expect_error("hub_get_signaling", sessionId=sid)
            self.assertEqual(ready_kotlin_error["failure"], "HTTP")
            self.assertEqual(ready_kotlin_error["httpStatus"], 409)

            started = await node.call("start", deviceId=tv_device, sessionId=sid)
            self.assertEqual(started["state"], "active")
            self.assertTrue(started["mediaAllowed"])
            self.assertFalse(started["stopRequired"])
            self.assertFalse(started["clearFrame"])
            self.assertFalse(started["stopCapture"])
            self.assertFalse(started["autoRestart"])
            self.assertTrue(
                (await node.call("validateSession", payload=started, options={"expectActive": True}))["ok"]
            )

            tv_status = await kotlin.call("hub_get_status", sessionId=sid)
            self.assertEqual(tv_status["sessionId"], sid)
            self.assertEqual(tv_status["state"], "active")
            self.assertEqual(tv_status["tvDeviceId"], tv_device)
            self.assertEqual(tv_status["ownerId"], f"owner:{tv_room}")
            self.assertEqual(tv_status["roomId"], tv_room)
            self.assertTrue(tv_status["tvPhysicalApproved"])
            self.assertTrue(tv_status["iosConsentGranted"])
            self.assertFalse(tv_status["canStart"])
            self.assertTrue(tv_status["mediaAllowed"])
            self.assertFalse(tv_status["stopRequired"])
            self.assertFalse(tv_status["autoRestart"])

            # Authenticated signaling: actual sender offer/candidates -> actual Kotlin answer/candidates.
            offer_sdp = browser_offer_sdp()
            snapshot = await node.call("offer", deviceId=tv_device, sessionId=sid, sdp=offer_sdp)
            self.assertEqual(snapshot["offer"], offer_sdp)
            self.assertIsNone(snapshot["answer"])
            self.assertEqual(snapshot["revision"], 1)
            self.assertEqual(snapshot["iceCandidates"], {"ios": [], "tv": []})
            duplicate_offer = await node.expect_error(
                "offer", deviceId=tv_device, sessionId=sid, sdp=offer_sdp
            )
            self.assertEqual(duplicate_offer["status"], 409)
            self.assertEqual(duplicate_offer["code"], "conflict")

            for index, item in enumerate(IOS_CANDIDATES):
                snapshot = await node.call(
                    "candidate", deviceId=tv_device, sessionId=sid, candidate=item
                )
                self.assertEqual(len(snapshot["iceCandidates"]["ios"]), index + 1)
                self.assertEqual(snapshot["revision"], 2 + index)
                self.assertEqual(snapshot["iceCandidates"]["ios"][-1]["candidate"], item["candidate"])
            duplicate_candidate = await node.call(
                "candidate", deviceId=tv_device, sessionId=sid, candidate=IOS_CANDIDATES[0]
            )
            self.assertEqual(duplicate_candidate["revision"], snapshot["revision"])
            self.assertEqual(len(duplicate_candidate["iceCandidates"]["ios"]), len(IOS_CANDIDATES))

            kotlin_signaling = await kotlin.call("hub_get_signaling", sessionId=sid)
            self.assertEqual(kotlin_signaling["offer"], offer_sdp)
            self.assertIsNone(kotlin_signaling["answer"])
            self.assertEqual(kotlin_signaling["revision"], duplicate_candidate["revision"])
            self.assertEqual(
                [c["candidate"] for c in kotlin_signaling["iosCandidates"]],
                [item["candidate"] for item in IOS_CANDIDATES],
            )
            self.assertEqual(kotlin_signaling["tvCandidates"], [])

            answer_sdp = receiver_answer_sdp()
            answer_snapshot = await kotlin.call("hub_post_answer", sessionId=sid, sdp=answer_sdp)
            self.assertEqual(answer_snapshot["answer"], answer_sdp)
            self.assertEqual(answer_snapshot["offer"], offer_sdp)
            self.assertEqual(answer_snapshot["revision"], kotlin_signaling["revision"] + 1)
            self.assertEqual(answer_snapshot["tvCandidates"], [])
            duplicate_answer = await kotlin.expect_error(
                "hub_post_answer", sessionId=sid, sdp=answer_sdp
            )
            self.assertEqual(duplicate_answer["kind"], "TrialTransportException")
            self.assertEqual(duplicate_answer["failure"], "HTTP")
            self.assertEqual(duplicate_answer["httpStatus"], 409)

            for index, item in enumerate(TV_CANDIDATES):
                candidate_snapshot = await kotlin.call(
                    "hub_post_candidate",
                    sessionId=sid,
                    candidate=item["candidate"],
                    sdpMid=item["sdpMid"],
                    sdpMLineIndex=item["sdpMLineIndex"],
                )
                self.assertEqual(len(candidate_snapshot["tvCandidates"]), index + 1)
                self.assertEqual(
                    candidate_snapshot["tvCandidates"][-1]["candidate"], item["candidate"]
                )
                self.assertEqual(candidate_snapshot["answer"], answer_sdp)

            sender_snapshot = await node.call("signaling", deviceId=tv_device, sessionId=sid)
            validated_snapshot = await node.call("validateSignaling", snapshot=sender_snapshot)
            self.assertTrue(validated_snapshot["ok"], validated_snapshot)
            self.assertEqual(sender_snapshot["offer"], offer_sdp)
            self.assertEqual(sender_snapshot["answer"], answer_sdp)
            self.assertEqual(
                [item["candidate"] for item in sender_snapshot["iceCandidates"]["tv"]],
                [item["candidate"] for item in TV_CANDIDATES],
            )
            answer_check = await node.call("validateSdp", sdp=answer_sdp, kind="answer")
            self.assertTrue(answer_check["ok"], answer_check)

            # Phone guard probe built by sender-core against real hub.
            guard_probe = await node.call(
                "guardProbe",
                deviceId=tv_device,
                sessionId=sid,
                identity=created["identity"],
                probeId="ios-1",
            )
            self.assertTrue(guard_probe["accepted"])
            self.assertEqual(guard_probe["state"], "active")
            self.assertEqual(guard_probe["sequence"], 1)
            assert_decision_allowed(
                guard_probe["response"],
                probe_id="ios-1",
                sequence=1,
                session_id=sid,
                owner_id=f"owner:{tv_room}",
                room_id=tv_room,
                device_id=created["identity"]["deviceId"],
                party="ios",
            )
            replay_phone = await node.call(
                "probe",
                deviceId=tv_device,
                sessionId=sid,
                identity=created["identity"],
                sequence=1,
                probeId="ios-replay",
            )
            self.assertEqual(
                replay_phone,
                {
                    "protocolVersion": "3.0",
                    "type": "mirroring.error",
                    "probeId": "ios-replay",
                    "code": "denied",
                },
            )
            phone_decision_2 = await node.call(
                "probe",
                deviceId=tv_device,
                sessionId=sid,
                identity=created["identity"],
                sequence=2,
                probeId="ios-2",
            )
            assert_decision_allowed(
                phone_decision_2,
                probe_id="ios-2",
                sequence=2,
                session_id=sid,
                owner_id=f"owner:{tv_room}",
                room_id=tv_room,
                device_id=created["identity"]["deviceId"],
                party="ios",
            )

            # TV probe via actual TrialHubClient.postProbe + WireDecisionMapper.
            tv_probe = await kotlin.call(
                "hub_post_probe", sessionId=sid, probeId="tv-1", sequence=1
            )
            self.assertEqual(tv_probe["kind"], "decision", tv_probe)
            self.assertEqual(tv_probe["sessionId"], sid)
            self.assertEqual(tv_probe["ownerId"], f"owner:{tv_room}")
            self.assertEqual(tv_probe["roomId"], tv_room)
            self.assertEqual(tv_probe["tvDeviceId"], tv_device)
            self.assertEqual(tv_probe["party"], "tv")
            self.assertEqual(tv_probe["state"], "active")
            self.assertIs(tv_probe["allowed"], True)
            self.assertEqual(tv_probe["reason"], "active")
            self.assertEqual(tv_probe["sequence"], 1)
            self.assertEqual(tv_probe["validForSeconds"], 5.0)
            self.assertEqual(tv_probe["checkIntervalSeconds"], 1.0)
            self.assertFalse(tv_probe["stopLocal"])
            self.assertFalse(tv_probe["clearFrame"])
            self.assertFalse(tv_probe["stopCapture"])
            self.assertFalse(tv_probe["freshnessWasOverdue"])
            self.assertFalse(tv_probe["autoRestart"])
            self.assertEqual(tv_probe["probeId"], "tv-1")

            replay_tv = await kotlin.call(
                "hub_post_probe", sessionId=sid, probeId="tv-replay", sequence=1
            )
            self.assertEqual(replay_tv, {"kind": "error", "probeId": "tv-replay", "code": "denied"})
            tv_probe_2 = await kotlin.call(
                "hub_post_probe", sessionId=sid, probeId="tv-2", sequence=2
            )
            self.assertEqual(tv_probe_2["kind"], "decision")
            self.assertIs(tv_probe_2["allowed"], True)
            self.assertEqual(tv_probe_2["sequence"], 2)

            # Phone teardown via actual sender API clears signaling and is terminal.
            stopped = await node.call("stop", deviceId=tv_device, sessionId=sid)
            self.assertEqual(stopped["state"], "stopped")
            self.assertEqual(stopped["stopReason"], "stopped_by_ios")
            self.assertTrue(stopped["stopRequired"])
            self.assertTrue(stopped["clearFrame"])
            self.assertTrue(stopped["stopCapture"])
            self.assertFalse(stopped["autoRestart"])
            self.assertTrue((await node.call("validateSession", payload=stopped))["ok"])
            self.assertIsNone(env.service.signaling.snapshot(sid))
            self.assertEqual(env.service.signaling.session_count(), 0)

            stopped_tv = await kotlin.call("hub_get_status", sessionId=sid)
            self.assertEqual(stopped_tv["state"], "stopped")
            self.assertEqual(stopped_tv["stopReason"], "stopped_by_ios")
            self.assertTrue(stopped_tv["stopRequired"])
            self.assertFalse(stopped_tv["mediaAllowed"])
            self.assertFalse(stopped_tv["autoRestart"])

            for action_cmd, args in (
                ("hub_get_signaling", {"sessionId": sid}),
                ("hub_post_answer", {"sessionId": sid, "sdp": answer_sdp}),
                ("hub_post_candidate", {
                    "sessionId": sid,
                    "candidate": TV_CANDIDATES[0]["candidate"],
                    "sdpMid": "0",
                    "sdpMLineIndex": 0,
                }),
            ):
                error = await kotlin.expect_error(action_cmd, **args)
                self.assertEqual(error["kind"], "TrialTransportException", error)
                self.assertEqual(error["failure"], "HTTP", error)
                self.assertEqual(error["httpStatus"], 409, error)

            self.assertEqual(
                (await node.expect_error("signaling", deviceId=tv_device, sessionId=sid))["status"], 409
            )
            self.assertEqual(
                (await node.expect_error("start", deviceId=tv_device, sessionId=sid))["status"], 409
            )
            stopped_probe = await kotlin.call(
                "hub_post_probe", sessionId=sid, probeId="tv-after-stop", sequence=3
            )
            self.assertEqual(stopped_probe["kind"], "decision", stopped_probe)
            self.assertIs(stopped_probe["allowed"], False)
            self.assertEqual(stopped_probe["state"], "stopped")
            self.assertEqual(stopped_probe["reason"], "stopped_by_ios")
            self.assertEqual(stopped_probe["validForSeconds"], 0.0)
            self.assertTrue(stopped_probe["stopLocal"])
            self.assertTrue(stopped_probe["clearFrame"])
            self.assertTrue(stopped_probe["stopCapture"])
            self.assertFalse(stopped_probe["autoRestart"])

            # Fresh session for Kotlin TrialHubClient.stopAction teardown.
            created_second = await node.call("create", deviceId=tv_device)
            sid2 = created_second["sessionId"]
            self.assertNotEqual(sid2, sid)
            await kotlin.call("hub_approve_physical", sessionId=sid2)
            await node.call("consent", deviceId=tv_device, sessionId=sid2)
            started_second = await node.call("start", deviceId=tv_device, sessionId=sid2)
            self.assertEqual(started_second["state"], "active")
            offer_second = await node.call(
                "offer", deviceId=tv_device, sessionId=sid2, sdp=offer_sdp
            )
            self.assertEqual(offer_second["offer"], offer_sdp)
            self.assertIsNotNone(env.service.signaling.snapshot(sid2))

            tv_teardown = await kotlin.call("hub_stop_action", sessionId=sid2, action="STOP")
            self.assertEqual(tv_teardown["state"], "stopped")
            self.assertEqual(tv_teardown["stopReason"], "stopped_by_tv")
            self.assertTrue(tv_teardown["stopRequired"])
            self.assertTrue(tv_teardown["clearFrame"])
            self.assertTrue(tv_teardown["stopCapture"])
            self.assertFalse(tv_teardown["autoRestart"])
            self.assertIsNone(env.service.signaling.snapshot(sid2))
            final_status = await node.call("status", deviceId=tv_device, sessionId=sid2)
            self.assertEqual(final_status["state"], "stopped")
            self.assertEqual(final_status["stopReason"], "stopped_by_tv")
            self.assertTrue((await node.call("validateSession", payload=final_status))["ok"])
            self.assertEqual(
                (await node.expect_error("signaling", deviceId=tv_device, sessionId=sid2))["status"], 409
            )
            self.assertEqual(
                (await node.expect_error("start", deviceId=tv_device, sessionId=sid2))["status"], 409
            )

            # No normal TV WSS connection was ever opened.
            self.assertEqual(env.server.hub.connections, {})
        finally:
            await self._close_drivers(node, kotlin)
            await env.stop()

    async def test_independent_rooms_and_wrong_room_denial(self) -> None:
        env = BootstrapHubEnv(enabled=True)
        await env.start()
        kotlin1 = KotlinDriver(env, env.root / "driver-tv1")
        kotlin2 = KotlinDriver(env, env.root / "driver-tv2")
        node = None
        try:
            await kotlin1.start()
            await kotlin2.start()
            paired1 = await bootstrap_tv(kotlin1, env, "חדר א")
            paired2 = await bootstrap_tv(kotlin2, env, "חדר ב")
            self.assertNotEqual(paired1["roomId"], paired2["roomId"])
            self.assertNotEqual(paired1["deviceId"], paired2["deviceId"])
            self.assertEqual(paired1["roomName"], "חדר א")
            self.assertEqual(paired2["roomName"], "חדר ב")
            self.assertNotEqual(paired1["identityFingerprint"], paired2["identityFingerprint"])

            owner1 = await pair_owner_phone(kotlin1, env, exercise_dismiss=False)
            owner2 = await pair_owner_phone(kotlin2, env, exercise_dismiss=False)
            self.assertEqual(owner1["grant"]["room"]["id"], paired1["roomId"])
            self.assertEqual(owner2["grant"]["room"]["id"], paired2["roomId"])

            node = NodeSenderDriver(env, owner1["cookie"])
            await node.start()
            auth1 = await node.call("auth")
            self.assertEqual(
                auth1["rooms"],
                [{
                    "deviceId": paired1["deviceId"],
                    "roomId": paired1["roomId"],
                    "roomName": "חדר א",
                }],
            )
            created = await node.call("create", deviceId=paired1["deviceId"])
            sid = created["sessionId"]
            await kotlin1.call("hub_approve_physical", sessionId=sid)
            await node.call("consent", deviceId=paired1["deviceId"], sessionId=sid)
            await node.call("start", deviceId=paired1["deviceId"], sessionId=sid)
            await node.call(
                "offer", deviceId=paired1["deviceId"], sessionId=sid, sdp=browser_offer_sdp()
            )

            # Room B TV mTLS identity cannot discover or touch room A's session.
            list2 = await kotlin2.call("hub_list_sessions")
            self.assertEqual(list2["sessions"], [])
            wrong_room_commands = [
                ("hub_get_status", {"sessionId": sid}),
                ("hub_approve_physical", {"sessionId": sid}),
                ("hub_get_signaling", {"sessionId": sid}),
                ("hub_post_answer", {"sessionId": sid, "sdp": receiver_answer_sdp()}),
                ("hub_post_candidate", {
                    "sessionId": sid,
                    "candidate": TV_CANDIDATES[0]["candidate"],
                    "sdpMid": "0",
                    "sdpMLineIndex": 0,
                }),
                ("hub_stop_action", {"sessionId": sid, "action": "STOP"}),
                ("hub_post_probe", {
                    "sessionId": sid,
                    "probeId": "tv2-wrong-room",
                    "sequence": 1,
                    "ownerId": f"owner:{paired2['roomId']}",
                    "roomId": paired2["roomId"],
                    "tvDeviceId": paired2["deviceId"],
                }),
            ]
            for cmd, args in wrong_room_commands:
                error = await kotlin2.expect_error(cmd, **args)
                self.assertEqual(error["kind"], "TrialTransportException", (cmd, error))
                self.assertEqual(error["failure"], "HTTP", (cmd, error))
                self.assertEqual(error["httpStatus"], 404, (cmd, error))

            # Room A TV still sees only its own session.
            list1 = await kotlin1.call("hub_list_sessions")
            self.assertEqual([s["sessionId"] for s in list1["sessions"]], [sid])

            # Room B owner phone cookie cannot use Room A's device/session routes.
            await node.reinit(owner2["cookie"])
            auth2 = await node.call("auth")
            self.assertEqual(
                auth2["rooms"],
                [{
                    "deviceId": paired2["deviceId"],
                    "roomId": paired2["roomId"],
                    "roomName": "חדר ב",
                }],
            )
            for cmd, args in (
                ("create", {"deviceId": paired1["deviceId"]}),
                ("status", {"deviceId": paired1["deviceId"], "sessionId": sid}),
                ("signaling", {"deviceId": paired1["deviceId"], "sessionId": sid}),
                ("offer", {
                    "deviceId": paired1["deviceId"],
                    "sessionId": sid,
                    "sdp": browser_offer_sdp(),
                }),
                ("stop", {"deviceId": paired1["deviceId"], "sessionId": sid}),
            ):
                error = await node.expect_error(cmd, **args)
                self.assertEqual(error["status"], 404, (cmd, error))

            # Room A owner cannot use Room B's device either.
            await node.reinit(owner1["cookie"])
            await node.call("auth")
            cross = await node.expect_error("create", deviceId=paired2["deviceId"])
            self.assertEqual(cross["status"], 404, cross)

            self.assertEqual(env.server.hub.connections, {})
        finally:
            await self._close_drivers(node, kotlin1, kotlin2)
            await env.stop()


if __name__ == "__main__":
    unittest.main()
