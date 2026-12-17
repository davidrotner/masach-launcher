from __future__ import annotations

import asyncio
import json
import socket
import ssl
import tempfile
from pathlib import Path
from typing import Any

import aiohttp
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, utils

from hub.config import HubConfig, Timing
from hub.crypto import b64url_encode, pairing_transcript
from hub.server import HubServer
from hub.tls_dev import generate_test_pki

COOKIE_NAME = "__Host-masach_session"


def free_port() -> int:
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def gen_key_jwk() -> tuple[ec.EllipticCurvePrivateKey, dict[str, str]]:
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
    r, s = utils.decode_dss_signature(der)
    return {"alg": "ES256", "signature": b64url_encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))}


def default_capabilities() -> dict[str, Any]:
    return {
        "supportedActions": [
            "nav.left", "nav.right", "nav.up", "nav.down",
            "select", "back", "openApp", "openLink", "stopPlayback",
        ],
        "link": {
            "serviceAppRouting": True,
            "builtInPlayer": True,
            "externalBrowser": True,
            "headPreflight": True,
            "rangePreflight": True,
        },
        "updates": {
            "supported": True,
            "modes": ["manual", "check_notify", "check_auto_download"],
            "tvOnlyInstallApproval": True,
        },
        "profile": {"etag": True, "revision": True},
    }


def local_2_1_capabilities() -> dict[str, Any]:
    caps = default_capabilities()
    caps["supportedActions"] = caps["supportedActions"] + ["field.type"]
    caps["localFieldTyping"] = {
        "supported": True,
        "fieldTokens": ["nickname"],
        "maxTextLength": 32,
    }
    caps["homeScreenshot"] = {
        "supported": True,
        "format": "png",
        "maxBytes": 4194304,
        "maxWidth": 4096,
        "maxHeight": 4096,
        "requiresPhysicalApprovalPerCapture": True,
        "homeWindowOnly": True,
    }
    return caps


def state_payload(
    device_id: str,
    instance_id: str,
    *,
    revision: int = 1,
    foreground: str = "home",
    remote_status: str = "active",
    accepting: bool = True,
    reason: str | None = None,
    local_active: bool = False,
    approval_kind: str | None = None,
    playback: dict[str, Any] | None = None,
    profile_revision: int = 0,
    profile_locked: bool | None = None,
    capabilities: dict[str, Any] | None = None,
    local_field: dict[str, Any] | None = None,
    include_local_field: bool = False,
) -> dict[str, Any]:
    if playback is None:
        playback = {
            "status": "idle", "route": None, "requestId": None,
            "errorCode": None, "firstFrameAt": None,
            "updatedAt": "2026-12-16T10:00:00Z",
        }
    state: dict[str, Any] = {
        "stateRevision": revision,
        "reportedAt": "2026-12-16T10:00:00Z",
        "foreground": foreground,
        "remote": {
            "status": remote_status,
            "acceptingCommands": accepting,
            "reason": reason,
        },
        "playback": playback,
        "localApproval": {"active": local_active, "kind": approval_kind},
        "profileRevision": profile_revision,
        "capabilities": capabilities or default_capabilities(),
    }
    if local_field is not None or include_local_field:
        state["localField"] = local_field
    if profile_locked is not None:
        state["profileLocked"] = profile_locked
    return {
        "type": "state",
        "protocolVersion": "1.0",
        "deviceId": device_id,
        "instanceId": instance_id,
        "state": state,
    }


def home_state(device_id: str, instance_id: str, revision: int = 1, profile_revision: int = 0,
               profile_locked: bool | None = None) -> dict[str, Any]:
    return state_payload(
        device_id, instance_id, revision=revision, foreground="home",
        remote_status="active", accepting=True, reason=None,
        local_active=False, approval_kind=None,
        profile_revision=profile_revision, profile_locked=profile_locked,
    )


def modal_state(device_id: str, instance_id: str, revision: int, kind: str = "guest_link") -> dict[str, Any]:
    return state_payload(
        device_id, instance_id, revision=revision, foreground="approval_modal",
        remote_status="approval_modal", accepting=False, reason="approval_modal_active",
        local_active=True, approval_kind=kind,
    )


def paused_state(device_id: str, instance_id: str, revision: int, foreground: str = "external_app") -> dict[str, Any]:
    return state_payload(
        device_id, instance_id, revision=revision, foreground=foreground,
        remote_status="paused", accepting=False, reason="home_not_foreground",
        local_active=False, approval_kind=None,
    )


