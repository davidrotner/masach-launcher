#!/usr/bin/env python3
"""Offline Masach TV stable update metadata tooling.

Generates, signs and verifies release metadata interoperable with
docs/spec/UPDATE-CONTRACT.md and the Kotlin UpdateMetadataVerifier.

This tool never publishes, uploads, tags, builds an APK, or accesses the
network. RSA signing/verification uses the maintained OpenSSL CLI
(SHA256withRSA / RSA PKCS#1 v1.5). Private metadata keys are accepted only
from an explicit path outside this repository.
"""

from __future__ import annotations

import argparse
import calendar
import datetime as dt
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any


SCHEMA = 1
PRODUCT = "tv"
PACKAGE_NAME = "io.github.davidrotner.masach"
CHANNEL = "stable"
REPOSITORY = "davidrotner/masach-launcher"
PROTOCOL = "https"
MIN_SUPPORTED_API = 28
MAX_SUPPORTED_API = 34
MAX_VERSION_CODE = 2_100_000_000
MAX_METADATA_BYTES = 8 * 1024
MAX_APK_BYTES = 64 * 1024 * 1024
MAX_STRING_LENGTH = 512
MAX_NUMBER_DIGITS = 10
MIN_RSA_BITS = 2048
MAX_RSA_BITS = 8192
MAX_SPKI_DER_BYTES = 4096
SIGNATURE_ALGORITHM = "SHA256withRSA"

REQUIRED_FIELDS = (
    "schema",
    "product",
    "package",
    "channel",
    "versionCode",
    "versionName",
    "minApi",
    "sizeBytes",
    "sha256",
    "expiresAt",
    "repository",
    "protocol",
    "url",
    "keyId",
)
INTEGER_FIELDS = frozenset({"schema", "versionCode", "minApi", "sizeBytes"})
TEXT_FIELDS = frozenset(REQUIRED_FIELDS) - INTEGER_FIELDS

STABLE_VERSION_NAME_RE = re.compile(
    r"^(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$"
)
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
KEY_ID_RE = re.compile(r"^[a-z0-9][a-z0-9-]{0,31}$")
EXPIRY_RE = re.compile(
    r"^([0-9]{4})-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])"
    r"T([01][0-9]|2[0-3]):([0-5][0-9]):([0-5][0-9])Z$"
)

SCRIPT_PATH = Path(__file__).resolve()
REPO_ROOT = SCRIPT_PATH.parents[2]


class ToolError(Exception):
    """Operational or input error that should fail closed."""


class ContractError(ToolError):
    """Strict metadata contract rejection with the Kotlin verifier reason name."""

    def __init__(self, reason: str, detail: str | None = None) -> None:
        self.reason = reason
        self.detail = detail or reason
        super().__init__(self.detail)


@dataclass(frozen=True)
class AssetNames:
    tag: str
    apk: str
    metadata: str
    signature: str
    url: str


@dataclass(frozen=True)
class PublicKeyInfo:
    spki_der: bytes
    bits: int
    exponent: int
    signature_length_bytes: int


def current_epoch_seconds() -> int:
    return int(time.time())


def _is_within(path: Path, root: Path) -> bool:
    try:
        path.relative_to(root)
        return True
    except ValueError:
        return False


def require_outside_repo(
    raw_path: str | os.PathLike[str],
    label: str,
    *,
    must_exist: bool = False,
) -> Path:
    """Resolve a path and refuse any path or symlink target inside the repo."""
    expanded = Path(os.path.abspath(os.path.expanduser(os.fspath(raw_path))))
    if _is_within(expanded, REPO_ROOT):
        raise ToolError(f"{label} must be outside the repository")
    if must_exist:
        if not expanded.exists():
            raise ToolError(f"{label} not found")
        resolved = expanded.resolve(strict=True)
    else:
        resolved = expanded.resolve(strict=False)
    if _is_within(resolved, REPO_ROOT):
        raise ToolError(f"{label} must be outside the repository")
    return resolved


def require_valid_version_name(version_name: str) -> str:
    if not isinstance(version_name, str) or not STABLE_VERSION_NAME_RE.fullmatch(version_name):
        raise ContractError(
            "INVALID_VERSION_NAME",
            "versionName must be a stable SemVer X.Y.Z (0..999999999 per part, no prerelease/build)",
        )
    return version_name


