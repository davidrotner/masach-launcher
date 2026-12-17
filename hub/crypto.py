from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import secrets
import ssl
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

PROOF_PREFIX = "masach-pairing-claim-v1"
RENEWAL_PROOF_PREFIX = "masach-tv-certificate-renewal-v1"
_B64URL_RE = re.compile(r"^[A-Za-z0-9_-]+$")


def b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64url_decode(value: str, *, exact_bytes: int | None = None) -> bytes:
    if not isinstance(value, str) or not _B64URL_RE.fullmatch(value):
        raise ValueError("invalid base64url")
    if "=" in value:
        raise ValueError("padding not allowed")
    padded = value + "=" * (-len(value) % 4)
    data = base64.urlsafe_b64decode(padded)
    if exact_bytes is not None and len(data) != exact_bytes:
        raise ValueError("unexpected byte length")
    return data


def jwk_to_public_key(jwk: Any) -> ec.EllipticCurvePublicKey:
    if not isinstance(jwk, dict):
        raise ValueError("jwk must be object")
    if "d" in jwk:
        raise ValueError("private JWK field forbidden")
    if set(jwk) - {"kty", "crv", "x", "y", "use", "alg", "ext", "key_ops"}:
        raise ValueError("unexpected JWK field")
    if jwk.get("kty") != "EC" or jwk.get("crv") != "P-256":
        raise ValueError("only EC P-256 supported")
    x = int.from_bytes(b64url_decode(jwk["x"], exact_bytes=32), "big")
    y = int.from_bytes(b64url_decode(jwk["y"], exact_bytes=32), "big")
    public_numbers = ec.EllipticCurvePublicNumbers(x, y, ec.SECP256R1())
    return public_numbers.public_key()


def public_jwk_thumbprint(jwk: dict[str, Any]) -> str:
    canonical = {
        "crv": jwk["crv"],
        "kty": jwk["kty"],
        "x": jwk["x"],
        "y": jwk["y"],
    }
    raw = json.dumps(canonical, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def pairing_transcript(challenge_id: str, nonce: str, purpose: str, code: str) -> bytes:
    """Canonical enrollment proof transcript (no trailing newline)."""
    return "\n".join([PROOF_PREFIX, str(challenge_id), str(nonce), str(purpose), str(code)]).encode("utf-8")


def renewal_transcript(
    challenge_id: str,
    nonce: str,
    purpose: str,
    device_id: str,
    room_id: str,
    auth_certificate_fingerprint: str,
    new_public_key_thumbprint: str,
) -> bytes:
    """Canonical TV certificate renewal proof transcript per frozen v1 constants."""
    return "\n".join([
        RENEWAL_PROOF_PREFIX,
        str(challenge_id),
        str(nonce),
        str(purpose),
        str(device_id),
        str(room_id),
        str(auth_certificate_fingerprint),
        str(new_public_key_thumbprint),
    ]).encode("utf-8")


def verify_es256(jwk: dict[str, Any], proof: Any, transcript: bytes) -> bool:
    try:
        if not isinstance(proof, dict) or proof.get("alg") != "ES256":
            return False
        signature = b64url_decode(proof.get("signature", ""), exact_bytes=64)
        r = int.from_bytes(signature[:32], "big")
        s = int.from_bytes(signature[32:], "big")
        if r <= 0 or s <= 0:
            return False
        der = encode_dss_signature(r, s)
        public_key = jwk_to_public_key(jwk)
        public_key.verify(der, transcript, ec.ECDSA(hashes.SHA256()))
        return True
    except (ValueError, InvalidSignature, KeyError, TypeError):
        return False


def _now_utc() -> datetime:
    return datetime.now(timezone.utc)


def _iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def certificate_fingerprint(cert_pem: str) -> str:
    cert = x509.load_pem_x509_certificate(cert_pem.encode("ascii"))
    return hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()


def issue_client_certificate(
    ca_cert_pem: str,
    ca_key_pem: str,
    device_id: str,
    public_jwk: dict[str, Any],
    validity_seconds: int = 86400,
) -> dict[str, Any]:
    ca_cert = x509.load_pem_x509_certificate(ca_cert_pem.encode("ascii"))
    ca_key = serialization.load_pem_private_key(ca_key_pem.encode("ascii"), password=None)
    public_key = jwk_to_public_key(public_jwk)
    now = _now_utc()
    not_after = now + timedelta(seconds=int(validity_seconds))
    subject = x509.Name([
        x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Masach local synthetic hub"),
        x509.NameAttribute(NameOID.COMMON_NAME, device_id),
    ])
    serial = int.from_bytes(secrets.token_bytes(16), "big") | 1
    builder = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(ca_cert.subject)
        .public_key(public_key)
        .serial_number(serial)
        .not_valid_before(now - timedelta(seconds=5))
        .not_valid_after(not_after)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.CLIENT_AUTH]), critical=False)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(public_key), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_cert.public_key()),
            critical=False,
        )
    )
    cert = builder.sign(private_key=ca_key, algorithm=hashes.SHA256())
    cert_pem = cert.public_bytes(serialization.Encoding.PEM).decode("ascii")
    ca_pem = ca_cert.public_bytes(serialization.Encoding.PEM).decode("ascii")
    fingerprint = hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()
    not_before = cert.not_valid_before_utc.replace(tzinfo=timezone.utc)
    not_after_dt = cert.not_valid_after_utc.replace(tzinfo=timezone.utc)
    return {
        "certificatePem": cert_pem,
        "caPem": ca_pem,
        "certificateChainPem": [cert_pem, ca_pem],
        "certificateFingerprintSha256": fingerprint,
        "serialHex": format(serial, "x"),
        "notBefore": _iso(not_before),
        "notAfter": _iso(not_after_dt),
    }


