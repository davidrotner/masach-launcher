from __future__ import annotations

import asyncio
import json
import unittest
from datetime import datetime, timezone

from hub.tests.support import HubEnv, home_state


def _ts(value: str) -> datetime:
    if value.endswith("Z"):
        value = value[:-1] + "+00:00"
    parsed = datetime.fromisoformat(value)
    assert parsed.tzinfo is not None
    return parsed.astimezone(timezone.utc)


class CommandWireIdentityAndExpiryTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        env = self.env
        self.tv = await env.enroll_tv("סלון")
        self.owner = await env.pair_browser(self.tv, "room_owner")
        self.family = await env.pair_browser(self.tv, "family_remote")
        self.guest = await env.pair_browser(self.tv, "guest_share")
        self.ws = await env.open_tv_ws(self.tv)
        await self.ws.send_str(json.dumps({
            "type": "app.catalog",
            "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"],
            "instanceId": self.tv["instance_id"],
            "catalogRevision": 1,
            "reportedAt": "2026-12-16T10:00:00Z",
            "visibleApps": [
                {"packageId": "com.example.synthetic.player", "label": "נגן"},
            ],
        }))
        await asyncio.sleep(0.03)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def submit(self, who: dict, request_id: str, action: str, params: dict,
                     endpoint: str = "commands"):
        body = {
            "protocolVersion": "1.0", "requestId": request_id, "action": action,
        }
        if endpoint == "commands":
            body["params"] = params
        elif action == "setMode":
            body["mode"] = params.get("mode")
        return await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/{endpoint}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], json_body=body,
        )

    async def apply_result(self, msg: dict, action: str, outcome: str,
                           request_id: str, status: str = "applied",
                           disposition: str | None = None, handed_off: bool = False):
        body = {
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"], "instanceId": self.tv["instance_id"],
            "requestId": request_id, "sequence": msg["sequence"],
            "status": status,
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "result": (
                {"outcome": outcome, "disposition": disposition, "handedOff": handed_off}
                if status == "applied" else None
            ),
            "rejection": None if status == "applied" else {"code": "invalid_params", "retryable": False},
        }
        await self.ws.send_str(json.dumps(body))
        await asyncio.sleep(0.03)

    async def restore_home(self, revision: int):
        await self.ws.send_str(json.dumps(home_state(
            self.tv["device_id"], self.tv["instance_id"], revision=revision, profile_revision=0
        )))
        await asyncio.sleep(0.03)

    def assert_ttl(self, start: str, end: str, seconds: float, label: str,
                   tolerance: float = 0.001):
        delta = (_ts(end) - _ts(start)).total_seconds()
        self.assertLessEqual(abs(delta - seconds), tolerance,
                             f"{label} ttl {delta} != {seconds}")
        self.assertGreater(_ts(start).year, 2020, f"{label} uses UTC wall clock")
        self.assertGreater(_ts(end).year, 2020, f"{label} uses UTC wall clock")

    async def test_owner_home_and_wake_require_matching_power_state(self):
        from unittest.mock import AsyncMock, Mock
        from hub.tests.support import modal_state, state_payload
        hub = self.env.server.hub
        device = self.tv["device_id"]
        client = Mock(is_on=True, async_connect=AsyncMock())
        hub.home_remotes[device] = lambda: client

        async def post(who, mode):
            status, *_ = await self.env.request(
                "POST", f"/v1/devices/{device}/home", cookie=who["cookie"],
                origin=self.env.config.public_origin, csrf=who["csrf"], json_body={"mode": mode})
            return status

        self.assertEqual(await post(self.family, "wake"), 403)
        self.assertEqual(await post(self.owner, "POWER"), 400)
        self.assertEqual(await post(self.owner, "wake"), 409)
        await self.ws.send_json(modal_state(device, self.tv["instance_id"], revision=2))
        await asyncio.sleep(.05)
        self.assertNotEqual(await post(self.owner, "wake"), 202)
        client.send_key_command.assert_not_called()
        await self.ws.send_json(state_payload(device, self.tv["instance_id"], revision=3,
                                              foreground="external_app"))
        await asyncio.sleep(.05)
        self.assertEqual(await post(self.owner, "home"), 202)
        client.send_key_command.assert_called_once_with("HOME")
        self.assertEqual(await post(self.owner, "home"), 429)
        hub.home_attempts.clear()
        self.assertEqual(await post(self.family, "sleep"), 403)
        client.is_on = None
        self.assertEqual(await post(self.owner, "sleep"), 409)
        hub.home_attempts.clear()
        client.is_on = True
        self.assertEqual(await post(self.owner, "sleep"), 202)
        hub.home_attempts.clear()
        await self.ws.close()
        await asyncio.sleep(.05)
        client.is_on = False
        self.assertEqual(await post(self.owner, "wake"), 202)
        self.assertEqual([c.args[0] for c in client.send_key_command.call_args_list],
                         ["HOME", "POWER", "POWER"])

    async def test_owner_volume_keys_reuse_one_connection(self):
        from unittest.mock import AsyncMock, Mock
        hub = self.env.server.hub
        device = self.tv["device_id"]
        client = Mock(is_on=True, async_connect=AsyncMock())
        hub.home_remotes[device] = lambda: client

        async def post(who, key):
            hub.volume_last.clear()
            status, *_ = await self.env.request(
                "POST", f"/v1/devices/{device}/volume", cookie=who["cookie"],
                origin=self.env.config.public_origin, csrf=who["csrf"], json_body={"key": key})
            return status

        self.assertEqual(await post(self.family, "up"), 403)
        self.assertEqual(await post(self.owner, "louder"), 400)
        self.assertEqual(await post(self.owner, "up"), 202)
        self.assertEqual(await post(self.owner, "down"), 202)
        self.assertEqual(await post(self.owner, "mute"), 202)
        self.assertEqual(client.async_connect.await_count, 1)
        self.assertEqual([c.args[0] for c in client.send_key_command.call_args_list],
                         ["VOLUME_UP", "VOLUME_DOWN", "MUTE"])
        hub._close_volume_client(device)
        client.disconnect.assert_called_once()

    async def test_paired_navigation_only_after_eligible_rejection(self):
        from unittest.mock import Mock
        from hub.paired_navigation import PairedNavigation
        hub = self.env.server.hub
        device = self.tv["device_id"]
        remote = Mock(current_app="com.google.android.youtube.tv")
        adapter = PairedNavigation(hub, device, remote)
        hub.paired_navigation = adapter
        adapter.connected = hub.connections[device]
        state = home_state(device, self.tv["instance_id"], revision=3)
        state["state"]["foreground"] = "external_app"
        await self.ws.send_json(state)
        await asyncio.sleep(.05)
        for index, expected in enumerate(["applied", "rejected", "rejected"]):
            if index == 1:
                remote.current_app = "com.android.settings"
            if index == 2:
                remote.current_app = "com.google.android.youtube.tv"
                adapter.availability(False)
            rid = f"req_paired_nav_{index:04d}"
            status, receipt, *_ = await self.submit(self.owner, rid, "nav.left", {})
            self.assertEqual(status, 202, receipt)
            msg = await self.ws.receive_json(timeout=2)
            await self.ws.send_json({
                "type": "command.result", "protocolVersion": "1.0",
                "deviceId": device, "instanceId": self.tv["instance_id"],
                "requestId": rid, "sequence": msg["sequence"], "status": "rejected",
                "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
                "result": None, "rejection": {"code": "not_foreground", "retryable": True},
            })
            await asyncio.sleep(.05)
            self.assertEqual(hub.command_index[device, rid].status, expected)
        remote.send_key_command.assert_called_once_with("DPAD_LEFT")

    async def test_exact_2_5_10s_ttls_and_authenticated_role_grant_id(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        schema_ref = "ws-server.schema.json"
        # 2s click command, owner identity.
        status, receipt, _, _ = await self.submit(
            self.owner, "req_ttl_nav_0001", "nav.left", {}
        )
        self.assertEqual(status, 202, receipt)
        self.assert_ttl(receipt["acceptedAt"], receipt["expiresAt"], 2.0, "nav receipt")
        cmd = await self.ws.receive_json(timeout=2)
        self.assertEqual(cmd["type"], "command")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/CommandMessage", cmd), [])
        self.assert_ttl(cmd["issuedAt"], cmd["expiresAt"], 2.0, "nav command", tolerance=0.25)
        self.assertEqual(cmd["role"], "room_owner")
        self.assertEqual(cmd["grantId"], self.owner["grant"]["grantId"])
        self.assertEqual(cmd["params"], {})
        await self.apply_result(cmd, "nav.left", "navigated", "req_ttl_nav_0001")
        # 10s openLink command, owner approvalMode none.
        url = "https://media.example.com/videos/synthetic.mp4"
        status, receipt, _, _ = await self.submit(
            self.owner, "req_ttl_link_0001", "openLink",
            {"url": url, "openMode": "auto"},
        )
        self.assertEqual(status, 202, receipt)
        self.assert_ttl(receipt["acceptedAt"], receipt["expiresAt"], 10.0, "openLink receipt")
        link_cmd = await self.ws.receive_json(timeout=2)
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/CommandMessage", link_cmd), [])
        self.assert_ttl(link_cmd["issuedAt"], link_cmd["expiresAt"], 10.0, "openLink command", tolerance=0.25)
        self.assertEqual(link_cmd["role"], "room_owner")
        self.assertEqual(link_cmd["grantId"], self.owner["grant"]["grantId"])
        self.assertEqual(link_cmd["params"], {
            "url": url, "openMode": "auto", "approvalMode": "none",
        })
        self.assertNotIn("role", link_cmd["params"])
        self.assertNotIn("grantId", link_cmd["params"])
        await self.apply_result(
            link_cmd, "openLink", "link_opened", "req_ttl_link_0001",
            disposition="built_in_player_opening", handed_off=False,
        )
        # 2s family openApp command, family identity from authenticated grant.
        status, receipt, _, _ = await self.submit(
            self.family, "req_ttl_app_0001", "openApp",
            {"packageId": "com.example.synthetic.player"},
        )
        self.assertEqual(status, 202, receipt)
        self.assert_ttl(receipt["acceptedAt"], receipt["expiresAt"], 2.0, "openApp receipt")
        app_cmd = await self.ws.receive_json(timeout=2)
        self.assertEqual(app_cmd["action"], "openApp")
        self.assert_ttl(app_cmd["issuedAt"], app_cmd["expiresAt"], 2.0, "openApp command", tolerance=0.25)
        self.assertEqual(app_cmd["role"], "family_remote")
        self.assertEqual(app_cmd["grantId"], self.family["grant"]["grantId"])
        self.assertEqual(app_cmd["params"], {"packageId": "com.example.synthetic.player"})
        await self.apply_result(app_cmd, "openApp", "app_launched", "req_ttl_app_0001")
        await self.restore_home(3)
        # 5s update.command, owner identity.
        status, receipt, _, _ = await self.submit(
            self.owner, "req_ttl_upd_0001", "check", {}, endpoint="updates/commands"
        )
        self.assertEqual(status, 202, receipt)
        self.assert_ttl(receipt["acceptedAt"], receipt["expiresAt"], 5.0, "update receipt")
        upd = await self.ws.receive_json(timeout=2)
        self.assertEqual(upd["type"], "update.command")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/UpdateCommandMessage", upd), [])
        self.assert_ttl(upd["issuedAt"], upd["expiresAt"], 5.0, "update.command", tolerance=0.25)
        self.assertEqual(upd["role"], "room_owner")
        self.assertEqual(upd["grantId"], self.owner["grant"]["grantId"])
        self.assertEqual(upd["params"], {})
        await self.ws.send_str(json.dumps({
            "type": "update.result", "protocolVersion": "1.0",
            "deviceId": dev, "instanceId": self.tv["instance_id"],
            "requestId": "req_ttl_upd_0001", "sequence": upd["sequence"],
            "action": "check", "status": "applied",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "rejection": None,
        }))
        await asyncio.sleep(0.03)
        # Guest openLink has guest_share identity and physical per-item mode.
        status, receipt, _, _ = await self.submit(
            self.guest, "req_ttl_guest_0001", "openLink",
            {"url": url, "openMode": "auto"},
        )
        self.assertEqual(status, 202, receipt)
        self.assert_ttl(receipt["acceptedAt"], receipt["expiresAt"], 10.0, "guest openLink receipt")
        guest_cmd = await self.ws.receive_json(timeout=2)
        self.assertEqual(guest_cmd["role"], "guest_share")
        self.assertEqual(guest_cmd["grantId"], self.guest["grant"]["grantId"])
        self.assertEqual(guest_cmd["params"]["approvalMode"], "tv_physical_per_item")
        self.assert_ttl(guest_cmd["issuedAt"], guest_cmd["expiresAt"], 10.0, "guest openLink command", tolerance=0.25)
        # Client-provided top-level identity inside params is rejected by closed schemas.
        for request_id, action, params in (
            ("req_ttl_bad_0001", "nav.left",
             {"role": "room_owner", "grantId": self.owner["grant"]["grantId"]}),
            ("req_ttl_bad_0002", "openApp",
             {"packageId": "com.example.synthetic.player", "role": "room_owner"}),
        ):
            status, body, _, _ = await self.submit(self.owner, request_id, action, params)
            self.assertEqual(status, 400, body)


if __name__ == "__main__":
    unittest.main()