def asset_names(version_name: str) -> AssetNames:
    require_valid_version_name(version_name)
    apk = f"Masach-{version_name}.apk"
    metadata = f"Masach-{version_name}.update.json"
    signature = f"Masach-{version_name}.update.sig"
    tag = f"tv-v{version_name}"
    url = (
        f"https://github.com/{REPOSITORY}/releases/download/"
        f"{tag}/{apk}"
    )
    return AssetNames(tag=tag, apk=apk, metadata=metadata, signature=signature, url=url)


def _require_openssl() -> None:
    if shutil.which("openssl") is None:
        raise ToolError("OpenSSL CLI not found in PATH")


def _run_openssl(args: list[str], *, input_bytes: bytes | None = None) -> tuple[int, bytes, bytes]:
    _require_openssl()
    try:
        proc = subprocess.run(
            ["openssl", *args],
            input=input_bytes,
            stdin=subprocess.DEVNULL if input_bytes is None else None,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
            timeout=60,
        )
    except subprocess.TimeoutExpired as exc:
        raise ToolError("OpenSSL command timed out") from exc
    except OSError as exc:
        raise ToolError("failed to run OpenSSL") from exc
    return proc.returncode, proc.stdout, proc.stderr


def _public_key_info_from_der(spki_der: bytes) -> PublicKeyInfo:
    if not spki_der or len(spki_der) > MAX_SPKI_DER_BYTES:
        raise ToolError("invalid RSA public key: SPKI DER must be 1..4096 bytes")

    # Re-encode through OpenSSL to reject malformed, non-canonical or trailing data.
    rc, canonical, _ = _run_openssl(
        ["pkey", "-pubin", "-inform", "DER", "-outform", "DER"],
        input_bytes=spki_der,
    )
    if rc != 0 or not canonical or canonical != spki_der:
        raise ToolError("invalid RSA public key (expected canonical SPKI DER)")

    rc, text_bytes, _ = _run_openssl(
        ["pkey", "-pubin", "-inform", "DER", "-text", "-noout"],
        input_bytes=canonical,
    )
    if rc != 0 or not text_bytes:
        raise ToolError("invalid RSA public key")
    try:
        text = text_bytes.decode("ascii")
    except UnicodeDecodeError as exc:
        raise ToolError("invalid RSA public key") from exc

    key_match = re.search(r"^Public-Key:\s*\((\d+) bit\)\s*$", text, re.MULTILINE)
    exponent_match = re.search(r"^Exponent:\s*(\d+)(?:\s|$)", text, re.MULTILINE)
    if key_match is None or exponent_match is None:
        raise ToolError("invalid RSA public key")
    bits = int(key_match.group(1))
    exponent = int(exponent_match.group(1))
    if bits < MIN_RSA_BITS or bits > MAX_RSA_BITS:
        raise ToolError(f"RSA public key must be {MIN_RSA_BITS}..{MAX_RSA_BITS} bits")
    if exponent < 3 or exponent % 2 == 0:
        raise ToolError("RSA public exponent must be odd and at least 3")
    return PublicKeyInfo(
        spki_der=canonical,
        bits=bits,
        exponent=exponent,
        signature_length_bytes=(bits + 7) // 8,
    )


def public_key_from_der(spki_der: bytes) -> PublicKeyInfo:
    return _public_key_info_from_der(spki_der)


def public_key_from_file(raw_path: str | os.PathLike[str]) -> PublicKeyInfo:
    path = Path(os.path.abspath(os.path.expanduser(os.fspath(raw_path))))
    if not path.is_file():
        raise ToolError("public key file not found")
    with path.open("rb") as handle:
        raw = handle.read(65537)
    if len(raw) > 65536:
        raise ToolError("invalid RSA public key: file too large")
    if raw.lstrip().startswith(b"-----BEGIN PUBLIC KEY-----"):
        rc, der, _ = _run_openssl(
            ["pkey", "-pubin", "-inform", "PEM", "-outform", "DER"],
            input_bytes=raw,
        )
        if rc != 0 or not der:
            raise ToolError("invalid RSA public key (PEM SPKI)")
    else:
        der = raw
    return _public_key_info_from_der(der)


