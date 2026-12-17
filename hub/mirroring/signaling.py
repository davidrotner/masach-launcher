"""Bounded in-memory WebRTC signaling for the 3.0 mirroring trial.

Signaling is SDP offer/answer plus ICE candidate exchange only.  Media never
passes through the hub, and no STUN/TURN, relay, or public-network candidate is
accepted.  This module is pure validation/storage; authentication and session
authorization live in ``hub.mirroring.routes`` and the opt-in installer.

Safety boundaries:

* offer/answer and ICE records are bounded per session and kept only in memory;
* SDP must describe exactly one video media section (no audio, no application
  data channel), carry DTLS-SRTP fingerprint/ICE credentials, and contain only
  local host candidates;
* ICE candidates must be ``udp`` ``host`` candidates using RFC1918 IPv4,
  IPv6 ULA, or mDNS ``.local`` hostnames; ``srflx``/``prflx``/``relay``/TCP,
  loopback, link-local, multicast, and public addresses are rejected;
* no logging, persistence, media frames, tokens, or credentials are stored.
"""

from __future__ import annotations

import ipaddress
import json
import re
from dataclasses import dataclass, field
from typing import Any, Final

SIGNALING_PROTOCOL_VERSION: Final[str] = "3.0"
MAX_SIGNALING_SDP_BYTES: Final[int] = 32768
MAX_SIGNALING_CANDIDATE_BYTES: Final[int] = 1024
MAX_SIGNALING_CANDIDATES_PER_PARTY: Final[int] = 32
MAX_SIGNALING_JSON_BYTES: Final[int] = 40960
_MAX_SDP_LINE_BYTES: Final[int] = 2048
_MAX_ID_LENGTH: Final[int] = 64

_CANDIDATE_FOUNDATION_RE = re.compile(r"[A-Za-z0-9+/_.-]{1,32}\Z")
_CANDIDATE_MID_RE = re.compile(r"[A-Za-z0-9._:-]{1,32}\Z")
_MDNS_LABEL_RE = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\Z")

_PRIVATE_V4 = (
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
)
_PRIVATE_V6_ULA = ipaddress.ip_network("fc00::/7")

_SDP_CANDIDATE_PREFIX = "a=candidate:"
_SDP_ALLOWED_CANDIDATE_EXTENSIONS = frozenset(
    {"generation", "ufrag", "network-cost", "network-id"}
)
_CANDIDATE_UINT_RE = re.compile(r"[0-9]{1,10}\Z")
_CANDIDATE_TOKEN_RE = re.compile(r"[A-Za-z0-9._-]{1,64}\Z")


class SignalingFormatError(ValueError):
    """A signaling request failed strict bounded validation."""

    def __init__(self, code: str) -> None:
        self.code = code
        super().__init__(f"signaling_format:{code}")


class SignalingStateError(ValueError):
    """A signaling transition is not allowed for the current session state."""

    def __init__(self, code: str) -> None:
        self.code = code
        super().__init__(f"signaling_state:{code}")


class _DuplicateKeyError(ValueError):
    pass


