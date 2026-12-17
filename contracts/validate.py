#!/usr/bin/env python3
"""Offline validator for contracts/v1.

Validates:
- JSON syntax and all local/file JSON Schema references.
- All schema files are valid Draft 2020-12 schemas.
- Every fixture in v1/fixtures/manifest.json against its schema plus semantic
  security/truthfulness rules (valid must pass; invalid must fail).
- Link URL policy cases, cookie/ETag/limits policy cases and constants.
- OpenAPI 3.1 structural checks, transport/CSRF annotations and transfer
  reservation annotations (not enabled in 2.0).
- Secret/private-key marker scan in contract data files.

No network, devices, services, real secrets or real identifiers are used.
Run: python3 contracts/validate.py
"""
from __future__ import annotations

import base64
import hashlib
import ipaddress
import json
import re
import sys
import zlib
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012

ROOT = Path(__file__).resolve().parent
V1 = ROOT / "v1"
SCHEMAS_DIR = V1 / "schemas"
EXAMPLES_DIR = V1 / "examples"
FIXTURES = V1 / "fixtures"
CONSTANTS = json.loads((V1 / "policies" / "constants.json").read_text())
POLICY_CASES = json.loads((FIXTURES / "policy-cases.json").read_text())
PROTOCOL_CASES = json.loads((FIXTURES / "protocol-cases.json").read_text())
OPENAPI = json.loads((V1 / "openapi.json").read_text())
MANIFEST = json.loads((FIXTURES / "manifest.json").read_text())

schema_files = sorted(SCHEMAS_DIR.glob("*.schema.json"))
schema_roots = {p.name: json.loads(p.read_text()) for p in schema_files}

registry = Registry()
for p in schema_files:
    root = schema_roots[p.name]
    resource = Resource.from_contents(root, default_specification=DRAFT202012)
    registry = registry.with_resource(root["$id"], resource)
    registry = registry.with_resource(p.resolve().as_uri(), resource)

format_checker = FormatChecker()


@format_checker.checks("date-time")
def _check_datetime(value):
    if not isinstance(value, str):
        return True
    try:
        if value.endswith("Z"):
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
        else:
            parsed = datetime.fromisoformat(value)
        return parsed.tzinfo is not None
    except ValueError:
        return False


def parse_ts(value: str) -> datetime:
    if value.endswith("Z"):
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    return datetime.fromisoformat(value)


def delta_seconds(a: str, b: str) -> float:
    return (parse_ts(b) - parse_ts(a)).total_seconds()


def delta_ms(a: str, b: str) -> float:
    return (parse_ts(b) - parse_ts(a)).total_seconds() * 1000.0


# ---------------------------------------------------------------------------
# JSON pointer / $ref resolution checks
# ---------------------------------------------------------------------------

def pointer_exists(doc, fragment: str) -> bool:
    if fragment in ("", "/"):
        return True
    if not fragment.startswith("/"):
        return False
    cur = doc
    for raw in fragment[1:].split("/"):
        part = raw.replace("~1", "/").replace("~0", "~")
        if isinstance(cur, dict) and part in cur:
            cur = cur[part]
        elif isinstance(cur, list) and part.isdigit() and int(part) < len(cur):
            cur = cur[int(part)]
        else:
            return False
    return True


def check_refs_in_doc(doc, doc_dir: Path) -> list[str]:
    errors = []

    def walk(node, path="#"):
        if isinstance(node, dict):
            if "$ref" in node and isinstance(node["$ref"], str):
                ref = node["$ref"]
                if ref.startswith("#"):
                    if not pointer_exists(doc, ref[1:]):
                        errors.append(f"{path}: unresolved local $ref {ref}")
                else:
                    file_part, _, frag = ref.partition("#")
                    target = (doc_dir / file_part).resolve()
                    if not target.exists():
                        errors.append(f"{path}: $ref file missing {ref}")
                    elif target.suffix == ".json":
                        try:
                            target_doc = json.loads(target.read_text())
                        except Exception as exc:  # pragma: no cover
                            errors.append(f"{path}: cannot load $ref {ref}: {exc}")
                        else:
                            if frag and not pointer_exists(target_doc, "/" + frag.lstrip("/")):
                                errors.append(f"{path}: unresolved $ref fragment {ref}")
            for k, v in node.items():
                walk(v, f"{path}/{k}")
        elif isinstance(node, list):
            for i, v in enumerate(node):
                walk(v, f"{path}/{i}")

    walk(doc)
    return errors


def validate_schema(schema_ref: str, instance) -> list:
    file_part, _, frag = schema_ref.partition("#")
    root = schema_roots[Path(file_part).name]
    if frag:
        schema = {
            "$schema": "https://json-schema.org/draft/2020-12/schema",
            "$id": root["$id"],
            "$defs": root.get("$defs", {}),
            "$ref": "#" + frag if frag.startswith("/") else "#/" + frag,
        }
    else:
        schema = root
    validator = Draft202012Validator(schema, registry=registry, format_checker=format_checker)
    return list(validator.iter_errors(instance))


# ---------------------------------------------------------------------------
# Link/cookie/ETag policy semantics
# ---------------------------------------------------------------------------

BLOCKED_HOST_EXACT = {
    "localhost",
    "metadata",
    "metadata.google.internal",
}
BLOCKED_HOST_SUFFIXES = (
    ".localhost",
    ".local",
    ".localdomain",
    ".internal",
    ".home.arpa",
    ".lan",
    ".home",
    ".corp",
    ".intranet",
    ".arpa",
)


def validate_link_url(value) -> tuple[bool, str]:
    if not isinstance(value, str):
        return False, "url must be string"
    if len(value) > CONSTANTS["linkPolicy"]["maxLengthChars"]:
        return False, "url exceeds 4096 chars"
    if not value.startswith("https://"):
        return False, "only lowercase https:// allowed"
    if any(ord(c) <= 0x20 or ord(c) == 0x7F for c in value):
        return False, "raw whitespace/control char"
    if any(ord(c) < 0x21 or ord(c) > 0x7E for c in value):
        return False, "non-ASCII or control char"
    if "\\" in value:
        return False, "backslash forbidden"
    if re.search(r"%(?:0[0-9A-Fa-f]|1[0-9A-Fa-f]|7[Ff])", value):
        return False, "percent-encoded control char forbidden"
    try:
        parts = urlsplit(value)
    except ValueError:
        return False, "url parse error"
    if parts.scheme != "https":
        return False, "scheme not https"
    if parts.username is not None or parts.password is not None or "@" in parts.netloc:
        return False, "userinfo forbidden"
    try:
        port = parts.port
    except ValueError:
        return False, "bad port"
    if port is not None and port != 443:
        return False, "only standard port 443 allowed"
    host = parts.hostname
    if not host:
        return False, "missing host"
    authority = parts.netloc
    if authority.startswith("["):
        if "]" not in authority:
            return False, "bad IPv6 authority"
        _, rest = authority[1:].split("]", 1)
        if rest not in ("", ":443"):
            return False, "IPv6 authority must be bare or :443"
    elif ":" in authority:
        _, pp = authority.rsplit(":", 1)
        if pp != "443":
            return False, "explicit port must be 443"
    host_l = host.lower()
    if host.endswith("."):
        return False, "trailing dot host forbidden"
    if host_l in BLOCKED_HOST_EXACT or any(host_l.endswith(s) for s in BLOCKED_HOST_SUFFIXES):
        return False, "local/system hostname forbidden"
    if "." not in host:
        return False, "single-label/numeric host forbidden"
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        ip = None
    if ip is not None:
        bad_flags = (
            ip.is_private
            or ip.is_loopback
            or ip.is_link_local
            or ip.is_multicast
            or ip.is_reserved
            or ip.is_unspecified
            or not ip.is_global
        )
        if ip.version == 6 and ip.ipv4_mapped is not None:
            bad_flags = True
        if bad_flags:
            return False, "non-public/local/loopback/link-local/multicast/reserved IP"
    else:
        if ":" in host:
            return False, "bad host colon"
        labels = host.split(".")
        if len(labels) < 2:
            return False, "host needs public domain labels"
        for label in labels:
            if len(label) > 63 or not re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?", label):
                return False, "invalid domain label"
        if re.fullmatch(r"(?:0[xX][0-9A-Fa-f]+|[0-9]+)", labels[-1]):
            return False, "numeric/hex TLD forbidden"
        if all(re.fullmatch(r"(?:0[xX][0-9A-Fa-f]+|[0-9]+)", lab) for lab in labels):
            return False, "obfuscated numeric IP forbidden"
    return True, ""


def validate_cookie(value: str) -> tuple[bool, str]:
    if not isinstance(value, str):
        return False, "cookie must be string"
    parts = [p.strip() for p in value.split(";")]
    if len(parts) < 2:
        return False, "cookie missing attributes"
    name, sep, cookie_value = parts[0].partition("=")
    if not sep or name != CONSTANTS["transport"]["cookie"]["name"] or not cookie_value:
        return False, "cookie name must be __Host-masach_session with value"
    attrs = {}
    for attr in parts[1:]:
        if "=" in attr:
            k, v = attr.split("=", 1)
            attrs[k.strip().lower()] = v.strip()
        else:
            attrs[attr.strip().lower()] = True
    allowed = {"secure", "httponly", "samesite", "path"}
    if set(attrs) != allowed:
        return False, f"cookie attributes must be exactly {sorted(allowed)}, got {sorted(attrs)}"
    if attrs.get("secure") is not True or attrs.get("httponly") is not True:
        return False, "Secure and HttpOnly required"
    if attrs.get("samesite") != "Strict":
        return False, "SameSite=Strict required"
    if attrs.get("path") != "/":
        return False, "Path=/ required"
    return True, ""


def validate_clear_cookie(value: str) -> tuple[bool, str]:
    """Validate the logout-only cookie clear directive.

    Active session cookies still forbid Max-Age/Expires/empty values.  Only an
    explicit empty __Host-masach_session cookie with Max-Age=0 and the exact
    Secure/HttpOnly/SameSite=Strict/Path=/ attributes is accepted here.
    """
    if not isinstance(value, str):
        return False, "cookie must be string"
    parts = [p.strip() for p in value.split(";")]
    if len(parts) < 2:
        return False, "cookie missing attributes"
    name, sep, cookie_value = parts[0].partition("=")
    if not sep or name != CONSTANTS["transport"]["cookie"]["name"] or cookie_value != "":
        return False, "clear cookie name must be __Host-masach_session with empty value"
    attrs = {}
    for attr in parts[1:]:
        if "=" in attr:
            k, v = attr.split("=", 1)
            key = k.strip().lower()
            val = v.strip()
        else:
            key = attr.strip().lower()
            val = True
        if key in attrs:
            return False, f"duplicate cookie attribute {key}"
        attrs[key] = val
    allowed = {"secure", "httponly", "samesite", "path", "max-age"}
    if set(attrs) != allowed:
        return False, f"clear cookie attributes must be exactly {sorted(allowed)}, got {sorted(attrs)}"
    if attrs.get("secure") is not True or attrs.get("httponly") is not True:
        return False, "Secure and HttpOnly required"
    if attrs.get("samesite") != "Strict":
        return False, "SameSite=Strict required"
    if attrs.get("path") != "/":
        return False, "Path=/ required"
    if attrs.get("max-age") != "0":
        return False, "Max-Age=0 required"
    return True, ""


ETAG_RE = re.compile(r'^"masach-profile-v1:([0-9]+):(owner|family)"$')


def validate_etag(value: str) -> tuple[bool, str]:
    if not isinstance(value, str):
        return False, "etag not string"
    return (True, "") if ETAG_RE.fullmatch(value) else (False, "bad strong ETag")


# ---------------------------------------------------------------------------
# Deterministic enrollment/renewal protocol fixtures
# ---------------------------------------------------------------------------

OPAQUE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
NONCE_RE = re.compile(r"^[A-Za-z0-9_-]{43}$")
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")
PAIRING_CODE_RE = re.compile(r"^[0-9]{8}$")
RAW_SIG_RE = re.compile(r"^[A-Za-z0-9_-]{86}$")


def _b64url_decode_exact(value: str, size: int) -> bytes | None:
    if not isinstance(value, str) or not value or "=" in value:
        return None
    if not re.fullmatch(r"[A-Za-z0-9_-]+", value):
        return None
    try:
        raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    except Exception:
        return None
    if len(raw) != size:
        return None
    if base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii") != value:
        return None
    return raw


def _protocol_jwk_reason(jwk) -> tuple[ec.EllipticCurvePublicKey | None, str | None]:
    if not isinstance(jwk, dict):
        return None, "invalid_public_key"
    if "d" in jwk:
        return None, "private_jwk_field"
    allowed = {"kty", "crv", "x", "y", "use", "alg", "ext", "key_ops"}
    if set(jwk) - allowed:
        return None, "invalid_public_key"
    if jwk.get("kty") != "EC" or jwk.get("crv") != "P-256":
        return None, "invalid_public_key"
    if jwk.get("use") not in (None, "sig") or jwk.get("alg") not in (None, "ES256"):
        return None, "invalid_public_key"
    if jwk.get("ext") not in (None, True):
        return None, "invalid_public_key"
    if "key_ops" in jwk and jwk["key_ops"] != ["verify"]:
        return None, "invalid_public_key"
    x_raw = _b64url_decode_exact(jwk.get("x"), 32)
    y_raw = _b64url_decode_exact(jwk.get("y"), 32)
    if x_raw is None or y_raw is None:
        return None, "invalid_public_key"
    x = int.from_bytes(x_raw, "big")
    y = int.from_bytes(y_raw, "big")
    try:
        public_key = ec.EllipticCurvePublicNumbers(x, y, ec.SECP256R1()).public_key()
    except ValueError:
        return None, "invalid_public_key"
    return public_key, None