def _verify_rsa_signature(spki_der: bytes, metadata_bytes: bytes, signature_bytes: bytes) -> bool:
    _require_openssl()
    try:
        with tempfile.TemporaryDirectory(prefix="masach-update-verify-") as tmp:
            tmp_dir = Path(tmp)
            public_der = tmp_dir / "public.der"
            signature_file = tmp_dir / "signature.sig"
            public_der.write_bytes(spki_der)
            signature_file.write_bytes(signature_bytes)
            rc, _, _ = _run_openssl(
                [
                    "dgst",
                    "-sha256",
                    "-verify",
                    str(public_der),
                    "-keyform",
                    "DER",
                    "-signature",
                    str(signature_file),
                ],
                input_bytes=metadata_bytes,
            )
            return rc == 0
    except (OSError, ToolError):
        return False


def _derived_public_key_from_private_key(
    private_key_path: Path,
    passphrase_file: Path | None = None,
) -> PublicKeyInfo:
    args = ["pkey", "-in", str(private_key_path), "-pubout", "-outform", "DER"]
    if passphrase_file is not None:
        args.extend(["-passin", f"file:{passphrase_file}"])
    rc, spki_der, _ = _run_openssl(args)
    if rc != 0 or not spki_der:
        raise ToolError("private key could not be read or used")
    return _public_key_info_from_der(spki_der)


def sign_detached(
    metadata_bytes: bytes,
    private_key_path: str | os.PathLike[str],
    passphrase_file: str | os.PathLike[str] | None = None,
) -> tuple[bytes, PublicKeyInfo]:
    """Sign exact metadata bytes with SHA256withRSA and self-verify the result."""
    key_path = require_outside_repo(private_key_path, "private key", must_exist=True)
    if not key_path.is_file():
        raise ToolError("private key path is not a regular file")
    pass_path: Path | None = None
    if passphrase_file is not None:
        pass_path = require_outside_repo(passphrase_file, "passphrase file", must_exist=True)
        if not pass_path.is_file():
            raise ToolError("passphrase file is not a regular file")

    key_info = _derived_public_key_from_private_key(key_path, pass_path)
    args = ["dgst", "-sha256"]
    if pass_path is not None:
        args.extend(["-passin", f"file:{pass_path}"])
    args.extend(["-sign", str(key_path)])
    rc, signature, _ = _run_openssl(args, input_bytes=metadata_bytes)
    if rc != 0 or len(signature) != key_info.signature_length_bytes:
        raise ToolError("OpenSSL failed to produce an RSA SHA-256 signature")
    if not _verify_rsa_signature(key_info.spki_der, metadata_bytes, signature):
        raise ToolError("OpenSSL self-verification of the new signature failed")
    return signature, key_info


def hash_apk_file(apk_path: str | os.PathLike[str]) -> tuple[int, str]:
    path = Path(os.path.abspath(os.path.expanduser(os.fspath(apk_path))))
    if not path.is_file():
        raise ToolError("APK file not found")
    digest = hashlib.sha256()
    size = 0
    try:
        with path.open("rb") as handle:
            while True:
                chunk = handle.read(1024 * 1024)
                if not chunk:
                    break
                size += len(chunk)
                if size > MAX_APK_BYTES:
                    raise ToolError(f"APK exceeds {MAX_APK_BYTES} bytes")
                digest.update(chunk)
    except OSError as exc:
        raise ToolError("APK file could not be read") from exc
    if size < 1:
        raise ToolError("APK file is empty")
    return size, digest.hexdigest()


def _parse_flat_json(data: bytes) -> dict[str, Any] | None:
    """Mirror FlatJsonParser from UpdateMetadataVerifier.kt."""
    pos = 0
    length = len(data)

    def skip_whitespace() -> None:
        nonlocal pos
        while pos < length and data[pos] in (0x20, 0x09, 0x0A, 0x0D):
            pos += 1

    def parse_string() -> str | None:
        nonlocal pos
        if pos >= length or data[pos] != 0x22:
            return None
        pos += 1
        value = bytearray()
        while pos < length:
            byte = data[pos]
            if byte == 0x22:
                pos += 1
                return value.decode("ascii")
            if byte < 0x20 or byte > 0x7E or byte == 0x5C:
                return None
            if len(value) >= MAX_STRING_LENGTH:
                return None
            value.append(byte)
            pos += 1
        return None

    def parse_number() -> int | None:
        nonlocal pos
        start = pos
        if data[pos] == 0x30:
            pos += 1
            if pos < length and 0x30 <= data[pos] <= 0x39:
                return None
        else:
            while pos < length and 0x30 <= data[pos] <= 0x39:
                pos += 1
                if pos - start > MAX_NUMBER_DIGITS:
                    return None
        try:
            return int(data[start:pos].decode("ascii"))
        except (UnicodeDecodeError, ValueError):
            return None

    skip_whitespace()
    if pos >= length or data[pos] != 0x7B:
        return None
    pos += 1
    skip_whitespace()
    fields: dict[str, Any] = {}
    if pos < length and data[pos] == 0x7D:
        pos += 1
        skip_whitespace()
        return fields if pos == length else None

    while True:
        skip_whitespace()
        key = parse_string()
        if key is None or key in fields:
            return None
        skip_whitespace()
        if pos >= length or data[pos] != 0x3A:
            return None
        pos += 1
        skip_whitespace()
        if pos >= length:
            return None
        byte = data[pos]
        if byte == 0x22:
            value: Any = parse_string()
            if value is None:
                return None
        elif 0x30 <= byte <= 0x39:
            value = parse_number()
            if value is None:
                return None
        else:
            return None
        fields[key] = value
        skip_whitespace()
        if pos >= length:
            return None
        separator = data[pos]
        if separator == 0x2C:
            pos += 1
        elif separator == 0x7D:
            pos += 1
            skip_whitespace()
            return fields if pos == length else None
        else:
            return None