def _pairs_hook(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise _DuplicateKeyError()
        result[key] = value
    return result


def _reject_constant(_value: str) -> Any:
    raise ValueError("non-finite JSON number")


def _json_depth_exceeds(text: str, maximum: int = 32) -> bool:
    depth = 0
    in_string = False
    escaped = False
    for char in text:
        if in_string:
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char == '"':
                in_string = False
            continue
        if char == '"':
            in_string = True
        elif char in "{[":
            depth += 1
            if depth > maximum:
                return True
        elif char in "}]":
            if depth > 0:
                depth -= 1
    return False


def parse_signaling_json(raw: bytes | bytearray, *, max_bytes: int) -> dict[str, Any]:
    """Parse a bounded closed-object JSON body with duplicate-key rejection."""

    if not isinstance(raw, (bytes, bytearray)):
        raise SignalingFormatError("INVALID_SCHEMA")
    data = bytes(raw)
    if len(data) > max_bytes:
        raise SignalingFormatError("FRAME_TOO_LARGE")
    if not data:
        raise SignalingFormatError("INVALID_SCHEMA")
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        raise SignalingFormatError("INVALID_UTF8") from None
    if _json_depth_exceeds(text):
        raise SignalingFormatError("INVALID_JSON")
    try:
        parsed = json.loads(
            text,
            object_pairs_hook=_pairs_hook,
            parse_constant=_reject_constant,
        )
    except _DuplicateKeyError:
        raise SignalingFormatError("DUPLICATE_KEY") from None
    except (json.JSONDecodeError, ValueError, RecursionError):
        raise SignalingFormatError("INVALID_JSON") from None
    if not isinstance(parsed, dict):
        raise SignalingFormatError("INVALID_SCHEMA")
    return parsed


def _require_str(value: Any, *, max_bytes: int) -> str:
    if not isinstance(value, str):
        raise SignalingFormatError("INVALID_FIELD")
    raw = value.encode("utf-8", errors="surrogatepass")
    if len(raw) > max_bytes:
        raise SignalingFormatError("FIELD_TOO_LARGE")
    return value


def _is_local_address(address: str) -> bool:
    if not address or len(address) > 255:
        return False
    lower = address.lower()
    if lower.endswith(".local"):
        host = lower[: -len(".local")]
        if not host:
            return False
        labels = host.split(".")
        if len(labels) > 8:
            return False
        return all(_MDNS_LABEL_RE.fullmatch(label) is not None for label in labels)
    try:
        ip = ipaddress.ip_address(address)
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv4Address):
        return any(ip in network for network in _PRIVATE_V4)
    if isinstance(ip, ipaddress.IPv6Address):
        return ip in _PRIVATE_V6_ULA
    return False


def validate_candidate_line(candidate: str) -> str:
    """Validate one WebRTC ICE candidate string and return its normalized line."""

    value = _require_str(candidate, max_bytes=MAX_SIGNALING_CANDIDATE_BYTES)
    if not value or value != value.strip():
        raise SignalingFormatError("INVALID_CANDIDATE")
    if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in value):
        raise SignalingFormatError("INVALID_CANDIDATE")
    line = value[2:] if value.startswith("a=") else value
    if not line.startswith("candidate:"):
        raise SignalingFormatError("INVALID_CANDIDATE")
    tokens = line.split()
    if len(tokens) < 8:
        raise SignalingFormatError("INVALID_CANDIDATE")
    foundation_token = tokens[0]
    if not foundation_token.startswith("candidate:"):
        raise SignalingFormatError("INVALID_CANDIDATE")
    foundation = foundation_token[len("candidate:") :]
    if _CANDIDATE_FOUNDATION_RE.fullmatch(foundation) is None:
        raise SignalingFormatError("INVALID_CANDIDATE")
    component = tokens[1]
    if component != "1":
        raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
    transport = tokens[2]
    if transport not in ("udp", "UDP"):
        raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
    priority = tokens[3]
    if _CANDIDATE_UINT_RE.fullmatch(priority) is None:
        raise SignalingFormatError("INVALID_CANDIDATE")
    if not (0 < int(priority) <= 2_147_483_647):
        raise SignalingFormatError("INVALID_CANDIDATE")
    address = tokens[4]
    if not _is_local_address(address):
        raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
    port = tokens[5]
    if _CANDIDATE_UINT_RE.fullmatch(port) is None:
        raise SignalingFormatError("INVALID_CANDIDATE")
    if not (1 <= int(port) <= 65535):
        raise SignalingFormatError("INVALID_CANDIDATE")
    if tokens[6] != "typ" or tokens[7] != "host":
        raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
    rest = tokens[8:]
    if len(rest) % 2 != 0:
        raise SignalingFormatError("INVALID_CANDIDATE")
    for index in range(0, len(rest), 2):
        key = rest[index]
        extension_value = rest[index + 1]
        if key not in _SDP_ALLOWED_CANDIDATE_EXTENSIONS:
            raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
        if key == "ufrag":
            if _CANDIDATE_TOKEN_RE.fullmatch(extension_value) is None:
                raise SignalingFormatError("INVALID_CANDIDATE")
        elif key in ("network-cost", "network-id", "generation"):
            if _CANDIDATE_UINT_RE.fullmatch(extension_value) is None:
                raise SignalingFormatError("INVALID_CANDIDATE")
    return line


def _validate_mid(value: Any) -> str | None:
    if value is None:
        return None
    if not isinstance(value, str) or _CANDIDATE_MID_RE.fullmatch(value) is None:
        raise SignalingFormatError("INVALID_FIELD")
    return value