def hello_payload(device_id: str, instance_id: str, min_v: str = "1.0", max_v: str = "1.0",
                  state_revision: int = 1, capabilities: dict[str, Any] | None = None) -> dict[str, Any]:
    return {
        "type": "hello",
        "protocolVersion": "1.0",
        "supportedProtocol": {"min": min_v, "max": max_v},
        "instanceId": instance_id,
        "deviceId": device_id,
        "app": {
            "versionName": "2.0.0", "versionCode": 3,
            "channel": "stable", "gitRevision": "abcdef0",
        },
        "capabilities": capabilities or default_capabilities(),
        "stateRevision": state_revision,
        "sentAt": "2026-12-16T10:00:00Z",
    }


def heartbeat_payload(device_id: str, instance_id: str, state_revision: int = 1,
                      last_sequence: int = 0) -> dict[str, Any]:
    return {
        "type": "heartbeat",
        "protocolVersion": "1.0",
        "deviceId": device_id,
        "instanceId": instance_id,
        "sentAt": "2026-12-16T10:00:02Z",
        "stateRevision": state_revision,
        "lastAppliedSequence": last_sequence,
    }


def profile_result_payload(
    tv: dict[str, Any],
    request_id: str,
    *,
    status: str = "applied",
    revision: int | None = None,
    etag: str | None = None,
    rejection: dict[str, Any] | None = None,
    duplicate: bool = False,
) -> dict[str, Any]:
    if revision is None:
        revision = 1 if status == "applied" else 0
    if etag is None:
        etag = f'"masach-profile-v1:{revision}:owner"'
    return {
        "type": "profile.result",
        "protocolVersion": "1.0",
        "deviceId": tv["device_id"],
        "instanceId": tv["instance_id"],
        "requestId": request_id,
        "status": status,
        "completedAt": "2026-12-16T10:00:00.250Z",
        "duplicate": duplicate,
        "revision": revision,
        "etag": etag,
        "rejection": rejection,
    }


async def put_profile_acked(
    env: "HubEnv",
    tv: dict[str, Any],
    ws: Any,
    who: dict[str, Any],
    body: dict[str, Any],
    if_match: str | None,
    *,
    tv_status: str = "applied",
    tv_rejection: dict[str, Any] | None = None,
    tv_revision: int | None = None,
    tv_etag: str | None = None,
    send_ack: bool = True,
    timeout: float = 2.0,
) -> tuple[int, Any, dict[str, str], list[str]]:
    """Run PUT /profile while a synthetic TV receives profile.commit and acks.

    This is test-only; production hub never assumes an ack without the frame.
    """
    headers: dict[str, str] = {}
    if if_match is not None:
        headers["If-Match"] = if_match
    task = asyncio.create_task(env.request(
        "PUT", f"/v1/devices/{tv['device_id']}/profile",
        cookie=who["cookie"], origin=env.config.public_origin, csrf=who["csrf"],
        headers=headers, json_body=body,
    ))
    if not send_ack:
        return await asyncio.wait_for(task, timeout=timeout)
    msg = await ws.receive_json(timeout=timeout)
    assert msg.get("type") == "profile.commit", msg
    if send_ack:
        await ws.send_str(json.dumps(profile_result_payload(
            tv, msg["requestId"], status=tv_status, revision=tv_revision,
            etag=tv_etag, rejection=tv_rejection,
        ), ensure_ascii=False))
    return await asyncio.wait_for(task, timeout=timeout)