def parse_metadata_json(metadata_bytes: bytes) -> dict[str, Any]:
    fields = _parse_flat_json(metadata_bytes)
    if fields is None or set(fields.keys()) != set(REQUIRED_FIELDS):
        raise ContractError("MALFORMED_METADATA", "metadata is not strict flat contract JSON")
    if len(fields) != len(REQUIRED_FIELDS):
        raise ContractError("MALFORMED_METADATA", "metadata has duplicate or missing fields")
    for name in INTEGER_FIELDS:
        value = fields[name]
        if type(value) is not int:
            raise ContractError("MALFORMED_METADATA", f"field {name} must be an integer")
    for name in TEXT_FIELDS:
        if type(fields[name]) is not str:
            raise ContractError("MALFORMED_METADATA", f"field {name} must be a string")
    return fields


def _parse_expiry_epoch(expires_at: str) -> int | None:
    match = EXPIRY_RE.fullmatch(expires_at)
    if match is None:
        return None
    year = int(match.group(1))
    month = int(match.group(2))
    day = int(match.group(3))
    hour = int(match.group(4))
    minute = int(match.group(5))
    second = int(match.group(6))
    leap = year % 4 == 0 and (year % 100 != 0 or year % 400 == 0)
    days_in_month = (
        31,
        29 if leap else 28,
        31,
        30,
        31,
        30,
        31,
        31,
        30,
        31,
        30,
        31,
    )
    if day > days_in_month[month - 1]:
        return None
    if year == 0:
        # java.time.Instant.parse accepts the proleptic ISO year 0000; mirror it.
        base = dt.datetime(400, month, day, hour, minute, second)
        return calendar.timegm(base.timetuple()) - 146097 * 86400
    try:
        parsed = dt.datetime(year, month, day, hour, minute, second)
    except ValueError:
        return None
    return calendar.timegm(parsed.timetuple())


