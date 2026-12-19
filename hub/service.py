from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import math
import os
import secrets
import time
from collections import defaultdict, deque
from dataclasses import dataclass, field
from datetime import timedelta
from pathlib import Path
from typing import Any

from .config import HubConfig, Timing
from .contracts import Contracts
from .crypto import (
    certificate_fingerprint,
    load_or_create_client_ca,
    pairing_transcript,
    public_jwk_thumbprint,
    renewal_transcript,
    verify_es256,
    issue_client_certificate,
)
from .links import validate_link_url
from .store import Store
from .transfers.api import TransferGateway
from .util import (
    ACTION_OUTCOME,
    ALL_ACTIONS,
    BASE_ACTIONS,
    OPAQUE_ID_RE as OpaqueIdPattern,
    ApiError,
    canonical_json,
    constant_time_equal,
    iso,
    make_id,
    make_pairing_code,
    make_verification_number,
    now_dt,
    now_iso,
    parse_iso,
    sha256_hex,
    validate_app_catalog_semantic,
    validate_capabilities_semantic,
    validate_command_result_detail,
    validate_device_state_semantic,
    validate_profile_fields_semantic,
    validate_update_state_semantic,
    validate_ws_update_result,
    validate_png_screenshot,
    LOCAL_FIELD_TOKENS,
)

AUDIT_ACTIONS = {
    "pairing.challenge",
    "pairing.claim",
    "pairing.console_decision",
    "pairing.tv_decision",
    "pairing.certificate_renew",
    "session.create",
    "session.logout",
    "session.reject",
    "command.receive",
    "command.result",
    "command.cancel",
    "profile.read",
    "profile.write",
    "profile.copy_preview",
    "profile.copy",
    "grant.list",
    "grant.revoke",
    "device.revoke",
    "update.command",
    "update.report",
    "open_link.result",
    "screenshot.request",
    "screenshot.result",
    "transfer.create",
    "transfer.complete",
    "transfer.cancel",
    "transfer.content",
    "transfer.guest_approval",
    "rate_limit",
}
# v1 requires concrete timestamps even for a revocation-only session.
NO_EXPIRY = "9999-12-31T23:59:59.000Z"


AUDIT_RESULTS = {"ok", "rejected", "denied", "expired", "failed"}
PROFILE_EDITABLE_FIELDS = [
    "selectionMode", "order", "hidden", "wallpaperId",
    "motionEnabled", "nickname", "roomName",
]
PROFILE_COPY_FIELDS = (
    "selectionMode", "order", "hidden", "wallpaperId",
    "motionEnabled", "roomName", "nickname",
)
PROFILE_COMMIT_REJECTION_CODES = {
    "revision_mismatch", "profile_locked", "invalid_profile",
    "approval_modal_active", "expired", "stale_instance",
    "out_of_order", "duplicate_conflict",
}


MAX_APP_ICONS = 512


@dataclass
class AppCatalog:
    revision: int
    reported_at: str
    received_at: str
    visible_apps: list[dict[str, str]]


@dataclass
class Connection:
    device_id: str
    room_id: str
    connection_id: str
    instance_id: str
    ws: Any
    active: bool = True
    closed: bool = False
    last_activity_mono: float = field(default_factory=time.monotonic)
    last_seen_at: str = field(default_factory=now_iso)
    hello_received: bool = False
    last_sequence: int = 0
    in_flight: "PendingCommand | None" = None
    queue: deque["PendingCommand"] = field(default_factory=deque)
    # Transient live TV visible-app projection; never persisted.
    app_catalog: AppCatalog | None = None
    # Transient launcher icons (PNG data URIs) keyed by package; never persisted.
    app_icons: dict[str, str] = field(default_factory=dict)
    pending_profile: "PendingProfileCommit | None" = None
    profile_atomic_commit: bool = False
    profile_state_seen: bool = False
    last_reported_profile_revision: int | None = None
    profile_replay_task: Any = None
    # Transient focused non-secret Masach field; never persisted across connection.
    local_field: dict[str, Any] | None = None


@dataclass
class PendingProfileCommit:
    request_id: str
    device_id: str
    room_id: str
    connection_id: str
    expected_revision: int
    expected_etag: str
    future: asyncio.Future
    issued_at: str
    expires_at: str
    expires_mono: float
    replay: bool = False


@dataclass
class PendingScreenshot:
    request_id: str
    device_id: str
    room_id: str
    grant_id: str
    token_hash: str
    connection_id: str
    instance_id: str
    accepted_at: str
    expires_at: str
    expires_mono: float
    max_bytes: int
    max_width: int
    max_height: int
    status: str = "pending_approval"
    completed_at: str | None = None
    image: bytes | None = None
    meta: dict[str, Any] | None = None
    rejection: dict[str, Any] | None = None
    cleanup_mono: float = 0.0


@dataclass
class PendingCommand:
    kind: str  # "command" or "update"
    device_id: str
    request_id: str
    action: str
    params: dict[str, Any] | None
    grant_id: str | None
    role: str
    accepted_at: str
    expires_at: str
    accepted_mono: float
    expires_mono: float
    dedupe_until_mono: float
    fingerprint: str
    status: str = "pending"
    sequence: int | None = None
    sent: bool = False
    completed_at: str | None = None
    result: dict[str, Any] | None = None
    rejection: dict[str, Any] | None = None
    rejection_code: str | None = None
    cancel_reason: str | None = None


