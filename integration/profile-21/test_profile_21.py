from __future__ import annotations

import asyncio
import json
import os
import shutil
import sys
import time
import unittest
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REMOTE_HUB_DIR = HERE.parent / "remote-hub"
if str(REMOTE_HUB_DIR) not in sys.path:
    sys.path.insert(0, str(REMOTE_HUB_DIR))

from harness import IntegrationEnv, TVActor, hello_payload, now_iso  # noqa: E402

DRIVER = HERE / "profile_driver.mjs"
REPO_ROOT = HERE.parents[1]


class DroppingActor(TVActor):
    """Synthetic mTLS TV mirroring Android durable receipt/duplicate replay semantics."""

    def __init__(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        *,
        profile_revision: int = 0,
        revision: int = 0,
        drop_commit_index: int | None = None,
        applied_receipt: dict[str, Any] | None = None,
        profile_state: dict[str, Any] | None = None,
        local_diverged: bool = False,
    ) -> None:
        super().__init__(env, tv)
        self.profile_revision = profile_revision
        self.revision = revision
        self.drop_commit_index = drop_commit_index
        self.commit_count = 0
        self.applied_commits: list[dict[str, Any]] = []
        self.rejected_commits: list[dict[str, Any]] = []
        self.duplicate_receipts: list[dict[str, Any]] = []
        self.drop_event = asyncio.Event()
        self.applied_receipt = applied_receipt
        self.profile_state = profile_state
        self.local_diverged = local_diverged

    @staticmethod
    def _op_fingerprint(data: dict[str, Any]) -> str:
        import hashlib
        payload = json.dumps({
            "expectedRevision": data.get("expectedRevision"),
            "expectedEtag": data.get("expectedEtag"),
            "profile": data.get("profile"),
        }, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(payload.encode("utf-8")).hexdigest()

    async def connect(self) -> None:
        self.ws = await self.env.http.ws_connect(
            f"wss://localhost:{self.env.port}/v1/tv", ssl=self.tv["ssl"],
        )
        hello = hello_payload(self.tv["device_id"], self.tv["instance_id"])
        hello["capabilities"]["profile"]["atomicCommit"] = True
        await self.ws.send_str(json.dumps(hello, ensure_ascii=False))
        ack = await self.ws.receive_json(timeout=5)
        if ack.get("type") != "hello.ack":
            raise RuntimeError(f"TV hello failed: {ack}")
        if ack.get("hubCapabilities", {}).get("profileAtomicCommit") is not True:
            raise RuntimeError("hub did not advertise profileAtomicCommit")
        self.connection_id = ack["connectionId"]
        await self.send_home()
        await asyncio.sleep(0.03)
        await self.send_update_state()
        await asyncio.sleep(0.03)
        await self.send_app_catalog()
        await asyncio.sleep(0.03)
        self.task = asyncio.create_task(self._receive_loop())

    async def _handle_frame(self, data: dict[str, Any]) -> None:
        if data.get("type") != "profile.commit":
            await super()._handle_frame(data)
            return
        self.commit_count += 1
        expected = data.get("expectedRevision")
        expected_etag = f'"masach-profile-v1:{self.profile_revision}:owner"'
        fingerprint = self._op_fingerprint(data)
        receipt = self.applied_receipt
        # Android checks durable receipt before envelope/revision checks and
        # returns duplicate:true with stored revision/etag without reapplying.
        if receipt is not None and receipt.get("operationFingerprint") == fingerprint:
            local_clean = (
                not self.local_diverged
                and self.profile_revision == receipt.get("revision")
                and self.profile_state == receipt.get("profile")
            )
            if local_clean:
                duplicate = {
                    "type": "profile.result",
                    "protocolVersion": "1.0",
                    "deviceId": self.tv["device_id"],
                    "instanceId": self.tv["instance_id"],
                    "requestId": data["requestId"],
                    "status": "applied",
                    "completedAt": receipt.get("completedAt") or now_iso(),
                    "duplicate": True,
                    "revision": receipt["revision"],
                    "etag": receipt["etag"],
                    "rejection": None,
                }
                self.duplicate_receipts.append({
                    "requestId": data["requestId"],
                    "revision": receipt["revision"],
                    "etag": receipt["etag"],
                })
                await self.send_json(duplicate)
                return
            self.rejected_commits.append(data)
            await self.send_json({
                "type": "profile.result",
                "protocolVersion": "1.0",
                "deviceId": self.tv["device_id"],
                "instanceId": self.tv["instance_id"],
                "requestId": data["requestId"],
                "status": "rejected",
                "completedAt": now_iso(),
                "duplicate": False,
                "revision": self.profile_revision,
                "etag": f'"masach-profile-v1:{self.profile_revision}:owner"',
                "rejection": {"code": "revision_mismatch", "retryable": True},
            })
            return
        if not isinstance(expected, int) or expected != self.profile_revision or data.get("expectedEtag") != expected_etag:
            self.rejected_commits.append(data)
            await self.send_json({
                "type": "profile.result",
                "protocolVersion": "1.0",
                "deviceId": self.tv["device_id"],
                "instanceId": self.tv["instance_id"],
                "requestId": data["requestId"],
                "status": "rejected",
                "completedAt": now_iso(),
                "duplicate": False,
                "revision": self.profile_revision,
                "etag": expected_etag,
                "rejection": {"code": "revision_mismatch", "retryable": True},
            })
            return
        new_rev = expected + 1
        profile = data.get("profile")
        etag = f'"masach-profile-v1:{new_rev}:owner"'
        self.profile_revision = new_rev
        self.profile_state = profile
        self.applied_receipt = {
            "requestId": data["requestId"],
            "operationFingerprint": fingerprint,
            "revision": new_rev,
            "etag": etag,
            "expectedRevision": expected,
            "expectedEtag": data.get("expectedEtag"),
            "profile": profile,
            "completedAt": now_iso(),
        }
        if self.drop_commit_index == self.commit_count:
            # Contract step 5 durable local persistence followed by a dropped
            # acknowledgement/connection before profile.result arrives.
            self.applied_commits.append({
                "requestId": data["requestId"],
                "expectedRevision": expected,
                "revision": new_rev,
                "etag": etag,
                "profile": profile,
                "dropped": True,
            })
            self.drop_event.set()
            try:
                await self.ws.close(code=1011, message=b"dropped_ack")
            except Exception:
                pass
            return
        self.applied_commits.append({
            "requestId": data["requestId"],
            "expectedRevision": expected,
            "revision": new_rev,
            "etag": etag,
            "profile": profile,
            "dropped": False,
        })
        await self.send_json({
            "type": "profile.result",
            "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"],
            "instanceId": self.tv["instance_id"],
            "requestId": data["requestId"],
            "status": "applied",
            "completedAt": self.applied_receipt["completedAt"],
            "duplicate": False,
            "revision": new_rev,
            "etag": etag,
            "rejection": None,
        })
        await self.send_home()