def validate_fields(
    fields: dict[str, Any],
    *,
    expected_key_id: str | None = None,
    installed_version_code: int | None = None,
    device_api: int | None = None,
    now_epoch_seconds: int | None = None,
) -> dict[str, Any]:
    if not isinstance(fields, dict) or set(fields.keys()) != set(REQUIRED_FIELDS):
        raise ContractError("MALFORMED_METADATA", "metadata fields do not match the contract")
    for name in INTEGER_FIELDS:
        if type(fields[name]) is not int:
            raise ContractError("MALFORMED_METADATA", f"field {name} must be an integer")
    for name in TEXT_FIELDS:
        if type(fields[name]) is not str:
            raise ContractError("MALFORMED_METADATA", f"field {name} must be a string")

    schema = fields["schema"]
    product = fields["product"]
    package_name = fields["package"]
    channel = fields["channel"]
    version_code = fields["versionCode"]
    version_name = fields["versionName"]
    min_api = fields["minApi"]
    size_bytes = fields["sizeBytes"]
    sha256 = fields["sha256"]
    expires_at = fields["expiresAt"]
    repository = fields["repository"]
    protocol = fields["protocol"]
    url = fields["url"]
    key_id = fields["keyId"]

    if schema != SCHEMA:
        raise ContractError("UNSUPPORTED_SCHEMA")
    if product != PRODUCT:
        raise ContractError("UNSUPPORTED_PRODUCT")
    if package_name != PACKAGE_NAME:
        raise ContractError("UNSUPPORTED_PACKAGE")
    if channel != CHANNEL:
        raise ContractError("UNSUPPORTED_CHANNEL")
    if repository != REPOSITORY:
        raise ContractError("UNSUPPORTED_REPOSITORY")
    if protocol != PROTOCOL:
        raise ContractError("UNSUPPORTED_PROTOCOL")

    if not STABLE_VERSION_NAME_RE.fullmatch(version_name):
        raise ContractError("INVALID_VERSION_NAME")

    if version_code < 1 or version_code > MAX_VERSION_CODE:
        raise ContractError("INVALID_VERSION_CODE")
    if installed_version_code is not None and version_code <= installed_version_code:
        raise ContractError("VERSION_NOT_NEWER")

    if min_api < MIN_SUPPORTED_API or min_api > MAX_SUPPORTED_API:
        raise ContractError("INVALID_MIN_API")
    if device_api is not None and min_api > device_api:
        raise ContractError("DEVICE_API_TOO_LOW")

    if size_bytes < 1 or size_bytes > MAX_APK_BYTES:
        raise ContractError("INVALID_SIZE")
    if not SHA256_RE.fullmatch(sha256):
        raise ContractError("INVALID_SHA256")
    if not KEY_ID_RE.fullmatch(key_id):
        raise ContractError("INVALID_KEY_ID")
    if expected_key_id is not None and key_id != expected_key_id:
        raise ContractError("KEY_ID_MISMATCH")

    expires_epoch = _parse_expiry_epoch(expires_at)
    if expires_epoch is None:
        raise ContractError("INVALID_EXPIRY")
    now = current_epoch_seconds() if now_epoch_seconds is None else now_epoch_seconds
    if expires_epoch <= now:
        raise ContractError("EXPIRED")

    expected_url = asset_names(version_name).url
    if url != expected_url:
        raise ContractError("INVALID_URL")

    return {name: fields[name] for name in REQUIRED_FIELDS}


def build_metadata_bytes(
    *,
    version_name: str,
    version_code: int,
    min_api: int,
    size_bytes: int,
    sha256: str,
    expires_at: str,
    key_id: str,
    now_epoch_seconds: int | None = None,
) -> bytes:
    url = (
        f"https://github.com/{REPOSITORY}/releases/download/"
        f"tv-v{version_name}/Masach-{version_name}.apk"
    )
    fields: dict[str, Any] = {
        "schema": SCHEMA,
        "product": PRODUCT,
        "package": PACKAGE_NAME,
        "channel": CHANNEL,
        "versionCode": version_code,
        "versionName": version_name,
        "minApi": min_api,
        "sizeBytes": size_bytes,
        "sha256": sha256,
        "expiresAt": expires_at,
        "repository": REPOSITORY,
        "protocol": PROTOCOL,
        "url": url,
        "keyId": key_id,
    }
    now = current_epoch_seconds() if now_epoch_seconds is None else now_epoch_seconds
    validated = validate_fields(
        fields,
        expected_key_id=key_id,
        now_epoch_seconds=now,
    )
    chunks: list[str] = []
    for name in REQUIRED_FIELDS:
        value = validated[name]
        if name in INTEGER_FIELDS:
            chunks.append(f'"{name}":{value}')
        else:
            if any(ord(char) < 0x20 or ord(char) > 0x7E or char in '"\\' for char in value):
                raise ContractError("MALFORMED_METADATA")
            chunks.append(f'"{name}":"{value}"')
    metadata_bytes = ("{" + ",".join(chunks) + "}").encode("ascii")
    if len(metadata_bytes) > MAX_METADATA_BYTES:
        raise ContractError("METADATA_SIZE_INVALID")
    # Round-trip via the strict parser so generated bytes match the verifier.
    parsed = parse_metadata_json(metadata_bytes)
    validate_fields(parsed, expected_key_id=key_id, now_epoch_seconds=now)
    return metadata_bytes