class Hub:
    def __init__(self, config: HubConfig, store: Store, contracts: Contracts) -> None:
        self.config = config
        self.store = store
        self.contracts = contracts
        self.timing: Timing = config.timing
        self._lock = asyncio.Lock()
        self._profile_write_lock = asyncio.Lock()
        self._sweeper: asyncio.Task[None] | None = None
        self._closed = False
        self.paired_navigation = None
        self.home_remotes = {}
        self.home_attempts = {}
        self.volume_clients = {}
        self.volume_last = {}
        self.connections: dict[str, Connection] = {}
        # All recent commands (both command and update.command), in-memory only.
        self.command_index: dict[tuple[str, str], PendingCommand] = {}
        # Bounded terminal guest-link receipt read capabilities; in-memory only
        # and never persisted, keyed by (session token hash, guest grant id).
        self._guest_receipts: dict[tuple[str, str], dict[str, Any]] = {}
        # Bounded transient screenshots keyed by (device_id, request_id).
        # Bytes are memory-only and cleared on delivery/expiry/disconnect/revoke/logout.
        self.screenshots: dict[tuple[str, str], PendingScreenshot] = {}
        self._hmac_key = secrets.token_bytes(32)
        self._rate_buckets: dict[str, deque[float]] = defaultdict(deque)
        self._console_token = self._load_console_token()
        self.client_ca_cert_pem, self.client_ca_key_pem, self.client_ca_cert_path, _ = load_or_create_client_ca(
            config.data_dir, config.client_ca_cert, config.client_ca_key
        )
        # 2.2 JPEG/PNG temporary media gateway (private data_dir subdirectory).
        self.transfers = TransferGateway(self, limits=config.transfer_limits)

    # ------------------------------------------------------------------
    # Infrastructure helpers
    # ------------------------------------------------------------------
    def _load_console_token(self) -> str:
        path = self.config.effective_console_token_file
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.exists():
            token = path.read_text(encoding="utf-8").strip()
            if len(token) < 32:
                raise RuntimeError("console token file is too short")
            return token
        token = secrets.token_urlsafe(32)
        path.write_text(token, encoding="utf-8")
        os.chmod(path, 0o600)
        return token

    def console_token_valid(self, value: str | None) -> bool:
        return constant_time_equal(value, self._console_token)

    def _fingerprint(self, value: Any) -> str:
        raw = canonical_json(value).encode("utf-8")
        return hmac.new(self._hmac_key, raw, hashlib.sha256).hexdigest()

    def _role_permissions(self, role: str) -> list[str]:
        matrix = self.contracts.constants["rolePermissions"]
        if role not in matrix:
            raise ApiError("internal_error", status=500)
        return list(matrix[role]["permissions"])

    def _local_field_config(self, caps: Any) -> dict[str, Any] | None:
        if not isinstance(caps, dict):
            return None
        cfg = caps.get("localFieldTyping")
        if not isinstance(cfg, dict) or cfg.get("supported") is not True:
            return None
        actions = caps.get("supportedActions")
        if not isinstance(actions, list) or "field.type" not in actions:
            return None
        tokens = cfg.get("fieldTokens")
        allowed = set(self.contracts.constants["localFieldTyping"]["fieldTokens"])
        if not isinstance(tokens, list) or not tokens or not set(tokens) <= (allowed & LOCAL_FIELD_TOKENS):
            return None
        max_len = cfg.get("maxTextLength")
        if isinstance(max_len, bool) or not isinstance(max_len, int) or max_len < 1 or max_len > self.contracts.constants["localFieldTyping"]["maxTextChars"]:
            return None
        return {"fieldTokens": set(tokens), "maxTextLength": max_len}

    def _home_screenshot_config(self, caps: Any) -> dict[str, Any] | None:
        if not isinstance(caps, dict):
            return None
        cfg = caps.get("homeScreenshot")
        if not isinstance(cfg, dict) or cfg.get("supported") is not True:
            return None
        contract = self.contracts.constants["screenshots"]
        if cfg.get("format") != "png" or not isinstance(cfg.get("requiresPhysicalApprovalPerCapture"), bool) or cfg.get("homeWindowOnly") is not True:
            return None
        max_bytes, max_width, max_height = cfg.get("maxBytes"), cfg.get("maxWidth"), cfg.get("maxHeight")
        for value in (max_bytes, max_width, max_height):
            if isinstance(value, bool) or not isinstance(value, int) or value < 1:
                return None
        if max_bytes > contract["maxBytes"] or max_width > contract["maxWidth"] or max_height > contract["maxHeight"]:
            return None
        return {"maxBytes": max_bytes, "maxWidth": max_width, "maxHeight": max_height}

    def _screenshot_status_payload(self, rec: PendingScreenshot) -> dict[str, Any]:
        return {
            "protocolVersion": "1.0",
            "deviceId": rec.device_id,
            "requestId": rec.request_id,
            "status": rec.status,
            "acceptedAt": rec.accepted_at,
            "expiresAt": rec.expires_at,
            "completedAt": rec.completed_at,
            "image": dict(rec.meta) if rec.status == "ready" and rec.meta else None,
            "rejection": dict(rec.rejection) if rec.rejection else None,
        }

    def _screenshot_receipt(self, rec: PendingScreenshot, duplicate: bool) -> dict[str, Any]:
        return {
            "protocolVersion": "1.0",
            "deviceId": rec.device_id,
            "requestId": rec.request_id,
            "status": "pending_approval",
            "duplicate": duplicate,
            "acceptedAt": rec.accepted_at,
            "expiresAt": rec.expires_at,
        }

    def _mark_screenshot_terminal_locked(
        self, rec: PendingScreenshot, status: str, rejection: dict[str, Any], now_mono: float
    ) -> None:
        if rec.status == "delivered":
            return
        rec.status = status
        rec.completed_at = now_iso()
        rec.rejection = dict(rejection)
        rec.image = None
        rec.meta = None
        rec.cleanup_mono = now_mono + max(1.0, self.timing.screenshot_delivery_ttl_seconds)

    def _prune_screenshots_locked(self, now_mono: float) -> None:
        for key, rec in list(self.screenshots.items()):
            if rec.status == "pending_approval" and now_mono >= rec.expires_mono:
                self._mark_screenshot_terminal_locked(rec, "expired", {"code": "approval_expired", "retryable": True}, now_mono)
                self.audit("screenshot.result", "expired")
            elif rec.status == "ready" and now_mono >= rec.expires_mono:
                self._mark_screenshot_terminal_locked(rec, "expired", {"code": "delivery_expired", "retryable": True}, now_mono)
                self.audit("screenshot.result", "expired")
            elif rec.status not in ("pending_approval", "ready") and rec.cleanup_mono and now_mono >= rec.cleanup_mono:
                rec.image = None
                self.screenshots.pop(key, None)
        if len(self.screenshots) > 64:
            terminal = sorted(
                (r for r in self.screenshots.values() if r.status not in ("pending_approval", "ready")),
                key=lambda r: r.cleanup_mono or 0.0,
            )
            for rec in terminal:
                if len(self.screenshots) <= 64:
                    break
                rec.image = None
                self.screenshots.pop((rec.device_id, rec.request_id), None)

    def _drop_screenshots_for_tokens(self, token_hashes: set[str]) -> None:
        for key, rec in list(self.screenshots.items()):
            if rec.token_hash in token_hashes:
                rec.image = None
                rec.meta = None
                self.screenshots.pop(key, None)

    def _drop_screenshots_for_grant(self, grant_id: str) -> None:
        for key, rec in list(self.screenshots.items()):
            if rec.grant_id == grant_id:
                rec.image = None
                rec.meta = None
                self.screenshots.pop(key, None)

    def _cancel_screenshots_for_device(self, device_id: str, reason: str = "cancelled") -> None:
        now_mono = time.monotonic()
        for rec in self.screenshots.values():
            if rec.device_id != device_id:
                continue
            if rec.status in ("pending_approval", "ready"):
                self._mark_screenshot_terminal_locked(rec, "cancelled", {"code": "cancelled", "retryable": True}, now_mono)
                self.audit("screenshot.result", "rejected")

    def _pending_screenshot_for_connection(self, conn: Connection) -> PendingScreenshot | None:
        for rec in self.screenshots.values():
            if (
                rec.device_id == conn.device_id
                and rec.connection_id == conn.connection_id
                and rec.instance_id == conn.instance_id
                and rec.status == "pending_approval"
            ):
                return rec
        return None

    def _default_capabilities(self) -> dict[str, Any]:
        return {
            "supportedActions": [
                "nav.left", "nav.right", "nav.up", "nav.down",
                "select", "back", "openApp", "openLink", "stopPlayback",
            ],
            "link": {
                "serviceAppRouting": True,
                "builtInPlayer": True,
                "externalBrowser": True,
                "headPreflight": True,
                "rangePreflight": True,
            },
            "updates": {
                "supported": True,
                "modes": list(self.contracts.constants["updates"]["modes"]),
                "tvOnlyInstallApproval": True,
            },
            "profile": {"etag": True, "revision": True},
        }

    def audit(self, action_type: str, result: str) -> None:
        if action_type not in AUDIT_ACTIONS or result not in AUDIT_RESULTS:
            return
        action_id = make_id("act")
        try:
            self.store.execute(
                "INSERT INTO audit(occurred_at, action_id, action_type, result) VALUES(?,?,?,?)",
                (now_iso(), action_id, action_type, result),
            )
        except Exception:
            pass

    def _audit_rate_limit(self) -> None:
        self.audit("rate_limit", "denied")

    def rate_limit(self, bucket: str, limit: int, window: float) -> None:
        now = time.monotonic()
        dq = self._rate_buckets[bucket]
        while dq and dq[0] <= now - window:
            dq.popleft()
        if len(dq) >= limit:
            retry = max(1, int(math.ceil(dq[0] + window - now))) if dq else 1
            self._audit_rate_limit()
            raise ApiError("rate_limited", retry_after=min(retry, 3600))
        dq.append(now)

    async def start(self) -> None:
        if self._sweeper is None:
            self._sweeper = asyncio.create_task(self._sweep_loop())

    async def close(self) -> None:
        self._closed = True
        if self._sweeper is not None:
            self._sweeper.cancel()
            try:
                await self._sweeper
            except (asyncio.CancelledError, Exception):
                pass
            self._sweeper = None
        for rec in self.screenshots.values():
            rec.image = None
            rec.meta = None
        self.screenshots.clear()
        try:
            self.transfers.close()
        except Exception:
            pass
        for conn in list(self.connections.values()):
            conn.app_catalog = None
            conn.local_field = None
            self._fail_pending_profile(conn, "server_shutdown")
            self._cancel_connection_commands(conn, "server_shutdown")
            try:
                if not conn.ws.closed:
                    await conn.ws.close(code=1001, message=b"server_shutdown")
            except Exception:
                pass
        self.connections.clear()

    async def _sweep_loop(self) -> None:
        try:
            while True:
                await asyncio.sleep(max(0.01, self.timing.sweep_interval_seconds))
                await self.sweep()
        except asyncio.CancelledError:
            return
        except Exception:
            return

    # ------------------------------------------------------------------
    # Sweep: expiry, heartbeat, dedupe, audit retention
    # ------------------------------------------------------------------
    async def sweep(self) -> None:
        async with self._lock:
            now_mono = time.monotonic()
            now = now_dt()
            log_audit: list[tuple[str, str]] = []
            self._prune_screenshots_locked(now_mono)
            self._cleanup_expired_pending_profiles_locked()
            try:
                self.transfers.sweep()
            except Exception:
                pass
            # Purge old dedupe index entries.
            for key, cmd in list(self.command_index.items()):
                if cmd.dedupe_until_mono <= now_mono:
                    self.command_index.pop(key, None)
            # Expire commands/queued/in-flight.
            for conn in list(self.connections.values()):
                if not conn.active:
                    continue
                # Heartbeat timeout.
                if now_mono - conn.last_activity_mono > self.timing.heartbeat_timeout_seconds:
                    await self._disconnect_connection(conn, close_code=4408, mark_offline=True)
                    continue
                await self._expire_connection_commands(conn, now_mono)
                await self._dispatch_next(conn)
            # Expire browser sessions (idle or absolute) and their grants.
            expired_sessions = self.store.fetchall(
                "SELECT * FROM sessions WHERE idle_expires_at <= ? OR absolute_expires_at <= ?",
                (now_iso(), now_iso()),
            )
            for sess in expired_sessions:
                self._expire_session_row(sess, now_iso(), now_mono)
            # Expire timed grants.
            for g in self.store.fetchall(
                "SELECT * FROM grants WHERE status='active' AND expires_at IS NOT NULL AND expires_at <= ?",
                (now_iso(),),
            ):
                self._revoke_grant_row(g["grant_id"], now_iso(), now_mono)
            # Pending claims/codes expiry is computed on access; mark stale rows.
            self.store.execute(
                "UPDATE claims SET status='expired' WHERE status IN ('pending_console_approval','pending_physical_approval') AND expires_at <= ?",
                (now_iso(),),
            )
            # Bounded guest terminal-receipt read capabilities expire on their own.
            now_aware = now_dt()
            for key, receipt in list(self._guest_receipts.items()):
                if receipt["expires_at"] <= now_aware:
                    self._guest_receipts.pop(key, None)
            # Purge audit beyond 7 days (constant retention).
            cutoff = now_dt().timestamp() - 7 * 86400
            old = self.store.fetchall("SELECT occurred_at, action_id FROM audit")
            for row in old:
                try:
                    if parse_iso(row["occurred_at"]).timestamp() < cutoff:
                        self.store.execute("DELETE FROM audit WHERE action_id=?", (row["action_id"],))
                except Exception:
                    self.store.execute("DELETE FROM audit WHERE action_id=?", (row["action_id"],))
            for action, result in log_audit:
                self.audit(action, result)

    def _expire_session_row(self, sess: dict[str, Any], now_s: str, now_mono: float) -> None:
        session_id = sess.get("session_id") or sess["token_hash"]
        grant_ids = [
            row["grant_id"] for row in self.store.fetchall(
                "SELECT grant_id FROM session_grants WHERE session_id=?", (session_id,)
            )
        ]
        self.store.execute("DELETE FROM session_grants WHERE session_id=?", (session_id,))
        self._drop_guest_receipts_for_tokens({sess["token_hash"]})
        self._drop_screenshots_for_tokens({sess["token_hash"]})
        self.store.execute("DELETE FROM sessions WHERE token_hash=?", (sess["token_hash"],))
        transfers = getattr(self, "transfers", None)
        if transfers is not None:
            transfers.revoke_session(session_id)
        for grant_id in grant_ids:
            self._revoke_grant_row(grant_id, now_s, now_mono)

    async def _expire_connection_commands(self, conn: Connection, now_mono: float) -> None:
        # Queued commands that expired before dispatch.
        kept: deque[PendingCommand] = deque()
        for cmd in conn.queue:
            if cmd.expires_mono <= now_mono:
                self._mark_expired(cmd, now_mono)
                self.audit("command.cancel", "expired")
            else:
                kept.append(cmd)
        conn.queue = kept
        if conn.in_flight is not None and conn.in_flight.expires_mono <= now_mono:
            cmd = conn.in_flight
            self._mark_expired(cmd, now_mono)
            self.audit("command.cancel", "expired")
            conn.in_flight = None

    # ------------------------------------------------------------------
    # Rate-limited / pairing primitives
    # ------------------------------------------------------------------
    async def create_challenge(self, body: dict[str, Any], origin_present: bool) -> dict[str, Any]:
        purpose = body["purpose"]
        if purpose == "browser_claim" and not origin_present:
            raise ApiError("origin_not_allowed")
        async with self._lock:
            self.rate_limit("challenges", self.timing.challenge_rate_limit, self.timing.pairing_rate_window_seconds)
            challenge_id = make_id("challenge")
            nonce = secrets.token_urlsafe(32)
            created = now_dt()
            expires = created.timestamp() + self.timing.challenge_ttl_seconds
            expires_iso = iso(created.fromtimestamp(expires, tz=created.tzinfo))
            self.store.execute(
                "INSERT INTO challenges(id, purpose, nonce, expires_at, used, created_at) VALUES(?,?,?,?,0,?)",
                (challenge_id, purpose, nonce, expires_iso, iso(created)),
            )
            self.audit("pairing.challenge", "ok")
            return {
                "protocolVersion": "1.0",
                "challengeId": challenge_id,
                "nonce": nonce,
                "purpose": purpose,
                "expiresAt": expires_iso,
            }

    def _get_valid_challenge(self, challenge_id: str, purpose: str) -> dict[str, Any] | None:
        ch = self.store.fetchone("SELECT * FROM challenges WHERE id=?", (challenge_id,))
        if not ch or ch["used"] or ch["purpose"] != purpose:
            return None
        if parse_iso(ch["expires_at"]) <= now_dt():
            return None
        return ch

    def _find_invitation_by_code(self, code: str) -> dict[str, Any] | None:
        return self.store.fetchone("SELECT * FROM invitations WHERE code_hash=?", (sha256_hex(code),))

    def _find_tv_session_by_code(self, code: str) -> dict[str, Any] | None:
        return self.store.fetchone("SELECT * FROM tv_pairing_sessions WHERE code_hash=?", (sha256_hex(code),))

    async def claim_pairing(self, body: dict[str, Any], origin_present: bool, session_token: str | None = None) -> tuple[int, dict[str, Any]]:
        kind = body["kind"]
        if kind == "browser" and not origin_present:
            raise ApiError("origin_not_allowed")
        async with self._lock:
            self.rate_limit("pairing_claim", self.timing.pairing_claim_rate, self.timing.pairing_rate_window_seconds)
            code = body["code"]
            challenge = self._get_valid_challenge(body["challengeId"], "tv_claim" if kind == "tv" else "browser_claim")
            now = now_dt()
            if kind == "tv":
                inv = self._find_invitation_by_code(code)
                if not inv:
                    self.audit("pairing.claim", "failed")
                    raise ApiError("pairing_failed")
                if inv["attempts"] >= self.timing.pairing_max_attempts:
                    self._audit_rate_limit()
                    raise ApiError("rate_limited", retry_after=max(1, int((parse_iso(inv["expires_at"]) - now).total_seconds())))
                self.store.execute("UPDATE invitations SET attempts=attempts+1 WHERE id=?", (inv["id"],))
                inv = self.store.fetchone("SELECT * FROM invitations WHERE id=?", (inv["id"],))
                if inv["status"] != "open" or parse_iso(inv["expires_at"]) <= now:
                    self.audit("pairing.claim", "expired")
                    raise ApiError("pairing_failed")
                existing = self.store.fetchone(
                    "SELECT id FROM claims WHERE kind='tv' AND invitation_id=? AND status IN ('pending_console_approval','approved')",
                    (inv["id"],),
                )
                if existing:
                    self.audit("pairing.claim", "rejected")
                    raise ApiError("pairing_conflict")
                if not challenge:
                    self.audit("pairing.claim", "failed")
                    raise ApiError("pairing_failed")
                transcript = pairing_transcript(challenge["id"], challenge["nonce"], challenge["purpose"], code)
                if not verify_es256(body["clientPublicKey"], body["proof"], transcript):
                    self.audit("pairing.claim", "failed")
                    raise ApiError("pairing_failed")
                # Consume challenge only after proof succeeds.
                self.store.execute("UPDATE challenges SET used=1 WHERE id=?", (challenge["id"],))
                claim_id = make_id("claim")
                poll_secret = secrets.token_urlsafe(32)
                verification = make_verification_number()
                thumbprint = public_jwk_thumbprint(body["clientPublicKey"])
                expires_at = inv["expires_at"]
                tv_info = body.get("tvInfo")
                self.store.execute(
                    """INSERT INTO claims(id, kind, invitation_id, pairing_session_id, room_id, room_name,
                       requested_role, public_jwk_json, thumbprint, verification_number, poll_secret_hash,
                       status, expires_at, created_at, tv_info_json)
                       VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                    (
                        claim_id, "tv", inv["id"], None, inv["room_id"], inv["room_name"], None,
                        canonical_json({k: body["clientPublicKey"][k] for k in ("kty", "crv", "x", "y")}),
                        thumbprint, verification, sha256_hex(poll_secret), "pending_console_approval",
                        expires_at, iso(now), canonical_json(tv_info) if tv_info else None,
                    ),
                )
                self.audit("pairing.claim", "ok")
                return 202, {
                    "protocolVersion": "1.0",
                    "claimId": claim_id,
                    "pollSecret": poll_secret,
                    "kind": "tv",
                    "status": "pending_console_approval",
                    "verificationNumber": verification,
                    "expiresAt": expires_at,
                }

            # Browser claim via TV physical pairing session.
            tv_sess = self._find_tv_session_by_code(code)
            if not tv_sess:
                self.audit("pairing.claim", "failed")
                raise ApiError("pairing_failed")
            if tv_sess["attempts"] >= self.timing.pairing_max_attempts:
                self._audit_rate_limit()
                raise ApiError("rate_limited", retry_after=max(1, int((parse_iso(tv_sess["expires_at"]) - now).total_seconds())))
            self.store.execute("UPDATE tv_pairing_sessions SET attempts=attempts+1 WHERE id=?", (tv_sess["id"],))
            tv_sess = self.store.fetchone("SELECT * FROM tv_pairing_sessions WHERE id=?", (tv_sess["id"],))
            if tv_sess["status"] != "open" or parse_iso(tv_sess["expires_at"]) <= now:
                self.audit("pairing.claim", "expired")
                raise ApiError("pairing_failed")
            existing = self.store.fetchone(
                "SELECT id FROM claims WHERE kind='browser' AND pairing_session_id=? AND status IN ('pending_physical_approval','approved')",
                (tv_sess["id"],),
            )
            if existing:
                self.audit("pairing.claim", "rejected")
                raise ApiError("pairing_conflict")
            if not challenge:
                self.audit("pairing.claim", "failed")
                raise ApiError("pairing_failed")
            transcript = pairing_transcript(challenge["id"], challenge["nonce"], challenge["purpose"], code)
            if not verify_es256(body["clientPublicKey"], body["proof"], transcript):
                self.audit("pairing.claim", "failed")
                raise ApiError("pairing_failed")
            self.store.execute("UPDATE challenges SET used=1 WHERE id=?", (challenge["id"],))
            claim_id = make_id("claim")
            poll_secret = secrets.token_urlsafe(32)
            thumbprint = public_jwk_thumbprint(body["clientPublicKey"])
            # Pairing a second room in the same browser is continuity-bound:
            # only a valid current session cookie at claim creation may later
            # add the approved grant to that same session (with rotation).
            bound_session_id: str | None = None
            if session_token:
                continuation = self._lookup_active_session_locked(session_token)
                if continuation is not None:
                    bound_session_id = continuation["session_id"]
            self.store.execute(
                """INSERT INTO claims(id, kind, invitation_id, pairing_session_id, browser_session_id,
                   room_id, room_name, requested_role, public_jwk_json, thumbprint, verification_number,
                   poll_secret_hash, status, expires_at, created_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (
                    claim_id, "browser", None, tv_sess["id"], bound_session_id,
                    tv_sess["room_id"], tv_sess["room_name"],
                    tv_sess["requested_role"], canonical_json({k: body["clientPublicKey"][k] for k in ("kty", "crv", "x", "y")}),
                    thumbprint, tv_sess["verification_number"], sha256_hex(poll_secret),
                    "pending_physical_approval", tv_sess["expires_at"], iso(now),
                ),
            )
            pending_claim = {
                "claimId": claim_id,
                "requestedRole": tv_sess["requested_role"],
                "room": {"id": tv_sess["room_id"], "name": tv_sess["room_name"]},
                "verificationNumber": tv_sess["verification_number"],
                "status": "pending_physical_approval",
                "expiresAt": tv_sess["expires_at"],
            }
            conn = self.connections.get(tv_sess["device_id"])
            if conn and conn.active and conn.instance_id:
                await self._send_ws(conn, {
                    "type": "pairing.pending",
                    "protocolVersion": "1.0",
                    "pairingSessionId": tv_sess["id"],
                    "claim": pending_claim,
                })
            self.audit("pairing.claim", "ok")
            return 202, {
                "protocolVersion": "1.0",
                "claimId": claim_id,
                "pollSecret": poll_secret,
                "kind": "browser",
                "status": "pending_physical_approval",
                "verificationNumber": tv_sess["verification_number"],
                "expiresAt": tv_sess["expires_at"],
            }

    def _pending_claim_response(self, claim: dict[str, Any], status: str) -> dict[str, Any]:
        return {
            "protocolVersion": "1.0",
            "claimId": claim["id"],
            "kind": claim["kind"],
            "status": status,
            "verificationNumber": claim["verification_number"],
            "expiresAt": claim["expires_at"],
        }

    async def claim_status(self, claim_id: str, poll_secret: str, origin_present: bool, session_token: str | None = None) -> tuple[dict[str, Any], dict[str, str]]:
        async with self._lock:
            self.rate_limit("pairing_status", self.timing.pairing_claim_rate * 4, self.timing.pairing_rate_window_seconds)
            claim = self.store.fetchone("SELECT * FROM claims WHERE id=?", (claim_id,))
            if not claim:
                raise ApiError("not_found")
            if claim["kind"] == "browser" and not origin_present:
                raise ApiError("origin_not_allowed")
            if not constant_time_equal(sha256_hex(poll_secret), claim["poll_secret_hash"]):
                self.audit("pairing.claim", "denied")
                raise ApiError("pairing_failed")
            now = now_dt()
            status = claim["status"]
            if status in ("pending_console_approval", "pending_physical_approval"):
                if parse_iso(claim["expires_at"]) <= now:
                    self.store.execute("UPDATE claims SET status='expired' WHERE id=?", (claim_id,))
                    return {
                        "protocolVersion": "1.0", "claimId": claim_id,
                        "kind": claim["kind"], "status": "expired",
                    }, {}
                return self._pending_claim_response(claim, status), {}
            if status == "expired":
                return {"protocolVersion": "1.0", "claimId": claim_id, "kind": claim["kind"], "status": "expired"}, {}
            if status == "rejected":
                return {
                    "protocolVersion": "1.0", "claimId": claim_id, "kind": claim["kind"],
                    "status": "rejected", "reason": claim["status_reason"] or (
                        "console_rejected" if claim["kind"] == "tv" else "tv_rejected"
                    ),
                }, {}
            if status == "consumed" or claim["delivered"]:
                return {"protocolVersion": "1.0", "claimId": claim_id, "kind": claim["kind"], "status": "consumed"}, {}
            if status == "approved":
                if claim["kind"] == "tv":
                    cur = self.store.execute("UPDATE claims SET delivered=1 WHERE id=? AND delivered=0", (claim_id,))
                    if cur.rowcount != 1:
                        return {"protocolVersion": "1.0", "claimId": claim_id, "kind": "tv", "status": "consumed"}, {}
                    enrollment = json.loads(claim["enrollment_json"])
                    return {
                        "protocolVersion": "1.0", "claimId": claim_id, "kind": "tv",
                        "status": "approved", "enrollment": enrollment,
                    }, {}
                grant = self.store.fetchone("SELECT * FROM grants WHERE grant_id=?", (claim["grant_id"],))
                if not grant or grant["status"] != "active":
                    return {"protocolVersion": "1.0", "claimId": claim_id, "kind": "browser", "status": "consumed"}, {}
                bound_session_id = claim.get("browser_session_id")
                continuation: dict[str, Any] | None = None
                if bound_session_id:
                    # A claim created while authenticated may only be delivered
                    # back to that same active session; any missing/invalid or
                    # different session fails closed without merging.
                    if not session_token:
                        raise ApiError("session_expired")
                    candidate = self._lookup_active_session_locked(session_token)
                    if candidate is None:
                        raise ApiError("session_expired")
                    if candidate["session_id"] != bound_session_id:
                        raise ApiError("forbidden")
                    continuation = candidate
                    # Enforce one active grant per device per session so roles
                    # for a room can never be mixed in one browser session.
                    duplicate = self.store.fetchone(
                        """SELECT 1 AS x FROM session_grants sg
                           JOIN grants g ON g.grant_id=sg.grant_id
                           WHERE sg.session_id=? AND g.device_id=? AND g.status='active'
                           AND (g.expires_at IS NULL OR g.expires_at > ?) LIMIT 1""",
                        (bound_session_id, grant["device_id"], iso(now)),
                    )
                    if duplicate:
                        raise ApiError("pairing_conflict")
                else:
                    # An unauthenticated pairing claim never merges into an
                    # existing authenticated session.
                    if session_token:
                        existing = self._lookup_active_session_locked(session_token)
                        if existing is not None:
                            raise ApiError("pairing_conflict")
                token = secrets.token_urlsafe(32)
                csrf = secrets.token_urlsafe(32)
                token_hash = sha256_hex(token)
                idle_seconds, absolute_seconds, remember = self._session_limits(
                    bound_session_id, grant["role"]
                )
                if continuation is not None:
                    old_hash = continuation["token_hash"]
                    created_at = continuation["created_at"]
                    last_activity = iso(now)
                    if absolute_seconds is None:
                        idle_iso = absolute_expires_at = NO_EXPIRY
                    else:
                        # Rotation never extends a finite deadline.
                        deadline = min(parse_iso(continuation["absolute_expires_at"]),
                                       now + timedelta(seconds=absolute_seconds))
                        absolute_expires_at = iso(deadline)
                        idle_iso = iso(min(deadline, now + timedelta(seconds=idle_seconds)))
                    with self.store.transaction():
                        cur = self.store.execute(
                            "UPDATE claims SET delivered=1 WHERE id=? AND delivered=0", (claim_id,)
                        )
                        if cur.rowcount != 1:
                            return {"protocolVersion": "1.0", "claimId": claim_id, "kind": "browser", "status": "consumed"}, {}
                        self.store.execute(
                            "INSERT INTO session_grants(session_id, grant_id) VALUES(?,?)",
                            (bound_session_id, grant["grant_id"]),
                        )
                        self.store.execute(
                            """UPDATE sessions SET token_hash=?, csrf_token=?, last_activity_at=?, idle_expires_at=?, absolute_expires_at=?
                               WHERE token_hash=?""",
                            (token_hash, csrf, last_activity, idle_iso, absolute_expires_at, old_hash),
                        )
                        self._rotate_guest_receipt_token(old_hash, token_hash)
                        self._drop_screenshots_for_tokens({old_hash})
                    self.audit("session.create", "ok")
                else:
                    created = now_dt()
                    if absolute_seconds is None:
                        idle_iso = abs_iso = NO_EXPIRY
                    else:
                        idle_iso = iso(created + timedelta(seconds=min(idle_seconds, absolute_seconds)))
                        abs_iso = iso(created + timedelta(seconds=absolute_seconds))
                    session_id = make_id("sess")
                    with self.store.transaction():
                        cur = self.store.execute(
                            "UPDATE claims SET delivered=1 WHERE id=? AND delivered=0", (claim_id,)
                        )
                        if cur.rowcount != 1:
                            return {"protocolVersion": "1.0", "claimId": claim_id, "kind": "browser", "status": "consumed"}, {}
                        self.store.execute(
                            """INSERT INTO sessions(token_hash, session_id, grant_id, csrf_token,
                               created_at, last_activity_at, idle_expires_at, absolute_expires_at)
                               VALUES(?,?,?,?,?,?,?,?)""",
                            (token_hash, session_id, grant["grant_id"], csrf,
                             iso(created), iso(created), idle_iso, abs_iso),
                        )
                        self.store.execute(
                            "INSERT INTO session_grants(session_id, grant_id) VALUES(?,?)",
                            (session_id, grant["grant_id"]),
                        )
                    self.audit("session.create", "ok")
                cookie = f"__Host-masach_session={token}; Secure; HttpOnly; SameSite=Strict; Path=/"
                if remember:
                    deadline = absolute_expires_at if continuation is not None else abs_iso
                    cookie += (self.owner_cookie_lifetime if deadline == NO_EXPIRY else
                               f"; Max-Age={max(0, int((parse_iso(deadline) - now).total_seconds()))}")
                body = {
                    "protocolVersion": "1.0",
                    "claimId": claim_id,
                    "kind": "browser",
                    "status": "approved",
                    "grant": self._grant_summary(grant),
                }
                return body, {"Set-Cookie": cookie}
            # Unknown internal state -> fail closed.
            return {"protocolVersion": "1.0", "claimId": claim_id, "kind": claim["kind"], "status": "consumed"}, {}

    # ------------------------------------------------------------------
    # Console methods
    # ------------------------------------------------------------------
    async def console_create_invitation(self, body: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            self.rate_limit("console_invitations", self.timing.invitation_rate_limit, self.timing.pairing_rate_window_seconds)
            # Ensure code unique among open invitations.
            for _ in range(20):
                code = make_pairing_code()
                if not self.store.fetchone("SELECT 1 AS x FROM invitations WHERE code_hash=?", (sha256_hex(code),)):
                    break
            else:
                raise ApiError("internal_error", status=500)
            inv_id = make_id("inv")
            room_id = make_id("room")
            created = now_dt()
            expires = created.fromtimestamp(created.timestamp() + self.timing.pairing_ttl_seconds, tz=created.tzinfo)
            self.store.execute(
                "INSERT INTO invitations(id, room_id, room_name, code_hash, expires_at, attempts, status, created_at) VALUES(?,?,?,?,?,0,'open',?)",
                (inv_id, room_id, body["roomName"], sha256_hex(code), iso(expires), iso(created)),
            )
            self.audit("pairing.challenge", "ok")
            return {
                "protocolVersion": "1.0",
                "invitationId": inv_id,
                "roomName": body["roomName"],
                "code": code,
                "expiresAt": iso(expires),
                "maxAttempts": 5,
                "status": "open",
            }

    async def console_list_claims(self) -> dict[str, Any]:
        async with self._lock:
            now_s = now_iso()
            rows = self.store.fetchall(
                "SELECT * FROM claims WHERE kind='tv' AND status='pending_console_approval' AND expires_at > ? ORDER BY created_at LIMIT 64",
                (now_s,),
            )
            claims = []
            for c in rows:
                claims.append({
                    "claimId": c["id"],
                    "invitationId": c["invitation_id"],
                    "roomName": c["room_name"],
                    "verificationNumber": c["verification_number"],
                    "publicKeyThumbprintSha256": c["thumbprint"],
                    "status": "pending_console_approval",
                    "expiresAt": c["expires_at"],
                })
            return {"protocolVersion": "1.0", "claims": claims}

    def _create_room_profile(self, room_id: str, room_name: str, created_at: str) -> None:
        profile = {
            "schemaVersion": 1,
            "selectionMode": "all",
            "order": [],
            "hidden": [],
            "wallpaperId": "default",
            "motionEnabled": False,
            "nickname": "",
            "roomName": room_name,
        }
        self.store.execute("INSERT INTO rooms(id, name, created_at) VALUES(?,?,?)", (room_id, room_name, created_at))
        self.store.execute(
            """INSERT INTO profiles(room_id, revision, selection_mode, ord_json, hidden_json, wallpaper_id,
               motion_enabled, nickname, room_name, updated_at) VALUES(?,0,?,?,?,?,0,'',?,?)""",
            (room_id, "all", "[]", "[]", "default", room_name, created_at),
        )
        self.store.execute(
            "INSERT INTO profile_history(room_id, revision, snapshot_json) VALUES(?,0,?)",
            (room_id, canonical_json(profile)),
        )

    async def console_decide_claim(self, claim_id: str, body: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            claim = self.store.fetchone("SELECT * FROM claims WHERE id=?", (claim_id,))
            if not claim or claim["kind"] != "tv":
                raise ApiError("not_found")
            if not constant_time_equal(body["verificationNumber"], claim["verification_number"]):
                self.audit("pairing.console_decision", "rejected")
                raise ApiError("invalid_request")
            now = now_dt()
            if claim["status"] != "pending_console_approval" or parse_iso(claim["expires_at"]) <= now:
                if claim["status"] == "pending_console_approval":
                    self.store.execute("UPDATE claims SET status='expired' WHERE id=?", (claim_id,))
                raise ApiError("pairing_conflict")
            inv = self.store.fetchone("SELECT * FROM invitations WHERE id=?", (claim["invitation_id"],))
            if not inv or inv["status"] != "open" or parse_iso(inv["expires_at"]) <= now:
                self.store.execute("UPDATE claims SET status='expired' WHERE id=?", (claim_id,))
                raise ApiError("pairing_conflict")
            decided_at = iso(now)
            if body["decision"] == "reject":
                self.store.execute(
                    "UPDATE invitations SET status='rejected' WHERE id=? AND status='open'", (inv["id"],)
                )
                self.store.execute(
                    "UPDATE claims SET status='rejected', status_reason='console_rejected', decided_at=? WHERE id=?",
                    (decided_at, claim_id),
                )
                self.audit("pairing.console_decision", "ok")
                return {
                    "protocolVersion": "1.0", "claimId": claim_id, "status": "rejected",
                    "decidedAt": decided_at, "grantId": None,
                }
            # Approve atomically: consume invitation exactly once.
            cur = self.store.execute(
                "UPDATE invitations SET status='consumed' WHERE id=? AND status='open'", (inv["id"],)
            )
            if cur.rowcount != 1:
                raise ApiError("pairing_conflict")
            cur = self.store.execute(
                "UPDATE claims SET status='approved', decided_at=? WHERE id=? AND status='pending_console_approval'",
                (decided_at, claim_id),
            )
            if cur.rowcount != 1:
                raise ApiError("pairing_conflict")
            device_id = make_id("dev")
            jwk = json.loads(claim["public_jwk_json"])
            issued = issue_client_certificate(
                self.client_ca_cert_pem, self.client_ca_key_pem, device_id, jwk,
                validity_seconds=int(self.timing.cert_validity_seconds),
            )
            self._create_room_profile(inv["room_id"], inv["room_name"], decided_at)
            tv_info_json = claim.get("tv_info_json")
            name = inv["room_name"]
            self.store.execute(
                """INSERT INTO devices(id, room_id, name, cert_fingerprint, cert_serial, cert_not_before,
                   cert_not_after, public_jwk_json, created_at) VALUES(?,?,?,?,?,?,?,?,?)""",
                (
                    device_id, inv["room_id"], name, issued["certificateFingerprintSha256"],
                    issued["serialHex"], issued["notBefore"], issued["notAfter"], canonical_json(jwk), decided_at,
                ),
            )
            if tv_info_json:
                # TV version info is supplied later via hello; keep no stale copy here.
                pass
            enrollment = {
                "deviceId": device_id,
                "roomId": inv["room_id"],
                "roomName": inv["room_name"],
                "certificateChainPem": issued["certificateChainPem"],
                "certificateFingerprintSha256": issued["certificateFingerprintSha256"],
                "notBefore": issued["notBefore"],
                "notAfter": issued["notAfter"],
            }
            self.store.execute(
                "UPDATE claims SET enrollment_json=? WHERE id=?", (canonical_json(enrollment), claim_id)
            )
            self.audit("pairing.console_decision", "ok")
            return {
                "protocolVersion": "1.0", "claimId": claim_id, "status": "approved",
                "decidedAt": decided_at, "grantId": None,
            }

    async def console_revoke_device(self, device_id: str) -> dict[str, Any]:
        async with self._lock:
            device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device_id,))
            if not device:
                raise ApiError("not_found")
            now_s = now_iso()
            revoked_at = device["revoked_at"]
            if not revoked_at:
                revoked_at = now_s
                self.store.execute(
                    "UPDATE devices SET revoked_at=?, revoked_reason='console_revoked' WHERE id=? AND revoked_at IS NULL",
                    (revoked_at, device_id),
                )
                self.transfers.revoke_device(device_id)
                # Revoke every grant/session for the device.
                for g in self.store.fetchall("SELECT grant_id FROM grants WHERE device_id=? AND status='active'", (device_id,)):
                    self._revoke_grant_row(g["grant_id"], now_s, time.monotonic())
                self._cancel_pending_profiles_for_device(device_id)
                conn = self.connections.pop(device_id, None)
                if conn is not None:
                    await self._notify_revoke(conn, "console_revoked", revoked_at)
                    await self._disconnect_connection(conn, close_code=4403, mark_offline=True)
                self.audit("device.revoke", "ok")
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "status": "revoked",
                "revokedAt": revoked_at,
            }

    # ------------------------------------------------------------------
    # TV mTLS methods
    # ------------------------------------------------------------------
    def authenticate_tv(self, cert_der_hex: str | None, *, allow_recovery: bool = False) -> dict[str, Any]:
        if not cert_der_hex:
            raise ApiError("unauthenticated")
        device = self.store.fetchone("SELECT * FROM devices WHERE cert_fingerprint=?", (cert_der_hex,))
        if device:
            if device["revoked_at"]:
                raise ApiError("forbidden")
            if parse_iso(device["cert_not_after"]) <= now_dt():
                raise ApiError("session_expired")
            result = dict(device)
            result["_auth_fingerprint"] = cert_der_hex
            result["_auth_recovery"] = False
            return result
        if allow_recovery:
            rec = self.store.fetchone(
                "SELECT * FROM recovery_certs WHERE fingerprint=?", (cert_der_hex,)
            )
            if rec:
                device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (rec["device_id"],))
                if not device:
                    raise ApiError("unauthenticated")
                if device["revoked_at"]:
                    raise ApiError("forbidden")
                now = now_dt()
                if now > parse_iso(rec["recovery_until"]) or now > parse_iso(rec["old_cert_not_after"]):
                    raise ApiError("session_expired")
                result = dict(device)
                result["_auth_fingerprint"] = cert_der_hex
                result["_auth_recovery"] = True
                return result
        raise ApiError("unauthenticated")

    async def tv_create_pairing_session(self, device: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            self.rate_limit(
                f"tv_pairing_session:{device['id']}",
                self.timing.pairing_session_rate_limit,
                self.timing.pairing_rate_window_seconds,
            )
            for _ in range(20):
                code = make_pairing_code()
                if not self.store.fetchone("SELECT 1 AS x FROM tv_pairing_sessions WHERE code_hash=?", (sha256_hex(code),)):
                    break
            else:
                raise ApiError("internal_error", status=500)
            sess_id = make_id("pairing")
            room = self.store.fetchone("SELECT name FROM rooms WHERE id=?", (device["room_id"],))
            room_name = room["name"] if room else device["name"]
            created = now_dt()
            expires = created.fromtimestamp(created.timestamp() + self.timing.pairing_ttl_seconds, tz=created.tzinfo)
            verification = make_verification_number()
            self.store.execute(
                """INSERT INTO tv_pairing_sessions(id, device_id, room_id, room_name, requested_role,
                   code_hash, verification_number, expires_at, attempts, status, created_at)
                   VALUES(?,?,?,?,?,?,?,?,0,'open',?)""",
                (
                    sess_id, device["id"], device["room_id"], room_name, body["requestedRole"],
                    sha256_hex(code), verification, iso(expires), iso(created),
                ),
            )
            self.audit("pairing.challenge", "ok")
            return {
                "protocolVersion": "1.0",
                "pairingSessionId": sess_id,
                "room": {"id": device["room_id"], "name": room_name},
                "requestedRole": body["requestedRole"],
                "code": code,
                "verificationNumber": verification,
                "fixedUrl": f"{self.config.public_origin}/pair",
                "expiresAt": iso(expires),
                "maxAttempts": 5,
            }

    async def tv_get_pairing_session(self, device: dict[str, Any], session_id: str) -> dict[str, Any]:
        async with self._lock:
            sess = self.store.fetchone("SELECT * FROM tv_pairing_sessions WHERE id=?", (session_id,))
            if not sess or sess["device_id"] != device["id"] or sess["room_id"] != device["room_id"]:
                raise ApiError("not_found")
            now = now_dt()
            status = sess["status"]
            if status == "open" and parse_iso(sess["expires_at"]) <= now:
                self.store.execute("UPDATE tv_pairing_sessions SET status='expired' WHERE id=?", (session_id,))
                status = "expired"
            claims_rows = self.store.fetchall(
                "SELECT * FROM claims WHERE kind='browser' AND pairing_session_id=? AND status='pending_physical_approval' AND expires_at > ? ORDER BY created_at LIMIT 16",
                (session_id, iso(now)),
            )
            claims = []
            for c in claims_rows:
                claims.append({
                    "claimId": c["id"],
                    "requestedRole": c["requested_role"],
                    "room": {"id": c["room_id"], "name": c["room_name"]},
                    "verificationNumber": c["verification_number"],
                    "status": "pending_physical_approval",
                    "expiresAt": c["expires_at"],
                })
            return {
                "protocolVersion": "1.0",
                "pairingSessionId": session_id,
                "status": status,
                "expiresAt": sess["expires_at"],
                "claims": claims,
            }

    async def tv_decide_pairing_claim(self, device: dict[str, Any], claim_id: str, body: dict[str, Any]) -> dict[str, Any]:
        if body.get("physicalRemoteConfirmed") is not True or body.get("approvalChannel") != "physical_remote_local_modal":
            self.audit("pairing.tv_decision", "denied")
            raise ApiError("invalid_request")
        async with self._lock:
            claim = self.store.fetchone("SELECT * FROM claims WHERE id=?", (claim_id,))
            if not claim or claim["kind"] != "browser":
                raise ApiError("not_found")
            tv_sess = self.store.fetchone("SELECT * FROM tv_pairing_sessions WHERE id=?", (claim["pairing_session_id"],))
            if not tv_sess or tv_sess["device_id"] != device["id"] or tv_sess["room_id"] != device["room_id"]:
                raise ApiError("not_found")
            if not constant_time_equal(body["verificationNumber"], claim["verification_number"]):
                self.audit("pairing.tv_decision", "rejected")
                raise ApiError("invalid_request")
            now = now_dt()
            if claim["status"] != "pending_physical_approval" or parse_iso(claim["expires_at"]) <= now:
                if claim["status"] == "pending_physical_approval":
                    self.store.execute("UPDATE claims SET status='expired' WHERE id=?", (claim_id,))
                raise ApiError("pairing_conflict")
            if tv_sess["status"] != "open" or parse_iso(tv_sess["expires_at"]) <= now:
                self.store.execute("UPDATE claims SET status='expired' WHERE id=?", (claim_id,))
                raise ApiError("pairing_conflict")
            decided_at = iso(now)
            if body["decision"] == "reject":
                self.store.execute("UPDATE tv_pairing_sessions SET status='cancelled' WHERE id=?", (tv_sess["id"],))
                self.store.execute(
                    "UPDATE claims SET status='rejected', status_reason='tv_rejected', decided_at=? WHERE id=?",
                    (decided_at, claim_id),
                )
                self.audit("pairing.tv_decision", "ok")
                return {
                    "protocolVersion": "1.0", "claimId": claim_id, "status": "rejected",
                    "decidedAt": decided_at, "grantId": None,
                }
            cur = self.store.execute(
                "UPDATE tv_pairing_sessions SET status='consumed' WHERE id=? AND status='open'", (tv_sess["id"],)
            )
            if cur.rowcount != 1:
                raise ApiError("pairing_conflict")
            cur = self.store.execute(
                "UPDATE claims SET status='approved', decided_at=? WHERE id=? AND status='pending_physical_approval'",
                (decided_at, claim_id),
            )
            if cur.rowcount != 1:
                raise ApiError("pairing_conflict")
            role = tv_sess["requested_role"]
            permissions = self._role_permissions(role)
            if role == "guest_share":
                scope = {"kind": "single_link_item", "remainingItems": 1, "requiresTvApprovalPerItem": True}
                expires_at = iso(now.fromtimestamp(now.timestamp() + 3600, tz=now.tzinfo))
            else:
                scope = {"kind": "room"}
                expires_at = None
            grant_id = make_id("grant")
            self.store.execute(
                """INSERT INTO grants(grant_id, device_id, room_id, role, permissions_json, scope_json,
                   status, created_at, expires_at, revoked_at) VALUES(?,?,?,?,?,?,'active',?,?,NULL)""",
                (
                    grant_id, device["id"], tv_sess["room_id"], role,
                    canonical_json(permissions), canonical_json(scope), decided_at, expires_at,
                ),
            )
            self.store.execute("UPDATE claims SET grant_id=? WHERE id=?", (grant_id, claim_id))
            self.audit("pairing.tv_decision", "ok")
            return {
                "protocolVersion": "1.0", "claimId": claim_id, "status": "approved",
                "decidedAt": decided_at, "grantId": grant_id,
            }

    async def tv_create_renewal_challenge(self, device: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
        if body.get("purpose") != "tv_renewal":
            self.audit("pairing.challenge", "rejected")
            raise ApiError("invalid_request")
        async with self._lock:
            self.rate_limit(
                f"renewal_challenge:{device['id']}",
                self.timing.pairing_session_rate_limit,
                self.timing.pairing_rate_window_seconds,
            )
            challenge_id = make_id("challenge")
            nonce = secrets.token_urlsafe(32)
            created = now_dt()
            expires = created.fromtimestamp(created.timestamp() + self.timing.challenge_ttl_seconds, tz=created.tzinfo)
            expires_iso = iso(expires)
            auth_fp = str(device.get("_auth_fingerprint") or device["cert_fingerprint"])
            self.store.execute(
                """INSERT INTO challenges(id, purpose, nonce, expires_at, used, created_at,
                   device_id, room_id, auth_fingerprint) VALUES(?,?,?,?,0,?,?,?,?)""",
                (challenge_id, "tv_renewal", nonce, expires_iso, iso(created), device["id"], device["room_id"], auth_fp),
            )
            self.audit("pairing.challenge", "ok")
            return {
                "protocolVersion": "1.0",
                "challengeId": challenge_id,
                "nonce": nonce,
                "purpose": "tv_renewal",
                "deviceId": device["id"],
                "roomId": device["room_id"],
                "authCertificateFingerprintSha256": auth_fp,
                "expiresAt": expires_iso,
            }

    async def tv_renew_certificate(self, device: dict[str, Any], body: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            now = now_dt()
            ch = self.store.fetchone("SELECT * FROM challenges WHERE id=?", (body["challengeId"],))
            auth_fp = str(device.get("_auth_fingerprint") or device["cert_fingerprint"])
            valid_challenge = (
                ch is not None
                and ch["used"] == 0
                and ch["purpose"] == "tv_renewal"
                and parse_iso(ch["expires_at"]) > now
                and ch["device_id"] == device["id"]
                and ch["room_id"] == device["room_id"]
                and constant_time_equal(ch["auth_fingerprint"], auth_fp)
            )
            if not valid_challenge:
                self.audit("pairing.certificate_renew", "failed")
                raise ApiError("pairing_failed")
            new_thumb = public_jwk_thumbprint(body["clientPublicKey"])
            transcript = renewal_transcript(
                ch["id"], ch["nonce"], ch["purpose"], device["id"], device["room_id"], auth_fp, new_thumb
            )
            if not verify_es256(body["clientPublicKey"], body["proof"], transcript):
                self.audit("pairing.certificate_renew", "failed")
                raise ApiError("pairing_failed")
            old = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device["id"],))
            if not old or old["revoked_at"]:
                raise ApiError("forbidden")
            issued = issue_client_certificate(
                self.client_ca_cert_pem, self.client_ca_key_pem, device["id"], body["clientPublicKey"],
                validity_seconds=int(self.timing.cert_validity_seconds),
            )
            now_s = iso(now)
            old_not_after = old["cert_not_after"]
            grace_until = now.fromtimestamp(
                min(
                    now.timestamp() + self.timing.recovery_grace_seconds,
                    parse_iso(old_not_after).timestamp(),
                ),
                tz=now.tzinfo,
            )
            with self.store.transaction():
                cur = self.store.execute(
                    "UPDATE challenges SET used=1 WHERE id=? AND used=0 AND purpose='tv_renewal'",
                    (ch["id"],),
                )
                if cur.rowcount != 1:
                    self.audit("pairing.certificate_renew", "failed")
                    raise ApiError("pairing_failed")
                self.store.execute(
                    """INSERT OR REPLACE INTO recovery_certs(fingerprint, device_id, room_id,
                       old_cert_not_after, recovery_until, created_at) VALUES(?,?,?,?,?,?)""",
                    (
                        old["cert_fingerprint"], device["id"], device["room_id"],
                        old_not_after, iso(grace_until), now_s,
                    ),
                )
                self.store.execute(
                    """UPDATE devices SET cert_fingerprint=?, cert_serial=?, cert_not_before=?, cert_not_after=?,
                       public_jwk_json=? WHERE id=?""",
                    (
                        issued["certificateFingerprintSha256"], issued["serialHex"], issued["notBefore"],
                        issued["notAfter"], canonical_json({k: body["clientPublicKey"][k] for k in ("kty", "crv", "x", "y")}),
                        device["id"],
                    ),
                )
            room = self.store.fetchone("SELECT name FROM rooms WHERE id=?", (device["room_id"],))
            room_name = room["name"] if room else device["name"]
            self.audit("pairing.certificate_renew", "ok")
            return {
                "protocolVersion": "1.0",
                "renewedAt": now_s,
                "enrollment": {
                    "deviceId": device["id"],
                    "roomId": device["room_id"],
                    "roomName": room_name,
                    "certificateChainPem": issued["certificateChainPem"],
                    "certificateFingerprintSha256": issued["certificateFingerprintSha256"],
                    "notBefore": issued["notBefore"],
                    "notAfter": issued["notAfter"],
                },
            }

    # ------------------------------------------------------------------
    # Sessions / grants / devices
    # ------------------------------------------------------------------
    owner_cookie_lifetime = "; Expires=Fri, 31 Dec 9999 23:59:59 GMT"

    def refresh_owner_cookie(self, ctx: dict[str, Any], token: str) -> dict[str, str]:
        # Browsers can cap cookie storage. Refresh on opening the remote.
        if (self.timing.owner_session_days == -1 and
                ctx["session"]["absolute_expires_at"] == NO_EXPIRY and
                {g["role"] for g in ctx["grants"]} == {"room_owner"}):
            return {"Set-Cookie": f"__Host-masach_session={token}; Secure; HttpOnly; SameSite=Strict; Path=/{self.owner_cookie_lifetime}"}
        return {}

    def _session_limits(self, session_id: str | None, new_role: str | None = None) -> tuple[float, float | None, bool]:
        days = self.timing.owner_session_days
        if days:
            roles = {g["role"] for g in self._mapped_grants(session_id)} if session_id else set()
            if new_role:
                roles.add(new_role)
            if roles == {"room_owner"}:
                if days == -1:
                    return 0, None, True
                return days * 86400, (30 if days == 7 else 7) * 86400, True
        return self.timing.session_idle_seconds, self.timing.session_absolute_seconds, False

    def _touch_session(self, sess: dict[str, Any], now: Any) -> dict[str, Any]:
        last = iso(now)
        idle, absolute, _ = self._session_limits(sess["session_id"])
        deadline = parse_iso(sess["absolute_expires_at"])
        idle_s = iso(deadline if absolute is None else min(deadline, now + timedelta(seconds=idle)))
        self.store.execute(
            "UPDATE sessions SET last_activity_at=?, idle_expires_at=? WHERE token_hash=?",
            (last, idle_s, sess["token_hash"]),
        )
        sess = dict(sess)
        sess["last_activity_at"] = last
        sess["idle_expires_at"] = idle_s
        return sess

    def _mapped_grants(self, session_id: str) -> list[dict[str, Any]]:
        return self.store.fetchall(
            """SELECT g.* FROM session_grants sg
               JOIN grants g ON g.grant_id=sg.grant_id
               WHERE sg.session_id=?
               ORDER BY g.created_at, g.grant_id""",
            (session_id,),
        )

    def _lookup_active_session_locked(self, token: str) -> dict[str, Any] | None:
        """Read-only validity lookup used for pairing continuity binding/poll."""
        token_hash = sha256_hex(token)
        sess = self.store.fetchone("SELECT * FROM sessions WHERE token_hash=?", (token_hash,))
        if not sess:
            return None
        now = now_dt()
        if parse_iso(sess["idle_expires_at"]) <= now or parse_iso(sess["absolute_expires_at"]) <= now:
            return None
        active = [
            g for g in self._mapped_grants(sess["session_id"])
            if g["status"] == "active" and (
                not g["expires_at"] or parse_iso(g["expires_at"]) > now
            )
        ]
        if not active:
            return None
        return sess

    def _reconcile_session_grants_locked(
        self, sess: dict[str, Any], now: Any, now_mono: float
    ) -> list[dict[str, Any]]:
        active: list[dict[str, Any]] = []
        for g in self._mapped_grants(sess["session_id"]):
            if g["status"] == "active" and (
                not g["expires_at"] or parse_iso(g["expires_at"]) > now
            ):
                active.append(g)
                continue
            self.store.execute(
                "DELETE FROM session_grants WHERE session_id=? AND grant_id=?",
                (sess["session_id"], g["grant_id"]),
            )
            if g["status"] == "active":
                self._revoke_grant_row(g["grant_id"], iso(now), now_mono)
        return active

    async def authenticate_session(self, token: str) -> dict[str, Any]:
        async with self._lock:
            token_hash = sha256_hex(token)
            sess = self.store.fetchone("SELECT * FROM sessions WHERE token_hash=?", (token_hash,))
            if not sess:
                self.audit("session.reject", "denied")
                raise ApiError("session_expired")
            now = now_dt()
            if parse_iso(sess["idle_expires_at"]) <= now or parse_iso(sess["absolute_expires_at"]) <= now:
                self._expire_session_row(sess, iso(now), time.monotonic())
                self.audit("session.reject", "expired")
                raise ApiError("session_expired")
            active = self._reconcile_session_grants_locked(sess, now, time.monotonic())
            if not active:
                self.store.execute("DELETE FROM sessions WHERE token_hash=?", (token_hash,))
                self.audit("session.reject", "expired")
                raise ApiError("session_expired")
            sess = self._touch_session(sess, now)
            return {
                "session": sess,
                "token_hash": token_hash,
                "grant": active[0],
                "grants": active,
            }

    def _active_grants_for_session(self, ctx: dict[str, Any]) -> list[dict[str, Any]]:
        sess = ctx["session"]
        now = now_dt()
        return [
            g for g in self._mapped_grants(sess["session_id"])
            if g["status"] == "active" and (
                not g["expires_at"] or parse_iso(g["expires_at"]) > now
            )
        ]

    def _grant_summary(self, grant: dict[str, Any]) -> dict[str, Any]:
        room = self.store.fetchone("SELECT name FROM rooms WHERE id=?", (grant["room_id"],))
        return {
            "grantId": grant["grant_id"],
            "deviceId": grant["device_id"],
            "room": {"id": grant["room_id"], "name": room["name"] if room else ""},
            "role": grant["role"],
            "permissions": json.loads(grant["permissions_json"]),
            "scope": json.loads(grant["scope_json"]),
            "status": grant["status"],
            "createdAt": grant["created_at"],
            "expiresAt": grant["expires_at"],
            "revokedAt": grant["revoked_at"],
        }

    async def logout_session(self, ctx: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            token_hash = ctx["token_hash"]
            sess = self.store.fetchone(
                "SELECT token_hash, session_id FROM sessions WHERE token_hash=?", (token_hash,)
            )
            if not sess:
                self.audit("session.reject", "denied")
                raise ApiError("session_expired")
            # End only the presented browser session.  Grants, devices and
            # other sessions stay intact: sign-out is not grant revocation.
            self.store.execute("DELETE FROM session_grants WHERE session_id=?", (sess["session_id"],))
            self._drop_guest_receipts_for_tokens({token_hash})
            self._drop_screenshots_for_tokens({token_hash})
            self.store.execute("DELETE FROM sessions WHERE token_hash=?", (token_hash,))
            self.transfers.revoke_session(sess["session_id"])
            self.audit("session.logout", "ok")
            return {"protocolVersion": "1.0", "status": "logged_out"}

    async def get_session(self, ctx: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            sess = ctx["session"]
            grants = [self._grant_summary(g) for g in self._active_grants_for_session(ctx)]
            if not grants:
                raise ApiError("session_expired")
            return {
                "protocolVersion": "1.0",
                "session": {
                    "createdAt": sess["created_at"],
                    "lastActivityAt": sess["last_activity_at"],
                    "idleExpiresAt": sess["idle_expires_at"],
                    "absoluteExpiresAt": sess["absolute_expires_at"],
                    "renewalRequiresLocalApproval": True,
                },
                "csrfToken": sess["csrf_token"],
                "grants": grants,
            }

    def _room_profile(self, room_id: str) -> dict[str, Any]:
        row = self.store.fetchone("SELECT * FROM profiles WHERE room_id=?", (room_id,))
        if not row:
            raise ApiError("internal_error", status=500)
        return {
            "room_id": row["room_id"],
            "revision": row["revision"],
            "selectionMode": row["selection_mode"],
            "order": json.loads(row["ord_json"]),
            "hidden": json.loads(row["hidden_json"]),
            "wallpaperId": row["wallpaper_id"],
            "motionEnabled": bool(row["motion_enabled"]),
            "nickname": row["nickname"],
            "roomName": row["room_name"],
            "updatedAt": row["updated_at"],
        }

    def _profile_etag(self, revision: int, view: str) -> str:
        return f'"masach-profile-v1:{revision}:{view}"'

    def _profile_owner_doc(self, profile: dict[str, Any]) -> dict[str, Any]:
        rev = profile["revision"]
        return {
            "schemaVersion": 1,
            "view": "owner",
            "revision": rev,
            "etag": self._profile_etag(rev, "owner"),
            "selectionMode": profile["selectionMode"],
            "order": profile["order"],
            "hidden": profile["hidden"],
            "wallpaperId": profile["wallpaperId"],
            "motionEnabled": profile["motionEnabled"],
            "nickname": profile["nickname"],
            "roomName": profile["roomName"],
        }

    def _profile_family_view(self, profile: dict[str, Any]) -> dict[str, Any]:
        rev = profile["revision"]
        hidden = set(profile["hidden"])
        visible = [
            {"packageId": pkg, "label": pkg}
            for pkg in profile["order"] if pkg not in hidden
        ]
        return {
            "schemaVersion": 1,
            "view": "family_remote",
            "revision": rev,
            "etag": self._profile_etag(rev, "family"),
            "visibleApps": visible,
        }

    def _connection_online(self, device_id: str) -> Connection | None:
        conn = self.connections.get(device_id)
        if not conn or not conn.active or conn.closed:
            return None
        if time.monotonic() - conn.last_activity_mono > self.timing.heartbeat_timeout_seconds:
            return None
        state = self.store.fetchone("SELECT state_json FROM devices WHERE id=?", (device_id,))
        if not state or not state["state_json"]:
            return None
        return conn

    def _device_summary(self, device: dict[str, Any], grant: dict[str, Any]) -> dict[str, Any]:
        profile = self._room_profile(device["room_id"])
        room_name = profile["roomName"]
        conn = self._connection_online(device["id"])
        if conn is not None:
            state = json.loads(device["state_json"])
            versions = json.loads(device["versions_json"]) if device["versions_json"] else None
            caps = json.loads(device["capabilities_json"]) if device["capabilities_json"] else self._default_capabilities()
            if versions is None:
                versions = {"versionName": "0.0.0", "versionCode": 1, "channel": "stable", "gitRevision": None}
            if caps:
                caps_sem = dict(caps)
                if not self._valid_capabilities(caps_sem):
                    caps_sem = self._default_capabilities()
            else:
                caps_sem = self._default_capabilities()
            availability = "online"
            revision = state.get("stateRevision", device["state_revision"])
            last_seen = device["last_seen"]
        else:
            state = None
            versions = None
            caps_sem = json.loads(device["capabilities_json"]) if device["capabilities_json"] else self._default_capabilities()
            if not self._valid_capabilities(caps_sem):
                caps_sem = self._default_capabilities()
            availability = "unavailable"
            revision = 0
            last_seen = device["last_seen"]
        return {
            "id": device["id"],
            "roomId": device["room_id"],
            "name": room_name,
            "versions": versions,
            "lastSeen": last_seen,
            "availability": availability,
            "state": state,
            "capabilities": caps_sem,
            "revision": revision,
            **({"pairedHome": True} if device["id"] in self.home_remotes
               and grant["role"] == "room_owner" and self._grant_allows(grant, "remote.control") else {}),
            "access": {"grantId": grant["grant_id"], "role": grant["role"]},
        }

    def _valid_capabilities(self, caps: Any) -> bool:
        from .util import validate_capabilities_semantic
        return validate_capabilities_semantic(caps)

    def _grant_allows(self, grant: dict[str, Any], permission: str) -> bool:
        return permission in json.loads(grant["permissions_json"])

    def _resolve_device(self, grants: list[dict[str, Any]], device_id: str, permission: str | None) -> tuple[dict[str, Any], dict[str, Any]]:
        device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device_id,))
        if not device:
            raise ApiError("not_found")
        device_grants = [
            g for g in grants
            if g["device_id"] == device_id and g["status"] == "active" and (
                not g["expires_at"] or parse_iso(g["expires_at"]) > now_dt()
            )
        ]
        if not device_grants:
            raise ApiError("not_found")
        if permission is None:
            return device, device_grants[0]
        for g in device_grants:
            if self._grant_allows(g, permission):
                return device, g
        raise ApiError("forbidden")

    async def list_devices(self, ctx: dict[str, Any]) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            visible: list[dict[str, Any]] = []
            for g in grants:
                if not self._grant_allows(g, "device.read"):
                    continue
                device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (g["device_id"],))
                if not device or device["revoked_at"]:
                    continue
                visible.append(self._device_summary(device, g))
            return {"protocolVersion": "1.0", "devices": visible}

    async def get_device(self, ctx: dict[str, Any], device_id: str) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant = self._resolve_device(grants, device_id, "device.read")
            return {"protocolVersion": "1.0", "device": self._device_summary(device, grant)}

    # ------------------------------------------------------------------
    # Profile
    # ------------------------------------------------------------------
    async def get_profile(self, ctx: dict[str, Any], device_id: str) -> tuple[dict[str, Any], str]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device_id,))
            if not device:
                raise ApiError("not_found")
            device_grants = [g for g in grants if g["device_id"] == device_id and g["status"] == "active"]
            if not device_grants:
                raise ApiError("not_found")
            profile = self._room_profile(device["room_id"])
            # Owner gets full document; family_remote gets visible-only projection.
            owner = next((g for g in device_grants if g["role"] == "room_owner" and self._grant_allows(g, "profile.read")), None)
            if owner:
                self.audit("profile.read", "ok")
                return self._profile_owner_doc(profile), self._profile_etag(profile["revision"], "owner")
            family = next((g for g in device_grants if g["role"] == "family_remote" and self._grant_allows(g, "apps.list_visible")), None)
            if family:
                self.audit("profile.read", "ok")
                return self._profile_family_view(profile), self._profile_etag(profile["revision"], "family")
            raise ApiError("forbidden")

    def _check_home_request(self, ctx, device_id, mode):
        device, grant = self._resolve_device(self._active_grants_for_session(ctx), device_id, "remote.control")
        if grant["role"] != "room_owner" or device["revoked_at"]:
            raise ApiError("forbidden")
        if device_id not in self.home_remotes:
            raise ApiError("not_supported")
        conn = self._connection_online(device_id)
        state = json.loads(device["state_json"] or "{}")
        remote = state.get("remote") or {}
        if (state.get("localApproval") or {}).get("active") or state.get("foreground") == "approval_modal":
            raise ApiError("approval_modal_active")
        if state.get("localField") or remote.get("status") == "ended":
            raise ApiError("control_paused")
        if mode == "wake":
            if conn and not (state.get("foreground") in ("unknown", "screen_off") and remote.get("status") == "paused"):
                raise ApiError("conflict")
        elif mode == "sleep":
            if not conn or remote.get("status") != "active" or not remote.get("acceptingCommands"):
                raise ApiError("control_paused")
        elif mode != "home" or not conn or state.get("foreground") != "external_app" or not (
                remote.get("status") == "active" and remote.get("acceptingCommands") is True):
            raise ApiError("control_paused")

    async def request_home(self, ctx, device_id, mode):
        async with self._lock:
            self._check_home_request(ctx, device_id, mode)
            now = time.monotonic()
            if now - self.home_attempts.get(device_id, -10) < 4:
                raise ApiError("rate_limited")
            self.home_attempts[device_id] = now
            client = self.home_remotes[device_id]()
        try:
            await asyncio.wait_for(client.async_connect(), 3)
            async with self._lock:
                self._check_home_request(ctx, device_id, mode)
                if mode == "sleep":
                    # Some receivers ignore SLEEP. Only toggle on fresh, positive
                    # power state from this connection, never on unknown state.
                    if client.is_on is not True:
                        raise ApiError("conflict")
                    client.send_key_command("POWER")
                elif mode == "wake" and client.is_on is False:
                    client.send_key_command("POWER")
                else:
                    # HOME dismisses the Mi Box dream even when is_on is true.
                    client.send_key_command("HOME")
            await asyncio.sleep(.15)
        except ApiError:
            raise
        except Exception:
            raise ApiError("no_live_connection") from None
        finally:
            client.disconnect()

    VOLUME_KEYS = {"up": "VOLUME_UP", "down": "VOLUME_DOWN", "mute": "MUTE"}

    async def request_volume(self, ctx, device_id, key):
        """Owner-only volume key over the paired TV remote, kept warm briefly."""
        async with self._lock:
            device, grant = self._resolve_device(
                self._active_grants_for_session(ctx), device_id, "remote.control")
            if grant["role"] != "room_owner" or device["revoked_at"]:
                raise ApiError("forbidden")
            if device_id not in self.home_remotes:
                raise ApiError("not_supported")
            state = json.loads(device["state_json"] or "{}")
            if (state.get("localApproval") or {}).get("active") or state.get("localField"):
                raise ApiError("control_paused")
            if self._connection_online(device_id) is None:
                raise ApiError("no_live_connection")
            now = time.monotonic()
            if now - self.volume_last.get(device_id, -10) < 0.12:
                raise ApiError("rate_limited")
            self.volume_last[device_id] = now
            entry = self.volume_clients.get(device_id)
        try:
            if entry is None:
                client = self.home_remotes[device_id]()
                await asyncio.wait_for(client.async_connect(), 3)
                entry = {"client": client, "timer": None}
                self.volume_clients[device_id] = entry
            entry["client"].send_key_command(self.VOLUME_KEYS[key])
        except Exception:
            self._close_volume_client(device_id)
            raise ApiError("no_live_connection") from None
        if entry.get("timer"):
            entry["timer"].cancel()
        entry["timer"] = asyncio.get_running_loop().call_later(
            20, self._close_volume_client, device_id)

    def _close_volume_client(self, device_id):
        entry = self.volume_clients.pop(device_id, None)
        if entry is None:
            return
        if entry.get("timer"):
            entry["timer"].cancel()
        try:
            entry["client"].disconnect()
        except Exception:
            pass

    async def get_app_catalog(self, ctx: dict[str, Any], device_id: str) -> dict[str, Any]:
        """Return the transient live visible-app catalog for owner/family only.

        This never reads or mutates profile order/hidden as an app source; the
        catalog exists only on the currently authenticated live TV connection.
        """
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant = self._resolve_device(grants, device_id, "device.read")
            if not device or device["revoked_at"]:
                raise ApiError("not_found")
            role = grant["role"]
            if role == "room_owner":
                allowed = self._grant_allows(grant, "remote.open_app")
            elif role == "family_remote":
                allowed = (
                    self._grant_allows(grant, "apps.list_visible")
                    and self._grant_allows(grant, "remote.open_app")
                )
            else:
                allowed = False
            if not allowed:
                raise ApiError("forbidden")
            conn = self._connection_online(device_id)
            catalog = conn.app_catalog if conn is not None else None
            if catalog is None:
                return {
                    "protocolVersion": "1.0",
                    "deviceId": device_id,
                    "availability": "unknown",
                    "catalog": None,
                }
            profile = self._room_profile(device["room_id"])
            hidden = set(profile["hidden"])
            # Defence in depth: no hidden package ID is ever projected even if
            # the profile hidden set changed after the TV reported a catalog.
            icons = conn.app_icons if conn is not None else {}
            visible = []
            for item in catalog.visible_apps:
                if item["packageId"] in hidden:
                    continue
                entry = {"packageId": item["packageId"], "label": item["label"]}
                icon = icons.get(item["packageId"])
                if icon:
                    entry["icon"] = icon
                visible.append(entry)
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "availability": "available",
                "catalog": {
                    "revision": catalog.revision,
                    "reportedAt": catalog.reported_at,
                    "visibleApps": visible,
                },
            }

    def _profile_conflict_paths_for_room(
        self,
        room_id: str,
        expected_rev: int,
        current: dict[str, Any],
        proposed: dict[str, Any] | None,
    ) -> list[str]:
        hist = self.store.fetchone(
            "SELECT snapshot_json FROM profile_history WHERE room_id=? AND revision=?", (room_id, expected_rev)
        )
        paths: list[str] = []
        if hist:
            old = json.loads(hist["snapshot_json"])
            for field in PROFILE_EDITABLE_FIELDS:
                if old.get(field) != current.get(field):
                    paths.append(field)
        if not paths and isinstance(proposed, dict):
            for field in PROFILE_EDITABLE_FIELDS:
                if proposed.get(field) != current.get(field):
                    paths.append(field)
        if not paths:
            paths = ["roomName"]
        return paths

    def _profile_conflict_paths(self, room_id: str, expected_rev: int, body: dict[str, Any], current: dict[str, Any]) -> list[str]:
        return self._profile_conflict_paths_for_room(room_id, expected_rev, current, body)

    def _editable_profile(self, profile: dict[str, Any]) -> dict[str, Any]:
        return {
            "schemaVersion": 1,
            "selectionMode": profile["selectionMode"],
            "order": list(profile["order"]),
            "hidden": list(profile["hidden"]),
            "wallpaperId": profile["wallpaperId"],
            "motionEnabled": bool(profile["motionEnabled"]),
            "nickname": profile["nickname"],
            "roomName": profile["roomName"],
        }

    def _resolve_profile_owner_room(
        self,
        grants: list[dict[str, Any]],
        device_id: str,
        *,
        require_write: bool,
    ) -> tuple[dict[str, Any], dict[str, Any]]:
        device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device_id,))
        if not device or device.get("revoked_at"):
            raise ApiError("not_found")
        now = now_dt()
        device_grants = [
            g for g in grants
            if g["device_id"] == device_id and g["status"] == "active" and (
                not g["expires_at"] or parse_iso(g["expires_at"]) > now
            )
        ]
        # A foreign/unknown room and a room with no active grant are identical 404.
        if not device_grants:
            raise ApiError("not_found")
        owners = [g for g in device_grants if g["role"] == "room_owner"]
        if not owners:
            raise ApiError("forbidden")
        for grant in owners:
            if not self._grant_allows(grant, "profile.read"):
                continue
            if require_write and not self._grant_allows(grant, "profile.write"):
                continue
            return device, grant
        raise ApiError("forbidden")

    def _propose_profile_copy(
        self,
        source: dict[str, Any],
        target: dict[str, Any],
        fields: list[str],
    ) -> dict[str, Any]:
        field_set = set(fields)
        source_order = list(source["order"])
        target_order = list(target["order"])
        target_set = set(target_order)
        shared_set = set(source_order) & target_set
        shared = [pkg for pkg in source_order if pkg in shared_set]
        target_only_set = target_set - shared_set
        preserved = [pkg for pkg in target_order if pkg in target_only_set]
        if "order" in field_set:
            order = shared + preserved
        else:
            order = target_order
        if "hidden" in field_set:
            source_hidden = set(source["hidden"]) & shared_set
            target_only_hidden = set(target["hidden"]) & target_only_set
            hidden_set = source_hidden | target_only_hidden
        else:
            hidden_set = set(target["hidden"])
        hidden = [pkg for pkg in order if pkg in hidden_set]
        current = self._editable_profile(target)
        proposed = dict(current)
        if "selectionMode" in field_set:
            proposed["selectionMode"] = source["selectionMode"]
        proposed["order"] = order
        proposed["hidden"] = hidden
        if "wallpaperId" in field_set:
            proposed["wallpaperId"] = source["wallpaperId"]
        if "motionEnabled" in field_set:
            proposed["motionEnabled"] = bool(source["motionEnabled"])
        if "roomName" in field_set:
            proposed["roomName"] = source["roomName"]
        if "nickname" in field_set:
            proposed["nickname"] = source["nickname"]
        return {
            "current": current,
            "proposed": proposed,
            "sharedPackageIds": shared,
            "missingFromTargetPackageIds": [pkg for pkg in source_order if pkg not in target_set],
            "preservedTargetOnlyPackageIds": preserved,
            "copiedPackageIds": shared if "order" in field_set else [],
        }

    def _profile_digest(self, fields: dict[str, Any]) -> str:
        return sha256_hex(canonical_json(fields))

    def _audit_pending_profile_row(self, row: dict[str, Any], result: str) -> None:
        action = "profile.copy" if row.get("operation") == "copy" else "profile.write"
        self.audit(action, result)

    def _cleanup_expired_pending_profiles_locked(self) -> None:
        now = now_dt()
        for row in self.store.fetchall("SELECT * FROM pending_profile_commits"):
            try:
                expired = parse_iso(row["expires_at"]) <= now
            except Exception:
                expired = True
            if expired:
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                )
                self._audit_pending_profile_row(row, "rejected")

    def _pending_profile_row_locked(self, device_id: str) -> dict[str, Any] | None:
        row = self.store.fetchone(
            "SELECT * FROM pending_profile_commits WHERE device_id=?", (device_id,)
        )
        if not row:
            return None
        try:
            expired = parse_iso(row["expires_at"]) <= now_dt()
        except Exception:
            expired = True
        if expired:
            self.store.execute(
                "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
            )
            self._audit_pending_profile_row(row, "rejected")
            return None
        return row

    def _grant_is_active_owner(self, grant_id: str, device_id: str, room_id: str, permission: str) -> bool:
        grant = self.store.fetchone("SELECT * FROM grants WHERE grant_id=?", (grant_id,))
        if not grant:
            return False
        if (
            grant["device_id"] != device_id
            or grant["room_id"] != room_id
            or grant["status"] != "active"
            or grant["role"] != "room_owner"
        ):
            return False
        if grant["expires_at"] and parse_iso(grant["expires_at"]) <= now_dt():
            return False
        try:
            permissions = json.loads(grant["permissions_json"])
        except Exception:
            return False
        return permission in permissions

    def _pending_profile_authorized_locked(self, row: dict[str, Any]) -> bool:
        device = self.store.fetchone(
            "SELECT id, room_id, revoked_at FROM devices WHERE id=?", (row["device_id"],)
        )
        if not device or device.get("revoked_at") or device["room_id"] != row["room_id"]:
            return False
        if not self._grant_is_active_owner(
            row["origin_grant_id"], row["device_id"], row["room_id"], "profile.write"
        ):
            return False
        try:
            meta = json.loads(row["operation_json"] or "{}")
        except Exception:
            return False
        if row["operation"] == "copy":
            source_id = meta.get("sourceDeviceId")
            source_grant_id = meta.get("sourceGrantId")
            if not isinstance(source_id, str) or not isinstance(source_grant_id, str):
                return False
            source_device = self.store.fetchone(
                "SELECT id, room_id, revoked_at FROM devices WHERE id=?", (source_id,)
            )
            if not source_device or source_device.get("revoked_at"):
                return False
            if not self._grant_is_active_owner(
                source_grant_id, source_id, source_device["room_id"], "profile.read"
            ):
                return False
        return True

    def _cancel_pending_profiles_for_grant(self, grant_id: str) -> None:
        removed: list[dict[str, Any]] = []
        for row in self.store.fetchall("SELECT * FROM pending_profile_commits"):
            try:
                meta = json.loads(row["operation_json"] or "{}")
            except Exception:
                meta = {}
            if row["origin_grant_id"] == grant_id or meta.get("sourceGrantId") == grant_id:
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                )
                removed.append(row)
        for row in removed:
            for conn in list(self.connections.values()):
                if conn.pending_profile and conn.pending_profile.request_id == row["request_id"]:
                    self._fail_pending_profile(conn, "grant_revoked")
            self._audit_pending_profile_row(row, "rejected")

    def _cancel_pending_profiles_for_device(self, device_id: str) -> None:
        rows = self.store.fetchall(
            "SELECT * FROM pending_profile_commits WHERE device_id=?", (device_id,)
        )
        for row in rows:
            self.store.execute(
                "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
            )
            self._audit_pending_profile_row(row, "rejected")
        for conn in list(self.connections.values()):
            if conn.device_id == device_id and conn.pending_profile is not None:
                self._fail_pending_profile(conn, "device_revoked")

    def _insert_pending_profile_locked(
        self,
        *,
        request_id: str,
        device_id: str,
        room_id: str,
        operation: str,
        origin_grant_id: str,
        expected_revision: int,
        expected_etag: str,
        profile_fields: dict[str, Any],
        operation_meta: dict[str, Any],
    ) -> None:
        self._cleanup_expired_pending_profiles_locked()
        if self.store.fetchone(
            "SELECT 1 AS x FROM pending_profile_commits WHERE device_id=?", (device_id,)
        ):
            raise ApiError("conflict")
        max_total = int(self.contracts.constants.get("profile", {}).get("pendingCommitMaxTotal", 64))
        count_row = self.store.fetchone("SELECT COUNT(*) AS c FROM pending_profile_commits")
        if count_row and int(count_row["c"]) >= max_total:
            raise ApiError("conflict")
        created = now_dt()
        expires = created + timedelta(seconds=max(0.001, self.timing.profile_pending_ttl_seconds))
        self.store.execute(
            """INSERT INTO pending_profile_commits(request_id, device_id, room_id, operation,
               origin_grant_id, expected_revision, expected_etag, profile_json, profile_digest,
               operation_json, created_at, expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
            (
                request_id, device_id, room_id, operation, origin_grant_id,
                expected_revision, expected_etag,
                canonical_json(profile_fields), self._profile_digest(profile_fields),
                canonical_json(operation_meta or {}), iso(created), iso(expires),
            ),
        )

    async def _finalize_applied_profile_locked(
        self,
        request_id: str,
        expected_rev: int,
        expected_etag: str,
        profile_fields: dict[str, Any],
    ) -> tuple[int, str]:
        new_rev = expected_rev + 1
        expected_new_etag = self._profile_etag(new_rev, "owner")
        expected_digest = self._profile_digest(profile_fields)
        async with self._lock:
            row = self.store.fetchone(
                "SELECT * FROM pending_profile_commits WHERE request_id=?", (request_id,)
            )
            if row is None:
                raise ApiError("conflict")
            if (
                row["expected_revision"] != expected_rev
                or row["expected_etag"] != expected_etag
                or row["profile_digest"] != expected_digest
            ):
                raise ApiError("conflict")
            try:
                stored_profile = json.loads(row["profile_json"])
            except Exception:
                raise ApiError("conflict")
            if stored_profile != profile_fields:
                raise ApiError("conflict")
            room_id = row["room_id"]
            if not self._pending_profile_authorized_locked(row):
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (request_id,)
                )
                raise ApiError("conflict")
            current_profile = self._room_profile(room_id)
            if current_profile["revision"] != expected_rev:
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (request_id,)
                )
                raise ApiError("conflict")
            now_s = now_iso()
            with self.store.transaction():
                self.store.execute(
                    """UPDATE profiles SET revision=?, selection_mode=?, ord_json=?, hidden_json=?,
                       wallpaper_id=?, motion_enabled=?, nickname=?, room_name=?, updated_at=?
                       WHERE room_id=?""",
                    (
                        new_rev, profile_fields["selectionMode"],
                        canonical_json(profile_fields["order"]),
                        canonical_json(profile_fields["hidden"]),
                        profile_fields["wallpaperId"],
                        int(bool(profile_fields["motionEnabled"])),
                        profile_fields["nickname"], profile_fields["roomName"],
                        now_s, room_id,
                    ),
                )
                self.store.execute(
                    "UPDATE rooms SET name=? WHERE id=?",
                    (profile_fields["roomName"], room_id),
                )
                new_profile = self._room_profile(room_id)
                self.store.execute(
                    "INSERT OR REPLACE INTO profile_history(room_id, revision, snapshot_json) VALUES(?,?,?)",
                    (room_id, new_rev, canonical_json(new_profile)),
                )
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (request_id,)
                )
        return new_rev, expected_new_etag

    def _fail_pending_profile(self, conn: Connection, reason: str) -> None:
        pending = conn.pending_profile
        if pending is None:
            return
        conn.pending_profile = None
        if not pending.future.done():
            pending.future.set_result({"_transport_error": reason})

    async def _clear_pending_profile(self, conn: Connection, pending: PendingProfileCommit) -> None:
        async with self._lock:
            if conn.pending_profile is pending:
                conn.pending_profile = None

    async def _commit_profile_to_tv(
        self,
        conn: Connection,
        room_id: str,
        expected_rev: int,
        expected_etag: str,
        profile_fields: dict[str, Any],
        *,
        operation: str = "write",
        operation_meta: dict[str, Any] | None = None,
        origin_grant_id: str,
    ) -> tuple[int, str]:
        """Send typed profile.commit and persist only after applied profile.result.

        No caller may treat this as success before the live TV atomically checks
        its local revision/lock and returns an applied acknowledgement. The exact
        bounded pending operation is persisted before sending so a dropped ack
        can be reconciled after reconnect only via an explicit duplicate applied
        TV receipt for the same requestId/revision/content.
        """
        issued = now_dt()
        expires = issued + timedelta(milliseconds=self.timing.profile_commit_expiry_ms)
        issued_s = iso(issued)
        expires_s = iso(expires)
        request_id = make_id("prof")
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        pending = PendingProfileCommit(
            request_id=request_id,
            device_id=conn.device_id,
            room_id=room_id,
            connection_id=conn.connection_id,
            expected_revision=expected_rev,
            expected_etag=expected_etag,
            future=future,
            issued_at=issued_s,
            expires_at=expires_s,
            expires_mono=time.monotonic() + max(0.001, self.timing.profile_commit_expiry_ms / 1000.0),
        )
        async with self._lock:
            current = self.connections.get(conn.device_id)
            if (
                current is not conn or not conn.active or conn.closed
                or conn.ws is None or conn.ws.closed
            ):
                raise ApiError("device_unavailable")
            if conn.pending_profile is not None:
                raise ApiError("conflict")
            if self._pending_profile_row_locked(conn.device_id) is not None:
                raise ApiError("conflict")
            self._insert_pending_profile_locked(
                request_id=request_id,
                device_id=conn.device_id,
                room_id=room_id,
                operation=operation,
                origin_grant_id=origin_grant_id,
                expected_revision=expected_rev,
                expected_etag=expected_etag,
                profile_fields=profile_fields,
                operation_meta=operation_meta or {},
            )
            conn.pending_profile = pending
        msg = {
            "type": "profile.commit",
            "protocolVersion": "1.0",
            "connectionId": conn.connection_id,
            "targetInstanceId": conn.instance_id,
            "requestId": request_id,
            "issuedAt": issued_s,
            "expiresAt": expires_s,
            "expectedRevision": expected_rev,
            "expectedEtag": expected_etag,
            "profile": profile_fields,
        }
        terminal = False
        try:
            sent = await self._send_ws(conn, msg)
            if not sent:
                raise ApiError("device_unavailable")
            timeout = max(0.01, self.timing.profile_commit_expiry_ms / 1000.0)
            try:
                result = await asyncio.wait_for(asyncio.shield(future), timeout=timeout)
            except asyncio.TimeoutError:
                if future.done() and not future.cancelled():
                    result = future.result()
                else:
                    raise ApiError("device_unavailable")
            if isinstance(result, dict) and result.get("_transport_error"):
                raise ApiError("device_unavailable")
            if not isinstance(result, dict):
                raise ApiError("device_unavailable")
            status = result.get("status")
            if status == "applied":
                new_rev = expected_rev + 1
                expected_new_etag = self._profile_etag(new_rev, "owner")
                if (
                    result.get("revision") != new_rev
                    or result.get("etag") != expected_new_etag
                    or result.get("rejection") is not None
                ):
                    raise ApiError("device_unavailable")
                new_rev, expected_new_etag = await self._finalize_applied_profile_locked(
                    request_id, expected_rev, expected_etag, profile_fields
                )
                terminal = True
                return new_rev, expected_new_etag
            if status == "rejected":
                async with self._lock:
                    self.store.execute(
                        "DELETE FROM pending_profile_commits WHERE request_id=?", (request_id,)
                    )
                terminal = True
                rejection = result.get("rejection") or {}
                code = rejection.get("code")
                if code in ("profile_locked", "approval_modal_active", "revision_mismatch"):
                    raise ApiError("profile_locked")
                raise ApiError("conflict")
            raise ApiError("device_unavailable")
        finally:
            await self._clear_pending_profile(conn, pending)
            if not terminal and conn.active and not conn.closed:
                self._schedule_profile_replay(conn)

    async def _evaluate_pending_profile_state(self, conn: Connection, profile_revision: int) -> None:
        schedule = False
        async with self._lock:
            if not conn.active or conn.closed:
                return
            conn.last_reported_profile_revision = profile_revision
            first_state = not conn.profile_state_seen
            conn.profile_state_seen = True
            row = self._pending_profile_row_locked(conn.device_id)
            if row is None:
                return
            if row["room_id"] != conn.room_id or not self._pending_profile_authorized_locked(row):
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                )
                self._audit_pending_profile_row(row, "rejected")
                return
            expected = int(row["expected_revision"])
            if profile_revision < expected:
                self.store.execute(
                    "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                )
                self._audit_pending_profile_row(row, "rejected")
                return
            if profile_revision == expected:
                # On a fresh authenticated connection with no in-flight commit,
                # the TV's durable profileRevision is authoritative that this
                # pending operation was never applied. Discard it without
                # resending edits and without inventing success.
                if first_state and conn.pending_profile is None:
                    self.store.execute(
                        "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                    )
                    self._audit_pending_profile_row(row, "rejected")
                return
            schedule = True
        if schedule:
            self._schedule_profile_replay(conn)

    def _schedule_profile_replay(self, conn: Connection) -> None:
        if not conn.profile_atomic_commit or conn.closed or not conn.active:
            return
        if conn.pending_profile is not None:
            return
        task = conn.profile_replay_task
        if task is not None and not task.done():
            return
        conn.profile_replay_task = asyncio.create_task(self._replay_pending_profile(conn))

    async def _replay_pending_profile(self, conn: Connection) -> None:
        pending: PendingProfileCommit | None = None
        row: dict[str, Any] | None = None
        try:
            async with self._lock:
                if not conn.active or conn.closed or not conn.profile_atomic_commit:
                    return
                if conn.pending_profile is not None:
                    return
                row = self._pending_profile_row_locked(conn.device_id)
                if row is None or row["room_id"] != conn.room_id:
                    return
                if self._pending_profile_row_locked(conn.device_id) is None:
                    return
                if not self._pending_profile_authorized_locked(row):
                    self.store.execute(
                        "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                    )
                    self._audit_pending_profile_row(row, "rejected")
                    return
                expected_rev = int(row["expected_revision"])
                reported = conn.last_reported_profile_revision
                if reported is None or reported <= expected_rev:
                    return
                try:
                    profile_fields = json.loads(row["profile_json"])
                except Exception:
                    return
                current_profile = self._room_profile(row["room_id"])
                if current_profile["revision"] != expected_rev:
                    self.store.execute(
                        "DELETE FROM pending_profile_commits WHERE request_id=?", (row["request_id"],)
                    )
                    self._audit_pending_profile_row(row, "rejected")
                    return
                issued = now_dt()
                expires = issued + timedelta(milliseconds=self.timing.profile_commit_expiry_ms)
                issued_s = iso(issued)
                expires_s = iso(expires)
                future: asyncio.Future = asyncio.get_running_loop().create_future()
                pending = PendingProfileCommit(
                    request_id=row["request_id"],
                    device_id=conn.device_id,
                    room_id=row["room_id"],
                    connection_id=conn.connection_id,
                    expected_revision=expected_rev,
                    expected_etag=row["expected_etag"],
                    future=future,
                    issued_at=issued_s,
                    expires_at=expires_s,
                    expires_mono=time.monotonic() + max(0.001, self.timing.profile_commit_expiry_ms / 1000.0),
                    replay=True,
                )
                conn.pending_profile = pending
            msg = {
                "type": "profile.commit",
                "protocolVersion": "1.0",
                "connectionId": conn.connection_id,
                "targetInstanceId": conn.instance_id,
                "requestId": pending.request_id,
                "issuedAt": pending.issued_at,
                "expiresAt": pending.expires_at,
                "expectedRevision": pending.expected_revision,
                "expectedEtag": pending.expected_etag,
                "profile": profile_fields,
            }
            sent = await self._send_ws(conn, msg)
            if not sent:
                return
            timeout = max(0.01, self.timing.profile_commit_expiry_ms / 1000.0)
            try:
                result = await asyncio.wait_for(asyncio.shield(pending.future), timeout=timeout)
            except asyncio.TimeoutError:
                if pending.future.done() and not pending.future.cancelled():
                    result = pending.future.result()
                else:
                    return
            if not isinstance(result, dict) or result.get("_transport_error"):
                return
            status = result.get("status")
            if status == "applied":
                expected_new_rev = pending.expected_revision + 1
                expected_new_etag = self._profile_etag(expected_new_rev, "owner")
                if (
                    result.get("duplicate") is not True
                    or result.get("revision") != expected_new_rev
                    or result.get("etag") != expected_new_etag
                    or result.get("rejection") is not None
                ):
                    # Fail closed: never persist from a non-durable or
                    # mismatched applied result inferred from revision alone.
                    return
                async with self._profile_write_lock:
                    try:
                        await self._finalize_applied_profile_locked(
                            pending.request_id,
                            pending.expected_revision,
                            pending.expected_etag,
                            profile_fields,
                        )
                    except ApiError:
                        self._audit_pending_profile_row(row, "rejected")
                        return
                self._audit_pending_profile_row(row, "ok")
            elif status == "rejected":
                async with self._lock:
                    self.store.execute(
                        "DELETE FROM pending_profile_commits WHERE request_id=?",
                        (pending.request_id,),
                    )
                self._audit_pending_profile_row(row, "rejected")
        finally:
            if pending is not None:
                await self._clear_pending_profile(conn, pending)
            current_task = asyncio.current_task()
            if conn.profile_replay_task is current_task:
                conn.profile_replay_task = None

    async def put_profile(
        self,
        ctx: dict[str, Any],
        device_id: str,
        if_match: str | None,
        body: dict[str, Any],
    ) -> tuple[dict[str, Any], str]:
        async with self._profile_write_lock:
            async with self._lock:
                grants = self._active_grants_for_session(ctx)
                device, grant = self._resolve_device(grants, device_id, "profile.write")
                if grant["role"] != "room_owner":
                    raise ApiError("forbidden")
                if not validate_profile_fields_semantic(body):
                    raise ApiError("invalid_request")
                if if_match is None or not if_match.strip():
                    raise ApiError("precondition_required")
                import re as _re
                if not _re.fullmatch(r'"masach-profile-v1:[0-9]+:owner"', if_match):
                    raise ApiError("invalid_request")
                profile = self._room_profile(device["room_id"])
                current_etag = self._profile_etag(profile["revision"], "owner")
                if if_match != current_etag:
                    expected_rev = int(if_match.split(":")[1])
                    details = {
                        "expectedEtag": if_match,
                        "currentEtag": current_etag,
                        "currentRevision": profile["revision"],
                        "conflictSide": "target",
                        "conflictPaths": self._profile_conflict_paths(device["room_id"], expected_rev, body, profile),
                    }
                    self.audit("profile.write", "rejected")
                    raise ApiError("profile_conflict", details=details)
                # TV must be live; if offline fail closed with 503.
                conn = self._connection_online(device_id)
                if conn is None or conn.ws is None:
                    raise ApiError("device_unavailable")
                device_row = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device_id,))
                if not device_row or not device_row["state_json"]:
                    raise ApiError("device_unavailable")
                state = json.loads(device_row["state_json"])
                if state.get("profileLocked") is True or (state.get("localApproval") or {}).get("active") is True:
                    self.audit("profile.write", "rejected")
                    raise ApiError("profile_locked")
                if int(state.get("profileRevision", -1)) != profile["revision"]:
                    self.audit("profile.write", "rejected")
                    raise ApiError("profile_locked")
                if conn.pending_profile is not None or self._pending_profile_row_locked(device_id) is not None:
                    self.audit("profile.write", "rejected")
                    raise ApiError("conflict")
                room_id = device["room_id"]
                expected_rev = profile["revision"]
                editable = self._editable_profile(body)
                origin_grant_id = grant["grant_id"]
            try:
                new_rev, etag = await self._commit_profile_to_tv(
                    conn, room_id, expected_rev, current_etag, editable,
                    operation="write", operation_meta={}, origin_grant_id=origin_grant_id,
                )
            except ApiError:
                self.audit("profile.write", "rejected")
                raise
            self.audit("profile.write", "ok")
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "applied": True,
                "revision": new_rev,
                "etag": etag,
            }, etag

    async def copy_profile_preview(
        self,
        ctx: dict[str, Any],
        target_device_id: str,
        body: dict[str, Any],
    ) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            target_device, _target_grant = self._resolve_profile_owner_room(
                grants, target_device_id, require_write=True
            )
            source_device, _source_grant = self._resolve_profile_owner_room(
                grants, body["sourceDeviceId"], require_write=False
            )
            if (
                source_device["id"] == target_device["id"]
                or source_device["room_id"] == target_device["room_id"]
            ):
                raise ApiError("invalid_request")
            source = self._room_profile(source_device["room_id"])
            target = self._room_profile(target_device["room_id"])
            proposal = self._propose_profile_copy(source, target, list(body["fields"]))
            changed = [
                field for field in PROFILE_COPY_FIELDS
                if field in set(body["fields"]) and proposal["current"].get(field) != proposal["proposed"].get(field)
            ]
            result = {
                "protocolVersion": "1.0",
                "sourceDeviceId": source_device["id"],
                "targetDeviceId": target_device["id"],
                "sourceRevision": source["revision"],
                "targetRevision": target["revision"],
                "sourceEtag": self._profile_etag(source["revision"], "owner"),
                "targetEtag": self._profile_etag(target["revision"], "owner"),
                "fields": list(body["fields"]),
                "current": proposal["current"],
                "proposed": proposal["proposed"],
                "changedFields": changed,
                "sharedPackageIds": proposal["sharedPackageIds"],
                "missingFromTargetPackageIds": proposal["missingFromTargetPackageIds"],
                "preservedTargetOnlyPackageIds": proposal["preservedTargetOnlyPackageIds"],
                "requiresExplicitConfirmation": True,
            }
            self.audit("profile.copy_preview", "ok")
            return result

    async def copy_profile(
        self,
        ctx: dict[str, Any],
        target_device_id: str,
        if_match: str | None,
        body: dict[str, Any],
    ) -> tuple[dict[str, Any], str]:
        import re as _re
        async with self._profile_write_lock:
            async with self._lock:
                grants = self._active_grants_for_session(ctx)
                target_device, target_grant = self._resolve_profile_owner_room(
                    grants, target_device_id, require_write=True
                )
                source_device, source_grant = self._resolve_profile_owner_room(
                    grants, body["sourceDeviceId"], require_write=False
                )
                if (
                    source_device["id"] == target_device["id"]
                    or source_device["room_id"] == target_device["room_id"]
                ):
                    raise ApiError("invalid_request")
                source = self._room_profile(source_device["room_id"])
                target = self._room_profile(target_device["room_id"])
                proposal = self._propose_profile_copy(source, target, list(body["fields"]))
                current_target_etag = self._profile_etag(target["revision"], "owner")
                if if_match is None or not if_match.strip():
                    raise ApiError("precondition_required")
                if not _re.fullmatch(r'"masach-profile-v1:[0-9]+:owner"', if_match):
                    raise ApiError("invalid_request")
                if if_match != current_target_etag:
                    expected_target_rev = int(if_match.split(":")[1])
                    self.audit("profile.copy", "rejected")
                    raise ApiError("profile_conflict", details={
                        "expectedEtag": if_match,
                        "currentEtag": current_target_etag,
                        "currentRevision": target["revision"],
                        "conflictSide": "target",
                        "conflictPaths": self._profile_conflict_paths_for_room(
                            target_device["room_id"], expected_target_rev, target, proposal["proposed"]
                        ),
                    })
                current_source_etag = self._profile_etag(source["revision"], "owner")
                source_etag = body["sourceEtag"]
                if source_etag != current_source_etag:
                    expected_source_rev = int(source_etag.split(":")[1])
                    self.audit("profile.copy", "rejected")
                    raise ApiError("profile_conflict", details={
                        "expectedEtag": source_etag,
                        "currentEtag": current_source_etag,
                        "currentRevision": source["revision"],
                        "conflictSide": "source",
                        "conflictPaths": self._profile_conflict_paths_for_room(
                            source_device["room_id"], expected_source_rev, source, None
                        ),
                    })
                acknowledged = list(body["acknowledgedMissingPackageIds"])
                missing = proposal["missingFromTargetPackageIds"]
                if len(acknowledged) != len(set(acknowledged)) or set(acknowledged) != set(missing):
                    self.audit("profile.copy", "rejected")
                    raise ApiError("invalid_request")
                conn = self._connection_online(target_device_id)
                if conn is None or conn.ws is None:
                    raise ApiError("device_unavailable")
                device_row = self.store.fetchone("SELECT * FROM devices WHERE id=?", (target_device_id,))
                if not device_row or not device_row["state_json"]:
                    raise ApiError("device_unavailable")
                state = json.loads(device_row["state_json"])
                if state.get("profileLocked") is True or (state.get("localApproval") or {}).get("active") is True:
                    self.audit("profile.copy", "rejected")
                    raise ApiError("profile_locked")
                if int(state.get("profileRevision", -1)) != target["revision"]:
                    self.audit("profile.copy", "rejected")
                    raise ApiError("profile_locked")
                if conn.pending_profile is not None or self._pending_profile_row_locked(target_device_id) is not None:
                    self.audit("profile.copy", "rejected")
                    raise ApiError("conflict")
                room_id = target_device["room_id"]
                expected_rev = target["revision"]
                proposed = proposal["proposed"]
                shared = proposal["sharedPackageIds"]
                copied = proposal["copiedPackageIds"]
                missing_list = list(missing)
                preserved = proposal["preservedTargetOnlyPackageIds"]
                fields = list(body["fields"])
                origin_grant_id = target_grant["grant_id"]
                operation_meta = {
                    "sourceDeviceId": source_device["id"],
                    "sourceGrantId": source_grant["grant_id"],
                    "fields": fields,
                    "copiedPackageIds": copied,
                    "missingFromTargetPackageIds": missing_list,
                    "preservedTargetOnlyPackageIds": preserved,
                }
            try:
                new_rev, etag = await self._commit_profile_to_tv(
                    conn, room_id, expected_rev, current_target_etag, proposed,
                    operation="copy", operation_meta=operation_meta,
                    origin_grant_id=origin_grant_id,
                )
            except ApiError:
                self.audit("profile.copy", "rejected")
                raise
            self.audit("profile.copy", "ok")
            result = {
                "protocolVersion": "1.0",
                "sourceDeviceId": source_device["id"],
                "targetDeviceId": target_device_id,
                "applied": True,
                "revision": new_rev,
                "etag": etag,
                "fields": fields,
                "copiedPackageIds": copied,
                "missingFromTargetPackageIds": missing_list,
                "preservedTargetOnlyPackageIds": preserved,
            }
            return result, etag

    # ------------------------------------------------------------------
    # Approved Home-only still screenshots (2.1, memory-only)
    # ------------------------------------------------------------------
    def _check_screenshot_state_locked(self, conn: Connection, state: dict[str, Any]) -> None:
        now_mono = time.monotonic()
        for rec in self.screenshots.values():
            if (
                rec.device_id != conn.device_id
                or rec.connection_id != conn.connection_id
                or rec.status != "pending_approval"
            ):
                continue
            fg = state.get("foreground")
            local = state.get("localApproval") or {}
            if fg in ("external_app", "builtin_player", "screen_off", "unknown"):
                code = "external_app" if fg == "external_app" else "not_foreground"
                self._mark_screenshot_terminal_locked(rec, "rejected", {"code": code, "retryable": True}, now_mono)
                self.audit("screenshot.result", "rejected")
            elif fg == "approval_modal" and (local.get("active") is not True or local.get("kind") != "screenshot"):
                self._mark_screenshot_terminal_locked(rec, "rejected", {"code": "not_foreground", "retryable": True}, now_mono)
                self.audit("screenshot.result", "rejected")

    async def request_screenshot(self, ctx: dict[str, Any], device_id: str, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        self.rate_limit("screenshots", 30, self.timing.pairing_rate_window_seconds)
        request_id = body["requestId"]
        async with self._lock:
            now_mono = time.monotonic()
            self._prune_screenshots_locked(now_mono)
            grants = self._active_grants_for_session(ctx)
            device, _visible_grant = self._resolve_device(grants, device_id, "device.read")
            if device.get("revoked_at"):
                raise ApiError("not_found")
            device_grants = [g for g in grants if g["device_id"] == device_id]
            owner = next(
                (
                    g for g in device_grants
                    if g["role"] == "room_owner" and self._grant_allows(g, "remote.control")
                ),
                None,
            )
            if owner is None:
                raise ApiError("forbidden")
            conn = self._connection_online(device_id)
            if conn is None or conn.ws is None:
                raise ApiError("no_live_connection")
            state = json.loads(device["state_json"]) if device["state_json"] else None
            if not state or not validate_device_state_semantic(state):
                raise ApiError("control_paused")
            cap = self._home_screenshot_config(state.get("capabilities"))
            if cap is None:
                raise ApiError("not_supported")
            if (state.get("localApproval") or {}).get("active") is True:
                raise ApiError("approval_modal_active")
            remote = state.get("remote") or {}
            if (
                state.get("foreground") != "home"
                or remote.get("status") != "active"
                or remote.get("acceptingCommands") is not True
            ):
                raise ApiError("control_paused")
            existing = self.screenshots.get((device_id, request_id))
            if existing is not None:
                if (
                    existing.token_hash == ctx["token_hash"]
                    and existing.grant_id == owner["grant_id"]
                    and existing.status == "pending_approval"
                ):
                    return 202, self._screenshot_receipt(existing, True)
                raise ApiError("request_id_reused")
            if any(
                r.device_id == device_id and r.status in ("pending_approval", "ready")
                for r in self.screenshots.values()
            ):
                raise ApiError("conflict")
            contract = self.contracts.constants["screenshots"]
            max_bytes = min(cap["maxBytes"], contract["maxBytes"])
            max_width = min(cap["maxWidth"], contract["maxWidth"])
            max_height = min(cap["maxHeight"], contract["maxHeight"])
            now = now_dt()
            expires_mono = now_mono + max(0.001, self.timing.screenshot_approval_timeout_ms / 1000.0)
            expires_at = iso(now + timedelta(milliseconds=self.timing.screenshot_approval_timeout_ms))
            rec = PendingScreenshot(
                request_id=request_id,
                device_id=device_id,
                room_id=device["room_id"],
                grant_id=owner["grant_id"],
                token_hash=ctx["token_hash"],
                connection_id=conn.connection_id,
                instance_id=conn.instance_id,
                accepted_at=iso(now),
                expires_at=expires_at,
                expires_mono=expires_mono,
                max_bytes=max_bytes,
                max_width=max_width,
                max_height=max_height,
            )
            self.screenshots[(device_id, request_id)] = rec
            msg = {
                "type": "screenshot.request",
                "protocolVersion": "1.0",
                "connectionId": conn.connection_id,
                "targetInstanceId": conn.instance_id,
                "requestId": request_id,
                "issuedAt": rec.accepted_at,
                "expiresAt": rec.expires_at,
                "role": "room_owner",
                "grantId": owner["grant_id"],
                "approvalMode": ("physical_remote_per_capture"
                                 if state["capabilities"]["homeScreenshot"]["requiresPhysicalApprovalPerCapture"]
                                 else "paired_owner"),
                "captureScope": "masach_home_window",
                "format": "png",
                "maxBytes": max_bytes,
            }
            sent = await self._send_ws(conn, msg)
            if not sent:
                rec.image = None
                self.screenshots.pop((device_id, request_id), None)
                raise ApiError("device_unavailable")
            self.audit("screenshot.request", "ok")
            return 202, self._screenshot_receipt(rec, False)

    async def _screenshot_for_session(
        self, ctx: dict[str, Any], device_id: str, request_id: str
    ) -> PendingScreenshot:
        self._prune_screenshots_locked(time.monotonic())
        rec = self.screenshots.get((device_id, request_id))
        if rec is None or rec.token_hash != ctx["token_hash"]:
            raise ApiError("not_found")
        grants = self._active_grants_for_session(ctx)
        grant = next(
            (
                g for g in grants
                if g["grant_id"] == rec.grant_id
                and g["device_id"] == device_id
                and g["role"] == "room_owner"
                and self._grant_allows(g, "remote.control")
            ),
            None,
        )
        device = self.store.fetchone("SELECT id, room_id, revoked_at FROM devices WHERE id=?", (device_id,))
        if (
            grant is None
            or not device
            or device["revoked_at"]
            or device["room_id"] != rec.room_id
        ):
            rec.image = None
            rec.meta = None
            self.screenshots.pop((device_id, request_id), None)
            raise ApiError("not_found")
        return rec

    async def get_screenshot_status(self, ctx: dict[str, Any], device_id: str, request_id: str) -> dict[str, Any]:
        async with self._lock:
            rec = await self._screenshot_for_session(ctx, device_id, request_id)
            return self._screenshot_status_payload(rec)

    async def get_screenshot_content(self, ctx: dict[str, Any], device_id: str, request_id: str) -> dict[str, Any]:
        async with self._lock:
            rec = await self._screenshot_for_session(ctx, device_id, request_id)
            if rec.status != "ready" or rec.image is None or rec.meta is None:
                raise ApiError("conflict")
            raw = rec.image
            meta = dict(rec.meta)
            rec.image = None
            rec.meta = None
            rec.status = "delivered"
            rec.completed_at = now_iso()
            rec.rejection = None
            rec.cleanup_mono = time.monotonic() + max(1.0, self.timing.screenshot_delivery_ttl_seconds)
            return {
                "protocolVersion": "1.0",
                "deviceId": rec.device_id,
                "requestId": rec.request_id,
                "mimeType": meta["mimeType"],
                "bytes": meta["bytes"],
                "width": meta["width"],
                "height": meta["height"],
                "sha256": meta["sha256"],
                "capturedAt": meta["capturedAt"],
                "imageBase64": base64.b64encode(raw).decode("ascii"),
            }

    async def upload_screenshot(self, tv_device: dict[str, Any], request_id: str, body: dict[str, Any]) -> dict[str, Any]:
        if self.contracts.errors("screenshot.schema.json#/$defs/ScreenshotUploadRequest", body):
            raise ApiError("invalid_request")
        if (
            body.get("requestId") != request_id
            or body.get("deviceId") != tv_device["id"]
        ):
            raise ApiError("invalid_request")
        async with self._lock:
            now_mono = time.monotonic()
            self._prune_screenshots_locked(now_mono)
            rec = self.screenshots.get((tv_device["id"], request_id))
            if rec is None or tv_device.get("revoked_at"):
                raise ApiError("not_found")
            device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (tv_device["id"],))
            if not device or device["revoked_at"] or device["room_id"] != rec.room_id:
                raise ApiError("not_found")
            conn = self._connection_online(rec.device_id)
            if (
                conn is None
                or conn.ws is None
                or conn.connection_id != rec.connection_id
                or conn.instance_id != rec.instance_id
                or body.get("instanceId") != rec.instance_id
            ):
                raise ApiError("conflict")
            if rec.status != "pending_approval":
                raise ApiError("conflict")
            if now_mono >= rec.expires_mono:
                self._mark_screenshot_terminal_locked(rec, "expired", {"code": "approval_expired", "retryable": True}, now_mono)
                self.audit("screenshot.result", "expired")
                raise ApiError("conflict")
            state = json.loads(device["state_json"]) if device["state_json"] else None
            if not state or not validate_device_state_semantic(state):
                raise ApiError("conflict")
            cap = self._home_screenshot_config(state.get("capabilities"))
            if cap is None:
                raise ApiError("not_supported")
            local = state.get("localApproval") or {}
            fg = state.get("foreground")
            remote = state.get("remote") or {}
            if fg == "approval_modal":
                if local.get("active") is not True or local.get("kind") != "screenshot":
                    raise ApiError("conflict")
            elif fg != "home" or remote.get("status") != "active" or remote.get("acceptingCommands") is not True:
                raise ApiError("conflict")
            contract = self.contracts.constants["screenshots"]
            max_bytes = min(rec.max_bytes, cap["maxBytes"], contract["maxBytes"])
            max_width = min(rec.max_width, cap["maxWidth"], contract["maxWidth"])
            max_height = min(rec.max_height, cap["maxHeight"], contract["maxHeight"])
            try:
                raw = base64.b64decode(body["imageBase64"], validate=True)
            except Exception:
                raise ApiError("invalid_request")
            if len(raw) > max_bytes:
                raise ApiError("payload_too_large")
            if len(raw) != body.get("bytes") or not validate_png_screenshot(
                raw, body.get("width"), body.get("height"), body.get("sha256"),
                max_bytes, max_width, max_height,
            ):
                raise ApiError("invalid_request")
            ttl = max(0.001, self.timing.screenshot_delivery_ttl_seconds)
            now = now_dt()
            rec.image = bytes(raw)
            rec.meta = {
                "mimeType": "image/png",
                "bytes": len(raw),
                "width": body["width"],
                "height": body["height"],
                "sha256": body["sha256"],
                "capturedAt": body["capturedAt"],
            }
            rec.status = "ready"
            rec.completed_at = body["capturedAt"]
            rec.rejection = None
            rec.expires_mono = now_mono + ttl
            rec.expires_at = iso(now + timedelta(seconds=ttl))
            self.audit("screenshot.result", "ok")
            return {
                "protocolVersion": "1.0",
                "deviceId": rec.device_id,
                "requestId": rec.request_id,
                "status": "ready",
            }

    # ------------------------------------------------------------------
    # Grants / revocation
    # ------------------------------------------------------------------
    def _drop_guest_receipts_for_tokens(self, token_hashes: set[str]) -> None:
        for key in list(self._guest_receipts):
            if key[0] in token_hashes:
                self._guest_receipts.pop(key, None)

    def _rotate_guest_receipt_token(self, old_hash: str, new_hash: str) -> None:
        moved = []
        for key in list(self._guest_receipts):
            if key[0] == old_hash:
                receipt = self._guest_receipts.pop(key)
                moved.append(((new_hash, key[1]), receipt))
        for key, receipt in moved:
            self._guest_receipts[key] = receipt

    def _create_guest_receipts_locked(
        self, grant: dict[str, Any], cmd: PendingCommand, now: Any, now_mono: float
    ) -> None:
        """Issue bounded read-only capabilities for a consumed guest link receipt."""
        if grant["role"] != "guest_share" or cmd.action != "openLink":
            return
        if self.timing.guest_receipt_seconds <= 0:
            return
        expires = now + timedelta(seconds=self.timing.guest_receipt_seconds)
        if grant["expires_at"]:
            expires = min(expires, parse_iso(grant["expires_at"]))
        rows = self.store.fetchall(
            """SELECT s.token_hash, s.absolute_expires_at FROM session_grants sg
               JOIN sessions s ON s.session_id=sg.session_id
               WHERE sg.grant_id=?""",
            (grant["grant_id"],),
        )
        for row in rows:
            row_expires = min(expires, parse_iso(row["absolute_expires_at"]))
            if row_expires <= now:
                continue
            self._guest_receipts[(row["token_hash"], grant["grant_id"])] = {
                "device_id": cmd.device_id,
                "expires_at": row_expires,
            }

    def _revoke_grant_row(self, grant_id: str, revoked_at: str, now_mono: float, reason: str = "local_control_ended") -> dict[str, Any] | None:
        grant = self.store.fetchone("SELECT * FROM grants WHERE grant_id=?", (grant_id,))
        if not grant:
            return None
        if grant["status"] != "revoked":
            self.store.execute(
                "UPDATE grants SET status='revoked', revoked_at=? WHERE grant_id=? AND status='active'",
                (revoked_at, grant_id),
            )
            grant = self.store.fetchone("SELECT * FROM grants WHERE grant_id=?", (grant_id,))
        self._cancel_pending_profiles_for_grant(grant_id)
        # End only sessions whose sole remaining grant is this one. A session
        # that still holds another room grant stays active for that room.
        session_ids = [
            row["session_id"] for row in self.store.fetchall(
                "SELECT session_id FROM session_grants WHERE grant_id=?", (grant_id,)
            )
        ]
        self.store.execute("DELETE FROM session_grants WHERE grant_id=?", (grant_id,))
        self._drop_screenshots_for_grant(grant_id)
        for session_id in set(session_ids):
            if not self.store.fetchone(
                "SELECT 1 AS x FROM session_grants WHERE session_id=? LIMIT 1", (session_id,)
            ):
                self.store.execute("DELETE FROM sessions WHERE session_id=?", (session_id,))
        # Cancel pending commands issued by this grant.
        for conn in list(self.connections.values()):
            if not conn.active:
                continue
            remaining: deque[PendingCommand] = deque()
            for cmd in conn.queue:
                if cmd.grant_id == grant_id and cmd.status == "pending":
                    self._mark_cancelled(cmd, revoked_at, now_mono, reason)
                    self.audit("command.cancel", "ok")
                else:
                    remaining.append(cmd)
            conn.queue = remaining
            if conn.in_flight and conn.in_flight.grant_id == grant_id and conn.in_flight.status == "pending":
                cmd = conn.in_flight
                self._mark_cancelled(cmd, revoked_at, now_mono, reason)
                self.audit("command.cancel", "ok")
                asyncio.create_task(self._send_cancel(conn, cmd, reason, revoked_at))
                conn.in_flight = None
        # Delete any temporary 2.2 transfer bytes bound to this grant.
        transfers = getattr(self, "transfers", None)
        if transfers is not None:
            transfers.revoke_grant(grant_id)
        return grant

    async def list_grants_browser(self, ctx: dict[str, Any], device_id: str) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, _grant = self._resolve_device(grants, device_id, "grant.read")
            if _grant["role"] != "room_owner":
                raise ApiError("forbidden")
            rows = self.store.fetchall(
                "SELECT * FROM grants WHERE device_id=? ORDER BY created_at LIMIT 128", (device_id,)
            )
            self.audit("grant.list", "ok")
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "grants": [self._grant_summary(g) for g in rows],
            }

    async def list_grants_tv(self, tv_device: dict[str, Any], device_id: str) -> dict[str, Any]:
        async with self._lock:
            if tv_device["id"] != device_id:
                raise ApiError("not_found")
            if tv_device["revoked_at"]:
                raise ApiError("forbidden")
            rows = self.store.fetchall(
                "SELECT * FROM grants WHERE device_id=? ORDER BY created_at LIMIT 128", (device_id,)
            )
            self.audit("grant.list", "ok")
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "grants": [self._grant_summary(g) for g in rows],
            }

    async def _revoke_grant_idempotent(self, device_id: str, grant_id: str, now_mono: float) -> dict[str, Any]:
        device = self.store.fetchone("SELECT id FROM devices WHERE id=?", (device_id,))
        if not device:
            raise ApiError("not_found")
        grant = self.store.fetchone("SELECT * FROM grants WHERE grant_id=? AND device_id=?", (grant_id, device_id))
        if not grant:
            raise ApiError("not_found")
        revoked_at = grant["revoked_at"] or now_iso()
        if grant["status"] != "revoked":
            updated = self._revoke_grant_row(grant_id, revoked_at, now_mono)
            if updated:
                revoked_at = updated["revoked_at"] or revoked_at
            self.audit("grant.revoke", "ok")
        return {
            "protocolVersion": "1.0",
            "grantId": grant_id,
            "deviceId": device_id,
            "status": "revoked",
            "revokedAt": revoked_at,
        }

    async def revoke_grant_browser(self, ctx: dict[str, Any], device_id: str, grant_id: str) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant = self._resolve_device(grants, device_id, "grant.revoke")
            if grant["role"] != "room_owner":
                raise ApiError("forbidden")
            return await self._revoke_grant_idempotent(device_id, grant_id, time.monotonic())

    async def revoke_grant_tv(self, tv_device: dict[str, Any], device_id: str, grant_id: str) -> dict[str, Any]:
        async with self._lock:
            if tv_device["id"] != device_id or tv_device["revoked_at"]:
                raise ApiError("not_found")
            return await self._revoke_grant_idempotent(device_id, grant_id, time.monotonic())

    async def revoke_grant_console(self, device_id: str, grant_id: str) -> dict[str, Any]:
        async with self._lock:
            return await self._revoke_grant_idempotent(device_id, grant_id, time.monotonic())

    # ------------------------------------------------------------------
    # Updates
    # ------------------------------------------------------------------
    async def get_updates(self, ctx: dict[str, Any], device_id: str) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant = self._resolve_device(grants, device_id, "update.read")
            if grant["role"] != "room_owner":
                raise ApiError("forbidden")
            row = self.store.fetchone("SELECT * FROM device_updates WHERE device_id=?", (device_id,))
            conn = self._connection_online(device_id)
            online = conn is not None
            state = json.loads(row["state_json"]) if row else None
            if state is None:
                availability = "unavailable"
                stale = True
            else:
                availability = "online" if online else "unavailable"
                stale = not online
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "availability": availability,
                "lastSeen": device["last_seen"],
                "stale": stale,
                "state": state,
            }

    async def submit_update_command(self, ctx: dict[str, Any], device_id: str, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        self.rate_limit("update_commands", self.timing.update_command_rate_limit, self.timing.pairing_rate_window_seconds)
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant = self._resolve_device(grants, device_id, "update.request")
            if grant["role"] != "room_owner":
                raise ApiError("forbidden")
            conn = self._connection_online(device_id)
            if conn is None:
                raise ApiError("no_live_connection")
            # modal / paused check from state
            state = json.loads(device["state_json"]) if device["state_json"] else {}
            if (state.get("localApproval") or {}).get("active") is True:
                raise ApiError("approval_modal_active")
            action = body["action"]
            if action not in ("check", "setMode", "requestDownload"):
                raise ApiError("invalid_request")
            params: dict[str, Any] = {} if action != "setMode" else {"mode": body["mode"]}
            dedupe_payload = {"kind": "update", "action": action, "params": params}
            receipt, duplicate, cmd = self._accept_command_locked(
                conn, grant["grant_id"], grant["role"], body["requestId"], action,
                params, dedupe_payload, "update"
            )
            if duplicate:
                return 202, receipt
            self.audit("update.command", "ok")
            await self._dispatch_next(conn)
            return 202, receipt

    async def get_update_command_status(self, ctx: dict[str, Any], device_id: str, request_id: str) -> dict[str, Any]:
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant = self._resolve_device(grants, device_id, "update.read")
            if grant["role"] != "room_owner":
                raise ApiError("forbidden")
            cmd = self.command_index.get((device_id, request_id))
            if not cmd or cmd.kind != "update":
                raise ApiError("not_found")
            status = self._http_update_status(cmd)
            return {
                "protocolVersion": "1.0",
                "deviceId": device_id,
                "requestId": cmd.request_id,
                "action": cmd.action,
                "status": status,
                "acceptedAt": cmd.accepted_at,
                "completedAt": cmd.completed_at,
                "rejectionCode": cmd.rejection_code,
            }

    # ------------------------------------------------------------------
    # Commands
    # ------------------------------------------------------------------
    def _accept_command_locked(
        self,
        conn: Connection,
        grant_id: str,
        role: str,
        request_id: str,
        action: str,
        params: dict[str, Any],
        dedupe_payload: dict[str, Any],
        kind: str,
    ) -> tuple[dict[str, Any], bool, PendingCommand]:
        fingerprint = self._fingerprint(dedupe_payload)
        existing = self.command_index.get((conn.device_id, request_id))
        if existing is not None:
            if existing.kind != kind or existing.fingerprint != fingerprint:
                raise ApiError("request_id_reused")
            # Duplicate receipt with original timestamps, no re-execution.
            receipt = self._receipt_from_command(existing, duplicate=True)
            self.audit("command.receive", "ok")
            return receipt, True, existing
        now = now_dt()
        now_mono = time.monotonic()
        if kind == "update":
            expiry_ms = self.timing.update_command_expiry_ms
        elif action == "openLink":
            expiry_ms = self.timing.open_link_expiry_ms
        else:
            expiry_ms = self.timing.command_expiry_ms
        expires_mono = now_mono + expiry_ms / 1000.0
        # Wire/HTTP timestamps use the UTC wall clock; elapsed deadlines use
        # the monotonic clock above.
        expires_at = iso(now + timedelta(milliseconds=expiry_ms))
        cmd = PendingCommand(
            kind=kind,
            device_id=conn.device_id,
            request_id=request_id,
            action=action,
            params=dict(params),
            grant_id=grant_id,
            role=role,
            accepted_at=iso(now),
            expires_at=expires_at,
            accepted_mono=now_mono,
            expires_mono=expires_mono,
            dedupe_until_mono=now_mono + self.timing.dedupe_window_seconds,
            fingerprint=fingerprint,
        )
        self.command_index[(conn.device_id, request_id)] = cmd
        conn.queue.append(cmd)
        receipt = self._receipt_from_command(cmd, duplicate=False)
        return receipt, False, cmd

    def _receipt_from_command(self, cmd: PendingCommand, duplicate: bool) -> dict[str, Any]:
        return {
            "protocolVersion": "1.0",
            "deviceId": cmd.device_id,
            "requestId": cmd.request_id,
            "action": cmd.action,
            "status": "accepted",
            "duplicate": duplicate,
            "acceptedAt": cmd.accepted_at,
            "expiresAt": cmd.expires_at,
        }

    def _choose_command_grant(self, grants: list[dict[str, Any]], device_id: str, action: str) -> tuple[dict[str, Any], dict[str, Any], str]:
        device = self.store.fetchone("SELECT * FROM devices WHERE id=?", (device_id,))
        if not device:
            raise ApiError("not_found")
        device_grants = [g for g in grants if g["device_id"] == device_id and g["status"] == "active"]
        if not device_grants:
            raise ApiError("not_found")
        if action == "openLink":
            needed = "link.share"
        elif action == "openApp":
            needed = "remote.open_app"
        else:
            needed = "remote.control"
        chosen = next((g for g in device_grants if self._grant_allows(g, needed)), None)
        if not chosen:
            raise ApiError("forbidden")
        return device, chosen, needed

    async def submit_command(self, ctx: dict[str, Any], device_id: str, body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
        self.rate_limit("commands", self.timing.command_rate_limit, self.timing.pairing_rate_window_seconds)
        action = body["action"]
        params = body.get("params") or {}
        if action not in ALL_ACTIONS:
            raise ApiError("invalid_request")
        if action == "openLink":
            ok, _why = validate_link_url(params.get("url"))
            if not ok:
                # Never echo the URL in error or logs.
                raise ApiError("invalid_request")
        if action == "field.type":
            if set(params) != {"fieldToken", "focusId", "text"}:
                raise ApiError("invalid_request")
            if params.get("fieldToken") not in LOCAL_FIELD_TOKENS:
                raise ApiError("invalid_request")
            focus_id = params.get("focusId")
            text = params.get("text")
            if (
                not isinstance(focus_id, str) or not OpaqueIdPattern.fullmatch(focus_id)
                or not isinstance(text, str) or len(text) > self.contracts.constants["localFieldTyping"]["maxTextChars"]
                or any(ord(ch) <= 0x1F or ord(ch) == 0x7F for ch in text)
            ):
                raise ApiError("invalid_request")
        async with self._lock:
            grants = self._active_grants_for_session(ctx)
            device, grant, _needed = self._choose_command_grant(grants, device_id, action)
            if action == "field.type" and grant["role"] != "room_owner":
                raise ApiError("forbidden")
            conn = self._connection_online(device_id)
            if conn is None:
                raise ApiError("no_live_connection")
            if action == "openApp" and conn.app_catalog is None and not device["state_json"]:
                raise ApiError("conflict")
            device_state = json.loads(device["state_json"]) if device["state_json"] else None
            if not device_state or not validate_device_state_semantic(device_state):
                raise ApiError("control_paused")
            local_active = bool((device_state.get("localApproval") or {}).get("active"))
            if local_active:
                if action != "stopPlayback":
                    raise ApiError("approval_modal_active")
            elif action != "stopPlayback":
                remote = device_state.get("remote") or {}
                external_navigation = (
                    device_state.get("foreground") == "external_app"
                    and grant["role"] == "room_owner"
                    and action in {"nav.left", "nav.right", "nav.up", "nav.down", "select", "back"}
                )
                if remote.get("status") != "active" or not remote.get("acceptingCommands") or (
                    device_state.get("foreground") != "home" and not external_navigation
                ):
                    raise ApiError("control_paused")
            if action == "field.type":
                cfg = self._local_field_config(device_state.get("capabilities"))
                if cfg is None:
                    raise ApiError("not_supported")
                if params["fieldToken"] not in cfg["fieldTokens"]:
                    raise ApiError("not_supported")
                if len(params["text"]) > cfg["maxTextLength"]:
                    raise ApiError("invalid_request")
                lf = conn.local_field
                if (
                    not isinstance(lf, dict)
                    or lf.get("token") != params["fieldToken"]
                    or lf.get("focusId") != params["focusId"]
                ):
                    raise ApiError("field_not_active")
            if action == "openApp":
                package_id = params.get("packageId")
                # Only the current live TV visible-app catalog authorizes openApp.
                # Unknown/empty catalog or any package absent from it is rejected;
                # profile order/hidden/visibleApps are never a fallback source.
                catalog = conn.app_catalog
                if catalog is None:
                    raise ApiError("conflict")
                profile = self._room_profile(device["room_id"])
                hidden = set(profile["hidden"])
                visible_packages = {
                    item["packageId"]
                    for item in catalog.visible_apps
                    if item["packageId"] not in hidden
                }
                if package_id not in visible_packages:
                    raise ApiError("conflict")
            if action == "openLink":
                scope = json.loads(grant["scope_json"])
                if grant["role"] == "guest_share":
                    if scope.get("kind") != "single_link_item" or int(scope.get("remainingItems", 0)) <= 0:
                        raise ApiError("forbidden")
                    approval_mode = "tv_physical_per_item"
                else:
                    approval_mode = "none"
                wire_params = {
                    "url": params["url"],
                    "openMode": params.get("openMode", "auto"),
                    "approvalMode": approval_mode,
                }
            else:
                wire_params = dict(params)
            dedupe_payload = {"kind": "command", "action": action, "params": params}
            fingerprint = self._fingerprint(dedupe_payload)
            existing = self.command_index.get((device_id, body["requestId"]))
            if existing is not None:
                if existing.kind != "command" or existing.fingerprint != fingerprint:
                    raise ApiError("request_id_reused")
                receipt = self._receipt_from_command(existing, duplicate=True)
                self.audit("command.receive", "ok")
                return 202, receipt
            # New command; construct with wire params while dedupe uses request params fingerprint.
            conn_created = self._accept_command_locked(
                conn, grant["grant_id"], grant["role"], body["requestId"], action,
                wire_params, dedupe_payload, "command"
            )
            receipt, duplicate, cmd = conn_created
            if not duplicate:
                if action == "stopPlayback":
                    self.transfers.on_stop_playback(device_id)
                self.audit("command.receive", "ok")
                await self._dispatch_next(conn)
            return 202, receipt

    def _command_status_payload(self, cmd: PendingCommand, device_id: str) -> dict[str, Any]:
        return {
            "protocolVersion": "1.0",
            "deviceId": device_id,
            "requestId": cmd.request_id,
            "action": cmd.action,
            "status": cmd.status,
            "acceptedAt": cmd.accepted_at,
            "expiresAt": cmd.expires_at,
            "completedAt": cmd.completed_at,
            "result": cmd.result,
            "rejection": cmd.rejection,
        }

    def _receipt_allows_locked(
        self, session_token: str | None, cmd: PendingCommand | None, device_id: str, now: Any
    ) -> bool:
        if not session_token or cmd is None:
            return False
        if cmd.kind != "command" or cmd.action != "openLink" or cmd.device_id != device_id:
            return False
        if cmd.status not in ("applied", "rejected", "cancelled", "expired", "unknown"):
            return False
        receipt = self._guest_receipts.get((sha256_hex(session_token), cmd.grant_id))
        if (
            not receipt
            or receipt["device_id"] != device_id
            or receipt["expires_at"] <= now
        ):
            return False
        grant = self.store.fetchone("SELECT role, scope_json FROM grants WHERE grant_id=?", (cmd.grant_id,))
        if not grant or grant["role"] != "guest_share":
            return False
        scope = json.loads(grant["scope_json"])
        return scope.get("kind") == "single_link_item"

    async def get_command_status(
        self, ctx: dict[str, Any] | None, device_id: str, request_id: str,
        *, session_token: str | None = None,
    ) -> dict[str, Any]:
        async with self._lock:
            cmd = self.command_index.get((device_id, request_id))
            now = now_dt()
            if ctx is not None:
                grants = self._active_grants_for_session(ctx)
                device_grants = [g for g in grants if g["device_id"] == device_id]
                if any(self._grant_allows(g, "device.read") for g in device_grants):
                    if not cmd or cmd.kind != "command":
                        raise ApiError("not_found")
                    return self._command_status_payload(cmd, device_id)
                if (
                    cmd is not None and cmd.kind == "command" and cmd.action == "openLink"
                    and cmd.device_id == device_id
                ):
                    own_guest = next(
                        (
                            g for g in device_grants
                            if g["role"] == "guest_share"
                            and g["grant_id"] == cmd.grant_id
                            and self._grant_allows(g, "link.share")
                        ),
                        None,
                    )
                    if own_guest is not None:
                        return self._command_status_payload(cmd, device_id)
                if self._receipt_allows_locked(session_token, cmd, device_id, now):
                    return self._command_status_payload(cmd, device_id)
                if not device_grants:
                    raise ApiError("not_found")
                raise ApiError("forbidden")
            # Invalid/expired/deleted session: only a bounded own terminal
            # single-use guest link receipt capability remains readable.
            if self._receipt_allows_locked(session_token, cmd, device_id, now):
                return self._command_status_payload(cmd, device_id)
            raise ApiError("session_expired")

    def _http_update_status(self, cmd: PendingCommand) -> str:
        if cmd.status == "pending":
            return "pending"
        if cmd.status == "applied":
            return "acknowledged"
        if cmd.status == "rejected":
            return "rejected"
        if cmd.status in ("expired", "cancelled", "unknown"):
            return cmd.status
        return "unknown"

    # ------------------------------------------------------------------
    # Command dispatch over WSS
    # ------------------------------------------------------------------
    def _cancel_message(self, conn: Connection, cmd: PendingCommand, reason: str, sent_at: str) -> dict[str, Any]:
        return {
            "type": "command.cancel",
            "protocolVersion": "1.0",
            "connectionId": conn.connection_id,
            "requestId": cmd.request_id,
            "sequence": cmd.sequence or 1,
            "reason": reason,
            "sentAt": sent_at,
        }

    def _prepare_transfer_dispatch(self, conn: Connection) -> list[dict[str, Any]]:
        """Cancel pending/undelivered screenshots and blur nickname focus.

        Runs synchronously before any outgoing transfer.ready or
        transfer.approval_required frame so a private transfer can never overlap
        a stale screenshot approval modal or an active local field focus.
        Returns command.cancel frames that must be emitted before the transfer
        frame.
        """
        self._cancel_screenshots_for_device(conn.device_id)
        conn.local_field = None
        inflight = self._invalidate_field_commands(
            conn, "field_blurred", async_cancel=False
        )
        if inflight is None:
            return []
        return [self._cancel_message(conn, inflight, "field_blurred", now_iso())]

    async def _send_ws_raw(self, conn: Connection | None, payload: dict[str, Any]) -> bool:
        try:
            if conn is None or conn.ws is None or conn.ws.closed:
                return False
            await conn.ws.send_str(json.dumps(payload, ensure_ascii=False, separators=(",", ":")))
            return True
        except Exception:
            return False

    async def _send_ws(self, conn: Connection | None, payload: dict[str, Any]) -> bool:
        if (
            conn is not None
            and isinstance(payload, dict)
            and payload.get("type") in ("transfer.ready", "transfer.approval_required")
        ):
            for cancel in self._prepare_transfer_dispatch(conn):
                await self._send_ws_raw(conn, cancel)
        return await self._send_ws_raw(conn, payload)

    async def _send_cancel(self, conn: Connection, cmd: PendingCommand, reason: str, sent_at: str) -> None:
        await self._send_ws(conn, self._cancel_message(conn, cmd, reason, sent_at))

    def _clear_sensitive_params(self, cmd: PendingCommand) -> None:
        if cmd.kind == "command" and cmd.action in ("openLink", "field.type") and cmd.params is not None:
            cmd.params = None

    def _invalidate_field_commands(
        self, conn: Connection, reason: str = "field_blurred", *, async_cancel: bool = True
    ) -> PendingCommand | None:
        now_s = now_iso()
        now_mono = time.monotonic()
        remaining: deque[PendingCommand] = deque()
        for cmd in conn.queue:
            if cmd.kind == "command" and cmd.action == "field.type" and cmd.status == "pending":
                self._mark_cancelled(cmd, now_s, now_mono, reason)
                self.audit("command.cancel", "ok")
            else:
                remaining.append(cmd)
        conn.queue = remaining
        cancelled_inflight: PendingCommand | None = None
        if (
            conn.in_flight is not None
            and conn.in_flight.kind == "command"
            and conn.in_flight.action == "field.type"
            and conn.in_flight.status == "pending"
        ):
            cmd = conn.in_flight
            self._mark_cancelled(cmd, now_s, now_mono, reason)
            self.audit("command.cancel", "ok")
            conn.in_flight = None
            cancelled_inflight = cmd
            if async_cancel:
                try:
                    asyncio.create_task(self._send_cancel(conn, cmd, reason, now_s))
                except RuntimeError:
                    pass
        return cancelled_inflight

    def _mark_expired(self, cmd: PendingCommand, now_mono: float) -> None:
        if cmd.status == "pending":
            cmd.status = "expired"
            cmd.completed_at = now_iso()
            self._clear_sensitive_params(cmd)

    def _mark_cancelled(self, cmd: PendingCommand, completed_at: str, now_mono: float, reason: str | None) -> None:
        if cmd.status == "pending":
            cmd.status = "cancelled"
            cmd.completed_at = completed_at
            cmd.cancel_reason = reason
            self._clear_sensitive_params(cmd)

    async def _dispatch_next(self, conn: Connection) -> None:
        if not conn.active or conn.closed or conn.in_flight is not None:
            return
        now_mono = time.monotonic()
        while conn.queue:
            cmd = conn.queue.popleft()
            if cmd.status != "pending":
                continue
            if cmd.expires_mono <= now_mono:
                self._mark_expired(cmd, now_mono)
                self.audit("command.cancel", "expired")
                continue
            if cmd.kind == "command" and cmd.action == "field.type":
                params = cmd.params if isinstance(cmd.params, dict) else {}
                valid_field = False
                if isinstance(conn.local_field, dict):
                    state_row = self.store.fetchone("SELECT state_json FROM devices WHERE id=?", (conn.device_id,))
                    try:
                        current_state = json.loads(state_row["state_json"]) if state_row and state_row["state_json"] else None
                    except Exception:
                        current_state = None
                    cfg = self._local_field_config((current_state or {}).get("capabilities"))
                    if (
                        cfg is not None
                        and current_state
                        and current_state.get("foreground") == "home"
                        and (current_state.get("localApproval") or {}).get("active") is not True
                        and params.get("fieldToken") in cfg["fieldTokens"]
                        and conn.local_field.get("token") == params.get("fieldToken")
                        and conn.local_field.get("focusId") == params.get("focusId")
                    ):
                        valid_field = True
                if not valid_field:
                    self._mark_cancelled(cmd, now_iso(), now_mono, "field_blurred")
                    self.audit("command.cancel", "ok")
                    continue
            conn.last_sequence += 1
            cmd.sequence = conn.last_sequence
            cmd.sent = True
            conn.in_flight = cmd
            issued_at = now_iso()
            if cmd.kind == "update":
                params = {} if cmd.action != "setMode" else {"mode": cmd.params["mode"]}
                msg = {
                    "type": "update.command",
                    "protocolVersion": "1.0",
                    "connectionId": conn.connection_id,
                    "targetInstanceId": conn.instance_id,
                    "requestId": cmd.request_id,
                    "sequence": cmd.sequence,
                    "issuedAt": issued_at,
                    "expiresAt": cmd.expires_at,
                    "action": cmd.action,
                    "role": cmd.role,
                    "grantId": cmd.grant_id,
                    "params": params,
                }
            else:
                msg = {
                    "type": "command",
                    "protocolVersion": "1.0",
                    "connectionId": conn.connection_id,
                    "targetInstanceId": conn.instance_id,
                    "requestId": cmd.request_id,
                    "sequence": cmd.sequence,
                    "issuedAt": issued_at,
                    "expiresAt": cmd.expires_at,
                    "action": cmd.action,
                    "role": cmd.role,
                    "grantId": cmd.grant_id,
                    "params": cmd.params,
                }
            ok = await self._send_ws(conn, msg)
            if not ok:
                await self._disconnect_connection(conn, close_code=4408, mark_offline=True)
            return

    # ------------------------------------------------------------------
    # WSS connection lifecycle and messages
    # ------------------------------------------------------------------
    def _server_ws_error(self, code: str, fatal: bool, message: str | None = None,
                         support_code: str | None = None, retry_after_ms: int | None = None) -> dict[str, Any]:
        from .util import make_support_code, ERROR_MESSAGES
        msg = message or ERROR_MESSAGES.get("invalid_request", "הבקשה אינה תקינה.")
        return {
            "type": "error",
            "protocolVersion": "1.0",
            "code": code,
            "message": msg,
            "supportCode": support_code or make_support_code(),
            "fatal": fatal,
            "retryAfterMs": retry_after_ms,
        }

    def hello_capabilities_valid(self, caps: Any) -> bool:
        return validate_capabilities_semantic(caps)

    def _hello_supported(self, hello_range: Any) -> bool:
        try:
            lo = tuple(int(x) for x in hello_range["min"].split("."))
            hi = tuple(int(x) for x in hello_range["max"].split("."))
        except Exception:
            return False
        if lo > hi:
            return False
        return lo <= (1, 0) <= hi

    async def run_tv_socket(self, ws: Any, device: dict[str, Any]) -> None:
        # The connection object is created after a valid hello; until then only hello is accepted.
        conn: Connection | None = None
        hello_deadline = time.monotonic() + self.timing.hello_timeout_seconds
        try:
            while True:
                if conn is None:
                    timeout = max(0.01, hello_deadline - time.monotonic())
                    try:
                        msg = await asyncio.wait_for(ws.receive(), timeout=timeout)
                    except asyncio.TimeoutError:
                        await ws.close(code=4400, message=b"hello_timeout")
                        return
                else:
                    msg = await ws.receive()
                from aiohttp import WSMsgType
                if msg.type == WSMsgType.CLOSE:
                    return
                if msg.type == WSMsgType.CLOSED or msg.type == WSMsgType.CLOSING:
                    return
                if msg.type == WSMsgType.ERROR:
                    return
                if msg.type == WSMsgType.BINARY:
                    err = self._server_ws_error("invalid_message", True)
                    if conn is not None:
                        await self._send_ws(conn, err)
                    else:
                        await ws.send_str(json.dumps(err, ensure_ascii=False))
                    await ws.close(code=4400, message=b"binary_frame")
                    return
                if msg.type != WSMsgType.TEXT:
                    continue
                if len(msg.data.encode("utf-8")) > 65536:
                    await ws.close(code=1009, message=b"frame_too_large")
                    return
                try:
                    data = json.loads(msg.data)
                except Exception:
                    await ws.send_json(self._server_ws_error("decode_error", True))
                    await ws.close(code=4400, message=b"decode_error")
                    return
                if not isinstance(data, dict):
                    await ws.send_json(self._server_ws_error("invalid_message", True))
                    await ws.close(code=4400, message=b"invalid_message")
                    return
                if conn is None:
                    if data.get("type") != "hello":
                        await ws.send_json(self._server_ws_error("out_of_order", True))
                        await ws.close(code=4400, message=b"hello_required")
                        return
                    # Validate hello schema and semantics.
                    if self.contracts.errors("ws-client.schema.json#/$defs/HelloMessage", data):
                        await ws.send_json(self._server_ws_error("invalid_message", True))
                        await ws.close(code=4400, message=b"invalid_hello")
                        return
                    if data["deviceId"] != device["id"] or device["revoked_at"]:
                        await ws.send_json(self._server_ws_error("invalid_message", True))
                        await ws.close(code=4401, message=b"device_mismatch")
                        self.audit("session.reject", "denied")
                        return
                    if not self._hello_supported(data["supportedProtocol"]):
                        await ws.send_json({
                            "type": "hello.reject",
                            "protocolVersion": "1.0",
                            "code": "protocol_version_mismatch",
                            "supportedProtocol": {"min": "1.0", "max": "1.0"},
                            "message": "גרסת הפרוטוקול אינה תואמת. יש לעדכן את מסך ולצמד מחדש במידת הצורך.",
                            "supportCode": "SUP-VER001",
                        })
                        await ws.close(code=4400, message=b"protocol_version_mismatch")
                        self.audit("session.reject", "rejected")
                        return
                    if not self.hello_capabilities_valid(data.get("capabilities")):
                        await ws.send_json(self._server_ws_error("invalid_message", True))
                        await ws.close(code=4400, message=b"invalid_capabilities")
                        return
                    async with self._lock:
                        # Replace any previous connection for this device.
                        old = self.connections.get(device["id"])
                        if old is not None and old is not conn:
                            old.active = False
                            old.app_catalog = None
                            old.local_field = None
                            self._fail_pending_profile(old, "superseded")
                            self._cancel_screenshots_for_device(old.device_id)
                            self._cancel_connection_commands(old, "client_disconnected")
                            try:
                                await old.ws.close(code=4401, message=b"superseded")
                            except Exception:
                                pass
                        capabilities = data.get("capabilities") or {}
                        profile_caps = capabilities.get("profile") if isinstance(capabilities, dict) else None
                        conn = Connection(
                            device_id=device["id"],
                            room_id=device["room_id"],
                            connection_id=make_id("conn"),
                            instance_id=data["instanceId"],
                            ws=ws,
                            hello_received=True,
                            last_activity_mono=time.monotonic(),
                            last_seen_at=now_iso(),
                            profile_atomic_commit=isinstance(profile_caps, dict)
                            and profile_caps.get("atomicCommit") is True,
                        )
                        self.connections[device["id"]] = conn
                        # A reconnect of the same process retains its current snapshot.
                        if old is None or old.instance_id != conn.instance_id:
                            self.store.execute(
                                "UPDATE devices SET state_revision=0, state_json=NULL WHERE id=?",
                                (device["id"],),
                            )
                        self.store.execute(
                            "UPDATE devices SET last_seen=?, versions_json=?, capabilities_json=? WHERE id=?",
                            (now_iso(), canonical_json(data["app"]), canonical_json(data["capabilities"]), device["id"]),
                        )
                        self.audit("session.create", "ok")
                    await ws.send_json({
                        "type": "hello.ack",
                        "protocolVersion": "1.0",
                        "supportedProtocol": {"min": "1.0", "max": "1.0"},
                        "negotiatedProtocol": "1.0",
                        "connectionId": conn.connection_id,
                        "deviceId": conn.device_id,
                        "instanceId": conn.instance_id,
                        "serverTime": now_iso(),
                        "heartbeatIntervalMs": int(self.timing.heartbeat_interval_seconds * 1000),
                        "heartbeatTimeoutMs": int(self.timing.heartbeat_timeout_seconds * 1000),
                        "commandExpiryMs": int(self.timing.command_expiry_ms),
                        "openLinkExpiryMs": int(self.timing.open_link_expiry_ms),
                        "updateCommandExpiryMs": int(self.timing.update_command_expiry_ms),
                        "dedupeWindowMs": int(self.timing.dedupe_window_seconds * 1000),
                        "hubCapabilities": {
                            "commandBroker": True,
                            "openLinkRelay": True,
                            "profileEtags": True,
                            "updateCommands": True,
                            "grantRevocation": True,
                            "appCatalog": True,
                            "profileAtomicCommit": True,
                            "localFieldTyping": True,
                            "homeScreenshot": True,
                            "transfers": True,
                        },
                    })
                    await self.transfers.on_tv_connected(conn)
                    continue
                # Post-hello messages.
                conn.last_activity_mono = time.monotonic()
                conn.last_seen_at = now_iso()
                await self._handle_ws_message(conn, data, device)
        except asyncio.CancelledError:
            raise
        except Exception:
            # Fail closed without exposing sensitive payloads in logs.
            try:
                if not ws.closed:
                    await ws.close(code=1011, message=b"internal_error")
            except Exception:
                pass
        finally:
            if conn is not None:
                await self._disconnect_connection(conn, close_code=1000, mark_offline=True)

    async def _handle_ws_message(self, conn: Connection, data: dict[str, Any], device: dict[str, Any]) -> None:
        msg_type = data.get("type")
        if data.get("deviceId") != conn.device_id or data.get("instanceId") != conn.instance_id:
            await self._send_ws(conn, self._server_ws_error("stale_instance", True))
            await self._close_conn(conn, 4401, "stale_instance")
            return
        if msg_type == "state":
            if self.contracts.errors("ws-client.schema.json#/$defs/StateMessage", data):
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
            if not validate_device_state_semantic(data.get("state")):
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
            async with self._lock:
                if self.connections.get(conn.device_id) is not conn:
                    return
                state = data["state"]
                current = self.store.fetchone(
                    "SELECT state_revision, state_json FROM devices WHERE id=?",
                    (conn.device_id,),
                )
                if current and state["stateRevision"] < current["state_revision"]:
                    await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                    return
                previous_state = None
                if current and current["state_json"]:
                    try:
                        parsed_previous = json.loads(current["state_json"])
                    except Exception:
                        parsed_previous = None
                    if isinstance(parsed_previous, dict):
                        previous_state = parsed_previous
                self.store.execute(
                    "UPDATE devices SET state_json=?, state_revision=?, last_seen=? WHERE id=?",
                    (canonical_json(state), state["stateRevision"], now_iso(), conn.device_id),
                )
                self.transfers.on_tv_state_changed(
                    conn.device_id, previous_state, state
                )
                new_local_field = state.get("localField")
                field_cfg = self._local_field_config(state.get("capabilities"))
                if isinstance(new_local_field, dict) and (
                    field_cfg is None or new_local_field.get("token") not in field_cfg["fieldTokens"]
                ):
                    new_local_field = None
                if new_local_field != conn.local_field:
                    conn.local_field = new_local_field
                    self._invalidate_field_commands(conn, "field_blurred")
                else:
                    conn.local_field = new_local_field
                self._check_screenshot_state_locked(conn, state)
                if (state.get("localApproval") or {}).get("active") is True:
                    await self._cancel_connection_all(conn, "local_approval_modal")
                await self._dispatch_next(conn)
            await self._evaluate_pending_profile_state(conn, int(state.get("profileRevision", -1)))
        elif msg_type == "heartbeat":
            if self.contracts.errors("ws-client.schema.json#/$defs/HeartbeatMessage", data):
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
            async with self._lock:
                self.store.execute(
                    "UPDATE devices SET last_heartbeat_at=?, last_seen=? WHERE id=?",
                    (now_iso(), now_iso(), conn.device_id),
                )
                dev = self.store.fetchone("SELECT state_revision FROM devices WHERE id=?", (conn.device_id,))
                ack_rev = int(dev["state_revision"]) if dev else 0
            await self._send_ws(conn, {
                "type": "heartbeat.ack",
                "protocolVersion": "1.0",
                "deviceId": conn.device_id,
                "serverTime": now_iso(),
                "acknowledgedStateRevision": ack_rev,
            })
        elif msg_type == "command.result":
            await self._handle_command_result(conn, data)
        elif msg_type == "update.result":
            await self._handle_update_result(conn, data)
        elif msg_type == "update.state":
            await self._handle_update_state(conn, data)
        elif msg_type == "app.catalog":
            await self._handle_app_catalog(conn, data, device)
        elif msg_type == "app.icon":
            await self._handle_app_icon(conn, data)
        elif msg_type == "profile.result":
            await self._handle_profile_result(conn, data)
        elif msg_type == "screenshot.result":
            await self._handle_screenshot_result(conn, data)
        elif msg_type == "error":
            # Client error is accepted as diagnostic only; never trusted as a
            # success result. If a TV reports an unknown/unsupported pending
            # message, fail that profile commit closed immediately.
            if conn.pending_profile is not None and data.get("code") in (
                "unknown_type", "invalid_message", "out_of_order", "decode_error"
            ):
                self._fail_pending_profile(conn, "client_error")
            if data.get("code") == "unknown_type":
                async with self._lock:
                    rec = self._pending_screenshot_for_connection(conn)
                    if rec is not None:
                        self._mark_screenshot_terminal_locked(
                            rec, "failed", {"code": "unsupported", "retryable": False}, time.monotonic()
                        )
                        self.audit("screenshot.result", "rejected")
            return
        elif msg_type == "hello":
            await self._send_ws(conn, self._server_ws_error("out_of_order", False))
        else:
            await self._send_ws(conn, self._server_ws_error("unknown_type", False))

    async def _handle_profile_result(self, conn: Connection, data: dict[str, Any]) -> None:
        if self.contracts.errors("ws-client.schema.json#/$defs/ProfileResultMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        status = data.get("status")
        rejection = data.get("rejection")
        revision = data.get("revision")
        etag = data.get("etag")
        if etag != f'"masach-profile-v1:{revision}:owner"':
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        if status == "applied" and rejection is not None:
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        if status == "rejected":
            if not isinstance(rejection, dict) or rejection.get("code") not in PROFILE_COMMIT_REJECTION_CODES:
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
        elif status != "applied":
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        pending = conn.pending_profile
        if pending is None or data.get("requestId") != pending.request_id:
            await self._send_ws(conn, self._server_ws_error("out_of_order", False))
            return
        # Keep pending_profile set until the commit/replay coroutine finishes
        # finalizing the durable pending row so a racing state message cannot
        # schedule a same-requestId replay for an already acknowledged commit.
        if pending.future.done():
            return
        if status == "applied":
            expected_rev = pending.expected_revision + 1
            expected_etag = self._profile_etag(expected_rev, "owner")
            if revision != expected_rev or etag != expected_etag:
                pending.future.set_result({"_transport_error": "invalid_ack"})
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
        pending.future.set_result(data)

    async def _handle_screenshot_result(self, conn: Connection, data: dict[str, Any]) -> None:
        if self.contracts.errors("screenshot.schema.json#/$defs/ScreenshotResultMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        status = data.get("status")
        rejection = data.get("rejection")
        if status in ("rejected", "failed") and not isinstance(rejection, dict):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        if status == "cancelled" and rejection is not None:
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        async with self._lock:
            rec = self.screenshots.get((conn.device_id, data["requestId"]))
            if (
                rec is None
                or rec.connection_id != conn.connection_id
                or rec.instance_id != conn.instance_id
                or data.get("instanceId") != conn.instance_id
            ):
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            if rec.status != "pending_approval":
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            now_mono = time.monotonic()
            if now_mono >= rec.expires_mono:
                self._mark_screenshot_terminal_locked(rec, "expired", {"code": "approval_expired", "retryable": True}, now_mono)
                self.audit("screenshot.result", "expired")
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            effective = rejection if isinstance(rejection, dict) else {"code": "cancelled", "retryable": True}
            rec.status = status
            rec.completed_at = data.get("completedAt")
            rec.rejection = dict(effective)
            rec.image = None
            rec.meta = None
            rec.cleanup_mono = now_mono + max(1.0, self.timing.screenshot_delivery_ttl_seconds)
            self.audit("screenshot.result", "rejected")

    async def _handle_command_result(self, conn: Connection, data: dict[str, Any]) -> None:
        if self.contracts.errors("ws-client.schema.json#/$defs/CommandResultMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        if data["status"] == "applied":
            if not validate_command_result_detail(data.get("result"), None):
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
        elif data["status"] == "rejected":
            if not isinstance(data.get("rejection"), dict):
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
        elif data["status"] == "cancelled":
            if data.get("result") is not None or data.get("rejection") is not None:
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
        async with self._lock:
            cmd = self.command_index.get((conn.device_id, data["requestId"]))
            if cmd is None or cmd.kind != "command" or cmd.sequence != data["sequence"] or conn.in_flight is not cmd:
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            if cmd.status != "pending":
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            # Only an explicit TV refusal can trigger the private YouTube fallback.
            # Never replay a timed-out, duplicate, or already applied key.
            if (self.paired_navigation is not None and data["status"] == "rejected"
                    and data["rejection"]["code"] == "not_foreground"
                    and not data.get("duplicate") and self.paired_navigation.send(conn, cmd)):
                outcome = "selected" if cmd.action == "select" else "navigated"
                data = {**data, "status": "applied", "rejection": None,
                        "result": {"outcome": outcome, "disposition": None, "handedOff": False}}
            if data["status"] == "applied":
                if not validate_command_result_detail(data.get("result"), cmd.action):
                    await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                    return
                cmd.status = "applied"
                cmd.result = data.get("result")
                cmd.rejection = None
                cmd.completed_at = data.get("completedAt")
            elif data["status"] == "rejected":
                cmd.status = "rejected"
                cmd.result = None
                cmd.rejection = data.get("rejection")
                cmd.completed_at = data.get("completedAt")
            else:
                cmd.status = "cancelled"
                cmd.result = None
                cmd.rejection = None
                cmd.completed_at = data.get("completedAt")
            self.audit("command.result", "ok")
            if cmd.action == "stopPlayback" and cmd.status == "applied":
                self.transfers.on_stop_playback(conn.device_id)
            if cmd.action == "openLink":
                self.audit("open_link.result", "ok" if cmd.status == "applied" else "rejected")
                self._clear_sensitive_params(cmd)
            elif cmd.action == "field.type":
                self._clear_sensitive_params(cmd)
            if cmd.status == "applied" and cmd.grant_id:
                # Consume single-item guest grant after successful physical handoff.
                grant = self.store.fetchone("SELECT * FROM grants WHERE grant_id=?", (cmd.grant_id,))
                if grant and grant["role"] == "guest_share":
                    scope = json.loads(grant["scope_json"])
                    if scope.get("kind") == "single_link_item":
                        now = now_dt()
                        now_mono = time.monotonic()
                        self._create_guest_receipts_locked(grant, cmd, now, now_mono)
                        scope["remainingItems"] = max(0, int(scope.get("remainingItems", 1)) - 1)
                        self.store.execute(
                            "UPDATE grants SET scope_json=? WHERE grant_id=?",
                            (canonical_json(scope), grant["grant_id"]),
                        )
                        self._revoke_grant_row(grant["grant_id"], now_iso(), now_mono, "local_control_ended")
            conn.in_flight = None
            await self._dispatch_next(conn)

    async def _handle_update_result(self, conn: Connection, data: dict[str, Any]) -> None:
        if self.contracts.errors("ws-client.schema.json#/$defs/UpdateResultMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        if not validate_ws_update_result(data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        async with self._lock:
            cmd = self.command_index.get((conn.device_id, data["requestId"]))
            if cmd is None or cmd.kind != "update" or cmd.sequence != data["sequence"] or conn.in_flight is not cmd:
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            if cmd.status != "pending" or cmd.action != data.get("action"):
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            if data["status"] == "applied":
                cmd.status = "applied"
                cmd.rejection_code = None
            elif data["status"] == "rejected":
                cmd.status = "rejected"
                cmd.rejection = data.get("rejection")
                cmd.rejection_code = data["rejection"]["code"]
            else:
                cmd.status = "cancelled"
            cmd.completed_at = data.get("completedAt")
            self.audit("command.result", "ok")
            conn.in_flight = None
            await self._dispatch_next(conn)

    async def _handle_update_state(self, conn: Connection, data: dict[str, Any]) -> None:
        if self.contracts.errors("ws-client.schema.json#/$defs/UpdateStateMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        us = data.get("updateState")
        if not validate_update_state_semantic(us):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        async with self._lock:
            self.store.execute(
                """INSERT INTO device_updates(device_id, state_json, revision, updated_at)
                   VALUES(?,?,?,?)
                   ON CONFLICT(device_id) DO UPDATE SET state_json=excluded.state_json,
                   revision=excluded.revision, updated_at=excluded.updated_at""",
                (conn.device_id, canonical_json(us), int(us.get("revision", 0)), now_iso()),
            )
            self.audit("update.report", "ok")

    async def _handle_app_icon(self, conn: Connection, data: dict[str, Any]) -> None:
        if self.contracts.errors("catalog.schema.json#/$defs/AppIconMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        async with self._lock:
            current = self.connections.get(conn.device_id)
            if current is not conn or not conn.active or conn.closed:
                return
            if data.get("deviceId") != conn.device_id:
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
            package_id = data["packageId"]
            if package_id not in conn.app_icons and len(conn.app_icons) >= MAX_APP_ICONS:
                return
            conn.app_icons[package_id] = data["icon"]

    async def _handle_app_catalog(self, conn: Connection, data: dict[str, Any], device: dict[str, Any]) -> None:
        if self.contracts.errors("catalog.schema.json#/$defs/AppCatalogMessage", data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        if not validate_app_catalog_semantic(data):
            await self._send_ws(conn, self._server_ws_error("invalid_message", False))
            return
        async with self._lock:
            # Only the current live authenticated connection for this enrolled
            # device/room may update the transient catalog.
            current = self.connections.get(conn.device_id)
            if current is not conn or not conn.active or conn.closed:
                await self._send_ws(conn, self._server_ws_error("stale_instance", False))
                return
            row = self.store.fetchone("SELECT id, room_id, revoked_at FROM devices WHERE id=?", (conn.device_id,))
            if (
                row is None
                or row["revoked_at"]
                or row["room_id"] != conn.room_id
                or device.get("room_id") != conn.room_id
            ):
                await self._send_ws(conn, self._server_ws_error("stale_instance", False))
                return
            if conn.app_catalog is not None and data["catalogRevision"] < conn.app_catalog.revision:
                await self._send_ws(conn, self._server_ws_error("out_of_order", False))
                return
            # Hidden package IDs may never appear in the visible projection.
            hidden = set(self._room_profile(conn.room_id)["hidden"])
            visible_apps = [
                {"packageId": item["packageId"], "label": item["label"]}
                for item in data["visibleApps"]
            ]
            if any(item["packageId"] in hidden for item in visible_apps):
                await self._send_ws(conn, self._server_ws_error("invalid_message", False))
                return
            # Keep only a fresh transient in-memory projection; profile/store
            # rows are not mutated.
            conn.app_catalog = AppCatalog(
                revision=int(data["catalogRevision"]),
                reported_at=str(data["reportedAt"]),
                received_at=now_iso(),
                visible_apps=visible_apps,
            )

    def _cancel_connection_commands(self, conn: Connection, reason: str) -> None:
        """Cancel queued/in-flight commands on disconnect/replace."""
        now_s = now_iso()
        now_mono = time.monotonic()
        # Sent awaiting result becomes terminal unknown; queued never sent becomes cancelled.
        if conn.in_flight is not None:
            cmd = conn.in_flight
            if cmd.status == "pending":
                cmd.status = "unknown"
                cmd.completed_at = None
                cmd.result = None
                cmd.rejection = None
                self._clear_sensitive_params(cmd)
                self.audit("command.result", "rejected")
            conn.in_flight = None
        while conn.queue:
            cmd = conn.queue.popleft()
            if cmd.status == "pending":
                self._mark_cancelled(cmd, now_s, now_mono, reason)
                self.audit("command.cancel", "ok")

    async def _cancel_connection_all(self, conn: Connection, reason: str) -> None:
        now_s = now_iso()
        now_mono = time.monotonic()
        remaining: deque[PendingCommand] = deque()
        for cmd in conn.queue:
            if cmd.status == "pending":
                self._mark_cancelled(cmd, now_s, now_mono, reason)
                self.audit("command.cancel", "ok")
            else:
                remaining.append(cmd)
        conn.queue = remaining
        if conn.in_flight is not None and conn.in_flight.status == "pending":
            cmd = conn.in_flight
            self._mark_cancelled(cmd, now_s, now_mono, reason)
            self.audit("command.cancel", "ok")
            conn.in_flight = None
            await self._send_cancel(conn, cmd, reason, now_s)

    async def _notify_revoke(self, conn: Connection, reason: str, revoked_at: str) -> None:
        await self._send_ws(conn, {
            "type": "revoked",
            "protocolVersion": "1.0",
            "scope": "device",
            "reason": reason,
            "revokedAt": revoked_at,
        })

    async def _close_conn(self, conn: Connection, code: int, message: str) -> None:
        conn.active = False
        conn.app_catalog = None
        conn.local_field = None
        self._fail_pending_profile(conn, "connection_closed")
        self._cancel_screenshots_for_device(conn.device_id)
        try:
            if not conn.ws.closed:
                await conn.ws.close(code=code, message=message.encode("utf-8")[:120])
        except Exception:
            pass

    async def _disconnect_connection(self, conn: Connection, close_code: int, mark_offline: bool) -> None:
        if conn.closed:
            return
        conn.closed = True
        conn.active = False
        conn.app_catalog = None
        conn.local_field = None
        self._fail_pending_profile(conn, "client_disconnected")
        self._cancel_screenshots_for_device(conn.device_id)
        self._cancel_connection_commands(conn, "client_disconnected")
        if self.connections.get(conn.device_id) is conn:
            self.connections.pop(conn.device_id, None)
            # Receiver left its live receiving state: clean up its temporary
            # video bytes/receipts (paired device identity is not revoked).
            try:
                self.transfers.on_tv_disconnected(conn.device_id)
            except Exception:
                pass
            if mark_offline:
                self.store.execute(
                    "UPDATE devices SET last_seen=? WHERE id=?",
                    (conn.last_seen_at or now_iso(), conn.device_id),
                )
        try:
            if not conn.ws.closed and close_code not in (1000,):
                await conn.ws.close(code=close_code)
        except Exception:
            pass


def validate_device_state_semantic_placeholder(caps: Any) -> bool:
    return True
