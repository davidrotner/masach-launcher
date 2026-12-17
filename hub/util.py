from __future__ import annotations

import hashlib
import hmac
import json
import re
import secrets
import zlib
from datetime import datetime, timezone
from typing import Any

# Frozen action -> outcome mapping from v1 contracts.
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
ALL_ACTIONS = set(ACTION_OUTCOME)
BASE_ACTIONS = ALL_ACTIONS - {"stopPlayback", "field.type"}
LOCAL_FIELD_TOKENS = {"nickname"}
OPAQUE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
LINK_DISPOSITIONS = {"service_app_handoff", "built_in_player_opening", "external_browser_handoff"}

ERROR_MESSAGES: dict[str, str] = {
    "invalid_request": "הבקשה אינה תקינה או אינה תואמת לחוזה.",
    "unauthenticated": "נדרשת הזדהות תקפה לפני הפעולה.",
    "session_expired": "פג תוקף החיבור. יש להזדהות מחדש באישור פיזי בטלוויזיה.",
    "pairing_failed": "הצימוד נכשל. יש לבדוק את הקוד ולנסות שוב.",
    "pairing_conflict": "הצימוד כבר טופל או שאינו זמין.",
    "forbidden": "אין הרשאה מתאימה לפעולה הזו.",
    "host_not_allowed": "הכתובת אינה תואמת את שרת הבית.",
    "origin_not_allowed": "הבקשה הגיעה ממקור שאינו מאושר.",
    "csrf_invalid": "אסימון האבטחה של הטופס אינו תואם.",
    "not_found": "החדר או המשאב אינם זמינים. יש לרענן את הרשימה.",
    "method_not_allowed": "הפעולה אינה נתמכת בנתיב הזה.",
    "conflict": "המצב הנוכחי אינו מאפשר את הפעולה.",
    "control_paused": "השליטה במסך הבית הושהתה. יש לחזור לבית בטלוויזיה.",
    "approval_modal_active": "חלון אישור מקומי פתוח בטלוויזיה. הפקודה נדחתה.",
    "update_busy": "הורדת עדכון אחרת כבר פעילה.",
    "request_id_reused": "מזהה הבקשה כבר שימש עם תוכן שונה.",
    "profile_conflict": "הרשימה השתנתה בטלוויזיה. יש לרענן ולאשר מחדש.",
    "profile_locked": "הטלוויזיה ננעלה מקומית לעריכה. יש לסיים ולהמתין.",
    "precondition_required": "נדרשת בדיקת גרסה לפני שמירה.",
    "payload_too_large": "הבקשה גדולה מהמותר.",
    "unsupported_media_type": "סוג התוכן אינו נתמך.",
    "rate_limited": "יותר מדי ניסיונות. יש להמתין ולנסות שוב.",
    "device_unavailable": "הטלוויזיה אינה מחוברת כרגע. אין לשלוח פקודה כעת.",
    "no_live_connection": "אין חיבור חי לטלוויזיה. הפקודה לא נשלחה.",
    "protocol_version_mismatch": "גרסת הפרוטוקול אינה תואמת. יש לעדכן את מסך ולצמד מחדש במידת הצורך.",
    "not_supported": "הטלוויזיה אינה תומכת בפעולה הזו.",
    "field_not_active": "השדה אינו פעיל עוד בטלוויזיה. יש לפתוח אותו מחדש במסך הבית.",
    "internal_error": "אירעה שגיאה פנימית. יש לנסות שוב מאוחר יותר.",
    "pairing_rejected": "הצימוד נדחה.",  # not in frozen enum; internal guard only
}

DEFAULT_STATUS: dict[str, int] = {
    "invalid_request": 400,
    "unauthenticated": 401,
    "session_expired": 401,
    "pairing_failed": 401,
    "pairing_conflict": 409,
    "forbidden": 403,
    "host_not_allowed": 403,
    "origin_not_allowed": 403,
    "csrf_invalid": 403,
    "not_found": 404,
    "method_not_allowed": 405,
    "conflict": 409,
    "control_paused": 409,
    "approval_modal_active": 409,
    "update_busy": 409,
    "request_id_reused": 409,
    "profile_conflict": 412,
    "profile_locked": 409,
    "precondition_required": 428,
    "payload_too_large": 413,
    "unsupported_media_type": 415,
    "rate_limited": 429,
    "device_unavailable": 503,
    "no_live_connection": 503,
    "protocol_version_mismatch": 409,
    "not_supported": 409,
    "field_not_active": 409,
    "internal_error": 500,
}


