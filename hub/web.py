from __future__ import annotations

import hashlib
import json
import mimetypes
import os
import re
import stat
from pathlib import Path
from typing import Any, Awaitable, Callable

from aiohttp import web

from .config import HubConfig
from .util import ApiError, constant_time_equal

MAX_JSON_BYTES = 65536
SCREENSHOT_UPLOAD_JSON_MAX_BYTES = 6 * 1024 * 1024
TRANSFER_STREAM_CHUNK_BYTES = 65536

PUBLIC_ASSET_ROOT_EXTENSIONS = frozenset({".js", ".css"})
PUBLIC_ASSET_SUBDIR_EXTENSIONS = {
    "fonts": frozenset({".ttf"}),
    "icons": frozenset({".png"}),
    "licenses": frozenset({".txt"}),
}
PUBLIC_STATIC_MIME_TYPES = {
    ".html": "text/html",
    ".webmanifest": "application/manifest+json",
    ".js": "text/javascript",
    ".css": "text/css",
    ".ttf": "font/ttf",
    ".png": "image/png",
    ".txt": "text/plain",
}

COOKIE_NAME = "__Host-masach_session"
CLEAR_SESSION_COOKIE = "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"

SECURITY_HEADERS = {
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "X-Frame-Options": "DENY",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=()",
    "Content-Security-Policy": (
        "default-src 'self'; script-src 'self'; style-src 'self'; "
        "img-src 'self' data:; font-src 'self'; connect-src 'self'; "
        "object-src 'none'; base-uri 'none'; frame-ancestors 'none'"
    ),
    "Strict-Transport-Security": "max-age=31536000",
}


def apply_security_headers(resp: web.StreamResponse) -> None:
    # Streaming responses set these before prepare(); headers are immutable
    # once prepared, so the middleware must not mutate them again.
    if getattr(resp, "prepared", False):
        return
    for k, v in SECURITY_HEADERS.items():
        resp.headers.setdefault(k, v)
    resp.headers["Cache-Control"] = "no-store"


def error_response(err: ApiError) -> web.Response:
    headers = dict(err.headers)
    if err.retry_after is not None:
        headers["Retry-After"] = str(max(1, min(3600, int(err.retry_after))))
    resp = web.json_response(
        err.body(),
        status=err.status,
        headers=headers,
        dumps=lambda obj: json.dumps(obj, ensure_ascii=False, separators=(",", ":")),
    )
    apply_security_headers(resp)
    return resp


def json_response(body: Any, status: int = 200, headers: dict[str, str] | None = None) -> web.Response:
    resp = web.json_response(
        body,
        status=status,
        headers=headers or {},
        dumps=lambda obj: json.dumps(obj, ensure_ascii=False, separators=(",", ":")),
    )
    apply_security_headers(resp)
    return resp


def _reject_constant(value: str) -> None:
    raise ValueError("invalid JSON constant")


