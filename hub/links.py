from __future__ import annotations

import ipaddress
import re
from urllib.parse import urlsplit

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
MAX_LINK_LENGTH = 4096


def validate_link_url(value) -> tuple[bool, str]:
    """Implements the frozen v1 link policy (M4/M6) without fetching content."""
    if not isinstance(value, str):
        return False, "url must be string"
    if len(value) > MAX_LINK_LENGTH:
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