def _validate_mline_index(value: Any) -> int | None:
    if value is None:
        return None
    if type(value) is not int or value != 0:
        raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
    return 0


def validate_candidate_dict(candidate: Any) -> dict[str, Any]:
    """Validate a closed ICE candidate object and return a normalized copy."""

    if not isinstance(candidate, dict):
        raise SignalingFormatError("INVALID_SCHEMA")
    if set(candidate.keys()) != {"candidate", "sdpMid", "sdpMLineIndex"}:
        raise SignalingFormatError("INVALID_SCHEMA")
    line = validate_candidate_line(candidate["candidate"])
    sdp_mid = _validate_mid(candidate["sdpMid"])
    sdp_mline_index = _validate_mline_index(candidate["sdpMLineIndex"])
    if sdp_mid is None and sdp_mline_index is None:
        raise SignalingFormatError("INVALID_CANDIDATE")
    return {
        "candidate": line,
        "sdpMid": sdp_mid,
        "sdpMLineIndex": sdp_mline_index,
    }


def validate_sdp(sdp: Any, *, kind: str) -> str:
    """Validate bounded SDP for one video-only, DTLS/ICE, local-only session."""

    if kind not in ("offer", "answer"):
        raise SignalingFormatError("INVALID_FIELD")
    text = _require_str(sdp, max_bytes=MAX_SIGNALING_SDP_BYTES)
    if not text:
        raise SignalingFormatError("INVALID_SDP")
    if any(
        ord(ch) < 0x20 and ch not in ("\r", "\n", "\t") or ord(ch) == 0x7F
        for ch in text
    ):
        raise SignalingFormatError("INVALID_SDP")
    normalized = text.replace("\r\n", "\n")
    if "\r" in normalized:
        raise SignalingFormatError("INVALID_SDP")
    lines = normalized.split("\n")
    if not lines or lines[0] != "v=0":
        raise SignalingFormatError("INVALID_SDP")
    if any(len(line.encode("utf-8")) > _MAX_SDP_LINE_BYTES for line in lines):
        raise SignalingFormatError("INVALID_SDP")

    required_prefixes = ("o=", "s=", "t=")
    for prefix in required_prefixes:
        if not any(line.startswith(prefix) for line in lines):
            raise SignalingFormatError("INVALID_SDP")

    media_lines = [line for line in lines if line.startswith("m=")]
    if len(media_lines) != 1 or not media_lines[0].startswith("m=video "):
        raise SignalingFormatError("FORBIDDEN_MEDIA")

    for line in lines:
        if line.startswith("m=") and line is not media_lines[0]:
            raise SignalingFormatError("FORBIDDEN_MEDIA")
        if line.startswith("a=candidate"):
            if not line.startswith(_SDP_CANDIDATE_PREFIX):
                raise SignalingFormatError("INVALID_CANDIDATE")
            validate_candidate_line(line[len("a=") :])

    candidate_count = sum(
        1 for line in lines if line.startswith(_SDP_CANDIDATE_PREFIX)
    )
    if candidate_count > MAX_SIGNALING_CANDIDATES_PER_PARTY:
        raise SignalingFormatError("CANDIDATE_LIMIT")

    if not any(line.startswith("a=ice-ufrag:") for line in lines):
        raise SignalingFormatError("INVALID_SDP")
    if not any(line.startswith("a=ice-pwd:") for line in lines):
        raise SignalingFormatError("INVALID_SDP")
    if not any(line.lower().startswith("a=fingerprint:sha-256 ") for line in lines):
        raise SignalingFormatError("INVALID_SDP")
    if any(line.startswith("a=crypto:") for line in lines):
        raise SignalingFormatError("UNSUPPORTED_CANDIDATE")
    return text


def validate_offer_request(body: dict[str, Any]) -> str:
    if set(body.keys()) != {"protocolVersion", "type", "sdp"}:
        raise SignalingFormatError("INVALID_SCHEMA")
    if body.get("protocolVersion") != SIGNALING_PROTOCOL_VERSION:
        raise SignalingFormatError("INVALID_FIELD")
    if body.get("type") != "offer":
        raise SignalingFormatError("INVALID_FIELD")
    return validate_sdp(body.get("sdp"), kind="offer")


