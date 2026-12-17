from __future__ import annotations

import asyncio
import json
import unittest

import aiohttp
from aiohttp import WSMsgType
from cryptography import x509
from cryptography.hazmat.primitives import serialization

from hub.config import Timing, DEFAULT_CONTRACTS_DIR
from hub.crypto import pairing_transcript, public_jwk_thumbprint, renewal_transcript
from hub.tests.support import (
    HubEnv, default_capabilities, gen_key_jwk, sign_proof,
    heartbeat_payload, hello_payload, home_state, modal_state, paused_state,
    put_profile_acked, state_payload,
)


def profile_body(order, hidden, room_name="סלון"):
    return {
        "schemaVersion": 1,
        "selectionMode": "selected",
        "order": order,
        "hidden": hidden,
        "wallpaperId": "default",
        "motionEnabled": False,
        "nickname": "",
        "roomName": room_name,
    }


class IsolationRolesTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        env = self.env
        self.tv1 = await env.enroll_tv("סלון")
        self.tv2 = await env.enroll_tv("חדר שינה")
        self.owner1 = await env.pair_browser(self.tv1, "room_owner")
        self.owner2 = await env.pair_browser(self.tv2, "room_owner")
        self.family = await env.pair_browser(self.tv1, "family_remote")
        self.guest = await env.pair_browser(self.tv1, "guest_share")
        self.ws1 = await env.open_tv_ws(self.tv1)
        self.ws2 = await env.open_tv_ws(self.tv2)
        # Owner profile update to allow one visible app and one hidden app.
        order = ["com.example.synthetic.player", "com.example.synthetic.settings", "com.example.synthetic.gallery"]
        hidden = ["com.example.synthetic.gallery"]
        status, result, _, _ = await put_profile_acked(
            env, self.tv1, self.ws1, self.owner1, profile_body(order, hidden),
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, result)
        await self.ws1.send_str(json.dumps(home_state(
            self.tv1["device_id"], self.tv1["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)
        # The TV reports its current live visible catalog; openApp uses this only.
        await self.ws1.send_str(json.dumps({
            "type": "app.catalog",
            "protocolVersion": "1.0",
            "deviceId": self.tv1["device_id"],
            "instanceId": self.tv1["instance_id"],
            "catalogRevision": 1,
            "reportedAt": "2026-12-16T10:00:00Z",
            "visibleApps": [
                {"packageId": "com.example.synthetic.player", "label": "נגן"},
                {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
            ],
        }))
        await asyncio.sleep(0.03)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_external_navigation_only_for_owner(self):
        dev = self.tv1["device_id"]
        await self.ws1.send_str(json.dumps(state_payload(
            dev, self.tv1["instance_id"], revision=3, profile_revision=1, foreground="external_app",
        )))
        await self.ws1.send_str(json.dumps(heartbeat_payload(dev, self.tv1["instance_id"], state_revision=3)))
        self.assertEqual((await self.ws1.receive_json(timeout=2))["type"], "heartbeat.ack")
        for n, (session, action, params) in enumerate([
            (self.family, "nav.left", {}),
            (self.owner1, "openApp", {"packageId": "com.example.synthetic.player"}),
            (self.owner1, "select", {}),
        ]):
            status, body, _, _ = await self.env.request(
                "POST", f"/v1/devices/{dev}/commands", cookie=session["cookie"],
                origin=self.env.config.public_origin, csrf=session["csrf"],
                json_body={"protocolVersion": "1.0", "requestId": f"req_external_nav_{n}",
                           "action": action, "params": params},
            )
            if action == "select":
                self.assertEqual(status, 202, body)
                self.assertEqual((await self.ws1.receive_json(timeout=2))["action"], action)
            else:
                self.assertIn("control_paused", str(body))

    async def test_room_isolation_all_endpoints_and_mtls(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        d2 = self.tv2["device_id"]
        o1 = self.owner1
        o2 = self.owner2
        # Device lists contain only authorized room.
        status, list1, _, _ = await env.request("GET", "/v1/devices", cookie=o1["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual([d["id"] for d in list1["devices"]], [d1])
        status, list2, _, _ = await env.request("GET", "/v1/devices", cookie=o2["cookie"])
        self.assertEqual([d["id"] for d in list2["devices"]], [d2])
        # Foreign room returns generic 404 identical in code/message to unknown.
        for method, path, body in [
            ("GET", f"/v1/devices/{d2}", None),
            ("GET", f"/v1/devices/{d2}/profile", None),
            ("GET", f"/v1/devices/{d2}/grants", None),
            ("GET", f"/v1/devices/{d2}/updates", None),
            ("POST", f"/v1/devices/{d2}/commands",
             {"protocolVersion": "1.0", "requestId": "req_iso_0001", "action": "nav.left", "params": {}}),
            ("PUT", f"/v1/devices/{d2}/profile", profile_body(["com.example.synthetic.player"], [])),
            ("POST", f"/v1/devices/{d2}/updates/commands",
             {"protocolVersion": "1.0", "requestId": "req_iso_0002", "action": "check"}),
            ("GET", f"/v1/devices/{d2}/commands/req_iso_0001", None),
            ("GET", f"/v1/devices/{d2}/updates/commands/req_iso_0002", None),
            ("DELETE", f"/v1/devices/{d2}/grants/{o2['grant']['grantId']}", None),
        ]:
            status, err, _, _ = await env.request(
                method, path, cookie=o1["cookie"], origin=env.config.public_origin,
                csrf=o1["csrf"], headers={"If-Match": '"masach-profile-v1:1:owner"'},
                json_body=body,
            )
            self.assertEqual(status, 404, (method, path, status, err))
            self.assertEqual(err["error"]["code"], "not_found")
            self.assertNotIn(d2, json.dumps(err, ensure_ascii=False))
        status, err2, _, _ = await env.request(
            "GET", "/v1/devices/dev_unknown_0001", cookie=o1["cookie"]
        )
        self.assertEqual(status, 404)
        self.assertEqual(err2["error"]["message"], err["error"]["message"])
        # TV1 mTLS cannot see or mutate TV2.
        status, err, _, _ = await env.request("GET", f"/v1/devices/{d2}/grants", ssl_ctx=self.tv1["ssl"])
        self.assertEqual(status, 404)
        status, err, _, _ = await env.request(
            "DELETE", f"/v1/devices/{d2}/grants/{o2['grant']['grantId']}", ssl_ctx=self.tv1["ssl"]
        )
        self.assertEqual(status, 404)
        # TV2 pairing session and pending claim are invisible to TV1.
        status, sess2, _, _ = await env.request(
            "POST", "/v1/tv/pairing-sessions", ssl_ctx=self.tv2["ssl"],
            json_body={"protocolVersion": "1.0", "requestedRole": "family_remote"},
        )
        self.assertEqual(status, 201)
        key, jwk = gen_key_jwk()
        status, ch, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "browser_claim",
        }, origin=env.config.public_origin)
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], sess2["code"])
        status, claim2, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
            "protocolVersion": "1.0", "kind": "browser", "code": sess2["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": jwk,
            "proof": sign_proof(key, transcript),
        }, origin=env.config.public_origin)
        self.assertEqual(status, 202)
        status, _, _, _ = await env.request(
            "GET", f"/v1/tv/pairing-sessions/{sess2['pairingSessionId']}", ssl_ctx=self.tv1["ssl"]
        )
        self.assertEqual(status, 404)
        status, _, _, _ = await env.request(
            "POST", f"/v1/tv/pairing-claims/{claim2['claimId']}/decision", ssl_ctx=self.tv1["ssl"],
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim2["verificationNumber"],
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 404)

    async def test_role_permission_matrix(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        # Owner lists grants; every grant summary validates and matches constant matrix.
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{d1}/grants", cookie=self.owner1["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "grant.schema.json#/$defs/GrantsListResponse", grants), [])
        by_id = {g["grantId"]: g for g in grants["grants"]}
        constants = json.loads((DEFAULT_CONTRACTS_DIR / "policies" / "constants.json").read_text(encoding="utf-8"))
        for g in grants["grants"]:
            self.assertEqual(set(g["permissions"]), set(constants["rolePermissions"][g["role"]]["permissions"]))
        fam_grant = by_id[self.family["grant"]["grantId"]]
        self.assertEqual(fam_grant["scope"], {"kind": "room"})
        guest_grant = by_id[self.guest["grant"]["grantId"]]
        self.assertEqual(guest_grant["scope"], {
            "kind": "single_link_item", "remainingItems": 1, "requiresTvApprovalPerItem": True,
        })
        self.assertIsNotNone(guest_grant["expiresAt"])
        # Family sees online device and visible-only profile.
        status, fam_devices, _, _ = await env.request("GET", "/v1/devices", cookie=self.family["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(len(fam_devices["devices"]), 1)
        self.assertEqual(fam_devices["devices"][0]["access"]["role"], "family_remote")
        status, fam_profile, headers, _ = await env.request(
            "GET", f"/v1/devices/{d1}/profile", cookie=self.family["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "profile.schema.json#/$defs/ProfileFamilyView", fam_profile), [])
        self.assertEqual(fam_profile["etag"], '"masach-profile-v1:1:family"')
        self.assertEqual(headers.get("ETag"), fam_profile["etag"])
        self.assertEqual([a["packageId"] for a in fam_profile["visibleApps"]],
                         ["com.example.synthetic.player", "com.example.synthetic.settings"])
        # Family cannot write/profile admin/updates/link.
        for method, path, body, expected in [
            ("PUT", f"/v1/devices/{d1}/profile", profile_body(["com.example.synthetic.player"], []), 403),
            ("GET", f"/v1/devices/{d1}/grants", None, 403),
            ("GET", f"/v1/devices/{d1}/updates", None, 403),
            ("POST", f"/v1/devices/{d1}/updates/commands",
             {"protocolVersion": "1.0", "requestId": "req_fam_upd", "action": "check"}, 403),
            ("POST", f"/v1/devices/{d1}/commands",
             {"protocolVersion": "1.0", "requestId": "req_fam_link", "action": "openLink",
              "params": {"url": "https://media.example.com/v.mp4", "openMode": "auto"}}, 403),
        ]:
            status, body_resp, _, _ = await env.request(
                method, path, cookie=self.family["cookie"], origin=env.config.public_origin,
                csrf=self.family["csrf"], headers={"If-Match": '"masach-profile-v1:1:owner"'},
                json_body=body,
            )
            self.assertEqual(status, expected, (method, path, body_resp))
        # Family can navigate; openApp only for visible allowlisted package.
        status, rec, _, _ = await env.request(
            "POST", f"/v1/devices/{d1}/commands", cookie=self.family["cookie"],
            origin=env.config.public_origin, csrf=self.family["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": "req_fam_nav1",
                       "action": "nav.left", "params": {}},
        )
        self.assertEqual(status, 202)
        msg = await self.ws1.receive_json(timeout=2)
        self.assertEqual(msg["action"], "nav.left")
        await self.ws1.send_str(json.dumps({
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": d1, "instanceId": self.tv1["instance_id"],
            "requestId": "req_fam_nav1", "sequence": msg["sequence"], "status": "applied",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "result": {"outcome": "navigated", "disposition": None, "handedOff": False},
            "rejection": None,
        }))
        await asyncio.sleep(0.03)
        status, rec, _, _ = await env.request(
            "POST", f"/v1/devices/{d1}/commands", cookie=self.family["cookie"],
            origin=env.config.public_origin, csrf=self.family["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": "req_fam_app1", "action": "openApp",
                       "params": {"packageId": "com.example.synthetic.player"}},
        )
        self.assertEqual(status, 202)
        msg2 = await self.ws1.receive_json(timeout=2)
        self.assertEqual(msg2["action"], "openApp")
        self.assertEqual(msg2["params"]["packageId"], "com.example.synthetic.player")
        await self.ws1.send_str(json.dumps({
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": d1, "instanceId": self.tv1["instance_id"],
            "requestId": "req_fam_app1", "sequence": msg2["sequence"], "status": "applied",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "result": {"outcome": "app_launched", "disposition": None, "handedOff": False},
            "rejection": None,
        }))
        await asyncio.sleep(0.03)
        status, conflict, _, _ = await env.request(
            "POST", f"/v1/devices/{d1}/commands", cookie=self.family["cookie"],
            origin=env.config.public_origin, csrf=self.family["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": "req_fam_app2", "action": "openApp",
                       "params": {"packageId": "com.example.synthetic.gallery"}},
        )
        self.assertEqual(status, 409)
        self.assertEqual(conflict["error"]["code"], "conflict")
        # Guest has no device/profile/control access beyond link.share.
        status, gdevices, _, _ = await env.request("GET", "/v1/devices", cookie=self.guest["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(gdevices["devices"], [])
        for method, path, body in [
            ("GET", f"/v1/devices/{d1}", None),
            ("GET", f"/v1/devices/{d1}/profile", None),
            ("GET", f"/v1/devices/{d1}/grants", None),
            ("GET", f"/v1/devices/{d1}/updates", None),
            ("POST", f"/v1/devices/{d1}/commands",
             {"protocolVersion": "1.0", "requestId": "req_guest_nav", "action": "nav.left", "params": {}}),
        ]:
            status, body_resp, _, _ = await env.request(
                method, path, cookie=self.guest["cookie"], origin=env.config.public_origin,
                csrf=self.guest["csrf"], json_body=body,
            )
            self.assertEqual(status, 403, (method, path, body_resp))


class RevocationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        env = self.env
        self.tv1 = await env.enroll_tv("סלון")
        self.tv2 = await env.enroll_tv("חדר שינה")
        self.owner1 = await env.pair_browser(self.tv1, "room_owner")
        self.family1 = await env.pair_browser(self.tv1, "family_remote")
        self.family2 = await env.pair_browser(self.tv1, "family_remote")
        self.family3 = await env.pair_browser(self.tv1, "family_remote")
        self.owner2 = await env.pair_browser(self.tv2, "room_owner")
        self.ws1 = await env.open_tv_ws(self.tv1)
        self.ws2 = await env.open_tv_ws(self.tv2)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_grant_revoke_idempotent_and_cross_transport(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        d2 = self.tv2["device_id"]
        path = f"/v1/devices/{d1}/grants/{self.family1['grant']['grantId']}"
        # Auth/Origin/CSRF checks.
        status, body, _, _ = await env.request(
            "DELETE", path, cookie=self.owner1["cookie"], csrf=self.owner1["csrf"]
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, _, _ = await env.request(
            "DELETE", path, cookie=self.owner1["cookie"], origin=env.config.public_origin
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")
        status, body, _, _ = await env.request(
            "DELETE", path, cookie=self.owner1["cookie"], origin=env.config.public_origin, csrf="x" * 43
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")
        # Family cannot revoke grants.
        status, body, _, _ = await env.request(
            "DELETE", path, cookie=self.family1["cookie"], origin=env.config.public_origin,
            csrf=self.family1["csrf"],
        )
        self.assertEqual(status, 403)
        # Foreign device path hides existence.
        status, body, _, _ = await env.request(
            "DELETE", f"/v1/devices/{d2}/grants/{self.family1['grant']['grantId']}",
            cookie=self.owner1["cookie"], origin=env.config.public_origin, csrf=self.owner1["csrf"],
        )
        self.assertEqual(status, 404)
        # Valid owner revocation ends family session and is idempotent.
        status, rev, _, _ = await env.request(
            "DELETE", path, cookie=self.owner1["cookie"],
            origin=env.config.public_origin, csrf=self.owner1["csrf"],
        )
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "grant.schema.json#/$defs/GrantRevocationResponse", rev), [])
        self.assertEqual(rev["status"], "revoked")
        status, body, _, _ = await env.request("GET", "/v1/session", cookie=self.family1["cookie"])
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "session_expired")
        status, rev2, _, _ = await env.request(
            "DELETE", path, cookie=self.owner1["cookie"],
            origin=env.config.public_origin, csrf=self.owner1["csrf"],
        )
        self.assertEqual(status, 200)
        self.assertEqual(rev2, rev)
        # TV mTLS can revoke own room only.
        own_path = f"/v1/devices/{d1}/grants/{self.family2['grant']['grantId']}"
        status, rev_tv, _, _ = await env.request("DELETE", own_path, ssl_ctx=self.tv1["ssl"])
        self.assertEqual(status, 200)
        status, rev_tv2, _, _ = await env.request("DELETE", own_path, ssl_ctx=self.tv1["ssl"])
        self.assertEqual(rev_tv2, rev_tv)
        status, _, _, _ = await env.request(
            "DELETE", f"/v1/devices/{d2}/grants/{self.owner2['grant']['grantId']}", ssl_ctx=self.tv1["ssl"]
        )
        self.assertEqual(status, 404)
        # Console session can revoke grants too.
        console_path = f"/v1/devices/{d1}/grants/{self.family3['grant']['grantId']}"
        status, rev_c, _ = await env.console("DELETE", console_path)
        self.assertEqual(status, 200)
        status, rev_c2, _ = await env.console("DELETE", console_path)
        self.assertEqual(rev_c2, rev_c)
        # Grants list reflects revoked status.
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{d1}/grants", cookie=self.owner1["cookie"]
        )
        self.assertEqual(status, 200)
        by_id = {g["grantId"]: g for g in grants["grants"]}
        self.assertEqual(by_id[self.family1["grant"]["grantId"]]["status"], "revoked")
        self.assertEqual(by_id[self.family2["grant"]["grantId"]]["status"], "revoked")
        self.assertEqual(by_id[self.family3["grant"]["grantId"]]["status"], "revoked")

    async def test_console_device_revoke_wss_4403_and_repair(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        d2 = self.tv2["device_id"]
        status, rev, _ = await env.console("POST", f"/v1/console/devices/{d2}/revoke")
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "grant.schema.json#/$defs/ConsoleDeviceRevokeResponse", rev), [])
        msg = await self.ws2.receive_json(timeout=2)
        self.assertEqual(msg["type"], "revoked")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/RevokedMessage", msg), [])
        self.assertEqual(msg["reason"], "console_revoked")
        close_msg = await self.ws2.receive(timeout=2)
        self.assertEqual(close_msg.type, WSMsgType.CLOSE)
        self.assertEqual(close_msg.data, 4403)
        # Sessions ended and certificate rejected.
        status, body, _, _ = await env.request("GET", "/v1/session", cookie=self.owner2["cookie"])
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "session_expired")
        status, body, _, _ = await env.request("GET", f"/v1/devices/{d2}/grants", ssl_ctx=self.tv2["ssl"])
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "forbidden")
        with self.assertRaises(aiohttp.WSServerHandshakeError) as ctx:
            await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=self.tv2["ssl"])
        self.assertEqual(ctx.exception.status, 403)
        # Idempotent repeat and unknown device.
        status, rev2, _ = await env.console("POST", f"/v1/console/devices/{d2}/revoke")
        self.assertEqual(status, 200)
        self.assertEqual(rev2, rev)
        status, body, _ = await env.console("POST", "/v1/console/devices/dev_unknown_0001/revoke")
        self.assertEqual(status, 404)
        # Room 1 unaffected and still live.
        status, hb, _, _ = await env.request("GET", f"/v1/devices/{d1}", cookie=self.owner1["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(hb["device"]["availability"], "online")
        await self.ws1.send_str(json.dumps(heartbeat_payload(d1, self.tv1["instance_id"], state_revision=1)))
        ack = await self.ws1.receive_json(timeout=2)
        self.assertEqual(ack["type"], "heartbeat.ack")
        # Re-pairing creates a fresh deviceId (old cert/key can never return).
        tv_new = await env.enroll_tv("חדר שינה")
        self.assertNotEqual(tv_new["device_id"], d2)
        status, _, _, _ = await env.request("GET", f"/v1/devices/{tv_new['device_id']}/grants", ssl_ctx=tv_new["ssl"])
        self.assertEqual(status, 200)
        audits = env.server.store.fetchall("SELECT action_type FROM audit")
        self.assertTrue(any(a["action_type"] == "device.revoke" for a in audits))


class WssProtocolTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_mtls_required_protocol_negotiation_and_state_truth(self) -> None:
        env = self.env
        tv = self.tv
        dev = tv["device_id"]
        # No client cert -> 401/403 before websocket upgrade.
        status, body, _, _ = await env.request("GET", "/v1/tv")
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "unauthenticated")
        # Upgrade-required response for valid mTLS non-websocket GET.
        status, body, headers, _ = await env.request("GET", "/v1/tv", ssl_ctx=tv["ssl"])
        self.assertEqual(status, 426)
        self.assertEqual(headers.get("Upgrade"), "websocket")
        # First message must be hello.
        ws = await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=tv["ssl"])
        env.websockets.append(ws)
        await ws.send_str(json.dumps(home_state(dev, tv["instance_id"])))
        err = await ws.receive_json(timeout=2)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "out_of_order")
        close_msg = await ws.receive(timeout=2)
        self.assertEqual(close_msg.type, WSMsgType.CLOSE)
        self.assertEqual(ws.close_code, 4400)
        # Protocol mismatch: hello.reject + close 4400, upgrade instruction.
        ws = await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=tv["ssl"])
        env.websockets.append(ws)
        await ws.send_str(json.dumps(hello_payload(dev, tv["instance_id"], min_v="2.0", max_v="2.0")))
        rej = await ws.receive_json(timeout=2)
        self.assertEqual(rej["type"], "hello.reject")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/HelloRejectMessage", rej), [])
        self.assertEqual(rej["code"], "protocol_version_mismatch")
        close_msg = await ws.receive(timeout=2)
        self.assertEqual(close_msg.type, WSMsgType.CLOSE)
        self.assertEqual(ws.close_code, 4400)
        # Device mismatch in hello rejected.
        ws = await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=tv["ssl"])
        env.websockets.append(ws)
        await ws.send_str(json.dumps(hello_payload("dev_wrong_0001", tv["instance_id"])))
        err = await ws.receive_json(timeout=2)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "invalid_message")
        self.assertTrue(err["fatal"])
        close_msg = await ws.receive(timeout=2)
        self.assertEqual(close_msg.type, WSMsgType.CLOSE)
        self.assertEqual(ws.close_code, 4401)
        # Valid hello.ack contract and constants.
        ws = await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=tv["ssl"])
        env.websockets.append(ws)
        await ws.send_str(json.dumps(hello_payload(dev, tv["instance_id"])))
        ack = await ws.receive_json(timeout=2)
        self.assertEqual(ack["type"], "hello.ack")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/HelloAckMessage", ack), [])
        self.assertEqual(ack["negotiatedProtocol"], "1.0")
        self.assertEqual(ack["heartbeatIntervalMs"], 15000)
        self.assertEqual(ack["heartbeatTimeoutMs"], 45000)
        self.assertEqual(ack["commandExpiryMs"], 2000)
        self.assertEqual(ack["openLinkExpiryMs"], 10000)
        self.assertEqual(ack["updateCommandExpiryMs"], 5000)
        self.assertEqual(ack["dedupeWindowMs"], 600000)
        self.assertTrue(all(ack["hubCapabilities"].values()))
        # Valid state becomes device truth.
        await ws.send_str(json.dumps(home_state(dev, tv["instance_id"], revision=1)))
        await asyncio.sleep(0.03)
        status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=self.owner["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "device.schema.json#/$defs/DeviceResponse", dev_resp), [])
        self.assertEqual(dev_resp["device"]["availability"], "online")
        self.assertEqual(dev_resp["device"]["state"]["foreground"], "home")
        # Truth semantic violations rejected without overwriting state.
        bad_playback = {
            "status": "playing", "route": "external_browser", "requestId": "req_x_0001",
            "errorCode": None, "firstFrameAt": None, "updatedAt": "2026-12-16T10:00:00Z",
        }
        bad = state_payload(dev, tv["instance_id"], revision=2, playback=bad_playback)
        await ws.send_str(json.dumps(bad))
        err = await ws.receive_json(timeout=2)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "invalid_message")
        self.assertFalse(err["fatal"])
        status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=self.owner["cookie"])
        self.assertEqual(dev_resp["device"]["state"]["stateRevision"], 1)
        # approval_modal cannot claim acceptingCommands=true.
        bad_modal = state_payload(
            dev, tv["instance_id"], revision=2, foreground="approval_modal",
            remote_status="approval_modal", accepting=True, reason="approval_modal_active",
            local_active=True, approval_kind="pairing",
        )
        await ws.send_str(json.dumps(bad_modal))
        err = await ws.receive_json(timeout=2)
        self.assertEqual(err["code"], "invalid_message")
        # paused cannot claim acceptingCommands=true.
        bad_paused = state_payload(
            dev, tv["instance_id"], revision=2, foreground="external_app",
            remote_status="paused", accepting=True, reason="home_not_foreground",
            local_active=False, approval_kind=None,
        )
        await ws.send_str(json.dumps(bad_paused))
        err = await ws.receive_json(timeout=2)
        self.assertEqual(err["code"], "invalid_message")
        status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=self.owner["cookie"])
        self.assertEqual(dev_resp["device"]["state"]["stateRevision"], 1)
        # Monitoring window does not invent playback; heartbeat ack.
        await ws.send_str(json.dumps(heartbeat_payload(dev, tv["instance_id"], state_revision=1)))
        hb = await ws.receive_json(timeout=2)
        self.assertEqual(hb["type"], "heartbeat.ack")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/HeartbeatAckMessage", hb), [])
        # Stale instanceId rejected and socket closed.
        await ws.send_str(json.dumps(home_state(dev, "instance_stale_0001", revision=3)))
        err = await ws.receive_json(timeout=2)
        self.assertEqual(err["code"], "stale_instance")
        self.assertTrue(err["fatal"])
        close_msg = await ws.receive(timeout=2)
        self.assertEqual(close_msg.type, WSMsgType.CLOSE)
        self.assertEqual(ws.close_code, 4401)
        await asyncio.sleep(0.05)
        status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=self.owner["cookie"])
        self.assertEqual(dev_resp["device"]["availability"], "unavailable")
        self.assertIsNone(dev_resp["device"]["state"])

    async def test_hello_timeout_and_heartbeat_timeout_4408(self) -> None:
        env = HubEnv(timing=Timing(
            heartbeat_timeout_seconds=0.5, sweep_interval_seconds=0.04,
            hello_timeout_seconds=0.25, pairing_claim_rate=100,
        ))
        await env.start()
        try:
            tv = await env.enroll_tv("חדר")
            owner = await env.pair_browser(tv, "room_owner")
            dev = tv["device_id"]
            # No hello within hello timeout -> close 4400.
            ws = await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=tv["ssl"])
            close_msg = await ws.receive(timeout=2)
            self.assertEqual(close_msg.type, WSMsgType.CLOSE)
            self.assertEqual(ws.close_code, 4400)
            # Heartbeat keeps connection alive; silence closes 4408.
            ws2 = await env.open_tv_ws(tv)
            await ws2.send_str(json.dumps(heartbeat_payload(dev, tv["instance_id"], state_revision=1)))
            ack = await ws2.receive_json(timeout=2)
            self.assertEqual(ack["type"], "heartbeat.ack")
            await asyncio.sleep(0.3)
            status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=owner["cookie"])
            self.assertEqual(dev_resp["device"]["availability"], "online")
            await ws2.send_str(json.dumps(heartbeat_payload(dev, tv["instance_id"], state_revision=1)))
            await ws2.receive_json(timeout=2)
            await asyncio.sleep(0.3)
            status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=owner["cookie"])
            self.assertEqual(dev_resp["device"]["availability"], "online")
            # Now stop heartbeats: sweep closes with 4408.
            close_msg = await ws2.receive(timeout=2)
            self.assertEqual(close_msg.type, WSMsgType.CLOSE)
            self.assertEqual(ws2.close_code, 4408)
            status, dev_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=owner["cookie"])
            self.assertEqual(dev_resp["device"]["availability"], "unavailable")
        finally:
            await env.stop()


class CertificateRenewalTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    def _client_ssl(self, enrollment, key, name):
        import ssl
        folder = self.env.root / name
        folder.mkdir()
        (folder / "cert.pem").write_text(enrollment["certificateChainPem"][0], encoding="ascii")
        (folder / "key.pem").write_bytes(key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
        ))
        ctx = ssl.create_default_context(cafile=str(self.env.pki["ca_cert"]))
        ctx.load_cert_chain(str(folder / "cert.pem"), str(folder / "key.pem"))
        return ctx

    async def _renewal_challenge(self, ssl_ctx):
        return await self.env.request(
            "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=ssl_ctx,
            json_body={"protocolVersion": "1.0", "purpose": "tv_renewal"},
        )

    def _renew_body(self, ch, key, jwk, auth_fp):
        from hub.crypto import public_jwk_thumbprint, renewal_transcript
        transcript = renewal_transcript(
            ch["challengeId"], ch["nonce"], ch["purpose"],
            ch["deviceId"], ch["roomId"], auth_fp,
            public_jwk_thumbprint(jwk),
        )
        return {
            "protocolVersion": "1.0",
            "challengeId": ch["challengeId"],
            "clientPublicKey": jwk,
            "proof": sign_proof(key, transcript),
        }

    async def test_bound_renewal_recovery_grace_and_replay(self) -> None:
        env = self.env
        tv = self.tv
        dev = tv["device_id"]
        old_fp = tv["enrollment"]["certificateFingerprintSha256"]
        # Enrollment challenge purpose cannot authorize renewal.
        status, enroll_ch, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "tv_claim",
        })
        self.assertEqual(status, 201)
        # Wrong purpose / identity fields in challenge request rejected.
        status, body, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=tv["ssl"],
            json_body={"protocolVersion": "1.0", "purpose": "tv_claim"},
        )
        self.assertEqual(status, 400)
        status, body, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=tv["ssl"],
            json_body={"protocolVersion": "1.0", "purpose": "tv_renewal", "deviceId": dev},
        )
        self.assertEqual(status, 400)
        status, ch, _, _ = await self._renewal_challenge(tv["ssl"])
        self.assertEqual(status, 201, ch)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/TvCertificateRenewalChallengeResponse", ch), [])
        self.assertEqual(ch["purpose"], "tv_renewal")
        self.assertEqual(ch["deviceId"], dev)
        self.assertEqual(ch["roomId"], tv["room_id"])
        self.assertEqual(ch["authCertificateFingerprintSha256"], old_fp)
        self.assertRegex(ch["nonce"], r"^[A-Za-z0-9_-]{43}$")
        new_key, new_jwk = gen_key_jwk()
        renew_body = self._renew_body(ch, new_key, new_jwk, old_fp)
        # Legacy empty-code / wrong transcript and use of enrollment challenge fail.
        from hub.crypto import pairing_transcript, public_jwk_thumbprint, renewal_transcript, renewal_transcript, public_jwk_thumbprint
        legacy_proof = sign_proof(new_key, pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], ""))
        status, err, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renew", ssl_ctx=tv["ssl"],
            json_body=dict(renew_body, proof=legacy_proof),
        )
        self.assertEqual(status, 401)
        self.assertEqual(err["error"]["code"], "pairing_failed")
        enroll_transcript = renewal_transcript(
            enroll_ch["challengeId"], enroll_ch["nonce"], enroll_ch["purpose"], dev, tv["room_id"],
            old_fp, public_jwk_thumbprint(new_jwk),
        )
        status, err, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renew", ssl_ctx=tv["ssl"],
            json_body={
                "protocolVersion": "1.0", "challengeId": enroll_ch["challengeId"],
                "clientPublicKey": new_jwk, "proof": sign_proof(new_key, enroll_transcript),
            },
        )
        self.assertEqual(status, 401)
        self.assertEqual(err["error"]["code"], "pairing_failed")
        # Valid renewal rotates atomically and returns contract response.
        status, renewed, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renew", ssl_ctx=tv["ssl"], json_body=renew_body
        )
        self.assertEqual(status, 200, renewed)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/TvCertificateRenewalResponse", renewed), [])
        enrollment = renewed["enrollment"]
        self.assertEqual(enrollment["deviceId"], dev)
        self.assertEqual(enrollment["roomId"], tv["room_id"])
        self.assertNotEqual(enrollment["certificateFingerprintSha256"], old_fp)
        cert = x509.load_pem_x509_certificate(enrollment["certificateChainPem"][0].encode("ascii"))
        import hashlib
        self.assertEqual(
            hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest(),
            enrollment["certificateFingerprintSha256"],
        )
        new_ssl = self._client_ssl(enrollment, new_key, "tv_rotated_1")
        # Replay of used challenge (with old or new cert) rejected.
        for ctx_ssl in (tv["ssl"], new_ssl):
            status, err, _, _ = await env.request(
                "POST", "/v1/tv/certificates/renew", ssl_ctx=ctx_ssl, json_body=renew_body
            )
            self.assertEqual(status, 401)
            self.assertEqual(err["error"]["code"], "pairing_failed")
        # Rotated active cert works; old active cert only works on renewal endpoints.
        status, grants, _, _ = await env.request("GET", f"/v1/devices/{dev}/grants", ssl_ctx=new_ssl)
        self.assertEqual(status, 200)
        status, body_old, _, _ = await env.request("GET", f"/v1/devices/{dev}/grants", ssl_ctx=tv["ssl"])
        self.assertEqual(status, 401)
        status, body_old, _, _ = await env.request(
            "POST", "/v1/tv/pairing-sessions", ssl_ctx=tv["ssl"],
            json_body={"protocolVersion": "1.0", "requestedRole": "family_remote"},
        )
        self.assertEqual(status, 401)
        with self.assertRaises(aiohttp.WSServerHandshakeError) as ctx:
            await env.http.ws_connect(f"wss://localhost:{env.port}/v1/tv", ssl=tv["ssl"])
        self.assertEqual(ctx.exception.status, 401)
        # Challenge cannot be used by another device.
        tv2 = await env.enroll_tv("חדר שני")
        status, ch_new, _, _ = await self._renewal_challenge(new_ssl)
        self.assertEqual(status, 201)
        k2, jwk2 = gen_key_jwk()
        proof2 = self._renew_body(ch_new, k2, jwk2, old_fp)  # wrong auth fp too
        proof2["proof"] = sign_proof(k2, renewal_transcript(
            ch_new["challengeId"], ch_new["nonce"], ch_new["purpose"],
            dev, tv["room_id"], old_fp, public_jwk_thumbprint(jwk2),
        ))
        status, err, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renew", ssl_ctx=tv2["ssl"], json_body=proof2
        )
        self.assertEqual(status, 401)
        self.assertEqual(err["error"]["code"], "pairing_failed")
        # Recovery via old certificate on renewal endpoints only; lost response path.
        status, ch_rec, _, _ = await self._renewal_challenge(tv["ssl"])
        self.assertEqual(status, 201, ch_rec)
        self.assertEqual(ch_rec["authCertificateFingerprintSha256"], old_fp)
        rec_key, rec_jwk = gen_key_jwk()
        rec_body = self._renew_body(ch_rec, rec_key, rec_jwk, old_fp)
        # Active new cert cannot consume challenge bound to old recovery cert.
        status, err, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renew", ssl_ctx=new_ssl, json_body=rec_body
        )
        self.assertEqual(status, 401)
        self.assertEqual(err["error"]["code"], "pairing_failed")
        status, renewed2, _, _ = await env.request(
            "POST", "/v1/tv/certificates/renew", ssl_ctx=tv["ssl"], json_body=rec_body
        )
        self.assertEqual(status, 200, renewed2)
        new2_ssl = self._client_ssl(renewed2["enrollment"], rec_key, "tv_rotated_2")
        status, grants2, _, _ = await env.request("GET", f"/v1/devices/{dev}/grants", ssl_ctx=new2_ssl)
        self.assertEqual(status, 200)
        # After rotation old active becomes recovery-only too, not usable for normal APIs.
        status, _, _, _ = await env.request("GET", f"/v1/devices/{dev}/grants", ssl_ctx=new_ssl)
        self.assertEqual(status, 401)

    async def test_recovery_grace_expiry(self) -> None:
        env = HubEnv(timing=Timing(recovery_grace_seconds=0.3, sweep_interval_seconds=0.05))
        await env.start()
        try:
            tv = await env.enroll_tv("חדר")
            old_fp = tv["enrollment"]["certificateFingerprintSha256"]
            status, ch, _, _ = await env.request(
                "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=tv["ssl"],
                json_body={"protocolVersion": "1.0", "purpose": "tv_renewal"},
            )
            self.assertEqual(status, 201)
            key, jwk = gen_key_jwk()
            from hub.crypto import renewal_transcript, public_jwk_thumbprint
            transcript = renewal_transcript(
                ch["challengeId"], ch["nonce"], ch["purpose"], ch["deviceId"],
                ch["roomId"], old_fp, public_jwk_thumbprint(jwk),
            )
            status, renewed, _, _ = await env.request(
                "POST", "/v1/tv/certificates/renew", ssl_ctx=tv["ssl"],
                json_body={
                    "protocolVersion": "1.0", "challengeId": ch["challengeId"],
                    "clientPublicKey": jwk, "proof": sign_proof(key, transcript),
                },
            )
            self.assertEqual(status, 200, renewed)
            # Recovery works immediately.
            status, ch_rec, _, _ = await env.request(
                "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=tv["ssl"],
                json_body={"protocolVersion": "1.0", "purpose": "tv_renewal"},
            )
            self.assertEqual(status, 201)
            await asyncio.sleep(0.4)
            status, err, _, _ = await env.request(
                "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=tv["ssl"],
                json_body={"protocolVersion": "1.0", "purpose": "tv_renewal"},
            )
            self.assertEqual(status, 401)
            self.assertEqual(err["error"]["code"], "session_expired")
            # Active certificate still works.
            import ssl
            folder = env.root / "tv_grace"
            folder.mkdir()
            (folder / "cert.pem").write_text(renewed["enrollment"]["certificateChainPem"][0], encoding="ascii")
            (folder / "key.pem").write_bytes(key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
            ))
            new_ssl = ssl.create_default_context(cafile=str(env.pki["ca_cert"]))
            new_ssl.load_cert_chain(str(folder / "cert.pem"), str(folder / "key.pem"))
            status, ch_new, _, _ = await env.request(
                "POST", "/v1/tv/certificates/renewal-challenges", ssl_ctx=new_ssl,
                json_body={"protocolVersion": "1.0", "purpose": "tv_renewal"},
            )
            self.assertEqual(status, 201)
        finally:
            await env.stop()


class SessionLogoutTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        env = self.env
        self.tv1 = await env.enroll_tv("סלון")
        self.tv2 = await env.enroll_tv("חדר שינה")
        self.owner1 = await env.pair_browser(self.tv1, "room_owner")
        self.family1 = await env.pair_browser(self.tv1, "family_remote")
        self.guest1 = await env.pair_browser(self.tv1, "guest_share")
        self.owner2 = await env.pair_browser(self.tv2, "room_owner")
        self.family2 = await env.pair_browser(self.tv2, "family_remote")

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def _logout(self, who: dict) -> tuple[int, object, dict, list[str]]:
        env = self.env
        return await env.request(
            "DELETE", "/v1/session", cookie=who["cookie"],
            origin=env.config.public_origin, csrf=who["csrf"],
        )

    async def test_logout_checks_host_origin_csrf_and_invalidates_only_current_cookie(self) -> None:
        env = self.env
        owner = self.owner1
        clear_cookie = "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"
        # Missing/bogus cookie fail closed.
        status, body, _, cookies = await env.request("DELETE", "/v1/session")
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "unauthenticated")
        self.assertEqual(cookies, [])
        status, body, _, _ = await env.request(
            "DELETE", "/v1/session", cookie="bogus", origin=env.config.public_origin, csrf=owner["csrf"]
        )
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "session_expired")
        # Valid session still requires exact Host, Origin and CSRF.
        status, body, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=owner["cookie"], headers={"Host": "evil.example"},
            origin=env.config.public_origin, csrf=owner["csrf"],
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "host_not_allowed")
        status, body, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=owner["cookie"], csrf=owner["csrf"]
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=owner["cookie"], origin="https://evil.example", csrf=owner["csrf"]
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=owner["cookie"], origin=env.config.public_origin
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")
        status, body, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=owner["cookie"],
            origin=env.config.public_origin, csrf="x" * 43,
        )
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")
        # Failed attempts did not end the session.
        status, body, _, _ = await env.request("GET", "/v1/session", cookie=owner["cookie"])
        self.assertEqual(status, 200, body)
        # Valid logout returns contract shape and expires the cookie.
        status, body, headers, cookies = await self._logout(owner)
        self.assertEqual(status, 200, body)
        self.assertEqual(env.server.hub.contracts.errors(
            "session.schema.json#/$defs/SessionLogoutResponse", body), [])
        self.assertEqual(body["status"], "logged_out")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertEqual(cookies, [clear_cookie])
        self.assertNotIn(owner["cookie"], cookies[0])
        # Old cookie is unusable for both GET and repeated DELETE.
        status, body, _, _ = await env.request("GET", "/v1/session", cookie=owner["cookie"])
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "session_expired")
        status, body, _, _ = await self._logout(owner)
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "session_expired")
        # Other sessions on both rooms remain valid.
        for who in (self.family1, self.guest1, self.owner2, self.family2):
            status, session_body, _, _ = await env.request("GET", "/v1/session", cookie=who["cookie"])
            self.assertEqual(status, 200, session_body)
            self.assertEqual(len(session_body["grants"]), 1)
        # Logout did not revoke grants or devices: logged-out owner grant is still active.
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv1['device_id']}/grants", ssl_ctx=self.tv1["ssl"]
        )
        self.assertEqual(status, 200)
        by_id = {g["grantId"]: g for g in grants["grants"]}
        owner_grant = by_id[owner["grant"]["grantId"]]
        self.assertEqual(owner_grant["status"], "active")
        self.assertIsNone(owner_grant["revokedAt"])
        audits = env.server.store.fetchall(
            "SELECT result FROM audit WHERE action_type='session.logout'"
        )
        self.assertEqual([a["result"] for a in audits], ["ok"])

    async def test_logout_supports_owner_family_guest_and_leaves_other_sessions_alone(self) -> None:
        env = self.env
        clear_cookie = "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"
        order = [
            ("family_remote", self.family1, self.tv1),
            ("guest_share", self.guest1, self.tv1),
            ("room_owner", self.owner1, self.tv1),
            ("room_owner", self.owner2, self.tv2),
            ("family_remote", self.family2, self.tv2),
        ]
        remaining = [who for _, who, _ in order]
        for role, who, _tv in order:
            self.assertEqual(who["grant"]["role"], role)
            status, body, _, cookies = await self._logout(who)
            self.assertEqual(status, 200, (role, body))
            self.assertEqual(body, {"protocolVersion": "1.0", "status": "logged_out"})
            self.assertEqual(cookies, [clear_cookie])
            remaining.remove(who)
            # Logging out the presented browser never touches remaining sessions.
            for other in remaining:
                status, session_body, _, _ = await env.request(
                    "GET", "/v1/session", cookie=other["cookie"]
                )
                self.assertEqual(status, 200, (role, session_body))
            status, error_body, _, _ = await env.request(
                "GET", "/v1/session", cookie=who["cookie"]
            )
            self.assertEqual(status, 401, (role, error_body))
            self.assertEqual(error_body["error"]["code"], "session_expired")
        # Every grant remains active (sign-out is distinct from revocation).
        for tv, sessions in (
            (self.tv1, (self.owner1, self.family1, self.guest1)),
            (self.tv2, (self.owner2, self.family2)),
        ):
            status, grants, _, _ = await env.request(
                "GET", f"/v1/devices/{tv['device_id']}/grants", ssl_ctx=tv["ssl"]
            )
            self.assertEqual(status, 200, grants)
            by_id = {g["grantId"]: g for g in grants["grants"]}
            for who in sessions:
                row = by_id[who["grant"]["grantId"]]
                self.assertEqual(row["status"], "active")
                self.assertIsNone(row["revokedAt"])
        # Devices remain enrolled and live for future pairing/control.
        status, dev_body, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv1['device_id']}/grants", ssl_ctx=self.tv1["ssl"]
        )
        self.assertEqual(status, 200)
        self.assertIn("grants", dev_body)


if __name__ == "__main__":
    unittest.main()
