from __future__ import annotations

import asyncio
import json
import unittest

from hub.config import Timing
from hub.tests.support import (
    HubEnv, hello_payload, home_state, modal_state, put_profile_acked,
    state_payload,
)


def catalog_payload(device_id: str, instance_id: str, revision: int = 1,
                    apps=None, reported_at: str = "2026-12-16T10:00:00Z") -> dict:
    if apps is None:
        apps = [
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
        ]
    return {
        "type": "app.catalog",
        "protocolVersion": "1.0",
        "deviceId": device_id,
        "instanceId": instance_id,
        "catalogRevision": revision,
        "reportedAt": reported_at,
        "visibleApps": apps,
    }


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


class LiveAppCatalogTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        env = self.env
        self.tv1 = await env.enroll_tv("סלון")
        self.tv2 = await env.enroll_tv("חדר שינה")
        self.owner1 = await env.pair_browser(self.tv1, "room_owner")
        self.owner2 = await env.pair_browser(self.tv2, "room_owner")
        self.family1 = await env.pair_browser(self.tv1, "family_remote")
        self.family2 = await env.pair_browser(self.tv2, "family_remote")
        self.guest1 = await env.pair_browser(self.tv1, "guest_share")
        self.ws1 = await env.open_tv_ws(self.tv1)
        self.ws2 = await env.open_tv_ws(self.tv2)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def get_apps(self, device_id: str, who: dict, **kwargs):
        return await self.env.request(
            "GET", f"/v1/devices/{device_id}/apps", cookie=who["cookie"], **kwargs
        )

    async def send_catalog(self, ws, tv, revision=1, apps=None):
        await ws.send_str(json.dumps(catalog_payload(
            tv["device_id"], tv["instance_id"], revision=revision, apps=apps
        )))
        await asyncio.sleep(0.03)

    async def recv_error(self, ws):
        msg = await ws.receive_json(timeout=2)
        self.assertEqual(msg["type"], "error", msg)
        return msg

    async def post_cmd(self, device_id: str, who: dict, request_id: str, action: str,
                       params: dict):
        return await self.env.request(
            "POST", f"/v1/devices/{device_id}/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], json_body={
                "protocolVersion": "1.0", "requestId": request_id,
                "action": action, "params": params,
            },
        )

    async def result(self, ws, tv, request_id: str, sequence: int, action: str, outcome: str):
        await ws.send_str(json.dumps({
            "type": "command.result", "protocolVersion": "1.0",
            "deviceId": tv["device_id"], "instanceId": tv["instance_id"],
            "requestId": request_id, "sequence": sequence, "status": "applied",
            "completedAt": "2026-12-16T10:00:02Z", "duplicate": False,
            "result": {"outcome": outcome, "disposition": None, "handedOff": False},
            "rejection": None,
        }))
        await asyncio.sleep(0.03)

    async def test_two_rooms_roles_unknown_vs_empty_and_no_profile_mutation(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        d2 = self.tv2["device_id"]
        # Before any catalog: explicit unknown (not empty), only same-origin authorized roles.
        status, body, headers, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertEqual(env.server.hub.contracts.errors(
            "catalog.schema.json#/$defs/AppCatalogResponse", body), [])
        self.assertEqual(body["availability"], "unknown")
        self.assertIsNone(body["catalog"])
        status, fam_body, _, _ = await self.get_apps(d1, self.family1)
        self.assertEqual(status, 200)
        self.assertEqual(fam_body, body)
        # Guest is denied; foreign room owner/family get generic 404; missing session 401.
        status, _guest_body, _, _ = await self.get_apps(d1, self.guest1)
        self.assertEqual(status, 403)
        for who in (self.owner2, self.family2):
            status, foreign_err, _, _ = await self.get_apps(d1, who)
            self.assertEqual(status, 404)
            self.assertEqual(foreign_err["error"]["code"], "not_found")
        status, missing_err, _, _ = await env.request("GET", f"/v1/devices/{d1}/apps")
        self.assertEqual(status, 401)
        self.assertEqual(missing_err["error"]["code"], "unauthenticated")
        # Profile snapshot before catalog reports.
        status, profile_before, _, _ = await env.request(
            "GET", f"/v1/devices/{d1}/profile", cookie=self.owner1["cookie"]
        )
        self.assertEqual(status, 200)
        # TV1 reports ordered catalog with plain-text labels.
        apps1 = [
            {"packageId": "com.example.synthetic.player", "label": "נגן <בדיקה>"},
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות & עוד"},
        ]
        await self.send_catalog(self.ws1, self.tv1, revision=1, apps=apps1)
        status, body1, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "catalog.schema.json#/$defs/AppCatalogResponse", body1), [])
        self.assertEqual(body1["availability"], "available")
        self.assertEqual(body1["catalog"]["revision"], 1)
        self.assertEqual(body1["catalog"]["visibleApps"], apps1)
        # Family gets the same visible projection, not profile-derived labels.
        status, family_body, _, _ = await self.get_apps(d1, self.family1)
        self.assertEqual(status, 200)
        self.assertEqual(family_body["catalog"]["visibleApps"], apps1)
        # TV2 catalog is isolated in its own room.
        apps2 = [{"packageId": "com.example.synthetic.maps", "label": "מפות"}]
        await self.send_catalog(self.ws2, self.tv2, revision=1, apps=apps2)
        status, body2, _, _ = await self.get_apps(d2, self.owner2)
        self.assertEqual(status, 200)
        self.assertEqual(body2["catalog"]["visibleApps"], apps2)
        status, body1_again, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body1_again["catalog"]["visibleApps"], apps1)
        # Profile is not mutated by catalog reporting.
        status, profile_after, _, _ = await env.request(
            "GET", f"/v1/devices/{d1}/profile", cookie=self.owner1["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(profile_after, profile_before)
        # Known empty differs explicitly from unknown.
        await self.send_catalog(self.ws1, self.tv1, revision=2, apps=[])
        status, empty_body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "catalog.schema.json#/$defs/AppCatalogResponse", empty_body), [])
        self.assertEqual(empty_body["availability"], "available")
        self.assertEqual(empty_body["catalog"]["visibleApps"], [])
        self.assertEqual(empty_body["catalog"]["revision"], 2)
        # Profile still unchanged after confirmed empty catalog.
        status, profile_after_empty, _, _ = await env.request(
            "GET", f"/v1/devices/{d1}/profile", cookie=self.owner1["cookie"]
        )
        self.assertEqual(profile_after_empty, profile_before)

    async def test_invalid_duplicate_oversized_and_hidden_ids_rejected(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        await self.send_catalog(self.ws1, self.tv1, revision=2, apps=[
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
        ])
        # Invalid schema: control char, blank label, too-long label, oversized count.
        bad_messages = [
            catalog_payload(d1, self.tv1["instance_id"], revision=3, apps=[
                {"packageId": "com.example.synthetic.settings", "label": "bad\u0007"},
            ]),
            catalog_payload(d1, self.tv1["instance_id"], revision=3, apps=[
                {"packageId": "com.example.synthetic.settings", "label": "   "},
            ]),
            catalog_payload(d1, self.tv1["instance_id"], revision=3, apps=[
                {"packageId": "com.example.synthetic.settings", "label": "א" * 129},
            ]),
            catalog_payload(d1, self.tv1["instance_id"], revision=3, apps=[
                {"packageId": "com.example.synthetic.player", "label": "כפילות"},
                {"packageId": "com.example.synthetic.player", "label": "כפילות 2"},
            ]),
            catalog_payload(d1, self.tv1["instance_id"], revision=3, apps=[
                {"packageId": f"com.example.synthetic.app{i}", "label": f"App {i}"}
                for i in range(513)
            ]),
        ]
        for bad in bad_messages:
            await self.ws1.send_str(json.dumps(bad, ensure_ascii=False))
            err = await self.recv_error(self.ws1)
            self.assertEqual(err["code"], "invalid_message")
            self.assertFalse(err["fatal"])
        # Previous valid catalog is preserved, not overwritten by rejected data.
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(body["catalog"]["revision"], 2)
        self.assertEqual(body["catalog"]["visibleApps"], [
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
        ])
        # Stale catalogRevision is rejected as out_of_order without regression.
        await self.ws1.send_str(json.dumps(catalog_payload(
            d1, self.tv1["instance_id"], revision=1,
            apps=[{"packageId": "com.example.synthetic.settings", "label": "הגדרות"}],
        )))
        err = await self.recv_error(self.ws1)
        self.assertEqual(err["code"], "out_of_order")
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body["catalog"]["revision"], 2)
        # Duplicate catalog message with equal revision is idempotent.
        await self.send_catalog(self.ws1, self.tv1, revision=2, apps=[
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
        ])
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body["catalog"]["visibleApps"][0]["packageId"],
                         "com.example.synthetic.player")
        # A profile hidden package ID may not be projected over WSS.
        status, result, _, _ = await put_profile_acked(
            env, self.tv1, self.ws1, self.owner1,
            profile_body(
                ["com.example.synthetic.player", "com.example.synthetic.gallery"],
                ["com.example.synthetic.gallery"],
            ),
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, result)
        await self.ws1.send_str(json.dumps(home_state(
            d1, self.tv1["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)
        await self.ws1.send_str(json.dumps(catalog_payload(
            d1, self.tv1["instance_id"], revision=3,
            apps=[{"packageId": "com.example.synthetic.gallery", "label": "גלריה"}],
        )))
        err = await self.recv_error(self.ws1)
        self.assertEqual(err["code"], "invalid_message")
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body["catalog"]["revision"], 2)
        self.assertNotIn("com.example.synthetic.gallery",
                         json.dumps(body, ensure_ascii=False))

    async def test_open_app_uses_only_live_visible_catalog(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        # Profile allows player/settings, but catalog is still unknown -> conflict.
        status, result, _, _ = await put_profile_acked(
            env, self.tv1, self.ws1, self.owner1,
            profile_body(
                ["com.example.synthetic.player", "com.example.synthetic.settings",
                 "com.example.synthetic.gallery"],
                ["com.example.synthetic.gallery"],
            ),
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, result)
        await self.ws1.send_str(json.dumps(home_state(
            d1, self.tv1["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)
        status, err, _, _ = await self.post_cmd(
            d1, self.family1, "req_cat_unknown_001", "openApp",
            {"packageId": "com.example.synthetic.player"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")
        # Catalog with only settings: profile player is never a fallback.
        await self.send_catalog(self.ws1, self.tv1, revision=1, apps=[
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
        ])
        status, err, _, _ = await self.post_cmd(
            d1, self.family1, "req_cat_profile_001", "openApp",
            {"packageId": "com.example.synthetic.player"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")
        # A package present in live catalog is accepted (owner and family).
        status, rec, _, _ = await self.post_cmd(
            d1, self.family1, "req_cat_live_001", "openApp",
            {"packageId": "com.example.synthetic.settings"},
        )
        self.assertEqual(status, 202, rec)
        cmd = await self.ws1.receive_json(timeout=2)
        self.assertEqual(cmd["action"], "openApp")
        await self.result(self.ws1, self.tv1, "req_cat_live_001",
                          cmd["sequence"], "openApp", "app_launched")
        await self.ws1.send_str(json.dumps(home_state(
            d1, self.tv1["instance_id"], revision=3, profile_revision=1
        )))
        await asyncio.sleep(0.03)
        # Known empty catalog rejects openApp for previously valid packages.
        await self.send_catalog(self.ws1, self.tv1, revision=2, apps=[])
        status, err, _, _ = await self.post_cmd(
            d1, self.family1, "req_cat_empty_001", "openApp",
            {"packageId": "com.example.synthetic.settings"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")
        # Hidden package can never be launched even if profile order still lists it
        # (simulate a catalog report issued before a local hide via profile filter).
        await self.send_catalog(self.ws1, self.tv1, revision=3, apps=[
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
        ])
        # Profile update hides player; catalog read/openApp exclude hidden ID.
        status, result, _, _ = await put_profile_acked(
            env, self.tv1, self.ws1, self.owner1,
            profile_body(
                ["com.example.synthetic.player", "com.example.synthetic.settings"],
                ["com.example.synthetic.player"],
            ),
            '"masach-profile-v1:1:owner"', tv_revision=2,
            tv_etag='"masach-profile-v1:2:owner"',
        )
        self.assertEqual(status, 200, result)
        await self.ws1.send_str(json.dumps(home_state(
            d1, self.tv1["instance_id"], revision=5, profile_revision=2
        )))
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(body["availability"], "available")
        self.assertEqual(body["catalog"]["visibleApps"], [])
        status, err, _, _ = await self.post_cmd(
            d1, self.family1, "req_cat_hidden_001", "openApp",
            {"packageId": "com.example.synthetic.player"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")

    async def test_disconnect_replacement_heartbeat_and_revocation_clear_catalog(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        await self.send_catalog(self.ws1, self.tv1, revision=1, apps=[
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
        ])
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body["availability"], "available")
        # Replacing the live connection clears old catalog until new connection reports.
        new_ws = await env.open_tv_ws(self.tv1, send_state=False)
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.get_apps(d1, self.family1)
        self.assertEqual(status, 200)
        self.assertEqual(body["availability"], "unknown")
        self.assertIsNone(body["catalog"])
        status, err, _, _ = await self.post_cmd(
            d1, self.owner1, "req_cat_replaced_001", "openApp",
            {"packageId": "com.example.synthetic.player"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")
        # New connection with state but no catalog still has unknown catalog -> conflict.
        await new_ws.send_str(json.dumps(home_state(
            d1, self.tv1["instance_id"], revision=3, profile_revision=0
        )))
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body["availability"], "unknown")
        status, err, _, _ = await self.post_cmd(
            d1, self.owner1, "req_cat_none_001", "openApp",
            {"packageId": "com.example.synthetic.player"},
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")
        # Revoke family grant: family session ends and catalog read denied.
        status, revoke, _, _ = await env.request(
            "DELETE",
            f"/v1/devices/{d1}/grants/{self.family1['grant']['grantId']}",
            cookie=self.owner1["cookie"], origin=env.config.public_origin,
            csrf=self.owner1["csrf"],
        )
        self.assertEqual(status, 200, revoke)
        status, err, _, _ = await self.get_apps(d1, self.family1)
        self.assertEqual(status, 401)
        self.assertEqual(err["error"]["code"], "session_expired")
        # Owner still reads live catalog on the replacement connection after revocation.
        await self.send_catalog(new_ws, self.tv1, revision=1, apps=[
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
        ])
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(body["availability"], "available")
        self.assertEqual(body["catalog"]["visibleApps"], [
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
        ])
        # Disconnect clears catalog to unknown, never stale data.
        await new_ws.close()
        await asyncio.sleep(0.08)
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(body["availability"], "unknown")
        self.assertIsNone(body["catalog"])

    async def test_heartbeat_stale_connection_clears_catalog(self) -> None:
        env = HubEnv(timing=Timing(
            heartbeat_timeout_seconds=0.3, sweep_interval_seconds=0.04,
            pairing_claim_rate=100,
        ))
        await env.start()
        try:
            tv = await env.enroll_tv("חדר")
            owner = await env.pair_browser(tv, "room_owner")
            ws = await env.open_tv_ws(tv)
            await ws.send_str(json.dumps(catalog_payload(
                tv["device_id"], tv["instance_id"], revision=1,
                apps=[{"packageId": "com.example.synthetic.player", "label": "נגן"}],
            )))
            await asyncio.sleep(0.03)
            status, body, _, _ = await env.request(
                "GET", f"/v1/devices/{tv['device_id']}/apps", cookie=owner["cookie"]
            )
            self.assertEqual(status, 200)
            self.assertEqual(body["availability"], "available")
            await asyncio.sleep(0.45)
            status, body, _, _ = await env.request(
                "GET", f"/v1/devices/{tv['device_id']}/apps", cookie=owner["cookie"]
            )
            self.assertEqual(status, 200)
            self.assertEqual(body["availability"], "unknown")
            self.assertIsNone(body["catalog"])
        finally:
            await env.stop()

    async def test_replacement_connection_clears_old_catalog(self) -> None:
        env = self.env
        d1 = self.tv1["device_id"]
        old_ws = self.ws1
        await self.send_catalog(old_ws, self.tv1, revision=1, apps=[
            {"packageId": "com.example.synthetic.player", "label": "נגן"},
        ])
        # New connection replaces old one; old projection is gone immediately.
        new_ws = await env.open_tv_ws(self.tv1, send_state=False)
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(body["availability"], "unknown")
        self.assertIsNone(body["catalog"])
        await self.send_catalog(new_ws, self.tv1, revision=1, apps=[
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
        ])
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(body["availability"], "available")
        self.assertEqual(body["catalog"]["visibleApps"], [
            {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
        ])


if __name__ == "__main__":
    unittest.main()


class AppIconTest(LiveAppCatalogTest):
    async def test_icon_is_projected_and_invalid_rejected(self) -> None:
        d1 = self.tv1["device_id"]
        apps = [{"packageId": "com.example.synthetic.player", "label": "נגן"}]
        await self.send_catalog(self.ws1, self.tv1, revision=1, apps=apps)
        icon = "data:image/png;base64,iVBORw0KGgo="
        base = {"type": "app.icon", "protocolVersion": "1.0",
                "deviceId": d1, "instanceId": self.tv1["instance_id"],
                "packageId": "com.example.synthetic.player"}
        await self.ws1.send_str(json.dumps({**base, "icon": icon}))
        await asyncio.sleep(0.03)
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(status, 200)
        self.assertEqual(self.env.server.hub.contracts.errors(
            "catalog.schema.json#/$defs/AppCatalogResponse", body), [])
        self.assertEqual(body["catalog"]["visibleApps"][0]["icon"], icon)
        await self.ws1.send_str(json.dumps({**base, "icon": "javascript:alert(1)"}))
        await self.recv_error(self.ws1)
        status, body, _, _ = await self.get_apps(d1, self.owner1)
        self.assertEqual(body["catalog"]["visibleApps"][0]["icon"], icon)
