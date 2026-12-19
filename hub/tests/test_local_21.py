from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import struct
import unittest
import zlib

from hub.config import Timing
from hub.tests.support import (
    HubEnv,
    local_2_1_capabilities,
    state_payload,
)

PNG_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII="
PNG_RAW = base64.b64decode(PNG_B64)
PNG_SHA = hashlib.sha256(PNG_RAW).hexdigest()


def local_field_state(device_id, instance_id, revision, *, focus_id="fld_synthetic_0001",
                      local_active=False, approval_kind=None, foreground="home",
                      remote_status="active", accepting=True, reason=None,
                      capabilities=None):
    local_field = None
    if foreground == "home" and not local_active:
        local_field = {"token": "nickname", "focusId": focus_id}
    return state_payload(
        device_id, instance_id, revision=revision, foreground=foreground,
        remote_status=remote_status, accepting=accepting, reason=reason,
        local_active=local_active, approval_kind=approval_kind,
        capabilities=capabilities or local_2_1_capabilities(),
        local_field=local_field, include_local_field=True,
    )


def next_ws_message(ws, wanted, timeout=2):
    async def _wait():
        while True:
            msg = await ws.receive_json(timeout=timeout)
            if msg.get("type") == wanted:
                return msg
            if msg.get("type") in ("pairing.pending", "heartbeat.ack"):
                continue
            raise AssertionError(f"unexpected ws message {msg.get('type')} while waiting for {wanted}")
    return asyncio.wait_for(_wait(), timeout=timeout)


def screenshot_upload_payload(tv, request_id, *, instance_id=None, image_b64=PNG_B64,
                              raw=PNG_RAW, sha=None, width=1, height=1, **overrides):
    sha = sha or hashlib.sha256(raw).hexdigest()
    body = {
        "protocolVersion": "1.0",
        "requestId": request_id,
        "deviceId": tv["device_id"],
        "instanceId": instance_id or tv["instance_id"],
        "capturedAt": "2026-12-16T10:00:05Z",
        "format": "png",
        "width": width,
        "height": height,
        "bytes": len(raw),
        "sha256": sha,
        "imageBase64": image_b64,
        "physicalRemoteConfirmed": True,
        "approvalChannel": "physical_remote_local_modal",
        "foreground": "home",
        "captureScope": "masach_home_window",
        "protectedContentExcluded": True,
        "externalAppExcluded": True,
    }
    body.update(overrides)
    return body


class LocalFieldTypingTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(command_expiry_ms=160))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.tv2 = await self.env.enroll_tv("חדר שינה")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.caps = local_2_1_capabilities()
        self.focus = {"token": "nickname", "focusId": "fld_synthetic_0001"}
        self.ws = await self.env.open_tv_ws(
            self.tv, capabilities=self.caps, local_field=self.focus
        )

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def submit_field(self, who, device_id, request_id, text, focus_id="fld_synthetic_0001"):
        return await self.env.request(
            "POST", f"/v1/devices/{device_id}/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin, csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "requestId": request_id,
                "action": "field.type",
                "params": {"fieldToken": "nickname", "focusId": focus_id, "text": text},
            },
        )

    async def test_capability_owner_focus_complete_action_result_redaction_and_expiry(self) -> None:
        env = self.env
        # 2.1 hub advertises optional capabilities; old 2.0 hub flags remain.
        self.assertIn("localFieldTyping", env.server.hub.contracts.constants)
        # Initial hello.ack was received in support; verify via a fresh reconnect later.

        # Family and guest can never use field typing even with remote.control.
        family = await env.pair_browser(self.tv, "family_remote")
        status, err, _, _ = await self.submit_field(family, self.tv["device_id"], "req_field_family_0001", "x")
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "forbidden")
        guest = await env.pair_browser(self.tv, "guest_share")
        status, err, _, _ = await self.submit_field(guest, self.tv["device_id"], "req_field_guest_0001", "x")
        self.assertEqual(status, 403, err)

        # Mixed-permission multi-room session: owner living + family bedroom.
        mixed = await env.pair_browser(self.tv2, "family_remote", existing_cookie=self.owner["cookie"])
        # continuity rotates the owner cookie; mixed is the new active session.
        status, err, _, _ = await self.submit_field(mixed, self.tv2["device_id"], "req_field_family_room_0001", "x")
        self.assertEqual(status, 403, err)
        status, err, _, _ = await self.submit_field(mixed, self.tv["device_id"], "req_field_mixed_ok_0001", "כינוי")
        self.assertEqual(status, 202, err)
        msg = await next_ws_message(self.ws, "command")
        self.assertEqual(msg["action"], "field.type")
        self.assertEqual(msg["role"], "room_owner")
        self.assertEqual(msg["params"], {"fieldToken": "nickname", "focusId": "fld_synthetic_0001", "text": "כינוי"})
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", msg), [])
        await self.ws.send_str(json.dumps({
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "requestId": msg["requestId"], "sequence": msg["sequence"],
            "status": "applied", "completedAt": "2026-12-16T10:00:01Z", "duplicate": False,
            "result": {"outcome": "field_typed", "disposition": None, "handedOff": False},
            "rejection": None,
        }))
        await asyncio.sleep(0.03)
        status, body, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}/commands/{msg['requestId']}",
            cookie=mixed["cookie"],
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["action"], "field.type")
        self.assertEqual(body["status"], "applied")
        self.assertEqual(body["result"]["outcome"], "field_typed")
        self.assertNotIn("כינוי", json.dumps(body, ensure_ascii=False))
        stored = env.server.hub.command_index[(self.tv["device_id"], msg["requestId"])]
        self.assertIsNone(stored.params, "typed text must be cleared after terminal state")

        # Wrong/unknown capability fails closed even with a valid focus field.
        old_caps = {k: v for k, v in self.caps.items() if k not in ("localFieldTyping",)}
        old_caps["supportedActions"] = [a for a in old_caps["supportedActions"] if a != "field.type"]
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=2,
                capabilities=old_caps, local_field=self.focus, include_local_field=True,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        status, err, _, _ = await self.submit_field(mixed, self.tv["device_id"], "req_field_unsupported_0001", "x")
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "not_supported")
        # Restore active 2.1 state without focus to test field_not_active.
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": local_field_state(self.tv["device_id"], self.tv["instance_id"], 3)["state"],
        }))
        await asyncio.sleep(0.02)
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=4,
                capabilities=self.caps, local_field=None, include_local_field=True,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        status, err, _, _ = await self.submit_field(mixed, self.tv["device_id"], "req_field_no_focus_0001", "x")
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "field_not_active")

        # Restore focus and verify expiry without TV ack; no duplicate execution.
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": local_field_state(self.tv["device_id"], self.tv["instance_id"], 5)["state"],
        }))
        await asyncio.sleep(0.03)
        status, receipt, _, _ = await self.submit_field(mixed, self.tv["device_id"], "req_field_expire_0001", "abc")
        self.assertEqual(status, 202, receipt)
        msg2 = await next_ws_message(self.ws, "command")
        self.assertEqual(msg2["action"], "field.type")
        self.assertNotEqual(msg2["requestId"], msg["requestId"])
        await asyncio.sleep(0.22)
        await env.server.hub.sweep()
        status, body, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}/commands/{msg2['requestId']}",
            cookie=mixed["cookie"],
        )
        self.assertEqual(status, 200, body)
        self.assertEqual(body["status"], "expired")
        self.assertIsNone(env.server.hub.command_index[(self.tv["device_id"], msg2["requestId"])].params)

    async def test_blur_cancels_immediately_and_disconnect_invalidates(self) -> None:
        env = self.env
        owner = await env.pair_browser(self.tv2, "room_owner")
        caps = local_2_1_capabilities()
        focus = {"token": "nickname", "focusId": "fld_blur_0001"}
        ws = await env.open_tv_ws(self.tv2, capabilities=caps, local_field=focus)
        status, receipt, _, _ = await env.request(
            "POST", f"/v1/devices/{self.tv2['device_id']}/commands",
            cookie=owner["cookie"], origin=env.config.public_origin, csrf=owner["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": "req_field_blur_0001",
                "action": "field.type",
                "params": {"fieldToken": "nickname", "focusId": "fld_blur_0001", "text": "draft"},
            },
        )
        self.assertEqual(status, 202, receipt)
        cmd = await next_ws_message(ws, "command")
        self.assertEqual(cmd["action"], "field.type")
        # TV reports field blur; hub must cancel the in-flight field command immediately.
        await ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv2["device_id"], "instanceId": self.tv2["instance_id"],
            "state": state_payload(
                self.tv2["device_id"], self.tv2["instance_id"], revision=2,
                capabilities=caps, local_field=None, include_local_field=True,
            )["state"],
        }))
        cancel = await next_ws_message(ws, "command.cancel")
        self.assertEqual(cancel["requestId"], cmd["requestId"])
        self.assertEqual(cancel["reason"], "field_blurred")
        status, body, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/commands/{cmd['requestId']}",
            cookie=owner["cookie"],
        )
        self.assertEqual(body["status"], "cancelled")
        self.assertIsNone(env.server.hub.command_index[(self.tv2["device_id"], cmd["requestId"])].params)
        # Stale focus cannot be used again.
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{self.tv2['device_id']}/commands",
            cookie=owner["cookie"], origin=env.config.public_origin, csrf=owner["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": "req_field_blur_0002",
                "action": "field.type",
                "params": {"fieldToken": "nickname", "focusId": "fld_blur_0001", "text": "more"},
            },
        )
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "field_not_active")

        # New focus, then abrupt disconnect: old pending command is unknown, new command fails closed.
        await ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv2["device_id"], "instanceId": self.tv2["instance_id"],
            "state": state_payload(
                self.tv2["device_id"], self.tv2["instance_id"], revision=3,
                capabilities=caps, local_field={"token": "nickname", "focusId": "fld_reconnect_0002"},
                include_local_field=True,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        status, receipt, _, _ = await env.request(
            "POST", f"/v1/devices/{self.tv2['device_id']}/commands",
            cookie=owner["cookie"], origin=env.config.public_origin, csrf=owner["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": "req_field_disconnect_0001",
                "action": "field.type",
                "params": {"fieldToken": "nickname", "focusId": "fld_reconnect_0002", "text": "more"},
            },
        )
        self.assertEqual(status, 202, receipt)
        cmd2 = await next_ws_message(ws, "command")
        self.assertEqual(cmd2["requestId"], "req_field_disconnect_0001")
        await ws.close()
        await asyncio.sleep(0.05)
        status, body, _, _ = await env.request(
            "GET", f"/v1/devices/{self.tv2['device_id']}/commands/{cmd2['requestId']}",
            cookie=owner["cookie"],
        )
        self.assertEqual(body["status"], "unknown")
        self.assertIsNone(env.server.hub.command_index[(self.tv2["device_id"], cmd2["requestId"])].params)
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{self.tv2['device_id']}/commands",
            cookie=owner["cookie"], origin=env.config.public_origin, csrf=owner["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": "req_field_disconnect_0002",
                "action": "field.type",
                "params": {"fieldToken": "nickname", "focusId": "fld_reconnect_0002", "text": "after"},
            },
        )
        self.assertEqual(status, 503, err)
        self.assertEqual(err["error"]["code"], "no_live_connection")


