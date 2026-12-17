"""Focused offline tests for the 2.1 owner profile edit/copy and TV ack contract."""
from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import validate  # noqa: E402


def _load(rel: str):
    return json.loads((ROOT / "v1" / rel).read_text(encoding="utf-8"))


class ProfileContractTests(unittest.TestCase):
    def test_tv_profile_commit_and_result_fixtures_validate(self) -> None:
        commit = _load("examples/valid/ws-server-profile-commit.json")
        self.assertEqual(validate.validate_schema(
            "schemas/ws-server.schema.json#/$defs/ProfileCommitMessage", commit), [])
        self.assertEqual(validate.validate_schema("schemas/ws-server.schema.json", commit), [])
        self.assertEqual(validate.semantic_checks(commit, "schemas/ws-server.schema.json"), [])
        for name, status in (
            ("ws-client-profile-result-applied.json", "applied"),
            ("ws-client-profile-result-applied-duplicate.json", "applied"),
            ("ws-client-profile-result-rejected.json", "rejected"),
        ):
            result = _load("examples/valid/" + name)
            self.assertEqual(validate.validate_schema(
                "schemas/ws-client.schema.json#/$defs/ProfileResultMessage", result), [])
            self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", result), [])
            self.assertEqual(validate.semantic_checks(result, "schemas/ws-client.schema.json"), [])
            self.assertEqual(result["status"], status)
        # Negative semantic cases must be schema-valid but rejected by semantics.
        for name, schema in (
            ("ws-server-profile-commit-etag-mismatch.json", "schemas/ws-server.schema.json"),
            ("ws-server-profile-commit-too-long-expiry.json", "schemas/ws-server.schema.json"),
            ("ws-client-profile-result-applied-with-rejection.json", "schemas/ws-client.schema.json"),
            ("ws-client-profile-result-etag-mismatch.json", "schemas/ws-client.schema.json"),
            ("ws-client-profile-result-duplicate-rejected.json", "schemas/ws-client.schema.json"),
            ("profile-copy-preview-response-etag-mismatch.json", "schemas/profile.schema.json#/$defs/ProfileCopyPreviewResponse"),
            ("profile-copy-preview-response-hidden-not-in-order.json", "schemas/profile.schema.json#/$defs/ProfileCopyPreviewResponse"),
        ):
            bad = _load("examples/invalid/" + name)
            self.assertEqual(validate.validate_schema(schema, bad), [], name)
            self.assertTrue(validate.semantic_checks(bad, schema), name)
        for name, schema in (
            ("profile-copy-preview-request-empty-fields.json", "schemas/profile.schema.json#/$defs/ProfileCopyPreviewRequest"),
            ("profile-copy-commit-request-unconfirmed.json", "schemas/profile.schema.json#/$defs/ProfileCopyCommitRequest"),
        ):
            bad = _load("examples/invalid/" + name)
            self.assertTrue(validate.validate_schema(schema, bad), name)

    def test_copy_fixtures_and_constants_cover_owner_only_shared_preview_confirmation(self) -> None:
        preview = _load("examples/valid/profile-copy-preview-response.json")
        self.assertEqual(validate.validate_schema(
            "schemas/profile.schema.json#/$defs/ProfileCopyPreviewResponse", preview), [])
        self.assertEqual(validate.semantic_checks(
            preview, "schemas/profile.schema.json#/$defs/ProfileCopyPreviewResponse"), [])
        self.assertTrue(preview["requiresExplicitConfirmation"])
        self.assertEqual(preview["missingFromTargetPackageIds"],
                         ["com.example.synthetic.settings", "com.example.synthetic.player"])
        self.assertEqual(preview["preservedTargetOnlyPackageIds"],
                         ["com.example.synthetic.maps", "com.example.synthetic.music"])
        self.assertNotIn("כינוי בדיקה", json.dumps(preview, ensure_ascii=False))
        commit = _load("examples/valid/profile-copy-commit-request.json")
        self.assertEqual(commit["confirmed"], True)
        self.assertEqual(commit["acknowledgedMissingPackageIds"],
                         preview["missingFromTargetPackageIds"])
        result = _load("examples/valid/profile-copy-result.json")
        self.assertEqual(validate.validate_schema(
            "schemas/profile.schema.json#/$defs/ProfileCopyResult", result), [])
        self.assertEqual(validate.semantic_checks(
            result, "schemas/profile.schema.json#/$defs/ProfileCopyResult"), [])
        constants = _load("policies/constants.json")
        profile = constants["profile"]
        self.assertTrue(profile["tvAtomicCommitRequired"])
        self.assertTrue(profile["noSuccessWithoutTvAck"])
        self.assertEqual(profile["commitMessageType"], "profile.commit")
        self.assertEqual(profile["resultMessageType"], "profile.result")
        self.assertEqual(profile["commitExpiryMs"], 5000)
        self.assertEqual(profile["pendingCommitTtlMs"], 600000)
        self.assertEqual(profile["pendingCommitMaxPerDevice"], 1)
        self.assertGreaterEqual(profile["pendingCommitMaxTotal"], 1)
        self.assertLessEqual(profile["pendingCommitMaxTotal"], 1024)
        self.assertTrue(profile["recoveryReplaySameRequestId"])
        self.assertTrue(profile["recoveryReplayExactOperation"])
        self.assertTrue(profile["recoveryRequiresDuplicateAppliedAck"])
        self.assertTrue(profile["recoveryNeverInfersFromStateRevision"])
        self.assertEqual(profile["durableAppliedReceiptWindowMs"], 600000)
        copy = profile["copy"]
        self.assertTrue(copy["ownerOnlyBothRooms"])
        self.assertTrue(copy["requiresProfileReadSource"])
        self.assertTrue(copy["requiresProfileWriteTarget"])
        self.assertTrue(copy["sharedPackagesOnly"])
        self.assertTrue(copy["preserveTargetUniqueAtEnd"])
        self.assertTrue(copy["preserveTargetUniqueHidden"])
        self.assertTrue(copy["missingAppsPreviewRequired"])
        self.assertTrue(copy["explicitConfirmationRequired"])
        self.assertTrue(copy["acknowledgeMissingPackagesRequired"])
        self.assertTrue(copy["excludesSecretsHistoryPairing"])
        self.assertFalse(copy["allowsHiddenDisclosureToFamilyGuest"])
        self.assertEqual(copy["defaultExcludedFields"], ["wallpaperId", "roomName", "nickname"])
        self.assertTrue(copy["personalFieldsDefaultExcluded"])
        self.assertTrue(copy["allowsExplicitPersonalProfileFields"])
        self.assertFalse(copy["privateImageBytesAllowed"])
        audit = _load("schemas/audit.schema.json")
        actions = audit["$defs"]["AuditRecord"]["properties"]["actionType"]["enum"]
        self.assertIn("profile.copy_preview", actions)
        self.assertIn("profile.copy", actions)

    def test_openapi_copy_paths_require_cookie_auth_origin_csrf_and_ifmatch(self) -> None:
        openapi = _load("openapi.json")
        for path, response_ref in (
            ("/v1/devices/{id}/profile/copy-preview",
             "schemas/profile.schema.json#/$defs/ProfileCopyPreviewResponse"),
            ("/v1/devices/{id}/profile/copy",
             "schemas/profile.schema.json#/$defs/ProfileCopyResult"),
        ):
            op = openapi["paths"][path]["post"]
            self.assertEqual(op["security"], [{"cookieAuth": []}])
            refs = {p.get("$ref") for p in op["parameters"]}
            self.assertIn("#/components/parameters/Origin", refs)
            self.assertIn("#/components/parameters/Csrf", refs)
            self.assertEqual(
                op["responses"]["200"]["content"]["application/json"]["schema"]["$ref"],
                response_ref,
            )
            desc = op["description"]
            for phrase in ("Owner-only", "family", "guest", "404", "secrets", "pairing"):
                self.assertIn(phrase, desc)
        commit_op = openapi["paths"]["/v1/devices/{id}/profile/copy"]["post"]
        refs = {p.get("$ref") for p in commit_op["parameters"]}
        self.assertIn("#/components/parameters/IfMatch", refs)
        self.assertIn("ProfileConflictErrorResponse",
                      json.dumps(commit_op["responses"]["412"], ensure_ascii=False))
        put_desc = openapi["paths"]["/v1/devices/{id}/profile"]["put"]["description"]
        self.assertIn("profile.commit", put_desc)
        self.assertIn("profile.result", put_desc)
        self.assertIn("No success", put_desc)
        for phrase in ("pending", "duplicate:true", "state.profileRevision", "revocation", "requestId"):
            self.assertIn(phrase, put_desc)
        copy_desc = openapi["paths"]["/v1/devices/{id}/profile/copy"]["post"]["description"]
        for phrase in ("SPEC P4", "private image bytes", "duplicate applied", "revocation"):
            self.assertIn(phrase, copy_desc)

    def test_profile_recovery_and_p4_docs_match_enforced_contract(self) -> None:
        doc = (ROOT / "PROFILE-2.1.md").read_text(encoding="utf-8")
        for phrase in ("pending_profile_commits", "duplicate:true", "state.profileRevision", "dropped-ack", "SPEC P4", "privateImages"):
            self.assertIn(phrase, doc)
        applied = _load("examples/valid/ws-client-profile-result-applied-duplicate.json")
        self.assertTrue(applied["duplicate"])
        self.assertEqual(applied["status"], "applied")
        self.assertIsNone(applied["rejection"])
        self.assertEqual(applied["revision"], 18)
        self.assertEqual(applied["etag"], '"masach-profile-v1:18:owner"')

    def test_2_0_backward_compatibility_optional_fields_and_fixtures_remain_valid(self) -> None:
        old_hello = _load("examples/valid/ws-client-hello.json")
        # Old 2.0 TV hello has no atomicCommit capability; still valid.
        self.assertNotIn("atomicCommit", old_hello["capabilities"]["profile"])
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", old_hello), [])
        self.assertEqual(validate.semantic_checks(old_hello, "schemas/ws-client.schema.json"), [])
        ack_without_new_capability = _load("examples/valid/ws-server-hello-ack.json")
        ack_without_new_capability["hubCapabilities"].pop("profileAtomicCommit", None)
        self.assertEqual(validate.validate_schema("schemas/ws-server.schema.json", ack_without_new_capability), [])
        self.assertEqual(validate.semantic_checks(ack_without_new_capability, "schemas/ws-server.schema.json"), [])
        # Existing 2.0 profile/command/ws fixtures still validate unchanged.
        for rel, schema in (
            ("examples/valid/profile-document-owner.json", "schemas/profile.schema.json#/$defs/ProfileDocument"),
            ("examples/valid/profile-write-request.json", "schemas/profile.schema.json#/$defs/ProfileWriteRequest"),
            ("examples/valid/profile-write-result.json", "schemas/profile.schema.json#/$defs/ProfileWriteResult"),
            ("examples/valid/ws-server-command-openlink-owner.json", "schemas/ws-server.schema.json"),
        ):
            doc = _load(rel)
            self.assertEqual(validate.validate_schema(schema, doc), [], rel)


if __name__ == "__main__":
    unittest.main()