def _generate_ca() -> tuple[str, str]:
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([
        x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Masach local synthetic hub"),
        x509.NameAttribute(NameOID.COMMON_NAME, "Masach Local Client CA (not production)"),
    ])
    now = _now_utc()
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(int.from_bytes(secrets.token_bytes(16), "big") | 1)
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM).decode("ascii")
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode("ascii")
    return cert_pem, key_pem


def load_or_create_client_ca(
    data_dir: Path,
    cert_path: Path | None,
    key_path: Path | None,
) -> tuple[str, str, Path, Path]:
    cert_path = cert_path or (data_dir / "client_ca_cert.pem")
    key_path = key_path or (data_dir / "client_ca_key.pem")
    if cert_path.exists() != key_path.exists():
        raise RuntimeError("client CA cert/key must both exist or both be absent")
    if cert_path.exists() and key_path.exists():
        cert_pem = cert_path.read_text(encoding="ascii")
        key_pem = key_path.read_text(encoding="ascii")
        # Validate parse early.
        x509.load_pem_x509_certificate(cert_pem.encode("ascii"))
        serialization.load_pem_private_key(key_pem.encode("ascii"), password=None)
        return cert_pem, key_pem, cert_path, key_path
    data_dir.mkdir(parents=True, exist_ok=True)
    cert_pem, key_pem = _generate_ca()
    cert_path.parent.mkdir(parents=True, exist_ok=True)
    key_path.parent.mkdir(parents=True, exist_ok=True)
    cert_path.write_text(cert_pem, encoding="ascii")
    key_path.write_text(key_pem, encoding="ascii")
    os.chmod(key_path, 0o600)
    os.chmod(cert_path, 0o644)
    return cert_pem, key_pem, cert_path, key_path


def build_server_ssl_context(
    cert_path: Path,
    key_path: Path,
    client_ca_path: Path,
) -> ssl.SSLContext:
    for p in (cert_path, key_path, client_ca_path):
        if not Path(p).is_file():
            raise RuntimeError(f"required TLS file missing: {p}")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
    ctx.load_verify_locations(cafile=str(client_ca_path))
    # Optional client cert: browser cookie routes must work without a cert,
    # while TV mTLS routes enforce the verified certificate at the app layer.
    ctx.verify_mode = ssl.CERT_OPTIONAL
    return ctx


def x509_not_after_iso(cert_pem: str) -> str:
    cert = x509.load_pem_x509_certificate(cert_pem.encode("ascii"))
    return _iso(cert.not_valid_after_utc.replace(tzinfo=timezone.utc))