def verify_metadata_bytes(
    metadata_bytes: bytes,
    signature_bytes: bytes,
    anchor: PublicKeyInfo | None,
    expected_key_id: str,
    installed_version_code: int,
    device_api: int,
    now_epoch_seconds: int | None = None,
) -> dict[str, Any]:
    if anchor is None:
        raise ContractError("MISSING_TRUST_ANCHOR")
    if not isinstance(expected_key_id, str) or not KEY_ID_RE.fullmatch(expected_key_id):
        raise ContractError("INVALID_KEY_ID", "trust anchor keyId is invalid")
    if not isinstance(metadata_bytes, (bytes, bytearray)):
        raise ToolError("metadata must be bytes")
    if len(metadata_bytes) == 0 or len(metadata_bytes) > MAX_METADATA_BYTES:
        raise ContractError("METADATA_SIZE_INVALID")
    if not isinstance(signature_bytes, (bytes, bytearray)):
        raise ToolError("signature must be bytes")
    if len(signature_bytes) != anchor.signature_length_bytes:
        raise ContractError("INVALID_SIGNATURE_LENGTH")
    if not _verify_rsa_signature(anchor.spki_der, bytes(metadata_bytes), bytes(signature_bytes)):
        raise ContractError("INVALID_SIGNATURE")
    parsed = parse_metadata_json(bytes(metadata_bytes))
    return validate_fields(
        parsed,
        expected_key_id=expected_key_id,
        installed_version_code=installed_version_code,
        device_api=device_api,
        now_epoch_seconds=now_epoch_seconds,
    )


def _read_limited(path: Path, limit: int) -> bytes:
    with path.open("rb") as handle:
        return handle.read(limit + 1)


def _parse_cli_nonnegative_int(value: str) -> int:
    if not re.fullmatch(r"0|[1-9][0-9]*", value):
        raise argparse.ArgumentTypeError("must be a non-negative decimal integer")
    return int(value)


def _parse_cli_positive_int(value: str) -> int:
    parsed = _parse_cli_nonnegative_int(value)
    if parsed < 1:
        raise argparse.ArgumentTypeError("must be a positive decimal integer")
    return parsed


def command_generate(args: argparse.Namespace) -> int:
    version_name = require_valid_version_name(args.version_name)
    names = asset_names(version_name)
    apk_path = Path(os.path.abspath(os.path.expanduser(args.apk)))
    if not apk_path.is_file():
        raise ToolError("APK file not found")
    if apk_path.name != names.apk:
        raise ToolError(f"APK filename must be exactly {names.apk}")

    out_dir = require_outside_repo(args.out_dir, "--out-dir")
    if out_dir.exists() and not out_dir.is_dir():
        raise ToolError("--out-dir exists and is not a directory")
    out_dir.mkdir(parents=True, exist_ok=True)
    if _is_within(out_dir.resolve(), REPO_ROOT):
        raise ToolError("--out-dir must be outside the repository")

    size_bytes, sha256 = hash_apk_file(apk_path)
    now = current_epoch_seconds()
    metadata_bytes = build_metadata_bytes(
        version_name=version_name,
        version_code=args.version_code,
        min_api=args.min_api,
        size_bytes=size_bytes,
        sha256=sha256,
        expires_at=args.expires_at,
        key_id=args.key_id,
        now_epoch_seconds=now,
    )
    target = out_dir / names.metadata
    if target.exists():
        raise ToolError(f"metadata output already exists: {target}")
    try:
        with target.open("xb") as handle:
            handle.write(metadata_bytes)
    except FileExistsError as exc:
        raise ToolError(f"metadata output already exists: {target}") from exc
    except OSError as exc:
        raise ToolError("metadata output could not be written") from exc

    print(f"GENERATED metadata: {target}")
    print(f"tag: {names.tag}")
    print(f"apkAsset: {names.apk}")
    print(f"metadataAsset: {names.metadata}")
    print(f"signatureAsset: {names.signature}")
    print(f"sizeBytes: {size_bytes}")
    print(f"sha256: {sha256}")
    print(f"expiresAt: {args.expires_at}")
    print(f"keyId: {args.key_id}")
    print(f"url: {names.url}")
    return 0