class HubEnv:
    def __init__(
        self,
        timing: Timing | None = None,
        remote_files: dict[str, str] | None = None,
        transfer_limits: Any = None,
    ) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-hub-test-")
        self.root = Path(self.tmp.name)
        self.pki = generate_test_pki(self.root / "pki")
        self.port = free_port()
        self.remote = self.root / "remote"
        self.remote.mkdir()
        files = remote_files or {
            "index.html": "<!doctype html><html lang='he' dir='rtl'><title>מסך</title><p>synthetic ui</p></html>",
            "app.js": "console.log('synthetic');",
            "pair.html": "<!doctype html><title>pair</title><p>pair synthetic</p>",
        }
        for name, content in files.items():
            path = self.remote / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        self.config = HubConfig(
            public_origin=f"https://localhost:{self.port}",
            bind_hosts=("127.0.0.1",),
            bind_port=self.port,
            data_dir=self.root / "data",
            remote_dir=self.remote,
            tls_cert=self.pki["server_cert"],
            tls_key=self.pki["server_key"],
            client_ca_cert=self.pki["ca_cert"],
            client_ca_key=self.pki["ca_key"],
            timing=timing or Timing(),
            transfer_limits=transfer_limits,
        )
        self.server = HubServer(self.config)
        self.base = f"https://localhost:{self.port}"
        self.browser_ssl = ssl.create_default_context(cafile=str(self.pki["ca_cert"]))
        self.http: aiohttp.ClientSession | None = None
        self.console_http: aiohttp.ClientSession | None = None
        self.console_token = self.config.effective_console_token_file.read_text(encoding="utf-8").strip()
        self.websockets: list[aiohttp.ClientWebSocketResponse] = []

    async def start(self) -> None:
        await self.server.start()
        self.http = aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar())
        self.console_http = aiohttp.ClientSession(
            connector=aiohttp.UnixConnector(path=str(self.config.effective_console_socket))
        )

    async def stop(self) -> None:
        for ws in self.websockets:
            try:
                if not ws.closed:
                    await ws.close()
            except Exception:
                pass
        self.websockets.clear()
        if self.http is not None:
            await self.http.close()
            self.http = None
        if self.console_http is not None:
            await self.console_http.close()
            self.console_http = None
        await self.server.stop()
        self.tmp.cleanup()

    async def __aenter__(self) -> "HubEnv":
        await self.start()
        return self

    async def __aexit__(self, exc_type, exc, tb) -> None:
        await self.stop()

    async def request(
        self,
        method: str,
        path: str,
        *,
        ssl_ctx: ssl.SSLContext | None = None,
        cookie: str | None = None,
        headers: dict[str, str] | None = None,
        json_body: Any | None = None,
        origin: str | None = None,
        csrf: str | None = None,
        raw_data: bytes | None = None,
        content_type: str | None = None,
    ) -> tuple[int, Any, dict[str, str], list[str]]:
        assert self.http is not None
        hdrs = dict(headers or {})
        if cookie is not None:
            hdrs["Cookie"] = f"{COOKIE_NAME}={cookie}"
        if origin is not None:
            hdrs["Origin"] = origin
        if csrf is not None:
            hdrs["X-Masach-CSRF"] = csrf
        kwargs: dict[str, Any] = {"headers": hdrs, "ssl": ssl_ctx or self.browser_ssl}
        if raw_data is not None:
            kwargs["data"] = raw_data
            if content_type:
                kwargs["headers"]["Content-Type"] = content_type
        elif json_body is not None:
            kwargs["json"] = json_body
        async with self.http.request(method, self.base + path, **kwargs) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return resp.status, body, resp.headers.copy(), resp.headers.getall("Set-Cookie", [])

    async def console(self, method: str, path: str, *, json_body: Any | None = None,
                      token: str | None = None) -> tuple[int, Any, dict[str, str]]:
        assert self.console_http is not None
        headers = {"X-Masach-Console-Session": token if token is not None else self.console_token}
        kwargs: dict[str, Any] = {"headers": headers}
        if json_body is not None:
            kwargs["json"] = json_body
        async with self.console_http.request(method, "http://localhost" + path, **kwargs) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return resp.status, body, resp.headers.copy()

    async def enroll_tv(self, room_name: str, instance_id: str = "instance_tv_0001") -> dict[str, Any]:
        status, inv, _ = await self.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": room_name,
        })
        assert status == 201, (status, inv)
        tv_key, tv_jwk = gen_key_jwk()
        status, ch, _, _ = await self.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "tv_claim",
        })
        assert status == 201, (status, ch)
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], inv["code"])
        claim_body = {
            "protocolVersion": "1.0",
            "kind": "tv",
            "code": inv["code"],
            "challengeId": ch["challengeId"],
            "clientPublicKey": tv_jwk,
            "proof": sign_proof(tv_key, transcript),
            "tvInfo": {"versionName": "2.0.0", "versionCode": 3, "channel": "stable", "gitRevision": "abcdef0"},
        }
        status, claim, _, _ = await self.request("POST", "/v1/pairings/claim", json_body=claim_body)
        assert status == 202, (status, claim)
        status, decision, _ = await self.console("POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision", json_body={
            "protocolVersion": "1.0", "decision": "approve", "verificationNumber": claim["verificationNumber"],
        })
        assert status == 200, (status, decision)
        status, st, _, _ = await self.request("POST", f"/v1/pairings/claims/{claim['claimId']}/status", json_body={
            "protocolVersion": "1.0", "pollSecret": claim["pollSecret"],
        })
        assert status == 200 and st["status"] == "approved", (status, st)
        enrollment = st["enrollment"]
        folder = self.root / ("tv_" + enrollment["deviceId"])
        folder.mkdir(exist_ok=True)
        cert_path = folder / "client_cert.pem"
        key_path = folder / "client_key.pem"
        cert_path.write_text(enrollment["certificateChainPem"][0], encoding="ascii")
        key_path.write_bytes(tv_key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
        ))
        ssl_ctx = ssl.create_default_context(cafile=str(self.pki["ca_cert"]))
        ssl_ctx.load_cert_chain(str(cert_path), str(key_path))
        tv = {
            "device_id": enrollment["deviceId"],
            "room_id": enrollment["roomId"],
            "room_name": room_name,
            "enrollment": enrollment,
            "key": tv_key,
            "jwk": tv_jwk,
            "cert_path": cert_path,
            "key_path": key_path,
            "ssl": ssl_ctx,
            "instance_id": instance_id,
            "invitation": inv,
            "claim": claim,
        }
        tv["room"] = tv["room_id"]
        return tv

    async def open_tv_ws(self, tv: dict[str, Any], *, send_hello: bool = True,
                         send_state: bool = True, state_revision: int = 1,
                         profile_revision: int = 0,
                         capabilities: dict[str, Any] | None = None,
                         local_field: dict[str, Any] | None = None) -> aiohttp.ClientWebSocketResponse:
        assert self.http is not None
        ws = await self.http.ws_connect(f"wss://localhost:{self.port}/v1/tv", ssl=tv["ssl"])
        self.websockets.append(ws)
        if send_hello:
            await ws.send_str(json.dumps(hello_payload(
                tv["device_id"], tv["instance_id"], state_revision=state_revision, capabilities=capabilities
            )))
            ack = await ws.receive_json(timeout=3)
            assert ack["type"] == "hello.ack", ack
            tv["connection_id"] = ack["connectionId"]
        if send_hello and send_state:
            await ws.send_str(json.dumps(state_payload(
                tv["device_id"], tv["instance_id"], revision=state_revision,
                profile_revision=profile_revision, capabilities=capabilities,
                local_field=local_field, include_local_field=True,
            )))
            # A short yield lets server process state.
            import asyncio
            await asyncio.sleep(0.02)
        return ws

    async def pair_browser(self, tv: dict[str, Any], role: str = "room_owner", *,
                           with_origin: bool = True,
                           existing_cookie: str | None = None) -> dict[str, Any]:
        status, sess, _, _ = await self.request(
            "POST", "/v1/tv/pairing-sessions",
            ssl_ctx=tv["ssl"], json_body={"protocolVersion": "1.0", "requestedRole": role},
        )
        assert status == 201, (status, sess)
        key, jwk = gen_key_jwk()
        headers = {"Origin": self.config.public_origin} if with_origin else {}
        challenge_body = {"protocolVersion": "1.0", "purpose": "browser_claim"}
        status, ch, _, _ = await self.request("POST", "/v1/pairings/challenges", json_body=challenge_body, origin=self.config.public_origin)
        assert status == 201, (status, ch)
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], sess["code"])
        claim_body = {
            "protocolVersion": "1.0",
            "kind": "browser",
            "code": sess["code"],
            "challengeId": ch["challengeId"],
            "clientPublicKey": jwk,
            "proof": sign_proof(key, transcript),
        }
        status, claim, _, _ = await self.request(
            "POST", "/v1/pairings/claim", json_body=claim_body,
            origin=self.config.public_origin, cookie=existing_cookie,
        )
        assert status == 202, (status, claim)
        status, decision, _, _ = await self.request(
            "POST", f"/v1/tv/pairing-claims/{claim['claimId']}/decision",
            ssl_ctx=tv["ssl"], json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        assert status == 200, (status, decision)
        status, st, headers_out, set_cookies = await self.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
            origin=self.config.public_origin, cookie=existing_cookie,
        )
        assert status == 200 and st["status"] == "approved", (status, st)
        assert len(set_cookies) == 1, set_cookies
        cookie_header = set_cookies[0]
        cookie = cookie_header.split(";", 1)[0].split("=", 1)[1]
        # Fetch CSRF in memory via GET /v1/session.
        status, session_body, _, _ = await self.request("GET", "/v1/session", cookie=cookie)
        assert status == 200, (status, session_body)
        return {
            "cookie": cookie,
            "cookie_header": cookie_header,
            "csrf": session_body["csrfToken"],
            "session": session_body,
            "grant": st["grant"],
            "pairing_session": sess,
            "claim": claim,
            "browser_key": key,
            "browser_jwk": jwk,
        }
