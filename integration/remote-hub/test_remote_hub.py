from __future__ import annotations

import asyncio
import json
import re
import ssl
import sys
import unittest
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from harness import (  # noqa: E402
    IntegrationEnv,
    REPO_ROOT,
    run_android_mixed,
    run_android_parse,
)

CONSTANTS = json.loads((REPO_ROOT / "contracts/v1/policies/constants.json").read_text(encoding="utf-8"))
ROLE_PERMISSIONS = {
    role: set(data["permissions"])
    for role, data in CONSTANTS["rolePermissions"].items()
}


def parse_iso(value: str) -> datetime:
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def cookie_token(cookie_header: str) -> str:
    return cookie_header.split(";", 1)[0].split("=", 1)[1]


class RemoteHubIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env: IntegrationEnv | None = None

    async def asyncTearDown(self) -> None:
        if self.env is not None:
            await self.env.stop()
            self.env = None

    async def start_env(self) -> IntegrationEnv:
        self.env = IntegrationEnv()
        await self.env.start()
        return self.env

    async def add_tvs(self, rooms: list[str]) -> list[dict]:
        env = self.env
        assert env is not None
        tvs = []
        for idx, room in enumerate(rooms):
            tv = await env.enroll_tv(room, f"instance_int_{idx + 1:04d}")
            self.assertIsInstance(tv["device_id"], str)
            tvs.append(tv)
        return tvs

    async def _raw_static(self, path: str, method: str = "GET"):
        env = self.env
        assert env is not None and env.http is not None
        async with env.http.request(method, env.base + path, ssl=env.browser_ssl) as resp:
            raw = await resp.read()
            return resp.status, raw, dict(resp.headers)

    # ------------------------------------------------------------------
    # Static serving and isolation
    # ------------------------------------------------------------------
    async def test_static_serving_actual_remote_snapshot(self) -> None:
        env = await self.start_env()
        assert env.http is not None
        self.assertTrue((env.config.data_dir / "hub.sqlite3").is_file())
        self.assertTrue(str(env.config.data_dir).startswith(str(env.root)))
        addrs = env.server.bound_tcp_addresses()
        self.assertTrue(addrs, "hub did not bind TCP")
        for host, port in addrs:
            self.assertIn(host, ("127.0.0.1", "::1"))
            self.assertEqual(port, env.port)

        status, body, headers, _ = await env.request("GET", "/")
        self.assertEqual(status, 200)
        index_bytes = (env.remote_snapshot / "index.html").read_bytes()
        self.assertEqual(body, index_bytes.decode("utf-8"))
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertIn("frame-ancestors 'none'", headers.get("Content-Security-Policy", ""))
        self.assertNotIn("Access-Control-Allow-Origin", headers)
        self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")
        self.assertEqual(headers.get("X-Frame-Options"), "DENY")
        self.assertEqual(headers.get("Referrer-Policy"), "no-referrer")

        status, pair_body, pair_headers, _ = await env.request("GET", "/pair")
        self.assertEqual(status, 200)
        self.assertEqual(pair_body, (env.remote_snapshot / "pair.html").read_text(encoding="utf-8"))
        self.assertEqual(pair_headers.get("Cache-Control"), "no-store")
        status, pair_slash, _, _ = await env.request("GET", "/pair/")
        self.assertEqual(status, 200)
        self.assertEqual(pair_slash, pair_body)

        status, err, _, _ = await env.request("GET", "/pair?code=12345678")
        self.assertEqual(status, 400)
        self.assertEqual(err["error"]["code"], "invalid_request")
        self.assertNotIn("12345678", json.dumps(err, ensure_ascii=False))

        manifest = json.loads((env.remote_snapshot / "manifest.webmanifest").read_text(encoding="utf-8"))
        status, manifest_body, manifest_headers, _ = await env.request("GET", "/manifest.webmanifest")
        self.assertEqual(status, 200)
        self.assertEqual(manifest_body, manifest)
        self.assertEqual(manifest_headers.get("Cache-Control"), "no-store")

        html_sources = {
            "/": (env.remote_snapshot / "index.html").read_text(encoding="utf-8"),
            "/pair": (env.remote_snapshot / "pair.html").read_text(encoding="utf-8"),
        }
        checked_refs: set[str] = set()
        for page, html in html_sources.items():
            refs = re.findall(r'(?:src|href)="([^"]+)"', html)
            for ref in refs:
                self.assertTrue(ref.startswith("/"), f"{page} has non-local reference: {ref}")
                if ref in checked_refs:
                    continue
                checked_refs.add(ref)
                ref_status, raw, ref_headers = await self._raw_static(ref)
                self.assertEqual(ref_status, 200, (page, ref))
                self.assertEqual(ref_headers.get("Cache-Control"), "no-store", ref)
                relative = ref.split("?", 1)[0].split("#", 1)[0].lstrip("/")
                source = env.remote_snapshot / relative
                self.assertTrue(source.is_file(), ref)
                self.assertEqual(raw, source.read_bytes(), ref)

        # Exercise representative served assets even if parallel UI changes omit refs.
        for relative in [
            "assets/api.js",
            "assets/domain.js",
            "assets/pairing.js",
            "assets/main.js",
            "assets/styles.css",
            "assets/icons/icon-192.png",
            "assets/fonts/noto_sans_hebrew_light.ttf",
        ]:
            source = env.remote_snapshot / relative
            if not source.is_file():
                continue
            status, raw, headers = await self._raw_static("/" + relative)
            self.assertEqual(status, 200, relative)
            self.assertEqual(raw, source.read_bytes(), relative)
            self.assertEqual(headers.get("Cache-Control"), "no-store", relative)

        (env.root / "secret.txt").write_text("TOP-SECRET-STATIC", encoding="utf-8")
        for path in ["/assets/..%2F..%2Fsecret.txt", "/assets/../secret.txt", "/secret.txt"]:
            status, raw, _ = await self._raw_static(path)
            self.assertEqual(status, 404, path)
            self.assertNotIn(b"TOP-SECRET-STATIC", raw)
        status, body, _, _ = await env.request("POST", "/assets/main.js", json_body={"x": 1})
        self.assertEqual(status, 405)
        self.assertEqual(body["error"]["code"], "method_not_allowed")

    # ------------------------------------------------------------------
    # Session bootstrap + real WebCrypto pairing + physical decision
    # ------------------------------------------------------------------
    async def test_session_bootstrap_real_webcrypto_pairing_and_physical_decision(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון"])
        actor = await env.add_tv_actor(tvs[0])
        result = await env.run_node("bootstrap")

        self.assertFalse(result["unauthSession"]["ok"])
        self.assertEqual(result["unauthSession"]["error"]["status"], 401)
        self.assertEqual(result["unauthSession"]["error"]["code"], "unauthenticated")
        self.assertFalse(result["csrfBeforePairing"])
        self.assertEqual(result["cookieBeforePairing"], "")
        self.assertEqual(result["missingCookieStatus"], 401)
        self.assertEqual(result["missingCookieCode"], "unauthenticated")
        self.assertEqual(result["tamperedCookie"]["status"], 401)
        self.assertEqual(result["tamperedCookie"]["code"], "session_expired")

        pairing = result["pairing"]
        ps = pairing["pairingSession"]
        self.assertEqual(ps["status"], 201)
        self.assertEqual(ps["requestedRole"], "room_owner")
        self.assertEqual(ps["roomName"], "סלון")
        self.assertEqual(ps["fixedUrl"], env.base + "/pair")
        self.assertNotIn("?", ps["fixedUrl"])
        self.assertTrue(ps["codeIsEightDigits"])
        self.assertEqual(ps["maxAttempts"], 5)

        pending = pairing["pending"]
        self.assertEqual(pending["kind"], "browser")
        self.assertEqual(pending["status"], "pending_physical_approval")
        self.assertTrue(pending["verificationMatchesTv"])
        self.assertTrue(pending["hasPollSecret"])
        self.assertFalse(pending["hasPublicKeyInResponse"])
        self.assertTrue(pending["webcryptoAvailable"])
        self.assertEqual(pairing["beforeApprovalPoll"]["status"], "pending_physical_approval")
        self.assertEqual(pairing["beforeApprovalPoll"]["setCookiesCount"], 0)

        tv_session = pairing["tvSession"]
        self.assertEqual(tv_session["status"], 200)
        self.assertEqual(tv_session["sessionStatus"], "open")
        self.assertEqual(len(tv_session["claims"]), 1)
        self.assertEqual(tv_session["claims"][0]["claimId"], pending["claimId"])
        self.assertEqual(tv_session["claims"][0]["verificationNumber"], pairing["pending"]["verificationNumber"])
        self.assertEqual(tv_session["claims"][0]["requestedRole"], "room_owner")

        self.assertEqual(pairing["wrongDecision"]["status"], 400)
        self.assertEqual(pairing["wrongDecision"]["code"], "invalid_request")
        self.assertEqual(pairing["decision"]["status"], 200)
        self.assertEqual(pairing["decision"]["statusField"], "approved")
        self.assertTrue(pairing["decision"]["grantId"])
        self.assertEqual(pairing["poll"]["status"], "approved")
        self.assertEqual(pairing["poll"]["kind"], "browser")
        self.assertTrue(pairing["poll"]["hasGrant"])
        self.assertEqual(len(pairing["poll"]["setCookies"]), 1)
        cookie_header = pairing["poll"]["setCookies"][0]
        self.assertRegex(
            cookie_header,
            r"^__Host-masach_session=[A-Za-z0-9_-]+; Secure; HttpOnly; SameSite=Strict; Path=/$",
        )
        for forbidden in ("Domain=", "Max-Age", "Expires"):
            self.assertNotIn(forbidden, cookie_header)
        self.assertEqual(pairing["replay"]["status"], "consumed")
        self.assertFalse(pairing["replay"]["hasGrant"])
        self.assertEqual(pairing["replay"]["setCookiesCount"], 0)

        self.assertEqual(result["session"]["protocolVersion"], "1.0")
        self.assertGreaterEqual(result["session"]["csrfLength"], 32)
        sess_meta = result["session"]["session"]
        self.assertTrue(sess_meta["renewalRequiresLocalApproval"])
        self.assertLess(
            parse_iso(sess_meta["createdAt"]),
            parse_iso(sess_meta["idleExpiresAt"]),
        )
        self.assertLess(
            parse_iso(sess_meta["createdAt"]),
            parse_iso(sess_meta["absoluteExpiresAt"]),
        )
        self.assertEqual(len(result["session"]["grants"]), 1)
        grant = result["session"]["grants"][0]
        self.assertEqual(grant["role"], "room_owner")
        self.assertEqual(grant["status"], "active")
        self.assertEqual(set(result["grantPermissions"]), ROLE_PERMISSIONS["room_owner"])
        self.assertEqual(len(result["devices"]["devices"]), 1)
        device = result["devices"]["devices"][0]
        self.assertEqual(device["id"], tvs[0]["device_id"])
        self.assertEqual(device["name"], "סלון")
        self.assertEqual(device["availability"], "online")
        self.assertEqual(result["roomList"][0]["id"], device["id"])
        self.assertEqual(result["roomList"][0]["name"], "סלון")
        for key in ("canUseRemoteControl", "canOpenApps", "canSendLink", "canViewUpdates", "canManageGrants", "canRevokeGrant", "canLoadApps"):
            self.assertTrue(result["domain"][key], key)
        self.assertEqual(result["domain"]["roomStatusKind"], "active")
        self.assertTrue(result["hasCsrfToken"])
        self.assertEqual(result["unauthorizedCalls"], 0)

        self.assertEqual(len(actor.pairing_pending), 1)
        pending_msg = actor.pairing_pending[0]
        self.assertEqual(pending_msg["type"], "pairing.pending")
        self.assertEqual(pending_msg["claim"]["claimId"], pending["claimId"])
        self.assertEqual(pending_msg["claim"]["requestedRole"], "room_owner")
        self.assertNotIn("pollSecret", json.dumps(pending_msg, ensure_ascii=False))
        claim_obj = pending_msg["claim"]
        self.assertNotIn("code", claim_obj)
        self.assertNotIn("pollSecret", claim_obj)

    # ------------------------------------------------------------------
    # Two rooms / adding a second grant to the same browser session
    # ------------------------------------------------------------------
    async def test_two_rooms_and_second_grant_same_browser_session(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון", "חדר שינה"])
        await env.add_tv_actor(tvs[0])
        await env.add_tv_actor(tvs[1])
        result = await env.run_node("two_rooms_add_grant")

        expected_ids = {tvs[0]["device_id"], tvs[1]["device_id"]}
        expected_names = {"סלון", "חדר שינה"}
        self.assertEqual(len(result["room1"]["session"]["grants"]), 1)
        self.assertEqual(len(result["room2"]["session"]["grants"]), 2)

        with self.subTest("same browser session exposes both room grants"):
            self.assertEqual(result["activeGrantCount"], 2)
            self.assertEqual(set(result["deviceIds"]), expected_ids)
            self.assertEqual(set(result["roomListIds"]), expected_ids)
            self.assertEqual(set(result["roomListNames"]), expected_names)
            self.assertEqual(
                {entry["deviceId"] for entry in result["domainSelection"]}, expected_ids,
            )
            self.assertEqual(len(result["room1"]["grantIds"]), 1)
            self.assertIn(result["room1"]["grantIds"][0], result["activeGrantIds"])
            self.assertEqual(len(set(result["activeGrantIds"])), 2)
            for entry in result["domainSelection"]:
                self.assertIn(entry["grantId"], result["activeGrantIds"])
                self.assertEqual(entry["role"], "room_owner")

        with self.subTest("second pairing rotates cookie and CSRF and invalidates old cookie"):
            self.assertTrue(result["cookieChanged"])
            self.assertTrue(result["csrfChanged"])
            self.assertNotEqual(result["room1"]["csrfToken"], result["room2"]["csrfToken"])
            old = result["oldCookieCheck"]
            self.assertEqual(old["status"], 401)
            self.assertEqual(old["code"], "session_expired")
            self.assertIsNone(old["grants"])
            old_csrf = result["oldCsrfMutation"]
            self.assertEqual(old_csrf["status"], 403)
            self.assertEqual(old_csrf["code"], "csrf_invalid")
            self.assertEqual(old_csrf["setCookiesCount"], 0)
            new_csrf = result["newCsrfMutation"]
            self.assertEqual(new_csrf["status"], 202)
            self.assertIsNone(new_csrf["code"])

    # ------------------------------------------------------------------
    # Roles + real remote domain permissions + guest semantics
    # ------------------------------------------------------------------
    async def test_role_restrictions_command_and_guest_link_semantics(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון"])
        await env.add_tv_actor(tvs[0])
        result = await env.run_node("roles")
        device_id = tvs[0]["device_id"]

        self.assertEqual(set(result["owner"]["permissions"]), ROLE_PERMISSIONS["room_owner"])
        self.assertEqual(set(result["family"]["permissions"]), ROLE_PERMISSIONS["family_remote"])
        self.assertEqual(set(result["guest"]["permissions"]), ROLE_PERMISSIONS["guest_share"])

        self.assertEqual(result["owner"]["profilePut"]["status"], 200)
        self.assertEqual(result["owner"]["profilePut"]["revision"], 1)
        self.assertTrue(result["owner"]["link"]["submit"]["ok"])
        self.assertEqual(result["owner"]["link"]["submit"]["value"]["status"], "accepted")
        self.assertEqual(result["owner"]["link"]["submit"]["value"]["action"], "openLink")
        self.assertTrue(result["owner"]["link"]["status"]["ok"])
        owner_status = result["owner"]["link"]["status"]["value"]
        self.assertEqual(owner_status["status"], "applied")
        self.assertEqual(owner_status["result"]["outcome"], "link_opened")
        self.assertEqual(owner_status["result"]["disposition"], "built_in_player_opening")
        self.assertFalse(owner_status["result"]["handedOff"])
        self.assertEqual(result["owner"]["link"]["outcome"], {"tone": "ok", "key": "link.applied.player"})

        family = result["family"]
        self.assertTrue(family["checks"]["canUseRemoteControl"])
        self.assertTrue(family["checks"]["canOpenApps"])
        self.assertFalse(family["checks"]["canSendLink"])
        self.assertFalse(family["checks"]["canViewUpdates"])
        self.assertFalse(family["checks"]["canManageGrants"])
        self.assertFalse(family["checks"]["canRevokeGrant"])
        self.assertTrue(family["checks"]["canLoadApps"])
        self.assertEqual([d["id"] for d in family["devices"]["devices"]], [device_id])
        self.assertEqual(family["profile"]["ok"], True)
        self.assertEqual(family["profile"]["code"], "family_remote")
        self.assertEqual(
            [app["packageId"] for app in family["profile"]["visibleApps"]],
            ["com.example.synthetic.player", "com.example.synthetic.settings"],
        )
        self.assertTrue(family["nav"]["submit"]["ok"])
        self.assertEqual(family["nav"]["submit"]["value"]["status"], "accepted")
        self.assertEqual(family["nav"]["status"]["ok"], True)
        self.assertEqual(family["nav"]["status"]["value"]["status"], "applied")
        self.assertEqual(family["nav"]["status"]["value"]["result"]["outcome"], "navigated")
        self.assertEqual(family["visibleApp"]["status"]["value"]["status"], "applied")
        self.assertFalse(family["hiddenAppSubmit"]["ok"])
        self.assertEqual(family["hiddenAppSubmit"]["error"]["status"], 409)
        self.assertEqual(family["hiddenAppSubmit"]["error"]["code"], "conflict")
        self.assertFalse(family["linkSubmit"]["ok"])
        self.assertEqual(family["linkSubmit"]["error"]["status"], 403)
        self.assertFalse(family["updatesGet"]["ok"])
        self.assertEqual(family["updatesGet"]["error"]["status"], 403)
        self.assertFalse(family["updatesCommand"]["ok"])
        self.assertEqual(family["updatesCommand"]["error"]["status"], 403)
        self.assertFalse(family["grantsGet"]["ok"])
        self.assertEqual(family["grantsGet"]["error"]["status"], 403)
        self.assertEqual(family["profilePut"]["status"], 403)

        guest = result["guest"]
        self.assertTrue(guest["checks"]["canSendLink"])
        self.assertFalse(guest["checks"]["canUseRemoteControl"])
        self.assertFalse(guest["checks"]["canOpenApps"])
        self.assertFalse(guest["checks"]["canViewUpdates"])
        self.assertFalse(guest["checks"]["canManageGrants"])
        self.assertFalse(guest["checks"]["canRevokeGrant"])
        self.assertFalse(guest["checks"]["canLoadApps"])
        self.assertEqual(guest["devices"]["devices"], [])
        self.assertEqual(len(guest["roomList"]), 1)
        self.assertEqual(guest["roomList"][0]["id"], device_id)
        self.assertEqual(guest["roomList"][0]["name"], "סלון")
        self.assertIsNone(guest["roomList"][0]["availability"])
        self.assertEqual(guest["roomList"][0]["access"]["role"], "guest_share")
        self.assertEqual(guest["checks"]["roomStatusKind"], "unavailable")
        for field in ("navSubmit", "appSubmit", "profileGet", "grantsGet", "updatesGet", "deviceGet"):
            self.assertFalse(guest[field]["ok"], field)
            self.assertEqual(guest[field]["error"]["status"], 403, field)
        self.assertTrue(guest["link"]["submit"]["ok"])
        self.assertEqual(guest["link"]["submit"]["value"]["status"], "accepted")
        self.assertEqual(guest["link"]["submit"]["value"]["action"], "openLink")

        with self.subTest("guest can read status of its own link command"):
            poll = guest["link"]["statusPoll"]
            self.assertTrue(
                poll["ok"],
                "GET /v1/devices/{id}/commands/{requestId} rejects guest_share "
                f"or session already consumed: {poll.get('error')}",
            )
            self.assertEqual(poll["value"]["status"], "applied")
            self.assertEqual(poll["value"]["result"]["outcome"], "link_opened")

        self.assertFalse(guest["sessionAfterConsume"]["ok"])
        self.assertEqual(guest["sessionAfterConsume"]["error"]["status"], 401)
        self.assertEqual(guest["sessionAfterConsume"]["error"]["code"], "session_expired")
        self.assertFalse(guest["secondLink"]["ok"])
        self.assertEqual(guest["secondLink"]["error"]["status"], 401)
        receipt_after = guest["receiptAfterConsume"]
        self.assertTrue(receipt_after["ok"], receipt_after)
        self.assertEqual(receipt_after["value"]["status"], "applied")
        self.assertEqual(receipt_after["value"]["result"]["outcome"], "link_opened")
        self.assertNotIn("synthetic-guest.mp4", json.dumps(receipt_after, ensure_ascii=False))

        # TV received owner/guest link frames with hub-derived approval modes and
        # authenticated top-level role/grantId identity (never inside params).
        link_frames = [
            f for f in env.actors[0].frames
            if f.get("type") == "command" and f.get("action") == "openLink"
        ]
        self.assertEqual(len(link_frames), 2)
        owner_frame = next(f for f in link_frames if f["requestId"] == result["owner"]["link"]["requestId"])
        guest_frame = next(f for f in link_frames if f["requestId"] == result["guest"]["link"]["requestId"])
        owner_grant_id = result["pairings"]["owner"]["grants"][0]["grantId"]
        guest_grant_id = result["pairings"]["guest"]["grants"][0]["grantId"]
        self.assertEqual(owner_frame["params"]["approvalMode"], "none")
        self.assertEqual(owner_frame["role"], "room_owner")
        self.assertEqual(owner_frame["grantId"], owner_grant_id)
        self.assertEqual(guest_frame["params"]["approvalMode"], "tv_physical_per_item")
        self.assertEqual(guest_frame["role"], "guest_share")
        self.assertEqual(guest_frame["grantId"], guest_grant_id)
        for frame in (owner_frame, guest_frame):
            self.assertNotIn("role", frame["params"])
            self.assertNotIn("grantId", frame["params"])

    # ------------------------------------------------------------------
    # Commands + updates status end to end
    # ------------------------------------------------------------------
    async def test_command_and_update_status_end_to_end(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון"])
        actor = await env.add_tv_actor(tvs[0])
        result = await env.run_node("commands_updates")

        nav = result["nav"]
        receipt = nav["submit"]
        self.assertTrue(receipt["requestId"].startswith("cmd_"))
        self.assertEqual(receipt["action"], "nav.right")
        self.assertEqual(receipt["status"], "accepted")
        self.assertFalse(receipt["duplicate"])
        self.assertTrue(nav["status"]["ok"])
        nav_status = nav["status"]["value"]
        self.assertEqual(nav_status["status"], "applied")
        self.assertEqual(nav_status["result"]["outcome"], "navigated")
        self.assertEqual(nav["outcome"], {"tone": "ok", "key": "cmd.applied"})
        self.assertTrue(nav["duplicate"]["duplicate"])
        self.assertEqual(nav["duplicate"]["acceptedAt"], receipt["acceptedAt"])
        self.assertEqual(nav["duplicate"]["expiresAt"], receipt["expiresAt"])
        self.assertFalse(nav["mismatch"]["ok"])
        self.assertEqual(nav["mismatch"]["error"]["status"], 409)
        self.assertEqual(nav["mismatch"]["error"]["code"], "request_id_reused")
        nav_frames = [
            f for f in actor.frames
            if f.get("type") == "command" and f.get("requestId") == nav["requestId"]
        ]
        self.assertEqual(len(nav_frames), 1)

        rejected = result["rejected"]
        self.assertTrue(rejected["status"]["ok"])
        rej_status = rejected["status"]["value"]
        self.assertEqual(rej_status["status"], "rejected")
        self.assertIsNone(rej_status["result"])
        self.assertEqual(rej_status["rejection"], {"code": "not_foreground", "retryable": True})
        self.assertEqual(rejected["outcome"], {
            "tone": "error", "key": "rejection.not_foreground", "code": "not_foreground",
        })

        hold = result["holdCancel"]
        self.assertTrue(hold["submit"]["requestId"].startswith("req_hold_"))
        self.assertTrue(hold["status"]["ok"])
        self.assertEqual(hold["status"]["value"]["status"], "cancelled")
        self.assertIsNone(hold["status"]["value"]["result"])
        self.assertIsNone(hold["status"]["value"]["rejection"])
        self.assertTrue(hold["homeRestored"])
        self.assertEqual(hold["outcome"], {"tone": "warn", "key": "cmd.cancelled"})
        cancel_frames = [
            f for f in actor.frames
            if f.get("type") == "command.cancel" and f.get("requestId") == hold["requestId"]
        ]
        self.assertEqual(len(cancel_frames), 1)
        self.assertEqual(cancel_frames[0]["reason"], "local_approval_modal")

        updates = result["updates"]
        self.assertTrue(updates["stateWait"]["ok"])
        state_resp = updates["stateWait"]["value"]
        self.assertEqual(state_resp["availability"], "online")
        self.assertFalse(state_resp["stale"])
        self.assertEqual(state_resp["state"]["schemaVersion"], 1)
        self.assertEqual(updates["view"]["live"], True)
        self.assertEqual(updates["view"]["stale"], False)
        self.assertEqual(updates["view"]["verificationVerified"], True)
        self.assertEqual(updates["view"]["verificationKey"], "updates.verification.verified")
        self.assertEqual(updates["view"]["installVerified"], True)
        self.assertEqual(updates["view"]["installStatusKey"], "updates.installStatus.verified")
        self.assertEqual(updates["view"]["downloadReady"], False)

        check = updates["check"]
        self.assertTrue(check["submit"]["action"] == "check")
        self.assertEqual(check["submit"]["status"], "accepted")
        self.assertTrue(check["status"]["ok"])
        self.assertEqual(check["status"]["value"]["status"], "acknowledged")
        self.assertIsNone(check["status"]["value"]["rejectionCode"])
        self.assertEqual(check["outcome"], {"tone": "ok", "key": "updates.commandAcknowledged"})
        set_mode = updates["setMode"]
        self.assertEqual(set_mode["submit"]["action"], "setMode")
        self.assertEqual(set_mode["submit"]["status"], "accepted")
        self.assertTrue(set_mode["status"]["ok"])
        self.assertEqual(set_mode["status"]["value"]["status"], "rejected")
        self.assertEqual(set_mode["status"]["value"]["rejectionCode"], "mode_invalid")
        self.assertEqual(set_mode["outcome"], {"tone": "error", "key": "updates.rejection.mode_invalid"})
        self.assertEqual(updates["install"]["status"], 400)
        self.assertEqual(updates["install"]["code"], "invalid_request")
        self.assertFalse(updates["install"]["statusLookup"]["ok"])
        self.assertEqual(updates["install"]["statusLookup"]["error"]["status"], 404)

        update_frames = [
            f for f in actor.frames if f.get("type") == "update.command"
        ]
        self.assertEqual([(f["action"], f["params"]) for f in update_frames], [
            ("check", {}),
            ("setMode", {"mode": "check_notify"}),
        ])

    # ------------------------------------------------------------------
    # Switching / logout / grant and device revocation
    # ------------------------------------------------------------------
    async def test_switching_logout_and_revocation_semantics(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון", "חדר שינה"])
        actor1 = await env.add_tv_actor(tvs[0])
        actor2 = await env.add_tv_actor(tvs[1])
        result = await env.run_node("logout_revoke")

        sw = result["switching"]
        self.assertEqual([d["id"] for d in sw["owner1"]["devices"]["devices"]], [tvs[0]["device_id"]])
        self.assertEqual([d["id"] for d in sw["owner2"]["devices"]["devices"]], [tvs[1]["device_id"]])
        self.assertEqual([r["name"] for r in sw["owner1"]["roomList"]], ["סלון"])
        self.assertEqual([r["name"] for r in sw["owner2"]["roomList"]], ["חדר שינה"])
        self.assertEqual(sw["owner1"]["selection"][0]["grantId"], sw["owner1"]["devices"]["devices"][0]["access"]["grantId"])
        self.assertEqual(sw["owner2"]["selection"][0]["grantId"], sw["owner2"]["devices"]["devices"][0]["access"]["grantId"])
        self.assertTrue(sw["owner1"]["nav"]["submit"]["ok"])
        self.assertTrue(sw["owner2"]["nav"]["submit"]["ok"])
        self.assertEqual(sw["owner1"]["nav"]["status"]["value"]["status"], "applied")
        self.assertEqual(sw["owner2"]["nav"]["status"]["value"]["status"], "applied")
        actor1_reqs = {f.get("requestId") for f in actor1.frames if f.get("type") == "command"}
        actor2_reqs = {f.get("requestId") for f in actor2.frames if f.get("type") == "command"}
        self.assertIn(sw["owner1"]["nav"]["requestId"], actor1_reqs)
        self.assertNotIn(sw["owner1"]["nav"]["requestId"], actor2_reqs)
        self.assertIn(sw["owner2"]["nav"]["requestId"], actor2_reqs)
        self.assertNotIn(sw["owner2"]["nav"]["requestId"], actor1_reqs)

        logout = result["owner2Logout"]
        owner_logout = logout["logout"]
        self.assertTrue(owner_logout["result"]["ok"])
        self.assertEqual(owner_logout["result"]["value"], {
            "protocolVersion": "1.0", "status": "logged_out",
        })
        self.assertEqual(owner_logout["status"], 200)
        self.assertTrue(owner_logout["sentCookie"])
        self.assertEqual(owner_logout["originHeader"], env.base)
        self.assertEqual(len(owner_logout["setCookies"]), 1)
        clear_cookie = owner_logout["setCookies"][0]
        self.assertRegex(
            clear_cookie,
            r"^__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0$",
        )
        self.assertNotIn("Domain=", clear_cookie)
        self.assertFalse(owner_logout["hasCsrfAfter"])
        self.assertEqual(owner_logout["cookieHeaderAfter"], "")
        self.assertEqual(logout["cookieAfter"]["status"], 401)
        self.assertEqual(logout["cookieAfter"]["code"], "session_expired")
        self.assertEqual(logout["grantAfterLogout"]["status"], "active")

        family_revoke = result["owner1RevokesFamily"]
        statuses = {g["grantId"]: g for g in family_revoke["listBefore"]}
        self.assertEqual(statuses[family_revoke["grantId"]]["role"], "family_remote")
        self.assertTrue(family_revoke["idempotent"])
        self.assertEqual(family_revoke["revoke"]["value"]["status"], "revoked")
        self.assertEqual(family_revoke["repeat"]["value"]["revokedAt"], family_revoke["revoke"]["value"]["revokedAt"])
        self.assertFalse(family_revoke["familySessionAfter"]["ok"])
        self.assertEqual(family_revoke["familySessionAfter"]["error"]["status"], 401)
        self.assertEqual(family_revoke["familySessionAfter"]["error"]["code"], "session_expired")
        self.assertEqual(family_revoke["familyCookieAfter"]["status"], 401)
        self.assertFalse(family_revoke["familyCommandAfter"]["ok"])
        self.assertEqual(family_revoke["familyCommandAfter"]["error"]["status"], 401)
        self.assertTrue(family_revoke["ownerStillValid"])

        explicit = result["explicitLogout"]
        self.assertFalse(explicit["family2CanRevoke"])
        self.assertFalse(explicit["guest1CanRevoke"])
        self.assertTrue(explicit["owner"]["result"]["ok"])
        for role in ("family", "guest"):
            with self.subTest(f"{role} explicit logout invalidates server session"):
                logout_state = explicit[role]
                self.assertTrue(logout_state["result"]["ok"], role)
                self.assertEqual(
                    logout_state["result"]["value"],
                    {"protocolVersion": "1.0", "status": "logged_out"},
                )
                self.assertEqual(logout_state["status"], 200)
                self.assertEqual(len(logout_state["setCookies"]), 1)
                self.assertRegex(
                    logout_state["setCookies"][0],
                    r"^__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0$",
                )
                self.assertFalse(logout_state["hasCsrfAfter"])
                self.assertEqual(logout_state["cookieHeaderAfter"], "")
                cookie_after = explicit[f"{role}CookieAfter"]
                self.assertEqual(cookie_after["status"], 401)
                self.assertEqual(cookie_after["code"], "session_expired")

        # Console/TV mTLS device revocation closes the live room WSS and ends its sessions.
        family3_cookie = result["cookies"]["family3"]
        status, revoked = await env.console(
            "POST", f"/v1/console/devices/{tvs[1]['device_id']}/revoke",
        )
        self.assertEqual(status, 200)
        self.assertEqual(revoked["status"], "revoked")
        status, revoked2 = await env.console(
            "POST", f"/v1/console/devices/{tvs[1]['device_id']}/revoke",
        )
        self.assertEqual(status, 200)
        self.assertEqual(revoked2["revokedAt"], revoked["revokedAt"])
        for _ in range(80):
            if actor2.revoked_messages and actor2.close_code is not None:
                break
            await asyncio.sleep(0.02)
        self.assertTrue(actor2.revoked_messages, "revoked WSS message not received")
        self.assertEqual(actor2.revoked_messages[0]["type"], "revoked")
        self.assertEqual(actor2.revoked_messages[0]["scope"], "device")
        self.assertEqual(actor2.revoked_messages[0]["reason"], "console_revoked")
        self.assertEqual(actor2.close_code, 4403)
        self.assertFalse(actor1.ws.closed)
        status, err, _, _ = await env.request(
            "GET", "/v1/session", cookie=cookie_token(family3_cookie),
        )
        self.assertEqual(status, 401)
        self.assertEqual(err["error"]["code"], "session_expired")
        status, err, _, _ = await env.request(
            "GET", f"/v1/devices/{tvs[1]['device_id']}/grants", ssl_ctx=tvs[1]["ssl"],
        )
        self.assertEqual(status, 403)
        self.assertEqual(err["error"]["code"], "forbidden")

    # ------------------------------------------------------------------
    # Multi-room authenticated continuity, per-room roles, revoke and logout
    # ------------------------------------------------------------------
    async def test_multiroom_continuity_roles_revoke_logout_and_guest_receipt(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון", "חדר שינה", "מטבח"])
        result = await env.run_node("multiroom_continuity")
        d1, d2, d3 = (tv["device_id"] for tv in tvs)

        self.assertTrue(result["cookieChanged"])
        self.assertTrue(result["csrfChanged"])
        self.assertEqual(len(result["room2Grants"]), 2)
        by_device = {g["deviceId"]: g for g in result["room2Grants"]}
        self.assertEqual(by_device[d1]["role"], "room_owner")
        self.assertEqual(by_device[d2]["role"], "family_remote")
        self.assertNotEqual(by_device[d1]["grantId"], by_device[d2]["grantId"])
        self.assertTrue(all(g["status"] == "active" for g in result["room2Grants"]))

        self.assertEqual(result["profileViews"], {"room1": "owner", "room2": "family_remote"})
        self.assertFalse(result["familyGrants"]["ok"])
        self.assertEqual(result["familyGrants"]["error"]["status"], 403)
        self.assertGreaterEqual(result["ownerGrantsStatus"], 2)
        self.assertFalse(result["crossRoomRevoke"]["ok"])
        self.assertEqual(result["crossRoomRevoke"]["error"]["status"], 403)

        self.assertFalse(result["wrongBrowserPoll"]["ok"])
        self.assertEqual(result["wrongBrowserPoll"]["error"]["status"], 403)
        self.assertEqual(result["wrongBrowserPoll"]["error"]["code"], "forbidden")
        self.assertEqual(result["sessionAAfterWrongGrantCount"], 2)
        self.assertEqual(result["sessionBAfterWrongGrantCount"], 1)
        self.assertEqual(result["correctPoll"]["claimStatus"], "approved")
        self.assertEqual(result["correctPoll"]["grantRole"], "guest_share")
        self.assertEqual(result["correctPoll"]["grantDeviceId"], d3)
        old_rotate = result["oldCookieAfterRotate"]
        self.assertEqual(old_rotate["status"], 401)
        self.assertEqual(old_rotate["code"], "session_expired")
        self.assertEqual(result["sessionA3"]["grantCount"], 3)
        self.assertGreaterEqual(result["sessionA3"]["csrfLength"], 32)
        self.assertEqual(result["replayStatus"], "consumed")

        self.assertFalse(result["mergeAttempt"]["ok"])
        self.assertEqual(result["mergeAttempt"]["error"]["status"], 409)
        self.assertEqual(result["mergeAttempt"]["error"]["code"], "pairing_conflict")
        self.assertEqual(result["sessionAAfterMergeAttemptGrantCount"], 3)
        self.assertEqual(result["independentPoll"]["claimStatus"], "approved")
        self.assertEqual(result["independentPoll"]["grantDeviceId"], d3)
        self.assertEqual(result["independentSessionGrantCount"], 1)

        self.assertEqual(result["tv2Revoke"]["status"], 200)
        self.assertEqual(result["tv2Revoke"]["valueStatus"], "revoked")
        self.assertEqual(
            set(result["sessionAfterRoom2Revoke"]["grantDeviceIds"]), {d1, d3},
        )
        self.assertEqual(result["devicesAfterRoom2Revoke"], [d1])
        self.assertTrue(result["logout"]["ok"])
        self.assertEqual(result["logout"]["status"], "logged_out")
        self.assertEqual(result["logout"]["setCookies"], [
            "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"
        ])
        self.assertFalse(result["logout"]["hasCsrfAfter"])
        self.assertEqual(result["logout"]["cookieHeaderAfter"], "")
        after_logout = result["cookieAfterLogout"]
        self.assertEqual(after_logout["status"], 401)
        self.assertEqual(after_logout["code"], "session_expired")
        self.assertEqual(result["room1GrantAfterLogout"]["status"], "active")
        self.assertTrue(result["sessionBStillValid"])

    # ------------------------------------------------------------------
    # Actual Android CommandWireParser expectations
    # ------------------------------------------------------------------
    async def test_emitted_wss_frames_parse_with_actual_android_command_wire_parser(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון"])
        actor = await env.add_tv_actor(tvs[0])
        await env.run_node("commands_updates")
        frames: list[tuple[str, str]] = []
        kinds: set[str] = set()
        raw_by_label: dict[str, str] = {}
        for idx, (frame_type, raw) in enumerate(actor.raw_frames):
            if frame_type not in ("command", "command.cancel", "update.command"):
                continue
            kinds.add(frame_type)
            label = f"frame_{idx}_{frame_type}"
            frames.append((label, raw))
            raw_by_label[label] = raw
        self.assertEqual(kinds, {"command", "command.cancel", "update.command"})
        self.assertTrue(frames)
        parsed = run_android_parse(frames)
        failures = {label: data for label, data in parsed.items() if not data["ok"]}
        sample_label = next(iter(failures), None)
        sample = raw_by_label.get(sample_label, "")
        self.assertEqual(
            failures, {},
            "Actual Android CommandWireParser rejected hub-emitted WSS frames "
            f"{failures}. Sample frame: {sample}",
        )

    # ------------------------------------------------------------------
    # Mixed roles on one TV connection + actual Android CommandGate
    # ------------------------------------------------------------------
    async def test_mixed_role_commands_on_one_connection_with_android_gate(self) -> None:
        env = await self.start_env()
        tvs = await self.add_tvs(["סלון"])
        actor = await env.add_tv_actor(tvs[0])
        result = await env.run_node("wss_parser_mixed")
        self.assertEqual(result["profilePutStatus"], 200)
        submitted = {entry["requestId"]: entry for entry in result["submitted"]}
        raw_commands: list[tuple[str, str, str, dict]] = []
        for idx, (frame_type, raw) in enumerate(actor.raw_frames):
            if frame_type not in ("command", "update.command"):
                continue
            data = json.loads(raw)
            entry = submitted.get(data.get("requestId"))
            if not entry:
                continue
            label = f"frame_{idx}_{frame_type}"
            raw_commands.append((label, entry["originRole"], raw, data))
        self.assertEqual(len(raw_commands), 7)
        grant_id_by_role = {
            "room_owner": result["sessions"]["owner"]["grants"][0]["grantId"],
            "family_remote": result["sessions"]["family"]["grants"][0]["grantId"],
            "guest_share": result["sessions"]["guest"]["grants"][0]["grantId"],
        }
        for label, origin_role, _raw, data in raw_commands:
            self.assertEqual(data.get("role"), origin_role, (label, "authenticated top-level role"))
            self.assertEqual(
                data.get("grantId"), grant_id_by_role[origin_role],
                (label, "authenticated top-level grantId"),
            )
            params = data.get("params")
            self.assertIsInstance(params, dict, label)
            for forbidden in ("role", "grantId", "requesterRole"):
                self.assertNotIn(forbidden, params, (label, forbidden))
        diagnostic = [(label, origin_role, raw) for label, origin_role, raw, _data in raw_commands]

        def label_for(request_id: str) -> str:
            return next(label for label, _, _, data in raw_commands if data["requestId"] == request_id)

        owner_gate = run_android_mixed(
            diagnostic,
            role_wire="room_owner",
            connection_id=actor.connection_id or "",
            instance_id=tvs[0]["instance_id"],
            approved_packages={"com.example.synthetic.player", "com.example.synthetic.settings"},
        )
        guest_gate = run_android_mixed(
            diagnostic,
            role_wire="guest_share",
            connection_id=actor.connection_id or "",
            instance_id=tvs[0]["instance_id"],
            approved_packages={"com.example.synthetic.player", "com.example.synthetic.settings"},
        )

        owner_label = label_for(result["results"]["ownerNav"]["requestId"])
        family_label = label_for(result["results"]["familyNav"]["requestId"])
        owner_app_label = label_for(result["results"]["ownerApp"]["requestId"])
        family_app_label = label_for(result["results"]["familyApp"]["requestId"])
        owner_link_label = label_for(result["results"]["ownerLink"]["requestId"])
        update_label = label_for(result["results"]["updateCheck"]["requestId"])
        guest_link_label = label_for(result["results"]["guestLink"]["requestId"])

        guest_frame = next(data for label, _, _, data in raw_commands if label == guest_link_label)
        for gate_name, gate in (("room_owner_gate", owner_gate), ("guest_fixed_role_gate", guest_gate)):
            decisions = gate["decisions"]
            with self.subTest(gate=gate_name, case="mixed authenticated roles accepted"):
                for label, expected_outcome in [
                    (owner_label, "navigated"),
                    (family_label, "navigated"),
                    (owner_app_label, "app_launched"),
                    (family_app_label, "app_launched"),
                ]:
                    self.assertEqual(decisions[label]["decision"], "COMMAND", (gate_name, label))
                    self.assertEqual(decisions[label]["fields"]["status"], "applied", (gate_name, label))
                    self.assertEqual(decisions[label]["fields"]["outcome"], expected_outcome, (gate_name, label))
                self.assertEqual(decisions[owner_link_label]["decision"], "COMMAND", gate_name)
                self.assertEqual(decisions[owner_link_label]["fields"]["status"], "applied", gate_name)
                self.assertEqual(
                    decisions[owner_link_label]["fields"]["disposition"],
                    "built_in_player_opening", gate_name,
                )
                self.assertEqual(decisions[update_label]["decision"], "UPDATE", gate_name)
                self.assertEqual(decisions[update_label]["fields"]["status"], "applied", gate_name)
            with self.subTest(gate=gate_name, case="guest physical link opens approval modal"):
                self.assertEqual(
                    decisions[guest_link_label]["decision"], "AWAITING",
                    f"{gate_name}: {decisions[guest_link_label]} keys={sorted(guest_frame.keys())}",
                )


if __name__ == "__main__":
    unittest.main(verbosity=2)
