from __future__ import annotations

import asyncio
import json
import logging
import unittest

import aiohttp
from cryptography import x509
from cryptography.hazmat.primitives import serialization
from aiohttp import WSMsgType

from hub.config import Timing, DEFAULT_CONTRACTS_DIR
from hub.crypto import pairing_transcript
from hub.tests.support import (
    HubEnv, COOKIE_NAME, default_capabilities, gen_key_jwk, sign_proof,
    heartbeat_payload, hello_payload, home_state, modal_state, paused_state,
    put_profile_acked, state_payload,
)


def load_contract_example(name: str):
    return json.loads((DEFAULT_CONTRACTS_DIR / "examples" / "valid" / name).read_text(encoding="utf-8"))


class ProfileTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.family = await self.env.pair_browser(self.tv, "family_remote")
        self.ws = await self.env.open_tv_ws(self.tv)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    def body(self, **overrides):
        b = {
            "schemaVersion": 1,
            "selectionMode": "selected",
            "order": [
                "com.example.synthetic.settings",
                "com.example.synthetic.player",
                "com.example.synthetic.gallery",
            ],
            "hidden": ["com.example.synthetic.gallery"],
            "wallpaperId": "wallpaper_synthetic_01",
            "motionEnabled": False,
            "nickname": "כינוי בדיקה",
            "roomName": "סלון חדש",
        }
        b.update(overrides)
        return b

    async def put(self, body, if_match=None, cookie=None, csrf=None):
        cookie = cookie or self.owner["cookie"]
        csrf = csrf or self.owner["csrf"]
        headers = {}
        if if_match is not None:
            headers["If-Match"] = if_match
        return await self.env.request(
            "PUT", f"/v1/devices/{self.tv['device_id']}/profile",
            cookie=cookie, origin=self.env.config.public_origin, csrf=csrf,
            headers=headers, json_body=body,
        )

    async def test_etag_conflicts_semantics_and_tv_gating(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        # Initial owner profile.
        status, doc, headers, _ = await env.request("GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors("profile.schema.json#/$defs/ProfileDocument", doc), [])
        self.assertEqual(doc["revision"], 0)
        self.assertEqual(doc["etag"], '"masach-profile-v1:0:owner"')
        self.assertEqual(headers.get("ETag"), doc["etag"])
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        # Family projection before edits.
        status, fam, fheaders, _ = await env.request("GET", f"/v1/devices/{dev}/profile", cookie=self.family["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors("profile.schema.json#/$defs/ProfileFamilyView", fam), [])
        self.assertEqual(fam["view"], "family_remote")
        self.assertEqual(fam["etag"], '"masach-profile-v1:0:family"')
        self.assertEqual(fam["visibleApps"], [])
        # Family cannot write.
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:0:owner"',
                                            cookie=self.family["cookie"], csrf=self.family["csrf"])
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "forbidden")
        # Missing / invalid If-Match.
        status, body, _, _ = await self.put(self.body())
        self.assertEqual(status, 428)
        self.assertEqual(body["error"]["code"], "precondition_required")
        for bad in ['W/"masach-profile-v1:0:owner"', "*", '"masach-profile-v1:0:family"',
                    '"masach-profile-v1:0:owner", "masach-profile-v1:1:owner"']:
            status, body, _, _ = await self.put(self.body(), if_match=bad)
            self.assertEqual(status, 400, (bad, body))
            self.assertEqual(body["error"]["code"], "invalid_request")
        # Stale valid strong ETag conflict details.
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:9:owner"')
        self.assertEqual(status, 412)
        self.assertEqual(body["error"]["code"], "profile_conflict")
        det = body["error"]["details"]
        self.assertEqual(det["expectedEtag"], '"masach-profile-v1:9:owner"')
        self.assertEqual(det["currentEtag"], '"masach-profile-v1:0:owner"')
        self.assertEqual(det["currentRevision"], 0)
        self.assertTrue(det["conflictPaths"])
        # Semantic and schema invalid writes.
        status, body, _, _ = await self.put(self.body(hidden=["com.example.synthetic.notordered"]),
                                            if_match='"masach-profile-v1:0:owner"')
        self.assertEqual(status, 400)
        status, body, _, _ = await self.put(self.body(order=["com.example.synthetic.player", "com.example.synthetic.player"]),
                                            if_match='"masach-profile-v1:0:owner"')
        self.assertEqual(status, 400)
        status, body, _, _ = await self.put(dict(self.body(), revision=0),
                                            if_match='"masach-profile-v1:0:owner"')
        self.assertEqual(status, 400)
        # Successful write (requires TV profile.commit/profile.result ack).
        status, result, headers, _ = await put_profile_acked(
            env, self.tv, self.ws, self.owner, self.body(),
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, result)
        self.assertEqual(env.server.hub.contracts.errors("profile.schema.json#/$defs/ProfileWriteResult", result), [])
        self.assertEqual(result["revision"], 1)
        self.assertEqual(result["etag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(headers.get("ETag"), result["etag"])
        status, doc, _, _ = await env.request("GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"])
        self.assertEqual(doc["revision"], 1)
        self.assertEqual(doc["hidden"], ["com.example.synthetic.gallery"])
        self.assertEqual(doc["nickname"], "כינוי בדיקה")
        status, device_resp, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=self.owner["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(device_resp["device"]["name"], "סלון חדש")
        # Family sees only visible order entries.
        status, fam, _, _ = await env.request("GET", f"/v1/devices/{dev}/profile", cookie=self.family["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors("profile.schema.json#/$defs/ProfileFamilyView", fam), [])
        self.assertEqual(fam["etag"], '"masach-profile-v1:1:family"')
        self.assertEqual([a["packageId"] for a in fam["visibleApps"]],
                         ["com.example.synthetic.settings", "com.example.synthetic.player"])
        # Stale retry reports conflict paths.
        status, body, _, _ = await self.put(self.body(hidden=[]), if_match='"masach-profile-v1:0:owner"')
        self.assertEqual(status, 412)
        self.assertEqual(env.server.hub.contracts.errors(
            "error.schema.json#/$defs/ProfileConflictErrorResponse", body), [])
        det = body["error"]["details"]
        self.assertEqual(det["currentRevision"], 1)
        self.assertIn("hidden", det["conflictPaths"])
        # TV must report matching profileRevision before write (contract gap guard).
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:1:owner"')
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "profile_locked")
        # TV reports current profile revision and write proceeds.
        await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=2, profile_revision=1)))
        await asyncio.sleep(0.03)
        status, result, _, _ = await put_profile_acked(
            env, self.tv, self.ws, self.owner, self.body(roomName="סלון מעודכן"),
            '"masach-profile-v1:1:owner"', tv_revision=2,
            tv_etag='"masach-profile-v1:2:owner"',
        )
        self.assertEqual(status, 200, result)
        self.assertEqual(result["revision"], 2)
        # Local lock / approval modal blocks writes.
        await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=3, profile_revision=2, profile_locked=True)))
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:2:owner"')
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "profile_locked")
        await self.ws.send_str(json.dumps(modal_state(dev, self.tv["instance_id"], revision=4, kind="restore")))
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:2:owner"')
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "profile_locked")
        await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=5, profile_revision=2)))
        await asyncio.sleep(0.03)
        # TV offline -> 503 for matching write, 412 still wins for stale ETag.
        await self.ws.close()
        await asyncio.sleep(0.05)
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:2:owner"')
        self.assertEqual(status, 503)
        self.assertEqual(body["error"]["code"], "device_unavailable")
        status, body, _, _ = await self.put(self.body(), if_match='"masach-profile-v1:1:owner"')
        self.assertEqual(status, 412)
        # Owner can still read stored profile offline; device is unavailable.
        status, doc, _, _ = await env.request("GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(doc["revision"], 2)


class CommandsTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(
            command_expiry_ms=150, open_link_expiry_ms=250,
            sweep_interval_seconds=0.03, heartbeat_timeout_seconds=5,
        ))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.ws = await self.env.open_tv_ws(self.tv)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def post_cmd(self, body):
        return await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/commands",
            cookie=self.owner["cookie"], origin=self.env.config.public_origin,
            csrf=self.owner["csrf"], json_body=body,
        )

    async def status_cmd(self, request_id):
        return await self.env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}/commands/{request_id}",
            cookie=self.owner["cookie"],
        )

    async def result(self, request_id, sequence, action, status="applied", outcome="navigated",
                     disposition=None, handed=False, rejection=None):
        dev = self.tv["device_id"]
        if status == "applied":
            result = {"outcome": outcome, "disposition": disposition, "handedOff": handed}
        else:
            result = None
        msg = {
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "requestId": request_id, "sequence": sequence, "status": status,
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "result": result, "rejection": rejection,
        }
        await self.ws.send_str(json.dumps(msg))

    async def test_shared_sequence_and_cross_kind_request_id(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        body_cmd = {"protocolVersion": "1.0", "requestId": "req_cross_0001", "action": "nav.left", "params": {}}
        status, rec, _, _ = await self.post_cmd(body_cmd)
        self.assertEqual(status, 202)
        msg = await self.ws.receive_json(timeout=2)
        self.assertEqual(msg["type"], "command")
        self.assertEqual(msg["sequence"], 1)
        await self.result("req_cross_0001", 1, "nav.left")
        await asyncio.sleep(0.04)
        # Same requestId on update.command conflicts (shared dedupe namespace).
        status, body, _, _ = await env.request(
            "POST", f"/v1/devices/{dev}/updates/commands",
            cookie=self.owner["cookie"], origin=env.config.public_origin, csrf=self.owner["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": "req_cross_0001", "action": "check"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "request_id_reused")
        # Update command uses the next shared sequence.
        status, rec2, _, _ = await env.request(
            "POST", f"/v1/devices/{dev}/updates/commands",
            cookie=self.owner["cookie"], origin=env.config.public_origin, csrf=self.owner["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": "req_cross_0002", "action": "check"},
        )
        self.assertEqual(status, 202)
        upd = await self.ws.receive_json(timeout=2)
        self.assertEqual(upd["type"], "update.command")
        self.assertEqual(upd["action"], "check")
        self.assertEqual(upd["sequence"], 2)
        await self.ws.send_str(json.dumps({
            "type": "update.result", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "requestId": "req_cross_0002", "sequence": 2,
            "action": "check", "status": "applied",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False, "rejection": None,
        }))
        await asyncio.sleep(0.04)
        status, st, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_cross_0002", cookie=self.owner["cookie"]
        )
        self.assertEqual(st["status"], "acknowledged")

    async def test_idempotent_ordered_closed_commands_expiry_and_disconnect(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        # First command accepted (202 receipt only) and delivered as seq 1.
        body1 = {"protocolVersion": "1.0", "requestId": "req_cmd_0001", "action": "nav.left", "params": {}}
        status, receipt, _, _ = await self.post_cmd(body1)
        self.assertEqual(status, 202)
        self.assertEqual(env.server.hub.contracts.errors(
            "command.schema.json#/$defs/CommandReceiptResponse", receipt), [])
        self.assertFalse(receipt["duplicate"])
        self.assertEqual(receipt["action"], "nav.left")
        cmd_msg = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd_msg["type"], "command")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/CommandMessage", cmd_msg), [])
        self.assertEqual(cmd_msg["sequence"], 1)
        self.assertEqual(cmd_msg["connectionId"], self.tv["connection_id"])
        self.assertEqual(cmd_msg["targetInstanceId"], self.tv["instance_id"])
        self.assertEqual(cmd_msg["params"], {})
        # Duplicate requestId returns original receipt and does not re-execute.
        status, dup, _, _ = await self.post_cmd(body1)
        self.assertEqual(status, 202)
        self.assertTrue(dup["duplicate"])
        self.assertEqual(dup["acceptedAt"], receipt["acceptedAt"])
        self.assertEqual(dup["expiresAt"], receipt["expiresAt"])
        # Same requestId with different payload conflicts.
        status, body, _, _ = await self.post_cmd(dict(body1, action="nav.right"))
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "request_id_reused")
        # Second command accepted while first in flight: queued, not sent yet.
        body2 = {"protocolVersion": "1.0", "requestId": "req_cmd_0002", "action": "nav.right", "params": {}}
        status, r2, _, _ = await self.post_cmd(body2)
        self.assertEqual(status, 202)
        try:
            unexpected = await asyncio.wait_for(self.ws.receive_json(), timeout=0.08)
            self.fail(f"second command sent before first finished: {unexpected}")
        except asyncio.TimeoutError:
            pass
        # Invalid action/params closed.
        for bad in [
            {"protocolVersion": "1.0", "requestId": "req_cmd_bad1", "action": "shell.exec", "params": {}},
            {"protocolVersion": "1.0", "requestId": "req_cmd_bad2", "action": "nav.left", "params": {"x": 1}},
            {"protocolVersion": "1.0", "requestId": "req_cmd_bad3", "action": "openApp",
             "params": {"packageId": "com.example.synthetic.player", "component": "x.y"}},
        ]:
            status, body, _, _ = await self.post_cmd(bad)
            self.assertEqual(status, 400, bad)
        # Out-of-order result does not complete the in-flight command.
        await self.result("req_cmd_0001", 99, "nav.left")
        err = await self.ws.receive_json(timeout=2)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "out_of_order")
        status, st, _, _ = await self.status_cmd("req_cmd_0001")
        self.assertEqual(status, 200)
        self.assertEqual(st["status"], "pending")
        # Correct result advances sequence and dispatches next command.
        await self.result("req_cmd_0001", 1, "nav.left")
        cmd2 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd2["type"], "command")
        self.assertEqual(cmd2["sequence"], 2)
        self.assertEqual(cmd2["requestId"], "req_cmd_0002")
        self.assertEqual(cmd2["action"], "nav.right")
        status, st, _, _ = await self.status_cmd("req_cmd_0001")
        self.assertEqual(st["status"], "applied")
        self.assertEqual(st["result"]["outcome"], "navigated")
        self.assertEqual(env.server.hub.contracts.errors(
            "command.schema.json#/$defs/CommandStatusResponse", st), [])
        # Duplicate terminal result rejected without mutating status.
        await self.result("req_cmd_0001", 1, "nav.left")
        err = await self.ws.receive_json(timeout=2)
        self.assertEqual(err["code"], "out_of_order")
        await self.result("req_cmd_0002", 2, "nav.right")
        await asyncio.sleep(0.02)
        # Local approval modal cancels in-flight/queued and rejects new commands.
        body3 = {"protocolVersion": "1.0", "requestId": "req_cmd_0003", "action": "nav.up", "params": {}}
        status, r3, _, _ = await self.post_cmd(body3)
        self.assertEqual(status, 202)
        cmd3 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd3["sequence"], 3)
        await self.ws.send_str(json.dumps(modal_state(dev, self.tv["instance_id"], revision=2, kind="guest_link")))
        cancel = await self.ws.receive_json(timeout=2)
        self.assertEqual(cancel["type"], "command.cancel")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/CommandCancelMessage", cancel), [])
        self.assertEqual(cancel["requestId"], "req_cmd_0003")
        self.assertEqual(cancel["sequence"], 3)
        self.assertEqual(cancel["reason"], "local_approval_modal")
        status, st, _, _ = await self.status_cmd("req_cmd_0003")
        self.assertEqual(st["status"], "cancelled")
        status, body, _, _ = await self.post_cmd({
            "protocolVersion": "1.0", "requestId": "req_cmd_0004", "action": "nav.down", "params": {},
        })
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "approval_modal_active")
        # stopPlayback remains allowed during modal.
        status, r5, _, _ = await self.post_cmd({
            "protocolVersion": "1.0", "requestId": "req_cmd_0005", "action": "stopPlayback", "params": {},
        })
        self.assertEqual(status, 202)
        cmd5 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd5["action"], "stopPlayback")
        await self.result("req_cmd_0005", cmd5["sequence"], "stopPlayback", outcome="playback_stopped")
        await asyncio.sleep(0.02)
        await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=3)))
        await asyncio.sleep(0.03)
        # Expiry of an in-flight command.
        body6 = {"protocolVersion": "1.0", "requestId": "req_cmd_0006", "action": "nav.left", "params": {}}
        status, r6, _, _ = await self.post_cmd(body6)
        cmd6 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd6["requestId"], "req_cmd_0006")
        await asyncio.sleep(0.28)
        status, st6, _, _ = await self.status_cmd("req_cmd_0006")
        self.assertEqual(st6["status"], "expired")
        self.assertIsNotNone(st6["completedAt"])
        self.assertIsNone(st6["result"])
        self.assertIsNone(st6["rejection"])
        await self.result("req_cmd_0006", cmd6["sequence"], "nav.left")
        err = await self.ws.receive_json(timeout=2)
        self.assertEqual(err["code"], "out_of_order")
        status, st6, _, _ = await self.status_cmd("req_cmd_0006")
        self.assertEqual(st6["status"], "expired")
        # Queued command expires while a longer-lived command is in flight; never dispatched.
        body7 = {"protocolVersion": "1.0", "requestId": "req_cmd_0007",
                 "action": "openLink", "params": {"url": "https://media.example.com/v.mp4", "openMode": "auto"}}
        body8 = {"protocolVersion": "1.0", "requestId": "req_cmd_0008", "action": "nav.down", "params": {}}
        status, r7, _, _ = await self.post_cmd(body7)
        self.assertEqual(status, 202)
        cmd7 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd7["action"], "openLink")
        status, r8, _, _ = await self.post_cmd(body8)
        self.assertEqual(status, 202)
        await asyncio.sleep(0.35)
        status, st7, _, _ = await self.status_cmd("req_cmd_0007")
        status, st8, _, _ = await self.status_cmd("req_cmd_0008")
        self.assertEqual(st7["status"], "expired")
        self.assertEqual(st8["status"], "expired")
        # Paused state blocks commands requiring home foreground.
        await self.ws.send_str(json.dumps(paused_state(dev, self.tv["instance_id"], revision=4)))
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.post_cmd({
            "protocolVersion": "1.0", "requestId": "req_cmd_0009", "action": "nav.left", "params": {},
        })
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "control_paused")
        await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=5)))
        await asyncio.sleep(0.03)
        # Disconnect after send before ack -> unknown terminal.
        body10 = {"protocolVersion": "1.0", "requestId": "req_cmd_0010", "action": "select", "params": {}}
        status, r10, _, _ = await self.post_cmd(body10)
        cmd10 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd10["action"], "select")
        await self.ws.close()
        await asyncio.sleep(0.1)
        status, st10, _, _ = await self.status_cmd("req_cmd_0010")
        self.assertEqual(st10["status"], "unknown")
        self.assertIsNone(st10["completedAt"])
        self.assertIsNone(st10["result"])
        self.assertIsNone(st10["rejection"])
        status, devbody, _, _ = await env.request("GET", f"/v1/devices/{dev}", cookie=self.owner["cookie"])
        self.assertEqual(devbody["device"]["availability"], "unavailable")
        self.assertIsNone(devbody["device"]["state"])
        self.assertIsNone(devbody["device"]["versions"])
        status, body, _, _ = await self.post_cmd({
            "protocolVersion": "1.0", "requestId": "req_cmd_0011", "action": "nav.left", "params": {},
        })
        self.assertEqual(status, 503)
        self.assertEqual(body["error"]["code"], "no_live_connection")
        # Reconnect starts a fresh sequence stream from 1.
        self.ws = await env.open_tv_ws(self.tv, state_revision=6)
        self.assertNotEqual(self.tv["connection_id"], self.owner["grant"]["grantId"])
        previous_conn = self.tv["connection_id"]
        body12 = {"protocolVersion": "1.0", "requestId": "req_cmd_0012", "action": "nav.left", "params": {}}
        status, r12, _, _ = await self.post_cmd(body12)
        self.assertEqual(status, 202)
        cmd12 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd12["sequence"], 1)
        self.assertEqual(cmd12["connectionId"], self.tv["connection_id"])
        # Stale instanceId is rejected and closes the socket.
        bad = home_state(dev, "instance_stale_0001", revision=7)
        await self.ws.send_str(json.dumps(bad))
        err = await self.ws.receive_json(timeout=2)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "stale_instance")
        self.assertTrue(err["fatal"])
        close_msg = await self.ws.receive(timeout=2)
        self.assertEqual(close_msg.type, WSMsgType.CLOSE)
        self.assertEqual(self.ws.close_code, 4401)


class LinkRelayTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.family = await self.env.pair_browser(self.tv, "family_remote")
        self.guest = await self.env.pair_browser(self.tv, "guest_share")
        self.ws = await self.env.open_tv_ws(self.tv)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def post_link(self, who, request_id, url):
        return await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin, csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": request_id,
                "action": "openLink", "params": {"url": url, "openMode": "auto"},
            },
        )

    async def test_link_policy_nonpersistence_redaction_and_guest_single_item(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        marker = "LINK-MARKER-UNIQUE-9f3a71"
        invalid_urls = [
            f"http://media.example.com/v.mp4?x={marker}",
            f"https://127.0.0.1/v.mp4?x={marker}",
            f"https://user:pass@media.example.com/v.mp4?x={marker}",
            f"https://media.example.com:8443/v.mp4?x={marker}",
            f"https://localhost/v.mp4?x={marker}",
            f"javascript:alert('{marker}')",
            "https://media.example.com/" + ("a" * 4090) + marker,
            f"https://media.example.com/%0d%0a?x={marker}",
            f"https://10.0.0.5/v.mp4?x={marker}",
        ]
        # Capture logs to ensure no sensitive values are emitted.
        stream = []
        handler = logging.Handler()
        handler.emit = lambda record: stream.append(record.getMessage())  # type: ignore[method-assign]
        root = logging.getLogger()
        old_level = root.level
        root.addHandler(handler)
        root.setLevel(logging.DEBUG)
        try:
            for i, url in enumerate(invalid_urls):
                status, body, _, _ = await self.post_link(self.owner, f"req_bad_link_{i:02d}", url)
                self.assertEqual(status, 400, (url[:40], body))
                self.assertEqual(body["error"]["code"], "invalid_request")
                serialized = json.dumps(body, ensure_ascii=False)
                self.assertNotIn(marker, serialized)
                self.assertNotIn("http", serialized)
                # Not accepted => no status stored.
                status, _, _, _ = await env.request(
                    "GET", f"/v1/devices/{dev}/commands/req_bad_link_{i:02d}", cookie=self.owner["cookie"]
                )
                self.assertEqual(status, 404)
            # Family role lacks link.share.
            valid_url = f"https://media.example.com/videos/synthetic.mp4?token={marker}"
            status, body, _, _ = await self.post_link(self.family, "req_family_link_1", valid_url)
            self.assertEqual(status, 403)
            self.assertEqual(body["error"]["code"], "forbidden")
            # Paused state blocks link command.
            await self.ws.send_str(json.dumps(paused_state(dev, self.tv["instance_id"], revision=2)))
            await asyncio.sleep(0.03)
            status, body, _, _ = await self.post_link(self.owner, "req_paused_link", valid_url)
            self.assertEqual(status, 409)
            self.assertEqual(body["error"]["code"], "control_paused")
            await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=3)))
            await asyncio.sleep(0.03)
            # Owner link accepted and relayed only in memory.
            status, receipt, _, _ = await self.post_link(self.owner, "req_owner_link_1", valid_url)
            self.assertEqual(status, 202)
            self.assertNotIn(marker, json.dumps(receipt, ensure_ascii=False))
            cmd = await self.ws.receive_json(timeout=2)
            self.assertEqual(cmd["type"], "command")
            self.assertEqual(cmd["action"], "openLink")
            self.assertEqual(cmd["params"]["url"], valid_url)
            self.assertEqual(cmd["params"]["openMode"], "auto")
            self.assertEqual(cmd["params"]["approvalMode"], "none")
            self.assertEqual(env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/CommandMessage", cmd), [])
            # Status contains no URL; database has never stored it.
            status, st, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_owner_link_1", cookie=self.owner["cookie"]
            )
            self.assertEqual(status, 200)
            self.assertNotIn(marker, json.dumps(st, ensure_ascii=False))
            db_bytes = (env.config.data_dir / "hub.sqlite3").read_bytes()
            self.assertNotIn(marker.encode(), db_bytes)
            await self.ws.send_str(json.dumps({
                "type": "command.result", "protocolVersion": "1.0",
                "deviceId": dev, "instanceId": self.tv["instance_id"],
                "requestId": "req_owner_link_1", "sequence": cmd["sequence"],
                "status": "applied", "completedAt": "2026-12-16T10:00:02Z",
                "duplicate": False,
                "result": {"outcome": "link_opened", "disposition": "built_in_player_opening", "handedOff": False},
                "rejection": None,
            }))
            await asyncio.sleep(0.05)
            status, st, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/commands/req_owner_link_1", cookie=self.owner["cookie"]
            )
            self.assertEqual(st["status"], "applied")
            self.assertEqual(st["result"]["disposition"], "built_in_player_opening")
            self.assertNotIn(marker, json.dumps(st, ensure_ascii=False))
            # Guest link forces per-item physical approval and consumes single item.
            status, gr, _, _ = await self.post_link(self.guest, "req_guest_link_1", valid_url)
            self.assertEqual(status, 202)
            gcmd = await self.ws.receive_json(timeout=2)
            self.assertEqual(gcmd["params"]["approvalMode"], "tv_physical_per_item")
            self.assertEqual(gcmd["requestId"], "req_guest_link_1")
            await self.ws.send_str(json.dumps({
                "type": "command.result", "protocolVersion": "1.0",
                "deviceId": dev, "instanceId": self.tv["instance_id"],
                "requestId": "req_guest_link_1", "sequence": gcmd["sequence"],
                "status": "applied", "completedAt": "2026-12-16T10:00:02Z",
                "duplicate": False,
                "result": {"outcome": "link_opened", "disposition": "service_app_handoff", "handedOff": True},
                "rejection": None,
            }))
            await asyncio.sleep(0.05)
            status, session_body, _, _ = await env.request("GET", "/v1/session", cookie=self.guest["cookie"])
            self.assertEqual(status, 401)
            self.assertEqual(session_body["error"]["code"], "session_expired")
            status, body, _, _ = await self.post_link(self.guest, "req_guest_link_2", valid_url)
            self.assertEqual(status, 401)
            # Owner lists grant; guest scope consumed to 0 and revoked.
            status, grants, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/grants", cookie=self.owner["cookie"]
            )
            self.assertEqual(status, 200)
            self.assertEqual(env.server.hub.contracts.errors(
                "grant.schema.json#/$defs/GrantsListResponse", grants), [])
            guest_grant = next(g for g in grants["grants"] if g["grantId"] == self.guest["grant"]["grantId"])
            self.assertEqual(guest_grant["status"], "revoked")
            self.assertEqual(guest_grant["scope"]["remainingItems"], 0)
            self.assertIsNotNone(guest_grant["revokedAt"])
            # Audit rows contain only allowed redacted fields and no link/secret.
            audits = env.server.store.fetchall("SELECT * FROM audit ORDER BY occurred_at")
            self.assertTrue(any(a["action_type"] == "open_link.result" for a in audits))
            for row in audits:
                rec = {
                    "occurredAt": row["occurred_at"], "actionId": row["action_id"],
                    "actionType": row["action_type"], "result": row["result"],
                }
                self.assertEqual(env.server.hub.contracts.errors(
                    "audit.schema.json#/$defs/AuditRecord", rec), [])
                self.assertEqual(set(row), {"occurred_at", "action_id", "action_type", "result"})
            all_audit = json.dumps(audits, ensure_ascii=False)
            self.assertNotIn(marker, all_audit)
            self.assertNotIn(valid_url, all_audit)
            db_bytes = (env.config.data_dir / "hub.sqlite3").read_bytes()
            self.assertNotIn(marker.encode(), db_bytes)
            self.assertNotIn(marker, "\n".join(stream))
            self.assertNotIn(env.console_token, "\n".join(stream))
        finally:
            root.removeHandler(handler)
            root.setLevel(old_level)


class UpdateTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(sweep_interval_seconds=0.04, heartbeat_timeout_seconds=5))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.family = await self.env.pair_browser(self.tv, "family_remote")
        self.ws = await self.env.open_tv_ws(self.tv)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def send_update_state(self, state):
        dev = self.tv["device_id"]
        await self.ws.send_str(json.dumps({
            "type": "update.state", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "updateState": state,
        }))

    async def post_update(self, who, body):
        return await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/updates/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], json_body=body,
        )

    async def test_owner_only_truthful_updates_no_remote_install(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        # Initial state before any TV report: never invent fresh/verified state.
        status, body, _, _ = await env.request("GET", f"/v1/devices/{dev}/updates", cookie=self.owner["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "update.schema.json#/$defs/UpdateStateResponse", body), [])
        self.assertEqual(body["availability"], "unavailable")
        self.assertTrue(body["stale"])
        self.assertIsNone(body["state"])
        # Non-owner/foreign forbidden/404.
        status, body, _, _ = await env.request("GET", f"/v1/devices/{dev}/updates", cookie=self.family["cookie"])
        self.assertEqual(status, 403)
        status, body, _, _ = await env.request("GET", "/v1/devices/dev_unknown_0001/updates", cookie=self.owner["cookie"])
        self.assertEqual(status, 404)
        # Valid TV update state stored.
        downloaded = load_contract_example("update-state-downloaded.json")
        await self.send_update_state(downloaded)
        await asyncio.sleep(0.05)
        status, body, _, _ = await env.request("GET", f"/v1/devices/{dev}/updates", cookie=self.owner["cookie"])
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "update.schema.json#/$defs/UpdateStateResponse", body), [])
        self.assertEqual(body["availability"], "online")
        self.assertFalse(body["stale"])
        self.assertEqual(body["state"]["revision"], downloaded["revision"])
        # Invalid verified report (mismatched reported version) rejected, not stored.
        bad_verified = load_contract_example("update-state-verified.json")
        bad_verified["verification"]["reportedVersionCode"] = 2
        await self.send_update_state(bad_verified)
        err = await self.ws.receive_json(timeout=2)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "invalid_message")
        status, body, _, _ = await env.request("GET", f"/v1/devices/{dev}/updates", cookie=self.owner["cookie"])
        self.assertEqual(body["state"]["revision"], downloaded["revision"])
        # Genuine verified state after new version report is stored.
        verified = load_contract_example("update-state-verified.json")
        await self.send_update_state(verified)
        await asyncio.sleep(0.05)
        status, body, _, _ = await env.request("GET", f"/v1/devices/{dev}/updates", cookie=self.owner["cookie"])
        self.assertEqual(body["state"]["verification"]["status"], "verified")
        # No remote install action accepted.
        status, body, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_bad_install", "action": "install",
        })
        self.assertEqual(status, 400)
        self.assertEqual(body["error"]["code"], "invalid_request")
        status, _, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_upd_bad_install", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 404)
        # Role restrictions.
        status, body, _, _ = await self.post_update(self.family, {
            "protocolVersion": "1.0", "requestId": "req_upd_family", "action": "check",
        })
        self.assertEqual(status, 403)
        # Owner check command -> update.command, idempotency, ack mapping.
        status, receipt, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0001", "action": "check",
        })
        self.assertEqual(status, 202)
        self.assertEqual(env.server.hub.contracts.errors(
            "update.schema.json#/$defs/UpdateCommandReceipt", receipt), [])
        self.assertFalse(receipt["duplicate"])
        cmd = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd["type"], "update.command")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/UpdateCommandMessage", cmd), [])
        self.assertEqual(cmd["action"], "check")
        self.assertEqual(cmd["params"], {})
        status, dup, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0001", "action": "check",
        })
        self.assertTrue(dup["duplicate"])
        self.assertEqual(dup["acceptedAt"], receipt["acceptedAt"])
        status, conflict, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0001", "action": "requestDownload",
        })
        self.assertEqual(status, 409)
        self.assertEqual(conflict["error"]["code"], "request_id_reused")
        await self.ws.send_str(json.dumps({
            "type": "update.result", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "requestId": "req_upd_0001", "sequence": cmd["sequence"],
            "action": "check", "status": "applied",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False, "rejection": None,
        }))
        await asyncio.sleep(0.04)
        status, st, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_upd_0001", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "update.schema.json#/$defs/UpdateCommandStatus", st), [])
        self.assertEqual(st["status"], "acknowledged")
        self.assertIsNotNone(st["completedAt"])
        self.assertIsNone(st["rejectionCode"])
        # setMode and requestDownload map rejected TV outcomes truthfully.
        status, r2, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0002",
            "action": "setMode", "mode": "check_notify",
        })
        self.assertEqual(status, 202)
        cmd2 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd2["action"], "setMode")
        self.assertEqual(cmd2["params"], {"mode": "check_notify"})
        await self.ws.send_str(json.dumps({
            "type": "update.result", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "requestId": "req_upd_0002", "sequence": cmd2["sequence"],
            "action": "setMode", "status": "rejected",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "rejection": {"code": "mode_invalid", "retryable": False},
        }))
        await asyncio.sleep(0.04)
        status, st2, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_upd_0002", cookie=self.owner["cookie"]
        )
        self.assertEqual(st2["status"], "rejected")
        self.assertEqual(st2["rejectionCode"], "mode_invalid")
        status, r3, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0003", "action": "requestDownload",
        })
        self.assertEqual(status, 202)
        cmd3 = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd3["action"], "requestDownload")
        await self.ws.send_str(json.dumps({
            "type": "update.result", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "requestId": "req_upd_0003", "sequence": cmd3["sequence"],
            "action": "requestDownload", "status": "rejected",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "rejection": {"code": "update_busy", "retryable": True},
        }))
        await asyncio.sleep(0.04)
        status, st3, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_upd_0003", cookie=self.owner["cookie"]
        )
        self.assertEqual(st3["rejectionCode"], "update_busy")
        # Modal blocks update commands without queueing.
        await self.ws.send_str(json.dumps(modal_state(dev, self.tv["instance_id"], revision=2, kind="update_install")))
        await asyncio.sleep(0.04)
        status, body, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0004", "action": "check",
        })
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "approval_modal_active")
        status, _, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_upd_0004", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 404)
        await self.ws.send_str(json.dumps(home_state(dev, self.tv["instance_id"], revision=3)))
        await asyncio.sleep(0.04)
        # Disconnect leaves pending update unknown and state stale/unavailable.
        status, r5, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0005", "action": "check",
        })
        cmd5 = await self.ws.receive_json(timeout=2)
        await self.ws.close()
        await asyncio.sleep(0.08)
        status, st5, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/updates/commands/req_upd_0005", cookie=self.owner["cookie"]
        )
        self.assertEqual(st5["status"], "unknown")
        status, body, _, _ = await env.request("GET", f"/v1/devices/{dev}/updates", cookie=self.owner["cookie"])
        self.assertEqual(body["availability"], "unavailable")
        self.assertTrue(body["stale"])
        self.assertEqual(env.server.hub.contracts.errors(
            "update.schema.json#/$defs/UpdateStateResponse", body), [])
        status, body, _, _ = await self.post_update(self.owner, {
            "protocolVersion": "1.0", "requestId": "req_upd_0006", "action": "check",
        })
        self.assertEqual(status, 503)
        self.assertEqual(body["error"]["code"], "no_live_connection")
        audits = env.server.store.fetchall("SELECT action_type FROM audit")
        self.assertTrue(any(a["action_type"] == "update.report" for a in audits))
        self.assertTrue(any(a["action_type"] == "update.command" for a in audits))

    async def test_update_command_expiry(self) -> None:
        env = HubEnv(timing=Timing(update_command_expiry_ms=120, sweep_interval_seconds=0.03,
                                   heartbeat_timeout_seconds=5))
        await env.start()
        try:
            tv = await env.enroll_tv("חדר")
            owner = await env.pair_browser(tv, "room_owner")
            ws = await env.open_tv_ws(tv)
            status, receipt, _, _ = await env.request(
                "POST", f"/v1/devices/{tv['device_id']}/updates/commands",
                cookie=owner["cookie"], origin=env.config.public_origin, csrf=owner["csrf"],
                json_body={"protocolVersion": "1.0", "requestId": "req_upd_exp_1", "action": "check"},
            )
            self.assertEqual(status, 202)
            cmd = await ws.receive_json(timeout=2)
            self.assertEqual(cmd["action"], "check")
            await asyncio.sleep(0.25)
            status, st, _, _ = await env.request(
                "GET", f"/v1/devices/{tv['device_id']}/updates/commands/req_upd_exp_1",
                cookie=owner["cookie"],
            )
            self.assertEqual(st["status"], "expired")
            await ws.send_str(json.dumps({
                "type": "update.result", "protocolVersion": "1.0",
                "deviceId": tv["device_id"], "instanceId": tv["instance_id"],
                "requestId": "req_upd_exp_1", "sequence": cmd["sequence"],
                "action": "check", "status": "applied",
                "completedAt": "2026-12-16T10:00:02Z", "duplicate": False, "rejection": None,
            }))
            err = await ws.receive_json(timeout=2)
            self.assertEqual(err["type"], "error")
            self.assertEqual(err["code"], "out_of_order")
        finally:
            await env.stop()


if __name__ == "__main__":
    unittest.main()