def validate_answer_request(body: dict[str, Any]) -> str:
    if set(body.keys()) != {"protocolVersion", "type", "sdp"}:
        raise SignalingFormatError("INVALID_SCHEMA")
    if body.get("protocolVersion") != SIGNALING_PROTOCOL_VERSION:
        raise SignalingFormatError("INVALID_FIELD")
    if body.get("type") != "answer":
        raise SignalingFormatError("INVALID_FIELD")
    return validate_sdp(body.get("sdp"), kind="answer")


def validate_candidate_request(body: dict[str, Any]) -> dict[str, Any]:
    if set(body.keys()) != {"protocolVersion", "candidate"}:
        raise SignalingFormatError("INVALID_SCHEMA")
    if body.get("protocolVersion") != SIGNALING_PROTOCOL_VERSION:
        raise SignalingFormatError("INVALID_FIELD")
    return validate_candidate_dict(body.get("candidate"))


@dataclass
class _SessionSignaling:
    offer: str | None = None
    answer: str | None = None
    candidates: dict[str, list[dict[str, Any]]] = field(
        default_factory=lambda: {"ios": [], "tv": []}
    )
    revision: int = 0


class MirroringSignalingStore:
    """Bounded per-session in-memory offer/answer/ICE storage."""

    def __init__(self) -> None:
        self._sessions: dict[str, _SessionSignaling] = {}

    def session_count(self) -> int:
        return len(self._sessions)

    def _get(self, session_id: str) -> _SessionSignaling | None:
        return self._sessions.get(session_id)

    def _require(self, session_id: str) -> _SessionSignaling:
        record = self._sessions.get(session_id)
        if record is None:
            record = _SessionSignaling()
            self._sessions[session_id] = record
        return record

    @staticmethod
    def _snapshot(record: _SessionSignaling | None) -> dict[str, Any]:
        if record is None:
            return {
                "offer": None,
                "answer": None,
                "revision": 0,
                "iceCandidates": {"ios": [], "tv": []},
            }
        return {
            "offer": record.offer,
            "answer": record.answer,
            "revision": record.revision,
            "iceCandidates": {
                "ios": [dict(item) for item in record.candidates["ios"]],
                "tv": [dict(item) for item in record.candidates["tv"]],
            },
        }

    def snapshot(self, session_id: str) -> dict[str, Any] | None:
        record = self._get(session_id)
        if record is None:
            return None
        return self._snapshot(record)

    def store_offer(self, session_id: str, sdp: Any) -> dict[str, Any]:
        validated = validate_sdp(sdp, kind="offer")
        record = self._require(session_id)
        if record.offer is not None:
            raise SignalingStateError("OFFER_ALREADY_STORED")
        if record.answer is not None:
            raise SignalingStateError("INVALID_STATE")
        record.offer = validated
        record.revision += 1
        return self._snapshot(record)

    def store_answer(self, session_id: str, sdp: Any) -> dict[str, Any]:
        validated = validate_sdp(sdp, kind="answer")
        record = self._get(session_id)
        if record is None or record.offer is None:
            raise SignalingStateError("OFFER_REQUIRED")
        if record.answer is not None:
            raise SignalingStateError("ANSWER_ALREADY_STORED")
        record.answer = validated
        record.revision += 1
        return self._snapshot(record)

    def add_candidate(
        self, session_id: str, party: str, candidate: Any
    ) -> dict[str, Any]:
        if party not in ("ios", "tv"):
            raise SignalingStateError("INVALID_PARTY")
        normalized = validate_candidate_dict(candidate)
        record = self._get(session_id)
        if record is None or record.offer is None:
            raise SignalingStateError("OFFER_REQUIRED")
        if party == "tv" and record.answer is None:
            raise SignalingStateError("ANSWER_REQUIRED")
        existing = record.candidates[party]
        if any(item == normalized for item in existing):
            return self._snapshot(record)
        if len(existing) >= MAX_SIGNALING_CANDIDATES_PER_PARTY:
            raise SignalingStateError("CANDIDATE_LIMIT")
        existing.append(normalized)
        record.revision += 1
        return self._snapshot(record)

    def clear(self, session_id: str) -> None:
        self._sessions.pop(session_id, None)

    def retain(self, active_session_ids: set[str]) -> None:
        for session_id in list(self._sessions):
            if session_id not in active_session_ids:
                self._sessions.pop(session_id, None)
