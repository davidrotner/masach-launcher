"""Focused offline tests for the shared protocol fixtures and renewal contract."""
from __future__ import annotations

import copy
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import validate  # noqa: E402


def _load(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


class ProtocolFixtureTests(unittest.TestCase):
    def setUp(self) -> None:
        self.protocol = _load(ROOT / "v1" / "fixtures" / "protocol-cases.json")
        self.constants = _load(ROOT / "v1" / "policies" / "constants.json")
        self.schemas = {
            p.name: _load(p) for p in sorted((ROOT / "v1" / "schemas").glob("*.schema.json"))
        }

    def _positive(self, domain: str, case_id: str) -> dict:
        return next(
            c for c in self.protocol[domain]["positive"] if c["id"] == case_id
        )

    def test_exact_enrollment_transcript_bytes_unchanged(self) -> None:
        case = self._positive("enrollment", "enrollment-tv-claim-valid")
        expected = (
            "masach-pairing-claim-v1\n"
            "challenge_synthetic_0001\n"
            "c3ludGhldGljLW5vbmNlLW5vdC1yZWFsLTAwMDAwMDE\n"
            "tv_claim\n"
            "48291357"
        )
        self.assertEqual(case["transcriptUtf8"], expected)
        self.assertEqual(bytes.fromhex(case["transcriptBytesHex"]), expected.encode("utf-8"))
        self.assertFalse(expected.endswith("\n"))
        self.assertEqual(self.constants["pairing"]["proofTranscriptPrefix"], "masach-pairing-claim-v1")
        self.assertEqual(
            self.constants["pairing"]["proofTranscriptFieldsInOrder"],
            ["challengeId", "nonce", "purpose", "code"],
        )

    def test_exact_renewal_transcript_bytes(self) -> None:
        case = self._positive("renewal", "renewal-valid-active-cert")
        expected = (
            "masach-tv-certificate-renewal-v1\n"
            "challenge_synthetic_0003\n"
            "DABuTNscILvSWEMP-NvL0JHn0H3DaNoevLTNBPTcsy4\n"
            "tv_renewal\n"
            "dev_synthetic_living\n"
            "room_synthetic_living\n"
            "8121a5aa7ec2b9450d7762aed169bf5d05354f0e938f036bcd5dff45e1f3db36\n"
            "b4c5d69982dd010d71f7b01dcb61af5702c22e064a15d56eb6cc0c121ed19824"
        )
        self.assertEqual(case["transcriptUtf8"], expected)
        self.assertEqual(bytes.fromhex(case["transcriptBytesHex"]), expected.encode("utf-8"))
        self.assertFalse(expected.endswith("\n"))
        renewal = self.constants["pairing"]["renewal"]
        self.assertEqual(renewal["proofDomainPrefix"], "masach-tv-certificate-renewal-v1")
        self.assertEqual(
            renewal["proofTranscriptFieldsInOrder"],
            [
                "challengeId",
                "nonce",
                "purpose",
                "deviceId",
                "roomId",
                "authCertificateFingerprintSha256",
                "newPublicKeyThumbprintSha256",
            ],
        )
        self.assertNotEqual(
            renewal["proofDomainPrefix"],
            self.constants["pairing"]["proofTranscriptPrefix"],
        )

    def test_positive_and_negative_protocol_cases_are_consistent(self) -> None:
        self.assertEqual(validate.check_protocol_cases(), [])
        self.assertGreaterEqual(len(self.protocol["enrollment"]["positive"]), 2)
        self.assertGreaterEqual(len(self.protocol["renewal"]["positive"]), 2)
        for domain in ("enrollment", "renewal"):
            for case in self.protocol[domain]["negative"]:
                self.assertFalse(case["expect"]["accepted"], case["id"])
                self.assertIn("httpStatus", case["expect"], case["id"])
                self.assertIn("errorCode", case["expect"], case["id"])

    def test_validator_rejects_tampered_positive_proof(self) -> None:
        case = copy.deepcopy(self._positive("renewal", "renewal-valid-active-cert"))
        sig = case["proof"]["signature"]
        case["proof"]["signature"] = ("A" if sig[0] != "A" else "B") + sig[1:]
        errors: list[str] = []
        validate._evaluate_renewal_case(case, self.protocol, errors, "tampered")
        self.assertTrue(any("expected accepted, got rejection invalid_signature" in e for e in errors), errors)

    def test_schema_and_openapi_separate_renewal_from_enrollment(self) -> None:
        pairing = self.schemas["pairing.schema.json"]
        enum = pairing["$defs"]["PairingChallengeRequest"]["properties"]["purpose"]["enum"]
        self.assertEqual(enum, ["tv_claim", "browser_claim"])
        self.assertNotIn("tv_renewal", enum)
        self.assertEqual(
            pairing["$defs"]["TvCertificateRenewalChallengeRequest"]["properties"]["purpose"]["const"],
            "tv_renewal",
        )
        self.assertEqual(
            pairing["$defs"]["TvCertificateRenewalChallengeResponse"]["properties"]["purpose"]["const"],
            "tv_renewal",
        )
        bad = _load(ROOT / "v1" / "examples" / "invalid" / "tv-certificate-renewal-challenge-request-wrong-purpose.json")
        self.assertTrue(validate.validate_schema("schemas/pairing.schema.json#/$defs/TvCertificateRenewalChallengeRequest", bad))
        good = _load(ROOT / "v1" / "examples" / "valid" / "tv-certificate-renewal-challenge-request.json")
        self.assertEqual(validate.validate_schema("schemas/pairing.schema.json#/$defs/TvCertificateRenewalChallengeRequest", good), [])
        openapi = _load(ROOT / "v1" / "openapi.json")
        self.assertEqual(
            openapi["paths"]["/v1/tv/certificates/renewal-challenges"]["post"]["security"],
            [{"tvMtls": []}],
        )
        self.assertEqual(openapi["paths"]["/v1/tv/certificates/renew"]["post"]["security"], [{"tvMtls": []}])

    def test_shared_valid_examples_match_protocol_vectors(self) -> None:
        tv_req = _load(ROOT / "v1" / "examples" / "valid" / "pairing-claim-tv-request.json")
        tv_pos = self._positive("enrollment", "enrollment-tv-claim-valid")
        self.assertEqual(tv_req["clientPublicKey"], self.protocol["keys"][tv_pos["clientPublicKey"]])
        self.assertEqual(tv_req["proof"], tv_pos["proof"])
        self.assertEqual(tv_req["challengeId"], tv_pos["fields"]["challengeId"])
        renewal_req = _load(ROOT / "v1" / "examples" / "valid" / "tv-certificate-renewal-request.json")
        renewal_pos = self._positive("renewal", "renewal-valid-active-cert")
        self.assertEqual(renewal_req["clientPublicKey"], self.protocol["keys"][renewal_pos["clientPublicKey"]])
        self.assertEqual(renewal_req["proof"], renewal_pos["proof"])
        self.assertEqual(renewal_req["challengeId"], renewal_pos["fields"]["challengeId"])

    def test_explicit_session_logout_contract_and_clear_cookie(self) -> None:
        openapi = _load(ROOT / "v1" / "openapi.json")
        logout = openapi["paths"]["/v1/session"]["delete"]
        self.assertEqual(logout["security"], [{"cookieAuth": []}])
        refs = {p.get("$ref") for p in logout["parameters"]}
        self.assertIn("#/components/parameters/Origin", refs)
        self.assertIn("#/components/parameters/Csrf", refs)
        ok = logout["responses"]["200"]
        self.assertEqual(
            ok["content"]["application/json"]["schema"]["$ref"],
            "schemas/session.schema.json#/$defs/SessionLogoutResponse",
        )
        self.assertIn("Set-Cookie", ok["headers"])
        self.assertIn("Max-Age=0", ok["headers"]["Set-Cookie"]["description"])
        self.assertIn("401", logout["responses"])
        self.assertIn("403", logout["responses"])
        valid = _load(ROOT / "v1" / "examples" / "valid" / "session-logout-response.json")
        self.assertEqual(
            validate.validate_schema("schemas/session.schema.json#/$defs/SessionLogoutResponse", valid), []
        )
        self.assertTrue(
            validate.validate_schema(
                "schemas/session.schema.json#/$defs/SessionLogoutResponse",
                {"protocolVersion": "1.0", "status": "active"},
            )
        )
        self.assertFalse(
            validate.validate_schema(
                "schemas/session.schema.json#/$defs/SessionLogoutResponse",
                {"protocolVersion": "1.0"},
            ) == []
        )
        self.assertEqual(
            validate.validate_clear_cookie(
                "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"
            ),
            (True, ""),
        )
        ok_cookie, _ = validate.validate_cookie(
            "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"
        )
        self.assertFalse(ok_cookie)
        for bad in (
            "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/",
            "__Host-masach_session=secret; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0",
            "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=60",
            "__Host-masach_session=; Secure; HttpOnly; SameSite=Strict; Path=/; Max-Age=0; Domain=hub.example.com",
        ):
            self.assertFalse(validate.validate_clear_cookie(bad)[0], bad)
        constants = _load(ROOT / "v1" / "policies" / "constants.json")
        logout_const = constants["session"]["logout"]
        self.assertEqual((logout_const["method"], logout_const["path"]), ("DELETE", "/v1/session"))
        self.assertTrue(logout_const["requiresHost"])
        self.assertTrue(logout_const["requiresOrigin"])
        self.assertTrue(logout_const["requiresCsrf"])
        self.assertTrue(logout_const["requiresSessionCookie"])
        self.assertTrue(logout_const["invalidatesCurrentSessionOnly"])
        self.assertFalse(logout_const["revokesGrants"])
        self.assertFalse(logout_const["revokesOtherSessions"])
        self.assertFalse(constants["transport"]["cookie"]["maxAgeAllowed"])
        self.assertFalse(constants["transport"]["cookie"]["domainAttributeAllowed"])
        audit_schema = self.schemas["audit.schema.json"]
        self.assertIn("session.logout", audit_schema["$defs"]["AuditRecord"]["properties"]["actionType"]["enum"])

    def test_session_continuity_and_guest_receipt_contract(self) -> None:
        constants = _load(ROOT / "v1" / "policies" / "constants.json")
        continuity = constants["session"]["pairingContinuity"]
        for flag in (
            "claimBoundToExistingSessionCookie",
            "mergeRequiresSameActiveSession",
            "rotatesSessionTokenAndCsrfOnGrantAdd",
            "previousSessionTokenInvalidated",
            "unauthenticatedClaimCreatesSeparateSession",
            "grantRevocationPreservesOtherGrantsInSameSession",
        ):
            self.assertIs(continuity[flag], True, flag)
        self.assertIs(continuity["unauthorizedMergeAllowed"], False)
        receipt = constants["session"]["guestReceipt"]
        self.assertEqual(receipt["endpoint"], "GET /v1/devices/{id}/commands/{requestId}")
        self.assertIs(receipt["ownSingleUseOpenLinkOnly"], True)
        self.assertIs(receipt["terminalOnlyAfterConsumption"], True)
        self.assertIs(receipt["continuedControlAllowed"], False)
        self.assertGreater(receipt["retentionSeconds"], 0)
        openapi = _load(ROOT / "v1" / "openapi.json")
        self.assertIn("continuity", openapi["paths"]["/v1/pairings/claim"]["post"]["description"])
        self.assertIn("rotate", openapi["paths"]["/v1/pairings/claims/{claimId}/status"]["post"]["description"])
        self.assertIn("old cookie", openapi["paths"]["/v1/pairings/claims/{claimId}/status"]["post"]["description"])
        self.assertIn("guest", openapi["paths"]["/v1/devices/{id}/commands/{requestId}"]["get"]["description"])
        self.assertIn("receipt", openapi["paths"]["/v1/devices/{id}/commands/{requestId}"]["get"]["description"])
        self.assertIn("preserv", openapi["paths"]["/v1/devices/{id}/grants/{grantId}"]["delete"]["description"])

    def test_atomic_rotation_and_recovery_contract_constants(self) -> None:
        renewal = self.constants["pairing"]["renewal"]
        self.assertTrue(renewal["requiresMtls"])
        self.assertTrue(renewal["challengeBoundToAuthenticatedDevice"])
        self.assertTrue(renewal["challengeSingleUse"])
        self.assertTrue(renewal["challengeNonceSingleUse"])
        self.assertTrue(renewal["atomicRotation"])
        self.assertFalse(renewal["replayAllowed"])
        self.assertFalse(renewal["emptyCodeLegacyProofAllowed"])
        self.assertFalse(renewal["enrollmentPurposeAllowedForRenewal"])
        self.assertFalse(renewal["recoveryCertificateAllowsNonRenewalEndpoints"])
        self.assertEqual(renewal["challengeTtlSeconds"], 120)
        self.assertEqual(renewal["rotationRecoveryGraceSeconds"], 300)
        scenario_ids = {s["id"] for s in self.protocol["rotationRecoveryCases"]}
        self.assertIn("response-lost-after-commit", scenario_ids)
        self.assertIn("database-commit-failure-rollback", scenario_ids)
        self.assertIn("replay-after-success", scenario_ids)
        self.assertIn("recovery-grace-expired", scenario_ids)


if __name__ == "__main__":
    unittest.main()