def command_sign(args: argparse.Namespace) -> int:
    metadata_path = Path(os.path.abspath(os.path.expanduser(args.metadata)))
    if not metadata_path.is_file():
        raise ToolError("metadata file not found")
    try:
        metadata_bytes = _read_limited(metadata_path, MAX_METADATA_BYTES)
    except OSError as exc:
        raise ToolError("metadata file could not be read") from exc
    if len(metadata_bytes) == 0 or len(metadata_bytes) > MAX_METADATA_BYTES:
        raise ContractError("METADATA_SIZE_INVALID")
    parsed = parse_metadata_json(metadata_bytes)
    fields = validate_fields(parsed, now_epoch_seconds=current_epoch_seconds())
    names = asset_names(fields["versionName"])
    if metadata_path.name != names.metadata:
        raise ToolError(f"metadata filename must be exactly {names.metadata}")

    if args.sig_out is not None:
        sig_candidate = Path(os.path.expanduser(args.sig_out))
        if sig_candidate.name != names.signature:
            raise ToolError(f"signature filename must be exactly {names.signature}")
        sig_path = require_outside_repo(sig_candidate, "--sig-out")
    else:
        sig_path = require_outside_repo(metadata_path.with_name(names.signature), "signature output")
    if sig_path.exists():
        raise ToolError(f"signature output already exists: {sig_path}")
    if not sig_path.parent.is_dir():
        raise ToolError("signature output directory not found")

    signature, key_info = sign_detached(
        metadata_bytes,
        args.private_key,
        args.passphrase_file,
    )
    try:
        with sig_path.open("xb") as handle:
            handle.write(signature)
    except FileExistsError as exc:
        raise ToolError(f"signature output already exists: {sig_path}") from exc
    except OSError as exc:
        raise ToolError("signature output could not be written") from exc

    print(f"SIGNED signature: {sig_path}")
    print(f"algorithm: {SIGNATURE_ALGORITHM}")
    print(f"keyBits: {key_info.bits}")
    print(f"signatureBytes: {len(signature)}")
    print(f"keyId: {fields['keyId']}")
    return 0