class ApiError(Exception):
    def __init__(
        self,
        code: str,
        *,
        status: int | None = None,
        retryable: bool | None = None,
        details: dict[str, Any] | None = None,
        retry_after: int | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        super().__init__(code)
        if code not in ERROR_MESSAGES:
            code = "internal_error"
        self.code = code
        self.status = status if status is not None else DEFAULT_STATUS.get(code, 400)
        if retryable is None:
            retryable = self.status in (429, 503) or code == "profile_conflict"
        self.retryable = retryable
        self.details = details
        self.retry_after = retry_after
        self.headers = headers or {}

    def body(self) -> dict[str, Any]:
        err: dict[str, Any] = {
            "code": self.code,
            "message": ERROR_MESSAGES[self.code],
            "supportCode": make_support_code(),
            "retryable": bool(self.retryable),
        }
        if self.details is not None:
            err["details"] = self.details
        return {"error": err}


def now_dt() -> datetime:
    return datetime.now(timezone.utc)


def iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def now_iso() -> str:
    return iso(now_dt())


def parse_iso(value: str) -> datetime:
    if value.endswith("Z"):
        return datetime.fromisoformat(value[:-1] + "+00:00")
    dt = datetime.fromisoformat(value)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def parse_iso_or_none(value: str | None) -> datetime | None:
    return parse_iso(value) if value else None


def make_id(prefix: str) -> str:
    return f"{prefix}_{secrets.token_urlsafe(16)}"


def make_pairing_code() -> str:
    return f"{secrets.randbelow(100_000_000):08d}"


def make_verification_number() -> str:
    return f"{secrets.randbelow(1_000_000):06d}"


def make_support_code() -> str:
    alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    return "SUP-" + "".join(secrets.choice(alphabet) for _ in range(6))


def sha256_hex(value: str | bytes) -> str:
    data = value.encode("utf-8") if isinstance(value, str) else value
    return hashlib.sha256(data).hexdigest()


def constant_time_equal(a: str | None, b: str | None) -> bool:
    if not isinstance(a, str) or not isinstance(b, str) or not a or not b:
        return False
    return hmac.compare_digest(a, b)


def canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def validate_playback_semantic(pb: Any) -> bool:
    if not isinstance(pb, dict):
        return False
    status = pb.get("status")
    route = pb.get("route")
    req = pb.get("requestId")
    err = pb.get("errorCode")
    first = pb.get("firstFrameAt")
    if status == "playing":
        if route != "built_in_player" or first is None:
            return False
    elif status == "handed_off_to_app":
        if route not in ("service_app", "external_browser") or first is not None:
            return False
    elif status == "opening_link":
        if first is not None or err is not None:
            return False
    elif status == "failed":
        if err is None or first is not None:
            return False
    elif status == "idle":
        if route is not None or req is not None or err is not None or first is not None:
            return False
    elif status == "ended":
        if err is not None:
            return False
    else:
        return False
    if err is not None and status != "failed":
        return False
    if status == "failed" and err is None:
        return False
    return True


def validate_capabilities_semantic(caps: Any) -> bool:
    if not isinstance(caps, dict):
        return False
    actions = caps.get("supportedActions")
    if not isinstance(actions, list) or not actions:
        return False
    action_set = set(actions)
    if not BASE_ACTIONS <= action_set <= ALL_ACTIONS:
        return False
    updates = caps.get("updates")
    if not isinstance(updates, dict) or updates.get("tvOnlyInstallApproval") is not True:
        return False
    local_typing = caps.get("localFieldTyping")
    if isinstance(local_typing, dict) and local_typing.get("supported") is True:
        if "field.type" not in action_set:
            return False
        tokens = local_typing.get("fieldTokens")
        if not isinstance(tokens, list) or not set(tokens) <= LOCAL_FIELD_TOKENS:
            return False
    return True


def validate_device_state_semantic(st: Any) -> bool:
    if not isinstance(st, dict):
        return False
    try:
        fg = st["foreground"]
        remote = st["remote"]
        local = st["localApproval"]
        rs = remote["status"]
        acc = remote["acceptingCommands"]
        reason = remote["reason"]
        active = local["active"]
        kind = local["kind"]
    except (KeyError, TypeError):
        return False
    if active is True and kind is None:
        return False
    if active is False and kind is not None:
        return False
    if active is True:
        if rs != "approval_modal" or acc is not False or reason != "approval_modal_active" or fg != "approval_modal":
            return False
    if rs == "active":
        if fg not in ("home", "external_app") or acc is not True or reason is not None or active is True:
            return False
    elif rs == "paused":
        if acc is not False or reason != "home_not_foreground" or fg in ("home", "approval_modal"):
            return False
    elif rs == "approval_modal":
        if acc is not False or reason != "approval_modal_active" or fg != "approval_modal" or active is not True:
            return False
    elif rs == "ended":
        if acc is not False or reason != "control_ended" or active is True:
            return False
    else:
        return False
    local_field = st.get("localField")
    if local_field is not None:
        if not isinstance(local_field, dict):
            return False
        if local_field.get("token") not in LOCAL_FIELD_TOKENS:
            return False
        focus_id = local_field.get("focusId")
        if not isinstance(focus_id, str) or not OPAQUE_ID_RE.fullmatch(focus_id):
            return False
        if fg != "home" or rs != "active" or acc is not True or active is True:
            return False
    if not validate_playback_semantic(st.get("playback")):
        return False
    if not validate_capabilities_semantic(st.get("capabilities")):
        return False
    if not isinstance(st.get("stateRevision"), int) or st["stateRevision"] < 0:
        return False
    return True


def validate_update_state_semantic(us: Any) -> bool:
    if not isinstance(us, dict):
        return False
    if us.get("installPolicy") != "tv_physical_remote_only":
        return False
    installed = us.get("installed") or {}
    avail = us.get("availableUpdate")
    if avail is not None and isinstance(installed.get("versionCode"), int):
        if avail.get("versionCode", 0) <= installed["versionCode"]:
            return False
    lc = us.get("lastCheck") or {}
    ls = lc.get("status")
    if ls == "never":
        if lc.get("checkedAt") is not None or lc.get("errorCode") is not None:
            return False
    elif ls == "in_progress":
        if lc.get("errorCode") is not None:
            return False
    elif ls == "succeeded":
        if lc.get("checkedAt") is None or lc.get("errorCode") is not None:
            return False
    elif ls == "failed":
        if lc.get("errorCode") is None:
            return False
    else:
        return False
    dl = us.get("download") or {}
    ds = dl.get("status")
    if ds == "none":
        if dl.get("bytesDownloaded") != 0 or dl.get("verifiedSha256") is not None or dl.get("errorCode") is not None:
            return False
    elif ds == "ready":
        if dl.get("verifiedSha256") is None or dl.get("completedAt") is None or dl.get("totalBytes") is None:
            return False
        if dl.get("bytesDownloaded") != dl.get("totalBytes"):
            return False
    elif ds == "failed":
        if dl.get("errorCode") is None:
            return False
    if dl.get("totalBytes") is not None and dl.get("bytesDownloaded", 0) > dl.get("totalBytes", 0):
        return False
    inst = us.get("install") or {}
    ists = inst.get("status")
    ver = us.get("verification") or {}
    vs = ver.get("status")
    if ists == "approval_available":
        if inst.get("requestedVersionCode") is None or any(
            inst.get(k) is not None
            for k in ("approvedAt", "installerOpenedAt", "verifiedVersionCode", "verifiedAt", "errorCode")
        ):
            return False
    elif ists == "awaiting_tv_approval":
        if inst.get("requestedVersionCode") is None or inst.get("approvedAt") is not None or inst.get("installerOpenedAt") is not None:
            return False
    elif ists == "installing":
        if (
            inst.get("requestedVersionCode") is None
            or inst.get("approvedAt") is None
            or inst.get("installerOpenedAt") is None
            or inst.get("verifiedVersionCode") is not None
        ):
            return False
    elif ists == "installed_unverified":
        if inst.get("requestedVersionCode") is None or inst.get("installerOpenedAt") is None or inst.get("verifiedVersionCode") is not None:
            return False
    elif ists == "verified":
        if any(
            inst.get(k) is None
            for k in ("requestedVersionCode", "approvedAt", "installerOpenedAt", "verifiedVersionCode", "verifiedAt")
        ):
            return False
        if inst.get("errorCode") is not None:
            return False
    elif ists == "failed":
        if inst.get("errorCode") is None:
            return False
    elif ists == "idle":
        if any(inst.get(k) is not None for k in ("verifiedVersionCode", "verifiedAt", "errorCode")):
            return False
    else:
        return False
    if vs == "verified":
        if ists != "verified":
            return False
        if not all(ver.get(k) is not None for k in ("expectedVersionCode", "reportedVersionCode", "verifiedAt")):
            return False
        if ver.get("reportedVersionCode") != ver.get("expectedVersionCode"):
            return False
        if inst.get("verifiedVersionCode") != ver.get("reportedVersionCode"):
            return False
        if installed.get("versionCode") != ver.get("reportedVersionCode"):
            return False
    else:
        if vs not in ("unverified", "awaiting_report"):
            return False
        if ver.get("verifiedAt") is not None:
            return False
        if ists == "verified":
            return False
    if vs == "awaiting_report" and ver.get("expectedVersionCode") is None:
        return False
    return True


def validate_command_result_detail(detail: Any, action: str | None) -> bool:
    if not isinstance(detail, dict):
        return False
    outcome = detail.get("outcome")
    disposition = detail.get("disposition")
    handed = detail.get("handedOff")
    if action is not None:
        if ACTION_OUTCOME.get(action) != outcome:
            return False
        if action == "openLink":
            if disposition not in LINK_DISPOSITIONS:
                return False
        else:
            if disposition is not None or handed is not False:
                return False
    if outcome == "link_opened" and disposition is None:
        return False
    if outcome != "link_opened" and disposition is not None:
        return False
    if disposition == "built_in_player_opening":
        if handed is not False:
            return False
    elif disposition in ("service_app_handoff", "external_browser_handoff"):
        if handed is not True:
            return False
    elif disposition is None and handed is not False:
        return False
    return True


def validate_profile_fields_semantic(body: dict[str, Any]) -> bool:
    if body.get("schemaVersion") != 1:
        return False
    order = body.get("order")
    hidden = body.get("hidden")
    if not isinstance(order, list) or not isinstance(hidden, list):
        return False
    if len(order) != len(set(order)) or len(hidden) != len(set(hidden)):
        return False
    if not set(hidden) <= set(order):
        return False
    return True


PNG_IHDR_DEPTHS = {
    0: {1, 2, 4, 8, 16},
    2: {8, 16},
    3: {1, 2, 4, 8},
    4: {8, 16},
    6: {8, 16},
}


def _inspect_png_structure_bounded(
    raw: bytes, max_bytes: int, max_width: int, max_height: int
) -> tuple[int, int] | None:
    """Bounded PNG chunk/CRC/IEND structure check without decoding pixels."""
    if not isinstance(raw, (bytes, bytearray)):
        return None
    n = len(raw)
    if n < 33 or n > max_bytes:
        return None
    mv = memoryview(raw)
    if bytes(mv[:8]) != PNG_MAGIC:
        return None
    offset = 8
    width = height = None
    color_type = None
    seen_ihdr = seen_plte = seen_idat = seen_iend = False
    idat_ended = False
    while offset < n:
        if n - offset < 12:
            return None
        length = int.from_bytes(mv[offset:offset + 4], "big")
        if length > 0x7FFFFFFF:
            return None
        type_start = offset + 4
        data_start = offset + 8
        data_end = data_start + length
        crc_end = data_end + 4
        if crc_end > n:
            return None
        ctype = bytes(mv[type_start:data_start])
        if len(ctype) != 4 or any(not (65 <= b <= 90 or 97 <= b <= 122) for b in ctype):
            return None
        if ctype[2] & 0x20:
            return None
        stored_crc = int.from_bytes(mv[data_end:crc_end], "big")
        computed_crc = zlib.crc32(mv[type_start:data_end]) & 0xFFFFFFFF
        if stored_crc != computed_crc:
            return None
        if not seen_ihdr:
            if ctype != b"IHDR" or length != 13:
                return None
            width = int.from_bytes(mv[data_start:data_start + 4], "big")
            height = int.from_bytes(mv[data_start + 4:data_start + 8], "big")
            if width < 1 or height < 1 or width > max_width or height > max_height:
                return None
            bit_depth = mv[data_start + 8]
            color_type = mv[data_start + 9]
            compression = mv[data_start + 10]
            filter_method = mv[data_start + 11]
            interlace = mv[data_start + 12]
            if bit_depth not in PNG_IHDR_DEPTHS.get(color_type, set()):
                return None
            if compression != 0 or filter_method != 0 or interlace not in (0, 1):
                return None
            seen_ihdr = True
        else:
            if ctype == b"IHDR":
                return None
            if seen_idat and ctype != b"IDAT":
                idat_ended = True
            if ctype == b"IDAT":
                if idat_ended or seen_iend or length == 0:
                    return None
                seen_idat = True
            elif ctype == b"PLTE":
                if seen_idat or seen_plte or length == 0 or length > 768 or length % 3 != 0:
                    return None
                if color_type in (0, 4):
                    return None
                seen_plte = True
            elif ctype == b"IEND":
                if seen_iend or length != 0 or not seen_idat:
                    return None
                if color_type == 3 and not seen_plte:
                    return None
                if crc_end != n:
                    return None
                seen_iend = True
            elif 65 <= ctype[0] <= 90:
                return None
        offset = crc_end
        if seen_iend:
            break
    if not seen_ihdr or not seen_idat or not seen_iend or offset != n:
        return None
    return width, height


def validate_png_screenshot(raw: bytes, width: Any, height: Any, sha256: Any, max_bytes: int, max_width: int, max_height: int) -> bool:
    dims = _inspect_png_structure_bounded(raw, max_bytes, max_width, max_height)
    if dims is None:
        return False
    w, h = dims
    if w != width or h != height:
        return False
    if not isinstance(sha256, str) or hashlib.sha256(bytes(raw)).hexdigest() != sha256:
        return False
    return True


def validate_ws_update_result(msg: dict[str, Any]) -> bool:
    status = msg.get("status")
    rej = msg.get("rejection")
    if status == "applied":
        return rej is None
    if status == "rejected":
        return isinstance(rej, dict) and rej.get("code") is not None
    if status == "cancelled":
        return rej is None
    return False


def is_valid_etag(value: str | None) -> bool:
    return isinstance(value, str) and re.fullmatch(r'"masach-profile-v1:[0-9]+:(owner|family)"', value) is not None


def validate_app_catalog_semantic(msg: Any) -> bool:
    if not isinstance(msg, dict):
        return False
    if msg.get("type") != "app.catalog":
        return False
    revision = msg.get("catalogRevision")
    if isinstance(revision, bool) or not isinstance(revision, int) or revision < 0 or revision > 2147483647:
        return False
    apps = msg.get("visibleApps")
    if not isinstance(apps, list) or len(apps) > 512:
        return False
    seen: set[str] = set()
    for app in apps:
        if not isinstance(app, dict):
            return False
        package_id = app.get("packageId")
        label = app.get("label")
        if not isinstance(package_id, str) or not isinstance(label, str):
            return False
        if not package_id or package_id in seen:
            return False
        if not label.strip() or len(label) > 128:
            return False
        if any(ord(ch) <= 0x1F or ord(ch) == 0x7F for ch in label):
            return False
        seen.add(package_id)
    return True