class Profile21IntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env: IntegrationEnv | None = None
        self.tvs: list[dict[str, Any]] = []
        self.actors: list[TVActor] = []

    async def asyncTearDown(self) -> None:
        if self.env is not None:
            await self.env.stop()
            self.env = None

    async def start_env(self) -> IntegrationEnv:
        env = IntegrationEnv()
        await env.start()
        self.env = env
        tv1 = await env.enroll_tv("סלון", "instance_p21_source_0001")
        tv2 = await env.enroll_tv("חדר שינה", "instance_p21_target_0002")
        self.tvs = [tv1, tv2]
        return env

    async def add_actors(self) -> tuple[TVActor, TVActor]:
        assert self.env is not None
        actor1 = await self.env.add_tv_actor(self.tvs[0])
        actor2 = await self.env.add_tv_actor(self.tvs[1])
        self.actors = [actor1, actor2]
        return actor1, actor2

    async def run_driver(self, scenario: str, timeout: float = 90.0) -> dict[str, Any]:
        env = self.env
        assert env is not None
        config = {
            "publicOrigin": env.base,
            "connectHost": "127.0.0.1",
            "caPath": str(env.pki["ca_cert"]),
            "tvs": [
                {
                    "deviceId": tv["device_id"],
                    "roomId": tv["room_id"],
                    "roomName": tv["room_name"],
                    "instanceId": tv["instance_id"],
                    "certPath": str(tv["cert_path"]),
                    "keyPath": str(tv["key_path"]),
                }
                for tv in self.tvs
            ],
        }
        config_path = env.root / f"p21-driver-{scenario}-{time.time_ns()}.json"
        config_path.write_text(json.dumps(config), encoding="utf-8")
        node_bin = os.environ.get("NODE_BIN") or shutil.which("node")
        self.assertIsNotNone(node_bin)
        proc = await asyncio.create_subprocess_exec(
            node_bin,
            str(DRIVER),
            scenario,
            str(config_path),
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env={**os.environ, "MASACH_REMOTE_DIR": str(env.remote_snapshot)},
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            raise AssertionError(f"profile driver timeout for {scenario}")
        out_text = stdout.decode("utf-8", errors="replace")
        err_text = stderr.decode("utf-8", errors="replace")
        try:
            result = json.loads(out_text) if out_text else None
        except Exception:
            result = None
        if proc.returncode != 0 or not isinstance(result, dict):
            raise AssertionError(
                f"profile driver {scenario} failed (rc={proc.returncode})\n"
                f"STDERR:\n{err_text}\nSTDOUT:\n{out_text[:4000]}"
            )
        return result

    def commit_frames(self, actor: TVActor) -> list[dict[str, Any]]:
        return [f for f in actor.frames if isinstance(f, dict) and f.get("type") == "profile.commit"]

    def assert_commit_schema(self, actor: TVActor) -> list[dict[str, Any]]:
        env = self.env
        assert env is not None
        commits = self.commit_frames(actor)
        for frame in commits:
            errors = env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/ProfileCommitMessage", frame,
            )
            self.assertEqual(errors, [], frame)
        return commits

    def profile_order(self, profile: dict[str, Any]) -> list[str]:
        return list(profile["order"])

    def profile_nickname(self, profile: dict[str, Any]) -> str:
        return profile["nickname"]

    # ------------------------------------------------------------------
    # Authenticated continuity, owner editing, stale concurrent saves
    # ------------------------------------------------------------------
    async def test_authenticated_continuity_owner_edit_and_stale_concurrent_saves(self) -> None:
        env = await self.start_env()
        actor1, actor2 = await self.add_actors()
        result = await self.run_driver("profile_continuity_edit")

        self.assertTrue(result["cookieChanged"], "second room pairing must rotate cookie")
        self.assertTrue(result["csrfChanged"], "second room pairing must rotate CSRF")
        self.assertEqual([g["deviceId"] for g in result["firstGrants"]], [self.tvs[0]["device_id"]])
        self.assertEqual(result["sessionAfterSecond"]["grantCount"], 2)
        self.assertEqual(
            {(g["deviceId"], g["role"]) for g in result["sessionAfterSecond"]["grants"]},
            {
                (self.tvs[0]["device_id"], "room_owner"),
                (self.tvs[1]["device_id"], "room_owner"),
            },
        )

        self.assertTrue(result["initial"]["ok"])
        self.assertEqual(result["initial"]["value"]["derived"]["status"], "valid")
        self.assertEqual(result["initial"]["value"]["derived"]["revision"], 0)
        self.assertEqual(result["initial"]["value"]["derived"]["etag"], '"masach-profile-v1:0:owner"')

        self.assertTrue(result["initialSave"]["ok"], result["initialSave"])
        self.assertTrue(result["initialSave"]["value"]["putDerived"]["valid"])
        self.assertEqual(result["initialSave"]["value"]["putDerived"]["revision"], 1)
        self.assertEqual(result["oldCookieCheck"]["status"], 401)
        self.assertIn(result["oldCookieCheck"]["code"], ("unauthenticated", "session_expired"))
        self.assertEqual(result["oldCsrfMutation"]["status"], 403)
        self.assertEqual(result["oldCsrfMutation"]["code"], "csrf_invalid")

        self.assertTrue(result["save2"]["ok"], result["save2"])
        self.assertTrue(result["save2"]["value"]["putDerived"]["valid"])
        self.assertEqual(result["save2"]["value"]["putDerived"]["revision"], 1)
        self.assertTrue(result["profilesAfterContinuity"]["ok"])
        continuity_profiles = result["profilesAfterContinuity"]["value"]
        self.assertEqual(continuity_profiles["room1"]["derived"]["status"], "valid")
        self.assertEqual(continuity_profiles["room1"]["derived"]["revision"], 1)
        self.assertEqual(continuity_profiles["room2"]["derived"]["status"], "valid")
        self.assertEqual(continuity_profiles["room2"]["derived"]["revision"], 1)

        # Sequential stale writer (If-Match 1 after A saved revision 2).
        self.assertTrue(result["aSave"]["ok"], result["aSave"])
        self.assertEqual(result["aSave"]["value"]["revision"], 2)
        self.assertFalse(result["bStale"]["ok"])
        self.assertEqual(result["bStale"]["error"]["status"], 412)
        self.assertEqual(result["bStale"]["error"]["code"], "profile_conflict")
        stale_details = result["bStale"]["error"]["details"]
        self.assertEqual(stale_details["conflictSide"], "target")
        self.assertEqual(stale_details["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(stale_details["currentEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(stale_details["currentRevision"], 2)
        self.assertIn("order", stale_details["conflictPaths"])
        self.assertIn("nickname", stale_details["conflictPaths"])
        stale_doc = result["afterStale"]["derived"]["profile"]
        self.assertEqual(result["afterStale"]["derived"]["revision"], 2)
        self.assertNotEqual(self.profile_nickname(stale_doc), "stale B must not win")
        self.assertEqual(self.profile_order(stale_doc), [
            "com.example.synthetic.gallery",
            "com.example.synthetic.settings",
            "com.example.synthetic.player",
        ])
        self.assertTrue(result["bFresh"]["ok"], result["bFresh"])
        self.assertEqual(result["bFresh"]["value"]["revision"], 3)

        # True concurrent saves from two authenticated owner sessions with same ETag.
        ra, rb = result["concurrentA"], result["concurrentB"]
        self.assertNotEqual(ra["ok"], rb["ok"], "exactly one concurrent save must win")
        winner, loser = (ra, rb) if ra["ok"] else (rb, ra)
        self.assertEqual(winner["value"]["revision"], 4)
        self.assertEqual(loser["error"]["status"], 412)
        self.assertEqual(loser["error"]["code"], "profile_conflict")
        self.assertEqual(loser["error"]["details"]["expectedEtag"], '"masach-profile-v1:3:owner"')
        self.assertEqual(loser["error"]["details"]["currentEtag"], '"masach-profile-v1:4:owner"')
        self.assertEqual(loser["error"]["details"]["currentRevision"], 4)
        self.assertTrue(loser["error"]["details"]["conflictPaths"])

        final = result["finalProfile"]["derived"]
        self.assertEqual(final["status"], "valid")
        self.assertEqual(final["revision"], 4)
        self.assertEqual(final["etag"], '"masach-profile-v1:4:owner"')
        final_nickname = self.profile_nickname(final["profile"])
        self.assertIn(final_nickname, ("concurrent A", "concurrent B"))
        other_nickname = "concurrent B" if final_nickname == "concurrent A" else "concurrent A"
        self.assertNotEqual(final_nickname, other_nickname)

        # Only real successful commits reached each TV; stale/rejected HTTP calls did not.
        commits1 = self.assert_commit_schema(actor1)
        commits2 = self.assert_commit_schema(actor2)
        self.assertEqual(len(commits1), 4, [c["requestId"] for c in commits1])
        self.assertEqual(len(commits2), 1, [c["requestId"] for c in commits2])
        self.assertEqual([c["expectedRevision"] for c in commits1], [0, 1, 2, 3])
        self.assertEqual(
            [c["expectedEtag"] for c in commits1],
            [f'"masach-profile-v1:{i}:owner"' for i in range(4)],
        )
        self.assertEqual(commits2[0]["expectedRevision"], 0)
        self.assertEqual(commits1[-1]["profile"]["nickname"], final_nickname)
        self.assertIsNone(actor1.errors[0] if actor1.errors else None)
        self.assertIsNone(actor2.errors[0] if actor2.errors else None)

    # ------------------------------------------------------------------
    # Owner copy: preview, explicit missing-app confirmation, stale sides
    # ------------------------------------------------------------------
    async def test_owner_copy_preview_explicit_missing_confirmation_and_stale_sides(self) -> None:
        env = await self.start_env()
        actor1, actor2 = await self.add_actors()
        result = await self.run_driver("profile_copy_confirm_stale")
        self.assertTrue(result["sourceSave"]["ok"], result["sourceSave"])
        self.assertTrue(result["targetSave"]["ok"], result["targetSave"])

        self.assertTrue(result["preview"]["ok"], result["preview"])
        preview = result["preview"]["value"]["raw"]
        derived = result["preview"]["value"]["derived"]
        self.assertEqual(derived["status"], "valid", derived)
        self.assertEqual(preview["sourceDeviceId"], self.tvs[0]["device_id"])
        self.assertEqual(preview["targetDeviceId"], self.tvs[1]["device_id"])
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
        self.assertEqual(preview["proposed"]["order"], [
            "com.example.synthetic.gallery",
            "com.example.synthetic.maps",
            "com.example.synthetic.music",
        ])
        # hidden copies the hidden status of shared packages from the source
        # (gallery is visible in the source), overriding the target's hidden flag.
        self.assertEqual(preview["proposed"]["hidden"], [])
        self.assertTrue(preview["requiresExplicitConfirmation"])

        # Explicit missing-app confirmation is mandatory; no TV mutation/commit on 400.
        self.assertFalse(result["invalidAttempts"]["emptyAck"]["ok"])
        self.assertEqual(result["invalidAttempts"]["emptyAck"]["error"]["status"], 400)
        self.assertEqual(result["invalidAttempts"]["emptyAck"]["error"]["code"], "invalid_request")
        self.assertFalse(result["invalidAttempts"]["extraAck"]["ok"])
        self.assertEqual(result["invalidAttempts"]["extraAck"]["error"]["status"], 400)
        self.assertEqual(result["invalidAttempts"]["extraAck"]["error"]["code"], "invalid_request")
        self.assertEqual(result["invalidAttempts"]["unconfirmed"]["status"], 400)
        self.assertEqual(result["invalidAttempts"]["unconfirmed"]["code"], "invalid_request")
        self.assertEqual(result["targetAfterInvalid"]["derived"]["revision"], 1)

        # Stale target ETag after preview -> 412 profile_conflict conflictSide=target.
        self.assertTrue(result["targetStaleSave"]["ok"], result["targetStaleSave"])
        self.assertEqual(result["targetStaleSave"]["value"]["putDerived"]["revision"], 2)
        self.assertFalse(result["targetConflict"]["ok"])
        self.assertEqual(result["targetConflict"]["error"]["status"], 412)
        self.assertEqual(result["targetConflict"]["error"]["code"], "profile_conflict")
        td = result["targetConflict"]["error"]["details"]
        self.assertEqual(td["conflictSide"], "target")
        self.assertEqual(td["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(td["currentEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(td["currentRevision"], 2)
        self.assertTrue(td["conflictPaths"])

        self.assertTrue(result["preview2"]["ok"], result["preview2"])
        preview2 = result["preview2"]["value"]["raw"]
        self.assertEqual(preview2["targetEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(preview2["sourceEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(result["preview2"]["value"]["derived"]["status"], "valid")

        # Stale source ETag after refreshed preview -> 412 conflictSide=source.
        self.assertTrue(result["sourceStaleSave"]["ok"], result["sourceStaleSave"])
        self.assertEqual(result["sourceStaleSave"]["value"]["putDerived"]["revision"], 2)
        self.assertFalse(result["sourceConflict"]["ok"])
        self.assertEqual(result["sourceConflict"]["error"]["status"], 412)
        sd = result["sourceConflict"]["error"]["details"]
        self.assertEqual(sd["conflictSide"], "source")
        self.assertEqual(sd["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(sd["currentEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(sd["currentRevision"], 2)
        self.assertTrue(sd["conflictPaths"])

        self.assertTrue(result["preview3"]["ok"], result["preview3"])
        preview3 = result["preview3"]["value"]["raw"]
        self.assertEqual(preview3["sourceEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(preview3["targetEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(result["preview3"]["value"]["derived"]["status"], "valid")
        self.assertEqual(result["targetBeforeValid"]["derived"]["revision"], 2)

        self.assertTrue(result["validCopy"]["ok"], result["validCopy"])
        copy_raw = result["validCopy"]["value"]["raw"]
        copy_derived = result["validCopy"]["value"]["derived"]
        self.assertTrue(copy_derived["valid"])
        self.assertTrue(copy_raw["applied"])
        self.assertEqual(copy_raw["revision"], 3)
        self.assertEqual(copy_raw["etag"], '"masach-profile-v1:3:owner"')
        self.assertEqual(copy_raw["copiedPackageIds"], preview3["sharedPackageIds"])
        self.assertEqual(copy_raw["missingFromTargetPackageIds"], preview3["missingFromTargetPackageIds"])
        self.assertEqual(copy_raw["preservedTargetOnlyPackageIds"], preview3["preservedTargetOnlyPackageIds"])
        self.assertEqual(
            result["validCopy"]["value"]["reversedAck"],
            list(reversed(preview3["missingFromTargetPackageIds"])),
        )
        target_after = result["targetAfterValid"]["derived"]
        self.assertEqual(target_after["status"], "valid")
        self.assertEqual(target_after["revision"], 3)
        self.assertEqual(target_after["profile"]["order"], preview3["proposed"]["order"])
        self.assertEqual(target_after["profile"]["hidden"], preview3["proposed"]["hidden"])
        self.assertEqual(target_after["profile"]["roomName"], self.tvs[1]["room_name"])
        self.assertEqual(target_after["profile"]["wallpaperId"], "wallpaper_synthetic_02")
        self.assertTrue(target_after["profile"]["motionEnabled"])
        source_after = result["sourceAfterValid"]["derived"]
        self.assertEqual(source_after["revision"], 2)
        self.assertEqual(source_after["profile"]["nickname"], "כינוי סודי")

        commits1 = self.assert_commit_schema(actor1)
        commits2 = self.assert_commit_schema(actor2)
        self.assertEqual(len(commits1), 2)
        self.assertEqual([c["expectedRevision"] for c in commits1], [0, 1])
        self.assertEqual(len(commits2), 3)
        self.assertEqual([c["expectedRevision"] for c in commits2], [0, 1, 2])
        self.assertEqual(commits2[-1]["expectedRevision"], 2)
        self.assertEqual(commits2[-1]["profile"]["order"], preview3["proposed"]["order"])
        self.assertNotIn("כינוי סודי", json.dumps(commits2[-1], ensure_ascii=False))
        self.assertEqual(commits1[-1]["profile"]["nickname"], "כינוי סודי")
        self.assertEqual(commits1[-1]["profile"]["order"], [
            "com.example.synthetic.settings",
            "com.example.synthetic.gallery",
            "com.example.synthetic.player",
        ])

    # ------------------------------------------------------------------
    # SPEC P4 personal fields / forbidden field requests
    # ------------------------------------------------------------------
    async def test_copy_p4_personal_fields_default_explicit_and_forbidden_requests(self) -> None:
        env = await self.start_env()
        actor1, actor2 = await self.add_actors()
        result = await self.run_driver("profile_copy_p4_boundaries")
        self.assertTrue(result["sourceSave"]["ok"], result["sourceSave"])
        self.assertTrue(result["targetSave"]["ok"], result["targetSave"])

        self.assertTrue(result["defaultPreview"]["ok"], result["defaultPreview"])
        default_preview = result["defaultPreview"]["value"]["raw"]
        self.assertEqual(result["defaultPreview"]["value"]["derived"]["status"], "valid")
        self.assertEqual(default_preview["proposed"]["order"], [
            "com.example.synthetic.gallery",
            "com.example.synthetic.maps",
            "com.example.synthetic.music",
        ])
        self.assertEqual(default_preview["proposed"]["hidden"], ["com.example.synthetic.gallery"])
        # Personal defaults must not transfer in safe default order+hidden copy.
        self.assertEqual(default_preview["proposed"]["roomName"], "חדר יעד")
        self.assertEqual(default_preview["proposed"]["nickname"], "כינוי יעד")
        self.assertEqual(default_preview["proposed"]["wallpaperId"], "wallpaper_synthetic_02")
        self.assertEqual(default_preview["proposed"]["selectionMode"], "selected")
        self.assertTrue(default_preview["proposed"]["motionEnabled"])
        encoded_default = json.dumps(default_preview, ensure_ascii=False)
        self.assertNotIn("חדר מקור סודי", encoded_default)
        self.assertNotIn("כינוי סודי", encoded_default)
        self.assertNotIn("wallpaper_synthetic_01", encoded_default)

        # Forbidden/non-profile field names are rejected even on explicit requests.
        for attempt in result["forbiddenPreviewAttempts"]:
            self.assertFalse(attempt["res"]["ok"], attempt["fields"])
            self.assertEqual(attempt["res"]["error"]["status"], 400, attempt["fields"])
            self.assertEqual(attempt["res"]["error"]["code"], "invalid_request", attempt["fields"])
        self.assertEqual(result["extraPreview"]["status"], 400)
        self.assertEqual(result["extraPreview"]["code"], "invalid_request")
        self.assertEqual(result["forbiddenCopyFields"]["status"], 400)
        self.assertEqual(result["forbiddenCopyFields"]["code"], "invalid_request")
        self.assertEqual(result["extraCopy"]["status"], 400)
        self.assertEqual(result["extraCopy"]["code"], "invalid_request")
        self.assertEqual(result["sourceAfterRejected"]["derived"]["revision"], 1)
        self.assertEqual(result["targetAfterRejected"]["derived"]["revision"], 1)

        # Explicit allowed personal fields per PROFILE-2.1 §3.1: only requested
        # editable fields transfer; secrets/history/keys/image bytes never enter
        # preview, commit payload, or result.
        self.assertTrue(result["explicitPreview"]["ok"], result["explicitPreview"])
        explicit = result["explicitPreview"]["value"]["raw"]
        self.assertEqual(result["explicitPreview"]["value"]["derived"]["status"], "valid")
        self.assertEqual(explicit["fields"], ["roomName", "nickname", "wallpaperId"])
        self.assertEqual(explicit["proposed"]["roomName"], "חדר מקור סודי")
        self.assertEqual(explicit["proposed"]["nickname"], "כינוי סודי")
        self.assertEqual(explicit["proposed"]["wallpaperId"], "wallpaper_synthetic_01")
        self.assertEqual(explicit["proposed"]["order"], result["targetBody"]["order"])
        self.assertEqual(explicit["proposed"]["hidden"], result["targetBody"]["hidden"])
        self.assertEqual(explicit["proposed"]["selectionMode"], result["targetBody"]["selectionMode"])
        self.assertEqual(explicit["proposed"]["motionEnabled"], result["targetBody"]["motionEnabled"])
        self.assertEqual(set(explicit["changedFields"]), {"roomName", "nickname", "wallpaperId"})
        self.assertEqual(set(explicit["proposed"].keys()), {
            "schemaVersion", "selectionMode", "order", "hidden",
            "wallpaperId", "motionEnabled", "nickname", "roomName",
        })
        explicit_encoded = json.dumps(explicit, ensure_ascii=False)
        for forbidden in (
            "grantId", "session", "password", "pairing", "history", "token",
            "data:image", "base64", "privateImages", "keys",
        ):
            self.assertNotIn(forbidden, explicit_encoded)

        self.assertTrue(result["explicitCommit"]["ok"], result["explicitCommit"])
        commit_raw = result["explicitCommit"]["value"]["raw"]
        self.assertTrue(result["explicitCommit"]["value"]["derived"]["valid"])
        self.assertTrue(commit_raw["applied"])
        self.assertEqual(commit_raw["revision"], 2)
        self.assertEqual(commit_raw["etag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(commit_raw["copiedPackageIds"], [])
        self.assertEqual(commit_raw["fields"], ["roomName", "nickname", "wallpaperId"])
        self.assertEqual(commit_raw["missingFromTargetPackageIds"], explicit["missingFromTargetPackageIds"])
        target_after = result["targetAfterExplicit"]["derived"]
        self.assertEqual(target_after["revision"], 2)
        self.assertEqual(target_after["profile"]["roomName"], "חדר מקור סודי")
        self.assertEqual(target_after["profile"]["nickname"], "כינוי סודי")
        self.assertEqual(target_after["profile"]["wallpaperId"], "wallpaper_synthetic_01")
        self.assertEqual(target_after["profile"]["order"], result["targetBody"]["order"])
        self.assertEqual(target_after["profile"]["hidden"], result["targetBody"]["hidden"])
        source_after = result["sourceAfterExplicit"]["derived"]
        self.assertEqual(source_after["revision"], 1)
        self.assertEqual(source_after["profile"]["order"], result["sourceBody"]["order"])
        self.assertEqual(source_after["profile"]["hidden"], result["sourceBody"]["hidden"])
        self.assertEqual(source_after["profile"]["roomName"], "חדר מקור סודי")

        commits1 = self.assert_commit_schema(actor1)
        commits2 = self.assert_commit_schema(actor2)
        self.assertEqual(len(commits1), 1, "source TV must not receive copy commit")
        self.assertEqual([c["expectedRevision"] for c in commits1], [0])
        self.assertEqual(len(commits2), 2)
        self.assertEqual([c["expectedRevision"] for c in commits2], [0, 1])
        last_payload = json.dumps(commits2[-1], ensure_ascii=False)
        for forbidden in (
            "grantId", "session", "password", "pairing", "history", "token",
            "data:image", "base64", "privateImages", "keys",
        ):
            self.assertNotIn(forbidden, last_payload)
        self.assertEqual(
            set(commits2[-1]["profile"].keys()),
            {"schemaVersion", "selectionMode", "order", "hidden",
             "wallpaperId", "motionEnabled", "nickname", "roomName"},
        )

    # ------------------------------------------------------------------
    # Family / guest isolation and role denials
    # ------------------------------------------------------------------
    async def test_family_guest_isolation_and_role_denials(self) -> None:
        env = await self.start_env()
        actor1, actor2 = await self.add_actors()
        result = await self.run_driver("profile_roles_isolation")
        self.assertTrue(result["save1"]["ok"], result["save1"])
        self.assertTrue(result["save2"]["ok"], result["save2"])

        # Family view on its own room: visible-only projection, hidden filtered.
        fam = result["familyRawProfile"]
        self.assertEqual(fam["status"], 200)
        self.assertEqual(fam["json"]["view"], "family_remote")
        self.assertEqual(fam["json"]["revision"], 1)
        self.assertEqual(fam["json"]["etag"], '"masach-profile-v1:1:family"')
        self.assertEqual(fam["etag"], '"masach-profile-v1:1:family"')
        visible_ids = [app["packageId"] for app in fam["json"]["visibleApps"]]
        self.assertEqual(visible_ids, [
            "com.example.synthetic.player",
            "com.example.synthetic.settings",
        ])
        encoded_family = json.dumps(fam["json"], ensure_ascii=False)
        self.assertNotIn("com.example.synthetic.gallery", encoded_family)
        self.assertNotIn("כינוי סודי", encoded_family)
        for forbidden in ("hidden", "nickname", "wallpaperId", "roomName"):
            self.assertNotIn(f'"{forbidden}"', encoded_family)
        self.assertEqual(
            [app["packageId"] for app in result["familyVisibleApps"]],
            visible_ids,
        )
        self.assertTrue(result["familyProfile"]["ok"])
        self.assertEqual(result["familySession"][0]["role"], "family_remote")

        # Family cannot edit, preview, copy, or see another room.
        self.assertFalse(result["familyPut"]["ok"])
        self.assertEqual(result["familyPut"]["error"]["status"], 403)
        self.assertEqual(result["familyPut"]["error"]["code"], "forbidden")
        self.assertFalse(result["familyPreviewOwnTarget"]["ok"])
        self.assertEqual(result["familyPreviewOwnTarget"]["error"]["status"], 403)
        self.assertFalse(result["familyCopyOwnTarget"]["ok"])
        self.assertEqual(result["familyCopyOwnTarget"]["error"]["status"], 403)
        self.assertFalse(result["familyPreviewForeignTarget"]["ok"])
        self.assertEqual(result["familyPreviewForeignTarget"]["error"]["status"], 404)
        self.assertEqual(result["familyPreviewForeignTarget"]["error"]["code"], "not_found")
        self.assertEqual(result["familyForeignGet"]["status"], 404)
        self.assertEqual(result["familyForeignGet"]["code"], "not_found")
        self.assertEqual(result["familyUnknownGet"]["status"], 404)
        self.assertEqual(result["familyUnknownGet"]["code"], result["familyForeignGet"]["code"])
        # Semantically generic: same code/message/retryable. supportCode is
        # freshly random per response (so raw JSON differs even for two unknown
        # IDs); it is not a room-existence oracle.
        for key in ("familyForeignGet", "familyUnknownGet"):
            err = result[key]["json"]["error"]
            self.assertRegex(err["supportCode"], r"^SUP-[A-Z0-9]{6}$")
            self.assertEqual(err["message"], result["familyForeignGet"]["json"]["error"]["message"])
            self.assertEqual(err["retryable"], False)
        self.assertEqual(
            {k: v for k, v in result["familyUnknownGet"]["json"]["error"].items() if k != "supportCode"},
            {k: v for k, v in result["familyForeignGet"]["json"]["error"].items() if k != "supportCode"},
        )

        # Guest has no profile read/write/preview/copy and generic 404 elsewhere.
        self.assertFalse(result["guestOwnGet"]["ok"])
        self.assertEqual(result["guestOwnGet"]["error"]["status"], 403)
        self.assertEqual(result["guestOwnGet"]["error"]["code"], "forbidden")
        self.assertFalse(result["guestOwnPut"]["ok"])
        self.assertEqual(result["guestOwnPut"]["error"]["status"], 403)
        self.assertFalse(result["guestPreviewOwnTarget"]["ok"])
        self.assertEqual(result["guestPreviewOwnTarget"]["error"]["status"], 403)
        self.assertFalse(result["guestCopyOwnTarget"]["ok"])
        self.assertEqual(result["guestCopyOwnTarget"]["error"]["status"], 403)
        self.assertEqual(result["guestForeignGet"]["status"], 404)
        self.assertEqual(result["guestUnknownGet"]["status"], 404)
        self.assertEqual(
            {k: v for k, v in result["guestUnknownGet"]["json"]["error"].items() if k != "supportCode"},
            {k: v for k, v in result["guestForeignGet"]["json"]["error"].items() if k != "supportCode"},
        )

        # A session with family on one room and owner on the other still needs
        # owner on both source and target for copy.
        mixed_roles = {(g["deviceId"], g["role"]) for g in result["mixedSession"]}
        self.assertEqual(mixed_roles, {
            (self.tvs[0]["device_id"], "family_remote"),
            (self.tvs[1]["device_id"], "room_owner"),
        })
        self.assertFalse(result["mixedPreviewFamilySource"]["ok"])
        self.assertEqual(result["mixedPreviewFamilySource"]["error"]["status"], 403)
        self.assertFalse(result["mixedPreviewFamilyTarget"]["ok"])
        self.assertEqual(result["mixedPreviewFamilyTarget"]["error"]["status"], 403)

        # Owner edit after family read: revision advances, hidden filtering remains.
        self.assertTrue(result["ownerEdit"]["ok"], result["ownerEdit"])
        self.assertEqual(result["ownerEdit"]["value"]["revision"], 2)
        fam2 = result["familyAfterEdit"]
        self.assertEqual(fam2["status"], 200)
        self.assertEqual(fam2["json"]["revision"], 2)
        self.assertEqual(fam2["json"]["etag"], '"masach-profile-v1:2:family"')
        self.assertEqual(fam2["etag"], '"masach-profile-v1:2:family"')
        visible2 = [app["packageId"] for app in fam2["json"]["visibleApps"]]
        self.assertEqual(visible2, [
            "com.example.synthetic.settings",
            "com.example.synthetic.gallery",
        ])
        self.assertNotIn("com.example.synthetic.player", json.dumps(fam2["json"], ensure_ascii=False))
        self.assertFalse(result["familyAfterEditPut"]["ok"])
        self.assertEqual(result["familyAfterEditPut"]["error"]["status"], 403)

        commits1 = self.assert_commit_schema(actor1)
        commits2 = self.assert_commit_schema(actor2)
        self.assertEqual(len(commits1), 2)
        self.assertEqual(len(commits2), 1)

    # ------------------------------------------------------------------
    # Dropped acknowledgement after TV applies + durable replay recovery
    # ------------------------------------------------------------------
    async def test_dropped_ack_put_reconnect_replay_duplicate_receipt_recovers_and_next_edit_works(self) -> None:
        env = await self.start_env()
        tv1, tv2 = self.tvs
        dropping = DroppingActor(env, tv1, drop_commit_index=1)
        await dropping.connect()
        env.actors.append(dropping)
        actor2 = await env.add_tv_actor(tv2)
        self.actors = [dropping, actor2]

        node_task = asyncio.create_task(self.run_driver("profile_drop_put"))
        await asyncio.wait_for(dropping.drop_event.wait(), timeout=15)
        self.assertEqual(len(dropping.applied_commits), 1)
        dropped_commit = dropping.applied_commits[0]
        self.assertTrue(dropped_commit["dropped"])
        self.assertEqual(dropped_commit["revision"], 1)
        original_commit = next(f for f in dropping.frames if f.get("type") == "profile.commit")
        self.assertEqual(
            env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/ProfileCommitMessage",
                original_commit,
            ),
            [],
        )

        # TV applied locally, then the acknowledgement/connection dropped.
        await dropping.close()
        reconnected = DroppingActor(
            env,
            tv1,
            profile_revision=dropping.profile_revision,
            revision=dropping.revision + 1,
            drop_commit_index=None,
            applied_receipt=dropping.applied_receipt,
            profile_state=dropping.profile_state,
        )
        await reconnected.connect()
        env.actors.append(reconnected)
        result = await asyncio.wait_for(node_task, timeout=60)

        self.assertEqual(result["before"]["derived"]["status"], "valid")
        self.assertEqual(result["before"]["derived"]["revision"], 0)
        # Original HTTP truthfully reports unknown/503; no false success.
        self.assertFalse(result["firstPut"]["ok"])
        self.assertEqual(result["firstPut"]["error"]["status"], 503)
        self.assertEqual(result["firstPut"]["error"]["code"], "device_unavailable")
        self.assertTrue(result["waitReconnect"]["ok"], result["waitReconnect"])
        self.assertEqual(result["waitReconnect"]["profileRevision"], 1)

        # Hub reconciles only after the explicit duplicate:true TV receipt
        # matching the exact durable pending operation/content.
        self.assertTrue(result["hubRecovery"]["ok"], result["hubRecovery"])
        self.assertEqual(result["hubRecovery"]["revision"], 1)
        hub_after = result["hubProfileAfter"]["derived"]
        self.assertEqual(hub_after["status"], "valid")
        self.assertEqual(hub_after["revision"], 1)
        self.assertEqual(hub_after["profile"]["order"], result["firstBody"]["order"])
        self.assertEqual(hub_after["profile"]["hidden"], result["firstBody"]["hidden"])
        self.assertEqual(hub_after["profile"]["nickname"], result["firstBody"]["nickname"])
        self.assertEqual(hub_after["profile"]["roomName"], result["firstBody"]["roomName"])

        # Stale retry cannot overwrite; the room is no longer wedged and a
        # fresh edit with the recovered ETag succeeds at revision 2.
        self.assertFalse(result["retryPut"]["ok"])
        self.assertEqual(result["retryPut"]["error"]["status"], 412)
        self.assertEqual(result["retryPut"]["error"]["code"], "profile_conflict")
        retry_details = result["retryPut"]["error"]["details"]
        self.assertEqual(retry_details["conflictSide"], "target")
        self.assertEqual(retry_details["expectedEtag"], '"masach-profile-v1:0:owner"')
        self.assertEqual(retry_details["currentEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(retry_details["currentRevision"], 1)
        self.assertTrue(result["postRecoverySave"]["ok"], result["postRecoverySave"])
        self.assertTrue(result["postRecoverySave"]["value"]["putDerived"]["valid"])
        self.assertEqual(result["postRecoverySave"]["value"]["putDerived"]["revision"], 2)
        self.assertEqual(result["hubFinal"]["derived"]["revision"], 2)
        self.assertEqual(result["hubFinal"]["derived"]["profile"]["nickname"], "fresh after recovery")

        # Replay reused the exact original requestId/revision/content and the
        # TV answered duplicate:true without reapplying or writing again.
        reconnected_commits = self.assert_commit_schema(reconnected)
        self.assertEqual(len(reconnected_commits), 2)
        replay_commits = [
            c for c in reconnected_commits if c["requestId"] == dropped_commit["requestId"]
        ]
        self.assertEqual(len(replay_commits), 1)
        replay = replay_commits[0]
        self.assertEqual(replay["expectedRevision"], 0)
        self.assertEqual(replay["expectedEtag"], '"masach-profile-v1:0:owner"')
        self.assertEqual(replay["profile"], result["firstBody"])
        self.assertNotEqual(replay["connectionId"], original_commit["connectionId"])
        fresh_commits = [
            c for c in reconnected_commits if c["requestId"] != dropped_commit["requestId"]
        ]
        self.assertEqual(len(fresh_commits), 1)
        self.assertEqual(fresh_commits[0]["expectedRevision"], 1)
        self.assertEqual(fresh_commits[0]["profile"], result["afterRecoveryBody"])

        self.assertEqual(len(reconnected.duplicate_receipts), 1)
        self.assertEqual(reconnected.duplicate_receipts[0]["requestId"], dropped_commit["requestId"])
        self.assertEqual(reconnected.duplicate_receipts[0]["revision"], 1)
        self.assertFalse(any(
            c["requestId"] == dropped_commit["requestId"]
            for c in reconnected.applied_commits
        ))
        self.assertEqual(len(reconnected.applied_commits), 1)
        self.assertEqual(reconnected.applied_commits[0]["profile"], result["afterRecoveryBody"])
        self.assertFalse(dropping.rejected_commits)
        self.assertEqual(len(dropping.applied_commits), 1)
        self.assertEqual(dropping.applied_commits[0]["profile"], result["firstBody"])

        # The other room/TV remains usable and unaffected.
        self.assertTrue(result["tv2Save"]["ok"], result["tv2Save"])
        self.assertEqual(result["tv2Save"]["value"]["putDerived"]["revision"], 1)
        self.assertEqual(len(self.commit_frames(actor2)), 1)
        self.assertEqual(len(self.commit_frames(dropping)), 1)

    async def test_dropped_ack_put_local_diverged_replay_refused_no_stale_overwrite(self) -> None:
        env = await self.start_env()
        tv1, tv2 = self.tvs
        dropping = DroppingActor(env, tv1, drop_commit_index=1)
        await dropping.connect()
        env.actors.append(dropping)
        actor2 = await env.add_tv_actor(tv2)
        self.actors = [dropping, actor2]

        node_task = asyncio.create_task(self.run_driver("profile_drop_put"))
        await asyncio.wait_for(dropping.drop_event.wait(), timeout=15)
        dropped_commit = dropping.applied_commits[0]
        self.assertTrue(dropped_commit["dropped"])

        # Reconnect with a newer local edit after the dropped apply. The TV must
        # refuse to confirm the durable receipt (local state no longer clean).
        await dropping.close()
        reconnected = DroppingActor(
            env,
            tv1,
            profile_revision=dropping.profile_revision,
            revision=dropping.revision + 1,
            drop_commit_index=None,
            applied_receipt=dropping.applied_receipt,
            profile_state=dropping.profile_state,
            local_diverged=True,
        )
        await reconnected.connect()
        env.actors.append(reconnected)
        result = await asyncio.wait_for(node_task, timeout=60)

        self.assertFalse(result["firstPut"]["ok"])
        self.assertEqual(result["firstPut"]["error"]["status"], 503)
        self.assertTrue(result["waitReconnect"]["ok"], result["waitReconnect"])
        self.assertEqual(result["waitReconnect"]["profileRevision"], 1)
        self.assertFalse(result["hubRecovery"]["ok"])
        self.assertEqual(result["hubRecovery"]["revision"], 0)
        hub_after = result["hubProfileAfter"]["derived"]
        self.assertEqual(hub_after["status"], "valid")
        self.assertEqual(hub_after["revision"], 0)
        self.assertEqual(hub_after["profile"]["order"], [])
        self.assertEqual(hub_after["profile"]["nickname"], "")
        # No stale overwrite; room stays fail-closed until a real local-state sync.
        self.assertFalse(result["retryPut"]["ok"])
        self.assertEqual(result["retryPut"]["error"]["status"], 409)
        self.assertEqual(result["retryPut"]["error"]["code"], "profile_locked")
        self.assertFalse(result["postRecoverySave"]["ok"])
        self.assertEqual(result["postRecoverySave"]["error"]["status"], 409)
        self.assertEqual(result["postRecoverySave"]["error"]["code"], "profile_locked")
        self.assertEqual(result["hubFinal"]["derived"]["revision"], 0)
        self.assertEqual(result["hubFinal"]["derived"]["profile"]["order"], [])

        reconnected_commits = self.assert_commit_schema(reconnected)
        self.assertEqual(len(reconnected_commits), 1)
        self.assertEqual(reconnected_commits[0]["requestId"], dropped_commit["requestId"])
        self.assertEqual(reconnected_commits[0]["profile"], result["firstBody"])
        self.assertEqual(reconnected.duplicate_receipts, [])
        self.assertFalse(any(
            c["requestId"] == dropped_commit["requestId"]
            for c in reconnected.applied_commits
        ))
        self.assertEqual(len(reconnected.rejected_commits), 1)
        self.assertEqual(reconnected.rejected_commits[0]["requestId"], dropped_commit["requestId"])
        self.assertTrue(result["tv2Save"]["ok"], result["tv2Save"])
        self.assertEqual(len(self.commit_frames(dropping)), 1)

    async def test_dropped_ack_copy_reconnect_replay_duplicate_receipt_recovers_target(self) -> None:
        env = await self.start_env()
        source_tv, target_tv = self.tvs
        source_actor = await env.add_tv_actor(source_tv)
        target_actor = DroppingActor(env, target_tv, drop_commit_index=2)
        await target_actor.connect()
        env.actors.extend([source_actor, target_actor])
        self.actors = [source_actor, target_actor]

        node_task = asyncio.create_task(self.run_driver("profile_drop_copy"))
        await asyncio.wait_for(target_actor.drop_event.wait(), timeout=15)
        self.assertEqual(len(target_actor.applied_commits), 2)
        self.assertTrue(target_actor.applied_commits[0]["dropped"] is False)
        self.assertTrue(target_actor.applied_commits[1]["dropped"] is True)
        dropped_copy = target_actor.applied_commits[1]
        self.assertEqual(dropped_copy["revision"], 2)
        self.assertEqual(target_actor.profile_revision, 2)
        original_copy_frame = next(
            f for f in target_actor.frames
            if f.get("type") == "profile.commit"
            and f.get("requestId") == dropped_copy["requestId"]
        )

        await target_actor.close()
        reconnected = DroppingActor(
            env,
            target_tv,
            profile_revision=target_actor.profile_revision,
            revision=target_actor.revision + 1,
            drop_commit_index=None,
            applied_receipt=target_actor.applied_receipt,
            profile_state=target_actor.profile_state,
        )
        await reconnected.connect()
        env.actors.append(reconnected)
        result = await asyncio.wait_for(node_task, timeout=60)

        self.assertTrue(result["sourceSave"]["ok"], result["sourceSave"])
        self.assertTrue(result["targetSave"]["ok"], result["targetSave"])
        self.assertTrue(result["preview"]["ok"], result["preview"])
        # Original copy still truthfully fails 503; no false success.
        self.assertFalse(result["firstCopy"]["ok"])
        self.assertEqual(result["firstCopy"]["error"]["status"], 503)
        self.assertEqual(result["firstCopy"]["error"]["code"], "device_unavailable")
        self.assertTrue(result["waitReconnect"]["ok"], result["waitReconnect"])
        self.assertEqual(result["waitReconnect"]["profileRevision"], 2)

        # Hub target recovered to revision 2 with the exact copied proposal.
        self.assertTrue(result["hubRecovery"]["ok"], result["hubRecovery"])
        self.assertEqual(result["hubRecovery"]["revision"], 2)
        target_after = result["targetHubAfter"]["derived"]
        self.assertEqual(target_after["status"], "valid")
        self.assertEqual(target_after["revision"], 2)
        self.assertEqual(target_after["profile"]["order"], [
            "com.example.synthetic.gallery",
            "com.example.synthetic.maps",
            "com.example.synthetic.music",
        ])
        self.assertEqual(target_after["profile"]["hidden"], ["com.example.synthetic.gallery"])
        self.assertEqual(target_after["profile"]["roomName"], target_tv["room_name"])
        self.assertEqual(target_after["profile"]["wallpaperId"], "wallpaper_synthetic_02")
        self.assertEqual(target_after["profile"]["nickname"], "")
        self.assertEqual(result["sourceHubAfter"]["derived"]["revision"], 1)
        self.assertEqual(dropped_copy["profile"]["order"], target_after["profile"]["order"])

        # Stale retry no longer wedges; fresh target edit proceeds at revision 3.
        self.assertFalse(result["retryCopy"]["ok"])
        self.assertEqual(result["retryCopy"]["error"]["status"], 412)
        self.assertEqual(result["retryCopy"]["error"]["code"], "profile_conflict")
        td = result["retryCopy"]["error"]["details"]
        self.assertEqual(td["conflictSide"], "target")
        self.assertEqual(td["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(td["currentEtag"], '"masach-profile-v1:2:owner"')
        self.assertEqual(td["currentRevision"], 2)
        self.assertTrue(result["postRecoverySave"]["ok"], result["postRecoverySave"])
        self.assertEqual(result["postRecoverySave"]["value"]["putDerived"]["revision"], 3)
        self.assertEqual(result["targetFinal"]["derived"]["revision"], 3)
        self.assertEqual(result["targetFinal"]["derived"]["profile"]["nickname"], "fresh after copy recovery")

        # Replay used exact same copy requestId/content; TV sent duplicate:true
        # and did not reapply or install any package.
        reconnected_commits = self.assert_commit_schema(reconnected)
        self.assertEqual(len(reconnected_commits), 2)
        replay_commits = [
            c for c in reconnected_commits
            if c["requestId"] == dropped_copy["requestId"]
        ]
        self.assertEqual(len(replay_commits), 1)
        replay = replay_commits[0]
        self.assertEqual(replay["expectedRevision"], 1)
        self.assertEqual(replay["expectedEtag"], '"masach-profile-v1:1:owner"')
        self.assertEqual(replay["profile"], dropped_copy["profile"])
        self.assertNotEqual(replay["connectionId"], original_copy_frame["connectionId"])
        self.assertEqual(len(reconnected.duplicate_receipts), 1)
        self.assertEqual(reconnected.duplicate_receipts[0]["requestId"], dropped_copy["requestId"])
        self.assertEqual(reconnected.duplicate_receipts[0]["revision"], 2)
        self.assertFalse(any(
            c["requestId"] == dropped_copy["requestId"]
            for c in reconnected.applied_commits
        ))
        self.assertEqual(len(reconnected.rejected_commits), 0)

        # Source TV never received copy/replay commits; source hub/TV unchanged.
        source_commits = self.assert_commit_schema(source_actor)
        self.assertEqual(len(source_commits), 1)
        self.assertEqual(source_commits[0]["expectedRevision"], 0)
        target_commits = self.assert_commit_schema(target_actor)
        self.assertEqual(len(target_commits), 2)


if __name__ == "__main__":
    unittest.main()