async def read_json(request: web.Request, max_bytes: int = MAX_JSON_BYTES) -> dict[str, Any]:
    ctype = (request.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
    if ctype != "application/json":
        raise ApiError("unsupported_media_type", status=415)
    cl = request.headers.get("Content-Length")
    if cl is not None:
        try:
            if int(cl) > max_bytes:
                raise ApiError("payload_too_large", status=413)
        except ValueError:
            raise ApiError("invalid_request")
    # StreamReader.read(n) may return just the first TLS fragment.
    raw = bytearray()
    async for chunk in request.content.iter_chunked(min(65536, max_bytes + 1)):
        if len(raw) + len(chunk) > max_bytes:
            raise ApiError("payload_too_large", status=413)
        raw.extend(chunk)
    if not raw:
        raise ApiError("invalid_request")
    try:
        data = json.loads(raw.decode("utf-8"), parse_constant=_reject_constant)
    except Exception:
        raise ApiError("invalid_request")
    if not isinstance(data, dict):
        raise ApiError("invalid_request")
    return data


def _peer_cert_der(request: web.Request) -> bytes | None:
    transport = request.transport
    if transport is None:
        return None
    ssl_obj = transport.get_extra_info("ssl_object")
    if ssl_obj is None:
        return None
    try:
        return ssl_obj.getpeercert(binary_form=True)
    except Exception:
        return None


def _has_console_header(request: web.Request) -> bool:
    return "X-Masach-Console-Session" in request.headers


def _known_network_path(path: str) -> bool:
    patterns = [
        r"/v1/session", r"/v1/devices",
        r"/v1/devices/[^/]+",
        r"/v1/devices/[^/]+/home",
        r"/v1/devices/[^/]+/volume",
        r"/v1/devices/[^/]+/commands",
        r"/v1/devices/[^/]+/commands/[^/]+",
        r"/v1/devices/[^/]+/screenshots",
        r"/v1/devices/[^/]+/screenshots/[^/]+",
        r"/v1/devices/[^/]+/screenshots/[^/]+/content",
        r"/v1/devices/[^/]+/transfers",
        r"/v1/transfers/[^/]+",
        r"/v1/transfers/[^/]+/complete",
        r"/v1/transfers/[^/]+/content",
        r"/v1/tv/transfers/approvals/[^/]+",
        r"/v1/devices/[^/]+/profile",
        r"/v1/devices/[^/]+/profile/copy-preview",
        r"/v1/devices/[^/]+/profile/copy",
        r"/v1/devices/[^/]+/apps",
        r"/v1/devices/[^/]+/grants",
        r"/v1/devices/[^/]+/grants/[^/]+",
        r"/v1/devices/[^/]+/updates",
        r"/v1/devices/[^/]+/updates/commands",
        r"/v1/devices/[^/]+/updates/commands/[^/]+",
        r"/v1/pairings/challenges", r"/v1/pairings/claim",
        r"/v1/pairings/claims/[^/]+/status",
        r"/v1/tv", r"/v1/tv/pairing-sessions",
        r"/v1/tv/pairing-sessions/[^/]+",
        r"/v1/tv/pairing-claims/[^/]+/decision",
        r"/v1/tv/certificates/renew",
        r"/v1/tv/certificates/renewal-challenges",
        r"/v1/tv/screenshots/[^/]+",
    ]
    return any(re.fullmatch(p, path) for p in patterns)


def _safe_static_parts(rel: str) -> tuple[str, ...] | None:
    if not rel or "\x00" in rel or "\\" in rel:
        return None
    parts = rel.split("/")
    if any(part in ("", ".", "..") or part.startswith(".") for part in parts):
        return None
    return tuple(parts)


def _is_public_asset_parts(parts: tuple[str, ...]) -> bool:
    if len(parts) == 2 and parts[0] == "assets":
        return Path(parts[1]).suffix.lower() in PUBLIC_ASSET_ROOT_EXTENSIONS
    if len(parts) == 3 and parts[0] == "assets":
        allowed = PUBLIC_ASSET_SUBDIR_EXTENSIONS.get(parts[1])
        return allowed is not None and Path(parts[2]).suffix.lower() in allowed
    return False


def _regular_file_without_symlinks(remote: Path, parts: tuple[str, ...]) -> Path | None:
    try:
        base = remote.resolve(strict=False)
    except OSError:
        return None
    current = base
    for index, part in enumerate(parts):
        current = current / part
        try:
            entry = os.lstat(current)
        except OSError:
            return None
        if stat.S_ISLNK(entry.st_mode):
            return None
        if index < len(parts) - 1:
            if not stat.S_ISDIR(entry.st_mode):
                return None
        elif not stat.S_ISREG(entry.st_mode):
            return None
    try:
        current.relative_to(base)
    except ValueError:
        return None
    return current


class NetworkWeb:
    def __init__(self, hub: Any, config: HubConfig) -> None:
        self.hub = hub
        self.config = config
        self.contracts = hub.contracts

    def validate(self, ref: str, body: Any) -> None:
        if self.contracts.errors(ref, body):
            raise ApiError("invalid_request")

    async def _browser_ctx(
        self,
        request: web.Request,
        *,
        mutation: bool = False,
        require_csrf: bool = False,
    ) -> dict[str, Any]:
        token = request.cookies.get(COOKIE_NAME)
        if not token:
            raise ApiError("unauthenticated")
        ctx = await self.hub.authenticate_session(token)
        if mutation:
            origin = request.headers.get("Origin")
            if origin is None or origin != self.config.public_origin:
                raise ApiError("origin_not_allowed")
        if require_csrf:
            csrf = request.headers.get("X-Masach-CSRF")
            if not constant_time_equal(csrf, ctx["session"]["csrf_token"]):
                raise ApiError("csrf_invalid")
        return ctx

    async def _tv_device(self, request: web.Request, *, allow_recovery: bool = False) -> dict[str, Any]:
        der = _peer_cert_der(request)
        fingerprint = hashlib.sha256(der).hexdigest() if der else None
        return self.hub.authenticate_tv(fingerprint, allow_recovery=allow_recovery)

    @staticmethod
    def _origin_present(request: web.Request) -> bool:
        origin = request.headers.get("Origin")
        return origin is not None and origin != ""

    def app(self) -> web.Application:
        web_app = web.Application(middlewares=[self._network_middleware], client_max_size=SCREENSHOT_UPLOAD_JSON_MAX_BYTES)
        r = web_app.router
        r.add_get("/v1/session", self.handle_session)
        r.add_delete("/v1/session", self.handle_session_delete)
        r.add_get("/v1/devices", self.handle_devices)
        r.add_get("/v1/devices/{id}", self.handle_device)
        r.add_post("/v1/devices/{id}/home", self.handle_home)
        r.add_post("/v1/devices/{id}/volume", self.handle_volume)
        r.add_post("/v1/devices/{id}/commands", self.handle_command_submit)
        r.add_get("/v1/devices/{id}/commands/{requestId}", self.handle_command_status)
        r.add_post("/v1/devices/{id}/screenshots", self.handle_screenshot_request)
        r.add_get("/v1/devices/{id}/screenshots/{requestId}", self.handle_screenshot_status)
        r.add_get("/v1/devices/{id}/screenshots/{requestId}/content", self.handle_screenshot_content)
        r.add_get("/v1/devices/{id}/profile", self.handle_profile_get)
        r.add_put("/v1/devices/{id}/profile", self.handle_profile_put)
        r.add_post("/v1/devices/{id}/profile/copy-preview", self.handle_profile_copy_preview)
        r.add_post("/v1/devices/{id}/profile/copy", self.handle_profile_copy)
        r.add_get("/v1/devices/{id}/apps", self.handle_apps_get)
        r.add_get("/v1/devices/{id}/grants", self.handle_grants_get)
        r.add_delete("/v1/devices/{id}/grants/{grantId}", self.handle_grant_delete)
        r.add_get("/v1/devices/{id}/updates", self.handle_updates_get)
        r.add_post("/v1/devices/{id}/updates/commands", self.handle_update_submit)
        r.add_get("/v1/devices/{id}/updates/commands/{requestId}", self.handle_update_status)
        r.add_post("/v1/devices/{id}/transfers", self.handle_transfer_create)
        r.add_get("/v1/transfers/{id}", self.handle_transfer_status)
        r.add_put("/v1/transfers/{id}", self.handle_transfer_chunk)
        r.add_delete("/v1/transfers/{id}", self.handle_transfer_cancel)
        r.add_post("/v1/transfers/{id}/complete", self.handle_transfer_complete)
        r.add_get("/v1/transfers/{id}/content", self.handle_transfer_content)
        r.add_post("/v1/tv/transfers/approvals/{requestId}", self.handle_tv_transfer_approval)
        r.add_post("/v1/pairings/challenges", self.handle_challenge)
        r.add_post("/v1/pairings/claim", self.handle_claim)
        r.add_post("/v1/pairings/claims/{claimId}/status", self.handle_claim_status)
        r.add_get("/v1/tv", self.handle_tv_ws)
        r.add_post("/v1/tv/pairing-sessions", self.handle_tv_pairing_session)
        r.add_get("/v1/tv/pairing-sessions/{pairingSessionId}", self.handle_tv_pairing_session_get)
        r.add_post("/v1/tv/pairing-claims/{claimId}/decision", self.handle_tv_pairing_decision)
        r.add_post("/v1/tv/certificates/renewal-challenges", self.handle_tv_renewal_challenge)
        r.add_post("/v1/tv/certificates/renew", self.handle_tv_renew)
        r.add_post("/v1/tv/screenshots/{requestId}", self.handle_tv_screenshot_upload)
        r.add_route("*", "/{tail:.*}", self.handle_fallback)
        if self.config.mirroring_trial_enabled:
            # Explicit opt-in only (default False): installs the 3.0
            # control-plane routes and the narrow same-origin Safari sender
            # file allowlist before the app is started.
            from .mirroring.trial import install_mirroring_trial

            install_mirroring_trial(web_app, self.hub, self.config)
        return web_app

    @web.middleware
    async def _network_middleware(
        self,
        request: web.Request,
        handler: Callable[[web.Request], Awaitable[web.StreamResponse]],
    ) -> web.StreamResponse:
        from .transfers.models import TransferError
        try:
            # TLS-only network listener.
            if not request.secure:
                raise ApiError("forbidden", status=403)
            host = request.headers.get("Host")
            if not host or host != self.config.expected_host:
                raise ApiError("host_not_allowed")
            origin = request.headers.get("Origin")
            if origin is not None and origin != self.config.public_origin:
                raise ApiError("origin_not_allowed")
            if request.method == "OPTIONS":
                raise ApiError("method_not_allowed", status=405)
            # Console transport is forbidden on the network listener even if a
            # console-looking header is supplied.
            if _has_console_header(request) and request.path.startswith("/v1/console/"):
                raise ApiError("not_found")
            resp = await handler(request)
        except ApiError as err:
            resp = error_response(err)
        except TransferError as err:
            details = dict(err.details) if isinstance(err.details, dict) else {}
            details.setdefault("reason", err.reason)
            resp = error_response(
                ApiError(err.code, status=err.status, details=details or None)
            )
        except web.HTTPException as exc:
            code = {
                400: "invalid_request",
                401: "unauthenticated",
                403: "forbidden",
                404: "not_found",
                405: "method_not_allowed",
                413: "payload_too_large",
                415: "unsupported_media_type",
                429: "rate_limited",
            }.get(exc.status, "invalid_request")
            err = ApiError(code, status=exc.status if exc.status >= 400 else 400)
            resp = error_response(err)
        except Exception:
            resp = error_response(ApiError("internal_error", status=500))
        apply_security_headers(resp)
        return resp

    # ---------------- routes ----------------
    async def handle_session(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        headers = self.hub.refresh_owner_cookie(ctx, request.cookies[COOKIE_NAME])
        return json_response(await self.hub.get_session(ctx), headers=headers)

    async def handle_session_delete(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await self.hub.logout_session(ctx)
        return json_response(body, headers={"Set-Cookie": CLEAR_SESSION_COOKIE})

    async def handle_devices(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        return json_response(await self.hub.list_devices(ctx))

    async def handle_device(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        return json_response(await self.hub.get_device(ctx, request.match_info["id"]))

    async def handle_home(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        if body not in ({"mode": "wake"}, {"mode": "home"}, {"mode": "sleep"}):
            raise ApiError("invalid_request")
        await self.hub.request_home(ctx, request.match_info["id"], body["mode"])
        return json_response({"status": "sent"}, status=202)

    async def handle_volume(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        if body not in ({"key": "up"}, {"key": "down"}, {"key": "mute"}):
            raise ApiError("invalid_request")
        await self.hub.request_volume(ctx, request.match_info["id"], body["key"])
        return json_response({"status": "sent"}, status=202)

    async def handle_command_submit(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        self.validate("command.schema.json#/$defs/CommandRequest", body)
        status, receipt = await self.hub.submit_command(ctx, request.match_info["id"], body)
        return json_response(receipt, status=status)

    async def handle_screenshot_request(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        self.validate("screenshot.schema.json#/$defs/ScreenshotRequest", body)
        status, receipt = await self.hub.request_screenshot(ctx, request.match_info["id"], body)
        return json_response(receipt, status=status)

    async def handle_screenshot_status(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        result = await self.hub.get_screenshot_status(ctx, request.match_info["id"], request.match_info["requestId"])
        return json_response(result)

    async def handle_screenshot_content(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        result = await self.hub.get_screenshot_content(ctx, request.match_info["id"], request.match_info["requestId"])
        return json_response(result)

    async def handle_tv_screenshot_upload(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request)
        body = await read_json(request, max_bytes=SCREENSHOT_UPLOAD_JSON_MAX_BYTES)
        self.validate("screenshot.schema.json#/$defs/ScreenshotUploadRequest", body)
        result = await self.hub.upload_screenshot(device, request.match_info["requestId"], body)
        return json_response(result)

    async def handle_command_status(self, request: web.Request) -> web.Response:
        token = request.cookies.get(COOKIE_NAME)
        if not token:
            raise ApiError("unauthenticated")
        try:
            ctx: dict[str, Any] | None = await self.hub.authenticate_session(token)
        except ApiError as err:
            if err.code != "session_expired":
                raise
            ctx = None
        return json_response(await self.hub.get_command_status(
            ctx, request.match_info["id"], request.match_info["requestId"],
            session_token=token,
        ))

    async def handle_profile_get(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        body, etag = await self.hub.get_profile(ctx, request.match_info["id"])
        return json_response(body, headers={"ETag": etag})

    async def handle_profile_put(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        self.validate("profile.schema.json#/$defs/ProfileWriteRequest", body)
        if_match = request.headers.get("If-Match")
        result, etag = await self.hub.put_profile(ctx, request.match_info["id"], if_match, body)
        return json_response(result, headers={"ETag": etag})

    async def handle_profile_copy_preview(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        self.validate("profile.schema.json#/$defs/ProfileCopyPreviewRequest", body)
        result = await self.hub.copy_profile_preview(ctx, request.match_info["id"], body)
        return json_response(result)

    async def handle_profile_copy(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        self.validate("profile.schema.json#/$defs/ProfileCopyCommitRequest", body)
        if_match = request.headers.get("If-Match")
        result, etag = await self.hub.copy_profile(ctx, request.match_info["id"], if_match, body)
        return json_response(result, headers={"ETag": etag})

    async def handle_apps_get(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        return json_response(await self.hub.get_app_catalog(ctx, request.match_info["id"]))

    async def handle_grants_get(self, request: web.Request) -> web.Response:
        if request.cookies.get("__Host-masach_session"):
            ctx = await self._browser_ctx(request)
            return json_response(await self.hub.list_grants_browser(ctx, request.match_info["id"]))
        device = await self._tv_device(request)
        return json_response(await self.hub.list_grants_tv(device, request.match_info["id"]))

    async def handle_grant_delete(self, request: web.Request) -> web.Response:
        if request.cookies.get("__Host-masach_session"):
            ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
            body = await self.hub.revoke_grant_browser(ctx, request.match_info["id"], request.match_info["grantId"])
            return json_response(body)
        device = await self._tv_device(request)
        body = await self.hub.revoke_grant_tv(device, request.match_info["id"], request.match_info["grantId"])
        return json_response(body)

    async def handle_updates_get(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        return json_response(await self.hub.get_updates(ctx, request.match_info["id"]))

    async def handle_update_submit(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        self.validate("update.schema.json#/$defs/UpdateCommandRequest", body)
        status, receipt = await self.hub.submit_update_command(ctx, request.match_info["id"], body)
        return json_response(receipt, status=status)

    async def handle_update_status(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        return json_response(await self.hub.get_update_command_status(ctx, request.match_info["id"], request.match_info["requestId"]))

    async def handle_challenge(self, request: web.Request) -> web.Response:
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/PairingChallengeRequest", body)
        result = await self.hub.create_challenge(body, self._origin_present(request))
        return json_response(result, status=201)

    async def handle_claim(self, request: web.Request) -> web.Response:
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/PairingClaimRequest", body)
        status, result = await self.hub.claim_pairing(
            body, self._origin_present(request), session_token=request.cookies.get(COOKIE_NAME)
        )
        return json_response(result, status=status)

    async def handle_claim_status(self, request: web.Request) -> web.Response:
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/PairingClaimStatusRequest", body)
        result, headers = await self.hub.claim_status(
            request.match_info["claimId"], body["pollSecret"], self._origin_present(request),
            session_token=request.cookies.get(COOKIE_NAME),
        )
        return json_response(result, headers=headers)

    async def handle_tv_ws(self, request: web.Request) -> web.StreamResponse:
        device = await self._tv_device(request)
        upgrade = (request.headers.get("Upgrade") or "").lower()
        if upgrade != "websocket":
            resp = error_response(ApiError("invalid_request", status=426))
            resp.headers["Upgrade"] = "websocket"
            return resp
        ws = web.WebSocketResponse(heartbeat=None, max_msg_size=65536, autoping=True)
        await ws.prepare(request)
        await self.hub.run_tv_socket(ws, device)
        return ws

    async def handle_tv_pairing_session(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request)
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/TvPairingSessionRequest", body)
        result = await self.hub.tv_create_pairing_session(device, body)
        return json_response(result, status=201)

    async def handle_tv_pairing_session_get(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request)
        result = await self.hub.tv_get_pairing_session(device, request.match_info["pairingSessionId"])
        return json_response(result)

    async def handle_tv_pairing_decision(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request)
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/TvPairingDecisionRequest", body)
        result = await self.hub.tv_decide_pairing_claim(device, request.match_info["claimId"], body)
        return json_response(result)

    async def handle_tv_renewal_challenge(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request, allow_recovery=True)
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/TvCertificateRenewalChallengeRequest", body)
        result = await self.hub.tv_create_renewal_challenge(device, body)
        return json_response(result, status=201)

    async def handle_tv_renew(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request, allow_recovery=True)
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/TvCertificateRenewalRequest", body)
        result = await self.hub.tv_renew_certificate(device, body)
        return json_response(result)

    # ---------------- Transfers 2.2 (JPEG/PNG + verified MP4) ----------------
    async def handle_transfer_create(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        result = await self.hub.transfers.create_transfer(
            ctx, request.match_info["id"], body
        )
        return json_response(result, status=201)

    async def handle_transfer_status(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request)
        result = self.hub.transfers.get_status(ctx, request.match_info["id"])
        return json_response(result)

    async def handle_transfer_chunk(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        ctype = (request.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
        if ctype != "application/octet-stream":
            raise ApiError("unsupported_media_type", status=415)
        max_chunk = self.hub.transfers.max_chunk_bytes
        content_length = request.headers.get("Content-Length")
        if content_length is not None:
            try:
                if int(content_length) > max_chunk:
                    raise ApiError("payload_too_large", status=413)
            except ValueError:
                raise ApiError("invalid_request")
        chunks: list[bytes] = []
        total = 0
        while total <= max_chunk:
            piece = await request.content.read(max_chunk + 1 - total)
            if not piece:
                break
            chunks.append(piece)
            total += len(piece)
        raw = b"".join(chunks)
        if len(raw) > max_chunk:
            raise ApiError("payload_too_large", status=413)
        result = self.hub.transfers.put_chunk(
            ctx,
            request.match_info["id"],
            request.headers.get("Content-Range"),
            request.headers.get("X-Masach-Chunk-SHA256"),
            raw,
        )
        return json_response(result)

    async def handle_transfer_cancel(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        result = self.hub.transfers.cancel_transfer(ctx, request.match_info["id"])
        return json_response(result)

    async def handle_transfer_complete(self, request: web.Request) -> web.Response:
        ctx = await self._browser_ctx(request, mutation=True, require_csrf=True)
        body = await read_json(request)
        result = await self.hub.transfers.complete_transfer(
            ctx, request.match_info["id"], body
        )
        return json_response(result, status=202)

    async def handle_transfer_content(self, request: web.Request) -> web.StreamResponse:
        from .transfers.models import TransferError, parse_http_range

        device = await self._tv_device(request)
        content = self.hub.transfers.open_content_for_tv(
            device, request.match_info["id"]
        )
        total = content.size_bytes
        range_header = request.headers.get("Range")
        selected = None
        try:
            if range_header is not None:
                selected = parse_http_range(range_header, total)
        except TransferError:
            content.close()
            raise ApiError(
                "invalid_request",
                status=416,
                details={"reason": "range_not_satisfiable"},
                headers={
                    "Accept-Ranges": "bytes",
                    "Content-Range": f"bytes */{total}",
                },
            )
        if selected is None:
            status = 200
            offset = 0
            length = total
            headers = {
                "Content-Type": "application/octet-stream",
                "Content-Length": str(total),
                "Accept-Ranges": "bytes",
            }
        else:
            status = 206
            offset = selected.start
            length = selected.length
            headers = {
                "Content-Type": "application/octet-stream",
                "Content-Length": str(length),
                "Content-Range": (
                    f"bytes {selected.start}-{selected.end}/{total}"
                ),
                "Accept-Ranges": "bytes",
            }
        resp = web.StreamResponse(status=status, headers=headers)
        apply_security_headers(resp)
        delivered = False
        try:
            await resp.prepare(request)
            remaining = length
            position = offset
            while remaining > 0:
                piece = content.read(
                    position, min(TRANSFER_STREAM_CHUNK_BYTES, remaining)
                )
                if not piece:
                    break
                await resp.write(piece)
                position += len(piece)
                remaining -= len(piece)
            if remaining == 0:
                await resp.write_eof()
                delivered = True
        except Exception:
            # A mid-stream expiry/revoke/disconnect closes the connection
            # without consuming a guest receipt or leaking media details.
            return resp
        finally:
            content.close()
        if delivered:
            await self.hub.transfers.content_delivered(
                request.match_info["id"],
                device["id"],
                complete=(selected is None),
            )
        return resp

    async def handle_tv_transfer_approval(self, request: web.Request) -> web.Response:
        device = await self._tv_device(request)
        body = await read_json(request)
        self.validate(
            "transfer.schema.json#/$defs/TransferGuestApprovalDecisionRequest", body
        )
        result = self.hub.transfers.tv_decide_guest_approval(
            device, request.match_info["requestId"], body
        )
        return json_response(result)

    async def handle_fallback(self, request: web.Request) -> web.StreamResponse:
        path = request.path
        if path.startswith("/v1/"):
            if _known_network_path(path):
                raise ApiError("method_not_allowed", status=405)
            # Covers disabled 2.2 transfer paths and console paths on network.
            raise ApiError("not_found")
        if request.method not in ("GET", "HEAD"):
            raise ApiError("method_not_allowed", status=405)
        if path == "/pair" and request.query_string:
            raise ApiError("invalid_request")
        return self.serve_static(request)

    def serve_static(self, request: web.Request) -> web.StreamResponse:
        remote = self.config.remote_dir
        path = request.path
        if path in ("/", "/index.html"):
            parts = ("index.html",)
        elif path in ("/pair", "/pair/", "/pair.html"):
            pair = _regular_file_without_symlinks(remote, ("pair.html",))
            parts = ("pair.html",) if pair is not None else ("index.html",)
        elif path == "/manifest.webmanifest":
            parts = ("manifest.webmanifest",)
        elif path.startswith("/assets/"):
            rel_parts = _safe_static_parts(path[len("/assets/"):])
            if rel_parts is None:
                raise ApiError("not_found")
            parts = ("assets",) + rel_parts
            if not _is_public_asset_parts(parts):
                raise ApiError("not_found")
        else:
            raise ApiError("not_found")
        target = _regular_file_without_symlinks(remote, parts)
        if target is None:
            raise ApiError("not_found")
        data = target.read_bytes()
        if self.config.mirroring_trial_enabled and parts in (("index.html",), ("pair.html",)):
            data = data.replace(b"<body", b'<body data-mirroring="enabled"', 1)
        ctype = PUBLIC_STATIC_MIME_TYPES.get(target.suffix.lower())
        if ctype is None:
            ctype, _enc = mimetypes.guess_type(str(target))
        if ctype is None:
            ctype = "application/octet-stream"
        if ctype.startswith("text/") or ctype in (
            "application/javascript",
            "application/json",
            "application/manifest+json",
            "image/svg+xml",
        ):
            ctype = f"{ctype}; charset=utf-8"
        resp = web.Response(
            body=data if request.method != "HEAD" else b"",
            content_type=ctype.split(";")[0],
            charset="utf-8" if "charset=utf-8" in ctype else None,
        )
        apply_security_headers(resp)
        return resp