def command_verify(args: argparse.Namespace) -> int:
    if args.release_dir is not None:
        if args.version_name is None:
            raise ToolError("--version-name is required with --release-dir")
        if args.metadata is not None or args.signature is not None or args.apk is not None:
            raise ToolError("use either --release-dir or --metadata/--signature/--apk, not both")
        version_name = require_valid_version_name(args.version_name)
        names = asset_names(version_name)
        release_dir = Path(os.path.abspath(os.path.expanduser(args.release_dir)))
        if not release_dir.is_dir():
            raise ToolError("release directory not found")
        metadata_path = release_dir / names.metadata
        signature_path = release_dir / names.signature
        apk_path: Path | None = release_dir / names.apk
        expected_version_name: str | None = version_name
    else:
        if args.version_name is not None:
            raise ToolError("--version-name is only valid with --release-dir")
        if args.metadata is None or args.signature is None:
            raise ToolError("provide --release-dir or both --metadata and --signature")
        metadata_path = Path(os.path.abspath(os.path.expanduser(args.metadata)))
        signature_path = Path(os.path.abspath(os.path.expanduser(args.signature)))
        apk_path = (
            Path(os.path.abspath(os.path.expanduser(args.apk)))
            if args.apk is not None
            else None
        )
        expected_version_name = None

    if not metadata_path.is_file():
        raise ToolError("metadata file not found")
    if not signature_path.is_file():
        raise ToolError("signature file not found")
    if apk_path is not None and not apk_path.is_file():
        raise ToolError("APK file not found")

    public_key = public_key_from_file(args.public_key)
    if not KEY_ID_RE.fullmatch(args.key_id):
        raise ContractError("INVALID_KEY_ID", "trust anchor keyId is invalid")

    try:
        metadata_bytes = _read_limited(metadata_path, MAX_METADATA_BYTES)
        # Read at most one byte beyond the largest possible 8192-bit RSA signature.
        signature_bytes = _read_limited(signature_path, 1024)
    except OSError as exc:
        raise ToolError("metadata or signature file could not be read") from exc

    fields = verify_metadata_bytes(
        metadata_bytes,
        signature_bytes,
        public_key,
        args.key_id,
        args.installed_version_code,
        args.device_api,
        now_epoch_seconds=current_epoch_seconds(),
    )
    names = asset_names(fields["versionName"])
    if expected_version_name is not None and fields["versionName"] != expected_version_name:
        raise ToolError(
            f"metadata versionName {fields['versionName']} does not match requested {expected_version_name}"
        )
    if metadata_path.name != names.metadata:
        raise ToolError(f"metadata filename must be exactly {names.metadata}")
    if signature_path.name != names.signature:
        raise ToolError(f"signature filename must be exactly {names.signature}")

    apk_size: int | None = None
    apk_sha256: str | None = None
    if apk_path is not None:
        if apk_path.name != names.apk:
            raise ToolError(f"APK filename must be exactly {names.apk}")
        apk_size, apk_sha256 = hash_apk_file(apk_path)
        if apk_size != fields["sizeBytes"]:
            raise ToolError(
                f"APK size {apk_size} does not match signed sizeBytes {fields['sizeBytes']}"
            )
        if apk_sha256 != fields["sha256"]:
            raise ToolError("APK SHA-256 does not match signed sha256")

    print("VERIFIED")
    print(f"tag: {names.tag}")
    print(f"versionName: {fields['versionName']}")
    print(f"versionCode: {fields['versionCode']}")
    print(f"package: {fields['package']}")
    print(f"channel: {fields['channel']}")
    print(f"minApi: {fields['minApi']}")
    print(f"sizeBytes: {fields['sizeBytes']}")
    print(f"sha256: {fields['sha256']}")
    print(f"expiresAt: {fields['expiresAt']}")
    print(f"keyId: {fields['keyId']}")
    print(f"url: {fields['url']}")
    print(f"algorithm: {SIGNATURE_ALGORITHM}")
    print(f"keyBits: {public_key.bits}")
    if apk_sha256 is not None:
        print(f"apkChecked: {apk_path}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="update_metadata.py",
        description=(
            "Offline Masach TV update metadata generator, detached signer and "
            "verifier. Never publishes or accesses the network."
        ),
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    generate = subparsers.add_parser(
        "generate",
        help="generate Masach-<versionName>.update.json from an exact-named APK",
    )
    generate.add_argument("--apk", required=True, help="APK named Masach-<versionName>.apk")
    generate.add_argument("--out-dir", required=True, help="staging directory outside the repo")
    generate.add_argument("--version-name", required=True, help="strict stable X.Y.Z")
    generate.add_argument("--version-code", required=True, type=_parse_cli_positive_int)
    generate.add_argument("--min-api", required=True, type=_parse_cli_positive_int)
    generate.add_argument("--expires-at", required=True, help="strict UTC YYYY-MM-DDTHH:MM:SSZ")
    generate.add_argument("--key-id", required=True, help="anchor keyId, lowercase pattern")
    generate.set_defaults(handler=command_generate)

    sign = subparsers.add_parser(
        "sign",
        help="create Masach-<versionName>.update.sig over the exact metadata bytes",
    )
    sign.add_argument("--metadata", required=True, help="exact Masach-<versionName>.update.json")
    sign.add_argument(
        "--private-key",
        required=True,
        help="RSA private key path explicitly outside the repository",
    )
    sign.add_argument(
        "--sig-out",
        default=None,
        help="optional exact Masach-<versionName>.update.sig output path outside the repo",
    )
    sign.add_argument(
        "--passphrase-file",
        default=None,
        help="optional passphrase file outside the repository for an encrypted private key",
    )
    sign.set_defaults(handler=command_sign)

    verify = subparsers.add_parser(
        "verify",
        help="verify signature, contract fields and optional APK/release assets",
    )
    verify.add_argument("--release-dir", default=None, help="directory with the three exact assets")
    verify.add_argument("--version-name", default=None, help="required with --release-dir")
    verify.add_argument("--metadata", default=None, help="Masach-<versionName>.update.json")
    verify.add_argument("--signature", default=None, help="Masach-<versionName>.update.sig")
    verify.add_argument("--apk", default=None, help="optional APK to check size and SHA-256")
    verify.add_argument("--public-key", required=True, help="SPKI public key file (DER or PEM)")
    verify.add_argument("--key-id", required=True, help="trusted anchor keyId")
    verify.add_argument(
        "--installed-version-code",
        required=True,
        type=_parse_cli_nonnegative_int,
        help="currently installed versionCode (metadata code must be larger)",
    )
    verify.add_argument(
        "--device-api",
        required=True,
        type=_parse_cli_positive_int,
        help="device API level (metadata minApi must not exceed it)",
    )
    verify.set_defaults(handler=command_verify)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(sys.argv[1:] if argv is None else argv)
    try:
        return args.handler(args)
    except ContractError as exc:
        print(f"REJECTED {exc.reason}: {exc.detail}", file=sys.stderr)
        return 1
    except ToolError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("ERROR: interrupted", file=sys.stderr)
        return 130
    except Exception:
        # Fail closed without dumping potentially sensitive environment details.
        print("ERROR: unexpected failure", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
