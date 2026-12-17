from __future__ import annotations

import json
import os
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit


REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CONTRACTS_DIR = REPO_ROOT / "contracts" / "v1"
DEFAULT_REMOTE_DIR = REPO_ROOT / "remote"
DEFAULT_MIRRORING_TRIAL_SAFARI_DIR = (
    REPO_ROOT / "scripts" / "mirroring-trial" / "safari"
)


@dataclass(frozen=True)
class Timing:
    """Contract constants with test-only override capability.

    Defaults are the frozen v1 constants.  Production CLI never changes them;
    tests may pass shorter values to exercise expiry/replay deterministically.
    """

    session_idle_seconds: float = 1800
    session_absolute_seconds: float = 43200
    pairing_ttl_seconds: float = 120
    pairing_max_attempts: int = 5
    challenge_ttl_seconds: float = 120
    heartbeat_interval_seconds: float = 15
    heartbeat_timeout_seconds: float = 45
    command_expiry_ms: float = 2000
    open_link_expiry_ms: float = 10000
    update_command_expiry_ms: float = 5000
    profile_commit_expiry_ms: float = 5000
    profile_pending_ttl_seconds: float = 600
    screenshot_approval_timeout_ms: float = 30000
    screenshot_delivery_ttl_seconds: float = 15
    transfer_guest_approval_seconds: float = 30.0
    dedupe_window_seconds: float = 600
    guest_receipt_seconds: float = 600
    hello_timeout_seconds: float = 10
    sweep_interval_seconds: float = 0.5
    cert_validity_seconds: float = 86400
    recovery_grace_seconds: float = 300
    pairing_rate_window_seconds: float = 60
    pairing_claim_rate: int = 30
    invitation_rate_limit: int = 10
    pairing_session_rate_limit: int = 10
    challenge_rate_limit: int = 60
    command_rate_limit: int = 300
    update_command_rate_limit: int = 120


@dataclass(frozen=True)
class HubConfig:
    public_origin: str
    bind_hosts: tuple[str, ...]
    bind_port: int
    data_dir: Path
    remote_dir: Path = DEFAULT_REMOTE_DIR
    contracts_dir: Path = DEFAULT_CONTRACTS_DIR
    tls_cert: Path | None = None
    tls_key: Path | None = None
    client_ca_cert: Path | None = None
    client_ca_key: Path | None = None
    console_socket: Path | None = None
    console_token_file: Path | None = None
    timing: Timing = field(default_factory=Timing)
    script_origins: tuple[str, ...] = ()
    transfer_limits: Any = None
    # Explicit, disabled-by-default opt-in for the 3.0 mirroring trial.
    # Setting this true installs the authenticated control-plane routes and the
    # fixed allowlist of same-origin Safari sender files in NetworkWeb.app().
    mirroring_trial_enabled: bool = False
    mirroring_trial_safari_dir: Path = DEFAULT_MIRRORING_TRIAL_SAFARI_DIR

    def __post_init__(self) -> None:
        object.__setattr__(self, "data_dir", Path(self.data_dir))
        object.__setattr__(self, "remote_dir", Path(self.remote_dir))
        object.__setattr__(self, "contracts_dir", Path(self.contracts_dir))
        object.__setattr__(
            self,
            "mirroring_trial_safari_dir",
            Path(self.mirroring_trial_safari_dir),
        )
        if not isinstance(self.mirroring_trial_enabled, bool):
            raise ValueError("mirroring_trial_enabled must be a boolean")
        for attr in ("tls_cert", "tls_key", "client_ca_cert", "client_ca_key",
                     "console_socket", "console_token_file"):
            value = getattr(self, attr)
            if value is not None:
                object.__setattr__(self, attr, Path(value))
        parts = urlsplit(self.public_origin)
        if parts.scheme != "https" or not parts.hostname:
            raise ValueError("public_origin must be an https origin with a host")
        if parts.path not in ("", "/") or parts.query or parts.fragment or parts.username or parts.password:
            raise ValueError("public_origin must not include path/query/fragment/userinfo")
        if parts.path == "/":
            object.__setattr__(self, "public_origin", f"https://{parts.netloc}")
        if not self.bind_hosts or any(not h for h in self.bind_hosts):
            raise ValueError("bind_hosts must list explicit home-network addresses")
        for host in self.bind_hosts:
            if host in ("0.0.0.0", "::", "*"):
                raise ValueError("wildcard public bind addresses are forbidden; list home-network addresses explicitly")

    @property
    def expected_host(self) -> str:
        return urlsplit(self.public_origin).netloc

    @property
    def effective_console_socket(self) -> Path:
        return self.console_socket or (self.data_dir / "console.sock")

    @property
    def effective_console_token_file(self) -> Path:
        return self.console_token_file or (self.data_dir / "console.token")


def load_config(path: str | os.PathLike[str]) -> HubConfig:
    raw = json.loads(Path(path).read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("config root must be an object")
    data_dir = Path(raw["data_dir"]).expanduser()
    if not data_dir.is_absolute():
        data_dir = (Path(path).resolve().parent / data_dir).resolve()
    def maybe_path(key: str, default: Path | None = None) -> Path | None:
        value = raw.get(key)
        if value is None:
            return default
        p = Path(value).expanduser()
        if not p.is_absolute():
            p = (Path(path).resolve().parent / p).resolve()
        return p
    remote_dir = maybe_path("remote_dir", DEFAULT_REMOTE_DIR)
    contracts_dir = maybe_path("contracts_dir", DEFAULT_CONTRACTS_DIR)
    safari_dir = maybe_path(
        "mirroring_trial_safari_dir", DEFAULT_MIRRORING_TRIAL_SAFARI_DIR
    )
    mirroring_trial_enabled = raw.get("mirroring_trial_enabled", False)
    if not isinstance(mirroring_trial_enabled, bool):
        raise ValueError("mirroring_trial_enabled must be a boolean")
    timing_raw = raw.get("timing") or {}
    if timing_raw:
        # Test-only explicit timing overrides are not read by the CLI path
        # unless a caller directly constructs HubConfig; keep strict keys.
        allowed = set(Timing.__dataclass_fields__)
        unknown = set(timing_raw) - allowed
        if unknown:
            raise ValueError(f"unknown timing override keys: {sorted(unknown)}")
        timing = Timing(**timing_raw)
    else:
        timing = Timing()
    return HubConfig(
        public_origin=str(raw["public_origin"]),
        bind_hosts=tuple(raw["bind_hosts"]),
        bind_port=int(raw["bind_port"]),
        data_dir=data_dir,
        remote_dir=remote_dir or DEFAULT_REMOTE_DIR,
        contracts_dir=contracts_dir or DEFAULT_CONTRACTS_DIR,
        tls_cert=maybe_path("tls_cert"),
        tls_key=maybe_path("tls_key"),
        client_ca_cert=maybe_path("client_ca_cert"),
        client_ca_key=maybe_path("client_ca_key"),
        console_socket=maybe_path("console_socket"),
        console_token_file=maybe_path("console_token_file"),
        timing=timing,
        mirroring_trial_enabled=mirroring_trial_enabled,
        mirroring_trial_safari_dir=(
            safari_dir or DEFAULT_MIRRORING_TRIAL_SAFARI_DIR
        ),
    )
