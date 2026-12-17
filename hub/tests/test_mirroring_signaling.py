from __future__ import annotations

import asyncio
import json
import unittest
from pathlib import Path

from hub.mirroring import (
    MIRRORING_PROTOCOL_VERSION,
    SIGNALING_PROTOCOL_VERSION,
    MirroringSignalingStore,
    SessionState,
    SignalingFormatError,
    SignalingStateError,
    install_mirroring_routes,
    validate_candidate_dict,
    validate_sdp,
)
from hub.tests.support import HubEnv


class FakeMonotonicClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


def _sdp(kind: str = "offer", *, extra_lines: tuple[str, ...] = ()) -> str:
    lines = [
        "v=0",
        "o=- 123456789 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "a=ice-ufrag:syntheticUfrag",
        "a=ice-pwd:syntheticPassword0123456789",
        "a=fingerprint:sha-256 " + ":".join(["AA"] * 32),
        "m=video 9 UDP/TLS/RTP/SAVPF 96",
        "c=IN IP4 0.0.0.0",
        "a=mid:0",
        "a=sendonly" if kind == "offer" else "a=recvonly",
        "a=rtcp-mux",
        "a=rtpmap:96 H264/90000",
        *extra_lines,
    ]
    return "\r\n".join(lines) + "\r\n"


def _candidate(
    address: str = "192.168.1.10",
    port: str = "50000",
    *,
    typ: str = "host",
    transport: str = "udp",
    line: str | None = None,
    mid: str | None = "0",
    index: int | None = 0,
) -> dict:
    candidate_line = line or (
        f"candidate:1 1 {transport} 2122260223 {address} {port} typ {typ}"
    )
    return {
        "candidate": candidate_line,
        "sdpMid": mid,
        "sdpMLineIndex": index,
    }


