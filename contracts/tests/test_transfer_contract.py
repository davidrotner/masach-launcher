"""Focused offline tests for the 2.2 JPEG/PNG transfer contract."""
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


class TransferContractTests(unittest.TestCase):
    def test_fixtures_validate_for_capability_messages_and_guest_approval(self) -> None:
        for name, schema in (
            ("ws-server-transfer-ready.json",
             "schemas/ws-server.schema.json#/$defs/TransferReadyMessage"),
            ("ws-server-transfer-approval-required.json",
             "schemas/ws-server.schema.json#/$defs/TransferApprovalRequiredMessage"),
            ("transfer-guest-approval-decision-request.json",
             "schemas/transfer.schema.json#/$defs/TransferGuestApprovalDecisionRequest"),
            ("transfer-guest-approval-decision-response.json",
             "schemas/transfer.schema.json#/$defs/TransferGuestApprovalDecisionResponse"),
            ("ws-client-hello-transfers-2.2.json", "schemas/ws-client.schema.json"),
        ):
            fixture = _load("examples/valid/" + name)
            self.assertEqual(validate.validate_schema(schema, fixture), [], name)
            self.assertEqual(validate.semantic_checks(fixture, schema), [], name)
        ready = _load("examples/valid/ws-server-transfer-ready.json")
        self.assertEqual(ready["type"], "transfer.ready")
        self.assertEqual(ready["receipt"]["targetDeviceId"], ready["deviceId"])
        self.assertEqual(ready["receipt"]["transferId"], ready["receipt"]["transferId"])
        approval = _load("examples/valid/ws-server-transfer-approval-required.json")
        self.assertEqual(approval["approvalMode"], "tv_physical_per_item")
        self.assertEqual(approval["role"], "guest_share")
        hello = _load("examples/valid/ws-client-hello-transfers-2.2.json")
        self.assertEqual(hello["capabilities"]["transfers"],
                         {"supported": True, "images": True, "video": False})
        bad_transfers = _load("examples/valid/ws-client-hello-transfers-2.2.json")
        bad_transfers["capabilities"]["transfers"] = {"supported": True}
        self.assertNotEqual(
            validate.validate_schema("schemas/ws-client.schema.json", bad_transfers), []
        )
        bad_decision = _load("examples/valid/transfer-guest-approval-decision-request.json")
        bad_decision["physicalRemoteConfirmed"] = False
        self.assertNotEqual(
            validate.validate_schema(
                "schemas/transfer.schema.json#/$defs/TransferGuestApprovalDecisionRequest",
                bad_decision,
            ),
            [],
        )

    def test_image_only_contract_and_fail_closed_superseded_types(self) -> None:
        image = _load("examples/valid/transfer-create-request-image.json")
        self.assertEqual(
            validate.validate_schema(
                "schemas/transfer.schema.json#/$defs/TransferCreateRequest", image
            ),
            [],
        )
        heic = dict(image, mediaType="image/heic")
        self.assertNotEqual(
            validate.validate_schema(
                "schemas/transfer.schema.json#/$defs/TransferCreateRequest", heic
            ),
            [],
        )
        extra = dict(image, filename="photo.jpg")
        self.assertNotEqual(
            validate.validate_schema(
                "schemas/transfer.schema.json#/$defs/TransferCreateRequest", extra
            ),
            [],
        )
        schema = _load("schemas/transfer.schema.json")
        self.assertIn("JPEG/PNG", schema["title"])
        self.assertIn("video", schema["description"].lower())
        self.assertIn("HEIC", schema["description"])

    def test_openapi_endpoints_reservation_mtls_and_capability_contract(self) -> None:
        openapi = _load("openapi.json")
        for path, method in (
            ("/v1/devices/{id}/transfers", "post"),
            ("/v1/transfers/{id}", "get"),
            ("/v1/transfers/{id}", "put"),
            ("/v1/transfers/{id}", "delete"),
            ("/v1/transfers/{id}/complete", "post"),
            ("/v1/transfers/{id}/content", "get"),
        ):
            op = openapi["paths"][path][method]
            self.assertEqual(op.get("x-masach-enabled-in"), "2.2", (path, method))
            self.assertIs(op.get("x-masach-enabled-in-2.0"), False, (path, method))
            if method in ("post", "put", "delete") and path != "/v1/transfers/{id}/content":
                refs = {p.get("$ref") for p in op["parameters"] if isinstance(p, dict)}
                self.assertIn("#/components/parameters/Origin", refs, (path, method))
                self.assertIn("#/components/parameters/Csrf", refs, (path, method))
        content = openapi["paths"]["/v1/transfers/{id}/content"]["get"]
        self.assertEqual(content["security"], [{"tvMtls": []}])
        self.assertIs(content.get("x-masach-receiver-mtls-only"), True)
        self.assertIn("transfer.ready", content["description"])
        self.assertIn("capabilities.transfers", content["description"])
        for phrase in (
            "Range", "200", "206", "416", "Accept-Ranges", "Content-Range",
            "video=true", "moov-at-end", "first range", "no-store",
        ):
            self.assertIn(phrase, content["description"])
        self.assertIn("206", content["responses"])
        self.assertIn("416", content["responses"])
        range_params = [
            p for p in content["parameters"]
            if isinstance(p, dict) and p.get("name") == "Range"
        ]
        self.assertEqual(len(range_params), 1)
        put = openapi["paths"]["/v1/transfers/{id}"]["put"]
        header_names = {p.get("name") for p in put["parameters"] if isinstance(p, dict)}
        self.assertTrue({"Content-Range", "X-Masach-Chunk-SHA256"}.issubset(header_names))
        approval = openapi["paths"]["/v1/tv/transfers/approvals/{requestId}"]["post"]
        self.assertEqual(approval["security"], [{"tvMtls": []}])
        self.assertEqual(
            approval["requestBody"]["content"]["application/json"]["schema"]["$ref"],
            "schemas/transfer.schema.json#/$defs/TransferGuestApprovalDecisionRequest",
        )
        self.assertEqual(
            approval["responses"]["200"]["content"]["application/json"]["schema"]["$ref"],
            "schemas/transfer.schema.json#/$defs/TransferGuestApprovalDecisionResponse",
        )
        self.assertIs(approval.get("x-masach-enabled-in-2.0"), False)

    def test_capability_ws_notification_audit_and_docs_are_wired(self) -> None:
        common = _load("schemas/common.schema.json")
        transfers = common["$defs"]["DeviceCapabilities"]["properties"]["transfers"]
        self.assertEqual(set(transfers["required"]), {"supported", "images"})
        ws_server = _load("schemas/ws-server.schema.json")
        self.assertEqual(
            ws_server["$defs"]["HubCapabilities"]["properties"]["transfers"],
            {"const": True},
        )
        self.assertIn(
            {"$ref": "#/$defs/TransferReadyMessage"}, ws_server["oneOf"]
        )
        self.assertIn(
            {"$ref": "#/$defs/TransferApprovalRequiredMessage"}, ws_server["oneOf"]
        )
        audit = _load("schemas/audit.schema.json")
        actions = audit["$defs"]["AuditRecord"]["properties"]["actionType"]["enum"]
        for action in ("transfer.create", "transfer.complete", "transfer.cancel",
                       "transfer.content", "transfer.guest_approval"):
            self.assertIn(action, actions)
        doc = (ROOT / "TRANSFERS-2.2.md").read_text(encoding="utf-8")
        for phrase in (
            "POST /v1/devices/{id}/transfers",
            "PUT /v1/transfers/{id}",
            "POST /v1/transfers/{id}/complete",
            "GET /v1/transfers/{id}/content",
            "POST /v1/tv/transfers/approvals/{requestId}",
            "transfer.ready",
            "transfer.approval_required",
            "capabilities.transfers",
            "Content-Range",
            "X-Masach-Chunk-SHA256",
            "HEIC",
            "EXIF",
            "video/mp4",
            "video=true",
            "Range",
            "206",
            "416",
            "Accept-Ranges",
            "no-store",
        ):
            self.assertIn(phrase, doc)

    def test_video_mp4_contract_fixtures_and_guest_bounds(self) -> None:
        video = _load("examples/valid/transfer-create-request-video.json")
        self.assertEqual(
            validate.validate_schema(
                "schemas/transfer.schema.json#/$defs/TransferCreateRequest",
                video,
            ),
            [],
        )
        too_big = dict(video, sizeBytes=524288001)
        self.assertNotEqual(
            validate.validate_schema(
                "schemas/transfer.schema.json#/$defs/TransferCreateRequest",
                too_big,
            ),
            [],
        )
        for name, ref in (
            ("ws-server-transfer-ready-video.json",
             "schemas/ws-server.schema.json#/$defs/TransferReadyMessage"),
            ("ws-server-transfer-approval-required-video.json",
             "schemas/ws-server.schema.json#/$defs/TransferApprovalRequiredMessage"),
        ):
            fixture = _load("examples/valid/" + name)
            self.assertEqual(validate.validate_schema(ref, fixture), [], name)
            self.assertEqual(validate.semantic_checks(fixture, ref), [], name)
        invalid = _load(
            "examples/invalid/ws-server-transfer-approval-required-video-too-big.json"
        )
        self.assertNotEqual(
            validate.validate_schema(
                "schemas/ws-server.schema.json#/$defs/TransferApprovalRequiredMessage",
                invalid,
            ),
            [],
        )
        # Image guest approval remains capped at 25 MiB by the contract.
        image_approval = _load(
            "examples/valid/ws-server-transfer-approval-required.json"
        )
        image_too_big = dict(image_approval, sizeBytes=26214401)
        self.assertNotEqual(
            validate.validate_schema(
                "schemas/ws-server.schema.json#/$defs/TransferApprovalRequiredMessage",
                image_too_big,
            ),
            [],
        )


if __name__ == "__main__":
    unittest.main()
