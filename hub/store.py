from __future__ import annotations

import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Iterator

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS rooms (
  id TEXT PRIMARY KEY,
  name TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS profiles (
  room_id TEXT PRIMARY KEY REFERENCES rooms(id),
  revision INTEGER NOT NULL,
  selection_mode TEXT NOT NULL,
  ord_json TEXT NOT NULL,
  hidden_json TEXT NOT NULL,
  wallpaper_id TEXT NOT NULL,
  motion_enabled INTEGER NOT NULL,
  nickname TEXT NOT NULL,
  room_name TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS profile_history (
  room_id TEXT NOT NULL REFERENCES rooms(id),
  revision INTEGER NOT NULL,
  snapshot_json TEXT NOT NULL,
  PRIMARY KEY (room_id, revision)
);
CREATE TABLE IF NOT EXISTS pending_profile_commits (
  request_id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL REFERENCES devices(id),
  room_id TEXT NOT NULL REFERENCES rooms(id),
  operation TEXT NOT NULL,
  origin_grant_id TEXT NOT NULL,
  expected_revision INTEGER NOT NULL,
  expected_etag TEXT NOT NULL,
  profile_json TEXT NOT NULL,
  profile_digest TEXT NOT NULL,
  operation_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_pending_profile_device ON pending_profile_commits(device_id);
CREATE INDEX IF NOT EXISTS idx_pending_profile_expires ON pending_profile_commits(expires_at);
CREATE TABLE IF NOT EXISTS devices (
  id TEXT PRIMARY KEY,
  room_id TEXT NOT NULL REFERENCES rooms(id),
  name TEXT,
  cert_fingerprint TEXT NOT NULL,
  cert_serial TEXT NOT NULL,
  cert_not_before TEXT NOT NULL,
  cert_not_after TEXT NOT NULL,
  public_jwk_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  revoked_at TEXT,
  revoked_reason TEXT,
  last_seen TEXT,
  versions_json TEXT,
  capabilities_json TEXT,
  state_json TEXT,
  state_revision INTEGER NOT NULL DEFAULT 0,
  last_heartbeat_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_devices_room ON devices(room_id);
CREATE TABLE IF NOT EXISTS grants (
  grant_id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL REFERENCES devices(id),
  room_id TEXT NOT NULL REFERENCES rooms(id),
  role TEXT NOT NULL,
  permissions_json TEXT NOT NULL,
  scope_json TEXT NOT NULL,
  status TEXT NOT NULL,
  created_at TEXT NOT NULL,
  expires_at TEXT,
  revoked_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_grants_device ON grants(device_id);
CREATE TABLE IF NOT EXISTS sessions (
  token_hash TEXT PRIMARY KEY,
  session_id TEXT NOT NULL,
  grant_id TEXT NOT NULL REFERENCES grants(grant_id),
  csrf_token TEXT NOT NULL,
  created_at TEXT NOT NULL,
  last_activity_at TEXT NOT NULL,
  idle_expires_at TEXT NOT NULL,
  absolute_expires_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS session_grants (
  session_id TEXT NOT NULL,
  grant_id TEXT NOT NULL REFERENCES grants(grant_id),
  PRIMARY KEY (session_id, grant_id)
);
CREATE INDEX IF NOT EXISTS idx_session_grants_grant ON session_grants(grant_id);
CREATE TABLE IF NOT EXISTS challenges (
  id TEXT PRIMARY KEY,
  purpose TEXT NOT NULL,
  nonce TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  used INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL,
  device_id TEXT,
  room_id TEXT,
  auth_fingerprint TEXT
);
CREATE TABLE IF NOT EXISTS recovery_certs (
  fingerprint TEXT PRIMARY KEY,
  device_id TEXT NOT NULL REFERENCES devices(id),
  room_id TEXT NOT NULL,
  old_cert_not_after TEXT NOT NULL,
  recovery_until TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_recovery_device ON recovery_certs(device_id);
CREATE TABLE IF NOT EXISTS invitations (
  id TEXT PRIMARY KEY,
  room_id TEXT NOT NULL,
  room_name TEXT NOT NULL,
  code_hash TEXT NOT NULL UNIQUE,
  expires_at TEXT NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS tv_pairing_sessions (
  id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL REFERENCES devices(id),
  room_id TEXT NOT NULL REFERENCES rooms(id),
  room_name TEXT NOT NULL,
  requested_role TEXT NOT NULL,
  code_hash TEXT NOT NULL UNIQUE,
  verification_number TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS claims (
  id TEXT PRIMARY KEY,
  kind TEXT NOT NULL,
  invitation_id TEXT,
  pairing_session_id TEXT,
  browser_session_id TEXT,
  room_id TEXT NOT NULL,
  room_name TEXT NOT NULL,
  requested_role TEXT,
  public_jwk_json TEXT NOT NULL,
  thumbprint TEXT NOT NULL,
  verification_number TEXT NOT NULL,
  poll_secret_hash TEXT NOT NULL,
  status TEXT NOT NULL,
  status_reason TEXT,
  decided_at TEXT,
  expires_at TEXT NOT NULL,
  created_at TEXT NOT NULL,
  grant_id TEXT,
  enrollment_json TEXT,
  delivered INTEGER NOT NULL DEFAULT 0,
  tv_info_json TEXT
);
CREATE INDEX IF NOT EXISTS idx_claims_status ON claims(status, expires_at);
CREATE TABLE IF NOT EXISTS device_updates (
  device_id TEXT PRIMARY KEY REFERENCES devices(id),
  state_json TEXT NOT NULL,
  revision INTEGER NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS audit (
  occurred_at TEXT NOT NULL,
  action_id TEXT PRIMARY KEY,
  action_type TEXT NOT NULL,
  result TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_audit_occurred ON audit(occurred_at);
"""


class Store:
    def __init__(self, db_path: Path) -> None:
        db_path.parent.mkdir(parents=True, exist_ok=True)
        self.db_path = db_path
        self.conn = sqlite3.connect(str(db_path), check_same_thread=False, isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA foreign_keys=ON")
        self.conn.execute("PRAGMA busy_timeout=5000")
        self.conn.executescript(SCHEMA)
        # Backwards-compatible local migration for data dirs created by the
        # earlier development snapshot before renewal-bound challenges.
        cols = {row[1] for row in self.conn.execute("PRAGMA table_info(challenges)").fetchall()}
        for col in ("device_id", "room_id", "auth_fingerprint"):
            if col not in cols:
                self.conn.execute(f"ALTER TABLE challenges ADD COLUMN {col} TEXT")
        # Multi-grant browser sessions and pairing-continuity binding.
        session_cols = {row[1] for row in self.conn.execute("PRAGMA table_info(sessions)").fetchall()}
        if "session_id" not in session_cols:
            self.conn.execute("ALTER TABLE sessions ADD COLUMN session_id TEXT")
        self.conn.execute(
            "UPDATE sessions SET session_id=token_hash WHERE session_id IS NULL OR session_id=''"
        )
        self.conn.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_sessions_session_id ON sessions(session_id)"
        )
        self.conn.execute(
            """INSERT OR IGNORE INTO session_grants(session_id, grant_id)
               SELECT session_id, grant_id FROM sessions"""
        )
        claim_cols = {row[1] for row in self.conn.execute("PRAGMA table_info(claims)").fetchall()}
        if "browser_session_id" not in claim_cols:
            self.conn.execute("ALTER TABLE claims ADD COLUMN browser_session_id TEXT")

    def close(self) -> None:
        self.conn.close()

    def execute(self, sql: str, params: tuple[Any, ...] = ()) -> sqlite3.Cursor:
        return self.conn.execute(sql, params)

    def fetchone(self, sql: str, params: tuple[Any, ...] = ()) -> dict[str, Any] | None:
        row = self.conn.execute(sql, params).fetchone()
        return dict(row) if row is not None else None

    def fetchall(self, sql: str, params: tuple[Any, ...] = ()) -> list[dict[str, Any]]:
        return [dict(r) for r in self.conn.execute(sql, params).fetchall()]

    @contextmanager
    def transaction(self) -> Iterator[None]:
        self.conn.execute("BEGIN IMMEDIATE")
        try:
            yield
        except BaseException:
            self.conn.execute("ROLLBACK")
            raise
        else:
            self.conn.execute("COMMIT")