class SignalingValidationAndStoreTest(unittest.TestCase):
    def test_local_candidate_policy_accepts_only_direct_lan_host_paths(self) -> None:
        accepted = [
            _candidate("192.168.1.10"),
            _candidate("10.0.0.5"),
            _candidate("172.16.4.9"),
            _candidate("fd12:3456:789a::5"),
            _candidate("synthetic-device.local"),
        ]
        for item in accepted:
            normalized = validate_candidate_dict(item)
            self.assertEqual(normalized["sdpMLineIndex"], 0)
            self.assertEqual(normalized["sdpMid"], "0")

        rejected = [
            _candidate("8.8.8.8"),
            _candidate("127.0.0.1"),
            _candidate("169.254.10.2"),
            _candidate("100.64.0.1"),
            _candidate("224.0.0.1"),
            _candidate("fe80::1"),
            _candidate("::1"),
            _candidate("example.com"),
            _candidate("localhost"),
            _candidate("192.168.1.10", typ="srflx"),
            _candidate("192.168.1.10", typ="prflx"),
            _candidate("192.168.1.10", typ="relay"),
            _candidate("192.168.1.10", transport="tcp"),
            _candidate("192.168.1.10", port="0"),
            _candidate(
                line="candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host raddr 10.0.0.1 rport 9"
            ),
            _candidate(
                line="candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host tcptype active"
            ),
            {**_candidate(), "sdpMLineIndex": 1},
            {**_candidate(), "extra": "SECRET_SENTINEL"},
            {**_candidate(), "sdpMid": None, "sdpMLineIndex": None},
        ]
        for item in rejected:
            with self.subTest(item=item):
                with self.assertRaises(SignalingFormatError):
                    validate_candidate_dict(item)

    def test_sdp_requires_single_video_dtls_ice_and_local_candidates_only(self) -> None:
        offer = validate_sdp(_sdp("offer"), kind="offer")
        self.assertTrue(offer.startswith("v=0"))
        answer = validate_sdp(
            _sdp(
                "answer",
                extra_lines=(
                    "a=candidate:1 1 udp 2122260223 192.168.1.11 50001 typ host",
                ),
            ),
            kind="answer",
        )
        self.assertIn("a=candidate:", answer)

        bad_cases = [
            _sdp("offer", extra_lines=("m=audio 9 UDP/TLS/RTP/SAVPF 111",)),
            _sdp("offer", extra_lines=("m=application 9 UDP/DTLS/SCTP webrtc-datachannel",)),
            _sdp(
                "offer",
                extra_lines=(
                    "a=candidate:1 1 udp 2122260223 8.8.8.8 50000 typ host",
                ),
            ),
            _sdp(
                "offer",
                extra_lines=(
                    "a=candidate:1 1 udp 2122260223 192.168.1.10 50000 typ srflx",
                ),
            ),
            _sdp("offer").replace("a=fingerprint:sha-256", "x-fingerprint"),
            _sdp("offer").replace("a=ice-ufrag:syntheticUfrag\r\n", ""),
            _sdp("offer").replace("v=0", "v=1", 1),
            _sdp("offer") + "a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:AAAA\r\n",
        ]
        for bad in bad_cases:
            with self.subTest(bad=bad[:120]):
                with self.assertRaises(SignalingFormatError):
                    validate_sdp(bad, kind="offer")

        with self.assertRaises(SignalingFormatError):
            validate_sdp("v=0\r\n", kind="offer")
        with self.assertRaises(SignalingFormatError):
            validate_sdp("x" * 40000, kind="offer")

    def test_store_bounds_offer_answer_candidates_and_clears(self) -> None:
        store = MirroringSignalingStore()
        sid = "session_synthetic_01"
        with self.assertRaises(SignalingStateError):
            store.store_answer(sid, _sdp("answer"))
        with self.assertRaises(SignalingStateError):
            store.add_candidate(sid, "ios", _candidate())
        with self.assertRaises(SignalingStateError):
            store.add_candidate(sid, "tv", _candidate())

        snap = store.store_offer(sid, _sdp("offer"))
        self.assertIsNotNone(snap["offer"])
        self.assertIsNone(snap["answer"])
        self.assertEqual(snap["revision"], 1)
        with self.assertRaises(SignalingStateError):
            store.store_offer(sid, _sdp("offer"))
        with self.assertRaises(SignalingStateError):
            store.add_candidate(sid, "tv", _candidate())

        # Duplicate candidate is idempotent and does not consume the bound.
        duplicate = _candidate()
        first = store.add_candidate(sid, "ios", duplicate)
        second = store.add_candidate(sid, "ios", duplicate)
        self.assertEqual(first["revision"], second["revision"])
        self.assertEqual(len(second["iceCandidates"]["ios"]), 1)

        store.store_answer(sid, _sdp("answer"))
        with self.assertRaises(SignalingStateError):
            store.store_answer(sid, _sdp("answer"))
        for index in range(1, 32):
            store.add_candidate(
                sid, "ios", _candidate(port=str(50000 + index))
            )
        self.assertEqual(len(store.snapshot(sid)["iceCandidates"]["ios"]), 32)
        with self.assertRaises(SignalingStateError):
            store.add_candidate(sid, "ios", _candidate(port="60000"))

        store.retain({"other_session"})
        self.assertIsNone(store.snapshot(sid))
        self.assertEqual(store.session_count(), 0)
        store.store_offer(sid, _sdp("offer"))
        store.clear(sid)
        self.assertIsNone(store.snapshot(sid))


class MirroringSignalingDisabledTest(unittest.IsolatedAsyncioTestCase):
    async def test_default_hub_does_not_register_signaling_routes(self) -> None:
        env = HubEnv()
        await env.start()
        try:
            tv = await env.enroll_tv("סלון")
            owner = await env.pair_browser(tv, "room_owner")
            status, body, _, _ = await env.request(
                "POST",
                f"/v1/devices/{tv['device_id']}/mirroring/sessions/not_a_session/signaling/offer",
                cookie=owner["cookie"],
                origin=env.config.public_origin,
                csrf=owner["csrf"],
                json_body={
                    "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                    "type": "offer",
                    "sdp": _sdp("offer"),
                },
            )
            self.assertEqual(status, 404, body)
            status, body, _, _ = await env.request(
                "GET",
                "/v1/tv/mirroring/sessions/not_a_session/signaling",
                ssl_ctx=tv["ssl"],
            )
            self.assertEqual(status, 404, body)
        finally:
            await env.stop()


