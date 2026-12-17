from __future__ import annotations

import asyncio
import hashlib
import json
import ssl
import logging
import unittest
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import serialization

from hub.config import Timing, DEFAULT_CONTRACTS_DIR
from hub.crypto import pairing_transcript
from hub.links import validate_link_url
from hub.tests.support import (
    HubEnv, COOKIE_NAME, default_capabilities, gen_key_jwk, sign_proof,
    hello_payload, heartbeat_payload, home_state, modal_state, paused_state,
    state_payload,
)
from hub.util import validate_update_state_semantic


class LinkPolicyTest(unittest.TestCase):
    def test_all_policy_cases(self) -> None:
        cases = json.loads((DEFAULT_CONTRACTS_DIR / "fixtures" / "policy-cases.json").read_text(encoding="utf-8"))
        for url in cases["linkUrls"]["valid"]:
            ok, why = validate_link_url(url)
            self.assertTrue(ok, f"valid rejected {url!r}: {why}")
        for url in cases["linkUrls"]["invalid"]:
            ok, why = validate_link_url(url)
            self.assertFalse(ok, f"invalid accepted {url!r}: {why}")

    def test_timing_defaults_match_contract_constants(self) -> None:
        c = json.loads((DEFAULT_CONTRACTS_DIR / "policies" / "constants.json").read_text(encoding="utf-8"))
        t = Timing()
        self.assertEqual(t.session_idle_seconds, c["session"]["idleTimeoutSeconds"])
        self.assertEqual(t.session_absolute_seconds, c["session"]["absoluteTimeoutSeconds"])
        self.assertEqual(t.pairing_ttl_seconds, c["pairing"]["codeTtlSeconds"])
        self.assertEqual(t.pairing_max_attempts, c["pairing"]["maxCumulativeAttempts"])
        self.assertEqual(t.challenge_ttl_seconds, c["pairing"]["challengeTtlSeconds"])
        self.assertEqual(t.heartbeat_interval_seconds, c["wss"]["heartbeatIntervalSeconds"])
        self.assertEqual(t.heartbeat_timeout_seconds, c["wss"]["heartbeatUnavailableAfterSeconds"])
        self.assertEqual(t.command_expiry_ms, c["wss"]["commandExpiryMs"])
        self.assertEqual(t.open_link_expiry_ms, c["wss"]["openLinkStartExpiryMs"])
        self.assertEqual(t.update_command_expiry_ms, c["wss"]["updateCommandExpiryMs"])
        self.assertEqual(t.dedupe_window_seconds, c["wss"]["dedupeWindowSeconds"])
        self.assertEqual(t.guest_receipt_seconds, c["session"]["guestReceipt"]["retentionSeconds"])
        self.assertEqual(t.recovery_grace_seconds, c["pairing"]["renewal"]["rotationRecoveryGraceSeconds"])


class TransportSecurityTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_static_same_origin_and_headers(self) -> None:
        status, body, headers, _ = await self.env.request("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn("synthetic ui", body)
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        csp = headers.get("Content-Security-Policy", "")
        self.assertIn("default-src 'self'", csp)
        self.assertIn("script-src 'self'", csp)
        self.assertNotIn("Access-Control-Allow-Origin", headers)
        self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")
        status, body, headers, _ = await self.env.request("GET", "/pair")
        self.assertEqual(status, 200)
        self.assertIn("pair synthetic", body)
        # Fixed pairing URL carries no query fragment or secret.
        status, body, headers, _ = await self.env.request("GET", "/pair?code=12345678")
        self.assertEqual(status, 400)
        self.assertEqual(body["error"]["code"], "invalid_request")
        self.assertNotIn("12345678", json.dumps(body, ensure_ascii=False))
        # Static traversal cannot escape remote_dir.
        (self.env.root / "secret.txt").write_text("TOP SECRET", encoding="utf-8")
        status, body, headers, _ = await self.env.request("GET", "/..%2Fsecret.txt")
        self.assertEqual(status, 404)
        self.assertNotIn("TOP SECRET", json.dumps(body, ensure_ascii=False))
        status, _, _, _ = await self.env.request("POST", "/app.js", json_body={"x": 1})
        self.assertEqual(status, 405)

    async def test_host_origin_cors_and_fail_closed_routes(self) -> None:
        status, body, headers, _ = await self.env.request("GET", "/", headers={"Host": "evil.example"})
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "host_not_allowed")
        status, body, headers, _ = await self.env.request("GET", "/", origin="https://evil.example")
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, headers, _ = await self.env.request("OPTIONS", "/v1/session")
        self.assertEqual(status, 405)
        self.assertNotIn("Access-Control-Allow-Origin", headers)
        self.assertEqual(body["error"]["code"], "method_not_allowed")
        for method, path in [
            ("GET", "/v1/nope"),
            ("GET", "/v1/console/invitations"),
            ("POST", "/v1/console/invitations"),
        ]:
            status, body, headers, _ = await self.env.request(method, path)
            self.assertEqual(status, 404, (method, path, status, body))
            self.assertEqual(body["error"]["code"], "not_found")
            self.assertEqual(headers.get("Cache-Control"), "no-store")
        # 2.2 transfer routes are registered but fail closed without identity;
        # wrong methods/paths still return generic JSON errors, never media.
        for method, path, expected_status, expected_code in [
            ("GET", "/v1/devices/dev_synthetic_0001/transfers", 405, "method_not_allowed"),
            ("POST", "/v1/devices/dev_synthetic_0001/transfers", 401, "unauthenticated"),
            ("GET", "/v1/transfers/transfer_synthetic_0001", 401, "unauthenticated"),
            ("PUT", "/v1/transfers/transfer_synthetic_0001", 401, "unauthenticated"),
            ("DELETE", "/v1/transfers/transfer_synthetic_0001", 401, "unauthenticated"),
            ("POST", "/v1/transfers/transfer_synthetic_0001/complete", 401, "unauthenticated"),
            ("GET", "/v1/transfers/transfer_synthetic_0001/content", 401, "unauthenticated"),
            ("POST", "/v1/devices/dev_synthetic_0001/transfers/unknown", 404, "not_found"),
        ]:
            status, body, headers, _ = await self.env.request(method, path)
            self.assertEqual(status, expected_status, (method, path, status, body))
            self.assertEqual(body["error"]["code"], expected_code)
            self.assertEqual(headers.get("Cache-Control"), "no-store")
        # Network listener never accepts console session header as auth.
        status, body, _, _ = await self.env.request(
            "POST", "/v1/console/invitations",
            headers={"X-Masach-Console-Session": self.env.console_token},
            json_body={"protocolVersion": "1.0", "roomName": "חדר"},
        )
        self.assertEqual(status, 404)
        # Wrong method on known path is JSON 405 without CORS.
        status, body, headers, _ = await self.env.request("POST", "/v1/session")
        self.assertEqual(status, 405)
        self.assertEqual(body["error"]["code"], "method_not_allowed")
        self.assertNotIn("Access-Control-Allow-Origin", headers)

    async def test_console_auth_and_invitation_contract(self) -> None:
        status, body, _ = await self.env.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": "סלון",
        }, token="wrong-token")
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "unauthenticated")
        status, body, headers = await self.env.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": "סלון בדיקה",
        })
        self.assertEqual(status, 201)
        self.assertEqual(self.env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/ConsoleInvitationResponse", body
        ), [])
        self.assertRegex(body["code"], r"^[0-9]{8}$")
        self.assertEqual(body["maxAttempts"], 5)
        status, body, _ = await self.env.console("GET", "/v1/console/does-not-exist")
        self.assertEqual(status, 404)
        self.assertEqual(body["error"]["code"], "not_found")
        # Invalid body and wrong media type fail closed.
        status, body, _ = await self.env.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": "\x01bad",
        })
        self.assertEqual(status, 400)
        status, body, _, _ = await self.env.request(
            "POST", "/v1/pairings/challenges", raw_data=b"x", content_type="text/plain",
            origin=self.env.config.public_origin,
        )
        self.assertEqual(status, 415)

    async def test_payload_limit_and_fail_closed_config(self) -> None:
        # Oversized JSON body fails closed with 413 JSON error.
        big = b'{"protocolVersion":"1.0","purpose":"' + (b"x" * 70000) + b'"}'
        status, body, headers, _ = await self.env.request(
            "POST", "/v1/pairings/challenges", raw_data=big,
            content_type="application/json", origin=self.env.config.public_origin,
        )
        self.assertEqual(status, 413)
        self.assertEqual(body["error"]["code"], "payload_too_large")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        # Missing TLS material fails before starting any listener or data dir.
        import tempfile
        from pathlib import Path
        from hub.config import HubConfig
        from hub.server import HubServer
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            cfg = HubConfig(
                public_origin="https://localhost:9443",
                bind_hosts=("127.0.0.1",),
                bind_port=9443,
                data_dir=root / "data",
                tls_cert=root / "missing.crt",
                tls_key=root / "missing.key",
            )
            with self.assertRaises(RuntimeError):
                HubServer(cfg)
            self.assertFalse((root / "data").exists())
        with self.assertRaises(ValueError):
            HubConfig(public_origin="http://localhost:9443", bind_hosts=("127.0.0.1",), bind_port=9443, data_dir="/tmp/x")
        with self.assertRaises(ValueError):
            HubConfig(public_origin="https://localhost:9443", bind_hosts=("0.0.0.0",), bind_port=9443, data_dir="/tmp/x")

    async def test_audit_retention_sweep(self) -> None:
        from datetime import timedelta
        from hub.util import iso, now_dt, make_id
        old_ts = iso(now_dt() - timedelta(days=8))
        new_ts = iso(now_dt())
        old_id = make_id("act")
        self.env.server.store.execute(
            "INSERT INTO audit(occurred_at, action_id, action_type, result) VALUES(?,?,?,?)",
            (old_ts, old_id, "pairing.challenge", "ok"),
        )
        keep_id = make_id("act")
        self.env.server.store.execute(
            "INSERT INTO audit(occurred_at, action_id, action_type, result) VALUES(?,?,?,?)",
            (new_ts, keep_id, "session.create", "ok"),
        )
        await self.env.server.hub.sweep()
        ids = {r["action_id"] for r in self.env.server.store.fetchall("SELECT action_id FROM audit")}
        self.assertIn(keep_id, ids)
        self.assertNotIn(old_id, ids)

    async def test_invitation_rate_limit(self) -> None:
        env = HubEnv(timing=Timing(invitation_rate_limit=1, pairing_rate_window_seconds=60))
        await env.start()
        try:
            body = {"protocolVersion": "1.0", "roomName": "חדר"}
            status1, _p1, _ = await env.console("POST", "/v1/console/invitations", json_body=body)
            self.assertEqual(status1, 201)
            status2, p2, headers = await env.console("POST", "/v1/console/invitations", json_body=body)
            self.assertEqual(status2, 429)
            self.assertEqual(p2["error"]["code"], "rate_limited")
            self.assertIn("Retry-After", headers)
            audits = env.server.store.fetchall("SELECT action_type, result FROM audit WHERE action_type='rate_limit'")
            self.assertTrue(audits)
        finally:
            await env.stop()


class PairingEnrollmentTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_console_enrollment_atomic_once_and_replay(self) -> None:
        env = self.env
        status, inv, _ = await env.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": "סלון סינתטי",
        })
        self.assertEqual(status, 201)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/ConsoleInvitationResponse", inv), [])
        # Private JWK field rejected by schema.
        key, jwk = gen_key_jwk()
        status, ch, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "tv_claim",
        })
        self.assertEqual(status, 201)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/PairingChallengeResponse", ch), [])
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], inv["code"])
        proof = sign_proof(key, transcript)
        bad_jwk = dict(jwk, d="synthetic-private-field-not-allowed")
        status, body, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
            "protocolVersion": "1.0", "kind": "tv", "code": inv["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": bad_jwk, "proof": proof,
        })
        self.assertEqual(status, 400)
        self.assertEqual(body["error"]["code"], "invalid_request")
        # Wrong proof fails without revealing code, burns challenge attempt.
        status, body, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
            "protocolVersion": "1.0", "kind": "tv", "code": inv["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": jwk,
            "proof": sign_proof(key, b"wrong transcript"),
        })
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "pairing_failed")
        self.assertNotIn(inv["code"], json.dumps(body, ensure_ascii=False))
        # Valid claim on same challenge (proof failed did not consume challenge).
        status, claim, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
            "protocolVersion": "1.0", "kind": "tv", "code": inv["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": jwk, "proof": proof,
            "tvInfo": {"versionName": "2.0.0", "versionCode": 3, "channel": "stable", "gitRevision": "abcdef0"},
        })
        self.assertEqual(status, 202)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/PairingClaimPendingResponse", claim), [])
        self.assertEqual(claim["kind"], "tv")
        self.assertEqual(claim["status"], "pending_console_approval")
        self.assertNotIn(inv["code"], json.dumps(claim, ensure_ascii=False))
        # Pending status has no cookie and no enrollment.
        status, st, headers, set_cookies = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
        )
        self.assertEqual(status, 200)
        self.assertEqual(st["status"], "pending_console_approval")
        self.assertEqual(set_cookies, [])
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/PairingClaimStatusPending", st), [])
        # Wrong poll secret rejected.
        status, body, _, _ = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": "x" * 43},
        )
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "pairing_failed")
        # Console sees claim metadata but no code/secret.
        status, pending, _ = await env.console("GET", "/v1/console/pairing-claims")
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/ConsolePendingClaimsResponse", pending), [])
        list_json = json.dumps(pending, ensure_ascii=False)
        self.assertNotIn(claim["pollSecret"], list_json)
        self.assertNotIn(inv["code"], list_json)
        self.assertEqual(pending["claims"][0]["claimId"], claim["claimId"])
        # Wrong verification number rejected.
        status, body, _ = await env.console(
            "POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision",
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": "000000" if claim["verificationNumber"] != "000000" else "111111",
            },
        )
        self.assertEqual(status, 400)
        # Approve once.
        status, dec, _ = await env.console(
            "POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision",
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(dec["status"], "approved")
        self.assertIsNone(dec["grantId"])
        # Second approval conflicts.
        status, body, _ = await env.console(
            "POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision",
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
            },
        )
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "pairing_conflict")
        # Enrollment delivered once.
        status, st, _, set_cookies = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
        )
        self.assertEqual(status, 200)
        self.assertEqual(st["status"], "approved")
        self.assertEqual(set_cookies, [])
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/PairingClaimStatusApprovedTv", st), [])
        enrollment = st["enrollment"]
        cert = x509.load_pem_x509_certificate(enrollment["certificateChainPem"][0].encode("ascii"))
        fp = hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()
        self.assertEqual(fp, enrollment["certificateFingerprintSha256"])
        status, st2, _, _ = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
        )
        self.assertEqual(status, 200)
        self.assertEqual(st2["status"], "consumed")
        # Replaying consumed code or challenge rejected.
        status, body, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
            "protocolVersion": "1.0", "kind": "tv", "code": inv["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": jwk, "proof": proof,
        })
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "pairing_failed")

    async def test_tv_claim_attempt_limit_and_code_expiry(self) -> None:
        env = HubEnv(timing=Timing(pairing_ttl_seconds=1.2, challenge_ttl_seconds=1.2,
                                   invitation_rate_limit=10, pairing_claim_rate=100))
        await env.start()
        try:
            key, jwk = gen_key_jwk()
            status, inv, _ = await env.console("POST", "/v1/console/invitations", json_body={
                "protocolVersion": "1.0", "roomName": "חדר",
            })
            self.assertEqual(status, 201)
            # Expired invitation/code.
            status, ch, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
                "protocolVersion": "1.0", "purpose": "tv_claim",
            })
            await asyncio.sleep(1.35)
            status, body, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
                "protocolVersion": "1.0", "kind": "tv", "code": inv["code"],
                "challengeId": ch["challengeId"], "clientPublicKey": jwk,
                "proof": sign_proof(key, pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], inv["code"])),
            })
            self.assertEqual(status, 401)
            self.assertEqual(body["error"]["code"], "pairing_failed")
            # Five cumulative attempts allowed, sixth rate-limited.
            status, inv2, _ = await env.console("POST", "/v1/console/invitations", json_body={
                "protocolVersion": "1.0", "roomName": "חדר",
            })
            status, ch2, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
                "protocolVersion": "1.0", "purpose": "tv_claim",
            })
            for i in range(5):
                status, body, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
                    "protocolVersion": "1.0", "kind": "tv", "code": inv2["code"],
                    "challengeId": ch2["challengeId"], "clientPublicKey": jwk,
                    "proof": sign_proof(key, b"bad proof"),
                })
                self.assertEqual(status, 401, (i, body))
            status, body, headers, _ = await env.request("POST", "/v1/pairings/claim", json_body={
                "protocolVersion": "1.0", "kind": "tv", "code": inv2["code"],
                "challengeId": ch2["challengeId"], "clientPublicKey": jwk,
                "proof": sign_proof(key, b"bad proof"),
            })
            self.assertEqual(status, 429)
            self.assertEqual(body["error"]["code"], "rate_limited")
            self.assertIn("Retry-After", headers)
        finally:
            await env.stop()

    async def test_concurrent_console_approval_and_delivery(self) -> None:
        env = self.env
        status, inv, _ = await env.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": "חדר מקבילי",
        })
        key, jwk = gen_key_jwk()
        status, ch, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "tv_claim",
        })
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], inv["code"])
        status, claim, _, _ = await env.request("POST", "/v1/pairings/claim", json_body={
            "protocolVersion": "1.0", "kind": "tv", "code": inv["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": jwk,
            "proof": sign_proof(key, transcript),
        })
        self.assertEqual(status, 202)
        body = {"protocolVersion": "1.0", "decision": "approve", "verificationNumber": claim["verificationNumber"]}
        res = await asyncio.gather(
            env.console("POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision", json_body=body),
            env.console("POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision", json_body=body),
        )
        statuses = sorted(r[0] for r in res)
        self.assertEqual(statuses, [200, 409], res)
        polls = await asyncio.gather(
            env.request("POST", f"/v1/pairings/claims/{claim['claimId']}/status",
                        json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]}),
            env.request("POST", f"/v1/pairings/claims/{claim['claimId']}/status",
                        json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]}),
        )
        statuses = [p[1]["status"] for p in polls]
        self.assertEqual(sorted(statuses), ["approved", "consumed"], polls)
        approved = [p[1] for p in polls if p[1]["status"] == "approved"][0]
        self.assertIn("enrollment", approved)


class BrowserPairingSessionTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.env = HubEnv()
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.ws = await self.env.open_tv_ws(self.tv)

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    async def test_physical_approval_cookie_and_session(self) -> None:
        env = self.env
        tv = self.tv
        status, sess, _, _ = await env.request(
            "POST", "/v1/tv/pairing-sessions", ssl_ctx=tv["ssl"],
            json_body={"protocolVersion": "1.0", "requestedRole": "room_owner"},
        )
        self.assertEqual(status, 201)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/TvPairingSessionResponse", sess), [])
        self.assertEqual(sess["fixedUrl"], env.config.public_origin + "/pair")
        self.assertNotIn("?", sess["fixedUrl"])
        # Browser challenge/claim require exact Origin.
        status, body, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "browser_claim",
        })
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        key, jwk = gen_key_jwk()
        status, ch, _, _ = await env.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "browser_claim",
        }, origin=env.config.public_origin)
        self.assertEqual(status, 201)
        transcript = pairing_transcript(ch["challengeId"], ch["nonce"], ch["purpose"], sess["code"])
        claim_body = {
            "protocolVersion": "1.0", "kind": "browser", "code": sess["code"],
            "challengeId": ch["challengeId"], "clientPublicKey": jwk,
            "proof": sign_proof(key, transcript),
        }
        status, body, _, _ = await env.request("POST", "/v1/pairings/claim", json_body=claim_body)
        self.assertEqual(status, 403)
        status, claim, _, _ = await env.request(
            "POST", "/v1/pairings/claim", json_body=claim_body, origin=env.config.public_origin
        )
        self.assertEqual(status, 202)
        self.assertEqual(claim["kind"], "browser")
        self.assertEqual(claim["status"], "pending_physical_approval")
        # TV receives pairing.pending over WSS without code/pollSecret.
        pending_msg = await self.ws.receive_json(timeout=2)
        self.assertEqual(pending_msg["type"], "pairing.pending")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/PairingPendingMessage", pending_msg), [])
        self.assertEqual(pending_msg["pairingSessionId"], sess["pairingSessionId"])
        self.assertEqual(pending_msg["claim"]["claimId"], claim["claimId"])
        pending_json = json.dumps(pending_msg, ensure_ascii=False)
        self.assertNotIn(sess["code"], pending_json)
        self.assertNotIn(claim["pollSecret"], pending_json)
        # Browser cannot call TV decision endpoint (no mTLS -> 401).
        status, body, _, _ = await env.request(
            "POST", f"/v1/tv/pairing-claims/{claim['claimId']}/decision",
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 401)
        # Network command path cannot approve using physicalRemoteConfirmed.
        status, body, _, _ = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/decision",
            json_body={"protocolVersion": "1.0", "decision": "approve", "verificationNumber": claim["verificationNumber"]},
        )
        self.assertEqual(status, 404)
        # TV reads pending claim for its session.
        status, sess_status, _, _ = await env.request(
            "GET", f"/v1/tv/pairing-sessions/{sess['pairingSessionId']}", ssl_ctx=tv["ssl"],
        )
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "pairing.schema.json#/$defs/TvPairingSessionStatusResponse", sess_status), [])
        self.assertEqual(sess_status["claims"][0]["claimId"], claim["claimId"])
        # Non-physical approval body rejected.
        status, body, _, _ = await env.request(
            "POST", f"/v1/tv/pairing-claims/{claim['claimId']}/decision", ssl_ctx=tv["ssl"],
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
                "physicalRemoteConfirmed": True, "approvalChannel": "network_command",
            },
        )
        self.assertEqual(status, 400)
        # WSS got pairing.pending (already delivered when claim was created).
        # Approve physically via mTLS.
        status, dec, _, _ = await env.request(
            "POST", f"/v1/tv/pairing-claims/{claim['claimId']}/decision", ssl_ctx=tv["ssl"],
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(dec["status"], "approved")
        self.assertIsNotNone(dec["grantId"])
        # Pending poll does not deliver grant/cookie.
        status, st, _, cookies = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
            origin=env.config.public_origin,
        )
        self.assertEqual(status, 200)
        self.assertEqual(st["status"], "approved")
        self.assertIn("grant", st)
        self.assertEqual(len(cookies), 1)
        cookie_header = cookies[0]
        token = cookie_header.split(";", 1)[0].split("=", 1)[1]
        self.assertEqual(
            cookie_header,
            f"__Host-masach_session={token}; Secure; HttpOnly; SameSite=Strict; Path=/",
        )
        self.assertNotIn("Domain=", cookie_header)
        self.assertNotIn("Max-Age", cookie_header)
        self.assertNotIn("Expires", cookie_header)
        # Replay poll is consumed with no cookie/grant.
        status, st2, _, cookies2 = await env.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
            origin=env.config.public_origin,
        )
        self.assertEqual(status, 200)
        self.assertEqual(st2["status"], "consumed")
        self.assertNotIn("grant", st2)
        self.assertEqual(cookies2, [])
        # Session endpoint returns CSRF in memory and active grant.
        status, session, _, _ = await env.request("GET", "/v1/session", cookie=token)
        self.assertEqual(status, 200)
        self.assertEqual(env.server.hub.contracts.errors(
            "session.schema.json#/$defs/SessionResponse", session), [])
        self.assertGreaterEqual(len(session["csrfToken"]), 32)
        self.assertTrue(session["session"]["renewalRequiresLocalApproval"])
        self.assertEqual(len(session["grants"]), 1)
        # Missing/bogus cookie fails closed.
        status, body, _, _ = await env.request("GET", "/v1/session")
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "unauthenticated")
        status, body, _, _ = await env.request("GET", "/v1/session", cookie="bogus")
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "session_expired")
        # Mutations require exact Origin + CSRF.
        body_cmd = {"protocolVersion": "1.0", "requestId": "req_test_0001", "action": "nav.left", "params": {}}
        status, body, _, _ = await env.request("POST", f"/v1/devices/{tv['device_id']}/commands",
                                               cookie=token, json_body=body_cmd, csrf=session["csrfToken"])
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, body, _, _ = await env.request("POST", f"/v1/devices/{tv['device_id']}/commands",
                                               cookie=token, json_body=body_cmd, origin=env.config.public_origin)
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "csrf_invalid")
        status, body, _, _ = await env.request("POST", f"/v1/devices/{tv['device_id']}/commands",
                                               cookie=token, json_body=body_cmd, origin="https://evil.example",
                                               csrf=session["csrfToken"])
        self.assertEqual(status, 403)
        self.assertEqual(body["error"]["code"], "origin_not_allowed")
        status, receipt, _, _ = await env.request("POST", f"/v1/devices/{tv['device_id']}/commands",
                                                  cookie=token, json_body=body_cmd,
                                                  origin=env.config.public_origin, csrf=session["csrfToken"])
        self.assertEqual(status, 202, receipt)

    async def test_session_idle_and_absolute_expiry(self) -> None:
        env = HubEnv(timing=Timing(session_idle_seconds=0.4, session_absolute_seconds=1.0,
                                   sweep_interval_seconds=0.05))
        await env.start()
        try:
            tv = await env.enroll_tv("חדר")
            await env.open_tv_ws(tv)
            p = await env.pair_browser(tv)
            await asyncio.sleep(0.5)
            status, body, _, _ = await env.request("GET", "/v1/session", cookie=p["cookie"])
            self.assertEqual(status, 401)
            self.assertEqual(body["error"]["code"], "session_expired")
            # Grant is revoked with the expired session.
            grant = env.server.store.fetchone("SELECT status, revoked_at FROM grants WHERE grant_id=?",
                                              (p["grant"]["grantId"],))
            self.assertEqual(grant["status"], "revoked")
            self.assertIsNotNone(grant["revoked_at"])
            # Absolute expiry wins even with activity.
            env2 = HubEnv(timing=Timing(session_idle_seconds=10, session_absolute_seconds=0.6,
                                        sweep_interval_seconds=0.05))
            await env2.start()
            try:
                tv2 = await env2.enroll_tv("חדר")
                await env2.open_tv_ws(tv2)
                p2 = await env2.pair_browser(tv2)
                await asyncio.sleep(0.25)
                status, _, _, _ = await env2.request("GET", "/v1/session", cookie=p2["cookie"])
                self.assertEqual(status, 200)
                await asyncio.sleep(0.45)
                status, body, _, _ = await env2.request("GET", "/v1/session", cookie=p2["cookie"])
                self.assertEqual(status, 401)
                self.assertEqual(body["error"]["code"], "session_expired")
            finally:
                await env2.stop()
        finally:
            await env.stop()


if __name__ == "__main__":
    unittest.main()