class FragmentedUploadTest(unittest.IsolatedAsyncioTestCase):
    async def test_read_fragments_and_enforce_total_limit(self):
        from types import SimpleNamespace
        from hub.web import read_json
        from hub.util import ApiError

        async def fragments(_):
            yield b'{"a":'
            yield b'123}'

        req = SimpleNamespace(headers={"Content-Type": "application/json"},
                              content=SimpleNamespace(iter_chunked=fragments))
        self.assertEqual(await read_json(req, max_bytes=9), {"a": 123})
        with self.assertRaises(ApiError) as error:
            await read_json(req, max_bytes=8)
        self.assertEqual(error.exception.status, 413)


class ScreenshotFlowTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(
            screenshot_approval_timeout_ms=500,
            screenshot_delivery_ttl_seconds=0.35,
        ))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.tv2 = await self.env.enroll_tv("חדר שינה")
        self.caps = local_2_1_capabilities()
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def request_shot(self, who, device_id, request_id):
        return await self.env.request(
            "POST", f"/v1/devices/{device_id}/screenshots",
            cookie=who["cookie"], origin=self.env.config.public_origin, csrf=who["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": request_id},
        )

    async def get_status(self, who, device_id, request_id):
        return await self.env.request(
            "GET", f"/v1/devices/{device_id}/screenshots/{request_id}", cookie=who["cookie"]
        )

    async def get_content(self, who, device_id, request_id):
        return await self.env.request(
            "GET", f"/v1/devices/{device_id}/screenshots/{request_id}/content", cookie=who["cookie"]
        )

    async def upload(self, tv, request_id, body):
        return await self.env.request(
            "POST", f"/v1/tv/screenshots/{request_id}", ssl_ctx=tv["ssl"], json_body=body
        )

    async def test_direct_owner_preview_negotiated_from_tv_capability(self):
        self.caps["homeScreenshot"]["requiresPhysicalApprovalPerCapture"] = False
        ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps, state_revision=4)
        status, body, *_ = await self.request_shot(self.owner, self.tv["device_id"], "shot_direct_0001")
        self.assertEqual(status, 202, body)
        self.assertEqual((await ws.receive_json(timeout=2))["approvalMode"], "paired_owner")

    async def test_owner_physical_capture_upload_single_delivery_and_mixed_permissions(self) -> None:
        env = self.env
        mixed = await env.pair_browser(self.tv2, "family_remote", existing_cookie=self.owner["cookie"])
        # mixed session: owner living, family bedroom. Owner living visible, family bedroom denied.
        family_only = await env.pair_browser(self.tv, "family_remote")
        guest_only = await env.pair_browser(self.tv, "guest_share")
        other_owner = await env.pair_browser(self.tv, "room_owner")
        foreign_owner = await env.pair_browser(self.tv2, "room_owner")

        # Unauthorized role/foreign requests never create a request.
        for who, device_id, req_id, expected in (
            (family_only, self.tv["device_id"], "shot_family_0001", 403),
            (guest_only, self.tv["device_id"], "shot_guest_0001", 403),
            (mixed, self.tv2["device_id"], "shot_family_room_0001", 403),
            (mixed, self.tv2["device_id"], "shot_family_room_0002", 403),
            (other_owner, self.tv2["device_id"], "shot_foreign_0001", 404),
            (foreign_owner, self.tv["device_id"], "shot_foreign_0002", 404),
        ):
            status, err, _, _ = await self.request_shot(who, device_id, req_id)
            self.assertEqual(status, expected, (who, device_id, err))

        # Missing CSRF/Origin is rejected by browser middleware.
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/screenshots",
            cookie=mixed["cookie"], json_body={"protocolVersion": "1.0", "requestId": "shot_no_csrf_0001"},
        )
        self.assertEqual(status, 403, err)

        status, receipt, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 202, receipt)
        self.assertEqual(receipt["status"], "pending_approval")
        msg = await next_ws_message(self.ws, "screenshot.request")
        self.assertEqual(msg["requestId"], "shot_success_0001")
        self.assertEqual(msg["role"], "room_owner")
        self.assertEqual(msg["approvalMode"], "physical_remote_per_capture")
        self.assertEqual(msg["captureScope"], "masach_home_window")
        self.assertEqual(msg["format"], "png")
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", msg), [])
        # Duplicate requestId same session returns same pending receipt, no new frame.
        status, dup, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 202, dup)
        self.assertTrue(dup["duplicate"])


        # Only requesting session can read status or content.
        status, err, _, _ = await self.get_status(other_owner, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 404, err)
        status, err, _, _ = await self.get_status(family_only, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 404, err)
        status, err, _, _ = await self.get_content(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 409, err)

        # TV opens local approval modal for screenshot.
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=2,
                foreground="approval_modal", remote_status="approval_modal",
                accepting=False, reason="approval_modal_active",
                local_active=True, approval_kind="screenshot",
                capabilities=self.caps,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        # While modal is open, new non-approval commands / screenshots are rejected.
        status, err, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_during_modal_0001")
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "approval_modal_active")

        # Bad hash / missing protected exclusion is rejected; request remains pending.
        bad = screenshot_upload_payload(self.tv, "shot_success_0001", sha="0" * 64)
        status, err, _, _ = await self.upload(self.tv, "shot_success_0001", bad)
        self.assertEqual(status, 400, err)
        status, err, _, _ = await self.upload(
            self.tv, "shot_success_0001",
            screenshot_upload_payload(self.tv, "shot_success_0001", externalAppExcluded=False),
        )
        self.assertEqual(status, 400, err)

        good = screenshot_upload_payload(self.tv, "shot_success_0001")
        status, up, _, _ = await self.upload(self.tv, "shot_success_0001", good)
        self.assertEqual(status, 200, up)
        self.assertEqual(up["status"], "ready")
        # Second upload for same approval is rejected even if status ready.
        status, err, _, _ = await self.upload(self.tv, "shot_success_0001", good)
        self.assertEqual(status, 409, err)

        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 200, st)
        self.assertEqual(st["status"], "ready")
        self.assertEqual(st["image"]["sha256"], PNG_SHA)
        self.assertNotIn("imageBase64", st)
        self.assertNotIn(PNG_B64, json.dumps(st))

        status, content, headers, _ = await self.get_content(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 200, content)
        self.assertEqual(content["imageBase64"], PNG_B64)
        self.assertEqual(content["sha256"], PNG_SHA)
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        # Single delivery; bytes removed from hub memory after delivery.
        status, err, _, _ = await self.get_content(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(status, 409, err)
        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_success_0001")
        self.assertEqual(st["status"], "delivered")
        self.assertIsNone(st["image"])
        rec = env.server.hub.screenshots[(self.tv["device_id"], "shot_success_0001")]
        self.assertIsNone(rec.image)

        # Return TV state home; approval timeout expires a pending request and rejects late upload.
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=3,
                capabilities=self.caps,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        status, rec2, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_timeout_0001")
        self.assertEqual(status, 202, rec2)
        msg2 = await next_ws_message(self.ws, "screenshot.request")
        await asyncio.sleep(0.60)
        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_timeout_0001")
        self.assertEqual(status, 200, st)
        self.assertEqual(st["status"], "expired")
        self.assertEqual(st["rejection"]["code"], "approval_expired")
        status, err, _, _ = await self.get_content(mixed, self.tv["device_id"], "shot_timeout_0001")
        self.assertEqual(status, 409, err)
        status, err, _, _ = await self.upload(
            self.tv, "shot_timeout_0001",
            screenshot_upload_payload(self.tv, "shot_timeout_0001"),
        )
        self.assertEqual(status, 409, err)  # expired terminal record refuses upload

        # Delivery TTL expiry drops bytes without delivering.
        status, rec3, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_delivery_ttl_0001")
        self.assertEqual(status, 202, rec3)
        msg3 = await next_ws_message(self.ws, "screenshot.request")
        status, up3, _, _ = await self.upload(
            self.tv, "shot_delivery_ttl_0001",
            screenshot_upload_payload(self.tv, "shot_delivery_ttl_0001"),
        )
        self.assertEqual(status, 200, up3)
        await asyncio.sleep(0.45)
        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_delivery_ttl_0001")
        self.assertEqual(status, 200, st)
        self.assertEqual(st["status"], "expired")
        self.assertEqual(st["rejection"]["code"], "delivery_expired")
        status, err, _, _ = await self.get_content(mixed, self.tv["device_id"], "shot_delivery_ttl_0001")
        self.assertEqual(status, 409, err)
        rec3 = env.server.hub.screenshots.get((self.tv["device_id"], "shot_delivery_ttl_0001"))
        self.assertTrue(rec3 is None or rec3.image is None)

    async def test_tv_rejection_disconnect_revoke_logout_and_capability_gate(self) -> None:
        env = self.env
        mixed = await env.pair_browser(self.tv2, "room_owner", existing_cookie=self.owner["cookie"])
        other_owner = await env.pair_browser(self.tv, "room_owner")

        # Physical Back -> screenshot.result rejected -> status rejected; no upload allowed.
        status, rec, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_reject_0001")
        self.assertEqual(status, 202, rec)
        msg = await next_ws_message(self.ws, "screenshot.request")
        await self.ws.send_str(json.dumps({
            "type": "screenshot.result", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "requestId": "shot_reject_0001", "status": "rejected",
            "completedAt": "2026-12-16T10:00:04Z", "duplicate": False,
            "rejection": {"code": "approval_rejected", "retryable": True},
        }))
        await asyncio.sleep(0.03)
        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_reject_0001")
        self.assertEqual(status, 200, st)
        self.assertEqual(st["status"], "rejected")
        self.assertEqual(st["rejection"]["code"], "approval_rejected")
        status, err, _, _ = await self.upload(
            self.tv, "shot_reject_0001", screenshot_upload_payload(self.tv, "shot_reject_0001")
        )
        self.assertEqual(status, 409, err)

        # External app state rejects pending request immediately.
        status, rec2, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_external_0001")
        self.assertEqual(status, 202, rec2)
        msg2 = await next_ws_message(self.ws, "screenshot.request")
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=4,
                foreground="external_app", remote_status="paused",
                accepting=False, reason="home_not_foreground",
                capabilities=self.caps,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_external_0001")
        self.assertEqual(st["status"], "rejected")
        self.assertEqual(st["rejection"]["code"], "external_app")

        # Restore home; upload ready then disconnect -> bytes cleared/cancelled.
        await self.ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=5,
                capabilities=self.caps,
            )["state"],
        }))
        await asyncio.sleep(0.03)
        status, rec3, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_disc_0001")
        self.assertEqual(status, 202, rec3)
        msg3 = await next_ws_message(self.ws, "screenshot.request")
        status, up, _, _ = await self.upload(
            self.tv, "shot_disc_0001", screenshot_upload_payload(self.tv, "shot_disc_0001")
        )
        self.assertEqual(status, 200, up)
        await self.ws.close()
        await asyncio.sleep(0.05)
        status, st, _, _ = await self.get_status(mixed, self.tv["device_id"], "shot_disc_0001")
        self.assertEqual(status, 200, st)
        self.assertEqual(st["status"], "cancelled")
        status, err, _, _ = await self.get_content(mixed, self.tv["device_id"], "shot_disc_0001")
        self.assertEqual(status, 409, err)
        self.assertIsNone(env.server.hub.screenshots[(self.tv["device_id"], "shot_disc_0001")].image)

        # Logout removes the requesting session's transient screenshot records.
        ws2 = await env.open_tv_ws(self.tv, capabilities=self.caps, state_revision=6)
        status, rec4, _, _ = await self.request_shot(mixed, self.tv["device_id"], "shot_logout_0001")
        self.assertEqual(status, 202, rec4)
        msg4 = await next_ws_message(ws2, "screenshot.request")
        status, out, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=mixed["cookie"],
            origin=env.config.public_origin, csrf=mixed["csrf"],
        )
        self.assertEqual(status, 200, out)
        self.assertNotIn((self.tv["device_id"], "shot_logout_0001"), env.server.hub.screenshots)

        # 2.0 TV capabilities (absent homeScreenshot) fail closed.
        tv3 = await env.enroll_tv("מטבח")
        old_owner = await env.pair_browser(tv3, "room_owner")
        ws3 = await env.open_tv_ws(tv3)  # old 2.0 default capabilities
        status, err, _, _ = await self.request_shot(old_owner, tv3["device_id"], "shot_old_tv_0001")
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "not_supported")
        # Also unauthorized session cannot read another request even with same owner grant.
        self.assertEqual(env.server.hub.contracts.constants["screenshots"]["approvalTimeoutMs"], 30000)