class MirroringSignalingRoutesTest(unittest.IsolatedAsyncioTestCase):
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

    async def _active(self, *, device_id: str | None = None, tv: dict | None = None, who: dict | None = None):
        tv = tv or self.tv
        who = who or self.owner
        did = device_id or tv["device_id"]
        status, created, _, _ = await self._create(device_id=did, who=who)
        self.assertEqual(status, 201, created)
        sid = created["sessionId"]
        status, body, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{did}/mirroring/sessions/{sid}/consent",
            who=who,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True},
        )
        self.assertEqual(status, 200, body)
        status, body, _, _ = await self._tv(
            "POST",
            f"/v1/tv/mirroring/sessions/{sid}/approve",
            tv=tv,
            json_body={
                "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 200, body)
        status, started, _, _ = await self._phone(
            "POST",
            f"/v1/devices/{did}/mirroring/sessions/{sid}/start",
            who=who,
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 200, started)
        return sid, created["identity"], started

    async def test_signaling_requires_authentication_exact_binding_and_active_session(self) -> None:
        did = self.tv["device_id"]
        phone_base = f"/v1/devices/{did}/mirroring/sessions"
        tv_base = "/v1/tv/mirroring/sessions"

        status, body, _, _ = await self.env.request(
            "GET", f"{phone_base}/missing/signaling"
        )
        self.assertEqual(status, 401, body)
        status, body, _, _ = await self.env.request(
            "GET", f"{tv_base}/missing/signaling"
        )
        self.assertEqual(status, 401, body)

        status, created, _, _ = await self._create()
        self.assertEqual(status, 201, created)
        sid = created["sessionId"]
        phone_offer = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "type": "offer",
            "sdp": _sdp("offer"),
        }
        tv_answer = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "type": "answer",
            "sdp": _sdp("answer"),
        }

        # Pending approval session cannot expose or accept signaling.
        status, body, _, _ = await self._phone("GET", f"{phone_base}/{sid}/signaling")
        self.assertEqual(status, 409, body)
        status, body, _, _ = await self._tv("GET", f"{tv_base}/{sid}/signaling")
        self.assertEqual(status, 409, body)
        status, body, _, _ = await self._phone(
            "POST", f"{phone_base}/{sid}/signaling/offer", json_body=phone_offer
        )
        self.assertEqual(status, 409, body)
        status, body, _, _ = await self._tv(
            "POST", f"{tv_base}/{sid}/signaling/answer", json_body=tv_answer
        )
        self.assertEqual(status, 409, body)

        # Both approvals alone (READY) are still not enough; start is required.
        status, body, _, _ = await self._phone(
            "POST",
            f"{phone_base}/{sid}/consent",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION, "consent": True},
        )
        self.assertEqual(status, 200, body)
        status, body, _, _ = await self._tv(
            "POST",
            f"{tv_base}/{sid}/approve",
            json_body={
                "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 200, body)
        status, body, _, _ = await self._phone("GET", f"{phone_base}/{sid}/signaling")
        self.assertEqual(status, 409, body)
        status, body, _, _ = await self._tv("GET", f"{tv_base}/{sid}/signaling")
        self.assertEqual(status, 409, body)
        status, started, _, _ = await self._phone(
            "POST",
            f"{phone_base}/{sid}/start",
            json_body={"protocolVersion": MIRRORING_PROTOCOL_VERSION},
        )
        self.assertEqual(status, 200, started)

        # Role and exact phone/TV identity binding.
        for who in (self.family, self.guest, await self.env.pair_browser(self.tv, "room_owner")):
            status, body, _, _ = await self._phone(
                "GET", f"{phone_base}/{sid}/signaling", who=who
            )
            self.assertIn(status, (403, 404), body)
        status, body, _, _ = await self._phone(
            "GET", f"{tv_base}/{sid}/signaling"
        )
        self.assertEqual(status, 401, body)
        status, body, _, _ = await self._tv("GET", f"{phone_base}/{sid}/signaling")
        self.assertEqual(status, 401, body)
        status, body, _, _ = await self._phone(
            "GET", f"{phone_base}/{sid}/signaling", origin=None, csrf=None
        )
        self.assertEqual(status, 200, body)  # GET is read-only and needs only cookie.
        status, body, _, _ = await self._phone(
            "POST",
            f"{phone_base}/{sid}/signaling/offer",
            json_body=phone_offer,
            origin=None,
        )
        self.assertEqual(status, 403, body)
        status, body, _, _ = await self._phone(
            "POST",
            f"{phone_base}/{sid}/signaling/offer",
            json_body=phone_offer,
            csrf=None,
        )
        self.assertEqual(status, 403, body)

        tv2 = await self.env.enroll_tv("חדר", instance_id="instance_tv_0002")
        status, body, _, _ = await self._tv(
            "GET", f"{tv_base}/{sid}/signaling", tv=tv2
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._tv(
            "POST", f"{tv_base}/{sid}/signaling/answer", tv=tv2, json_body=tv_answer
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone("GET", f"{phone_base}/missing/signaling")
        self.assertEqual(status, 404, body)

    async def test_offer_answer_ice_exchange_bounds_and_validation(self) -> None:
        did = self.tv["device_id"]
        sid, _, _ = await self._active()
        phone_base = f"/v1/devices/{did}/mirroring/sessions/{sid}/signaling"
        tv_base = f"/v1/tv/mirroring/sessions/{sid}/signaling"

        status, initial, _, _ = await self._phone("GET", phone_base)
        self.assertEqual(status, 200, initial)
        self.assertEqual(initial["protocolVersion"], SIGNALING_PROTOCOL_VERSION)
        self.assertIsNone(initial["offer"])
        self.assertIsNone(initial["answer"])
        self.assertEqual(initial["iceCandidates"], {"ios": [], "tv": []})

        offer_body = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "type": "offer",
            "sdp": _sdp("offer"),
        }
        status, snap, _, _ = await self._phone(
            "POST", phone_base + "/offer", json_body=offer_body
        )
        self.assertEqual(status, 200, snap)
        self.assertEqual(snap["offer"], offer_body["sdp"])
        self.assertEqual(snap["revision"], 1)
        status, tv_view, _, _ = await self._tv("GET", tv_base)
        self.assertEqual(status, 200, tv_view)
        self.assertEqual(tv_view["offer"], offer_body["sdp"])
        status, body, _, _ = await self._phone(
            "POST", phone_base + "/offer", json_body=offer_body
        )
        self.assertEqual(status, 409, body)

        # TV cannot supply candidates before the answer; phone can trickle offer ICE.
        status, body, _, _ = await self._tv(
            "POST",
            tv_base + "/candidates",
            json_body={
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "candidate": _candidate(),
            },
        )
        self.assertEqual(status, 409, body)
        ios_candidate = _candidate("192.168.1.20", "51000")
        status, snap, _, _ = await self._phone(
            "POST",
            phone_base + "/candidates",
            json_body={
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "candidate": ios_candidate,
            },
        )
        self.assertEqual(status, 200, snap)
        self.assertEqual(len(snap["iceCandidates"]["ios"]), 1)
        status, dup, _, _ = await self._phone(
            "POST",
            phone_base + "/candidates",
            json_body={
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "candidate": ios_candidate,
            },
        )
        self.assertEqual(status, 200, dup)
        self.assertEqual(dup["revision"], snap["revision"])

        answer_body = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "type": "answer",
            "sdp": _sdp("answer"),
        }
        status, snap, _, _ = await self._tv(
            "POST", tv_base + "/answer", json_body=answer_body
        )
        self.assertEqual(status, 200, snap)
        self.assertEqual(snap["answer"], answer_body["sdp"])
        status, body, _, _ = await self._tv(
            "POST", tv_base + "/answer", json_body=answer_body
        )
        self.assertEqual(status, 409, body)
        status, phone_view, _, _ = await self._phone("GET", phone_base)
        self.assertEqual(status, 200, phone_view)
        self.assertEqual(phone_view["answer"], answer_body["sdp"])

        for addr in ("fd12:3456:789a::9", "synthetic-tv.local"):
            status, snap, _, _ = await self._tv(
                "POST",
                tv_base + "/candidates",
                json_body={
                    "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                    "candidate": _candidate(addr, "52000"),
                },
            )
            self.assertEqual(status, 200, (addr, snap))
        self.assertEqual(len(snap["iceCandidates"]["tv"]), 2)

        bad_bodies = [
            # Extra keys and unknown fields are closed and never echoed.
            {**offer_body, "media": "SECRET_SENTINEL"},
            {**offer_body, "type": "answer"},
            {**offer_body, "protocolVersion": "1.0"},
            {"protocolVersion": SIGNALING_PROTOCOL_VERSION, "type": "offer"},
            # Audio / application media and non-local SDP candidates fail closed.
            {
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "type": "offer",
                "sdp": _sdp("offer", extra_lines=("m=audio 9 UDP/TLS/RTP/SAVPF 111",)),
            },
            {
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "type": "offer",
                "sdp": _sdp(
                    "offer",
                    extra_lines=(
                        "a=candidate:1 1 udp 2122260223 8.8.8.8 50000 typ host",
                    ),
                ),
            },
        ]
        for bad in bad_bodies:
            status, body, _, _ = await self._phone(
                "POST", phone_base + "/offer", json_body=bad
            )
            self.assertEqual(status, 400, (bad.keys(), body))
            self.assertNotIn("SECRET_SENTINEL", json.dumps(body, ensure_ascii=False))

        bad_candidates = [
            _candidate("8.8.8.8"),
            _candidate("127.0.0.1"),
            _candidate("169.254.1.2"),
            _candidate("fe80::1"),
            _candidate("192.168.1.2", typ="relay"),
            _candidate("192.168.1.2", typ="srflx"),
            _candidate("192.168.1.2", transport="tcp"),
            {**_candidate(), "sdpMLineIndex": 1},
            {**_candidate(), "media": "SECRET_SENTINEL"},
        ]
        for bad in bad_candidates:
            status, body, _, _ = await self._tv(
                "POST",
                tv_base + "/candidates",
                json_body={
                    "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                    "candidate": bad,
                },
            )
            self.assertEqual(status, 400, (bad, body))
            self.assertNotIn("SECRET_SENTINEL", json.dumps(body, ensure_ascii=False))

        # Duplicate JSON keys, wrong content type, oversized SDP/body and too-long candidate.
        dup_raw = json.dumps(offer_body, separators=(",", ":")).replace(
            '"type":"offer"', '"type":"offer","type":"offer"'
        ).encode()
        status, body, _, _ = await self._phone(
            "POST",
            phone_base + "/offer",
            raw_data=dup_raw,
            content_type="application/json",
        )
        self.assertEqual(status, 400, body)
        status, body, _, _ = await self._phone(
            "POST",
            phone_base + "/offer",
            raw_data=json.dumps(offer_body).encode(),
            content_type="text/plain",
        )
        self.assertEqual(status, 415, body)
        oversized_sdp = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "type": "offer",
            "sdp": _sdp("offer") + "a=" + "x" * 33000,
        }
        status, body, _, _ = await self._phone(
            "POST", phone_base + "/offer", json_body=oversized_sdp
        )
        self.assertEqual(status, 413, body)
        too_large_body = json.dumps(
            {
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "type": "offer",
                "sdp": "x" * 50000,
            }
        ).encode()
        status, body, _, _ = await self._phone(
            "POST",
            phone_base + "/offer",
            raw_data=too_large_body,
            content_type="application/json",
        )
        self.assertEqual(status, 413, body)
        long_candidate = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "candidate": _candidate(line="candidate:1 1 udp 1 192.168.1.2 5000 typ host " + "a" * 1100),
        }
        status, body, _, _ = await self._tv(
            "POST", tv_base + "/candidates", json_body=long_candidate
        )
        self.assertEqual(status, 413, body)

        # Candidate cap is per party.
        tv_candidates = [
            json.loads(json.dumps(_candidate("192.168.1.30", str(53000 + index))))
            for index in range(30)
        ]
        for item in tv_candidates:
            status, body, _, _ = await self._tv(
                "POST",
                tv_base + "/candidates",
                json_body={
                    "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                    "candidate": item,
                },
            )
            self.assertEqual(status, 200, body)
        status, body, _, _ = await self._tv(
            "POST",
            tv_base + "/candidates",
            json_body={
                "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                "candidate": _candidate("192.168.1.40", "54000"),
            },
        )
        self.assertEqual(status, 413, body)

    async def test_teardown_expiry_logout_revoke_and_room_isolation_clear_signaling(self) -> None:
        did = self.tv["device_id"]
        phone_base = f"/v1/devices/{did}/mirroring/sessions"
        tv_base = "/v1/tv/mirroring/sessions"
        offer_body = {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "type": "offer",
            "sdp": _sdp("offer"),
        }

        async def seed(sid: str, *, who: dict | None = None) -> None:
            status, body, _, _ = await self._phone(
                "POST",
                f"{phone_base}/{sid}/signaling/offer",
                who=who,
                json_body=offer_body,
            )
            self.assertEqual(status, 200, body)
            self.assertIsNotNone(self.service.signaling.snapshot(sid))

        # Explicit teardowns from either side clear stored signaling immediately.
        cases = [
            ("phone", "stop"),
            ("tv", "stop"),
            ("phone", "lock"),
            ("tv", "lock"),
            ("phone", "disconnect"),
            ("tv", "disconnect"),
            ("phone", "media-disconnect"),
            ("tv", "media-disconnect"),
            ("phone", "permission-revoked"),
            ("tv", "permission-revoked"),
            ("phone", "revoke"),
        ]
        for actor, action in cases:
            with self.subTest(actor=actor, action=action):
                sid, _, _ = await self._active()
                await seed(sid)
                body = {"protocolVersion": MIRRORING_PROTOCOL_VERSION}
                if actor == "phone":
                    status, stopped, _, _ = await self._phone(
                        "POST", f"{phone_base}/{sid}/{action}", json_body=body
                    )
                else:
                    status, stopped, _, _ = await self._tv(
                        "POST", f"{tv_base}/{sid}/{action}", json_body=body
                    )
                self.assertEqual(status, 200, stopped)
                self.assertEqual(stopped["state"], "stopped")
                self.assertIsNone(self.service.signaling.snapshot(sid))
                status, body, _, _ = await self._phone(
                    "GET", f"{phone_base}/{sid}/signaling"
                )
                self.assertEqual(status, 409, body)
                status, body, _, _ = await self._tv(
                    "POST",
                    f"{tv_base}/{sid}/signaling/answer",
                    json_body={
                        "protocolVersion": SIGNALING_PROTOCOL_VERSION,
                        "type": "answer",
                        "sdp": _sdp("answer"),
                    },
                )
                self.assertEqual(status, 409, body)

        # Expiry without probes clears signaling and stops session.
        sid, _, _ = await self._active()
        await seed(sid)
        self.clock.advance(5.1)
        status, body, _, _ = await self._phone("GET", f"{phone_base}/{sid}/signaling")
        self.assertEqual(status, 409, body)
        self.assertIsNone(self.service.signaling.snapshot(sid))
        status, snap, _, _ = await self._phone("GET", f"{phone_base}/{sid}")
        self.assertEqual(status, 200, snap)
        self.assertEqual(snap["state"], "stopped")
        self.assertEqual(snap["stopReason"], "authorization_timeout")

        # Logout invalidates the exact owner binding and clears signaling.
        sid, _, _ = await self._active()
        await seed(sid)
        status, body, _, _ = await self._phone("DELETE", "/v1/session")
        self.assertEqual(status, 200, body)
        tv2_sid = sid
        for _ in range(200):
            snap = self.service.signaling.snapshot(tv2_sid)
            if snap is None:
                break
            await asyncio.sleep(0.01)
        self.assertIsNone(self.service.signaling.snapshot(tv2_sid))
        status, body, _, _ = await self._tv("GET", f"{tv_base}/{tv2_sid}/signaling")
        self.assertEqual(status, 409, body)

        # Re-pair owner for cross-room isolation and grant revoke checks.
        owner2 = await self.env.pair_browser(self.tv, "room_owner")
        sid, _, _ = await self._active(who=owner2)
        await seed(sid, who=owner2)
        status, body, _, _ = await self._tv(
            "DELETE", f"/v1/devices/{did}/grants/{owner2['grant']['grantId']}"
        )
        self.assertEqual(status, 200, body)
        for _ in range(200):
            if self.service.signaling.snapshot(sid) is None:
                break
            await asyncio.sleep(0.01)
        self.assertIsNone(self.service.signaling.snapshot(sid))
        status, body, _, _ = await self._phone(
            "GET", f"{phone_base}/{sid}/signaling", who=owner2
        )
        self.assertEqual(status, 401, body)

        # Two rooms cannot read or write each other's signaling.
        other_owner = await self.env.pair_browser(self.tv, "room_owner")
        sid1, _, _ = await self._active(who=other_owner)
        tv2 = await self.env.enroll_tv("חדר", instance_id="instance_tv_0002")
        owner_room2 = await self.env.pair_browser(tv2, "room_owner")
        sid2, _, _ = await self._active(
            device_id=tv2["device_id"], tv=tv2, who=owner_room2
        )
        self.assertNotEqual(sid1, sid2)
        status, body, _, _ = await self._tv(
            "GET", f"{tv_base}/{sid1}/signaling", tv=tv2
        )
        self.assertEqual(status, 404, body)
        status, body, _, _ = await self._phone(
            "GET",
            f"/v1/devices/{did}/mirroring/sessions/{sid1}/signaling",
            who=owner_room2,
        )
        self.assertIn(status, (403, 404), body)
        self.assertIsNone(self.service.signaling.snapshot(sid2))

    async def test_signaling_source_has_no_logging_persistence_or_media(self) -> None:
        root = Path(__file__).resolve().parents[1] / "mirroring"
        signaling_source = (root / "signaling.py").read_text(encoding="utf-8")
        routes_source = (root / "routes.py").read_text(encoding="utf-8")
        for source in (signaling_source, routes_source):
            for forbidden in (
                "import logging",
                "logging.",
                "print(",
                "base64",
                "imageBase64",
                "sqlite3",
                "localStorage",
                "MediaRecorder",
            ):
                self.assertNotIn(forbidden, source)
        self.assertIn("MirroringSignalingStore", signaling_source)
        shared = [
            Path(__file__).resolve().parents[2] / "hub" / name
            for name in ("server.py", "web.py", "service.py")
        ]
        for path in shared:
            source = path.read_text(encoding="utf-8")
            self.assertNotIn("install_mirroring_routes", source)
            self.assertNotIn("handle_phone_signaling", source)
            self.assertNotIn("handle_tv_signaling", source)


if __name__ == "__main__":
    unittest.main()
