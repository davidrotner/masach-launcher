#!/usr/bin/env python3
"""Offline tests for scripts/update-metadata/update_metadata.py.

All fixtures are synthetic and all RSA keys are ephemeral test-only keys
generated with OpenSSL under a temporary directory outside the repository.
No production key, network, Gradle build, device or publishing path is used.
"""

from __future__ import annotations

import calendar
import datetime as dt
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))
import update_metadata as um  # noqa: E402

CLI = SCRIPT_DIR / "update_metadata.py"
PYTHON = sys.executable
DEFAULT_KEY_ID = "tv-update-test-1"
DEFAULT_SHA256 = "0123456789abcdef" * 4
DEFAULT_EXPIRES_AT = "2027-01-15T00:00:00Z"
DEFAULT_NOW = calendar.timegm(dt.datetime(2027, 1, 14, 0, 0, 0).timetuple())
_DEFAULT_ANCHOR = object()
DEFAULTS = {
    "schema": 1,
    "product": "tv",
    "package": "io.github.davidrotner.masach",
    "channel": "stable",
    "versionCode": 2,
    "versionName": "1.1.0",
    "minApi": 28,
    "sizeBytes": 2_120_000,
    "sha256": DEFAULT_SHA256,
    "expiresAt": DEFAULT_EXPIRES_AT,
    "repository": "davidrotner/masach-launcher",
    "protocol": "https",
    "url": "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk",
    "keyId": DEFAULT_KEY_ID,
}


def canonical_json(**overrides):
    fields = {**DEFAULTS, **overrides}
    parts = []
    for name in um.REQUIRED_FIELDS:
        value = fields[name]
        if type(value) is int:
            token = str(value)
        else:
            token = '"' + value + '"'
        parts.append(f'"{name}":{token}')
    return ("{" + ",".join(parts) + "}").encode("utf-8")


def run_cli(*args):
    return subprocess.run(
        [PYTHON, str(CLI), *map(str, args)],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=False,
    )


def openssl_check(args, *, input_bytes=None):
    proc = subprocess.run(
        ["openssl", *args],
        input=input_bytes,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"openssl test helper failed: {' '.join(args)}")
    return proc.stdout


def generate_rsa_key(path: Path, bits: int = 2048) -> None:
    openssl_check(
        [
            "genpkey",
            "-algorithm",
            "RSA",
            "-pkeyopt",
            f"rsa_keygen_bits:{bits}",
            "-out",
            str(path),
        ]
    )


class KeyFixture:
    def __init__(
        self,
        private_path: Path,
        public_der_path: Path,
        public_pem_path: Path,
        *,
        valid_anchor: bool = True,
    ):
        self.private_path = private_path
        self.public_der_path = public_der_path
        self.public_pem_path = public_pem_path
        self.public_der = public_der_path.read_bytes()
        self.public = um.public_key_from_der(self.public_der) if valid_anchor else None

    def raw_sign(self, data: bytes) -> bytes:
        return openssl_check(["dgst", "-sha256", "-sign", str(self.private_path)], input_bytes=data)


class UpdateMetadataToolTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        base = Path("/tmp/opencode")
        if not base.is_dir():
            base = Path(tempfile.gettempdir())
        cls.tmp = Path(tempfile.mkdtemp(prefix="masach-update-metadata-test-", dir=str(base)))
        if um._is_within(cls.tmp.resolve(), um.REPO_ROOT):
            raise RuntimeError("test temp directory must be outside the repository")
        cls.keys_dir = cls.tmp / "keys"
        cls.keys_dir.mkdir()
        cls.key1 = cls._make_key("key1")
        cls.key2 = cls._make_key("key2")
        cls.weak = cls._make_key("weak-1024", bits=1024)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    @classmethod
    def _make_key(cls, name: str, bits: int = 2048) -> KeyFixture:
        private_path = cls.keys_dir / f"{name}.pem"
        public_der_path = cls.keys_dir / f"{name}.pub.der"
        public_pem_path = cls.keys_dir / f"{name}.pub.pem"
        generate_rsa_key(private_path, bits)
        openssl_check(
            ["pkey", "-in", str(private_path), "-pubout", "-outform", "DER", "-out", str(public_der_path)]
        )
        openssl_check(
            ["pkey", "-in", str(private_path), "-pubout", "-out", str(public_pem_path)]
        )
        return KeyFixture(
            private_path,
            public_der_path,
            public_pem_path,
            valid_anchor=um.MIN_RSA_BITS <= bits <= um.MAX_RSA_BITS,
        )

    def assert_rejected(
        self,
        expected: str,
        metadata: bytes,
        *,
        signature: bytes | None = None,
        anchor=_DEFAULT_ANCHOR,
        expected_key_id: str = DEFAULT_KEY_ID,
        installed_version_code: int = 1,
        device_api: int = 28,
        now_epoch_seconds: int = DEFAULT_NOW,
    ):
        if signature is None:
            signature = self.key1.raw_sign(metadata)
        actual_anchor = self.key1.public if anchor is _DEFAULT_ANCHOR else anchor
        with self.assertRaises(um.ContractError) as caught:
            um.verify_metadata_bytes(
                metadata,
                signature,
                actual_anchor,
                expected_key_id,
                installed_version_code,
                device_api,
                now_epoch_seconds=now_epoch_seconds,
            )
        self.assertEqual(expected, caught.exception.reason)

    def make_release_fixture(
        self,
        name: str,
        *,
        version_name: str = "1.1.0",
        version_code: int = 2,
        min_api: int = 28,
        expires_at: str = "2099-12-31T23:59:59Z",
        key_id: str = DEFAULT_KEY_ID,
        key: KeyFixture | None = None,
        apk_bytes: bytes = b"synthetic test-only APK bytes - not a real APK\n",
        filename: str | None = None,
        include_apk: bool = True,
        include_sig: bool = True,
        include_metadata: bool = True,
    ) -> tuple[Path, bytes, bytes]:
        key = key or self.key1
        stage = self.tmp / name
        stage.mkdir()
        apk_name = filename or f"Masach-{version_name}.apk"
        apk_path = stage / apk_name
        apk_path.write_bytes(apk_bytes)
        sha256 = hashlib.sha256(apk_bytes).hexdigest()
        metadata = canonical_json(
            versionCode=version_code,
            versionName=version_name,
            minApi=min_api,
            sizeBytes=len(apk_bytes),
            sha256=sha256,
            expiresAt=expires_at,
            url=(
                f"https://github.com/davidrotner/masach-launcher/releases/download/"
                f"tv-v{version_name}/Masach-{version_name}.apk"
            ),
            keyId=key_id,
        )
        signature = key.raw_sign(metadata)
        if include_metadata:
            (stage / f"Masach-{version_name}.update.json").write_bytes(metadata)
        if include_sig:
            (stage / f"Masach-{version_name}.update.sig").write_bytes(signature)
        if not include_apk:
            apk_path.unlink()
        return stage, metadata, signature

    def test_positive_cli_generate_sign_verify_release_assets(self):
        stage = self.tmp / "stage-pos"
        stage.mkdir()
        apk_bytes = b"PK\x03\x04 synthetic fixture only, never installed\n" + os.urandom(4096)
        apk_path = stage / "Masach-1.1.0.apk"
        apk_path.write_bytes(apk_bytes)
        sha256 = hashlib.sha256(apk_bytes).hexdigest()

        generated = run_cli(
            "generate",
            "--apk",
            apk_path,
            "--out-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--version-code",
            "2",
            "--min-api",
            "28",
            "--expires-at",
            "2099-12-31T23:59:59Z",
            "--key-id",
            DEFAULT_KEY_ID,
        )
        self.assertEqual(0, generated.returncode, generated.stderr)
        self.assertIn("GENERATED", generated.stdout)
        self.assertIn("tag: tv-v1.1.0", generated.stdout)
        self.assertIn(f"sizeBytes: {len(apk_bytes)}", generated.stdout)
        self.assertIn(f"sha256: {sha256}", generated.stdout)
        self.assertNotIn("PRIVATE KEY", generated.stdout + generated.stderr)
        metadata_path = stage / "Masach-1.1.0.update.json"
        metadata = metadata_path.read_bytes()
        parsed = um.parse_metadata_json(metadata)
        self.assertEqual(2, parsed["versionCode"])
        self.assertEqual("1.1.0", parsed["versionName"])
        self.assertEqual(len(apk_bytes), parsed["sizeBytes"])
        self.assertEqual(sha256, parsed["sha256"])
        self.assertEqual(DEFAULT_KEY_ID, parsed["keyId"])
        self.assertEqual(
            "https://github.com/davidrotner/masach-launcher/releases/download/"
            "tv-v1.1.0/Masach-1.1.0.apk",
            parsed["url"],
        )
        self.assertNotIn(b"\n", metadata)

        # Generation refuses to overwrite an existing metadata asset.
        again = run_cli(
            "generate",
            "--apk",
            apk_path,
            "--out-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--version-code",
            "2",
            "--min-api",
            "28",
            "--expires-at",
            "2099-12-31T23:59:59Z",
            "--key-id",
            DEFAULT_KEY_ID,
        )
        self.assertNotEqual(0, again.returncode)
        self.assertIn("already exists", again.stderr)

        sig_path = stage / "Masach-1.1.0.update.sig"
        signed = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            self.key1.private_path,
            "--sig-out",
            sig_path,
        )
        self.assertEqual(0, signed.returncode, signed.stderr)
        self.assertIn("SIGNED", signed.stdout)
        self.assertIn("algorithm: SHA256withRSA", signed.stdout)
        self.assertIn("signatureBytes: 256", signed.stdout)
        self.assertNotIn("PRIVATE KEY", signed.stdout + signed.stderr)
        signature = sig_path.read_bytes()
        self.assertEqual(256, len(signature))
        fields = um.verify_metadata_bytes(
            metadata,
            signature,
            self.key1.public,
            DEFAULT_KEY_ID,
            installed_version_code=1,
            device_api=28,
            now_epoch_seconds=DEFAULT_NOW,
        )
        self.assertEqual(sha256, fields["sha256"])

        # Signing refuses to overwrite an existing signature asset.
        signed_again = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            self.key1.private_path,
        )
        self.assertNotEqual(0, signed_again.returncode)
        self.assertIn("already exists", signed_again.stderr)

        verified = run_cli(
            "verify",
            "--release-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertEqual(0, verified.returncode, verified.stderr)
        self.assertTrue(verified.stdout.startswith("VERIFIED\n"))
        self.assertIn("tag: tv-v1.1.0", verified.stdout)
        self.assertIn(f"sha256: {sha256}", verified.stdout)
        self.assertIn("algorithm: SHA256withRSA", verified.stdout)
        self.assertIn("keyBits: 2048", verified.stdout)
        self.assertIn("apkChecked:", verified.stdout)
        self.assertNotIn("PRIVATE KEY", verified.stdout + verified.stderr)

        # PEM SPKI is also accepted; standalone metadata/signature mode works too.
        verified_pem = run_cli(
            "verify",
            "--metadata",
            metadata_path,
            "--signature",
            sig_path,
            "--public-key",
            self.key1.public_pem_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "34",
            "--apk",
            apk_path,
        )
        self.assertEqual(0, verified_pem.returncode, verified_pem.stderr)
        self.assertIn("VERIFIED", verified_pem.stdout)

    def test_positive_boundaries_whitespace_and_reordered_fields(self):
        metadata = canonical_json(
            versionCode=um.MAX_VERSION_CODE,
            versionName="999999999.999999999.999999999",
            minApi=34,
            sizeBytes=um.MAX_APK_BYTES,
            sha256="0" * 64,
            expiresAt="2099-12-31T23:59:59Z",
            url=(
                "https://github.com/davidrotner/masach-launcher/releases/download/"
                "tv-v999999999.999999999.999999999/Masach-999999999.999999999.999999999.apk"
            ),
        )
        signature = self.key1.raw_sign(metadata)
        verified = um.verify_metadata_bytes(
            metadata,
            signature,
            self.key1.public,
            DEFAULT_KEY_ID,
            installed_version_code=um.MAX_VERSION_CODE - 1,
            device_api=34,
            now_epoch_seconds=DEFAULT_NOW,
        )
        self.assertEqual(um.MAX_VERSION_CODE, verified["versionCode"])
        self.assertEqual(um.MAX_APK_BYTES, verified["sizeBytes"])

        pretty = (
            "{\n  "
            + metadata.decode("ascii").removeprefix("{").removesuffix("}").replace(",", ",\n  ")
            + "\n}\n"
        ).encode("utf-8")
        pretty_sig = self.key1.raw_sign(pretty)
        um.verify_metadata_bytes(
            pretty,
            pretty_sig,
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            34,
            now_epoch_seconds=DEFAULT_NOW,
        )

        reordered = (
            '{"keyId":"'
            + DEFAULT_KEY_ID
            + '","url":"'
            + DEFAULTS["url"]
            + '","protocol":"https","repository":"davidrotner/masach-launcher",'
            '"expiresAt":"'
            + DEFAULT_EXPIRES_AT
            + '","sha256":"'
            + DEFAULT_SHA256
            + '","sizeBytes":2120000,"minApi":28,"versionName":"1.1.0",'
            '"versionCode":2,"channel":"stable","package":"io.github.davidrotner.masach",'
            '"product":"tv","schema":1}'
        ).encode("ascii")
        um.verify_metadata_bytes(
            reordered,
            self.key1.raw_sign(reordered),
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            28,
            now_epoch_seconds=DEFAULT_NOW,
        )

        canonical = canonical_json()
        padded = canonical + b" " * (um.MAX_METADATA_BYTES - len(canonical))
        self.assertEqual(um.MAX_METADATA_BYTES, len(padded))
        um.verify_metadata_bytes(
            padded,
            self.key1.raw_sign(padded),
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            28,
            now_epoch_seconds=DEFAULT_NOW,
        )
        self.assert_rejected(
            "METADATA_SIZE_INVALID",
            padded + b" ",
            signature=self.key1.raw_sign(padded + b" "),
        )
        self.assert_rejected("METADATA_SIZE_INVALID", b"", signature=b"\x00" * 256)

    def test_trust_anchor_validation_and_missing_anchor(self):
        self.assert_rejected("MISSING_TRUST_ANCHOR", canonical_json(), anchor=None)
        good = um.public_key_from_der(self.key1.public_der)
        self.assertEqual((2048, 65537, 256), (good.bits, good.exponent, good.signature_length_bytes))
        self.assertEqual(good, um.public_key_from_file(self.key1.public_der_path))
        self.assertEqual(good, um.public_key_from_file(self.key1.public_pem_path))

        for bad_der in (b"", b"\x01\x02\x03", b"\x30\x82" + b"\x00" * 4095):
            with self.assertRaises(um.ToolError):
                um.public_key_from_der(bad_der)
        with self.assertRaises(um.ToolError):
            um.public_key_from_der(self.weak.public_der)
        with self.assertRaises(um.ToolError):
            um.public_key_from_file(self.tmp / "missing-public-key.der")
        corrupted = bytearray(self.key1.public_der)
        corrupted[-1] ^= 0x01
        with self.assertRaises(um.ToolError):
            um.public_key_from_der(bytes(corrupted))
        with self.assertRaises(um.ToolError):
            um.public_key_from_der(self.key1.public_der + b"\x00")

    def test_exact_bytes_signature_errors_and_malformed_fixtures(self):
        metadata = canonical_json()
        signature = self.key1.raw_sign(metadata)
        tampered_metadata = bytearray(metadata)
        tampered_metadata[-2] = ord("3")
        self.assert_rejected(
            "INVALID_SIGNATURE", bytes(tampered_metadata), signature=signature
        )
        tampered_signature = bytearray(signature)
        tampered_signature[0] ^= 0x01
        self.assert_rejected(
            "INVALID_SIGNATURE", metadata, signature=bytes(tampered_signature)
        )
        padded = metadata + b"\n"
        self.assert_rejected("INVALID_SIGNATURE", padded, signature=signature)
        um.verify_metadata_bytes(
            padded,
            self.key1.raw_sign(padded),
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            28,
            now_epoch_seconds=DEFAULT_NOW,
        )

        other_signature = self.key2.raw_sign(metadata)
        self.assert_rejected("INVALID_SIGNATURE", metadata, signature=other_signature)
        for length in (0, 255, 257):
            self.assert_rejected(
                "INVALID_SIGNATURE_LENGTH",
                metadata,
                signature=bytes(length),
            )

        malformed = b"{not valid json"
        self.assert_rejected(
            "INVALID_SIGNATURE", malformed, signature=b"\x00" * 256
        )
        self.assert_rejected(
            "MALFORMED_METADATA", malformed, signature=self.key1.raw_sign(malformed)
        )

        base = canonical_json().decode("ascii")
        invalid_documents = [
            "{}",
            "{",
            base + "x",
            base + ",",
            base + "{}",
            "\ufeff" + base,
            base.replace('"versionCode":2', '"versionCode":"2"'),
            base.replace('"package":"io.github.davidrotner.masach"', '"package":7'),
            base.replace('"versionCode":2', '"versionCode":02'),
            base.replace('"versionCode":2', '"versionCode":-2'),
            base.replace('"versionCode":2', '"versionCode":2.0'),
            base.replace('"sizeBytes":2120000', '"sizeBytes":2e6'),
            base.replace(
                '"package":"io.github.davidrotner.masach"',
                '"package":"io.github.davidrotner.masach\\u0061"',
            ),
            base.replace('"product":"tv"', '"product":"t\u0001v"'),
            base.replace('"product":"tv"', '"product":"t\u00e9"'),
            base.replace('"schema":1,', '"schema":1,"schema":1,'),
            base.replace("{", '{"extra":"x",'),
            base.replace('"protocol":"https",', ""),
            base.replace("}", ',"unknown":true}'),
            base.replace('"product":"tv"', '"product":["tv"]'),
            base.replace('"versionCode":2', '"versionCode":21000000001'),
            base.replace('"versionCode":2', '"versionCode":1.5'),
            base.replace('"url":"', '"url":"\\'),
        ]
        for document in invalid_documents:
            data = document.encode("utf-8")
            self.assert_rejected(
                "MALFORMED_METADATA",
                data,
                signature=self.key1.raw_sign(data),
            )

    def test_identity_semver_version_code_keyid_and_url_rules(self):
        for overrides, expected in (
            ({"schema": 2}, "UNSUPPORTED_SCHEMA"),
            ({"product": "hub"}, "UNSUPPORTED_PRODUCT"),
            ({"package": "io.github.davidrotner.masach.debug"}, "UNSUPPORTED_PACKAGE"),
            ({"channel": "beta"}, "UNSUPPORTED_CHANNEL"),
            ({"repository": "someone/masach-launcher"}, "UNSUPPORTED_REPOSITORY"),
            ({"protocol": "http"}, "UNSUPPORTED_PROTOCOL"),
        ):
            self.assert_rejected(expected, canonical_json(**overrides))

        invalid_names = [
            "1.1",
            "1.1.0.0",
            "01.1.0",
            "1.01.0",
            "1.1.00",
            "1.1.0-beta",
            "1.1.0+build",
            "1.1.0-rc.1",
            "v1.1.0",
            "1..0",
            "",
            "1.1.1000000000",
        ]
        for name in invalid_names:
            self.assert_rejected(
                "INVALID_VERSION_NAME",
                canonical_json(
                    versionName=name,
                    url=(
                        f"https://github.com/davidrotner/masach-launcher/releases/download/"
                        f"tv-v{name}/Masach-{name}.apk"
                    ),
                ),
            )

        self.assert_rejected(
            "VERSION_NOT_NEWER", canonical_json(versionCode=2), installed_version_code=2
        )
        self.assert_rejected(
            "VERSION_NOT_NEWER", canonical_json(versionCode=1), installed_version_code=2
        )
        um.verify_metadata_bytes(
            canonical_json(versionCode=3),
            self.key1.raw_sign(canonical_json(versionCode=3)),
            self.key1.public,
            DEFAULT_KEY_ID,
            2,
            28,
            now_epoch_seconds=DEFAULT_NOW,
        )
        self.assert_rejected("INVALID_VERSION_CODE", canonical_json(versionCode=0))
        self.assert_rejected(
            "INVALID_VERSION_CODE", canonical_json(versionCode=um.MAX_VERSION_CODE + 1)
        )

        self.assert_rejected(
            "KEY_ID_MISMATCH", canonical_json(keyId="tv-update-test-2")
        )
        for key_id in ("Bad_Key", "a" * 33, "", "-leading", "abc_"):
            self.assert_rejected("INVALID_KEY_ID", canonical_json(keyId=key_id))
        self.assert_rejected(
            "INVALID_KEY_ID",
            canonical_json(),
            expected_key_id="Bad_Key",
        )

        invalid_urls = [
            DEFAULTS["url"].replace("https://", "http://"),
            DEFAULTS["url"].replace("davidrotner/masach-launcher", "someone/masach-launcher"),
            DEFAULTS["url"].replace("tv-v1.1.0", "tv-v1.1.1"),
            DEFAULTS["url"].replace("Masach-1.1.0.apk", "Masach-1.1.1.apk"),
            DEFAULTS["url"] + "?x=1",
            DEFAULTS["url"] + "#frag",
            DEFAULTS["url"].replace("https://", "https://user@"),
            DEFAULTS["url"].replace("github.com", "github.com:443"),
            DEFAULTS["url"].replace("github.com", "GITHUB.com"),
            DEFAULTS["url"].replace("/download/", "/tag/"),
            DEFAULTS["url"] + "/",
            DEFAULTS["url"].replace("/Masach-1.1.0.apk", "/../Masach-1.1.0.apk"),
            "",
        ]
        for url in invalid_urls:
            self.assert_rejected("INVALID_URL", canonical_json(url=url))

    def test_size_hash_api_and_expiry_rules(self):
        self.assert_rejected("INVALID_MIN_API", canonical_json(minApi=27))
        self.assert_rejected("INVALID_MIN_API", canonical_json(minApi=35))
        self.assert_rejected(
            "DEVICE_API_TOO_LOW",
            canonical_json(minApi=34),
            device_api=28,
        )
        metadata = canonical_json(minApi=34)
        um.verify_metadata_bytes(
            metadata,
            self.key1.raw_sign(metadata),
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            34,
            now_epoch_seconds=DEFAULT_NOW,
        )

        self.assert_rejected("INVALID_SIZE", canonical_json(sizeBytes=0))
        self.assert_rejected(
            "INVALID_SIZE", canonical_json(sizeBytes=um.MAX_APK_BYTES + 1)
        )
        for hash_value in (
            "",
            "a" * 63,
            "a" * 65,
            DEFAULT_SHA256.upper(),
            "g" * 64,
            "a" * 62 + "  ",
            "a" * 62 + "zz",
        ):
            self.assert_rejected("INVALID_SHA256", canonical_json(sha256=hash_value))
        zero_hash = canonical_json(sha256="0" * 64)
        um.verify_metadata_bytes(
            zero_hash,
            self.key1.raw_sign(zero_hash),
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            28,
            now_epoch_seconds=DEFAULT_NOW,
        )

        expires_epoch = um._parse_expiry_epoch(DEFAULT_EXPIRES_AT)
        self.assertIsNotNone(expires_epoch)
        assert expires_epoch is not None
        self.assert_rejected(
            "EXPIRED",
            canonical_json(),
            now_epoch_seconds=expires_epoch,
        )
        self.assert_rejected(
            "EXPIRED",
            canonical_json(),
            now_epoch_seconds=expires_epoch + 1,
        )
        future = canonical_json()
        um.verify_metadata_bytes(
            future,
            self.key1.raw_sign(future),
            self.key1.public,
            DEFAULT_KEY_ID,
            1,
            28,
            now_epoch_seconds=expires_epoch - 1,
        )
        invalid_expiries = [
            "2027-01-15",
            "2027-01-15T00:00:00+00:00",
            "2027-01-15T00:00:00.000Z",
            "2027-01-15t00:00:00Z",
            "2027-02-30T00:00:00Z",
            "2027-13-01T00:00:00Z",
            "2027-01-15T24:00:00Z",
            "2027-01-15T00:00:60Z",
            " 2027-01-15T00:00:00Z",
            "2027-01-15T00:00:00Z ",
            "",
        ]
        for expiry in invalid_expiries:
            self.assert_rejected("INVALID_EXPIRY", canonical_json(expiresAt=expiry))
        # java.time.Instant.parse accepts proleptic ISO year 0000, already expired now.
        self.assert_rejected(
            "EXPIRED", canonical_json(expiresAt="0000-01-01T00:00:00Z")
        )
        self.assert_rejected(
            "EXPIRED", canonical_json(expiresAt="0000-02-29T00:00:00Z")
        )
        self.assert_rejected(
            "INVALID_EXPIRY", canonical_json(expiresAt="0000-02-30T00:00:00Z")
        )

    def test_generate_negative_fixtures_and_path_safety(self):
        stage = self.tmp / "generate-negatives"
        stage.mkdir()
        apk_bytes = b"synthetic fixture APK bytes"
        apk_path = stage / "Masach-1.1.0.apk"
        apk_path.write_bytes(apk_bytes)
        common = [
            "generate",
            "--out-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--version-code",
            "2",
            "--min-api",
            "28",
            "--expires-at",
            "2099-12-31T23:59:59Z",
            "--key-id",
            DEFAULT_KEY_ID,
        ]

        wrong_name = stage / "app-release.apk"
        wrong_name.write_bytes(apk_bytes)
        wrong_name_result = run_cli(
            *[
                "generate",
                "--apk",
                wrong_name,
                "--out-dir",
                stage,
                "--version-name",
                "1.1.0",
                "--version-code",
                "2",
                "--min-api",
                "28",
                "--expires-at",
                "2099-12-31T23:59:59Z",
                "--key-id",
                DEFAULT_KEY_ID,
            ]
        )
        self.assertNotEqual(0, wrong_name_result.returncode)
        self.assertIn("Masach-1.1.0.apk", wrong_name_result.stderr)

        empty_apk = stage / "empty" / "Masach-1.1.0.apk"
        empty_apk.parent.mkdir()
        empty_apk.write_bytes(b"")
        empty_result = run_cli(
            "generate",
            "--apk",
            empty_apk,
            "--out-dir",
            stage / "empty",
            "--version-name",
            "1.1.0",
            "--version-code",
            "2",
            "--min-api",
            "28",
            "--expires-at",
            "2099-12-31T23:59:59Z",
            "--key-id",
            DEFAULT_KEY_ID,
        )
        self.assertNotEqual(0, empty_result.returncode)
        self.assertIn("empty", empty_result.stderr)

        oversize_dir = stage / "oversize"
        oversize_dir.mkdir()
        oversize_apk = oversize_dir / "Masach-1.1.0.apk"
        with oversize_apk.open("wb") as handle:
            handle.truncate(um.MAX_APK_BYTES + 1)
        with self.assertRaises(um.ToolError):
            um.hash_apk_file(oversize_apk)

        cases = [
            ("--version-name", "1.1", "INVALID_VERSION_NAME"),
            ("--version-code", str(um.MAX_VERSION_CODE + 1), "INVALID_VERSION_CODE"),
            ("--min-api", "27", "INVALID_MIN_API"),
            ("--expires-at", "2000-01-01T00:00:00Z", "EXPIRED"),
            ("--expires-at", "2099-02-30T00:00:00Z", "INVALID_EXPIRY"),
            ("--key-id", "Bad_Key", "INVALID_KEY_ID"),
        ]
        for option, value, expected in cases:
            args = []
            skip = False
            for item in common:
                if skip:
                    skip = False
                    continue
                if item == option:
                    args.append(item)
                    args.append(value)
                    skip = True
                else:
                    args.append(item)
            args.insert(1, f"--apk={apk_path}")
            result = run_cli(*args)
            self.assertNotEqual(0, result.returncode, f"{option}={value}")
            self.assertIn(expected, result.stderr)

        inside_out = um.REPO_ROOT / "scripts" / "update-metadata" / ".must-not-exist"
        self.assertFalse(inside_out.exists())
        inside_result = run_cli(
            "generate",
            "--apk",
            apk_path,
            "--out-dir",
            inside_out,
            "--version-name",
            "1.1.0",
            "--version-code",
            "2",
            "--min-api",
            "28",
            "--expires-at",
            "2099-12-31T23:59:59Z",
            "--key-id",
            DEFAULT_KEY_ID,
        )
        self.assertNotEqual(0, inside_result.returncode)
        self.assertIn("outside the repository", inside_result.stderr)
        self.assertFalse(inside_out.exists())

    def test_sign_rejects_bad_inputs_key_inside_repo_and_supports_encrypted_key(self):
        stage = self.tmp / "sign-negatives"
        stage.mkdir()
        metadata = canonical_json(expiresAt="2099-12-31T23:59:59Z")
        metadata_path = stage / "Masach-1.1.0.update.json"
        metadata_path.write_bytes(metadata)
        sig_path = stage / "Masach-1.1.0.update.sig"

        key_inside = um.REPO_ROOT / "README.md"
        inside_key = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            key_inside,
            "--sig-out",
            sig_path,
        )
        self.assertNotEqual(0, inside_key.returncode)
        self.assertIn("outside the repository", inside_key.stderr)
        self.assertFalse(sig_path.exists())

        missing_key = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            self.tmp / "does-not-exist.pem",
            "--sig-out",
            sig_path,
        )
        self.assertNotEqual(0, missing_key.returncode)
        self.assertIn("not found", missing_key.stderr)
        self.assertFalse(sig_path.exists())

        wrong_name = stage / "wrong.json"
        wrong_name.write_bytes(metadata)
        wrong_name_result = run_cli(
            "sign",
            "--metadata",
            wrong_name,
            "--private-key",
            self.key1.private_path,
        )
        self.assertNotEqual(0, wrong_name_result.returncode)
        self.assertIn("Masach-1.1.0.update.json", wrong_name_result.stderr)

        expired_path = stage / "Masach-1.1.0.expired.update.json"
        expired_path.write_bytes(canonical_json(expiresAt="2000-01-01T00:00:00Z"))
        expired_result = run_cli(
            "sign",
            "--metadata",
            expired_path,
            "--private-key",
            self.key1.private_path,
        )
        self.assertNotEqual(0, expired_result.returncode)
        self.assertIn("EXPIRED", expired_result.stderr)

        malformed_path = stage / "Masach-1.1.0.malformed.update.json"
        malformed_path.write_bytes(b"{not json")
        malformed_result = run_cli(
            "sign",
            "--metadata",
            malformed_path,
            "--private-key",
            self.key1.private_path,
        )
        self.assertNotEqual(0, malformed_result.returncode)
        self.assertIn("MALFORMED_METADATA", malformed_result.stderr)

        outside_pass_inside = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            self.key1.private_path,
            "--sig-out",
            sig_path,
            "--passphrase-file",
            key_inside,
        )
        self.assertNotEqual(0, outside_pass_inside.returncode)
        self.assertIn("outside the repository", outside_pass_inside.stderr)
        self.assertFalse(sig_path.exists())

        passphrase_text = "ephemeral test passphrase only 4721"
        pass_file = stage / "pass.txt"
        pass_file.write_text(passphrase_text, encoding="utf-8")
        encrypted_key = stage / "encrypted-key.pem"
        openssl_check(
            [
                "pkcs8",
                "-topk8",
                "-v2",
                "aes-256-cbc",
                "-in",
                str(self.key2.private_path),
                "-out",
                str(encrypted_key),
                "-passout",
                f"file:{pass_file}",
            ]
        )
        wrong_pass = stage / "wrong-pass.txt"
        wrong_pass.write_text("wrong ephemeral passphrase", encoding="utf-8")
        wrong_pass_result = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            encrypted_key,
            "--passphrase-file",
            wrong_pass,
            "--sig-out",
            sig_path,
        )
        self.assertNotEqual(0, wrong_pass_result.returncode)
        self.assertFalse(sig_path.exists())
        combined = wrong_pass_result.stdout + wrong_pass_result.stderr
        self.assertNotIn(passphrase_text, combined)
        self.assertNotIn("PRIVATE KEY", combined)

        encrypted_result = run_cli(
            "sign",
            "--metadata",
            metadata_path,
            "--private-key",
            encrypted_key,
            "--passphrase-file",
            pass_file,
            "--sig-out",
            sig_path,
        )
        self.assertEqual(0, encrypted_result.returncode, encrypted_result.stderr)
        self.assertNotIn(passphrase_text, encrypted_result.stdout + encrypted_result.stderr)
        self.assertNotIn("PRIVATE KEY", encrypted_result.stdout + encrypted_result.stderr)
        um.verify_metadata_bytes(
            metadata,
            sig_path.read_bytes(),
            self.key2.public,
            DEFAULT_KEY_ID,
            1,
            28,
            now_epoch_seconds=DEFAULT_NOW,
        )
        verified = run_cli(
            "verify",
            "--metadata",
            metadata_path,
            "--signature",
            sig_path,
            "--public-key",
            self.key2.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertEqual(0, verified.returncode, verified.stderr)
        self.assertIn("VERIFIED", verified.stdout)

    def test_verify_cli_negative_release_assets(self):
        stage, metadata, signature = self.make_release_fixture("release-positive")
        verified = run_cli(
            "verify",
            "--release-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertEqual(0, verified.returncode, verified.stderr)

        # Rollback / equal code and device API too low fail closed.
        equal_code = run_cli(
            "verify",
            "--release-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "2",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, equal_code.returncode)
        self.assertIn("VERSION_NOT_NEWER", equal_code.stderr)
        low_api = run_cli(
            "verify",
            "--release-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "27",
        )
        self.assertNotEqual(0, low_api.returncode)
        self.assertIn("DEVICE_API_TOO_LOW", low_api.stderr)

        wrong_key = run_cli(
            "verify",
            "--release-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key2.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, wrong_key.returncode)
        self.assertIn("INVALID_SIGNATURE", wrong_key.stderr)

        wrong_key_id = run_cli(
            "verify",
            "--release-dir",
            stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            "other-key",
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, wrong_key_id.returncode)
        self.assertIn("KEY_ID_MISMATCH", wrong_key_id.stderr)

        tampered_stage, _, _ = self.make_release_fixture("release-tamper-apk")
        apk_path = tampered_stage / "Masach-1.1.0.apk"
        data = bytearray(apk_path.read_bytes())
        data[0] ^= 0x01
        apk_path.write_bytes(bytes(data))
        tampered_apk = run_cli(
            "verify",
            "--release-dir",
            tampered_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, tampered_apk.returncode)
        self.assertIn("SHA-256", tampered_apk.stderr)

        appended_stage, _, _ = self.make_release_fixture("release-append-apk")
        with (appended_stage / "Masach-1.1.0.apk").open("ab") as handle:
            handle.write(b"x")
        appended_apk = run_cli(
            "verify",
            "--release-dir",
            appended_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, appended_apk.returncode)
        self.assertIn("size", appended_apk.stderr)

        tampered_meta_stage, metadata_bytes, _ = self.make_release_fixture("release-tamper-meta")
        (tampered_meta_stage / "Masach-1.1.0.update.json").write_bytes(metadata_bytes + b" ")
        tampered_meta = run_cli(
            "verify",
            "--release-dir",
            tampered_meta_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, tampered_meta.returncode)
        self.assertIn("INVALID_SIGNATURE", tampered_meta.stderr)

        tampered_sig_stage, _, sig_bytes = self.make_release_fixture("release-tamper-sig")
        bad_sig = bytearray(sig_bytes)
        bad_sig[0] ^= 0x01
        (tampered_sig_stage / "Masach-1.1.0.update.sig").write_bytes(bytes(bad_sig))
        tampered_sig = run_cli(
            "verify",
            "--release-dir",
            tampered_sig_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, tampered_sig.returncode)
        self.assertIn("INVALID_SIGNATURE", tampered_sig.stderr)

        expired_stage, _, _ = self.make_release_fixture(
            "release-expired", expires_at="2000-01-01T00:00:00Z"
        )
        expired = run_cli(
            "verify",
            "--release-dir",
            expired_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, expired.returncode)
        self.assertIn("EXPIRED", expired.stderr)

        mismatch_stage, _, _ = self.make_release_fixture(
            "release-version-mismatch", version_name="1.2.0"
        )
        mismatch = run_cli(
            "verify",
            "--release-dir",
            mismatch_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, mismatch.returncode)

        missing_apk_stage, _, _ = self.make_release_fixture("release-missing-apk", include_apk=False)
        missing_apk = run_cli(
            "verify",
            "--release-dir",
            missing_apk_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, missing_apk.returncode)
        self.assertIn("APK file not found", missing_apk.stderr)

        # Filename mismatches are rejected even with a valid signature.
        wrong_sig_stage, _, _ = self.make_release_fixture("release-wrong-sig-name")
        (wrong_sig_stage / "Masach-1.1.0.update.sig").rename(
            wrong_sig_stage / "Masach-1.1.0.sig"
        )
        wrong_sig_name = run_cli(
            "verify",
            "--release-dir",
            wrong_sig_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, wrong_sig_name.returncode)

        # A metadata document signed for a different version cannot hide under 1.1.0's filename.
        swapped_stage, swapped_metadata, swapped_sig = self.make_release_fixture(
            "release-swapped-content", version_name="1.2.0"
        )
        (swapped_stage / "Masach-1.2.0.update.json").rename(
            swapped_stage / "Masach-1.1.0.update.json"
        )
        (swapped_stage / "Masach-1.2.0.update.sig").rename(
            swapped_stage / "Masach-1.1.0.update.sig"
        )
        (swapped_stage / "Masach-1.2.0.apk").rename(
            swapped_stage / "Masach-1.1.0.apk"
        )
        swapped = run_cli(
            "verify",
            "--release-dir",
            swapped_stage,
            "--version-name",
            "1.1.0",
            "--public-key",
            self.key1.public_der_path,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, swapped.returncode)
        self.assertIn("does not match requested", swapped.stderr)

        # No-secret invariant on a key error.
        bad_key_file = self.tmp / "not-a-key.txt"
        bad_key_file.write_text("not a key", encoding="utf-8")
        bad_key = run_cli(
            "verify",
            "--metadata",
            stage / "Masach-1.1.0.update.json",
            "--signature",
            stage / "Masach-1.1.0.update.sig",
            "--public-key",
            bad_key_file,
            "--key-id",
            DEFAULT_KEY_ID,
            "--installed-version-code",
            "1",
            "--device-api",
            "28",
        )
        self.assertNotEqual(0, bad_key.returncode)
        self.assertNotIn("PRIVATE KEY", bad_key.stdout + bad_key.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
