from __future__ import annotations

import json
from typing import Any, Awaitable, Callable

from aiohttp import web

from .util import ApiError, constant_time_equal
from .web import MAX_JSON_BYTES, apply_security_headers, error_response, json_response, read_json


class ConsoleWeb:
    def __init__(self, hub: Any) -> None:
        self.hub = hub
        self.contracts = hub.contracts

    def validate(self, ref: str, body: Any) -> None:
        if self.contracts.errors(ref, body):
            raise ApiError("invalid_request")

    def _require_console(self, request: web.Request) -> None:
        token = request.headers.get("X-Masach-Console-Session")
        if not token or not self.hub.console_token_valid(token):
            raise ApiError("unauthenticated")

    def app(self) -> web.Application:
        app = web.Application(middlewares=[self._console_middleware], client_max_size=MAX_JSON_BYTES)
        r = app.router
        r.add_post("/v1/console/invitations", self.handle_invitation)
        r.add_get("/v1/console/pairing-claims", self.handle_pending)
        r.add_post("/v1/console/pairing-claims/{claimId}/decision", self.handle_decision)
        r.add_post("/v1/console/devices/{deviceId}/revoke", self.handle_device_revoke)
        r.add_delete("/v1/devices/{id}/grants/{grantId}", self.handle_grant_delete)
        r.add_route("*", "/{tail:.*}", self.handle_fallback)
        return app

    @web.middleware
    async def _console_middleware(
        self,
        request: web.Request,
        handler: Callable[[web.Request], Awaitable[web.StreamResponse]],
    ) -> web.StreamResponse:
        try:
            if request.method == "OPTIONS":
                raise ApiError("method_not_allowed", status=405)
            resp = await handler(request)
        except ApiError as err:
            resp = error_response(err)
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
            resp = error_response(ApiError(code, status=exc.status if exc.status >= 400 else 400))
        except Exception:
            resp = error_response(ApiError("internal_error", status=500))
        apply_security_headers(resp)
        return resp

    async def handle_invitation(self, request: web.Request) -> web.Response:
        self._require_console(request)
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/ConsoleInvitationRequest", body)
        result = await self.hub.console_create_invitation(body)
        return json_response(result, status=201)

    async def handle_pending(self, request: web.Request) -> web.Response:
        self._require_console(request)
        return json_response(await self.hub.console_list_claims())

    async def handle_decision(self, request: web.Request) -> web.Response:
        self._require_console(request)
        body = await read_json(request)
        self.validate("pairing.schema.json#/$defs/PairingDecisionRequest", body)
        result = await self.hub.console_decide_claim(request.match_info["claimId"], body)
        return json_response(result)

    async def handle_device_revoke(self, request: web.Request) -> web.Response:
        self._require_console(request)
        result = await self.hub.console_revoke_device(request.match_info["deviceId"])
        return json_response(result)

    async def handle_grant_delete(self, request: web.Request) -> web.Response:
        self._require_console(request)
        result = await self.hub.revoke_grant_console(request.match_info["id"], request.match_info["grantId"])
        return json_response(result)

    async def handle_fallback(self, request: web.Request) -> web.StreamResponse:
        raise ApiError("not_found")
