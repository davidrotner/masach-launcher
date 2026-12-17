"""Focused offline tests for 2.1 local field typing and approved Home screenshots."""
from __future__ import annotations

import base64
import copy
import hashlib
import json
import struct
import sys
import unittest
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import validate  # noqa: E402


def _load(rel: str):
    return json.loads((ROOT / "v1" / rel).read_text(encoding="utf-8"))


class LocalContractTests(unittest.TestCase):
    def test_field_typing_capability_state_command_and_result_fixtures(self) -> None:
        hello = _load("examples/valid/ws-client-hello-local-2.1.json")
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", hello), [])
        self.assertEqual(validate.semantic_checks(hello, "schemas/ws-client.schema.json"), [])
        self.assertTrue(hello["capabilities"]["localFieldTyping"]["supported"])
        self.assertIn("field.type", hello["capabilities"]["supportedActions"])
        state = _load("examples/valid/ws-client-state-local-field.json")
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", state), [])
        self.assertEqual(validate.semantic_checks(state, "schemas/ws-client.schema.json"), [])
        self.assertEqual(state["state"]["localField"]["token"], "nickname")
        for rel, schema in (
            ("examples/valid/command-request-field-type.json", "schemas/command.schema.json#/$defs/CommandRequest"),
            ("examples/valid/command-status-applied-field-typed.json", "schemas/command.schema.json#/$defs/CommandStatusResponse"),
            ("examples/valid/ws-server-command-field-type.json", "schemas/ws-server.schema.json"),
            ("examples/valid/ws-client-command-result-field-typed.json", "schemas/ws-client.schema.json"),
        ):
            doc = _load(rel)
            self.assertEqual(validate.validate_schema(schema, doc), [], rel)
            self.assertEqual(validate.semantic_checks(doc, schema), [], rel)
        request = _load("examples/valid/command-request-field-type.json")
        self.assertEqual(set(request["params"]), {"fieldToken", "focusId", "text"})
        self.assertEqual(request["params"]["fieldToken"], "nickname")
        result = _load("examples/valid/ws-client-command-result-field-typed.json")
        self.assertEqual(result["result"]["outcome"], "field_typed")
        self.assertIsNone(result["result"]["disposition"])
        self.assertFalse(result["result"]["handedOff"])
        for rel, schema in (
            ("examples/invalid/command-request-field-type-bad-token.json", "schemas/command.schema.json#/$defs/CommandRequest"),
            ("examples/invalid/command-request-field-type-control-char.json", "schemas/command.schema.json#/$defs/CommandRequest"),
            ("examples/invalid/command-request-field-type-extra-param.json", "schemas/command.schema.json#/$defs/CommandRequest"),
        ):
            bad = _load(rel)
            self.assertTrue(validate.validate_schema(schema, bad), rel)
        for rel, schema in (
            ("examples/invalid/ws-server-command-field-type-family-role.json", "schemas/ws-server.schema.json"),
            ("examples/invalid/ws-server-command-field-type-too-long-expiry.json", "schemas/ws-server.schema.json"),
            ("examples/invalid/device-state-local-field-while-paused.json", "schemas/ws-client.schema.json"),
        ):
            bad = _load(rel)
            self.assertEqual(validate.validate_schema(schema, bad), [], rel)
            self.assertTrue(validate.semantic_checks(bad, schema), rel)

    def test_screenshot_fixtures_upload_content_bounds_and_fail_closed_semantics(self) -> None:
        for rel, schema in (
            ("examples/valid/screenshot-request.json", "schemas/screenshot.schema.json#/$defs/ScreenshotRequest"),
            ("examples/valid/screenshot-receipt.json", "schemas/screenshot.schema.json#/$defs/ScreenshotReceiptResponse"),
            ("examples/valid/screenshot-status-pending.json", "schemas/screenshot.schema.json#/$defs/ScreenshotStatusResponse"),
            ("examples/valid/screenshot-status-ready.json", "schemas/screenshot.schema.json#/$defs/ScreenshotStatusResponse"),
            ("examples/valid/screenshot-status-rejected.json", "schemas/screenshot.schema.json#/$defs/ScreenshotStatusResponse"),
            ("examples/valid/screenshot-content.json", "schemas/screenshot.schema.json#/$defs/ScreenshotContentResponse"),
            ("examples/valid/screenshot-upload-request.json", "schemas/screenshot.schema.json#/$defs/ScreenshotUploadRequest"),
            ("examples/valid/screenshot-upload-response.json", "schemas/screenshot.schema.json#/$defs/ScreenshotUploadResponse"),
            ("examples/valid/ws-server-screenshot-request.json", "schemas/ws-server.schema.json"),
            ("examples/valid/ws-client-screenshot-result-rejected.json", "schemas/ws-client.schema.json"),
        ):
            doc = _load(rel)
            self.assertEqual(validate.validate_schema(schema, doc), [], rel)
            self.assertEqual(validate.semantic_checks(doc, schema), [], rel)
        upload = _load("examples/valid/screenshot-upload-request.json")
        self.assertTrue(upload["physicalRemoteConfirmed"])
        self.assertEqual(upload["approvalChannel"], "physical_remote_local_modal")
        self.assertEqual(upload["captureScope"], "masach_home_window")
        self.assertTrue(upload["protectedContentExcluded"])
        self.assertTrue(upload["externalAppExcluded"])
        self.assertEqual(validate.validate_png_upload_fields(upload), [])
        status_ready = _load("examples/valid/screenshot-status-ready.json")
        self.assertNotIn("imageBase64", status_ready)
        self.assertEqual(status_ready["image"]["bytes"], upload["bytes"])
        for rel, schema, expect_semantic in (
            ("examples/invalid/screenshot-status-ready-without-image.json", "schemas/screenshot.schema.json#/$defs/ScreenshotStatusResponse", False),
            ("examples/invalid/screenshot-upload-request-hash-mismatch.json", "schemas/screenshot.schema.json#/$defs/ScreenshotUploadRequest", True),
            ("examples/invalid/screenshot-content-bad-hash.json", "schemas/screenshot.schema.json#/$defs/ScreenshotContentResponse", True),
            ("examples/invalid/screenshot-upload-request-external-app.json", "schemas/screenshot.schema.json#/$defs/ScreenshotUploadRequest", False),
            ("examples/invalid/ws-server-screenshot-request-family-role.json", "schemas/ws-server.schema.json", False),
            ("examples/invalid/ws-server-screenshot-request-too-long-expiry.json", "schemas/ws-server.schema.json", True),
            ("examples/invalid/ws-client-screenshot-result-rejected-without-rejection.json", "schemas/ws-client.schema.json", True),
        ):
            bad = _load(rel)
            schema_errs = validate.validate_schema(schema, bad)
            if expect_semantic:
                self.assertEqual(schema_errs, [], rel)
                self.assertTrue(validate.semantic_checks(bad, schema), rel)
            else:
                self.assertTrue(schema_errs or validate.semantic_checks(bad, schema), rel)

    def test_constants_openapi_and_2_0_compatibility(self) -> None:
        constants = _load("policies/constants.json")
        lft = constants["localFieldTyping"]
        self.assertEqual(lft["enabledIn"], "2.1")
        self.assertEqual(lft["action"], "field.type")
        self.assertEqual(lft["allowedRoles"], ["room_owner"])
        self.assertEqual(lft["requiredPermission"], "remote.control")
        self.assertEqual(lft["fieldTokens"], ["nickname"])
        self.assertEqual(lft["maxTextChars"], 32)
        for flag in ("requiresHomeForeground", "requiresActiveFieldFocus", "focusBoundToConnection"):
            self.assertTrue(lft[flag])
        for flag in ("controlCharsAllowed", "arbitraryKeyInjectionAllowed", "globalInputAllowed", "systemImeRequired", "passwordOrSecretFieldsAllowed"):
            self.assertFalse(lft[flag])
        for need in ("blur", "room_change", "disconnect", "grant_revoke", "logout", "approval_modal", "foreground_change"):
            self.assertIn(need, lft["invalidatesOn"])
        shots = constants["screenshots"]
        self.assertEqual(shots["enabledIn"], "2.1")
        self.assertEqual(shots["approvalPolicy"], "tv_physical_remote_per_capture")
        self.assertEqual(shots["allowedRoles"], ["room_owner"])
        self.assertEqual(shots["requiredPermission"], "remote.control")
        self.assertEqual(shots["maxBytes"], 4194304)
        self.assertEqual(shots["approvalTimeoutMs"], 30000)
        self.assertEqual(shots["deliveryTtlSeconds"], 15)
        for flag in ("physicalApprovalRequiredPerCapture", "singleCapturePerApproval", "homeWindowOnly", "singleDelivery", "memoryOnly", "deliverOnlyToRequestingSession"):
            self.assertTrue(shots[flag])
        for flag in ("protectedContentAllowed", "externalAppCaptureAllowed", "persistToDisk", "logImage", "cache"):
            self.assertFalse(shots[flag])
        openapi = _load("openapi.json")
        self.assertEqual(openapi["paths"]["/v1/devices/{id}/screenshots"]["post"]["security"], [{"cookieAuth": []}])
        self.assertEqual(openapi["paths"]["/v1/tv/screenshots/{requestId}"]["post"]["security"], [{"tvMtls": []}])
        self.assertEqual(
            openapi["paths"]["/v1/devices/{id}/screenshots/{requestId}/content"]["get"]["responses"]["200"]["content"]["application/json"]["schema"]["$ref"],
            "schemas/screenshot.schema.json#/$defs/ScreenshotContentResponse",
        )
        audit_actions = _load("schemas/audit.schema.json")["$defs"]["AuditRecord"]["properties"]["actionType"]["enum"]
        self.assertIn("screenshot.request", audit_actions)
        self.assertIn("screenshot.result", audit_actions)
        # 2.0 TV messages/capabilities remain valid without any 2.1 capability.
        old_hello = _load("examples/valid/ws-client-hello.json")
        self.assertNotIn("localFieldTyping", old_hello["capabilities"])
        self.assertNotIn("homeScreenshot", old_hello["capabilities"])
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", old_hello), [])
        self.assertEqual(validate.semantic_checks(old_hello, "schemas/ws-client.schema.json"), [])
        old_state = _load("examples/valid/ws-client-state-home.json")
        self.assertNotIn("localField", old_state["state"])
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", old_state), [])
        self.assertEqual(validate.semantic_checks(old_state, "schemas/ws-client.schema.json"), [])
        ack = _load("examples/valid/ws-server-hello-ack.json")
        self.assertEqual(validate.validate_schema("schemas/ws-server.schema.json", ack), [])
        ack_old = json.loads(json.dumps(ack))
        ack_old["hubCapabilities"].pop("localFieldTyping", None)
        ack_old["hubCapabilities"].pop("homeScreenshot", None)
        self.assertEqual(validate.validate_schema("schemas/ws-server.schema.json", ack_old), [])
        self.assertEqual(validate.semantic_checks(ack_old, "schemas/ws-server.schema.json"), [])

    def test_transfer_guest_modal_kind_and_bounded_png_chunk_crc_validation(self) -> None:
        # transfer_guest matches Android LocalApprovalKind.TRANSFER_GUEST.
        state = _load("examples/valid/ws-client-state-approval-modal.json")
        transfer_guest = copy.deepcopy(state)
        transfer_guest["state"]["localApproval"] = {"active": True, "kind": "transfer_guest"}
        self.assertEqual(validate.validate_schema("schemas/ws-client.schema.json", transfer_guest), [])
        self.assertEqual(validate.semantic_checks(transfer_guest, "schemas/ws-client.schema.json"), [])
        constants = _load("policies/constants.json")
        self.assertIn("transfer_guest", constants["localApproval"]["kinds"])
        unknown = copy.deepcopy(transfer_guest)
        unknown["state"]["localApproval"]["kind"] = "unknown_kind"
        self.assertTrue(validate.validate_schema("schemas/ws-client.schema.json", unknown))
        self.assertTrue(validate.semantic_checks(unknown, "schemas/ws-client.schema.json"))

        upload = _load("examples/valid/screenshot-upload-request.json")
        self.assertEqual(validate.validate_png_upload_fields(upload), [])
        raw = base64.b64decode(upload["imageBase64"])
        chunks = []
        offset = 8
        while offset < len(raw):
            length = int.from_bytes(raw[offset:offset + 4], "big")
            kind = raw[offset + 4:offset + 8]
            data = raw[offset + 8:offset + 8 + length]
            chunks.append((kind, data))
            offset += 12 + length

        def rebuild(parts, *, bad_crc_index=None, trailing=b""):
            out = bytearray(b"\x89PNG\r\n\x1a\n")
            for index, (kind, data) in enumerate(parts):
                crc = zlib.crc32(kind + data) & 0xFFFFFFFF
                if bad_crc_index == index:
                    crc ^= 1
                out += struct.pack(">I", len(data)) + kind + data + struct.pack(">I", crc)
            return bytes(out) + trailing

        mutations = {
            "bad_crc": rebuild(chunks, bad_crc_index=1),
            "trailing": rebuild(chunks, trailing=b"\x00"),
            "missing_iend": raw[:-12],
            "truncated": raw[:-4],
            "duplicate_ihdr": rebuild([chunks[0]] + chunks),
            "unknown_critical": rebuild([chunks[0], (b"ABCD", b""), *chunks[1:]]),
            "bad_ihdr_method": rebuild([
                (b"IHDR", chunks[0][1][:10] + b"\x01" + chunks[0][1][11:]),
                *chunks[1:],
            ]),
            "zero_idat": rebuild([chunks[0], (b"IDAT", b""), *chunks[1:]]),
            "huge_length": raw[:8] + b"\x7f\xff\xff\xffIHDR" + raw[16:],
        }
        for name, mutated in mutations.items():
            body = copy.deepcopy(upload)
            body["imageBase64"] = base64.b64encode(mutated).decode("ascii")
            body["bytes"] = len(mutated)
            body["sha256"] = hashlib.sha256(mutated).hexdigest()
            self.assertTrue(validate.validate_png_upload_fields(body), name)


if __name__ == "__main__":
    unittest.main()