def _protocol_thumbprint(jwk: dict) -> str:
    canonical = json.dumps(
        {"crv": jwk["crv"], "kty": jwk["kty"], "x": jwk["x"], "y": jwk["y"]},
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    return hashlib.sha256(canonical).hexdigest()


def _protocol_proof_reason(jwk, proof, message: str) -> str | None:
    public_key, key_reason = _protocol_jwk_reason(jwk)
    if key_reason:
        return key_reason
    if not isinstance(proof, dict) or set(proof) != {"alg", "signature"}:
        return "invalid_signature_encoding"
    if proof.get("alg") != "ES256":
        return "invalid_proof_algorithm"
    signature_text = proof.get("signature")
    if not isinstance(signature_text, str) or not RAW_SIG_RE.fullmatch(signature_text):
        return "invalid_signature_encoding"
    raw = _b64url_decode_exact(signature_text, 64)
    if raw is None:
        return "invalid_signature_encoding"
    r = int.from_bytes(raw[:32], "big")
    s = int.from_bytes(raw[32:], "big")
    if r <= 0 or s <= 0:
        return "invalid_signature"
    try:
        public_key.verify(
            encode_dss_signature(r, s),
            message.encode("utf-8"),
            ec.ECDSA(hashes.SHA256()),
        )
    except (InvalidSignature, ValueError):
        return "invalid_signature"
    return None


def _resolve_protocol_key(case: dict, keys: dict):
    ref = case.get("clientPublicKey")
    if isinstance(ref, str):
        return keys.get(ref)
    if isinstance(ref, dict):
        return ref
    return None


def _check_protocol_transcript_record(case: dict, canonical: str, errors: list[str], label: str) -> None:
    if case.get("transcriptUtf8") != canonical:
        errors.append(f"{label}: transcriptUtf8 does not match canonical protocol bytes")
    raw = canonical.encode("utf-8")
    if case.get("transcriptBytesHex") != raw.hex():
        errors.append(f"{label}: transcriptBytesHex does not match exact UTF-8 bytes")
    if case.get("transcriptSha256") != hashlib.sha256(raw).hexdigest():
        errors.append(f"{label}: transcriptSha256 mismatch")
    if "proofTranscriptUtf8" in case:
        proof_text = case["proofTranscriptUtf8"]
        if case.get("proofTranscriptBytesHex") != proof_text.encode("utf-8").hex():
            errors.append(f"{label}: proofTranscriptBytesHex mismatch")


def _evaluate_enrollment_case(case: dict, protocol: dict, errors: list[str], label: str) -> None:
    fields = case.get("fields")
    field_order = CONSTANTS["pairing"]["proofTranscriptFieldsInOrder"]
    prefix = CONSTANTS["pairing"]["proofTranscriptPrefix"]
    other_prefix = CONSTANTS["pairing"]["renewal"]["proofDomainPrefix"]
    if not isinstance(fields, dict):
        errors.append(f"{label}: fields must be object")
        return
    reason = None
    canonical = None
    if set(fields) != set(field_order):
        if set(field_order) - set(fields):
            reason = "missing_fields"
        else:
            reason = "unexpected_fields"
    else:
        if not all(isinstance(fields[k], str) for k in field_order):
            errors.append(f"{label}: enrollment fields must be strings")
            return
        canonical = "\n".join([prefix] + [fields[k] for k in field_order])
        _check_protocol_transcript_record(case, canonical, errors, label)
        state = case.get("state") or {}
        kind = state.get("kind")
        expected_purpose = {"tv": "tv_claim", "browser": "browser_claim"}.get(kind)
        if fields["purpose"] not in ("tv_claim", "browser_claim") or fields["purpose"] != expected_purpose:
            reason = "wrong_purpose"
        elif fields["code"] == "":
            reason = "empty_code"
        elif not PAIRING_CODE_RE.fullmatch(fields["code"]):
            reason = "invalid_code"
        elif not OPAQUE_ID_RE.fullmatch(fields["challengeId"]):
            reason = "invalid_challenge_id"
        elif not NONCE_RE.fullmatch(fields["nonce"]) or _b64url_decode_exact(fields["nonce"], 32) is None:
            reason = "invalid_nonce"
        if reason is None:
            proof_text = case.get("proofTranscriptUtf8", canonical)
            if proof_text != canonical:
                if proof_text.startswith(other_prefix + "\n"):
                    reason = "wrong_domain_prefix"
                else:
                    reason = "non_canonical_transcript"
            if reason is None:
                jwk = _resolve_protocol_key(case, protocol["keys"])
                proof_reason = _protocol_proof_reason(jwk, case.get("proof"), canonical)
                if proof_reason:
                    reason = proof_reason
            if reason is None:
                challenge = (state.get("challenge") or {})
                if challenge.get("purpose") != fields["purpose"]:
                    reason = "challenge_purpose_mismatch"
                elif challenge.get("nonce") != fields["nonce"]:
                    reason = "nonce_mismatch"
                elif challenge.get("used") is True or challenge.get("usedAt") is not None:
                    reason = "replay_challenge_used"
                elif parse_ts(state["evaluatedAt"]) >= parse_ts(challenge["expiresAt"]):
                    reason = "expired_challenge"
    expect = case.get("expect") or {}
    if expect.get("accepted") is True:
        if reason is not None:
            errors.append(f"{label}: expected accepted, got rejection {reason}")
        if not canonical:
            errors.append(f"{label}: accepted enrollment case lacks canonical transcript")
    else:
        expected_rejection = expect.get("rejection")
        if not expected_rejection:
            errors.append(f"{label}: negative case missing expect.rejection")
        elif reason != expected_rejection:
            errors.append(f"{label}: expected rejection {expected_rejection}, got {reason}")


def _evaluate_renewal_case(case: dict, protocol: dict, errors: list[str], label: str) -> None:
    renewal_constants = CONSTANTS["pairing"]["renewal"]
    field_order = renewal_constants["proofTranscriptFieldsInOrder"]
    prefix = renewal_constants["proofDomainPrefix"]
    enrollment_prefix = CONSTANTS["pairing"]["proofTranscriptPrefix"]
    fields = case.get("fields")
    if not isinstance(fields, dict):
        errors.append(f"{label}: fields must be object")
        return
    expect = case.get("expect") or {}

    # Legacy negative fixture: tv_claim + empty code transcript is explicitly forbidden.
    if "legacyTranscriptUtf8" in case:
        legacy_text = case["legacyTranscriptUtf8"]
        if case.get("legacyTranscriptBytesHex") != legacy_text.encode("utf-8").hex():
            errors.append(f"{label}: legacyTranscriptBytesHex mismatch")
        if case.get("legacyTranscriptSha256") != hashlib.sha256(legacy_text.encode("utf-8")).hexdigest():
            errors.append(f"{label}: legacyTranscriptSha256 mismatch")
        jwk = _resolve_protocol_key(case, protocol["keys"])
        sig_reason = _protocol_proof_reason(jwk, case.get("proof"), legacy_text)
        if sig_reason is not None:
            errors.append(f"{label}: legacy fixture proof should verify over legacy bytes, got {sig_reason}")
        legacy_ok = (
            legacy_text.startswith(enrollment_prefix + "\n")
            and fields.get("purpose") == "tv_claim"
            and fields.get("code") == ""
            and case.get("challenge", {}).get("purpose") == "tv_claim"
        )
        reason = "legacy_tv_claim_empty_code_forbidden" if legacy_ok else None
        if expect.get("accepted") is not False:
            errors.append(f"{label}: legacy fixture must expect rejection")
        if reason != expect.get("rejection"):
            errors.append(f"{label}: expected rejection {expect.get('rejection')}, got {reason}")
        return

    reason = None
    canonical = None
    if set(fields) != set(field_order):
        if set(field_order) - set(fields):
            reason = "missing_fields"
        else:
            reason = "unexpected_fields"
        proof_text = case.get("proofTranscriptUtf8")
        if proof_text is not None and case.get("proofTranscriptBytesHex") != proof_text.encode("utf-8").hex():
            errors.append(f"{label}: proofTranscriptBytesHex mismatch")
    else:
        if not all(isinstance(fields[k], str) for k in field_order):
            errors.append(f"{label}: renewal fields must be strings")
            return
        canonical = "\n".join([prefix] + [fields[k] for k in field_order])
        _check_protocol_transcript_record(case, canonical, errors, label)
        if fields["purpose"] != renewal_constants["challengePurpose"]:
            reason = "wrong_purpose"
        elif not OPAQUE_ID_RE.fullmatch(fields["challengeId"]):
            reason = "invalid_challenge_id"
        elif not NONCE_RE.fullmatch(fields["nonce"]) or _b64url_decode_exact(fields["nonce"], 32) is None:
            reason = "invalid_nonce"
        elif not OPAQUE_ID_RE.fullmatch(fields["deviceId"]):
            reason = "invalid_device_id"
        elif not OPAQUE_ID_RE.fullmatch(fields["roomId"]):
            reason = "invalid_room_id"
        elif not SHA256_HEX_RE.fullmatch(fields["authCertificateFingerprintSha256"]):
            reason = "invalid_auth_certificate_fingerprint"
        elif not SHA256_HEX_RE.fullmatch(fields["newPublicKeyThumbprintSha256"]):
            reason = "invalid_new_key_thumbprint"
        if reason is None:
            proof_text = case.get("proofTranscriptUtf8", canonical)
            if proof_text != canonical:
                if proof_text.startswith(enrollment_prefix + "\n"):
                    reason = "wrong_domain_prefix"
                else:
                    reason = "non_canonical_transcript"
            if reason is None:
                jwk = _resolve_protocol_key(case, protocol["keys"])
                proof_reason = _protocol_proof_reason(jwk, case.get("proof"), canonical)
                if proof_reason:
                    reason = proof_reason
                else:
                    computed_thumbprint = _protocol_thumbprint(jwk)
                    if fields["newPublicKeyThumbprintSha256"] != computed_thumbprint:
                        reason = "new_key_binding_mismatch"
            if reason is None:
                request = case.get("request") or {}
                mtls = case.get("mtls") or {}
                challenge = case.get("challenge") or {}
                endpoint = request.get("endpoint")
                authenticated_at = parse_ts(request["authenticatedAt"])
                if challenge.get("challengeId") != fields["challengeId"]:
                    reason = "challenge_id_mismatch"
                elif challenge.get("purpose") != renewal_constants["challengePurpose"]:
                    reason = "challenge_purpose_mismatch"
                elif challenge.get("nonce") != fields["nonce"]:
                    reason = "nonce_mismatch"
                elif (
                    fields["deviceId"] != mtls.get("deviceId")
                    or challenge.get("deviceId") != mtls.get("deviceId")
                    or fields["deviceId"] != challenge.get("deviceId")
                ):
                    reason = "device_id_binding_mismatch"
                elif (
                    fields["roomId"] != mtls.get("roomId")
                    or challenge.get("roomId") != mtls.get("roomId")
                    or fields["roomId"] != challenge.get("roomId")
                ):
                    reason = "room_id_binding_mismatch"
                elif (
                    fields["authCertificateFingerprintSha256"] != mtls.get("certificateFingerprintSha256")
                    or challenge.get("authCertificateFingerprintSha256")
                    != mtls.get("certificateFingerprintSha256")
                    or fields["authCertificateFingerprintSha256"]
                    != challenge.get("authCertificateFingerprintSha256")
                ):
                    reason = "auth_certificate_binding_mismatch"
                elif mtls.get("deviceRevoked") is True:
                    reason = "device_revoked"
                elif mtls.get("certStatus") == "recovery":
                    if endpoint not in renewal_constants["recoveryCertificateScope"]:
                        reason = "recovery_cert_outside_renewal_endpoint"
                    else:
                        until = mtls.get("recoveryUntil")
                        if not isinstance(until, str) or authenticated_at >= parse_ts(until):
                            reason = "recovery_cert_expired"
                elif mtls.get("certStatus") != "active":
                    reason = "invalid_certificate_status"
                if reason is None:
                    if challenge.get("used") is True or challenge.get("usedAt") is not None:
                        reason = "replay_challenge_used"
                    elif authenticated_at >= parse_ts(challenge["expiresAt"]):
                        reason = "expired_challenge"

    if expect.get("accepted") is True:
        if reason is not None:
            errors.append(f"{label}: expected accepted, got rejection {reason}")
        if not canonical:
            errors.append(f"{label}: accepted renewal case lacks canonical transcript")
    else:
        expected_rejection = expect.get("rejection")
        if not expected_rejection:
            errors.append(f"{label}: negative case missing expect.rejection")
        elif reason != expected_rejection:
            errors.append(f"{label}: expected rejection {expected_rejection}, got {reason}")


def check_protocol_cases() -> list[str]:
    errors: list[str] = []
    protocol = PROTOCOL_CASES
    renewal_constants = CONSTANTS["pairing"]["renewal"]
    keys = protocol.get("keys")
    if not isinstance(keys, dict) or not keys:
        return ["protocol-cases.json: missing keys map"]
    thumbprints = protocol.get("keyThumbprintsSha256") or {}
    for name, jwk in keys.items():
        _, key_reason = _protocol_jwk_reason(jwk)
        if key_reason:
            errors.append(f"protocol-cases.json: key {name} invalid: {key_reason}")
            continue
        computed = _protocol_thumbprint(jwk)
        if thumbprints.get(name) != computed:
            errors.append(f"protocol-cases.json: key {name} thumbprint mismatch")

    enrollment = protocol.get("enrollment") or {}
    if enrollment.get("domainPrefix") != CONSTANTS["pairing"]["proofTranscriptPrefix"]:
        errors.append("protocol-cases.json: enrollment domainPrefix drifts from constants")
    if enrollment.get("fieldsInOrder") != CONSTANTS["pairing"]["proofTranscriptFieldsInOrder"]:
        errors.append("protocol-cases.json: enrollment fieldsInOrder drift from constants")
    if enrollment.get("encoding") != "UTF-8" or enrollment.get("lineSeparator") != "\n" or enrollment.get("trailingNewline") is not False:
        errors.append("protocol-cases.json: enrollment canonical encoding drift")

    renewal = protocol.get("renewal") or {}
    if renewal.get("domainPrefix") != renewal_constants["proofDomainPrefix"]:
        errors.append("protocol-cases.json: renewal domainPrefix drifts from constants")
    if renewal.get("fieldsInOrder") != renewal_constants["proofTranscriptFieldsInOrder"]:
        errors.append("protocol-cases.json: renewal fieldsInOrder drift from constants")
    if renewal.get("challengePurpose") != renewal_constants["challengePurpose"]:
        errors.append("protocol-cases.json: renewal challengePurpose drifts from constants")
    if renewal.get("challengeTtlSeconds") != renewal_constants["challengeTtlSeconds"]:
        errors.append("protocol-cases.json: renewal challengeTtlSeconds drifts from constants")
    if renewal.get("recoveryGraceSeconds") != renewal_constants["rotationRecoveryGraceSeconds"]:
        errors.append("protocol-cases.json: renewal recoveryGraceSeconds drifts from constants")
    if renewal.get("recoveryAllowedEndpoints") != renewal_constants["recoveryCertificateScope"]:
        errors.append("protocol-cases.json: renewal recoveryAllowedEndpoints drift from constants")
    if renewal.get("encoding") != "UTF-8" or renewal.get("lineSeparator") != "\n" or renewal.get("trailingNewline") is not False:
        errors.append("protocol-cases.json: renewal canonical encoding drift")
    if renewal_constants["proofDomainPrefix"] == CONSTANTS["pairing"]["proofTranscriptPrefix"]:
        errors.append("renewal proof domain prefix must differ from enrollment prefix")
    if renewal_constants["challengePurpose"] in ("tv_claim", "browser_claim"):
        errors.append("renewal challenge purpose must differ from enrollment purposes")

    seen_ids: set[str] = set()
    for domain_name, evaluator in (
        ("enrollment", _evaluate_enrollment_case),
        ("renewal", _evaluate_renewal_case),
    ):
        domain = protocol.get(domain_name) or {}
        for polarity in ("positive", "negative"):
            cases = domain.get(polarity)
            if not isinstance(cases, list) or not cases:
                errors.append(f"protocol-cases.json: {domain_name}.{polarity} must be non-empty")
                continue
            for case in cases:
                case_id = case.get("id", f"{domain_name}.{polarity}.missing-id")
                label = f"protocol-cases.json:{case_id}"
                if case_id in seen_ids:
                    errors.append(f"{label}: duplicate case id")
                seen_ids.add(case_id)
                if polarity == "positive" and case.get("expect", {}).get("accepted") is not True:
                    errors.append(f"{label}: positive list case must expect accepted=true")
                if polarity == "negative" and case.get("expect", {}).get("accepted") is not False:
                    errors.append(f"{label}: negative list case must expect accepted=false")
                evaluator(case, protocol, errors, label)

    scenarios = protocol.get("rotationRecoveryCases")
    required_scenarios = {
        "atomic-commit-success",
        "response-lost-after-commit",
        "database-commit-failure-rollback",
        "tv-storage-failure-after-server-commit",
        "concurrent-renewals-same-device-different-challenges",
        "replay-after-success",
        "recovery-grace-expired",
    }
    if not isinstance(scenarios, list) or not scenarios:
        errors.append("protocol-cases.json: rotationRecoveryCases must be non-empty")
    else:
        scenario_ids = {s.get("id") for s in scenarios if isinstance(s, dict)}
        missing = required_scenarios - scenario_ids
        if missing:
            errors.append(f"protocol-cases.json: missing rotation scenarios {sorted(missing)}")
        for scenario in scenarios:
            if not isinstance(scenario, dict) or not isinstance(scenario.get("expect"), dict) or not scenario.get("events"):
                errors.append("protocol-cases.json: malformed rotation scenario")
                continue
            if scenario.get("recoveryGraceSeconds") is not None and (
                scenario["recoveryGraceSeconds"] != renewal_constants["rotationRecoveryGraceSeconds"]
            ):
                errors.append(f"protocol-cases.json: scenario {scenario.get('id')} grace drift")
            if scenario.get("id") == "replay-after-success":
                exp = scenario["expect"]
                if exp.get("rejectedHttpStatus") != 401 or exp.get("rejectedErrorCode") != "pairing_failed" or exp.get("additionalRotation") is not False:
                    errors.append("protocol-cases.json: replay-after-success expectation drift")
            if scenario.get("id") == "response-lost-after-commit":
                exp = scenario["expect"]
                if exp.get("replayOldChallengeRejected") is not True or exp.get("requiresConsoleRepairAfterGrace") is not True:
                    errors.append("protocol-cases.json: response-lost recovery expectation drift")
    return errors


# ---------------------------------------------------------------------------
# Semantic checks
# ---------------------------------------------------------------------------

BASE_ACTIONS = {
    "nav.left", "nav.right", "nav.up", "nav.down",
    "select", "back", "openApp", "openLink",
}
ALL_ACTIONS = BASE_ACTIONS | {"stopPlayback", "field.type"}
ACTION_OUTCOME = {
    "nav.left": "navigated",
    "nav.right": "navigated",
    "nav.up": "navigated",
    "nav.down": "navigated",
    "select": "selected",
    "back": "back_pressed",
    "openApp": "app_launched",
    "openLink": "link_opened",
    "stopPlayback": "playback_stopped",
    "field.type": "field_typed",
}
LOCAL_FIELD_TOKENS = {"nickname"}
OPAQUE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
PNG_IHDR_DEPTHS = {
    0: {1, 2, 4, 8, 16},
    2: {8, 16},
    3: {1, 2, 4, 8},
    4: {8, 16},
    6: {8, 16},
}


def inspect_png_structure_bounded(raw: bytes, max_bytes: int, max_width: int, max_height: int):
    """Bounded chunk/CRC/IEND structure check without decompressing pixels.

    Returns ((width, height), None) or (None, reason). Every length is bounded
    by the already length-limited byte string; no pixel decoding is performed.
    """
    if not isinstance(raw, (bytes, bytearray)):
        return None, "PNG bytes must be byte data"
    n = len(raw)
    if n < 33 or n > max_bytes:
        return None, "PNG byte length out of bounds"
    mv = memoryview(raw)
    if bytes(mv[:8]) != PNG_MAGIC:
        return None, "PNG signature missing"
    offset = 8
    width = height = None
    color_type = None
    seen_ihdr = seen_plte = seen_idat = seen_iend = False
    idat_ended = False
    while offset < n:
        if n - offset < 12:
            return None, "PNG chunk header truncated"
        length = int.from_bytes(mv[offset:offset + 4], "big")
        if length > 0x7FFFFFFF:
            return None, "PNG chunk length out of bounds"
        type_start = offset + 4
        data_start = offset + 8
        data_end = data_start + length
        crc_end = data_end + 4
        if crc_end > n:
            return None, "PNG chunk exceeds bounded input"
        ctype = bytes(mv[type_start:data_start])
        if len(ctype) != 4 or any(not (65 <= b <= 90 or 97 <= b <= 122) for b in ctype):
            return None, "PNG chunk type invalid"
        if ctype[2] & 0x20:
            return None, "PNG reserved chunk type bit set"
        stored_crc = int.from_bytes(mv[data_end:crc_end], "big")
        computed_crc = zlib.crc32(mv[type_start:data_end]) & 0xFFFFFFFF
        if stored_crc != computed_crc:
            return None, "PNG chunk CRC mismatch"
        if not seen_ihdr:
            if ctype != b"IHDR" or length != 13:
                return None, "PNG IHDR must be first with length 13"
            width = int.from_bytes(mv[data_start:data_start + 4], "big")
            height = int.from_bytes(mv[data_start + 4:data_start + 8], "big")
            if width < 1 or height < 1 or width > max_width or height > max_height:
                return None, "PNG dimensions out of bounds"
            bit_depth = mv[data_start + 8]
            color_type = mv[data_start + 9]
            compression = mv[data_start + 10]
            filter_method = mv[data_start + 11]
            interlace = mv[data_start + 12]
            if bit_depth not in PNG_IHDR_DEPTHS.get(color_type, set()):
                return None, "PNG color type/bit depth invalid"
            if compression != 0 or filter_method != 0 or interlace not in (0, 1):
                return None, "PNG IHDR compression/filter/interlace invalid"
            seen_ihdr = True
        else:
            if ctype == b"IHDR":
                return None, "PNG duplicate IHDR"
            if seen_idat and ctype != b"IDAT":
                idat_ended = True
            if ctype == b"IDAT":
                if idat_ended or seen_iend or length == 0:
                    return None, "PNG IDAT chunks must be consecutive and non-empty"
                seen_idat = True
            elif ctype == b"PLTE":
                if seen_idat or seen_plte or length == 0 or length > 768 or length % 3 != 0:
                    return None, "PNG PLTE chunk invalid or misplaced"
                if color_type in (0, 4):
                    return None, "PNG PLTE forbidden for grayscale"
                seen_plte = True
            elif ctype == b"IEND":
                if seen_iend or length != 0 or not seen_idat:
                    return None, "PNG IEND invalid or premature"
                if color_type == 3 and not seen_plte:
                    return None, "PNG indexed color requires PLTE"
                if crc_end != n:
                    return None, "PNG trailing bytes after IEND"
                seen_iend = True
            elif 65 <= ctype[0] <= 90:
                return None, "PNG unknown critical chunk rejected"
        offset = crc_end
        if seen_iend:
            break
    if not seen_ihdr or not seen_idat or not seen_iend or offset != n:
        return None, "PNG missing IHDR/IDAT/IEND or has trailing data"
    return (width, height), None


def validate_png_upload_fields(obj) -> list[str]:
    errors = []
    image_b64 = obj.get("imageBase64")
    if not isinstance(image_b64, str):
        return ["imageBase64 must be string"]
    try:
        raw = base64.b64decode(image_b64, validate=True)
    except Exception:
        return ["imageBase64 must be valid base64"]
    max_bytes = CONSTANTS["screenshots"]["maxBytes"]
    max_width = CONSTANTS["screenshots"]["maxWidth"]
    max_height = CONSTANTS["screenshots"]["maxHeight"]
    dims, reason = inspect_png_structure_bounded(raw, max_bytes, max_width, max_height)
    if reason is not None:
        errors.append(reason)
    else:
        width, height = dims
        if obj.get("width") != width or obj.get("height") != height:
            errors.append("declared dimensions do not match PNG IHDR")
    if obj.get("bytes") != len(raw):
        errors.append("declared bytes do not match decoded PNG")
    if obj.get("sha256") != hashlib.sha256(raw).hexdigest():
        errors.append("sha256 does not match decoded PNG")
    return errors


def walk_strings(node):
    if isinstance(node, str):
        yield node
    elif isinstance(node, dict):
        for k, v in node.items():
            yield from walk_strings(k)
            yield from walk_strings(v)
    elif isinstance(node, list):
        for v in node:
            yield from walk_strings(v)


def validate_result_detail(detail, action=None) -> list[str]:
    errors = []
    if not isinstance(detail, dict):
        return ["result detail must be object"]
    outcome = detail.get("outcome")
    disposition = detail.get("disposition")
    handed = detail.get("handedOff")
    if action is not None:
        if ACTION_OUTCOME.get(action) != outcome:
            errors.append(f"result outcome {outcome!r} does not match action {action!r}")
        if action == "openLink":
            if disposition is None:
                errors.append("applied openLink requires disposition")
        else:
            if disposition is not None or handed is not False:
                errors.append("non-openLink applied result must not have disposition/handoff")
    if outcome == "link_opened" and disposition is None:
        errors.append("link_opened requires disposition")
    if outcome != "link_opened" and disposition is not None:
        errors.append("non-link outcome must not include disposition")
    if disposition in ("built_in_player_opening",):
        if handed is not False:
            errors.append("built_in_player_opening must not be handedOff")
    elif disposition in ("service_app_handoff", "external_browser_handoff"):
        if handed is not True:
            errors.append("external/app handoff must be handedOff=true")
    elif disposition is None and handed is not False:
        errors.append("handedOff must be false when disposition null")
    return errors


def validate_command_status(obj) -> list[str]:
    errors = []
    status = obj.get("status")
    action = obj.get("action")
    result = obj.get("result")
    rejection = obj.get("rejection")
    completed = obj.get("completedAt")
    if status == "pending":
        if completed is not None or result is not None or rejection is not None:
            errors.append("pending command must have null completedAt/result/rejection")
    elif status == "applied":
        if completed is None:
            errors.append("applied requires completedAt")
        if result is None or rejection is not None:
            errors.append("applied requires result and null rejection")
        if result is not None:
            errors.extend(validate_result_detail(result, action))
    elif status == "rejected":
        if completed is None or result is not None or rejection is None:
            errors.append("rejected requires completedAt+rejection and null result")
    elif status in ("expired", "cancelled", "unknown"):
        if result is not None or rejection is not None:
            errors.append(f"{status} must not have result/rejection")
    return errors


def validate_ws_command_result(obj) -> list[str]:
    errors = []
    status = obj.get("status")
    result = obj.get("result")
    rejection = obj.get("rejection")
    if status == "applied":
        if result is None or rejection is not None:
            errors.append("ws applied result requires result and null rejection")
        if result is not None:
            errors.extend(validate_result_detail(result))
    elif status == "rejected":
        if result is not None or rejection is None:
            errors.append("ws rejected result requires null result and rejection")
    elif status == "cancelled":
        if result is not None or rejection is not None:
            errors.append("ws cancelled result must have null result/rejection")
    return errors


def validate_playback(pb) -> list[str]:
    errors = []
    status = pb.get("status")
    route = pb.get("route")
    req = pb.get("requestId")
    err = pb.get("errorCode")
    first = pb.get("firstFrameAt")
    if status == "playing":
        if route != "built_in_player" or first is None:
            errors.append("playing requires built_in_player and firstFrameAt (only built-in first frame)")
    elif status == "handed_off_to_app":
        if route not in ("service_app", "external_browser") or first is not None:
            errors.append("handed_off_to_app requires service_app/external_browser and null firstFrameAt")
    elif status == "opening_link":
        if first is not None or err is not None:
            errors.append("opening_link requires null firstFrameAt/errorCode")
    elif status == "failed":
        if err is None or first is not None:
            errors.append("failed requires errorCode and null firstFrameAt")
    elif status == "idle":
        if route is not None or req is not None or err is not None or first is not None:
            errors.append("idle playback must have null route/requestId/errorCode/firstFrameAt")
    elif status == "ended":
        if err is not None:
            errors.append("ended playback must have null errorCode")
    if err is not None and status != "failed":
        errors.append("errorCode only allowed when failed")
    if status == "failed" and err is None:
        errors.append("failed playback requires errorCode")
    return errors


def validate_device_state(st) -> list[str]:
    errors = []
    fg = st.get("foreground")
    remote = st.get("remote") or {}
    local = st.get("localApproval") or {}
    rs = remote.get("status")
    acc = remote.get("acceptingCommands")
    reason = remote.get("reason")
    active = local.get("active")
    kind = local.get("kind")
    if active is True and kind is None:
        errors.append("localApproval active requires kind")
    if active is False and kind is not None:
        errors.append("inactive localApproval must have null kind")
    if kind is not None and kind not in CONSTANTS["localApproval"]["kinds"]:
        errors.append("localApproval kind must be a declared local approval kind")
    if active is True:
        if rs != "approval_modal" or acc is not False or reason != "approval_modal_active" or fg != "approval_modal":
            errors.append("active local approval modal must pause/clear commands (approval_modal, not accepting)")
    local_field = st.get("localField")
    if local_field is not None:
        if not isinstance(local_field, dict):
            errors.append("localField must be object or null")
        else:
            if local_field.get("token") not in LOCAL_FIELD_TOKENS:
                errors.append("localField token must be a closed non-secret Masach field token")
            if not isinstance(local_field.get("focusId"), str) or not OPAQUE_ID_RE.fullmatch(local_field["focusId"]):
                errors.append("localField focusId must be opaque id")
        if fg != "home" or rs != "active" or acc is not True or active is True:
            errors.append("localField focus requires active home foreground without approval modal")
    if rs == "active":
        if fg not in ("home", "external_app") or acc is not True or reason is not None or active is True:
            errors.append("active remote requires home or external app foreground, acceptingCommands=true, no modal")
    elif rs == "paused":
        if acc is not False or reason != "home_not_foreground" or fg in ("home", "approval_modal"):
            errors.append("paused remote requires acceptingCommands=false, reason home_not_foreground, non-home")
    elif rs == "approval_modal":
        if acc is not False or reason != "approval_modal_active" or fg != "approval_modal" or active is not True:
            errors.append("approval_modal remote requires modal state and not accepting")
    elif rs == "ended":
        if acc is not False or reason != "control_ended" or active is True:
            errors.append("ended remote requires acceptingCommands=false, reason control_ended")
    errors.extend(validate_playback(st.get("playback") or {}))
    caps = st.get("capabilities")
    if isinstance(caps, dict):
        errors.extend(validate_capabilities(caps))
    return errors


def validate_capabilities(caps) -> list[str]:
    errors = []
    actions = set(caps.get("supportedActions") or [])
    missing = BASE_ACTIONS - actions
    if missing:
        errors.append(f"capabilities missing base actions: {sorted(missing)}")
    if not actions <= ALL_ACTIONS:
        errors.append("capabilities contain unknown action")
    updates = caps.get("updates") or {}
    if updates.get("tvOnlyInstallApproval") is not True:
        errors.append("capabilities updates must declare tvOnlyInstallApproval=true")
    local_typing = caps.get("localFieldTyping")
    if isinstance(local_typing, dict) and local_typing.get("supported") is True:
        if "field.type" not in actions:
            errors.append("localFieldTyping supported=true requires supportedActions field.type")
        tokens = local_typing.get("fieldTokens")
        if not isinstance(tokens, list) or not set(tokens) <= LOCAL_FIELD_TOKENS:
            errors.append("localFieldTyping fieldTokens must be closed non-secret tokens")
    return errors


def validate_grant(g) -> list[str]:
    errors = []
    role = g.get("role")
    perms = g.get("permissions") or []
    scope = g.get("scope") or {}
    matrix = CONSTANTS["rolePermissions"]
    if role not in matrix:
        errors.append("unknown grant role")
    else:
        expected = set(matrix[role]["permissions"])
        if set(perms) != expected or len(perms) != len(set(perms)):
            errors.append(f"grant role {role} permissions must equal {sorted(expected)}")
    if role in ("room_owner", "family_remote"):
        if scope != {"kind": "room"}:
            errors.append("owner/family grant scope must be room")
    if role == "guest_share":
        if scope.get("kind") != "single_link_item" or scope.get("remainingItems") not in (0, 1) or scope.get("requiresTvApprovalPerItem") is not True:
            errors.append("guest_share must be single_link_item with TV approval per item")
    status = g.get("status")
    if status == "active" and g.get("revokedAt") is not None:
        errors.append("active grant must have null revokedAt")
    if status == "revoked" and g.get("revokedAt") is None:
        errors.append("revoked grant requires revokedAt")
    if g.get("createdAt") and g.get("expiresAt"):
        if delta_seconds(g["createdAt"], g["expiresAt"]) <= 0:
            errors.append("grant expiresAt must be after createdAt")
    if g.get("createdAt") and g.get("revokedAt"):
        if delta_seconds(g["createdAt"], g["revokedAt"]) < 0:
            errors.append("grant revokedAt before createdAt")
    return errors


def validate_update_state(us) -> list[str]:
    errors = []
    if us.get("installPolicy") != "tv_physical_remote_only":
        errors.append("update installPolicy must be tv_physical_remote_only")
    installed = us.get("installed") or {}
    avail = us.get("availableUpdate")
    if avail is not None and isinstance(installed.get("versionCode"), int):
        if avail.get("versionCode", 0) <= installed["versionCode"]:
            errors.append("availableUpdate versionCode must be greater than installed")
    lc = us.get("lastCheck") or {}
    ls = lc.get("status")
    if ls == "never":
        if lc.get("checkedAt") is not None or lc.get("errorCode") is not None:
            errors.append("lastCheck never requires null checkedAt/errorCode")
    elif ls == "in_progress":
        if lc.get("errorCode") is not None:
            errors.append("lastCheck in_progress requires null errorCode")
    elif ls == "succeeded":
        if lc.get("checkedAt") is None or lc.get("errorCode") is not None:
            errors.append("lastCheck succeeded requires checkedAt and null errorCode")
    elif ls == "failed":
        if lc.get("errorCode") is None:
            errors.append("lastCheck failed requires errorCode")
    dl = us.get("download") or {}
    ds = dl.get("status")
    if ds == "none":
        if dl.get("bytesDownloaded") != 0 or dl.get("verifiedSha256") is not None or dl.get("errorCode") is not None:
            errors.append("download none requires zero bytes, null hash/error")
    elif ds == "ready":
        if dl.get("verifiedSha256") is None or dl.get("completedAt") is None or dl.get("totalBytes") is None:
            errors.append("download ready requires verifiedSha256/completedAt/totalBytes")
        elif dl.get("bytesDownloaded") != dl.get("totalBytes"):
            errors.append("download ready bytesDownloaded must equal totalBytes")
    elif ds == "failed":
        if dl.get("errorCode") is None:
            errors.append("download failed requires errorCode")
    if dl.get("totalBytes") is not None and dl.get("bytesDownloaded", 0) > dl.get("totalBytes", 0):
        errors.append("download bytesDownloaded exceeds totalBytes")
    inst = us.get("install") or {}
    ists = inst.get("status")
    ver = us.get("verification") or {}
    vs = ver.get("status")
    if ists == "approval_available":
        if inst.get("requestedVersionCode") is None or any(inst.get(k) is not None for k in ("approvedAt", "installerOpenedAt", "verifiedVersionCode", "verifiedAt", "errorCode")):
            errors.append("install approval_available fields inconsistent")
    elif ists == "awaiting_tv_approval":
        if inst.get("requestedVersionCode") is None or inst.get("approvedAt") is not None or inst.get("installerOpenedAt") is not None:
            errors.append("install awaiting_tv_approval requires request and no approval yet")
    elif ists == "installing":
        if inst.get("requestedVersionCode") is None or inst.get("approvedAt") is None or inst.get("installerOpenedAt") is None or inst.get("verifiedVersionCode") is not None:
            errors.append("install installing requires approvedAt/installerOpenedAt and no verified code")
    elif ists == "installed_unverified":
        if inst.get("requestedVersionCode") is None or inst.get("installerOpenedAt") is None or inst.get("verifiedVersionCode") is not None:
            errors.append("install installed_unverified must not claim verified version")
    elif ists == "verified":
        if any(inst.get(k) is None for k in ("requestedVersionCode", "approvedAt", "installerOpenedAt", "verifiedVersionCode", "verifiedAt")):
            errors.append("install verified requires request/approval/installer/verified code+time")
        if inst.get("errorCode") is not None:
            errors.append("install verified requires null errorCode")
    elif ists == "failed":
        if inst.get("errorCode") is None:
            errors.append("install failed requires errorCode")
    elif ists == "idle":
        if any(inst.get(k) is not None for k in ("verifiedVersionCode", "verifiedAt", "errorCode")):
            errors.append("install idle must not have verified/error fields")
    if vs == "verified":
        if ists != "verified":
            errors.append("verification verified requires install verified")
        if not all(ver.get(k) is not None for k in ("expectedVersionCode", "reportedVersionCode", "verifiedAt")):
            errors.append("verification verified requires expected/reported/verifiedAt")
        if ver.get("expectedVersionCode") is not None and ver.get("reportedVersionCode") != ver.get("expectedVersionCode"):
            errors.append("verification verified requires reportedVersionCode == expectedVersionCode")
        if inst.get("verifiedVersionCode") is not None and ver.get("reportedVersionCode") is not None and inst.get("verifiedVersionCode") != ver.get("reportedVersionCode"):
            errors.append("install verifiedVersionCode must match verification reportedVersionCode")
    else:
        if ver.get("verifiedAt") is not None:
            errors.append("unverified/awaiting verification must have null verifiedAt")
        if ists == "verified":
            errors.append("install verified requires verification.status=verified")
    if vs == "awaiting_report" and ver.get("expectedVersionCode") is None:
        errors.append("verification awaiting_report requires expectedVersionCode")
    return errors


def semantic_checks(instance, schema_ref: str) -> list[str]:
    errors = []

    def add(path, msg):
        errors.append(f"{path}: {msg}")

    def walk(node, path="$"):
        if isinstance(node, dict):
            # Approved Home-only screenshot PNG metadata/content consistency.
            if "imageBase64" in node and "sha256" in node:
                for e in validate_png_upload_fields(node):
                    add(path, e)
            # M6 URL policy applies to any command/params `url` field.
            if "url" in node:
                ok, why = validate_link_url(node["url"])
                if not ok:
                    add(f"{path}.url", f"link URL rejected: {why}")
            # Fixed browser pairing URL: no query/fragment/secret and path /pair.
            if "fixedUrl" in node:
                ok, why = validate_link_url(node["fixedUrl"])
                if not ok:
                    add(f"{path}.fixedUrl", f"fixed URL rejected: {why}")
                else:
                    parts = urlsplit(node["fixedUrl"])
                    if parts.path != CONSTANTS["pairing"]["fixedPairUrlPath"] or parts.query or parts.fragment:
                        add(f"{path}.fixedUrl", "fixed pairing URL must be /pair without query/fragment/secret")
            # Error responses must not expose URL/link.
            if schema_ref.startswith("schemas/error.schema.json"):
                for s in walk_strings(node):
                    if re.search(r"https?://", s, re.I):
                        add(path, "error response must not contain URL/link")
                        break
            # Pairing pending kind must match approver flow.
            if schema_ref in (
                "schemas/pairing.schema.json#/$defs/PairingClaimPendingResponse",
                "schemas/pairing.schema.json#/$defs/PairingClaimStatusPending",
            ):
                kind = node.get("kind")
                st = node.get("status")
                if kind == "tv" and st != "pending_console_approval":
                    add(path, "tv claim pending must be pending_console_approval")
                if kind == "browser" and st != "pending_physical_approval":
                    add(path, "browser claim pending must be pending_physical_approval")
            # Session timing + CSRF strength.
            if schema_ref == "schemas/session.schema.json#/$defs/SessionResponse" and "session" in node and "csrfToken" in node and "grants" in node:
                sess = node.get("session") or {}
                csrf = node.get("csrfToken", "")
                if len(csrf) < 32:
                    add(path, "csrf token must be >=32 chars opaque")
                try:
                    created = sess["createdAt"]
                    last = sess["lastActivityAt"]
                    idle = sess["idleExpiresAt"]
                    absolute = sess["absoluteExpiresAt"]
                    if delta_seconds(created, last) < 0:
                        add(path, "lastActivityAt before createdAt")
                    d_idle = delta_seconds(last, idle)
                    if d_idle <= 0 or d_idle > CONSTANTS["session"]["idleTimeoutSeconds"]:
                        add(path, "idle expiry exceeds 30 min limit")
                    d_abs = delta_seconds(created, absolute)
                    if d_abs <= 0 or d_abs > CONSTANTS["session"]["absoluteTimeoutSeconds"]:
                        add(path, "absolute expiry exceeds 12 h limit")
                    if delta_seconds(idle, absolute) < 0:
                        add(path, "idle expiry after absolute expiry")
                except Exception:
                    add(path, "invalid session timestamps")
            # GrantSummary structural detection.
            if all(k in node for k in ("grantId", "role", "permissions", "scope", "status", "createdAt", "expiresAt", "revokedAt")):
                for e in validate_grant(node):
                    add(path, e)
            # Capabilities structural detection.
            if all(k in node for k in ("supportedActions", "link", "updates", "profile")):
                for e in validate_capabilities(node):
                    add(path, e)
            # DeviceState structural detection.
            if all(k in node for k in ("stateRevision", "foreground", "remote", "playback", "localApproval", "profileRevision")):
                for e in validate_device_state(node):
                    add(path, e)
            # DeviceSummary structural detection.
            if all(k in node for k in ("id", "versions", "lastSeen", "availability", "state", "capabilities", "revision", "access")):
                st = node.get("state")
                if node.get("availability") == "online":
                    if node.get("lastSeen") is None or st is None or node.get("versions") is None:
                        add(path, "online device requires lastSeen/state/versions")
                if st is not None:
                    if node.get("revision") != st.get("stateRevision"):
                        add(path, "device revision must equal state.stateRevision")
                if isinstance(node.get("capabilities"), dict):
                    for e in validate_capabilities(node["capabilities"]):
                        add(path, e)
            # HTTP command status vs receipt.
            if node.get("status") in ("pending", "applied", "rejected", "expired", "cancelled", "unknown") and "result" in node and "rejection" in node and "completedAt" in node and "action" in node and "expiresAt" in node:
                for e in validate_command_status(node):
                    add(path, e)
            if node.get("status") == "accepted" and "duplicate" in node and "action" in node and "acceptedAt" in node and "expiresAt" in node:
                try:
                    d = delta_ms(node["acceptedAt"], node["expiresAt"])
                    if node["action"] == "openLink":
                        if d <= 0 or d > CONSTANTS["wss"]["openLinkStartExpiryMs"]:
                            add(path, "openLink receipt expiry must be <=10000 ms")
                    elif node["action"] in ALL_ACTIONS:
                        if d <= 0 or d > CONSTANTS["wss"]["commandExpiryMs"]:
                            add(path, "click receipt expiry must be <=2000 ms")
                    elif node["action"] in ("check", "setMode", "requestDownload"):
                        if d <= 0 or d > CONSTANTS["wss"]["updateCommandExpiryMs"]:
                            add(path, "update receipt expiry must be <=5000 ms")
                except Exception:
                    add(path, "invalid receipt timestamps")
            # Live TV visible-app catalog projection.
            if "visibleApps" in node and (
                node.get("type") == "app.catalog"
                or ("catalogRevision" in node)
                or ("revision" in node and "reportedAt" in node)
            ):
                apps = node.get("visibleApps")
                if isinstance(apps, list):
                    seen_packages = set()
                    for index, app in enumerate(apps):
                        if not isinstance(app, dict):
                            continue
                        package_id = app.get("packageId")
                        label = app.get("label")
                        if isinstance(package_id, str):
                            if package_id in seen_packages:
                                add(f"{path}.visibleApps[{index}]", "duplicate packageId")
                            seen_packages.add(package_id)
                        if isinstance(label, str) and not label.strip():
                            add(f"{path}.visibleApps[{index}]", "label must be non-blank plain text")
            # Profile structures.
            if node.get("view") == "owner" and "etag" in node and "order" in node and "hidden" in node:
                if not set(node.get("hidden") or []) <= set(node.get("order") or []):
                    add(path, "profile hidden must be subset of order")
                ok, why = validate_etag(node.get("etag"))
                if not ok or node.get("etag") != f'"masach-profile-v1:{node.get("revision")}:owner"':
                    add(path, "owner ETag must match revision/view")
            if node.get("view") == "family_remote" and "visibleApps" in node and "etag" in node:
                if node.get("etag") != f'"masach-profile-v1:{node.get("revision")}:family"':
                    add(path, "family ETag must match revision/view")
                pids = [a.get("packageId") for a in node.get("visibleApps") or [] if isinstance(a, dict)]
                if len(pids) != len(set(pids)):
                    add(path, "family visibleApps packageId duplicates")
            if node.get("schemaVersion") == 1 and "selectionMode" in node and "order" in node and "hidden" in node and "view" not in node and "revision" not in node:
                if not set(node.get("hidden") or []) <= set(node.get("order") or []):
                    add(path, "profile write hidden must be subset of order")
            if node.get("applied") is True and "etag" in node and "revision" in node and "deviceId" in node:
                if node.get("etag") != f'"masach-profile-v1:{node.get("revision")}:owner"':
                    add(path, "profile write result ETag must match revision/view")
            # 2.1 owner-only copy preview/commit and copy result semantics.
            if "requiresExplicitConfirmation" in node and "missingFromTargetPackageIds" in node and "current" in node and "proposed" in node:
                if node.get("requiresExplicitConfirmation") is not True:
                    add(path, "copy preview must require explicit confirmation")
                src_rev = node.get("sourceRevision")
                tgt_rev = node.get("targetRevision")
                if node.get("sourceEtag") != f'"masach-profile-v1:{src_rev}:owner"':
                    add(path, "copy preview sourceEtag must match sourceRevision/owner")
                if node.get("targetEtag") != f'"masach-profile-v1:{tgt_rev}:owner"':
                    add(path, "copy preview targetEtag must match targetRevision/owner")
                if node.get("sourceDeviceId") == node.get("targetDeviceId"):
                    add(path, "copy preview source and target must differ")
                fields = node.get("fields") or []
                changed = node.get("changedFields") or []
                if not set(changed) <= set(fields):
                    add(path, "copy preview changedFields must be subset of selected fields")
                for key in ("current", "proposed"):
                    prof = node.get(key) or {}
                    if isinstance(prof, dict) and not set(prof.get("hidden") or []) <= set(prof.get("order") or []):
                        add(path, f"copy preview {key}.hidden must be subset of order")
                shared = node.get("sharedPackageIds") or []
                missing = node.get("missingFromTargetPackageIds") or []
                preserved = node.get("preservedTargetOnlyPackageIds") or []
                if set(shared) & set(missing) or set(shared) & set(preserved) or set(missing) & set(preserved):
                    add(path, "copy preview package partition lists must be disjoint")
                cur = node.get("current") or {}
                if isinstance(cur, dict) and set(preserved) != (set(cur.get("order") or []) - set(shared)):
                    add(path, "copy preview preservedTargetOnlyPackageIds must equal target-only packages")
            if "confirmed" in node and "acknowledgedMissingPackageIds" in node and "sourceEtag" in node and "sourceDeviceId" in node:
                if node.get("confirmed") is not True:
                    add(path, "copy commit requires explicit confirmed=true")
                ack = node.get("acknowledgedMissingPackageIds")
                if isinstance(ack, list) and len(ack) != len(set(ack)):
                    add(path, "copy commit acknowledgedMissingPackageIds must be unique")
            if isinstance(node.get("error"), dict) and node["error"].get("code") == "profile_conflict":
                det = node["error"].get("details") or {}
                exp = det.get("expectedEtag", "")
                cur = det.get("currentEtag", "")
                cr = det.get("currentRevision")
                if not validate_etag(exp)[0] or not validate_etag(cur)[0]:
                    add(path, "profile conflict ETags must be strong")
                if cur != f'"masach-profile-v1:{cr}:owner"':
                    add(path, "profile conflict currentEtag must match currentRevision")
                if ETAG_RE.fullmatch(exp) and ETAG_RE.fullmatch(cur) and ETAG_RE.fullmatch(exp).group(1) == str(cr):
                    add(path, "profile conflict expected revision must differ from current")
                side = det.get("conflictSide")
                if side is not None and side not in ("source", "target"):
                    add(path, "profile conflict conflictSide must be source or target")
            # Update state vs response vs commands.
            if all(k in node for k in ("installPolicy", "installed", "verification", "download", "install")):
                for e in validate_update_state(node):
                    add(path, e)
            if all(k in node for k in ("availability", "lastSeen", "stale", "state", "deviceId")):
                if node.get("availability") == "online":
                    if node.get("stale") is not False or node.get("lastSeen") is None:
                        add(path, "online update state requires fresh lastSeen and stale=false")
                if node.get("availability") == "unavailable" and node.get("stale") is not True:
                    add(path, "offline update state must be stale=true")
                if node.get("state") is None and node.get("stale") is not True:
                    add(path, "missing update state must be stale")
            if node.get("status") in ("pending", "acknowledged", "rejected", "expired", "cancelled", "unknown") and "rejectionCode" in node and "requestId" in node and "completedAt" in node:
                st = node["status"]
                rc = node.get("rejectionCode")
                if st == "rejected" and rc is None:
                    add(path, "rejected update command requires rejectionCode")
                if st != "rejected" and rc is not None:
                    add(path, "rejectionCode only for rejected update command")
                if st in ("pending",) and node.get("completedAt") is not None:
                    add(path, "pending update command requires null completedAt")
                if st in ("acknowledged", "rejected") and node.get("completedAt") is None:
                    add(path, "acknowledged/rejected update command requires completedAt")
            # Transfer response rules.
            if all(k in node for k in ("transferId", "deviceId", "state")) and "transferId" in node:
                st = node.get("state")
                rcpt = node.get("receipt", "absent")
                if st == "ready_for_target":
                    if rcpt in (None, "absent"):
                        add(path, "ready_for_target requires target-bound receipt")
                    elif isinstance(rcpt, dict):
                        if rcpt.get("targetDeviceId") != node.get("deviceId") or rcpt.get("transferId") != node.get("transferId"):
                            add(path, "receipt must be bound to target device and transfer")
                if "createdAt" in node and "expiresAt" in node:
                    try:
                        d = delta_seconds(node["createdAt"], node["expiresAt"])
                        if d <= 0 or d > CONSTANTS["transfers"]["absoluteExpirySeconds"]:
                            add(path, "transfer expiry must be <=2 hours")
                    except Exception:
                        add(path, "bad transfer timestamps")
                if "receivedBytes" in node and "nextOffset" in node:
                    if node.get("receivedBytes") != node.get("nextOffset"):
                        add(path, "receivedBytes must equal nextOffset")
            # WSS messages.
            typ = node.get("type")
            if typ == "command.result":
                for e in validate_ws_command_result(node):
                    add(path, e)
            elif typ == "update.result":
                st = node.get("status")
                rej = node.get("rejection")
                if st == "rejected" and rej is None:
                    add(path, "rejected update.result requires rejection")
                if st in ("applied", "cancelled") and rej is not None:
                    add(path, "applied/cancelled update.result requires null rejection")
                if st == "applied" and "rejection" not in node:
                    add(path, "update.result missing rejection field")
            elif typ == "command":
                role = node.get("role")
                action = node.get("action")
                params = node.get("params") or {}
                if role == "guest_share" and action != "openLink":
                    add(path, "guest_share command role may only openLink")
                if role == "family_remote" and action == "openLink":
                    add(path, "family_remote command role cannot openLink")
                if action == "field.type" and role != "room_owner":
                    add(path, "field.type command requires authenticated room_owner role")
                if action == "openLink":
                    approval = params.get("approvalMode") if isinstance(params, dict) else None
                    if role == "guest_share" and approval != "tv_physical_per_item":
                        add(path, "guest_share openLink requires tv_physical_per_item")
                    if role == "room_owner" and approval != "none":
                        add(path, "room_owner openLink requires approvalMode none")
                try:
                    d = delta_ms(node["issuedAt"], node["expiresAt"])
                    if node.get("action") == "openLink":
                        if d <= 0 or d > CONSTANTS["wss"]["openLinkStartExpiryMs"]:
                            add(path, "openLink command expiry must be <=10000 ms")
                    else:
                        if d <= 0 or d > CONSTANTS["wss"]["commandExpiryMs"]:
                            add(path, "click command expiry must be <=2000 ms")
                except Exception:
                    add(path, "invalid command timestamps")
            elif typ == "update.command":
                if node.get("role") != "room_owner":
                    add(path, "update.command requires authenticated room_owner role")
                try:
                    d = delta_ms(node["issuedAt"], node["expiresAt"])
                    if d <= 0 or d > CONSTANTS["wss"]["updateCommandExpiryMs"]:
                        add(path, "update command expiry must be <=5000 ms")
                except Exception:
                    add(path, "invalid update command timestamps")
            elif typ in ("hello", "hello.ack"):
                rng = node.get("supportedProtocol") or {}
                try:
                    lo = tuple(int(x) for x in rng["min"].split("."))
                    hi = tuple(int(x) for x in rng["max"].split("."))
                    if lo > hi:
                        add(path, "protocol range min > max")
                except Exception:
                    add(path, "bad protocol range")
            elif typ == "profile.commit":
                expected_rev = node.get("expectedRevision")
                if node.get("expectedEtag") != f'"masach-profile-v1:{expected_rev}:owner"':
                    add(path, "profile.commit expectedEtag must match expectedRevision/owner")
                prof = node.get("profile") or {}
                if isinstance(prof, dict) and not set(prof.get("hidden") or []) <= set(prof.get("order") or []):
                    add(path, "profile.commit profile hidden must be subset of order")
                try:
                    d = delta_ms(node["issuedAt"], node["expiresAt"])
                    if d <= 0 or d > CONSTANTS["profile"]["commitExpiryMs"]:
                        add(path, "profile.commit expiry must be <= profile.commitExpiryMs")
                except Exception:
                    add(path, "invalid profile.commit timestamps")
            elif typ == "profile.result":
                rev = node.get("revision")
                if node.get("etag") != f'"masach-profile-v1:{rev}:owner"':
                    add(path, "profile.result etag must match revision/owner")
                if node.get("status") == "applied" and node.get("rejection") is not None:
                    add(path, "profile.result applied requires null rejection")
                if node.get("status") == "rejected" and not isinstance(node.get("rejection"), dict):
                    add(path, "profile.result rejected requires rejection details")
                if node.get("duplicate") is True and node.get("status") != "applied":
                    add(path, "profile.result duplicate requires applied status")
            elif typ == "screenshot.request":
                try:
                    d = delta_ms(node["issuedAt"], node["expiresAt"])
                    if d <= 0 or d > CONSTANTS["screenshots"]["approvalTimeoutMs"]:
                        add(path, "screenshot.request expiry must be <= screenshots.approvalTimeoutMs")
                except Exception:
                    add(path, "invalid screenshot.request timestamps")
            elif typ == "screenshot.result":
                st = node.get("status")
                if st == "rejected" and not isinstance(node.get("rejection"), dict):
                    add(path, "screenshot.result rejected requires rejection details")
                if st in ("cancelled", "failed") and node.get("rejection") is not None:
                    add(path, "screenshot.result cancelled/failed requires null rejection")
            for k, v in node.items():
                walk(v, f"{path}.{k}")
        elif isinstance(node, list):
            for i, v in enumerate(node):
                walk(v, f"{path}[{i}]")

    walk(instance)
    # WSS text frames must be small enough (contract: <=65536 UTF-8 bytes).
    if schema_ref.startswith("schemas/ws-"):
        size = len(json.dumps(instance, ensure_ascii=False).encode("utf-8"))
        if size > 65536:
            add("$", f"WSS frame exceeds 65536 bytes ({size})")
    return errors


# ---------------------------------------------------------------------------
# Main validation routines
# ---------------------------------------------------------------------------

def check_json_files() -> list[str]:
    errors = []
    for p in sorted(V1.rglob("*.json")):
        try:
            json.loads(p.read_text())
        except Exception as exc:
            errors.append(f"{p.relative_to(ROOT)}: invalid JSON: {exc}")
    return errors


def check_schemas_and_refs() -> list[str]:
    errors = []
    for p, root in schema_roots.items():
        Draft202012Validator.check_schema(root)
        for e in check_refs_in_doc(root, SCHEMAS_DIR):
            errors.append(f"{p}: {e}")
    for e in check_refs_in_doc(OPENAPI, V1):
        errors.append(f"openapi.json: {e}")
    return errors


def check_manifest_fixtures() -> tuple[list[str], int, int]:
    errors = []
    listed = set()
    for f in MANIFEST.get("fixtures", []):
        file_rel = f["file"]
        listed.add(file_rel)
        p = V1 / file_rel
        if not p.exists():
            errors.append(f"missing fixture {file_rel}")
            continue
        if not file_rel.startswith("examples/valid/" if f["expectValid"] else "examples/invalid/"):
            errors.append(f"{file_rel}: fixture is in wrong valid/invalid folder")
        instance = json.loads(p.read_text())
        schema_ref = f["schema"]
        schema_errs = validate_schema(schema_ref, instance)
        if f["expectValid"]:
            if schema_errs:
                msgs = "; ".join(e.message[:160] for e in schema_errs[:4])
                errors.append(f"{file_rel}: expected valid, schema failed: {msgs}")
            else:
                sem = semantic_checks(instance, schema_ref)
                if sem:
                    errors.append(f"{file_rel}: expected valid, semantic failed: {sem[:4]}")
        else:
            if not schema_errs:
                sem = semantic_checks(instance, schema_ref)
                if not sem:
                    errors.append(f"{file_rel}: expected invalid, but passed schema and semantics")
    # Every example file must be listed in manifest.
    for p in sorted(EXAMPLES_DIR.rglob("*.json")):
        rel = p.relative_to(V1).as_posix()
        if rel not in listed:
            errors.append(f"{rel}: example file not in manifest")
    valid_n = sum(1 for f in MANIFEST.get("fixtures", []) if f["expectValid"])
    invalid_n = len(MANIFEST.get("fixtures", [])) - valid_n
    return errors, valid_n, invalid_n


def check_policy_cases() -> list[str]:
    errors = []
    for u in POLICY_CASES["linkUrls"]["valid"]:
        ok, why = validate_link_url(u)
        if not ok:
            errors.append(f"valid link URL rejected: {u!r}: {why}")
    for u in POLICY_CASES["linkUrls"]["invalid"]:
        ok, why = validate_link_url(u)
        if ok:
            errors.append(f"invalid link URL accepted: {u!r}")
    for c in POLICY_CASES["cookie"]["valid"]:
        ok, why = validate_cookie(c)
        if not ok:
            errors.append(f"valid cookie rejected: {why}")
    for c in POLICY_CASES["cookie"]["invalid"]:
        ok, why = validate_cookie(c)
        if ok:
            errors.append(f"invalid cookie accepted: {c!r}")
    for c in POLICY_CASES["cookie"].get("clearValid", []):
        ok, why = validate_clear_cookie(c)
        if not ok:
            errors.append(f"valid clear cookie rejected: {why}")
    for c in POLICY_CASES["cookie"].get("clearInvalid", []):
        ok, why = validate_clear_cookie(c)
        if ok:
            errors.append(f"invalid clear cookie accepted: {c!r}")
    for e in POLICY_CASES["profileEtag"]["valid"]:
        ok, why = validate_etag(e)
        if not ok:
            errors.append(f"valid ETag rejected: {e!r}: {why}")
    for e in POLICY_CASES["profileEtag"]["invalid"]:
        ok, why = validate_etag(e)
        if ok:
            errors.append(f"invalid ETag accepted: {e!r}")
    # Cross-check constants against policy cases to prevent drift.
    expected = {
        ("session", "idleTimeoutSeconds"): POLICY_CASES["sessionTiming"]["idleSeconds"],
        ("session", "absoluteTimeoutSeconds"): POLICY_CASES["sessionTiming"]["absoluteSeconds"],
        ("pairing", "codeTtlSeconds"): POLICY_CASES["pairingTiming"]["codeTtlSeconds"],
        ("pairing", "maxCumulativeAttempts"): POLICY_CASES["pairingTiming"]["maxAttempts"],
        ("pairing", "codeDigits"): POLICY_CASES["pairingTiming"]["codeDigits"],
        ("pairing", "verificationNumberDigits"): POLICY_CASES["pairingTiming"]["verificationDigits"],
        ("wss", "commandExpiryMs"): POLICY_CASES["commandTimingMs"]["clickMax"],
        ("wss", "openLinkStartExpiryMs"): POLICY_CASES["commandTimingMs"]["openLinkMax"],
        ("wss", "updateCommandExpiryMs"): POLICY_CASES["commandTimingMs"]["updateMax"],
        ("wss", "dedupeWindowSeconds"): POLICY_CASES["commandTimingMs"]["dedupeWindowMs"] // 1000,
        ("wss", "heartbeatIntervalSeconds"): POLICY_CASES["commandTimingMs"]["heartbeatIntervalMs"] // 1000,
        ("wss", "heartbeatUnavailableAfterSeconds"): POLICY_CASES["commandTimingMs"]["heartbeatTimeoutMs"] // 1000,
        ("wss", "reconnectBackoffMaxSeconds"): POLICY_CASES["commandTimingMs"]["reconnectMaxMs"] // 1000,
        ("linkPolicy", "maxLengthChars"): POLICY_CASES["limits"]["maxLinkLengthChars"],
        ("linkPolicy", "maxRedirects"): POLICY_CASES["limits"]["maxRedirects"],
        ("linkPolicy", "classifyTimeoutTotalMs"): POLICY_CASES["limits"]["preflightTotalTimeoutMs"],
        ("linkPolicy", "preflightMaxGetBytes"): POLICY_CASES["limits"]["preflightMaxGetBytes"],
        ("transfers", "imageMaxBytes"): POLICY_CASES["limits"]["imageMaxBytes"],
        ("transfers", "imageMaxPixels"): POLICY_CASES["limits"]["imageMaxPixels"],
        ("transfers", "videoMaxBytes"): POLICY_CASES["limits"]["videoMaxBytes"],
        ("transfers", "maxChunkBytes"): POLICY_CASES["limits"]["maxChunkBytes"],
        ("transfers", "temporaryQuotaBytes"): POLICY_CASES["limits"]["temporaryQuotaBytes"],
        ("transfers", "reservedFreeDiskBytes"): POLICY_CASES["limits"]["reservedFreeDiskBytes"],
        ("transfers", "abandonedUploadDeleteSeconds"): POLICY_CASES["limits"]["abandonedUploadDeleteSeconds"],
        ("transfers", "unusedTempDeleteSeconds"): POLICY_CASES["limits"]["unusedTempDeleteSeconds"],
        ("transfers", "absoluteExpirySeconds"): POLICY_CASES["limits"]["absoluteExpirySeconds"],
        ("transfers", "cleanupSweepSeconds"): POLICY_CASES["limits"]["cleanupSweepSeconds"],
        ("audit", "retentionDays"): POLICY_CASES["limits"]["auditRetentionDays"],
    }
    for (section, key), value in expected.items():
        if CONSTANTS.get(section, {}).get(key) != value:
            errors.append(f"constants drift: {section}.{key} != policy-cases {value}")
    if CONSTANTS["transfers"]["enabledIn20"] is not False:
        errors.append("transfers.enabledIn20 must be false")
    renewal = CONSTANTS["pairing"]["renewal"]
    if renewal["challengeTtlSeconds"] != POLICY_CASES["pairingTiming"]["renewalChallengeTtlSeconds"]:
        errors.append("constants drift: pairing.renewal.challengeTtlSeconds != policy-cases")
    if renewal["rotationRecoveryGraceSeconds"] != POLICY_CASES["pairingTiming"]["rotationRecoveryGraceSeconds"]:
        errors.append("constants drift: pairing.renewal.rotationRecoveryGraceSeconds != policy-cases")
    if renewal["challengePurpose"] != "tv_renewal":
        errors.append("renewal challenge purpose must be tv_renewal")
    for flag in (
        "requiresMtls",
        "challengeBoundToAuthenticatedDevice",
        "challengeSingleUse",
        "challengeNonceSingleUse",
        "atomicRotation",
        "recoveryCertificateRequiresRePairingAfterGrace",
    ):
        if renewal.get(flag) is not True:
            errors.append(f"pairing.renewal.{flag} must be true")
    for flag in (
        "emptyCodeLegacyProofAllowed",
        "enrollmentPurposeAllowedForRenewal",
        "replayAllowed",
        "recoveryCertificateAllowsNonRenewalEndpoints",
    ):
        if renewal.get(flag) is not False:
            errors.append(f"pairing.renewal.{flag} must be false")
    if renewal["challengePurpose"] in ("tv_claim", "browser_claim"):
        errors.append("renewal purpose must be distinct from enrollment purposes")
    if renewal["proofDomainPrefix"] == CONSTANTS["pairing"]["proofTranscriptPrefix"]:
        errors.append("renewal transcript prefix must be domain-separated from enrollment")
    if renewal["challengeEndpoint"] != "/v1/tv/certificates/renewal-challenges":
        errors.append("renewal challenge endpoint constant drift")
    if renewal["renewEndpoint"] != "/v1/tv/certificates/renew":
        errors.append("renew endpoint constant drift")
    if CONSTANTS["linkPolicy"]["relayPersistsLink"] is not False or CONSTANTS["linkPolicy"]["relayFetchesContent"] is not False:
        errors.append("link relay must be nonpersistent and non-fetching")
    if CONSTANTS["linkPolicy"]["logLinkAllowed"] is not False or CONSTANTS["linkPolicy"]["errorMessageContainsLinkAllowed"] is not False:
        errors.append("link must not be logged or put in errors")
    if CONSTANTS["wss"]["wakeLockAllowed"] is not False:
        errors.append("wake lock must not be allowed")
    if CONSTANTS["session"]["storageTokenInLocalStorage"] is not False:
        errors.append("localStorage token must not be allowed")
    app_catalog = CONSTANTS.get("appCatalog") or {}
    if app_catalog.get("messageType") != "app.catalog":
        errors.append("appCatalog.messageType must be app.catalog")
    if app_catalog.get("readEndpoint") != "GET /v1/devices/{id}/apps":
        errors.append("appCatalog.readEndpoint drift")
    for key, expected in (
        ("maxVisibleApps", 512),
        ("maxLabelChars", 128),
        ("maxFrameBytes", 65536),
    ):
        if app_catalog.get(key) != expected:
            errors.append(f"appCatalog.{key} must be {expected}")
    for key in (
        "unknownDistinctFromEmpty",
        "openAppUsesLiveCatalogOnly",
    ):
        if app_catalog.get(key) is not True:
            errors.append(f"appCatalog.{key} must be true")
    for key in (
        "labelControlCharsAllowed",
        "duplicatePackageIdsAllowed",
        "hiddenPackageIdsAllowed",
        "profileMutationAllowed",
        "persistAcrossDisconnectOrReplacement",
        "guestReadAllowed",
        "profileFallbackAllowed",
    ):
        if app_catalog.get(key) is not False:
            errors.append(f"appCatalog.{key} must be false")
    if app_catalog.get("allowedReadRoles") != ["room_owner", "family_remote"]:
        errors.append("appCatalog.allowedReadRoles must be owner/family only")
    profile_const = CONSTANTS.get("profile") or {}
    for key in ("strongEtagOnly", "writeRequiresIfMatch", "tvRechecksRevision", "tvAtomicCommitRequired", "noSuccessWithoutTvAck"):
        if profile_const.get(key) is not True:
            errors.append(f"profile.{key} must be true")
    for flag in ("wildcardIfMatchAllowed",):
        if profile_const.get(flag) is not False:
            errors.append(f"profile.{flag} must be false")
    if profile_const.get("commitMessageType") != "profile.commit" or profile_const.get("resultMessageType") != "profile.result":
        errors.append("profile commit/result message types drift")
    if profile_const.get("commitExpiryMs") != 5000:
        errors.append("profile.commitExpiryMs must be 5000")
    for key in (
        "recoveryReplaySameRequestId",
        "recoveryReplayExactOperation",
        "recoveryRequiresDuplicateAppliedAck",
        "recoveryNeverInfersFromStateRevision",
    ):
        if profile_const.get(key) is not True:
            errors.append(f"profile.{key} must be true")
    if profile_const.get("pendingCommitTtlMs") != 600000:
        errors.append("profile.pendingCommitTtlMs must be 600000")
    if profile_const.get("pendingCommitMaxPerDevice") != 1:
        errors.append("profile.pendingCommitMaxPerDevice must be 1")
    if not isinstance(profile_const.get("pendingCommitMaxTotal"), int) or not (1 <= profile_const["pendingCommitMaxTotal"] <= 1024):
        errors.append("profile.pendingCommitMaxTotal must be bounded 1..1024")
    if profile_const.get("durableAppliedReceiptWindowMs") != 600000:
        errors.append("profile.durableAppliedReceiptWindowMs must be 600000")
    profile_copy = profile_const.get("copy") or {}
    for flag in (
        "ownerOnlyBothRooms",
        "requiresProfileReadSource",
        "requiresProfileWriteTarget",
        "sharedPackagesOnly",
        "preserveTargetUniqueAtEnd",
        "preserveTargetUniqueHidden",
        "missingAppsPreviewRequired",
        "explicitConfirmationRequired",
        "acknowledgeMissingPackagesRequired",
        "excludesSecretsHistoryPairing",
    ):
        if profile_copy.get(flag) is not True:
            errors.append(f"profile.copy.{flag} must be true")
    if profile_copy.get("allowsHiddenDisclosureToFamilyGuest") is not False:
        errors.append("profile.copy.allowsHiddenDisclosureToFamilyGuest must be false")
    if profile_copy.get("personalFieldsDefaultExcluded") is not True:
        errors.append("profile.copy.personalFieldsDefaultExcluded must be true")
    if profile_copy.get("allowsExplicitPersonalProfileFields") is not True:
        errors.append("profile.copy.allowsExplicitPersonalProfileFields must be true (SPEC P4 excludes personal fields by default)")
    if profile_copy.get("privateImageBytesAllowed") is not False:
        errors.append("profile.copy.privateImageBytesAllowed must be false")
    if profile_copy.get("defaultExcludedFields") != ["wallpaperId", "roomName", "nickname"]:
        errors.append("profile.copy.defaultExcludedFields drift")
    if profile_copy.get("fields") != ["selectionMode", "order", "hidden", "wallpaperId", "motionEnabled", "roomName", "nickname"]:
        errors.append("profile.copy.fields drift")
    cookie_const = CONSTANTS["transport"]["cookie"]
    if cookie_const.get("domainAttributeAllowed") is not False or cookie_const.get("maxAgeAllowed") is not False:
        errors.append("session cookie must not allow Domain or Max-Age persistence")
    logout = CONSTANTS["session"].get("logout") or {}
    if logout.get("method") != "DELETE" or logout.get("path") != "/v1/session":
        errors.append("session.logout must be DELETE /v1/session")
    for flag in (
        "requiresSessionCookie",
        "requiresHost",
        "requiresOrigin",
        "requiresCsrf",
        "invalidatesCurrentSessionOnly",
        "expiresCookieViaClearDirective",
    ):
        if logout.get(flag) is not True:
            errors.append(f"session.logout.{flag} must be true")
    for flag in ("revokesGrants", "revokesOtherSessions"):
        if logout.get(flag) is not False:
            errors.append(f"session.logout.{flag} must be false")
    clear_cookie = cookie_const.get("clear") or {}
    if clear_cookie.get("allowedOnlyOnLogout") is not True or clear_cookie.get("maxAgeSeconds") != 0:
        errors.append("cookie.clear must be logout-only Max-Age=0")
    continuity = CONSTANTS["session"].get("pairingContinuity") or {}
    for flag in (
        "claimBoundToExistingSessionCookie",
        "mergeRequiresSameActiveSession",
        "rotatesSessionTokenAndCsrfOnGrantAdd",
        "previousSessionTokenInvalidated",
        "unauthenticatedClaimCreatesSeparateSession",
        "grantRevocationPreservesOtherGrantsInSameSession",
    ):
        if continuity.get(flag) is not True:
            errors.append(f"session.pairingContinuity.{flag} must be true")
    if continuity.get("unauthorizedMergeAllowed") is not False:
        errors.append("session.pairingContinuity.unauthorizedMergeAllowed must be false")
    guest_receipt = CONSTANTS["session"].get("guestReceipt") or {}
    if guest_receipt.get("endpoint") != "GET /v1/devices/{id}/commands/{requestId}":
        errors.append("session.guestReceipt.endpoint drift")
    for flag in ("ownSingleUseOpenLinkOnly", "terminalOnlyAfterConsumption"):
        if guest_receipt.get(flag) is not True:
            errors.append(f"session.guestReceipt.{flag} must be true")
    if guest_receipt.get("continuedControlAllowed") is not False:
        errors.append("session.guestReceipt.continuedControlAllowed must be false")
    if not isinstance(guest_receipt.get("retentionSeconds"), int) or guest_receipt.get("retentionSeconds", 0) <= 0:
        errors.append("session.guestReceipt.retentionSeconds must be positive integer")
    local_typing = CONSTANTS.get("localFieldTyping") or {}
    if local_typing.get("enabledIn") != "2.1" or local_typing.get("action") != "field.type":
        errors.append("localFieldTyping action/enabledIn drift")
    if local_typing.get("allowedRoles") != ["room_owner"] or local_typing.get("requiredPermission") != "remote.control":
        errors.append("localFieldTyping must be owner-only with remote.control")
    if local_typing.get("fieldTokens") != ["nickname"] or local_typing.get("maxTextChars") != 32:
        errors.append("localFieldTyping field token/maxText drift")
    for flag in ("requiresHomeForeground","requiresActiveFieldFocus","focusBoundToConnection"):
        if local_typing.get(flag) is not True:
            errors.append(f"localFieldTyping.{flag} must be true")
    for flag in ("controlCharsAllowed","arbitraryKeyInjectionAllowed","globalInputAllowed","systemImeRequired","passwordOrSecretFieldsAllowed"):
        if local_typing.get(flag) is not False:
            errors.append(f"localFieldTyping.{flag} must be false")
    for need in ("blur","room_change","disconnect","grant_revoke","logout","approval_modal","foreground_change"):
        if need not in (local_typing.get("invalidatesOn") or []):
            errors.append(f"localFieldTyping.invalidatesOn missing {need}")
    shots = CONSTANTS.get("screenshots") or {}
    if shots.get("enabledIn") != "2.1" or shots.get("approvalPolicy") != "tv_physical_remote_per_capture":
        errors.append("screenshots approval policy/enabledIn drift")
    if shots.get("allowedRoles") != ["room_owner"] or shots.get("requiredPermission") != "remote.control":
        errors.append("screenshots must be owner-only with remote.control")
    for key, val in (("format","png"),("maxBytes",4194304),("maxWidth",4096),("maxHeight",4096),("approvalTimeoutMs",30000),("deliveryTtlSeconds",15)):
        if shots.get(key) != val:
            errors.append(f"screenshots.{key} must be {val}")
    for flag in ("requiresCapability","physicalApprovalRequiredPerCapture","singleCapturePerApproval","homeWindowOnly","singleDelivery","memoryOnly","deliverOnlyToRequestingSession","invalidatesOnDisconnect","invalidatesOnRevoke","invalidatesOnLogout","invalidatesOnSessionExpiry","invalidatesOnForegroundChange"):
        if shots.get(flag) is not True:
            errors.append(f"screenshots.{flag} must be true")
    for flag in ("protectedContentAllowed","externalAppCaptureAllowed","persistToDisk","logImage","cache"):
        if shots.get(flag) is not False:
            errors.append(f"screenshots.{flag} must be false")
    return errors


def check_openapi() -> list[str]:
    errors = []
    if OPENAPI.get("openapi") != "3.1.0":
        errors.append("openapi version must be 3.1.0")
    if OPENAPI.get("jsonSchemaDialect") != "https://json-schema.org/draft/2020-12/schema":
        errors.append("jsonSchemaDialect must be 2020-12")
    for srv in OPENAPI.get("servers", []):
        if not srv.get("url", "").startswith("https://"):
            errors.append("server URL must be HTTPS")
    required_paths = {
        "/v1/pairings/challenges", "/v1/pairings/claim",
        "/v1/pairings/claims/{claimId}/status", "/v1/session",
        "/v1/devices", "/v1/devices/{id}", "/v1/devices/{id}/commands",
        "/v1/devices/{id}/commands/{requestId}", "/v1/devices/{id}/profile",
        "/v1/devices/{id}/profile/copy-preview", "/v1/devices/{id}/profile/copy",
        "/v1/devices/{id}/apps",
        "/v1/devices/{id}/grants", "/v1/devices/{id}/grants/{grantId}",
        "/v1/devices/{id}/updates", "/v1/devices/{id}/updates/commands",
        "/v1/devices/{id}/updates/commands/{requestId}", "/v1/tv",
        "/v1/tv/pairing-sessions", "/v1/tv/pairing-sessions/{pairingSessionId}",
        "/v1/tv/pairing-claims/{claimId}/decision", "/v1/tv/certificates/renew",
        "/v1/tv/certificates/renewal-challenges",
        "/v1/console/invitations", "/v1/console/pairing-claims",
        "/v1/console/pairing-claims/{claimId}/decision",
        "/v1/console/devices/{deviceId}/revoke",
        "/v1/devices/{id}/transfers", "/v1/transfers/{id}",
        "/v1/transfers/{id}/complete", "/v1/transfers/{id}/content",
        "/v1/devices/{id}/screenshots", "/v1/devices/{id}/screenshots/{requestId}",
        "/v1/devices/{id}/screenshots/{requestId}/content", "/v1/tv/screenshots/{requestId}",
    }
    missing = required_paths - set(OPENAPI.get("paths", {}))
    if missing:
        errors.append(f"openapi missing paths: {sorted(missing)}")
    console_prefix = "/v1/console/"
    transfer_prefixes = ("/v1/transfers/", "/v1/devices/{id}/transfers")
    for path, item in OPENAPI.get("paths", {}).items():
        for method, operation in item.items():
            if method not in ("get", "post", "put", "delete", "patch"):
                continue
            if path.startswith(console_prefix):
                if operation.get("x-masach-transport") != "local-console-only" or operation.get("x-masach-network-listener-forbidden") is not True:
                    errors.append(f"console path {method.upper()} {path} lacks local-only extensions")
            if path.startswith(transfer_prefixes) or path == "/v1/transfers/{id}/content":
                if operation.get("x-masach-enabled-in") != "2.2" or operation.get("x-masach-enabled-in-2.0") is not False:
                    errors.append(f"transfer path {method.upper()} {path} must be reserved for 2.2 and disabled in 2.0")
            if path == "/v1/transfers/{id}/content":
                if operation.get("x-masach-receiver-mtls-only") is not True:
                    errors.append("transfer content read must be receiver mTLS only")
                if operation.get("security") != [{"tvMtls": []}]:
                    errors.append("transfer content read must require tvMtls only")
            if path == "/v1/tv/pairing-claims/{claimId}/decision":
                if operation.get("x-masach-requires-physical-remote") is not True or operation.get("x-masach-command-path-forbidden") is not True:
                    errors.append("TV pairing decision must be physical remote only and forbidden as command path")
            if path == "/v1/tv":
                if operation.get("x-masach-websocket") is not True:
                    errors.append("/v1/tv must document websocket")
                close_codes = operation.get("x-masach-close-codes", {})
                for code in ("4400", "4401", "4403", "4408"):
                    if code not in close_codes:
                        errors.append(f"/v1/tv missing close code {code}")
            # Browser mutating endpoints need Origin + CSRF params.
            if method in ("post", "put", "delete") and path.startswith("/v1/") and not path.startswith(console_prefix) and not path.startswith(("/v1/tv", "/v1/pairings/challenges", "/v1/pairings/claim", "/v1/pairings/claims/{claimId}/status")) and path != "/v1/devices/{id}/grants/{grantId}":
                params = operation.get("parameters", [])
                refs = {p.get("$ref") for p in params if isinstance(p, dict)}
                if "#/components/parameters/Origin" not in refs or "#/components/parameters/Csrf" not in refs:
                    errors.append(f"browser mutation {method.upper()} {path} missing Origin/CSRF params")
    # Renewal endpoints must be mTLS-only and use the distinct tv_renewal flow.
    renewal_ch_path = OPENAPI.get("paths", {}).get("/v1/tv/certificates/renewal-challenges", {}).get("post", {})
    renewal_ch_body = (
        renewal_ch_path.get("requestBody", {})
        .get("content", {})
        .get("application/json", {})
        .get("schema", {})
        .get("$ref")
    )
    renewal_ch_resp = (
        renewal_ch_path.get("responses", {})
        .get("201", {})
        .get("content", {})
        .get("application/json", {})
        .get("schema", {})
        .get("$ref")
    )
    if renewal_ch_path.get("security") != [{"tvMtls": []}]:
        errors.append("renewal challenge endpoint must require tvMtls only")
    if renewal_ch_body != "schemas/pairing.schema.json#/$defs/TvCertificateRenewalChallengeRequest":
        errors.append("renewal challenge request schema ref drift")
    if renewal_ch_resp != "schemas/pairing.schema.json#/$defs/TvCertificateRenewalChallengeResponse":
        errors.append("renewal challenge response schema ref drift")
    renew_path = OPENAPI.get("paths", {}).get("/v1/tv/certificates/renew", {}).get("post", {})
    if renew_path.get("security") != [{"tvMtls": []}]:
        errors.append("certificate renew endpoint must require tvMtls only")
    if CONSTANTS["pairing"]["renewal"]["proofDomainPrefix"] not in renew_path.get("description", ""):
        errors.append("renew endpoint description must document renewal proof domain prefix")
    # Required security schemes.
    schemes = OPENAPI.get("components", {}).get("securitySchemes", {})
    for name in ("cookieAuth", "tvMtls", "consoleSession"):
        if name not in schemes:
            errors.append(f"missing security scheme {name}")
    cookie = schemes.get("cookieAuth", {})
    if cookie.get("name") != "__Host-masach_session":
        errors.append("cookieAuth must use __Host-masach_session")
    # Explicit browser logout must be cookie-only with Origin+CSRF and a clear cookie.
    session_path = OPENAPI.get("paths", {}).get("/v1/session", {})
    session_delete = session_path.get("delete")
    if not isinstance(session_delete, dict):
        errors.append("/v1/session must define DELETE logout")
    else:
        if session_delete.get("security") != [{"cookieAuth": []}]:
            errors.append("/v1/session DELETE must require cookieAuth only")
        refs = {p.get("$ref") for p in session_delete.get("parameters", []) if isinstance(p, dict)}
        if "#/components/parameters/Origin" not in refs or "#/components/parameters/Csrf" not in refs:
            errors.append("/v1/session DELETE must require Origin and CSRF")
        ok_resp = session_delete.get("responses", {}).get("200", {})
        schema_ref = (
            ok_resp.get("content", {})
            .get("application/json", {})
            .get("schema", {})
            .get("$ref")
        )
        if schema_ref != "schemas/session.schema.json#/$defs/SessionLogoutResponse":
            errors.append("/v1/session DELETE 200 response schema drift")
        if "Set-Cookie" not in ok_resp.get("headers", {}):
            errors.append("/v1/session DELETE must document Set-Cookie expiry")
        for code in ("401", "403"):
            if code not in session_delete.get("responses", {}):
                errors.append(f"/v1/session DELETE missing {code} response")
    # Live visible-app catalog path contract.
    apps_path = OPENAPI.get("paths", {}).get("/v1/devices/{id}/apps", {}).get("get")
    if not isinstance(apps_path, dict):
        errors.append("openapi /v1/devices/{id}/apps must define GET")
    else:
        schema_ref = (
            apps_path.get("responses", {})
            .get("200", {})
            .get("content", {})
            .get("application/json", {})
            .get("schema", {})
            .get("$ref")
        )
        if schema_ref != "schemas/catalog.schema.json#/$defs/AppCatalogResponse":
            errors.append("/v1/devices/{id}/apps 200 schema ref drift")
        if "no-store" not in apps_path.get("description", ""):
            errors.append("/v1/devices/{id}/apps must document no-store")
        if "unknown" not in apps_path.get("description", "") or "empty" not in apps_path.get("description", ""):
            errors.append("/v1/devices/{id}/apps must document unknown vs empty")
        if "openApp" not in OPENAPI["paths"]["/v1/devices/{id}/commands"]["post"].get("description", ""):
            errors.append("/commands description must document live catalog openApp validation")
    # 2.1 owner-only copy endpoints and TV atomic confirmation wording.
    copy_prev = OPENAPI.get("paths", {}).get("/v1/devices/{id}/profile/copy-preview", {}).get("post")
    copy_commit = OPENAPI.get("paths", {}).get("/v1/devices/{id}/profile/copy", {}).get("post")
    if not isinstance(copy_prev, dict) or not isinstance(copy_commit, dict):
        errors.append("openapi must define profile copy-preview and copy POST paths")
    else:
        for label, op, expected_ref in (
            ("copy-preview", copy_prev, "schemas/profile.schema.json#/$defs/ProfileCopyPreviewResponse"),
            ("copy", copy_commit, "schemas/profile.schema.json#/$defs/ProfileCopyResult"),
        ):
            if op.get("security") != [{"cookieAuth": []}]:
                errors.append(f"profile {label} must require cookieAuth only")
            refs = {p.get("$ref") for p in op.get("parameters", []) if isinstance(p, dict)}
            for req in ("#/components/parameters/Origin", "#/components/parameters/Csrf"):
                if req not in refs:
                    errors.append(f"profile {label} missing {req}")
            schema_ref = (
                op.get("responses", {}).get("200", {}).get("content", {})
                .get("application/json", {}).get("schema", {}).get("$ref")
            )
            if schema_ref != expected_ref:
                errors.append(f"profile {label} 200 schema ref drift")
            desc = op.get("description", "")
            for phrase in ("Owner-only", "family", "guest", "404", "secrets", "pairing"):
                if phrase not in desc:
                    errors.append(f"profile {label} description missing {phrase!r}")
        if "#/components/parameters/IfMatch" not in {
            p.get("$ref") for p in copy_commit.get("parameters", []) if isinstance(p, dict)
        }:
            errors.append("profile copy commit must require If-Match parameter")
        if not any("ProfileConflictErrorResponse" in str(v) for v in copy_commit.get("responses", {}).get("412", {}).values()):
            errors.append("profile copy commit 412 must reference ProfileConflictErrorResponse")
        if "profile.commit" not in OPENAPI["paths"]["/v1/devices/{id}/profile"]["put"].get("description", "") or "profile.result" not in OPENAPI["paths"]["/v1/devices/{id}/profile"]["put"].get("description", ""):
            errors.append("PUT profile description must document typed profile.commit/profile.result TV ack")
    # Multi-room continuity and bounded guest receipt contract wording.
    claim_desc = OPENAPI["paths"]["/v1/pairings/claim"]["post"].get("description", "")
    if "continuity" not in claim_desc or "cookie" not in claim_desc:
        errors.append("/pairings/claim must document authenticated session continuity binding")
    status_desc = OPENAPI["paths"]["/v1/pairings/claims/{claimId}/status"]["post"].get("description", "")
    if "rotate" not in status_desc or "old cookie" not in status_desc:
        errors.append("/pairings/claims status must document session rotation invalidating old cookie")
    command_status_desc = OPENAPI["paths"]["/v1/devices/{id}/commands/{requestId}"]["get"].get("description", "")
    if "guest" not in command_status_desc or "receipt" not in command_status_desc:
        errors.append("/commands/{requestId} must document bounded guest terminal receipt")
    grant_delete_desc = OPENAPI["paths"]["/v1/devices/{id}/grants/{grantId}"]["delete"].get("description", "")
    if "other" not in grant_delete_desc or "preserv" not in grant_delete_desc:
        errors.append("/grants/{grantId} must document preserving other grants in same session")
    # 2.1 local field typing and approved Home-only still screenshots.
    cmd_desc = OPENAPI["paths"]["/v1/devices/{id}/commands"]["post"].get("description", "")
    if "field.type" not in cmd_desc or "capability" not in cmd_desc:
        errors.append("/commands description must document owner-only capability-gated field.type")
    shot_req = OPENAPI["paths"].get("/v1/devices/{id}/screenshots", {}).get("post")
    if not isinstance(shot_req, dict):
        errors.append("openapi /v1/devices/{id}/screenshots must define POST")
    else:
        if shot_req.get("security") != [{"cookieAuth": []}]:
            errors.append("screenshot request must require cookieAuth only")
        refs = {p.get("$ref") for p in shot_req.get("parameters", []) if isinstance(p, dict)}
        for req in ("#/components/parameters/Origin", "#/components/parameters/Csrf"):
            if req not in refs:
                errors.append(f"screenshot request missing {req}")
        schema_ref = shot_req.get("responses", {}).get("202", {}).get("content", {}).get("application/json", {}).get("schema", {}).get("$ref")
        if schema_ref != "schemas/screenshot.schema.json#/$defs/ScreenshotReceiptResponse":
            errors.append("screenshot request 202 schema ref drift")
        desc = shot_req.get("description", "")
        for phrase in ("Owner-only", "capability", "physical", "Home", "memory", "no-store"):
            if phrase not in desc:
                errors.append(f"screenshot request description missing {phrase!r}")
    for suffix, ref in (
        ("", "schemas/screenshot.schema.json#/$defs/ScreenshotStatusResponse"),
        ("/content", "schemas/screenshot.schema.json#/$defs/ScreenshotContentResponse"),
    ):
        op = OPENAPI["paths"].get(f"/v1/devices/{{id}}/screenshots/{{requestId}}{suffix}", {}).get("get")
        if not isinstance(op, dict):
            errors.append(f"openapi missing screenshot GET {suffix or 'status'}")
            continue
        if op.get("security") != [{"cookieAuth": []}]:
            errors.append(f"screenshot GET {suffix or 'status'} must require cookieAuth only")
        schema_ref = op.get("responses", {}).get("200", {}).get("content", {}).get("application/json", {}).get("schema", {}).get("$ref")
        if schema_ref != ref:
            errors.append(f"screenshot GET {suffix or 'status'} 200 schema ref drift")
        if "no-store" not in op.get("description", ""):
            errors.append(f"screenshot GET {suffix or 'status'} must document no-store")
    upload = OPENAPI["paths"].get("/v1/tv/screenshots/{requestId}", {}).get("post")
    if not isinstance(upload, dict):
        errors.append("openapi /v1/tv/screenshots/{requestId} must define POST")
    else:
        if upload.get("security") != [{"tvMtls": []}]:
            errors.append("screenshot upload must require tvMtls only")
        req_ref = upload.get("requestBody", {}).get("content", {}).get("application/json", {}).get("schema", {}).get("$ref")
        if req_ref != "schemas/screenshot.schema.json#/$defs/ScreenshotUploadRequest":
            errors.append("screenshot upload request schema ref drift")
        resp_ref = upload.get("responses", {}).get("200", {}).get("content", {}).get("application/json", {}).get("schema", {}).get("$ref")
        if resp_ref != "schemas/screenshot.schema.json#/$defs/ScreenshotUploadResponse":
            errors.append("screenshot upload response schema ref drift")
        desc = upload.get("description", "")
        for phrase in ("mTLS", "physical", "no protected", "no external", "never stores"):
            if phrase not in desc:
                errors.append(f"screenshot upload description missing {phrase!r}")
    return errors


def check_secrets() -> list[str]:
    errors = []
    forbidden = [
        "-----BEGIN PRIVATE KEY-----",
        "-----BEGIN EC PRIVATE KEY-----",
        "-----BEGIN RSA PRIVATE KEY-----",
        "keystore.properties",
        "".join(["c7b6f8496613cbdf", "c35cbdfb5cfdef54", "723dc58c3df2cf7b", "a772ccf3a41d05d2"]),
    ]
    for p in sorted(list(V1.rglob("*.json")) + list(V1.rglob("*.md")) + [ROOT / "README.md"]):
        if not p.exists() or p.name == "validate.py":
            continue
        text = p.read_text()
        for marker in forbidden:
            if marker in text:
                errors.append(f"{p.relative_to(ROOT)}: forbidden secret marker {marker[:24]!r}")
    return errors


def main() -> int:
    all_errors = []
    all_errors.extend(check_json_files())
    all_errors.extend(check_schemas_and_refs())
    fixture_errors, valid_n, invalid_n = check_manifest_fixtures()
    all_errors.extend(fixture_errors)
    all_errors.extend(check_policy_cases())
    all_errors.extend(check_protocol_cases())
    all_errors.extend(check_openapi())
    all_errors.extend(check_secrets())
    if all_errors:
        print(f"FAIL: {len(all_errors)} contract validation error(s)", file=sys.stderr)
        for e in all_errors[:80]:
            print(f"- {e}", file=sys.stderr)
        if len(all_errors) > 80:
            print(f"... and {len(all_errors) - 80} more", file=sys.stderr)
        return 1
    print(
        f"PASS: {len(schema_files)} schemas, {valid_n} valid fixtures, {invalid_n} invalid fixtures, "
        f"{len(POLICY_CASES['linkUrls']['valid'])}/{len(POLICY_CASES['linkUrls']['invalid'])} link policy cases, "
        f"{len(OPENAPI['paths'])} OpenAPI paths; offline, no network/services/secrets."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
