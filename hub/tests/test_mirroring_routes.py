from __future__ import annotations

import asyncio
import json
import unittest
from pathlib import Path

from hub.mirroring import (
    MAX_TV_SESSION_LIST,
    MIRRORING_PROTOCOL_VERSION,
    SessionState,
    WireProbe,
    decode_decision,
    decode_error,
    encode_probe,
    install_mirroring_routes,
)
from hub.tests.support import HubEnv


class FakeMonotonicClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


def _decision(body: dict) -> dict:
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


def _error(body: dict) -> dict:
    encoded = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    decoded = decode_error(encoded)
    return {"probe_id": decoded.probe_id, "code": decoded.code}


def _probe_frame(identity: dict, sequence: int, probe_id: str | None = None, **overrides) -> bytes:
    values = {
        "probe_id": probe_id or f"probe-{identity['party']}-{sequence}",
        "session_id": identity["sessionId"],
        "owner_id": identity["ownerId"],
        "room_id": identity["roomId"],
        "party": identity["party"],
        "device_id": identity["deviceId"],
        "sequence": sequence,
    }
    values.update(overrides)
    return encode_probe(WireProbe(**values))


class MirroringRoutesDisabledTest(unittest.IsolatedAsyncioTestCase):
    async def test_default_hub_does_not_register_mirroring_routes(self) -> None:
        env = HubEnv()
        await env.start()
        try:
            tv = await env.enroll_tv("סלון")
            owner = await env.pair_browser(tv, "room_owner")
            status, body, _, _ = await env.request(
                "POST",
                f"/v1/devices/{tv['device_id']}/mirroring/sessions",
                cookie=owner["cookie"],
                origin=env.config.public_origin,
                csrf=owner["csrf"],
                json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
            )
            self.assertEqual(status, 404, body)
            status, body, _, _ = await env.request(
                "GET", "/v1/tv/mirroring/sessions", ssl_ctx=tv["ssl"]
            )
            self.assertEqual(status, 404, body)
        finally:
            await env.stop()


class MirroringRoutesTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        self.clock = FakeMonotonicClock()
        self.service = install_mirroring_routes(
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

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def _phone(
        self,
        method: str,
        path: str,
        *,
        who: dict | None = None,
        json_body: dict | None = None,
        raw_data: bytes | None = None,
        content_type: str | None = None,
        origin: str | None = "",
        csrf: str | None = "",
        headers: dict[str, str] | None = None,
    ):
        who = who or self.owner
        request_origin = self.env.config.public_origin if origin == "" else origin
        request_csrf = who["csrf"] if csrf == "" else csrf
        return await self.env.request(
            method,
            path,
            cookie=who["cookie"],
            origin=request_origin,
            csrf=request_csrf,
            json_body=json_body,
            raw_data=raw_data,
            content_type=content_type,
            headers=headers,
        )

    async def _tv(
        self,
        method: str,
        path: str,
        *,
        tv: dict | None = None,
        json_body: dict | None = None,
        raw_data: bytes | None = None,
        content_type: str | None = None,
    ):
        tv = tv or self.tv
        return await self.env.request(
            method,
            path,
            ssl_ctx=tv["ssl"],
            json_body=json_body,
            raw_data=raw_data,
            content_type=content_type,
        )

    async def _create(self, *, device_id: str | None = None, who: dict | None = None):
        did = device_id or self.tv["device_id"]
        return await self._phone(
            "POST",
            f"/v1/devices/{did}/mirroring/sessions",
            who=who,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )

    async def _start_active(
        self, *, device_id: str | None = None, tv: dict | None = None, who: dict | None = None
    ) -> tuple[str, dict, dict, dict]:
        tv = tv or self.tv
        who = who or self.owner
        did = device_id or tv["device_id"]
        status, created, _, _ = await self._create(device_id=did, who=who)
        self.assertEqual(status, 201, created)
        session_id = created["sessionId"]
        status, consented, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{did}/mirroring/sessions/{session_id}/consent",
            who=who,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True},
        )
        self.assertEqual(status, 200, consented)
        status, approved, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/approve",
            tv=tv,
            json_body={
                "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 200, approved)
        status, started, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{did}/mirroring/sessions/{session_id}/start",
            who=who,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 200, started)
        return session_id, started, created["identity"], approved["identity"]

    async def _wait_stopped(self, session_id: str, identity: dict) -> dict:
        for _ in range(200):
            try:
                snapshot = self.service.coordinator.get_session(
                    session_id=session_id,
                    owner_id=identity["ownerId"],
                    room_id=identity["roomId"],
                )
            except Exception:
                await asyncio.sleep(0.01)
                continue
            if snapshot.state is SessionState.STOPPED:
                return snapshot
            await asyncio.sleep(0.01)
        self.fail("mirroring session did not stop after revocation")

    async def test_installer_is_opt_in_single_install_and_routes_probe_no_media(self) -> None:
        with self.assertRaises(RuntimeError):
            install_mirroring_routes(
                self.env.server.network_app,
                self.env.server.hub,
                self.env.server.config,
            )
        # Source hygiene: no logging/print/media implementation in the route module.
        source = (
            Path(__file__).resolve().parents[1] / "mirroring" / "routes.py"
        ).read_text(encoding="utf-8")
        for forbidden in ("import logging", "logging.", "print(", "base64", "imageBase64"):
            self.assertNotIn(forbidden, source)
        self.assertIn("install_mirroring_routes", source)

    async def test_authentication_host_origin_csrf_role_device_and_phone_binding(self) -> None:
        env = self.env
        did = self.tv["device_id"]
        base = f"/v1/devices/{did}/mirroring/sessions"

        # Cookie/role/device binding cannot be supplied by the caller.
        status, body, _, _ = await env.request(
            "POST", base, json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION}
        )
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "unauthenticated")
        for who in (self.family, self.guest):
            status, body, _, _ = await self._phone(
                "POST", base, who=who, json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION}
            )
            self.assertEqual(status, 403, (who["grant"]["role"], body))
            self.assertEqual(body["error"]["code"], "forbidden")

        # Exact Host/Origin/CSRF checks and no bypass via body.
        status, body, _, _ = await self._phone(
            "POST",
            base,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
            headers={"Host": "evil.example"},
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "host_not_allowed")
        status, body, _, _ = await self._phone(
            "POST", base, json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION}, origin=None
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, _, _ = await self._phone(
            "POST",
            base,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
            origin="https://evil.example",
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, _, _ = await self._phone(
            "POST", base, json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION}, csrf=None
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")
        status, body, _, _ = await self._phone(
            "POST",
            base,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
            csrf="x" * 43,
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")

        extra_cases = [
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "role": "room_owner"},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "deviceId": did},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "ownerId": "owner:other"},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "media": "SECRET_SENTINEL"},
        ]
        for body_in in extra_cases:
            status, body, _, _ = await self._phone("POST", base, json_body=body_in)
            self.assertEqual(status, 400, body_in)
            self.assertEqual(body["error"]["code"], "invalid_request")
            self.assertNotIn("SECRET_SENTINEL", json.dumps(body, ensure_ascii=False))

        status, missing, _, _ = await self._phone(
            "POST",
            "/v1/devices/dev_missing_0001/mirroring/sessions",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 404, missing)

        status, created, _, _ = await self._create()
        self.assertEqual(status, 201, created)
        session_id = created["sessionId"]
        phone_identity = created["identity"]
        self.assertEqual(phone_identity["party"], "ios")
        self.assertEqual(phone_identity["roomId"], self.tv["room_id"])
        self.assertEqual(phone_identity["sessionId"], session_id)
        self.assertNotIn(self.owner["cookie"], json.dumps(created))
        self.assertNotIn(self.owner["csrf"], json.dumps(created))
        self.assertEqual(created["state"], "pending_approval")
        self.assertFalse(created["tvPhysicalApproved"])
        self.assertFalse(created["iosConsentGranted"])
        self.assertFalse(created["canStart"])
        self.assertFalse(created["mediaAllowed"])
        self.assertTrue(created["stopRequired"])
        self.assertTrue(created["clearFrame"])
        self.assertTrue(created["stopCapture"])
        self.assertFalse(created["autoRestart"])
        self.assertFalse(created["constraints"]["hubTransportsMedia"])
        self.assertFalse(created["constraints"]["recording"])
        self.assertFalse(created["constraints"]["microphone"])
        self.assertFalse(created["constraints"]["camera"])

        # Family sees no owner status; another owner browser is not this exact phone.
        other_owner = await env.pair_browser(self.tv, "room_owner")
        status, body, _, _ = await self._phone(
            "GET", f"{base}/{session_id}", who=self.family
        )
        self.assertEqual(status, 403, body)
        status, body, _, _ = await self._phone(
            "GET", f"{base}/{session_id}", who=other_owner
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/consent",
            who=other_owner,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True},
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/start",
            who=other_owner,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 404, body)

        # Phone cookie cannot claim physical TV approval; TV mTLS cannot act as phone.
        approve_body = {
            "protocolVersion": MIRRORING_PROTOCOL_VERSION,
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        }
        status, body, _, _ = await self._phone(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/approve",
            json_body=approve_body,
        )
        self.assertEqual(status, 401, body)
        status, body, _, _ = await self._tv(
            "POST",
            base,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 401, body)
        status, body, _, _ = await self._phone(
            "GET", f"{base}/{session_id}", who=self.owner
        )
        self.assertEqual(status, 200, body)
        self.assertFalse(body["tvPhysicalApproved"])

        # Body cannot inject TV approval source/role/device; TV identity comes from mTLS.
        for bad_body in (
            {**approve_body, "source": "physical_tv"},
            {**approve_body, "role": "room_owner"},
            {**approve_body, "deviceId": did},
            {**approve_body, "physicalRemoteConfirmed": False},
            {**approve_body, "physicalRemoteConfirmed": 1},
            {**approve_body, "approvalChannel": "network"},
        ):
            status, body, _, _ = await self._tv(
                "POST",
                f"/v1/tv/mirroring/sessions/{session_id}/approve",
                json_body=bad_body,
            )
            self.assertEqual(status, 400, (bad_body, body))
            self.assertEqual(body["error"]["code"], "invalid_request")

        # Another TV certificate cannot see or approve this exact TV/room session.
        tv2 = await env.enroll_tv("חדר", instance_id="instance_tv_0002")
        status, listed, _, _ = await self._tv("GET", "/v1/tv/mirroring/sessions", tv=tv2)
        self.assertEqual(status, 200, listed)
        self.assertEqual(listed["sessions"], [])
        status, body, _, _ = await self._tv(
            "GET", f"/v1/tv/mirroring/sessions/{session_id}", tv=tv2
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/approve",
            tv=tv2,
            json_body=approve_body,
        )
        self.assertEqual(status, 404, body)

    async def test_explicit_consent_wire_probes_one_second_and_five_second_cutoff(self) -> None:
        did = self.tv["device_id"]
        base = f"/v1/devices/{did}/mirroring/sessions"
        status, created, _, _ = await self._create()
        self.assertEqual(status, 201, created)
        session_id = created["sessionId"]
        phone_identity = created["identity"]

        # Start requires both explicit party actions.
        start_body = {"protocolVersion": MIRRORING_PROTOCOL_VERSION}
        status, body, _, _ = await self._phone(
            "POST", f"{base}/{session_id}/start", json_body=start_body
        )
        self.assertEqual(status, 409, body)
        self.assertEqual(body["error"]["code"], "conflict")

        for bad_consent in (
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": False},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": "true"},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": 1},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True, "deviceId": did},
            {"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        ):
            status, body, _, _ = await self._phone(
                "POST", f"{base}/{session_id}/consent", json_body=bad_consent
            )
            self.assertEqual(status, 400, (bad_consent, body))
            self.assertEqual(body["error"]["code"], "invalid_request")

        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/consent",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True},
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(body["iosConsentGranted"])
        self.assertFalse(body["tvPhysicalApproved"])
        self.assertFalse(body["canStart"])
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/consent",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True},
        )
        self.assertEqual(status, 409, body)

        approve_body = {
            "protocolVersion": MIRRORING_PROTOCOL_VERSION,
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        }
        # No TV physical approval yet: phone still cannot start.
        status, body, _, _ = await self._phone(
            "POST", f"{base}/{session_id}/start", json_body=start_body
        )
        self.assertEqual(status, 409, body)
        status, status_body, _, _ = await self._tv(
            "GET", f"/v1/tv/mirroring/sessions/{session_id}"
        )
        self.assertEqual(status, 200, status_body)
        self.assertFalse(status_body["tvPhysicalApproved"])
        self.assertTrue(status_body["iosConsentGranted"])
        self.assertFalse(status_body["canStart"])
        self.assertEqual(status_body["identity"]["party"], "tv")
        self.assertEqual(status_body["identity"]["deviceId"], did)
        tv_identity = status_body["identity"]

        status, approved, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/approve",
            json_body=approve_body,
        )
        self.assertEqual(status, 200, approved)
        self.assertTrue(approved["tvPhysicalApproved"])
        self.assertTrue(approved["iosConsentGranted"])
        self.assertTrue(approved["canStart"])
        self.assertFalse(approved["mediaAllowed"])
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/approve",
            json_body=approve_body,
        )
        self.assertEqual(status, 409, body)

        status, started, _, _ = await self._phone(
            "POST", f"{base}/{session_id}/start", json_body=start_body
        )
        self.assertEqual(status, 200, started)
        self.assertEqual(started["state"], "active")
        self.assertTrue(started["mediaAllowed"])
        self.assertFalse(started["stopRequired"])
        self.assertFalse(started["clearFrame"])
        self.assertFalse(started["stopCapture"])
        self.assertFalse(started["autoRestart"])
        self.assertFalse(started["constraints"]["hubTransportsMedia"])
        status, body, _, _ = await self._phone(
            "POST", f"{base}/{session_id}/start", json_body=start_body
        )
        self.assertEqual(status, 409, body)

        # Phone and TV wire probes use the real strict wire adapter.
        frame = _probe_frame(phone_identity, 1)
        status, body, headers, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=frame,
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        decision = _decision(body)
        self.assertTrue(decision["allowed"])
        self.assertEqual(decision["state"], "active")
        self.assertEqual(decision["reason"], "active")
        self.assertEqual(decision["valid_for_millis"], 5000)
        self.assertEqual(decision["check_interval_millis"], 1000)
        self.assertEqual(decision["party"], "ios")
        self.assertEqual(decision["sequence"], 1)
        self.assertFalse(decision["freshness_was_overdue"])
        self.assertFalse(decision["stop_local"])
        self.assertFalse(decision["clear_frame"])
        self.assertFalse(decision["stop_capture"])
        self.assertFalse(decision["auto_restart"])

        # Replayed sequence is rejected generically without extending authorization.
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=frame,
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(_error(body), {"probe_id": "probe-ios-1", "code": "denied"})

        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/probe",
            raw_data=_probe_frame(tv_identity, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        tv_decision = _decision(body)
        self.assertTrue(tv_decision["allowed"])
        self.assertEqual(tv_decision["party"], "tv")
        self.assertEqual(tv_decision["valid_for_millis"], 5000)
        self.assertEqual(tv_decision["check_interval_millis"], 1000)

        # Identity/session mismatch denied generically; malformed/media frames rejected.
        wrong_identity = _probe_frame(
            phone_identity, 99, probe_id="probe-wrong", party="tv"
        )
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=wrong_identity,
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(_error(body), {"probe_id": "probe-wrong", "code": "denied"})
        wrong_session = _probe_frame(
            phone_identity, 99, probe_id="probe-session", session_id="other_session_123"
        )
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=wrong_session,
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(_error(body), {"probe_id": "probe-session", "code": "denied"})

        malformed = json.loads(frame.decode("utf-8"))
        malformed["media"] = "SECRET_SENTINEL"
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=json.dumps(malformed).encode("utf-8"),
            content_type="application/json",
        )
        self.assertEqual(status, 400, body)
        self.assertNotIn("SECRET_SENTINEL", json.dumps(body, ensure_ascii=False))
        duplicated = frame.decode("utf-8").replace(
            '"sequence":1', '"sequence":1,"sequence":1'
        )
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=duplicated.encode("utf-8"),
            content_type="application/json",
        )
        self.assertEqual(status, 400, body)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=b"{" + b" " * 2048 + b"}",
            content_type="application/json",
        )
        self.assertEqual(status, 413, body)

        # One-second freshness: next allowed probe at +1s is not overdue; +1.2s is.
        self.clock.advance(1.0)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=_probe_frame(phone_identity, 2),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        decision = _decision(body)
        self.assertTrue(decision["allowed"])
        self.assertFalse(decision["freshness_was_overdue"])
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/probe",
            raw_data=_probe_frame(tv_identity, 2),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])

        self.clock.advance(1.2)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=_probe_frame(phone_identity, 3),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        decision = _decision(body)
        self.assertTrue(decision["allowed"])
        self.assertTrue(decision["freshness_was_overdue"])
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/probe",
            raw_data=_probe_frame(tv_identity, 3),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])

        # Phone keeps polling but TV goes silent: at exactly 5s without TV auth
        # the hub stops and both parties receive stop/clear/stop-capture flags.
        self.clock.advance(0.5)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=_probe_frame(phone_identity, 4),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])
        self.clock.advance(4.5)
        status, body, _, _ = await self._phone(
            "POST",
            f"{base}/{session_id}/probe",
            raw_data=_probe_frame(phone_identity, 5),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        decision = _decision(body)
        self.assertFalse(decision["allowed"])
        self.assertEqual(decision["state"], "stopped")
        self.assertEqual(decision["reason"], "authorization_timeout")
        self.assertEqual(decision["valid_for_millis"], 0)
        self.assertTrue(decision["stop_local"])
        self.assertTrue(decision["clear_frame"])
        self.assertTrue(decision["stop_capture"])
        self.assertFalse(decision["auto_restart"])
        status, body, _, _ = await self._phone("GET", f"{base}/{session_id}")
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "stopped")
        self.assertEqual(body["stopReason"], "authorization_timeout")
        self.assertTrue(body["stopRequired"])
        self.assertFalse(body["mediaAllowed"])

    async def test_teardown_actions_stop_either_side_and_never_auto_restart(self) -> None:
        did = self.tv["device_id"]
        base = f"/v1/devices/{did}/mirroring/sessions"
        tv_base = "/v1/tv/mirroring/sessions"
        protocol_body = {"protocolVersion": MIRRORING_PROTOCOL_VERSION}
        approve_body = {
            "protocolVersion": MIRRORING_PROTOCOL_VERSION,
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        }
        scenarios = [
            ("phone-stop", "phone", "stop", "stopped_by_ios"),
            ("tv-stop", "tv", "stop", "stopped_by_tv"),
            ("phone-lock", "phone", "lock", "device_locked"),
            ("tv-lock", "tv", "lock", "device_locked"),
            ("phone-disconnect", "phone", "disconnect", "ios_disconnected"),
            ("tv-disconnect", "tv", "disconnect", "tv_disconnected"),
            ("tv-media-disconnect", "tv", "media-disconnect", "media_disconnected"),
            ("phone-permission-revoked", "phone", "permission-revoked", "permission_revoked"),
            ("tv-permission-revoked", "tv", "permission-revoked", "permission_revoked"),
            ("phone-revoke", "phone", "revoke", "authorization_revoked"),
        ]
        for name, actor, action, expected_reason in scenarios:
            with self.subTest(name=name):
                session_id, started, phone_identity, tv_identity = await self._start_active()
                self.assertEqual(started["state"], "active")

                # Concurrent pending/active session in same room/TV fails closed.
                status, body, _, _ = await self._create()
                self.assertEqual(status, 409, body)

                if actor == "phone":
                    status, body, _, _ = await self._phone(
                        "POST", f"{base}/{session_id}/{action}", json_body=protocol_body
                    )
                else:
                    status, body, _, _ = await self._tv(
                        "POST",
                        f"{tv_base}/{session_id}/{action}",
                        json_body=protocol_body,
                    )
                self.assertEqual(status, 200, (name, body))
                self.assertEqual(body["state"], "stopped")
                self.assertEqual(body["stopReason"], expected_reason)
                self.assertFalse(body["mediaAllowed"])
                self.assertTrue(body["stopRequired"])
                self.assertTrue(body["clearFrame"])
                self.assertTrue(body["stopCapture"])
                self.assertFalse(body["autoRestart"])

                # Stopped is terminal for this session: no restart.
                status, body, _, _ = await self._phone(
                    "POST", f"{base}/{session_id}/start", json_body=protocol_body
                )
                self.assertEqual(status, 409, body)

                # Both parties receive denied stop flags via wire probes.
                for actor_identity, payload in (
                    (phone_identity, _probe_frame(phone_identity, 1)),
                    (tv_identity, _probe_frame(tv_identity, 1)),
                ):
                    if actor_identity["party"] == "tv":
                        status, body, _, _ = await self._tv(
                            "POST",
                            f"{tv_base}/{session_id}/probe",
                            raw_data=payload,
                            content_type="application/json",
                        )
                    else:
                        status, body, _, _ = await self._phone(
                            "POST",
                            f"{base}/{session_id}/probe",
                            raw_data=payload,
                            content_type="application/json",
                        )
                    self.assertEqual(status, 200, body)
                    decision = _decision(body)
                    self.assertFalse(decision["allowed"])
                    self.assertEqual(decision["reason"], expected_reason)
                    self.assertEqual(decision["valid_for_millis"], 0)
                    self.assertTrue(decision["stop_local"])
                    self.assertTrue(decision["clear_frame"])
                    self.assertTrue(decision["stop_capture"])
                    self.assertFalse(decision["auto_restart"])

                # A fresh request starts a brand-new session requiring new approvals.
                status, fresh, _, _ = await self._create()
                self.assertEqual(status, 201, fresh)
                self.assertNotEqual(fresh["sessionId"], session_id)
                self.assertEqual(fresh["state"], "pending_approval")
                self.assertFalse(fresh["tvPhysicalApproved"])
                self.assertFalse(fresh["iosConsentGranted"])
                # Leave no pending session blocking the next scenario.
                status, body, _, _ = await self._phone(
                    "POST",
                    f"{base}/{fresh['sessionId']}/stop",
                    json_body=protocol_body,
                )
                self.assertEqual(status, 200, body)
                self.assertEqual(body["state"], "stopped")

    async def test_logout_stops_bound_session_and_old_cookie_is_rejected(self) -> None:
        session_id, _, phone_identity, _ = await self._start_active()
        status, body, _, cookies = await self._phone("DELETE", "/v1/session")
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "logged_out")
        self.assertTrue(cookies)
        snapshot = await self._wait_stopped(session_id, phone_identity)
        self.assertEqual(snapshot.stop_reason.value, "authorization_revoked")
        self.assertTrue(snapshot.clear_frame)
        self.assertTrue(snapshot.stop_capture)
        self.assertFalse(snapshot.auto_restart)

        status, body, _, _ = await self._phone(
            "GET", f"/v1/devices/{self.tv['device_id']}/mirroring/sessions/{session_id}"
        )
        self.assertEqual(status, 401, body)
        self.assertEqual(body["error"]["code"], "session_expired")
        status, body, _, _ = await self._tv(
            "GET", f"/v1/tv/mirroring/sessions/{session_id}"
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "stopped")
        self.assertEqual(body["stopReason"], "authorization_revoked")
        self.assertTrue(body["clearFrame"])
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{session_id}/probe",
            raw_data=_probe_frame(
                {
                    "sessionId": session_id,
                    "ownerId": phone_identity["ownerId"],
                    "roomId": phone_identity["roomId"],
                    "party": "tv",
                    "deviceId": self.tv["device_id"],
                },
                1,
            ),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        decision = _decision(body)
        self.assertFalse(decision["allowed"])
        self.assertEqual(decision["reason"], "authorization_revoked")

    async def test_grant_revoke_and_device_revoke_stop_bound_sessions(self) -> None:
        env = self.env
        did = self.tv["device_id"]
        base = f"/v1/devices/{did}/mirroring/sessions"
        # Grant revoke by the exact TV over mTLS stops the bound phone session.
        session_id, _, phone_identity, _ = await self._start_active()
        grant_id = self.owner["grant"]["grantId"]
        status, body, _, _ = await self._tv(
            "DELETE", f"/v1/devices/{did}/grants/{grant_id}"
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "revoked")
        snapshot = await self._wait_stopped(session_id, phone_identity)
        self.assertEqual(snapshot.stop_reason.value, "authorization_revoked")
        status, body, _, _ = await self._phone("GET", f"{base}/{session_id}")
        self.assertEqual(status, 401, body)
        status, body, _, _ = await self._tv(
            "GET", f"/v1/tv/mirroring/sessions/{session_id}"
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "stopped")
        self.assertEqual(body["stopReason"], "authorization_revoked")

        # Console device revoke also stops a bound session and its exact TV.
        owner2 = await env.pair_browser(self.tv, "room_owner")
        session2, _, phone2_identity, _ = await self._start_active(who=owner2)
        status, body, _ = await env.console("POST", f"/v1/console/devices/{did}/revoke")
        self.assertEqual(status, 200, body)
        snapshot2 = await self._wait_stopped(session2, phone2_identity)
        self.assertEqual(snapshot2.stop_reason.value, "authorization_revoked")
        status, body, _, _ = await self._tv(
            "GET", "/v1/tv/mirroring/sessions"
        )
        self.assertEqual(status, 403, body)
        status, body, _, _ = await self._phone("GET", f"{base}/{session2}")
        self.assertEqual(status, 401, body)

    async def test_tv_list_is_bounded_over_64_terminated_sessions_and_keeps_active_visible(self) -> None:
        did = self.tv["device_id"]
        phone_base = f"/v1/devices/{did}/mirroring/sessions"
        tv_base = "/v1/tv/mirroring/sessions"
        protocol = {"protocolVersion": MIRRORING_PROTOCOL_VERSION}
        total = MAX_TV_SESSION_LIST + 6
        stopped_ids: list[str] = []
        for index in range(total):
            self.clock.advance(0.25)
            status, created, _, _ = await self._create()
            self.assertEqual(status, 201, created)
            session_id = created["sessionId"]
            status, stopped, _, _ = await self._phone(
                "POST", f"{phone_base}/{session_id}/stop", json_body=protocol
            )
            self.assertEqual(status, 200, (index, stopped))
            self.assertEqual(stopped["state"], "stopped")
            self.assertEqual(stopped["stopReason"], "stopped_by_ios")
            self.assertTrue(stopped["stopRequired"])
            self.assertTrue(stopped["clearFrame"])
            self.assertTrue(stopped["stopCapture"])
            stopped_ids.append(session_id)
            if index % 10 == 0 or index >= total - 2:
                status, listed, _, _ = await self._tv("GET", tv_base)
                self.assertEqual(status, 200, listed)
                self.assertLessEqual(len(listed["sessions"]), MAX_TV_SESSION_LIST)
                ids = [item["sessionId"] for item in listed["sessions"]]
                self.assertEqual(len(ids), len(set(ids)))
                self.assertTrue(
                    all(item["state"] == "stopped" for item in listed["sessions"])
                )
                self.assertTrue(
                    all(item["autoRestart"] is False for item in listed["sessions"])
                )

        status, listed, _, _ = await self._tv("GET", tv_base)
        self.assertEqual(status, 200, listed)
        self.assertEqual(len(listed["sessions"]), MAX_TV_SESSION_LIST)
        listed_ids = {item["sessionId"] for item in listed["sessions"]}
        self.assertEqual(listed_ids, set(stopped_ids[-MAX_TV_SESSION_LIST:]))
        evicted_id = stopped_ids[0]
        recent_stopped_id = stopped_ids[-1]

        # Retained terminal binding preserves stop semantics.
        status, body, _, _ = await self._tv("GET", f"{tv_base}/{recent_stopped_id}")
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "stopped")
        self.assertEqual(body["stopReason"], "stopped_by_ios")
        self.assertTrue(body["stopRequired"])
        self.assertTrue(body["clearFrame"])
        self.assertTrue(body["stopCapture"])
        self.assertFalse(body["autoRestart"])

        # Evicted terminal binding is gone and cannot be resurrected/restarted.
        status, body, _, _ = await self._tv("GET", f"{tv_base}/{evicted_id}")
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone("GET", f"{phone_base}/{evicted_id}")
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "POST", f"{phone_base}/{evicted_id}/start", json_body=protocol
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "POST", f"{phone_base}/{evicted_id}/consent",
            json_body={**protocol, "consent": True},
        )
        self.assertEqual(status, 404, body)

        # Active session is always discoverable even when retention is full.
        self.clock.advance(0.25)
        active_id, started, phone_identity, tv_identity = await self._start_active()
        self.assertEqual(started["state"], "active")
        status, listed, _, _ = await self._tv("GET", tv_base)
        self.assertEqual(status, 200, listed)
        self.assertEqual(len(listed["sessions"]), MAX_TV_SESSION_LIST)
        by_id = {item["sessionId"]: item for item in listed["sessions"]}
        self.assertIn(active_id, by_id)
        self.assertEqual(by_id[active_id]["state"], "active")
        self.assertTrue(by_id[active_id]["mediaAllowed"])
        self.assertFalse(by_id[active_id]["stopRequired"])
        self.assertNotIn(stopped_ids[total - MAX_TV_SESSION_LIST], by_id)
        self.assertIn(recent_stopped_id, by_id)

        # Cleanup did not extend or fake authorization; fresh probes still obey
        # the normal 1-second/five-second model and stopped stays terminal.
        status, body, _, _ = await self._phone(
            "POST",
            f"{phone_base}/{active_id}/probe",
            raw_data=_probe_frame(phone_identity, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])
        status, body, _, _ = await self._tv(
            "POST",
            f"{tv_base}/{active_id}/probe",
            raw_data=_probe_frame(tv_identity, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])
        status, stopped, _, _ = await self._phone(
            "POST", f"{phone_base}/{active_id}/stop", json_body=protocol
        )
        self.assertEqual(status, 200, stopped)
        self.assertEqual(stopped["state"], "stopped")
        self.assertEqual(stopped["stopReason"], "stopped_by_ios")
        status, body, _, _ = await self._tv(
            "POST",
            f"{tv_base}/{active_id}/probe",
            raw_data=_probe_frame(tv_identity, 2),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        decision = _decision(body)
        self.assertFalse(decision["allowed"])
        self.assertEqual(decision["state"], "stopped")
        self.assertEqual(decision["reason"], "stopped_by_ios")
        self.assertTrue(decision["stop_local"])
        self.assertTrue(decision["clear_frame"])
        self.assertTrue(decision["stop_capture"])
        self.assertFalse(decision["auto_restart"])

        # Fake-clock authorization timeout retains normal stop semantics too.
        timeout_id, _, _, timeout_tv_identity = await self._start_active()
        self.clock.advance(5.1)
        status, body, _, _ = await self._tv("GET", f"{tv_base}/{timeout_id}")
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "stopped")
        self.assertEqual(body["stopReason"], "authorization_timeout")
        self.assertTrue(body["stopRequired"])
        self.assertTrue(body["clearFrame"])
        self.assertTrue(body["stopCapture"])
        status, body, _, _ = await self._tv(
            "POST",
            f"{tv_base}/{timeout_id}/probe",
            raw_data=_probe_frame(timeout_tv_identity, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        decision = _decision(body)
        self.assertFalse(decision["allowed"])
        self.assertEqual(decision["reason"], "authorization_timeout")
        self.assertFalse(decision["auto_restart"])

    async def test_two_rooms_are_isolated_and_bind_exact_phone_room_tv(self) -> None:
        tv2 = await self.env.enroll_tv("חדר", instance_id="instance_tv_0002")
        owner2 = await self.env.pair_browser(tv2, "room_owner")
        sid1, _, identity1, tv_identity1 = await self._start_active()
        sid2, _, identity2, tv_identity2 = await self._start_active(
            device_id=tv2["device_id"], tv=tv2, who=owner2
        )
        self.assertNotEqual(sid1, sid2)
        self.assertNotEqual(identity1["deviceId"], identity2["deviceId"])

        # Each TV lists only its own room's exact session.
        status, listed1, _, _ = await self._tv("GET", "/v1/tv/mirroring/sessions")
        self.assertEqual(status, 200, listed1)
        self.assertEqual([s["sessionId"] for s in listed1["sessions"]], [sid1])
        status, listed2, _, _ = await self._tv(
            "GET", "/v1/tv/mirroring/sessions", tv=tv2
        )
        self.assertEqual(status, 200, listed2)
        self.assertEqual([s["sessionId"] for s in listed2["sessions"]], [sid2])

        # Cross-room phone/TV access is generic 404/403 and cannot approve/stop.
        status, body, _, _ = await self._tv(
            "GET", f"/v1/tv/mirroring/sessions/{sid2}"
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "GET", f"/v1/devices/{tv2['device_id']}/mirroring/sessions/{sid2}"
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "GET", f"/v1/devices/{self.tv['device_id']}/mirroring/sessions/{sid2}"
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid2}/lock",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid2}/probe",
            raw_data=_probe_frame(tv_identity1, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 404, body)

        # Both rooms probe independently; stopping one does not stop the other.
        status, body, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{self.tv['device_id']}/mirroring/sessions/{sid1}/probe",
            raw_data=_probe_frame(identity1, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])
        status, body, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{tv2['device_id']}/mirroring/sessions/{sid2}/probe",
            who=owner2,
            raw_data=_probe_frame(identity2, 1),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])
        status, body, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{self.tv['device_id']}/mirroring/sessions/{sid1}/stop",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "stopped")
        status, body, _, _ = await self._tv(
            "GET", f"/v1/tv/mirroring/sessions/{sid2}", tv=tv2
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["state"], "active")
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid2}/probe",
            tv=tv2,
            raw_data=_probe_frame(tv_identity2, 2),
            content_type="application/json",
        )
        self.assertEqual(status, 200, body)
        self.assertTrue(_decision(body)["allowed"])
        self.assertFalse(_decision(body)["auto_restart"])
