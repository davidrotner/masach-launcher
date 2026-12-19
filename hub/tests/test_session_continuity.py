from __future__ import annotations

import asyncio
import json
import unittest
from datetime import timedelta
from unittest.mock import patch

from hub.util import now_dt, parse_iso

from hub.config import Timing
from hub.crypto import pairing_transcript
from hub.tests.support import (
    HubEnv,
    gen_key_jwk,
    heartbeat_payload,
    home_state,
    sign_proof,
)

LINK_URL = "https://media.example.com/videos/synthetic-guest-receipt.mp4"


class SessionContinuityTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        self.tv1 = await self.env.enroll_tv("סלון")
        self.tv2 = await self.env.enroll_tv("חדר שינה")
        self.tv3 = await self.env.enroll_tv("מטבח")

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def start_browser_claim(self, tv: dict, role: str, cookie: str | None = None):
        env = self.env
        status, sess, _, _ = await env.request(
            "POST", "/v1/tv/pairing-sessions", ssl_ctx=tv["ssl"],
            json_body={"protocolVersion": "1.0", "requestedRole": role},
        )
        self.assertEqual(status, 201, sess)
        key, jwk = gen_key_jwk()
        status, ch, _, _ = await env.request(
            "POST", "/v1/pairings/challenges",
            json_body={"protocolVersion": "1.0", "purpose": "browser_claim"},
            origin=env.config.public_origin,
        )
        self.assertEqual(status, 201, ch)
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], sess["code"])
        status, claim, _, _ = await env.request(
            "POST", "/v1/pairings/claim",
            origin=env.config.public_origin, cookie=cookie,
            json_body={
                "protocolVersion": "1.0", "kind": "browser", "code": sess["code"],
                "challengeId": ch["challengeId"], "clientPublicKey": jwk,
                "proof": sign_proof(key, transcript),
            },
        )
        self.assertEqual(status, 202, claim)
        return sess, claim

    async def approve_claim(self, tv: dict, claim: dict) -> None:
        status, dec, _, _ = await self.env.request(
            "POST", f"/v1/tv/pairing-claims/{claim['claimId']}/decision",
            ssl_ctx=tv["ssl"],
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 200, dec)
        self.assertEqual(dec["status"], "approved")

    async def poll_claim(self, claim: dict, cookie: str | None = None):
        return await self.env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            origin=self.env.config.public_origin, cookie=cookie,
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
        )

    async def submit_link(self, who: dict, device_id: str, request_id: str):
        return await self.env.request(
            "POST", f"/v1/devices/{device_id}/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin, csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": request_id,
                "action": "openLink", "params": {"url": LINK_URL, "openMode": "auto"},
            },
        )

    async def test_new_tv_process_resets_only_its_own_state_revision(self):
        env = self.env
        await env.open_tv_ws(self.tv1, state_revision=83)
        await env.open_tv_ws(self.tv2, state_revision=42)
        self.tv1["instance_id"] = "instance_tv_restart_01"
        ws = await env.open_tv_ws(self.tv1, send_state=False)
        def snapshot(tv):
            return env.server.store.fetchone(
                "SELECT state_json, state_revision FROM devices WHERE id=?", (tv["device_id"],))
        self.assertIsNone(snapshot(self.tv1)["state_json"])
        await ws.send_json(home_state(self.tv1["device_id"], self.tv1["instance_id"], revision=1))
        await ws.send_json(heartbeat_payload(self.tv1["device_id"], self.tv1["instance_id"], state_revision=1))
        self.assertEqual((await ws.receive_json(timeout=2))["type"], "heartbeat.ack")
        self.assertEqual(snapshot(self.tv1)["state_revision"], 1)
        self.assertEqual(snapshot(self.tv2)["state_revision"], 42)

    async def test_owner_reopens_after_years_then_disconnects(self):
        env = self.env
        env.server.hub.timing = Timing(owner_session_days=-1)
        first = await env.pair_browser(self.tv1)
        self.assertIn("Expires=", first["cookie_header"])
        second = await env.pair_browser(self.tv2, existing_cookie=first["cookie"])
        self.assertIn("Expires=", second["cookie_header"])
        cookie = second["cookie"]
        with patch("hub.service.now_dt", return_value=now_dt() + timedelta(days=3650)):
            status, body, _, cookies = await env.request("GET", "/v1/session", cookie=cookie)
            self.assertEqual(status, 200)
            self.assertEqual(len(body["grants"]), 2)
            self.assertIn("Expires=", cookies[0])
            status, *_ = await env.request("DELETE", "/v1/session", cookie=cookie,
                                           origin=env.config.public_origin, csrf=body["csrfToken"])
            self.assertEqual(status, 200)
            status, *_ = await env.request("GET", "/v1/session", cookie=cookie)
            self.assertEqual(status, 401)

    async def test_private_owner_adds_second_room_after_94_minutes(self):
        env = self.env
        env.server.hub.timing = Timing(owner_session_days=7)
        first = await env.pair_browser(self.tv1)
        self.assertIn("Max-Age=", first["cookie_header"])
        start = now_dt()
        with patch("hub.service.now_dt", return_value=start + timedelta(minutes=94)):
            second = await env.pair_browser(self.tv2, existing_cookie=first["cookie"])
            self.assertEqual(len(second["session"]["grants"]), 2)
            self.assertNotEqual(first["cookie"], second["cookie"])
            self.assertIn("Max-Age=", second["cookie_header"])
            row = env.server.store.fetchone("SELECT * FROM sessions")
            self.assertEqual(parse_iso(row["absolute_expires_at"]) - parse_iso(row["created_at"]),
                             timedelta(days=30))
        with patch("hub.service.now_dt", return_value=start + timedelta(days=8)):
            status, *_ = await env.request("GET", "/v1/session", cookie=second["cookie"])
            self.assertEqual(status, 401)

    async def test_one_day_owner_cookie_and_guest_isolation(self):
        env = self.env
        env.server.hub.timing = Timing(owner_session_days=1)
        owner = await env.pair_browser(self.tv1)
        header = owner["cookie_header"]
        self.assertIn("Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=", header)
        self.assertAlmostEqual(int(header.split("Max-Age=")[1]), 7 * 86400, delta=1)
        guest = await env.pair_browser(self.tv2, "guest_share")
        self.assertNotIn("Max-Age=", guest["cookie_header"])
        with patch("hub.service.now_dt", return_value=now_dt() + timedelta(minutes=94)):
            status, *_ = await env.request("GET", "/v1/session", cookie=owner["cookie"])
            self.assertEqual(status, 200)
            status, *_ = await env.request("GET", "/v1/session", cookie=guest["cookie"])
            self.assertEqual(status, 401)

    async def test_family_and_mixed_sessions_keep_short_limits(self):
        env = self.env
        env.server.hub.timing = Timing(owner_session_days=-1)
        first = await env.pair_browser(self.tv1)
        mixed = await env.pair_browser(self.tv2, "family_remote", existing_cookie=first["cookie"])
        self.assertNotIn("Expires=", mixed["cookie_header"])
        self.assertNotIn("Max-Age=", mixed["cookie_header"])
        family = await env.pair_browser(self.tv3, "family_remote")
        self.assertNotIn("Max-Age=", family["cookie_header"])
        for row in env.server.store.fetchall("SELECT * FROM sessions"):
            self.assertLessEqual(parse_iso(row["absolute_expires_at"]) - parse_iso(row["last_activity_at"]),
                                 timedelta(hours=12))
            self.assertLessEqual(parse_iso(row["idle_expires_at"]) - parse_iso(row["last_activity_at"]),
                                 timedelta(minutes=30))

    async def test_second_room_continuity_rotates_session_and_csrf(self) -> None:
        env = self.env
        first = await env.pair_browser(self.tv1, "room_owner")
        old_cookie = first["cookie"]
        old_csrf = first["csrf"]
        old_grant_id = first["grant"]["grantId"]
        old_session_row = env.server.store.fetchone(
            "SELECT session_id FROM sessions WHERE token_hash=?", 
            (__import__("hashlib").sha256(old_cookie.encode()).hexdigest(),),
        )
        self.assertIsNotNone(old_session_row)

        sess2, claim = await self.start_browser_claim(
            self.tv2, "room_owner", cookie=old_cookie
        )
        await self.approve_claim(self.tv2, claim)
        status, body, _, set_cookies = await self.poll_claim(claim, cookie=old_cookie)
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "approved")
        self.assertEqual(body["grant"]["deviceId"], self.tv2["device_id"])
        self.assertEqual(len(set_cookies), 1)
        self.assertRegex(
            set_cookies[0],
            r"^__Host-masach_session=[A-Za-z0-9_-]+; Secure; HttpOnly; SameSite=Strict; Path=/$",
        )
        new_cookie = set_cookies[0].split(";", 1)[0].split("=", 1)[1]
        self.assertNotEqual(new_cookie, old_cookie)

        # Old cookie is invalid immediately; old session row is rotated in place.
        status, err, _, _ = await env.request("GET", "/v1/session", cookie=old_cookie)
        self.assertEqual(status, 401, err)
        self.assertEqual(err["error"]["code"], "session_expired")
        new_session_row = env.server.store.fetchone("SELECT session_id FROM sessions")
        self.assertEqual(new_session_row["session_id"], old_session_row["session_id"])
        self.assertEqual(env.server.store.fetchone("SELECT COUNT(*) AS c FROM sessions")["c"], 1)
        self.assertEqual(env.server.store.fetchone("SELECT COUNT(*) AS c FROM session_grants")["c"], 2)

        status, second, _, _ = await env.request("GET", "/v1/session", cookie=new_cookie)
        self.assertEqual(status, 200, second)
        self.assertNotEqual(second["csrfToken"], old_csrf)
        self.assertEqual(len(second["grants"]), 2)
        by_device = {g["deviceId"]: g for g in second["grants"]}
        self.assertEqual(set(by_device), {self.tv1["device_id"], self.tv2["device_id"]})
        self.assertEqual(by_device[self.tv1["device_id"]]["grantId"], old_grant_id)
        self.assertEqual(by_device[self.tv1["device_id"]]["status"], "active")
        self.assertNotEqual(
            by_device[self.tv1["device_id"]]["grantId"],
            by_device[self.tv2["device_id"]]["grantId"],
        )
        status, devices, _, _ = await env.request("GET", "/v1/devices", cookie=new_cookie)
        self.assertEqual(status, 200, devices)
        self.assertEqual(
            {d["id"] for d in devices["devices"]},
            {self.tv1["device_id"], self.tv2["device_id"]},
        )
        for d in devices["devices"]:
            self.assertEqual(d["access"]["grantId"], by_device[d["id"]]["grantId"])

        # Replay never delivers a cookie/grant again.
        status, replay, _, replay_cookies = await self.poll_claim(claim, cookie=new_cookie)
        self.assertEqual(status, 200, replay)
        self.assertEqual(replay["status"], "consumed")
        self.assertNotIn("grant", replay)
        self.assertEqual(replay_cookies, [])

        # The rotated CSRF is required: the previous token is rejected with the
        # new cookie, while the new token can mutate the session.
        status, err, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=new_cookie,
            origin=env.config.public_origin, csrf=old_csrf,
        )
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "csrf_invalid")
        status, still, _, _ = await env.request("GET", "/v1/session", cookie=new_cookie)
        self.assertEqual(status, 200, still)
        status, ended, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=new_cookie,
            origin=env.config.public_origin, csrf=second["csrfToken"],
        )
        self.assertEqual(status, 200, ended)
        self.assertEqual(ended["status"], "logged_out")

    async def test_unauthorized_merging_is_rejected(self) -> None:
        env = self.env
        browser_a = await env.pair_browser(self.tv1, "room_owner")
        browser_b = await env.pair_browser(self.tv2, "family_remote")

        sess3, bound_claim = await self.start_browser_claim(
            self.tv3, "guest_share", cookie=browser_a["cookie"]
        )
        await self.approve_claim(self.tv3, bound_claim)

        # Missing continuity cookie and a different authenticated session cannot merge.
        status, err, _, cookies = await self.poll_claim(bound_claim)
        self.assertEqual(status, 401, err)
        self.assertEqual(err["error"]["code"], "session_expired")
        self.assertEqual(cookies, [])
        status, err, _, cookies = await self.poll_claim(bound_claim, cookie=browser_b["cookie"])
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "forbidden")
        self.assertEqual(cookies, [])
        for who in (browser_a, browser_b):
            status, body, _, _ = await env.request("GET", "/v1/session", cookie=who["cookie"])
            self.assertEqual(status, 200, body)
            self.assertEqual(len(body["grants"]), 1)
        # A still owns its unrotated cookie because no delivery happened.
        status, still_a, _, _ = await env.request(
            "GET", "/v1/session", cookie=browser_a["cookie"]
        )
        self.assertEqual(status, 200, still_a)
        self.assertEqual(len(still_a["grants"]), 1)

        # Correct continuity session merges and rotates.
        status, body, _, cookies = await self.poll_claim(bound_claim, cookie=browser_a["cookie"])
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "approved")
        self.assertEqual(len(cookies), 1)
        rotated_a = cookies[0].split(";", 1)[0].split("=", 1)[1]
        status, session_a, _, _ = await env.request("GET", "/v1/session", cookie=rotated_a)
        self.assertEqual(status, 200, session_a)
        self.assertEqual(len(session_a["grants"]), 2)
        status, err, _, _ = await env.request("GET", "/v1/session", cookie=browser_a["cookie"])
        self.assertEqual(status, 401, err)
        status, session_b, _, _ = await env.request("GET", "/v1/session", cookie=browser_b["cookie"])
        self.assertEqual(status, 200, session_b)
        self.assertEqual(len(session_b["grants"]), 1)

        # An unauthenticated claim (created with no session cookie) cannot be
        # merged into an existing session; it creates its own independent session.
        sess4, unbound_claim = await self.start_browser_claim(self.tv3, "family_remote")
        await self.approve_claim(self.tv3, unbound_claim)
        status, err, _, cookies = await self.poll_claim(unbound_claim, cookie=rotated_a)
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "pairing_conflict")
        self.assertEqual(cookies, [])
        status, session_after, _, _ = await env.request("GET", "/v1/session", cookie=rotated_a)
        self.assertEqual(status, 200, session_after)
        self.assertEqual(len(session_after["grants"]), 2)
        status, body, _, cookies = await self.poll_claim(unbound_claim)
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "approved")
        self.assertEqual(body["grant"]["role"], "family_remote")
        self.assertEqual(len(cookies), 1)
        independent = cookies[0].split(";", 1)[0].split("=", 1)[1]
        status, session_new, _, _ = await env.request("GET", "/v1/session", cookie=independent)
        self.assertEqual(status, 200, session_new)
        self.assertEqual(len(session_new["grants"]), 1)
        self.assertEqual(session_new["grants"][0]["deviceId"], self.tv3["device_id"])

    async def test_per_room_role_separation_revoke_and_logout(self) -> None:
        env = self.env
        first = await env.pair_browser(self.tv1, "room_owner")
        second = await env.pair_browser(
            self.tv2, "family_remote", existing_cookie=first["cookie"]
        )
        self.assertNotEqual(first["cookie"], second["cookie"])
        status, session, _, _ = await env.request("GET", "/v1/session", cookie=second["cookie"])
        self.assertEqual(status, 200, session)
        by_device = {g["deviceId"]: g for g in session["grants"]}
        self.assertEqual(by_device[self.tv1["device_id"]]["role"], "room_owner")
        self.assertEqual(by_device[self.tv2["device_id"]]["role"], "family_remote")
        self.assertEqual(
            by_device[self.tv1["device_id"]]["grantId"], first["grant"]["grantId"]
        )
        self.assertEqual(
            by_device[self.tv2["device_id"]]["grantId"], second["grant"]["grantId"]
        )

        # Same session gets owner projection in room 1 and family projection in room 2.
        status, profile1, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv1['device_id']}/profile", cookie=second["cookie"]
        )
        self.assertEqual(status, 200, profile1)
        self.assertEqual(profile1["view"], "owner")
        status, profile2, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/profile", cookie=second["cookie"]
        )
        self.assertEqual(status, 200, profile2)
        self.assertEqual(profile2["view"], "family_remote")
        # Family grant in room 2 cannot use owner-only grants/updates endpoints,
        # even though the same session owns room 1.
        for path in (
            f"/v1/devices/{self.tv2['device_id']}/grants",
            f"/v1/devices/{self.tv2['device_id']}/updates",
        ):
            status, err, _, _ = await env.request("GET", path, cookie=second["cookie"])
            self.assertEqual(status, 403, (path, err))
        # Family app-catalog read is allowed by its own role, never as owner.
        status, family_catalog, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/apps", cookie=second["cookie"]
        )
        self.assertEqual(status, 200, family_catalog)
        status, grants1, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv1['device_id']}/grants", cookie=second["cookie"]
        )
        self.assertEqual(status, 200, grants1)
        # Room 1 owner grant cannot revoke a room 2 grant from this session.
        status, err, _, _ = await env.request(
            "DELETE",
            f"/v1/devices/{self.tv2['device_id']}/grants/{second['grant']['grantId']}",
            cookie=second["cookie"], origin=env.config.public_origin,
            csrf=session["csrfToken"],
        )
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "forbidden")

        # Revoke only room 2 grant via owning TV mTLS; room 1 grant/session stay valid.
        status, revoked, _, _ = await env.request(
            "DELETE",
            f"/v1/devices/{self.tv2['device_id']}/grants/{second['grant']['grantId']}",
            ssl_ctx=self.tv2["ssl"],
        )
        self.assertEqual(status, 200, revoked)
        self.assertEqual(revoked["status"], "revoked")
        status, remaining, _, _ = await env.request("GET", "/v1/session", cookie=second["cookie"])
        self.assertEqual(status, 200, remaining)
        self.assertEqual(len(remaining["grants"]), 1)
        self.assertEqual(remaining["grants"][0]["grantId"], first["grant"]["grantId"])
        status, devices, _, _ = await env.request("GET", "/v1/devices", cookie=second["cookie"])
        self.assertEqual(status, 200, devices)
        self.assertEqual([d["id"] for d in devices["devices"]], [self.tv1["device_id"]])
        status, err, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/profile", cookie=second["cookie"]
        )
        self.assertEqual(status, 404, err)

        # Logout ends only this multi-grant session and keeps grants active.
        status, body, _, cookies = await env.request(
            "DELETE", "/v1/session", cookie=second["cookie"],
            origin=env.config.public_origin, csrf=remaining["csrfToken"],
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "logged_out")
        self.assertEqual(cookies, [
            "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"
        ])
        status, err, _, _ = await env.request("GET", "/v1/session", cookie=second["cookie"])
        self.assertEqual(status, 401, err)
        self.assertEqual(err["error"]["code"], "session_expired")
        row = env.server.store.fetchone(
            "SELECT status FROM grants WHERE grant_id=?", (first["grant"]["grantId"],)
        )
        self.assertEqual(row["status"], "active")

    async def test_single_use_guest_terminal_receipt_bounded_without_control(self) -> None:
        await self.env.stop()
        env = HubEnv(timing=Timing(
            guest_receipt_seconds=0.35, sweep_interval_seconds=0.03,
            heartbeat_timeout_seconds=5,
        ))
        self.env = env
        await env.start()
        try:
            tv = await env.enroll_tv("סלון")
            guest = await env.pair_browser(tv, "guest_share")
            owner = await env.pair_browser(tv, "room_owner")
            ws = await env.open_tv_ws(tv)
            dev = tv["device_id"]
            # Guest cannot read an owner command.
            status, _, _, _ = await self.submit_link(owner, dev, "req_owner_link_001")
            self.assertEqual(status, 202)
            owner_cmd = await ws.receive_json(timeout=2)
            status, err, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_owner_link_001", cookie=guest["cookie"]
            )
            self.assertEqual(status, 403, err)
            await ws.send_str(json.dumps({
                "type": "command.result", "protocolVersion": "1.0",
                "deviceId": dev, "instanceId": tv["instance_id"],
                "requestId": "req_owner_link_001", "sequence": owner_cmd["sequence"],
                "status": "applied", "completedAt": "2026-12-16T10:00:02Z",
                "duplicate": False,
                "result": {"outcome": "link_opened", "disposition": "built_in_player_opening", "handedOff": False},
                "rejection": None,
            }))
            await asyncio.sleep(0.03)

            status, receipt, _, _ = await self.submit_link(guest, dev, "req_guest_receipt_001")
            self.assertEqual(status, 202, receipt)
            cmd = await ws.receive_json(timeout=2)
            self.assertEqual(cmd["role"], "guest_share")
            self.assertEqual(cmd["grantId"], guest["grant"]["grantId"])
            self.assertEqual(cmd["params"]["approvalMode"], "tv_physical_per_item")
            status, pending, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_guest_receipt_001",
                cookie=guest["cookie"],
            )
            self.assertEqual(status, 200, pending)
            self.assertEqual(pending["status"], "pending")
            self.assertNotIn(LINK_URL, json.dumps(pending, ensure_ascii=False))

            await ws.send_str(json.dumps({
                "type": "command.result", "protocolVersion": "1.0",
                "deviceId": dev, "instanceId": tv["instance_id"],
                "requestId": "req_guest_receipt_001", "sequence": cmd["sequence"],
                "status": "applied", "completedAt": "2026-12-16T10:00:02Z",
                "duplicate": False,
                "result": {"outcome": "link_opened", "disposition": "service_app_handoff", "handedOff": True},
                "rejection": None,
            }))
            await asyncio.sleep(0.05)

            # The single-use grant/session is consumed: no continued control.
            status, err, _, _ = await env.request("GET", "/v1/session", cookie=guest["cookie"])
            self.assertEqual(status, 401, err)
            self.assertEqual(err["error"]["code"], "session_expired")
            status, err, _, _ = await self.submit_link(guest, dev, "req_guest_receipt_002")
            self.assertEqual(status, 401, err)
            for path in (
                f"/v1/devices/{dev}", f"/v1/devices/{dev}/profile",
                f"/v1/devices/{dev}/apps", f"/v1/devices/{dev}/updates",
                f"/v1/devices/{dev}/grants",
            ):
                status, _, _, _ = await env.request("GET", path, cookie=guest["cookie"])
                self.assertEqual(status, 401, path)

            # Only the own terminal link receipt remains readable, bounded and
            # without any URL/secret data.
            status, receipt_status, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_guest_receipt_001",
                cookie=guest["cookie"],
            )
            self.assertEqual(status, 200, receipt_status)
            self.assertEqual(receipt_status["status"], "applied")
            self.assertEqual(receipt_status["result"]["outcome"], "link_opened")
            self.assertEqual(receipt_status["result"]["disposition"], "service_app_handoff")
            self.assertEqual(
                set(receipt_status),
                {
                    "protocolVersion", "deviceId", "requestId", "action", "status",
                    "acceptedAt", "expiresAt", "completedAt", "result", "rejection",
                },
            )
            self.assertNotIn(LINK_URL, json.dumps(receipt_status, ensure_ascii=False))
            # Unknown/foreign request remains unavailable.
            status, err, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_owner_link_001",
                cookie=guest["cookie"],
            )
            self.assertEqual(status, 401, err)
            self.assertEqual(err["error"]["code"], "session_expired")

            # Receipt capability expires on its own bound.
            await asyncio.sleep(0.45)
            status, err, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_guest_receipt_001",
                cookie=guest["cookie"],
            )
            self.assertEqual(status, 401, err)
            self.assertEqual(err["error"]["code"], "session_expired")
            self.assertEqual(env.server.hub._guest_receipts, {})
        finally:
            await env.stop()

    async def test_mixed_browser_guest_receipt_keeps_other_room_control(self) -> None:
        env = self.env
        first = await env.pair_browser(self.tv1, "room_owner")
        second = await env.pair_browser(
            self.tv2, "guest_share", existing_cookie=first["cookie"]
        )
        ws1 = await env.open_tv_ws(self.tv1)
        ws2 = await env.open_tv_ws(self.tv2)
        status, session, _, _ = await env.request("GET", "/v1/session", cookie=second["cookie"])
        self.assertEqual(status, 200, session)
        by_device = {g["deviceId"]: g for g in session["grants"]}
        owner_grant = by_device[self.tv1["device_id"]]["grantId"]
        guest_grant = by_device[self.tv2["device_id"]]["grantId"]
        self.assertEqual(by_device[self.tv1["device_id"]]["role"], "room_owner")
        self.assertEqual(by_device[self.tv2["device_id"]]["role"], "guest_share")

        who = {"cookie": second["cookie"], "csrf": session["csrfToken"]}
        status, _, _, _ = await self.submit_link(who, self.tv2["device_id"], "req_mixed_guest_001")
        self.assertEqual(status, 202)
        gcmd = await ws2.receive_json(timeout=2)
        self.assertEqual(gcmd["role"], "guest_share")
        self.assertEqual(gcmd["grantId"], guest_grant)
        self.assertEqual(gcmd["params"]["approvalMode"], "tv_physical_per_item")
        await ws2.send_str(json.dumps({
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": self.tv2["device_id"], "instanceId": self.tv2["instance_id"],
            "requestId": "req_mixed_guest_001", "sequence": gcmd["sequence"],
            "status": "applied", "completedAt": "2026-12-16T10:00:02Z",
            "duplicate": False,
            "result": {"outcome": "link_opened", "disposition": "service_app_handoff", "handedOff": True},
            "rejection": None,
        }))
        await asyncio.sleep(0.05)
        # Guest grant consumed; owner grant in room 1 stays active in same session.
        status, still, _, _ = await env.request("GET", "/v1/session", cookie=second["cookie"])
        self.assertEqual(status, 200, still)
        self.assertEqual([g["grantId"] for g in still["grants"]], [owner_grant])
        status, receipt, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/commands/req_mixed_guest_001",
            cookie=second["cookie"],
        )
        self.assertEqual(status, 200, receipt)
        self.assertEqual(receipt["status"], "applied")
        # No continued control of the guest room.
        status, err, _, _ = await self.submit_link(who, self.tv2["device_id"], "req_mixed_guest_002")
        self.assertEqual(status, 404, err)
        self.assertEqual(err["error"]["code"], "not_found")
        # Room 1 owner control still works with its own role/grant identity.
        status, receipt1, _, _ = await env.request(
            "POST", f"/v1/devices/{self.tv1['device_id']}/commands",
            cookie=second["cookie"], origin=env.config.public_origin, csrf=session["csrfToken"],
            json_body={
                "protocolVersion": "1.0", "requestId": "req_mixed_owner_001",
                "action": "nav.left", "params": {},
            },
        )
        self.assertEqual(status, 202, receipt1)
        ocmd = await ws1.receive_json(timeout=2)
        self.assertEqual(ocmd["role"], "room_owner")
        self.assertEqual(ocmd["grantId"], owner_grant)
        # Live app.catalog access remains per-room and role-separated.
        await ws1.send_str(json.dumps({
            "type": "app.catalog", "protocolVersion": "1.0",
            "deviceId": self.tv1["device_id"], "instanceId": self.tv1["instance_id"],
            "catalogRevision": 1, "reportedAt": "2026-12-16T10:00:00Z",
            "visibleApps": [{"packageId": "com.example.synthetic.player", "label": "נגן"}],
        }))
        await asyncio.sleep(0.03)
        status, catalog, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv1['device_id']}/apps", cookie=second["cookie"]
        )
        self.assertEqual(status, 200, catalog)
        self.assertEqual(catalog["availability"], "available")
        status, err, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/apps", cookie=second["cookie"]
        )
        self.assertEqual(status, 404, err)


if __name__ == "__main__":
    unittest.main()