def local21_transfer_caps():
    caps = local_2_1_capabilities()
    caps["transfers"] = {"supported": True, "images": True, "video": False}
    return caps


def transfer_png(width: int = 6, height: int = 5) -> bytes:
    def chunk(kind: bytes, data: bytes) -> bytes:
        return (
            struct.pack(">I", len(data))
            + kind
            + data
            + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
        )

    rows = bytearray()
    for y in range(height):
        rows.append(0)
        for x in range(width):
            rows += bytes(((x * 29 + y * 13) % 256, (x * 11 + y * 47) % 256, (x * 5 + y * 3) % 256))
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(bytes(rows), 6))
        + chunk(b"IEND", b"")
    )


def png_chunks(raw: bytes):
    chunks = []
    offset = 8
    while offset < len(raw):
        length = int.from_bytes(raw[offset:offset + 4], "big")
        kind = raw[offset + 4:offset + 8]
        data = raw[offset + 8:offset + 8 + length]
        chunks.append((kind, data))
        offset += 12 + length
    return chunks


def rebuild_png(chunks, *, corrupt_crc: int | None = None, trailing: bytes = b"") -> bytes:
    out = bytearray(b"\x89PNG\r\n\x1a\n")
    for index, (kind, data) in enumerate(chunks):
        crc = zlib.crc32(kind + data) & 0xFFFFFFFF
        if corrupt_crc == index:
            crc ^= 0x1
        out += struct.pack(">I", len(data)) + kind + data + struct.pack(">I", crc)
    return bytes(out) + trailing


