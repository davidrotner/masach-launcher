from __future__ import annotations

import asyncio
import json
import unittest

from hub.config import Timing
from hub.tests.support import (
    HubEnv,
    default_capabilities,
    home_state,
    profile_result_payload,
    put_profile_acked,
)


def profile_body(order, hidden, *, room_name="סלון", wallpaper="default",
                 motion=False, nickname="", selection="selected"):
    return {
        "schemaVersion": 1,
        "selectionMode": selection,
        "order": order,
        "hidden": hidden,
        "wallpaperId": wallpaper,
        "motionEnabled": motion,
        "nickname": nickname,
        "roomName": room_name,
    }


async def copy_preview_request(env, who, target_id, source_id, fields):
    return await env.request(
        "POST", f"/v1/devices/{target_id}/profile/copy-preview",
        cookie=who["cookie"], origin=env.config.public_origin, csrf=who["csrf"],
        json_body={
            "protocolVersion": "1.0",
            "sourceDeviceId": source_id,
            "fields": fields,
        },
    )


async def copy_commit_request(env, who, target_id, body, if_match=None):
    headers = {}
    if if_match is not None:
        headers["If-Match"] = if_match
    return await env.request(
        "POST", f"/v1/devices/{target_id}/profile/copy",
        cookie=who["cookie"], origin=env.config.public_origin, csrf=who["csrf"],
        headers=headers, json_body=body,
    )


def durable_profile_caps():
    caps = default_capabilities()
    caps["profile"] = {"etag": True, "revision": True, "atomicCommit": True}
    return caps


async def wait_profile_revision(env, who, device_id, expected, timeout=2.0):
    deadline = asyncio.get_running_loop().time() + timeout
    last = None
    while asyncio.get_running_loop().time() < deadline:
        status, doc, _, _ = await env.request(
            "GET", f"/v1/devices/{device_id}/profile", cookie=who["cookie"]
        )
        if status == 200:
            last = doc.get("revision")
            if last == expected:
                return doc
        await asyncio.sleep(0.02)
    raise AssertionError(f"profile revision did not reach {expected}, last={last}")


async def assert_no_ws_frame(ws, timeout=0.15):
    try:
        msg = await ws.receive_json(timeout=timeout)
    except asyncio.TimeoutError:
        return
    raise AssertionError(f"unexpected websocket frame: {msg}")


class ProfileAtomicCommitTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(profile_commit_expiry_ms=120))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.caps = durable_profile_caps()
        self.ws = await self.env.open_tv_ws(self.tv, capabilities=self.caps)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_no_false_success_timeout_rejection_and_invalid_ack(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        # Timeout: commit is delivered, TV never acks -> 503 and no mutation,
        # but the exact pending operation remains bounded and blocks a new edit.
        task = asyncio.create_task(env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:0:owner"'},
            json_body=profile_body(["com.example.synthetic.player"], []),
        ))
        commit = await self.ws.receive_json(timeout=2)
        self.assertEqual(commit["type"], "profile.commit")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/ProfileCommitMessage", commit), [])
        status, err, _, _ = await asyncio.wait_for(task, timeout=2)
        self.assertEqual(status, 503)
        self.assertEqual(err["error"]["code"], "device_unavailable")
        status, doc, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(doc["revision"], 0)
        self.assertEqual(doc["order"], [])
        pending = env.server.hub.store.fetchone(
            "SELECT * FROM pending_profile_commits WHERE device_id=?", (dev,)
        )
        self.assertIsNotNone(pending)
        self.assertEqual(pending["request_id"], commit["requestId"])
        self.assertEqual(pending["operation"], "write")
        self.assertEqual(pending["room_id"], self.tv["room_id"])
        self.assertEqual(pending["expected_revision"], 0)
        self.assertEqual(pending["expected_etag"], '"masach-profile-v1:0:owner"')
        # No second edit may overwrite or replace the unresolved pending operation.
        status, err, _, _ = await env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:0:owner"'},
            json_body=profile_body(["com.example.synthetic.gallery"], []),
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "conflict")

        # Reconnect with authoritative state at expected revision 0: TV says
        # the pending edit was never applied, so hub discards it without replay.
        await self.ws.close()
        await asyncio.sleep(0.03)
        self.ws = await env.open_tv_ws(
            self.tv, capabilities=self.caps, profile_revision=0, state_revision=1
        )
        await asyncio.sleep(0.05)
        self.assertIsNone(env.server.hub.store.fetchone(
            "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
        ))
        await assert_no_ws_frame(self.ws)

        # Normal acked commit works after pending was safely discarded.
        task2 = asyncio.create_task(env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:0:owner"'},
            json_body=profile_body(["com.example.synthetic.player"], []),
        ))
        commit2 = await self.ws.receive_json(timeout=2)
        self.assertEqual(commit2["type"], "profile.commit")
        self.assertNotEqual(commit2["requestId"], commit["requestId"])
        await asyncio.sleep(0.03)
        self.assertFalse(task2.done(), "hub must not answer before TV profile.result")
        await self.ws.send_str(json.dumps(profile_result_payload(
            self.tv, commit2["requestId"], status="applied", revision=1,
            etag='"masach-profile-v1:1:owner"',
        )))
        status, result, headers, _ = await asyncio.wait_for(task2, timeout=2)
        self.assertEqual(status, 200, result)
        self.assertEqual(result["applied"], True)
        self.assertEqual(result["revision"], 1)
        self.assertEqual(headers.get("ETag"), '"masach-profile-v1:1:owner"')
        self.assertIsNone(env.server.hub.store.fetchone(
            "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
        ))

        # TV reports state at revision 1 for the next attempt.
        await self.ws.send_str(json.dumps(home_state(
            dev, self.tv["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)

        # TV rejection (local lock) -> 409 profile_locked, no mutation, pending cleared.
        task3 = asyncio.create_task(env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:1:owner"'},
            json_body=profile_body(["com.example.synthetic.settings"], []),
        ))
        commit3 = await self.ws.receive_json(timeout=2)
        self.assertEqual(commit3["type"], "profile.commit")
        await self.ws.send_str(json.dumps(profile_result_payload(
            self.tv, commit3["requestId"], status="rejected", revision=1,
            etag='"masach-profile-v1:1:owner"',
            rejection={"code": "profile_locked", "retryable": True},
        )))
        status, err, _, _ = await asyncio.wait_for(task3, timeout=2)
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "profile_locked")
        self.assertIsNone(env.server.hub.store.fetchone(
            "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
        ))

        # Invalid applied ack (wrong next ETag) fails closed with no persist and
        # keeps pending until TTL/reconnect reconciliation.
        task4 = asyncio.create_task(env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:1:owner"'},
            json_body=profile_body(["com.example.synthetic.settings"], []),
        ))
        commit4 = await self.ws.receive_json(timeout=2)
        self.assertEqual(commit4["type"], "profile.commit")
        await self.ws.send_str(json.dumps(profile_result_payload(
            self.tv, commit4["requestId"], status="applied", revision=2,
            etag='"masach-profile-v1:9:owner"',
        )))
        status, err, _, _ = await asyncio.wait_for(task4, timeout=2)
        self.assertEqual(status, 503)
        self.assertEqual(err["error"]["code"], "device_unavailable")
        status, doc, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(doc["revision"], 1)
        self.assertEqual(doc["order"], ["com.example.synthetic.player"])
        self.assertIsNotNone(env.server.hub.store.fetchone(
            "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
        ))
        # New connection state says revision is still 1 (invalid ack did not
        # apply): pending is discarded, old profile remains authoritative.
        await self.ws.close()
        await asyncio.sleep(0.03)
        self.ws = await env.open_tv_ws(
            self.tv, capabilities=self.caps, profile_revision=1, state_revision=3
        )
        await asyncio.sleep(0.05)
        self.assertIsNone(env.server.hub.store.fetchone(
            "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
        ))
        status, doc, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(doc["revision"], 1)
        self.assertEqual(doc["order"], ["com.example.synthetic.player"])
        await assert_no_ws_frame(self.ws)


class ProfileRecoveryTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv(timing=Timing(profile_commit_expiry_ms=120))
        await self.env.start()
        env = self.env
        self.tv1 = await env.enroll_tv("סלון", "instance_recovery_0001")
        self.tv2 = await env.enroll_tv("חדר שינה", "instance_recovery_0002")
        first = await env.pair_browser(self.tv1, "room_owner")
        self.owner = await env.pair_browser(
            self.tv2, "room_owner", existing_cookie=first["cookie"]
        )
        self.caps = durable_profile_caps()
        self.ws1 = await env.open_tv_ws(self.tv1, capabilities=self.caps)
        self.ws2 = await env.open_tv_ws(self.tv2, capabilities=self.caps)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    def pending_row(self, device_id):
        return self.env.server.hub.store.fetchone(
            "SELECT * FROM pending_profile_commits WHERE device_id=?", (device_id,)
        )

    async def start_dropped_put(self, tv, ws, body, *, room_etag='"masach-profile-v1:0:owner"'):
        dev = tv["device_id"]
        task = asyncio.create_task(self.env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=self.env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": room_etag},
            json_body=body,
        ))
        commit = await ws.receive_json(timeout=2)
        self.assertEqual(commit["type"], "profile.commit")
        await ws.close()
        status, err, _, _ = await asyncio.wait_for(task, timeout=2)
        self.assertEqual(status, 503)
        self.assertEqual(err["error"]["code"], "device_unavailable")
        return commit

    async def test_dropped_ack_replay_requires_explicit_duplicate_receipt_and_recovers(self) -> None:
        env = self.env
        tv = self.tv1
        dev = tv["device_id"]
        body = profile_body(
            ["com.example.synthetic.player", "com.example.synthetic.settings"],
            ["com.example.synthetic.player"],
            nickname="ערך חדש",
        )
        commit1 = await self.start_dropped_put(tv, self.ws1, body)
        status, before, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(before["revision"], 0)
        self.assertEqual(before["order"], [])
        pending = self.pending_row(dev)
        self.assertIsNotNone(pending)
        self.assertEqual(pending["request_id"], commit1["requestId"])
        self.assertEqual(json.loads(pending["profile_json"]), body)
        for forbidden in ("session", "token", "password", "pairing", "keys", "history"):
            self.assertNotIn(forbidden, pending["profile_json"])
            self.assertNotIn(forbidden, pending["operation_json"])

        # TV reconnects with durable local revision 1 (applied before ack drop).
        self.ws1 = await env.open_tv_ws(
            tv, capabilities=self.caps, profile_revision=1, state_revision=1
        )
        replay = await self.ws1.receive_json(timeout=2)
        self.assertEqual(replay["type"], "profile.commit")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/ProfileCommitMessage", replay), [])
        self.assertEqual(replay["requestId"], commit1["requestId"])
        self.assertEqual(replay["expectedRevision"], 0)
        self.assertEqual(replay["expectedEtag"], '"masach-profile-v1:0:owner"')
        self.assertEqual(replay["profile"], body)
        self.assertNotEqual(replay["connectionId"], commit1["connectionId"])
        self.assertNotEqual(replay["issuedAt"], commit1["issuedAt"])

        # State revision alone must never be treated as success.
        await asyncio.sleep(0.05)
        status, still_old, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(still_old["revision"], 0)
        self.assertEqual(still_old["order"], [])
        self.assertIsNotNone(self.pending_row(dev))

        # duplicate:false is not a durable applied receipt and fails closed.
        await self.ws1.send_str(json.dumps(profile_result_payload(
            tv, replay["requestId"], status="applied", revision=1,
            etag='"masach-profile-v1:1:owner"', duplicate=False,
        )))
        await asyncio.sleep(0.05)
        status, still_old, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(still_old["revision"], 0)
        self.assertIsNotNone(self.pending_row(dev))

        # A fresh state message triggers the exact same replay again; only an
        # explicit duplicate:true applied receipt matching identity persists.
        await self.ws1.send_str(json.dumps(home_state(
            dev, tv["instance_id"], revision=2, profile_revision=1
        )))
        replay2 = await self.ws1.receive_json(timeout=2)
        self.assertEqual(replay2["type"], "profile.commit")
        self.assertEqual(replay2["requestId"], commit1["requestId"])
        self.assertEqual(replay2["profile"], body)
        await self.ws1.send_str(json.dumps(profile_result_payload(
            tv, replay2["requestId"], status="applied", revision=1,
            etag='"masach-profile-v1:1:owner"', duplicate=True,
        )))
        recovered = await wait_profile_revision(env, self.owner, dev, 1)
        self.assertEqual(recovered["order"], body["order"])
        self.assertEqual(recovered["hidden"], body["hidden"])
        self.assertEqual(recovered["nickname"], body["nickname"])
        self.assertEqual(recovered["roomName"], body["roomName"])
        self.assertIsNone(self.pending_row(dev))
        self.assertEqual(env.server.hub._room_profile(tv["room_id"])["revision"], 1)

        # Next normal edit proceeds with a fresh requestId and revision check.
        body2 = profile_body(
            ["com.example.synthetic.gallery"], [], nickname="עריכה הבאה"
        )
        task2 = asyncio.create_task(env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:1:owner"'},
            json_body=body2,
        ))
        commit2 = await self.ws1.receive_json(timeout=2)
        self.assertEqual(commit2["type"], "profile.commit")
        self.assertNotEqual(commit2["requestId"], commit1["requestId"])
        self.assertEqual(commit2["expectedRevision"], 1)
        await self.ws1.send_str(json.dumps(profile_result_payload(
            tv, commit2["requestId"], status="applied", revision=2,
            etag='"masach-profile-v1:2:owner"',
        )))
        status, res2, _, _ = await asyncio.wait_for(task2, timeout=2)
        self.assertEqual(status, 200, res2)
        self.assertEqual(res2["revision"], 2)

    async def test_replay_mismatch_and_diverged_rejection_never_overwrite(self) -> None:
        env = self.env
        tv = self.tv1
        dev = tv["device_id"]
        body = profile_body(["com.example.synthetic.player"], [], nickname="מקורי")
        commit1 = await self.start_dropped_put(tv, self.ws1, body)
        self.ws1 = await env.open_tv_ws(
            tv, capabilities=self.caps, profile_revision=1, state_revision=1
        )
        replay = await self.ws1.receive_json(timeout=2)
        self.assertEqual(replay["type"], "profile.commit")
        # Wrong revision/etag applied ack: never persist, keep pending.
        await self.ws1.send_str(json.dumps(profile_result_payload(
            tv, replay["requestId"], status="applied", revision=2,
            etag='"masach-profile-v1:2:owner"', duplicate=True,
        )))
        maybe_err = await self.ws1.receive_json(timeout=2)
        self.assertEqual(maybe_err["type"], "error")
        await asyncio.sleep(0.05)
        status, doc, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(doc["revision"], 0)
        self.assertEqual(doc["order"], [])
        self.assertIsNotNone(self.pending_row(dev))
        self.assertEqual(self.pending_row(dev)["request_id"], commit1["requestId"])

        # TV locally diverged/newer edit: replay receives explicit rejection;
        # hub clears pending, does not overwrite, and stays fail-closed 409.
        await self.ws1.send_str(json.dumps(home_state(
            dev, tv["instance_id"], revision=2, profile_revision=1
        )))
        replay2 = await self.ws1.receive_json(timeout=2)
        self.assertEqual(replay2["type"], "profile.commit")
        self.assertEqual(replay2["requestId"], commit1["requestId"])
        await self.ws1.send_str(json.dumps(profile_result_payload(
            tv, replay2["requestId"], status="rejected", revision=1,
            etag='"masach-profile-v1:1:owner"',
            rejection={"code": "revision_mismatch", "retryable": True},
        )))
        await asyncio.sleep(0.05)
        self.assertIsNone(self.pending_row(dev))
        status, doc, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(doc["revision"], 0)
        self.assertEqual(doc["order"], [])
        self.assertEqual(doc["nickname"], "")
        # Future write still fails closed because TV state revision is 1 > hub 0.
        status, err, _, _ = await env.request(
            "PUT", f"/v1/devices/{dev}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:0:owner"'},
            json_body=profile_body(["com.example.synthetic.gallery"], []),
        )
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "profile_locked")
        await assert_no_ws_frame(self.ws1)

    async def test_dropped_ack_copy_replay_recovers_target_and_preserves_source(self) -> None:
        env = self.env
        src_tv, tgt_tv = self.tv1, self.tv2
        src, tgt = src_tv["device_id"], tgt_tv["device_id"]
        source_body = profile_body(
            ["com.example.synthetic.settings", "com.example.synthetic.player",
             "com.example.synthetic.gallery"],
            ["com.example.synthetic.player"],
            room_name="סלון", wallpaper="wallpaper_synthetic_01",
            nickname="כינוי סודי", selection="all",
        )
        target_body = profile_body(
            ["com.example.synthetic.maps", "com.example.synthetic.music",
             "com.example.synthetic.gallery"],
            ["com.example.synthetic.gallery"],
            room_name="חדר שינה", wallpaper="wallpaper_synthetic_02",
            nickname="", motion=True, selection="selected",
        )
        status, res1, _, _ = await put_profile_acked(
            env, src_tv, self.ws1, self.owner, source_body,
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, res1)
        status, res2, _, _ = await put_profile_acked(
            env, tgt_tv, self.ws2, self.owner, target_body,
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, res2)
        await self.ws1.send_str(json.dumps(home_state(
            src, src_tv["instance_id"], revision=2, profile_revision=1
        )))
        await self.ws2.send_str(json.dumps(home_state(
            tgt, tgt_tv["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)
        status, preview, _, _ = await copy_preview_request(
            env, self.owner, tgt, src, ["order"]
        )
        self.assertEqual(status, 200, preview)
        commit_body = {
            "protocolVersion": "1.0",
            "sourceDeviceId": src,
            "sourceEtag": preview["sourceEtag"],
            "fields": ["order"],
            "confirmed": True,
            "acknowledgedMissingPackageIds": preview["missingFromTargetPackageIds"],
        }
        task = asyncio.create_task(copy_commit_request(
            env, self.owner, tgt, commit_body, if_match=preview["targetEtag"]
        ))
        commit = await self.ws2.receive_json(timeout=2)
        self.assertEqual(commit["type"], "profile.commit")
        await self.ws2.close()
        status, err, _, _ = await asyncio.wait_for(task, timeout=2)
        self.assertEqual(status, 503)
        pending = self.pending_row(tgt)
        self.assertIsNotNone(pending)
        self.assertEqual(pending["operation"], "copy")
        self.assertEqual(pending["request_id"], commit["requestId"])
        op_meta = json.loads(pending["operation_json"])
        self.assertEqual(op_meta["sourceDeviceId"], src)
        self.assertIn("sourceGrantId", op_meta)
        status, target_before, _, _ = await env.request(
            "GET", f"/v1/devices/{tgt}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(target_before["revision"], 1)
        status, source_before, _, _ = await env.request(
            "GET", f"/v1/devices/{src}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(source_before["revision"], 1)

        self.ws2 = await env.open_tv_ws(
            tgt_tv, capabilities=self.caps, profile_revision=2, state_revision=3
        )
        replay = await self.ws2.receive_json(timeout=2)
        self.assertEqual(replay["type"], "profile.commit")
        self.assertEqual(replay["requestId"], commit["requestId"])
        self.assertEqual(replay["expectedRevision"], 1)
        self.assertEqual(replay["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(replay["profile"], preview["proposed"])
        await self.ws2.send_str(json.dumps(profile_result_payload(
            tgt_tv, replay["requestId"], status="applied", revision=2,
            etag='"masach-profile-v1:2:owner"', duplicate=True,
        )))
        target_after = await wait_profile_revision(env, self.owner, tgt, 2)
        self.assertEqual(target_after["order"], preview["proposed"]["order"])
        self.assertEqual(target_after["wallpaperId"], "wallpaper_synthetic_02")
        self.assertEqual(target_after["nickname"], "")
        self.assertIsNone(self.pending_row(tgt))
        status, source_after, _, _ = await env.request(
            "GET", f"/v1/devices/{src}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(source_after["revision"], 1)
        self.assertEqual(source_after["nickname"], "כינוי סודי")
        # Source TV received only its own initial save commit, never the copy.
        await assert_no_ws_frame(self.ws1)

    async def test_pending_revocation_device_and_grant_fail_safely(self) -> None:
        env = self.env
        tv1, tv2 = self.tv1, self.tv2
        dev1, dev2 = tv1["device_id"], tv2["device_id"]
        body = profile_body(["com.example.synthetic.player"], [])
        commit1 = await self.start_dropped_put(tv1, self.ws1, body)
        grant1 = env.server.hub.store.fetchone(
            "SELECT grant_id FROM grants WHERE device_id=? AND status='active' AND role='room_owner'",
            (dev1,),
        )["grant_id"]
        status, rev_body, _, _ = await env.request(
            "DELETE", f"/v1/devices/{dev1}/grants/{grant1}",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"],
        )
        self.assertEqual(status, 200, rev_body)
        self.assertIsNone(self.pending_row(dev1))
        self.ws1 = await env.open_tv_ws(
            tv1, capabilities=self.caps, profile_revision=1, state_revision=1
        )
        await assert_no_ws_frame(self.ws1)
        self.assertEqual(env.server.hub._room_profile(tv1["room_id"])["revision"], 0)
        self.assertEqual(
            env.server.hub.store.fetchone(
                "SELECT 1 AS x FROM pending_profile_commits WHERE request_id=?",
                (commit1["requestId"],),
            ),
            None,
        )

        # Device revocation discards pending and cannot be replayed.
        task2 = asyncio.create_task(env.request(
            "PUT", f"/v1/devices/{dev2}/profile",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"], headers={"If-Match": '"masach-profile-v1:0:owner"'},
            json_body=profile_body(["com.example.synthetic.gallery"], []),
        ))
        commit2 = await self.ws2.receive_json(timeout=2)
        self.assertEqual(commit2["type"], "profile.commit")
        await self.ws2.close()
        status, err, _, _ = await asyncio.wait_for(task2, timeout=2)
        self.assertEqual(status, 503)
        self.assertIsNotNone(self.pending_row(dev2))
        status, revoked, _ = await env.console("POST", f"/v1/console/devices/{dev2}/revoke")
        self.assertEqual(status, 200, revoked)
        self.assertIsNone(self.pending_row(dev2))
        self.assertEqual(env.server.hub._room_profile(tv2["room_id"])["revision"], 0)

    async def test_pending_copy_source_grant_revocation_discards_without_replay(self) -> None:
        env = self.env
        src_tv, tgt_tv = self.tv1, self.tv2
        src, tgt = src_tv["device_id"], tgt_tv["device_id"]
        status, res1, _, _ = await put_profile_acked(
            env, src_tv, self.ws1, self.owner,
            profile_body(["com.example.synthetic.gallery"], []),
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, res1)
        status, res2, _, _ = await put_profile_acked(
            env, tgt_tv, self.ws2, self.owner,
            profile_body(["com.example.synthetic.gallery"], []),
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, res2)
        await self.ws1.send_str(json.dumps(home_state(
            src, src_tv["instance_id"], revision=2, profile_revision=1
        )))
        await self.ws2.send_str(json.dumps(home_state(
            tgt, tgt_tv["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)
        status, preview, _, _ = await copy_preview_request(env, self.owner, tgt, src, ["order"])
        self.assertEqual(status, 200, preview)
        body = {
            "protocolVersion": "1.0",
            "sourceDeviceId": src,
            "sourceEtag": preview["sourceEtag"],
            "fields": ["order"],
            "confirmed": True,
            "acknowledgedMissingPackageIds": preview["missingFromTargetPackageIds"],
        }
        task = asyncio.create_task(copy_commit_request(
            env, self.owner, tgt, body, if_match=preview["targetEtag"]
        ))
        commit = await self.ws2.receive_json(timeout=2)
        self.assertEqual(commit["type"], "profile.commit")
        await self.ws2.close()
        status, err, _, _ = await asyncio.wait_for(task, timeout=2)
        self.assertEqual(status, 503)
        self.assertEqual(self.pending_row(tgt)["operation"], "copy")
        source_grant = env.server.hub.store.fetchone(
            "SELECT grant_id FROM grants WHERE device_id=? AND status='active' AND role='room_owner'",
            (src,),
        )["grant_id"]
        status, revoked, _, _ = await env.request(
            "DELETE", f"/v1/devices/{src}/grants/{source_grant}",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            csrf=self.owner["csrf"],
        )
        self.assertEqual(status, 200, revoked)
        self.assertIsNone(self.pending_row(tgt))
        self.ws2 = await env.open_tv_ws(
            tgt_tv, capabilities=self.caps, profile_revision=2, state_revision=3
        )
        await assert_no_ws_frame(self.ws2)
        self.assertEqual(env.server.hub._room_profile(tgt_tv["room_id"])["revision"], 1)
        self.assertEqual(env.server.hub._room_profile(src_tv["room_id"])["revision"], 1)


class ProfilePendingExpiryTest(unittest.IsolatedAsyncioTestCase):
    async def test_expired_pending_commit_is_bounded_and_never_replayed(self) -> None:
        env = HubEnv(timing=Timing(
            profile_commit_expiry_ms=80, profile_pending_ttl_seconds=0.12,
            sweep_interval_seconds=0.05,
        ))
        await env.start()
        try:
            tv = await env.enroll_tv("סלון", "instance_expiry_0001")
            owner = await env.pair_browser(tv, "room_owner")
            caps = durable_profile_caps()
            ws = await env.open_tv_ws(tv, capabilities=caps)
            dev = tv["device_id"]
            task = asyncio.create_task(env.request(
                "PUT", f"/v1/devices/{dev}/profile",
                cookie=owner["cookie"], origin=env.config.public_origin,
                csrf=owner["csrf"], headers={"If-Match": '"masach-profile-v1:0:owner"'},
                json_body=profile_body(["com.example.synthetic.player"], []),
            ))
            commit = await ws.receive_json(timeout=2)
            self.assertEqual(commit["type"], "profile.commit")
            await ws.close()
            status, err, _, _ = await asyncio.wait_for(task, timeout=2)
            self.assertEqual(status, 503)
            self.assertIsNotNone(env.server.hub.store.fetchone(
                "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
            ))
            await asyncio.sleep(0.2)
            await env.server.hub.sweep()
            self.assertIsNone(env.server.hub.store.fetchone(
                "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (dev,)
            ))
            ws = await env.open_tv_ws(tv, capabilities=caps, profile_revision=1, state_revision=1)
            await assert_no_ws_frame(ws)
            status, doc, _, _ = await env.request(
                "GET", f"/v1/devices/{dev}/profile", cookie=owner["cookie"]
            )
            self.assertEqual(doc["revision"], 0)
            self.assertEqual(doc["order"], [])
        finally:
            await env.stop()


class ProfileCopyTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        env = self.env
        self.tv1 = await env.enroll_tv("סלון", "instance_copy_src1")
        self.tv2 = await env.enroll_tv("חדר שינה", "instance_copy_tgt2")
        first = await env.pair_browser(self.tv1, "room_owner")
        # Same authenticated browser session adds an owner grant for the second room.
        self.owner = await env.pair_browser(
            self.tv2, "room_owner", existing_cookie=first["cookie"]
        )
        self.old_owner = first
        self.family = await env.pair_browser(self.tv1, "family_remote")
        self.guest = await env.pair_browser(self.tv2, "guest_share")
        self.ws1 = await env.open_tv_ws(self.tv1)
        self.ws2 = await env.open_tv_ws(self.tv2)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def prepare_profiles(self):
        env = self.env
        source_body = profile_body(
            ["com.example.synthetic.settings", "com.example.synthetic.player",
             "com.example.synthetic.gallery"],
            ["com.example.synthetic.player"],
            room_name="סלון", wallpaper="wallpaper_synthetic_01",
            nickname="כינוי סודי", motion=False, selection="all",
        )
        target_body = profile_body(
            ["com.example.synthetic.maps", "com.example.synthetic.music",
             "com.example.synthetic.gallery"],
            ["com.example.synthetic.gallery"],
            room_name="חדר שינה", wallpaper="wallpaper_synthetic_02",
            nickname="", motion=True, selection="selected",
        )
        status, res1, _, _ = await put_profile_acked(
            env, self.tv1, self.ws1, self.owner, source_body,
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, res1)
        status, res2, _, _ = await put_profile_acked(
            env, self.tv2, self.ws2, self.owner, target_body,
            '"masach-profile-v1:0:owner"', tv_revision=1,
            tv_etag='"masach-profile-v1:1:owner"',
        )
        self.assertEqual(status, 200, res2)
        await self.ws1.send_str(json.dumps(home_state(
            self.tv1["device_id"], self.tv1["instance_id"], revision=2, profile_revision=1
        )))
        await self.ws2.send_str(json.dumps(home_state(
            self.tv2["device_id"], self.tv2["instance_id"], revision=2, profile_revision=1
        )))
        await asyncio.sleep(0.03)

    async def test_copy_preview_commit_explicit_confirmation_and_security(self) -> None:
        env = self.env
        await self.prepare_profiles()
        src = self.tv1["device_id"]
        tgt = self.tv2["device_id"]
        # Target preview uses shared packages only, preserves target-only packages
        # at the end and leaves target wallpaper/room/nickname untouched by default.
        status, preview, _, _ = await copy_preview_request(
            env, self.owner, tgt, src, ["order", "hidden"]
        )
        self.assertEqual(status, 200, preview)
        self.assertEqual(env.server.hub.contracts.errors(
            "profile.schema.json#/$defs/ProfileCopyPreviewResponse", preview), [])
        self.assertEqual(preview["sourceEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(preview["targetEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(preview["sharedPackageIds"], ["com.example.synthetic.gallery"])
        self.assertEqual(
            preview["missingFromTargetPackageIds"],
            ["com.example.synthetic.settings", "com.example.synthetic.player"],
        )
        self.assertEqual(
            preview["preservedTargetOnlyPackageIds"],
            ["com.example.synthetic.maps", "com.example.synthetic.music"],
        )
        self.assertEqual(
            preview["proposed"]["order"],
            ["com.example.synthetic.gallery", "com.example.synthetic.maps",
             "com.example.synthetic.music"],
        )
        self.assertEqual(preview["proposed"]["hidden"], [])
        self.assertEqual(preview["proposed"]["wallpaperId"], "wallpaper_synthetic_02")
        self.assertEqual(preview["proposed"]["roomName"], "חדר שינה")
        self.assertEqual(preview["proposed"]["nickname"], "")
        self.assertTrue(preview["requiresExplicitConfirmation"])
        # No source-private greeting or secret/history/pairing structures leak.
        encoded = json.dumps(preview, ensure_ascii=False)
        self.assertNotIn("כינוי סודי", encoded)
        for forbidden in ("grantId", "session", "password", "pairing", "history", "token"):
            self.assertNotIn(forbidden, encoded)

        # Family/guest are denied without hidden disclosure; foreign rooms are generic 404.
        status, err, _, _ = await copy_preview_request(env, self.family, src, tgt, ["order"])
        self.assertEqual(status, 403)
        self.assertEqual(err["error"]["code"], "forbidden")
        status, err, _, _ = await copy_preview_request(env, self.guest, tgt, src, ["order"])
        self.assertEqual(status, 403)
        status, err, _, _ = await copy_preview_request(env, self.family, tgt, src, ["order"])
        # Family has no grant for target room tv2 -> generic 404.
        self.assertEqual(status, 404)
        status, fam_own, _, _ = await env.request(
            "GET", f"/v1/devices/{src}/profile", cookie=self.family["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(fam_own["view"], "family_remote")
        self.assertNotIn("com.example.synthetic.player",
                         json.dumps(fam_own, ensure_ascii=False))

        # A session with only one room grant cannot copy to/from an unauthorized room.
        status, err, _, _ = await copy_preview_request(
            env, self.old_owner, src, tgt, ["order"]
        )
        # Old cookie was rotated on continuity; old cookie must be rejected 401.
        self.assertEqual(status, 401)
        status, err, _, _ = await copy_preview_request(
            env, self.family, src, tgt, ["order"]
        )
        self.assertEqual(status, 403)

        # Explicit confirmation failures and stale ETags never reach the TV.
        commit_body = {
            "protocolVersion": "1.0",
            "sourceDeviceId": src,
            "sourceEtag": preview["sourceEtag"],
            "fields": ["order", "hidden"],
            "confirmed": True,
            "acknowledgedMissingPackageIds": preview["missingFromTargetPackageIds"],
        }
        status, err, _, _ = await copy_commit_request(env, self.owner, tgt, commit_body)
        self.assertEqual(status, 428)
        self.assertEqual(err["error"]["code"], "precondition_required")
        bad_ack = dict(commit_body, acknowledgedMissingPackageIds=[])
        status, err, _, _ = await copy_commit_request(
            env, self.owner, tgt, bad_ack, if_match=preview["targetEtag"]
        )
        self.assertEqual(status, 400)
        self.assertEqual(err["error"]["code"], "invalid_request")
        status, err, _, _ = await copy_commit_request(
            env, self.owner, tgt, commit_body, if_match='"masach-profile-v1:0:owner"'
        )
        self.assertEqual(status, 412)
        self.assertEqual(err["error"]["code"], "profile_conflict")
        self.assertEqual(err["error"]["details"]["conflictSide"], "target")
        self.assertEqual(env.server.hub.contracts.errors(
            "error.schema.json#/$defs/ProfileConflictErrorResponse", err), [])
        bad_source = dict(commit_body, sourceEtag='"masach-profile-v1:0:owner"')
        status, err, _, _ = await copy_commit_request(
            env, self.owner, tgt, bad_source, if_match=preview["targetEtag"]
        )
        self.assertEqual(status, 412)
        self.assertEqual(err["error"]["details"]["conflictSide"], "source")
        status, err, _, _ = await copy_commit_request(
            env, self.family, src, commit_body, if_match=preview["targetEtag"]
        )
        self.assertEqual(status, 403)

        # Valid commit waits for applied TV ack; no 200 and no store mutation before it.
        task = asyncio.create_task(copy_commit_request(
            env, self.owner, tgt, commit_body, if_match=preview["targetEtag"]
        ))
        commit = await self.ws2.receive_json(timeout=2)
        self.assertEqual(commit["type"], "profile.commit")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/ProfileCommitMessage", commit), [])
        self.assertEqual(commit["expectedRevision"], 1)
        self.assertEqual(commit["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(commit["profile"]["order"], preview["proposed"]["order"])
        self.assertEqual(commit["profile"]["hidden"], [])
        self.assertNotIn("כינוי סודי",
                         json.dumps(commit, ensure_ascii=False))
        await asyncio.sleep(0.03)
        self.assertFalse(task.done(), "copy must not succeed before TV ack")
        await self.ws2.send_str(json.dumps(profile_result_payload(
            self.tv2, commit["requestId"], status="applied", revision=2,
            etag='"masach-profile-v1:2:owner"',
        )))
        status, result, headers, _ = await asyncio.wait_for(task, timeout=2)
        self.assertEqual(status, 200, result)
        self.assertEqual(env.server.hub.contracts.errors(
            "profile.schema.json#/$defs/ProfileCopyResult", result), [])
        self.assertEqual(result["revision"], 2)
        self.assertEqual(result["etag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(headers.get("ETag"), result["etag"])
        self.assertEqual(result["copiedPackageIds"], ["com.example.synthetic.gallery"])
        self.assertEqual(result["missingFromTargetPackageIds"],
                         preview["missingFromTargetPackageIds"])
        self.assertEqual(result["preservedTargetOnlyPackageIds"],
                         preview["preservedTargetOnlyPackageIds"])

        # Target updated; source untouched; private/default fields preserved.
        status, target_doc, _, _ = await env.request(
            "GET", f"/v1/devices/{tgt}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200)
        self.assertEqual(target_doc["order"], preview["proposed"]["order"])
        self.assertEqual(target_doc["hidden"], [])
        self.assertEqual(target_doc["wallpaperId"], "wallpaper_synthetic_02")
        self.assertEqual(target_doc["roomName"], "חדר שינה")
        self.assertEqual(target_doc["nickname"], "")
        self.assertTrue(target_doc["motionEnabled"])
        status, source_doc, _, _ = await env.request(
            "GET", f"/v1/devices/{src}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(source_doc["revision"], 1)
        self.assertEqual(source_doc["nickname"], "כינוי סודי")
        # Source TV state remains at its own profile revision (no source mutation).
        self.assertEqual(source_doc["order"], [
            "com.example.synthetic.settings", "com.example.synthetic.player",
            "com.example.synthetic.gallery",
        ])

    async def test_copy_rejected_by_tv_leaves_target_unchanged(self) -> None:
        env = self.env
        await self.prepare_profiles()
        src = self.tv1["device_id"]
        tgt = self.tv2["device_id"]
        status, preview, _, _ = await copy_preview_request(env, self.owner, tgt, src, ["order"])
        self.assertEqual(status, 200, preview)
        body = {
            "protocolVersion": "1.0",
            "sourceDeviceId": src,
            "sourceEtag": preview["sourceEtag"],
            "fields": ["order"],
            "confirmed": True,
            "acknowledgedMissingPackageIds": preview["missingFromTargetPackageIds"],
        }
        task = asyncio.create_task(copy_commit_request(
            env, self.owner, tgt, body, if_match=preview["targetEtag"]
        ))
        commit = await self.ws2.receive_json(timeout=2)
        self.assertEqual(commit["type"], "profile.commit")
        await self.ws2.send_str(json.dumps(profile_result_payload(
            self.tv2, commit["requestId"], status="rejected", revision=1,
            etag='"masach-profile-v1:1:owner"',
            rejection={"code": "approval_modal_active", "retryable": True},
        )))
        status, err, _, _ = await asyncio.wait_for(task, timeout=2)
        self.assertEqual(status, 409)
        self.assertEqual(err["error"]["code"], "profile_locked")
        status, target_doc, _, _ = await env.request(
            "GET", f"/v1/devices/{tgt}/profile", cookie=self.owner["cookie"]
        )
        self.assertEqual(target_doc["revision"], 1)
        self.assertEqual(target_doc["order"], [
            "com.example.synthetic.maps", "com.example.synthetic.music",
            "com.example.synthetic.gallery",
        ])


if __name__ == "__main__":
    unittest.main()
