"""Focused offline tests for the live TV visible-app catalog contract."""
from __future__ import annotations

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


class CatalogContractTests(unittest.TestCase):
    def test_exact_wss_payload_and_http_projection_schemas(self) -> None:
        schema_ref = "schemas/catalog.schema.json#/$defs/AppCatalogMessage"
        msg = _load(ROOT / "v1" / "examples" / "valid" / "ws-client-app-catalog.json")
        self.assertEqual(validate.validate_schema(schema_ref, msg), [])
        self.assertEqual(validate.semantic_checks(msg, schema_ref), [])
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", msg), [])
        self.assertEqual(msg["type"], "app.catalog")
        self.assertEqual(list(msg["visibleApps"][0].keys()), ["packageId", "label"])
        self.assertEqual(
            list(msg.keys()),
            [
                "type", "protocolVersion", "deviceId", "instanceId",
                "catalogRevision", "reportedAt", "visibleApps",
            ],
        )
        response_ref = "schemas/catalog.schema.json#/$defs/AppCatalogResponse"
        for name, availability, count in (
            ("app-catalog-response-available.json", "available", 2),
            ("app-catalog-response-empty.json", "available", 0),
            ("app-catalog-response-unknown.json", "unknown", None),
        ):
            body = _load(ROOT / "v1" / "examples" / "valid" / name)
            self.assertEqual(validate.validate_schema(response_ref, body), [], name)
            self.assertEqual(validate.semantic_checks(body, response_ref), [], name)
            self.assertEqual(body["availability"], availability)
            if count is None:
                self.assertIsNone(body["catalog"])
            else:
                self.assertEqual(len(body["catalog"]["visibleApps"]), count)

    def test_invalid_catalog_payloads_fail_closed(self) -> None:
        ref = "schemas/catalog.schema.json#/$defs/AppCatalogMessage"
        msg = _load(ROOT / "v1" / "examples" / "valid" / "ws-client-app-catalog.json")
        duplicate = _load(ROOT / "v1" / "examples" / "invalid" / "ws-client-app-catalog-duplicate-package.json")
        self.assertEqual(validate.validate_schema(ref, duplicate), [])
        self.assertTrue(validate.semantic_checks(duplicate, ref))
        blank = _load(ROOT / "v1" / "examples" / "invalid" / "ws-client-app-catalog-blank-label.json")
        self.assertEqual(validate.validate_schema(ref, blank), [])
        self.assertTrue(validate.semantic_checks(blank, ref))
        for name in (
            "ws-client-app-catalog-label-control.json",
            "ws-client-app-catalog-label-too-long.json",
            "ws-client-app-catalog-oversized-count.json",
        ):
            bad = _load(ROOT / "v1" / "examples" / "invalid" / name)
            self.assertTrue(validate.validate_schema(ref, bad), name)
        # Hidden IDs cannot be encoded as an alternate field on the typed projection.
        response_ref = "schemas/catalog.schema.json#/$defs/AppCatalogResponse"
        for name in (
            "app-catalog-response-available-null.json",
            "app-catalog-response-unknown-with-catalog.json",
        ):
            bad = _load(ROOT / "v1" / "examples" / "invalid" / name)
            self.assertTrue(validate.validate_schema(response_ref, bad), name)
        mutated = dict(msg)
        mutated["visibleApps"] = [{"packageId": "com.example.synthetic.settings"}]
        self.assertTrue(validate.validate_schema(ref, mutated))

    def test_command_envelopes_bind_authenticated_role_and_grant_id(self) -> None:
        schema = _load(ROOT / "v1" / "schemas" / "ws-server.schema.json")
        for variant in schema["$defs"]["CommandMessage"]["oneOf"]:
            for field in ("role", "grantId"):
                self.assertIn(field, variant["required"])
                self.assertIn(field, variant["properties"])
        for variant in schema["$defs"]["UpdateCommandMessage"]["oneOf"]:
            for field in ("role", "grantId"):
                self.assertIn(field, variant["required"])
                self.assertIn(field, variant["properties"])
        valid_ref = "schemas/ws-server.schema.json#/$defs/CommandMessage"
        valid = _load(ROOT / "v1" / "examples" / "valid" / "ws-server-command-openlink-guest.json")
        self.assertEqual(validate.validate_schema(valid_ref, valid), [])
        self.assertEqual(valid["role"], "guest_share")
        self.assertEqual(valid["grantId"], "grant_synthetic_guest_001")
        self.assertNotIn("role", valid["params"])
        self.assertNotIn("grantId", valid["params"])
        both = _load(ROOT / "v1" / "examples" / "valid" / "ws-server-command-nav.json")
        self.assertNotIn("role", both["params"])
        self.assertNotIn("grantId", both["params"])
        invalid_ref = "schemas/ws-server.schema.json"
        for name in (
            "ws-server-command-missing-role.json",
            "ws-server-command-missing-grantid.json",
            "ws-server-command-role-in-params.json",
            "ws-server-update-command-missing-grantid.json",
        ):
            bad = _load(ROOT / "v1" / "examples" / "invalid" / name)
            self.assertTrue(validate.validate_schema(invalid_ref, bad), name)
        guest_nav = _load(ROOT / "v1" / "examples" / "invalid" / "ws-server-command-guest-nav.json")
        self.assertEqual(validate.validate_schema(invalid_ref, guest_nav), [])
        self.assertTrue(validate.semantic_checks(guest_nav, invalid_ref))
        constants = _load(ROOT / "v1" / "policies" / "constants.json")["wss"]["commandWireIdentity"]
        self.assertEqual(constants["fields"], ["role", "grantId"])
        self.assertEqual(constants["appliesToMessageTypes"], ["command", "update.command"])
        self.assertFalse(constants["clientParamsAllowed"])

    def test_constants_and_openapi_document_live_catalog_only(self) -> None:
        constants = _load(ROOT / "v1" / "policies" / "constants.json")["appCatalog"]
        self.assertEqual(constants["messageType"], "app.catalog")
        self.assertEqual(constants["readEndpoint"], "GET /v1/devices/{id}/apps")
        self.assertEqual(constants["maxVisibleApps"], 512)
        self.assertEqual(constants["maxLabelChars"], 128)
        self.assertEqual(constants["maxFrameBytes"], 65536)
        self.assertFalse(constants["profileMutationAllowed"])
        self.assertFalse(constants["persistAcrossDisconnectOrReplacement"])
        self.assertFalse(constants["profileFallbackAllowed"])
        self.assertTrue(constants["openAppUsesLiveCatalogOnly"])
        self.assertEqual(constants["allowedReadRoles"], ["room_owner", "family_remote"])
        openapi = _load(ROOT / "v1" / "openapi.json")
        path = openapi["paths"]["/v1/devices/{id}/apps"]["get"]
        self.assertEqual(
            path["responses"]["200"]["content"]["application/json"]["schema"]["$ref"],
            "schemas/catalog.schema.json#/$defs/AppCatalogResponse",
        )
        desc = path["description"]
        for phrase in ("unknown", "empty", "never persisted", "no-store", "openApp", "Hidden"):
            self.assertIn(phrase, desc)
        cmd_desc = openapi["paths"]["/v1/devices/{id}/commands"]["post"]["description"]
        self.assertIn("current live TV visible-app catalog", cmd_desc)
        self.assertIn("no profile fallback", cmd_desc)


if __name__ == "__main__":
    unittest.main()