class Local21TransferIsolationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(
            command_expiry_ms=5000,
            screenshot_approval_timeout_ms=5000,
            screenshot_delivery_ttl_seconds=5.0,
            transfer_guest_approval_seconds=5.0,
        ))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.tv2 = await self.env.enroll_tv("חדר שינה")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.guest = await self.env.pair_browser(self.tv, "guest_share")
        self.caps = local21_transfer_caps()

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def request_shot(self, request_id: str):
        return await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/screenshots",
            cookie=self.owner["cookie"], origin=self.env.config.public_origin,
            csrf=self.owner["csrf"],
            json_body={"protocolVersion": "1.0", "requestId": request_id},
        )

    async def get_shot(self, request_id: str):
        return await self.env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}/screenshots/{request_id}",
            cookie=self.owner["cookie"],
        )

    async def get_shot_content(self, request_id: str):
        return await self.env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}/screenshots/{request_id}/content",
            cookie=self.owner["cookie"],
        )

    async def upload_shot(self, request_id: str, **overrides):
        return await self.env.request(
            "POST", f"/v1/tv/screenshots/{request_id}", ssl_ctx=self.tv["ssl"],
            json_body=screenshot_upload_payload(self.tv, request_id, **overrides),
        )

    async def send_state(self, ws, revision: int, **kwargs):
        await ws.send_str(json.dumps({
            "type": "state", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "state": state_payload(
                self.tv["device_id"], self.tv["instance_id"], revision=revision,
                capabilities=kwargs.pop("capabilities", self.caps), **kwargs,
            )["state"],
        }))
        await asyncio.sleep(0.03)

    async def receive_type(self, ws, wanted: str, timeout: float = 5.0):
        async def _wait():
            while True:
                msg = await ws.receive_json(timeout=timeout)
                if msg.get("type") == wanted:
                    return msg
                if msg.get("type") in ("heartbeat.ack", "pairing.pending"):
                    continue
                raise AssertionError(f"unexpected ws message {msg.get('type')} waiting for {wanted}: {msg}")
        return await asyncio.wait_for(_wait(), timeout=timeout)

    async def create_transfer(self, who, data: bytes, *, kind: str = "image", media_type: str = "image/png"):
        status, body, _, _ = await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/transfers",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0", "kind": kind, "mediaType": media_type,
                "sizeBytes": len(data), "sha256": hashlib.sha256(data).hexdigest(),
            },
        )
        return status, body

    async def put_and_complete(self, who, tid: str, data: bytes):
        status, chunk_resp, _, _ = await self.env.request(
            "PUT", f"/v1/transfers/{tid}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            headers={
                "Content-Range": f"bytes 0-{len(data) - 1}/{len(data)}",
                "X-Masach-Chunk-SHA256": hashlib.sha256(data).hexdigest(),
            },
            raw_data=data, content_type="application/octet-stream",
        )
        self.assertEqual(status, 200, chunk_resp)
        status, completed, _, _ = await self.env.request(
            "POST", f"/v1/transfers/{tid}/complete",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "sha256": hashlib.sha256(data).hexdigest(),
                "sizeBytes": len(data),
            },
        )
        self.assertEqual(status, 202, completed)
        deadline = asyncio.get_running_loop().time() + 8.0
        while True:
            status, st, _, _ = await self.env.request(
                "GET", f"/v1/transfers/{tid}", cookie=who["cookie"],
            )
            self.assertEqual(status, 200, st)
            if st["state"] == "ready_for_target":
                return st
            if st["state"] in ("rejected", "expired", "cancelled"):
                self.fail(f"transfer ended unexpectedly: {st}")
            if asyncio.get_running_loop().time() >= deadline:
                self.fail(f"transfer did not reach ready_for_target: {st}")
            await asyncio.sleep(0.02)

    async def test_png_structure_crc_chunks_are_bounded_and_hub_rejects_corruption(self) -> None:
        from hub.util import validate_png_screenshot

        raw = PNG_RAW
        chunks = png_chunks(raw)
        faulty = {
            "bad_idat_crc": rebuild_png(chunks, corrupt_crc=1),
            "trailing_bytes": rebuild_png(chunks, trailing=b"\x00"),
            "truncated": raw[:-5],
            "missing_iend": raw[:-12],
            "duplicate_ihdr": rebuild_png([chunks[0]] + chunks),
            "unknown_critical": rebuild_png([
                chunks[0],
                (b"ABCD", b""),
                *chunks[1:],
            ]),
            "ihdr_bad_compression": rebuild_png([
                (b"IHDR", chunks[0][1][:10] + b"\x01" + chunks[0][1][11:]),
                *chunks[1:],
            ]),
            "zero_length_idat": rebuild_png([
                chunks[0],
                (b"IDAT", b""),
                *chunks[1:],
            ]),
            "plte_after_idat": rebuild_png([
                chunks[0],
                chunks[1],
                (b"PLTE", b"\x00\x00\x00"),
                chunks[2],
            ]),
            "huge_length": raw[:8] + b"\x7f\xff\xff\xffIHDR" + raw[16:],
        }
        for name, mutated in faulty.items():
            self.assertFalse(
                validate_png_screenshot(
                    mutated, 1, 1, hashlib.sha256(mutated).hexdigest(),
                    4194304, 4096, 4096,
                ),
                name,
            )
        self.assertTrue(validate_png_screenshot(
            raw, 1, 1, hashlib.sha256(raw).hexdigest(), 4194304, 4096, 4096,
        ))

        ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps)
        status, receipt, _, _ = await self.request_shot("shot_png_struct_0001")
        self.assertEqual(status, 202, receipt)
        await self.receive_type(ws, "screenshot.request")
        for name, mutated in faulty.items():
            status, err, _, _ = await self.upload_shot(
                "shot_png_struct_0001",
                raw=mutated,
                image_b64=base64.b64encode(mutated).decode("ascii"),
            )
            self.assertEqual(status, 400, (name, err))
            self.assertEqual(err["error"]["code"], "invalid_request", (name, err))
            _, st, _, _ = await self.get_shot("shot_png_struct_0001")
            self.assertEqual(st["status"], "pending_approval", name)
        status, up, _, _ = await self.upload_shot("shot_png_struct_0001")
        self.assertEqual(status, 200, up)
        self.assertEqual(up["status"], "ready")

    async def test_transfer_guest_modal_kind_accepted_updates_state_and_unknown_kind_rejected(self) -> None:
        ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps)
        modal = state_payload(
            self.tv["device_id"], self.tv["instance_id"], revision=2,
            foreground="approval_modal", remote_status="approval_modal",
            accepting=False, reason="approval_modal_active",
            local_active=True, approval_kind="transfer_guest",
            capabilities=self.caps, local_field=None, include_local_field=True,
        )
        self.assertEqual(
            self.env.server.hub.contracts.errors(
                "ws-client.schema.json#/$defs/StateMessage", modal
            ),
            [],
        )
        await ws.send_str(json.dumps(modal))
        await asyncio.sleep(0.04)
        status, device, _, _ = await self.env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 200, device)
        self.assertEqual(device["device"]["state"]["localApproval"], {
            "active": True, "kind": "transfer_guest",
        })
        self.assertEqual(device["device"]["state"]["stateRevision"], 2)
        # Unknown localApproval kind remains rejected by schema and does not
        # overwrite the stored state.
        bad = state_payload(
            self.tv["device_id"], self.tv["instance_id"], revision=3,
            foreground="approval_modal", remote_status="approval_modal",
            accepting=False, reason="approval_modal_active",
            local_active=True, approval_kind="unknown_kind",
            capabilities=self.caps, local_field=None, include_local_field=True,
        )
        self.assertTrue(
            self.env.server.hub.contracts.errors(
                "ws-client.schema.json#/$defs/StateMessage", bad
            )
        )
        await ws.send_str(json.dumps(bad))
        err = await ws.receive_json(timeout=3)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "invalid_message")
        status, device, _, _ = await self.env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}", cookie=self.owner["cookie"],
        )
        self.assertEqual(device["device"]["state"]["localApproval"]["kind"], "transfer_guest")
        self.assertEqual(device["device"]["state"]["stateRevision"], 2)

    async def test_owner_transfer_ready_cancels_pending_screenshot_blurs_field_before_frame_and_blocks_stale(self) -> None:
        focus = {"token": "nickname", "focusId": "fld_transfer_old_0001"}
        ws = await self.env.open_tv_ws(
            self.tv, capabilities=self.caps, local_field=focus,
        )
        # Hold a field.type command in flight before the private transfer.
        status, receipt, _, _ = await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/commands",
            cookie=self.owner["cookie"], origin=self.env.config.public_origin,
            csrf=self.owner["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "requestId": "req_field_transfer_0001",
                "action": "field.type",
                "params": {
                    "fieldToken": "nickname",
                    "focusId": focus["focusId"],
                    "text": "דנה סודית",
                },
            },
        )
        self.assertEqual(status, 202, receipt)
        field_cmd = await self.receive_type(ws, "command")
        self.assertEqual(field_cmd["action"], "field.type")
        # Pending screenshot approval coexists with nickname focus.
        status, receipt, _, _ = await self.request_shot("shot_transfer_pending_0001")
        self.assertEqual(status, 202, receipt)
        await self.receive_type(ws, "screenshot.request")
        rec = self.env.server.hub.screenshots[(self.tv["device_id"], "shot_transfer_pending_0001")]
        self.assertEqual(rec.status, "pending_approval")

        png = transfer_png()
        status, created = await self.create_transfer(self.owner, png)
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        await self.put_and_complete(self.owner, tid, png)
        # Both cancellation frames must precede transfer.ready.
        cancel = await self.receive_type(ws, "command.cancel")
        ready = await self.receive_type(ws, "transfer.ready")
        self.assertEqual(cancel["requestId"], field_cmd["requestId"])
        self.assertEqual(cancel["reason"], "field_blurred")
        self.assertEqual(self.env.server.hub.contracts.errors("ws-server.schema.json", cancel), [])
        self.assertEqual(self.env.server.hub.contracts.errors("ws-server.schema.json", ready), [])
        self.assertEqual(ready["receipt"]["transferId"], tid)
        self.assertEqual(rec.status, "cancelled")
        self.assertEqual(rec.rejection, {"code": "cancelled", "retryable": True})
        self.assertIsNone(rec.image)
        self.assertIsNone(rec.meta)
        stored = self.env.server.hub.command_index[(self.tv["device_id"], "req_field_transfer_0001")]
        self.assertEqual(stored.status, "cancelled")
        self.assertEqual(stored.cancel_reason, "field_blurred")
        self.assertIsNone(stored.params)
        # Stale late command result is rejected without changing terminal state.
        await ws.send_str(json.dumps({
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "requestId": field_cmd["requestId"], "sequence": field_cmd["sequence"],
            "status": "applied", "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "result": {"outcome": "field_typed", "disposition": None, "handedOff": False},
            "rejection": None,
        }))
        err = await ws.receive_json(timeout=3)
        self.assertEqual(err["type"], "error")
        self.assertEqual(err["code"], "out_of_order")
        self.assertEqual(stored.status, "cancelled")
        self.assertIsNone(stored.params)
        # Old focus token cannot be reused after the transfer hook blurred it.
        status, err_body, _, _ = await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/commands",
            cookie=self.owner["cookie"], origin=self.env.config.public_origin,
            csrf=self.owner["csrf"],
            json_body={
                "protocolVersion": "1.0", "requestId": "req_field_transfer_0002",
                "action": "field.type",
                "params": {"fieldToken": "nickname", "focusId": focus["focusId"], "text": "x"},
            },
        )
        self.assertEqual(status, 409, err_body)
        self.assertEqual(err_body["error"]["code"], "field_not_active")
        # Stale upload and delivery of the cancelled screenshot fail closed.
        status, err_body, _, _ = await self.upload_shot("shot_transfer_pending_0001")
        self.assertEqual(status, 409, err_body)
        status, err_body, _, _ = await self.get_shot_content("shot_transfer_pending_0001")
        self.assertEqual(status, 409, err_body)
        status, st, _, _ = await self.get_shot("shot_transfer_pending_0001")
        self.assertEqual(st["status"], "cancelled")
        self.assertIsNone(st["image"])
        audit_blob = json.dumps(
            self.env.server.hub.store.fetchall("SELECT * FROM audit"), ensure_ascii=False
        )
        self.assertNotIn("דנה סודית", audit_blob)
        # The ready transfer itself is still fetchable after isolation.
        status, raw, headers = await self.fetch_transfer(tid)
        self.assertEqual((status, raw), (200, png))
        self.assertEqual(headers.get("Cache-Control"), "no-store")

    async def fetch_transfer(self, tid: str):
        assert self.env.http is not None
        async with self.env.http.request(
            "GET", f"{self.env.base}/v1/transfers/{tid}/content", ssl=self.tv["ssl"],
        ) as resp:
            raw = await resp.read()
            return resp.status, raw, resp.headers.copy()

    async def test_owner_transfer_ready_cancels_undelivered_ready_screenshot_and_preserves_delivered(self) -> None:
        ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps)
        png = transfer_png(7, 4)
        # First deliver a physically approved screenshot; it must stay delivered.
        status, receipt, _, _ = await self.request_shot("shot_delivered_0001")
        self.assertEqual(status, 202, receipt)
        await self.receive_type(ws, "screenshot.request")
        status, up, _, _ = await self.upload_shot("shot_delivered_0001")
        self.assertEqual(status, 200, up)
        status, content, _, _ = await self.get_shot_content("shot_delivered_0001")
        self.assertEqual(status, 200, content)
        rec_delivered = self.env.server.hub.screenshots[(self.tv["device_id"], "shot_delivered_0001")]
        self.assertEqual(rec_delivered.status, "delivered")

        # A ready-but-undelivered screenshot is cancelled before transfer.ready.
        status, receipt, _, _ = await self.request_shot("shot_ready_undelivered_0001")
        self.assertEqual(status, 202, receipt)
        await self.receive_type(ws, "screenshot.request")
        status, up, _, _ = await self.upload_shot("shot_ready_undelivered_0001")
        self.assertEqual(status, 200, up)
        rec_ready = self.env.server.hub.screenshots[(self.tv["device_id"], "shot_ready_undelivered_0001")]
        self.assertEqual(rec_ready.status, "ready")
        self.assertIsNotNone(rec_ready.image)

        status, created = await self.create_transfer(self.owner, png)
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        await self.put_and_complete(self.owner, tid, png)
        ready = await self.receive_type(ws, "transfer.ready")
        self.assertEqual(ready["receipt"]["transferId"], tid)
        self.assertEqual(rec_ready.status, "cancelled")
        self.assertEqual(rec_ready.rejection, {"code": "cancelled", "retryable": True})
        self.assertIsNone(rec_ready.image)
        self.assertIsNone(rec_ready.meta)
        self.assertEqual(rec_delivered.status, "delivered")
        self.assertIsNone(rec_delivered.image)
        status, err_body, _, _ = await self.get_shot_content("shot_ready_undelivered_0001")
        self.assertEqual(status, 409, err_body)
        status, err_body, _, _ = await self.upload_shot("shot_ready_undelivered_0001")
        self.assertEqual(status, 409, err_body)

    async def test_guest_transfer_approval_required_cancels_screenshot_before_frame_and_accepts_transfer_guest_state(self) -> None:
        ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps)
        status, receipt, _, _ = await self.request_shot("shot_guest_transfer_0001")
        self.assertEqual(status, 202, receipt)
        await self.receive_type(ws, "screenshot.request")
        await self.send_state(
            ws, 2, foreground="approval_modal", remote_status="approval_modal",
            accepting=False, reason="approval_modal_active",
            local_active=True, approval_kind="screenshot", local_field=None,
        )
        png = transfer_png(5, 6)
        status, err_body = await self.create_transfer(self.guest, png)
        self.assertEqual(status, 403, err_body)
        details = err_body["error"]["details"]
        self.assertEqual(details["reason"], "guest_approval_required")
        approval_id = details["approvalId"]
        approval = await self.receive_type(ws, "transfer.approval_required")
        self.assertEqual(approval["requestId"], approval_id)
        self.assertEqual(approval["role"], "guest_share")
        self.assertEqual(self.env.server.hub.contracts.errors("ws-server.schema.json", approval), [])
        rec = self.env.server.hub.screenshots[(self.tv["device_id"], "shot_guest_transfer_0001")]
        self.assertEqual(rec.status, "cancelled")
        self.assertIsNone(rec.image)
        self.assertIsNone(rec.meta)
        # TV now reports the real Android transfer_guest modal; hub accepts and stores it.
        await self.send_state(
            ws, 3, foreground="approval_modal", remote_status="approval_modal",
            accepting=False, reason="approval_modal_active",
            local_active=True, approval_kind="transfer_guest", local_field=None,
        )
        status, device, _, _ = await self.env.request(
            "GET", f"/v1/devices/{self.tv['device_id']}", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 200, device)
        self.assertEqual(device["device"]["state"]["localApproval"], {
            "active": True, "kind": "transfer_guest",
        })
        self.assertEqual(device["device"]["state"]["stateRevision"], 3)
        # Physical guest approval over mTLS still works and retry creates once.
        decision = {
            "protocolVersion": "1.0", "decision": "approve",
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        }
        status, approved, _, _ = await self.env.request(
            "POST", f"/v1/tv/transfers/approvals/{approval_id}",
            ssl_ctx=self.tv["ssl"], json_body=decision,
        )
        self.assertEqual(status, 200, approved)
        self.assertEqual(approved["decision"], "approve")
        status, created = await self.create_transfer(self.guest, png)
        self.assertEqual(status, 201, created)
        status, cancelled, _, _ = await self.env.request(
            "DELETE", f"/v1/transfers/{created['transferId']}",
            cookie=self.guest["cookie"], origin=self.env.config.public_origin,
            csrf=self.guest["csrf"],
        )
        self.assertEqual(status, 200, cancelled)
        # Stale screenshot upload from the cancelled screenshot is refused.
        status, err_body, _, _ = await self.upload_shot("shot_guest_transfer_0001")
        self.assertEqual(status, 409, err_body)


if __name__ == "__main__":
    unittest.main()
