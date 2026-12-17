from __future__ import annotations

import math
import re
import secrets
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Callable, Final

# SPEC S1: both ends validate against the hub every second and stop
# independently after five seconds without authorization.
FRESHNESS_INTERVAL_SECONDS: Final[float] = 1.0
AUTHORIZATION_TIMEOUT_SECONDS: Final[float] = 5.0
# Match the trial receiver's session-list parser cap (64).  Terminal sessions
# are retained only within this bound; non-stopped sessions are never evicted.
MAX_RETAINED_SESSIONS: Final[int] = 64
_TIME_EPSILON: Final[float] = 1e-9


class MirroringError(Exception):
    """Base error for the in-memory mirroring coordinator.

    Messages are intentionally generic and never contain session identifiers,
    device identifiers, or tokens.
    """


class PolicyViolationError(MirroringError):
    pass


class RegistrationError(MirroringError):
    pass


class ConcurrentSessionError(MirroringError):
    pass


class SessionAccessDeniedError(MirroringError):
    pass


class InvalidPartyError(MirroringError):
    pass


class InvalidSequenceError(MirroringError):
    pass


class StaleReplayError(MirroringError):
    pass


class StaleProbeError(MirroringError):
    pass


class InvalidProbeError(MirroringError):
    pass


class PhysicalApprovalRequiredError(MirroringError):
    pass


class ConsentRequiredError(MirroringError):
    pass


class ApprovalRequiredError(MirroringError):
    pass


class InvalidStateError(MirroringError):
    pass


class EndpointDecisionError(MirroringError):
    pass


class DeviceKind(str, Enum):
    TV = "tv"
    IOS = "ios"


class MirroringParty(str, Enum):
    TV = "tv"
    IOS = "ios"


class TvApprovalSource(str, Enum):
    PHYSICAL_TV = "physical_tv"


class SessionState(str, Enum):
    PENDING_APPROVAL = "pending_approval"
    READY = "ready"
    ACTIVE = "active"
    STOPPED = "stopped"


class StopReason(str, Enum):
    STOPPED_BY_TV = "stopped_by_tv"
    STOPPED_BY_IOS = "stopped_by_ios"
    DEVICE_LOCKED = "device_locked"
    PERMISSION_REVOKED = "permission_revoked"
    AUTHORIZATION_REVOKED = "authorization_revoked"
    TV_DISCONNECTED = "tv_disconnected"
    IOS_DISCONNECTED = "ios_disconnected"
    MEDIA_DISCONNECTED = "media_disconnected"
    AUTHORIZATION_TIMEOUT = "authorization_timeout"


@dataclass(frozen=True)
class MirroringConstraints:
    """Hard trial boundaries from SPEC S1/S2/QA10.

    The hub only coordinates authorization. Media is direct and encrypted on
    the home LAN; recording, microphone, camera and hub media transport are
    rejected. Restarting is always an explicit new session.
    """

    direct_encrypted_home_lan: bool = True
    recording: bool = False
    microphone: bool = False
    camera: bool = False
    hub_transports_media: bool = False
    auto_restart: bool = False

    def __post_init__(self) -> None:
        if not self.direct_encrypted_home_lan:
            raise PolicyViolationError("media must be direct and encrypted on the home LAN")
        if self.recording or self.microphone or self.camera:
            raise PolicyViolationError("recording, microphone, and camera are disabled")
        if self.hub_transports_media:
            raise PolicyViolationError("the hub must not transport media")
        if self.auto_restart:
            raise PolicyViolationError("automatic restart is forbidden")


DEFAULT_CONSTRAINTS: Final[MirroringConstraints] = MirroringConstraints()


@dataclass(frozen=True)
class PartyStatus:
    party: MirroringParty
    authorized: bool
    stop_required: bool
    clear_frame: bool
    stop_capture: bool
    refresh_due_mono: float | None
    authorization_deadline_mono: float | None


@dataclass(frozen=True)
class SessionSnapshot:
    session_id: str
    owner_id: str
    room_id: str
    tv_device_id: str
    ios_device_id: str
    state: SessionState
    tv_physical_approved: bool
    ios_consent_granted: bool
    can_start: bool
    started_at_mono: float | None
    stopped_at_mono: float | None
    stop_reason: StopReason | None
    stop_required: bool
    clear_frame: bool
    stop_capture: bool
    auto_restart: bool
    constraints: MirroringConstraints
    tv_status: PartyStatus
    ios_status: PartyStatus

    @property
    def media_allowed(self) -> bool:
        return self.state is SessionState.ACTIVE and not self.stop_required


@dataclass(frozen=True)
class AuthorizationDecision:
    """Response for a future endpoint's 1-second authorization poll.

    The receiver MUST turn an allowed response into a local monotonic deadline
    of at most ``valid_for_seconds`` (5 seconds) measured when the response is
    received, and MUST independently stop and clear its frame at that deadline
    even if the hub becomes unreachable and direct media keeps arriving.
    """

    session_id: str
    party: MirroringParty
    state: SessionState
    allowed: bool
    reason: str
    sequence: int
    checked_at_mono: float
    valid_for_seconds: float
    check_interval_seconds: float
    authorization_deadline_mono: float | None
    next_check_due_mono: float | None
    freshness_was_overdue: bool
    stop_local: bool
    clear_frame: bool
    stop_capture: bool
    auto_restart: bool = False


@dataclass(frozen=True)
class _Room:
    room_id: str
    owner_id: str


@dataclass(frozen=True)
class _Device:
    device_id: str
    room_id: str
    owner_id: str
    kind: DeviceKind


@dataclass
class _Session:
    session_id: str
    owner_id: str
    room_id: str
    tv_device_id: str
    ios_device_id: str
    constraints: MirroringConstraints
    state: SessionState = SessionState.PENDING_APPROVAL
    tv_physical_approved: bool = False
    ios_consent_granted: bool = False
    created_at_mono: float = 0.0
    started_at_mono: float | None = None
    stopped_at_mono: float | None = None
    stop_reason: StopReason | None = None
    last_check_at: dict[MirroringParty, float] = field(default_factory=dict)
    last_authorized_at: dict[MirroringParty, float] = field(default_factory=dict)
    last_sequence: dict[MirroringParty, int] = field(default_factory=dict)


class MirroringCoordinator:
    """Pure in-memory authorization state machine for the 3.0 trial.

    It has no network endpoints, media transport, capture, persistence,
    logging, or wall-clock dependencies. Callers (future authenticated
    endpoints and device clients) supply identities from their auth layer and
    a monotonic clock; tests supply a fake monotonic clock.
    """

    def __init__(self, clock: Callable[[], float] = time.monotonic) -> None:
        self._clock = clock
        self._rooms: dict[str, _Room] = {}
        self._devices: dict[str, _Device] = {}
        self._sessions: dict[str, _Session] = {}

    # ------------------------------------------------------------------
    # Registration
    # ------------------------------------------------------------------
    @staticmethod
    def _require_text(value: object, label: str) -> str:
        if not isinstance(value, str) or not value.strip():
            raise RegistrationError(f"{label} must be a non-empty string")
        return value

    def register_room(self, room_id: str, owner_id: str) -> None:
        room_id = self._require_text(room_id, "room_id")
        owner_id = self._require_text(owner_id, "owner_id")
        existing = self._rooms.get(room_id)
        if existing is not None:
            if existing.owner_id != owner_id:
                raise RegistrationError("room already belongs to another owner")
            return
        self._rooms[room_id] = _Room(room_id=room_id, owner_id=owner_id)

    def register_tv_device(self, device_id: str, room_id: str) -> None:
        self._register_device(device_id, room_id, DeviceKind.TV)

    def register_ios_device(self, device_id: str, room_id: str) -> None:
        self._register_device(device_id, room_id, DeviceKind.IOS)

    def _register_device(self, device_id: str, room_id: str, kind: DeviceKind) -> None:
        device_id = self._require_text(device_id, "device_id")
        room_id = self._require_text(room_id, "room_id")
        room = self._rooms.get(room_id)
        if room is None:
            raise RegistrationError("room must be registered first")
        existing = self._devices.get(device_id)
        if existing is not None:
            if (
                existing.room_id != room_id
                or existing.owner_id != room.owner_id
                or existing.kind is not kind
            ):
                raise RegistrationError("device registration conflicts")
            return
        self._devices[device_id] = _Device(
            device_id=device_id,
            room_id=room_id,
            owner_id=room.owner_id,
            kind=kind,
        )

    # ------------------------------------------------------------------
    # Session lifecycle
    # ------------------------------------------------------------------
    def request_session(
        self,
        *,
        owner_id: str,
        room_id: str,
        tv_device_id: str,
        ios_device_id: str,
        constraints: MirroringConstraints = DEFAULT_CONSTRAINTS,
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        if not isinstance(constraints, MirroringConstraints):
            raise PolicyViolationError("invalid mirroring constraints")

        room = self._rooms.get(room_id)
        if room is None or room.owner_id != owner_id:
            raise SessionAccessDeniedError("owner or room mismatch")
        self._require_registered_device(tv_device_id, room, DeviceKind.TV)
        self._require_registered_device(ios_device_id, room, DeviceKind.IOS)
        if tv_device_id == ios_device_id:
            raise RegistrationError("sender and receiver must be different devices")

        for existing in self._sessions.values():
            if existing.state is SessionState.STOPPED:
                continue
            if (
                existing.room_id == room_id
                or existing.tv_device_id == tv_device_id
                or existing.ios_device_id == ios_device_id
            ):
                raise ConcurrentSessionError("a mirroring session is already pending or active")

        session_id = secrets.token_urlsafe(18)
        while session_id in self._sessions:
            session_id = secrets.token_urlsafe(18)
        session = _Session(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            tv_device_id=tv_device_id,
            ios_device_id=ios_device_id,
            constraints=constraints,
            created_at_mono=now,
            last_check_at={},
            last_authorized_at={},
            last_sequence={MirroringParty.TV: 0, MirroringParty.IOS: 0},
        )
        self._sessions[session_id] = session
        self._prune_stopped_sessions()
        return self._snapshot(session, now)

    def approve_tv_physical(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        tv_device_id: str,
        source: TvApprovalSource | str,
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        self._require_party_device(session, MirroringParty.TV, tv_device_id)
        try:
            parsed_source = TvApprovalSource(source)
        except (TypeError, ValueError):
            raise PhysicalApprovalRequiredError(
                "TV approval must be a physical confirmation on the TV"
            ) from None
        if parsed_source is not TvApprovalSource.PHYSICAL_TV:
            raise PhysicalApprovalRequiredError(
                "TV approval must be a physical confirmation on the TV"
            )
        if session.state is SessionState.STOPPED:
            raise InvalidStateError("session is stopped")
        if session.tv_physical_approved:
            raise StaleReplayError("TV approval was already recorded")
        if session.state is not SessionState.PENDING_APPROVAL:
            raise InvalidStateError("session cannot accept TV approval in its current state")
        session.tv_physical_approved = True
        self._advance_pending(session)
        return self._snapshot(session, now)

    def consent_ios(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        ios_device_id: str,
        consent: bool,
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        self._require_party_device(session, MirroringParty.IOS, ios_device_id)
        if consent is not True:
            raise ConsentRequiredError("explicit iOS consent is required before start")
        if session.state is SessionState.STOPPED:
            raise InvalidStateError("session is stopped")
        if session.ios_consent_granted:
            raise StaleReplayError("iOS consent was already recorded")
        if session.state is not SessionState.PENDING_APPROVAL:
            raise InvalidStateError("session cannot accept iOS consent in its current state")
        session.ios_consent_granted = True
        self._advance_pending(session)
        return self._snapshot(session, now)

    def start_session(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        tv_device_id: str,
        ios_device_id: str,
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        self._require_party_device(session, MirroringParty.TV, tv_device_id)
        self._require_party_device(session, MirroringParty.IOS, ios_device_id)
        if session.state is SessionState.STOPPED:
            raise InvalidStateError("stopped sessions cannot be restarted")
        if session.state is SessionState.ACTIVE:
            raise InvalidStateError("session is already active")
        if not (session.tv_physical_approved and session.ios_consent_granted):
            raise ApprovalRequiredError("physical TV approval and iOS consent are required")
        if session.state is not SessionState.READY:
            raise ApprovalRequiredError("approvals are not complete")

        session.state = SessionState.ACTIVE
        session.started_at_mono = now
        for party in (MirroringParty.TV, MirroringParty.IOS):
            session.last_check_at[party] = now
            session.last_authorized_at[party] = now
        return self._snapshot(session, now)

    # ------------------------------------------------------------------
    # Freshness / authorization
    # ------------------------------------------------------------------
    def check_authorization(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
        sequence: int,
    ) -> AuthorizationDecision:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        parsed_party = self._require_party_device(session, party, device_id)

        if isinstance(sequence, bool) or not isinstance(sequence, int) or sequence <= 0:
            raise InvalidSequenceError("authorization sequence must be a positive integer")

        if session.state is not SessionState.ACTIVE:
            reason = (
                session.stop_reason.value
                if session.state is SessionState.STOPPED and session.stop_reason is not None
                else "not_started"
            )
            return AuthorizationDecision(
                session_id=session.session_id,
                party=parsed_party,
                state=session.state,
                allowed=False,
                reason=reason,
                sequence=sequence,
                checked_at_mono=now,
                valid_for_seconds=0.0,
                check_interval_seconds=FRESHNESS_INTERVAL_SECONDS,
                authorization_deadline_mono=None,
                next_check_due_mono=None,
                freshness_was_overdue=False,
                stop_local=True,
                clear_frame=True,
                stop_capture=True,
                auto_restart=False,
            )

        if sequence <= session.last_sequence[parsed_party]:
            raise StaleReplayError("authorization sequence was already used")

        previous_check = session.last_check_at[parsed_party]
        overdue = (
            now - previous_check
            > FRESHNESS_INTERVAL_SECONDS + _TIME_EPSILON
        )
        session.last_sequence[parsed_party] = sequence
        session.last_check_at[parsed_party] = now
        session.last_authorized_at[parsed_party] = now
        return AuthorizationDecision(
            session_id=session.session_id,
            party=parsed_party,
            state=session.state,
            allowed=True,
            reason="active",
            sequence=sequence,
            checked_at_mono=now,
            valid_for_seconds=AUTHORIZATION_TIMEOUT_SECONDS,
            check_interval_seconds=FRESHNESS_INTERVAL_SECONDS,
            authorization_deadline_mono=now + AUTHORIZATION_TIMEOUT_SECONDS,
            next_check_due_mono=now + FRESHNESS_INTERVAL_SECONDS,
            freshness_was_overdue=overdue,
            stop_local=False,
            clear_frame=False,
            stop_capture=False,
            auto_restart=False,
        )

    def tick(self) -> tuple[SessionSnapshot, ...]:
        """Expire active sessions whose side missed the 5-second cutoff."""
        now = self._clock()
        expired = self._expire_due(now)
        self._prune_stopped_sessions()
        return tuple(self._snapshot(session, now) for session in expired)

    # ------------------------------------------------------------------
    # Teardown from either side / owner
    # ------------------------------------------------------------------
    def stop_session(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
    ) -> SessionSnapshot:
        return self._side_stop(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            party=party,
            device_id=device_id,
            reason_by_party={
                MirroringParty.TV: StopReason.STOPPED_BY_TV,
                MirroringParty.IOS: StopReason.STOPPED_BY_IOS,
            },
        )

    def lock_session(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
    ) -> SessionSnapshot:
        return self._side_stop(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            party=party,
            device_id=device_id,
            reason_by_party={
                MirroringParty.TV: StopReason.DEVICE_LOCKED,
                MirroringParty.IOS: StopReason.DEVICE_LOCKED,
            },
        )

    def report_permission_revoked(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
    ) -> SessionSnapshot:
        return self._side_stop(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            party=party,
            device_id=device_id,
            reason_by_party={
                MirroringParty.TV: StopReason.PERMISSION_REVOKED,
                MirroringParty.IOS: StopReason.PERMISSION_REVOKED,
            },
        )

    def disconnect_session(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
    ) -> SessionSnapshot:
        return self._side_stop(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            party=party,
            device_id=device_id,
            reason_by_party={
                MirroringParty.TV: StopReason.TV_DISCONNECTED,
                MirroringParty.IOS: StopReason.IOS_DISCONNECTED,
            },
        )

    def report_media_disconnect(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
    ) -> SessionSnapshot:
        return self._side_stop(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            party=party,
            device_id=device_id,
            reason_by_party={
                MirroringParty.TV: StopReason.MEDIA_DISCONNECTED,
                MirroringParty.IOS: StopReason.MEDIA_DISCONNECTED,
            },
        )

    def revoke_authorization(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        if session.state is not SessionState.STOPPED:
            self._stop(session, StopReason.AUTHORIZATION_REVOKED, now)
        self._prune_stopped_sessions()
        return self._snapshot(session, now)

    def get_session(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        return self._snapshot(session, now)

    # ------------------------------------------------------------------
    # Internals
    # ------------------------------------------------------------------
    def _require_registered_device(
        self,
        device_id: str,
        room: _Room,
        kind: DeviceKind,
    ) -> None:
        device = self._devices.get(device_id)
        if (
            device is None
            or device.room_id != room.room_id
            or device.owner_id != room.owner_id
            or device.kind is not kind
        ):
            raise SessionAccessDeniedError("device or room mismatch")

    def _authorized_session(
        self,
        session_id: str,
        owner_id: str,
        room_id: str,
    ) -> _Session:
        session = self._sessions.get(session_id)
        if session is None or session.owner_id != owner_id or session.room_id != room_id:
            raise SessionAccessDeniedError("session access denied")
        room = self._rooms.get(room_id)
        if room is None or room.owner_id != owner_id:
            raise SessionAccessDeniedError("session access denied")
        return session

    def _require_party_device(
        self,
        session: _Session,
        party: MirroringParty | str,
        device_id: str,
    ) -> MirroringParty:
        try:
            parsed_party = MirroringParty(party)
        except (TypeError, ValueError):
            raise InvalidPartyError("unknown mirroring party") from None
        if parsed_party is MirroringParty.TV:
            expected = session.tv_device_id
            expected_kind = DeviceKind.TV
        else:
            expected = session.ios_device_id
            expected_kind = DeviceKind.IOS
        device = self._devices.get(device_id)
        if (
            device_id != expected
            or device is None
            or device.room_id != session.room_id
            or device.owner_id != session.owner_id
            or device.kind is not expected_kind
        ):
            raise SessionAccessDeniedError("device does not match session")
        return parsed_party

    @staticmethod
    def _advance_pending(session: _Session) -> None:
        if session.tv_physical_approved and session.ios_consent_granted:
            if session.state is SessionState.PENDING_APPROVAL:
                session.state = SessionState.READY

    def _side_stop(
        self,
        *,
        session_id: str,
        owner_id: str,
        room_id: str,
        party: MirroringParty | str,
        device_id: str,
        reason_by_party: dict[MirroringParty, StopReason],
    ) -> SessionSnapshot:
        now = self._clock()
        self._expire_due(now)
        session = self._authorized_session(session_id, owner_id, room_id)
        parsed_party = self._require_party_device(session, party, device_id)
        if session.state is not SessionState.STOPPED:
            self._stop(session, reason_by_party[parsed_party], now)
        self._prune_stopped_sessions()
        return self._snapshot(session, now)

    def _stop(self, session: _Session, reason: StopReason, now: float) -> bool:
        if session.state is SessionState.STOPPED:
            return False
        session.state = SessionState.STOPPED
        session.stopped_at_mono = now
        session.stop_reason = reason
        return True

    def _prune_stopped_sessions(self) -> list[str]:
        """Drop oldest terminal sessions beyond the bounded retention cap.

        Active, pending, and ready sessions are never evicted.  Eviction only
        forgets a terminal session after its stop snapshot/flags were recorded;
        it never revives, restarts, or extends authorization for any session.
        """
        overflow = len(self._sessions) - MAX_RETAINED_SESSIONS
        if overflow <= 0:
            return []
        stopped = []
        for index, (session_id, session) in enumerate(self._sessions.items()):
            if session.state is not SessionState.STOPPED:
                continue
            stopped_at = session.stopped_at_mono
            if stopped_at is None or not math.isfinite(stopped_at):
                stopped_at = math.inf
            stopped.append((stopped_at, index, session_id))
        stopped.sort(key=lambda item: (item[0], item[1]))
        removed: list[str] = []
        for _stopped_at, _index, session_id in stopped:
            if len(self._sessions) <= MAX_RETAINED_SESSIONS:
                break
            self._sessions.pop(session_id, None)
            removed.append(session_id)
        return removed

    def _expire_due(self, now: float) -> list[_Session]:
        expired: list[_Session] = []
        for session in self._sessions.values():
            if session.state is not SessionState.ACTIVE:
                continue
            for party in (MirroringParty.TV, MirroringParty.IOS):
                deadline = (
                    session.last_authorized_at.get(party, session.started_at_mono or 0.0)
                    + AUTHORIZATION_TIMEOUT_SECONDS
                )
                if now + _TIME_EPSILON >= deadline:
                    if self._stop(session, StopReason.AUTHORIZATION_TIMEOUT, now):
                        expired.append(session)
                    break
        return expired

    def _snapshot(self, session: _Session, now: float) -> SessionSnapshot:
        tv_status = self._party_status(session, MirroringParty.TV, now)
        ios_status = self._party_status(session, MirroringParty.IOS, now)
        stopped = session.state is SessionState.STOPPED
        active = session.state is SessionState.ACTIVE
        return SessionSnapshot(
            session_id=session.session_id,
            owner_id=session.owner_id,
            room_id=session.room_id,
            tv_device_id=session.tv_device_id,
            ios_device_id=session.ios_device_id,
            state=session.state,
            tv_physical_approved=session.tv_physical_approved,
            ios_consent_granted=session.ios_consent_granted,
            can_start=(
                session.state is SessionState.READY
                and session.tv_physical_approved
                and session.ios_consent_granted
            ),
            started_at_mono=session.started_at_mono,
            stopped_at_mono=session.stopped_at_mono,
            stop_reason=session.stop_reason,
            stop_required=not active or stopped or not tv_status.authorized or not ios_status.authorized,
            clear_frame=not active or stopped or not tv_status.authorized or not ios_status.authorized,
            stop_capture=not active or stopped or not tv_status.authorized or not ios_status.authorized,
            auto_restart=False,
            constraints=session.constraints,
            tv_status=tv_status,
            ios_status=ios_status,
        )

    def _party_status(
        self,
        session: _Session,
        party: MirroringParty,
        now: float,
    ) -> PartyStatus:
        active = session.state is SessionState.ACTIVE
        if not active:
            return PartyStatus(
                party=party,
                authorized=False,
                stop_required=True,
                clear_frame=True,
                stop_capture=True,
                refresh_due_mono=None,
                authorization_deadline_mono=None,
            )
        last_authorized = session.last_authorized_at.get(
            party, session.started_at_mono or now
        )
        deadline = last_authorized + AUTHORIZATION_TIMEOUT_SECONDS
        authorized = now + _TIME_EPSILON < deadline
        refresh_due = (
            session.last_check_at.get(party, session.started_at_mono or now)
            + FRESHNESS_INTERVAL_SECONDS
        )
        return PartyStatus(
            party=party,
            authorized=authorized,
            stop_required=not authorized,
            clear_frame=not authorized,
            stop_capture=not authorized,
            refresh_due_mono=refresh_due,
            authorization_deadline_mono=deadline,
        )


class EndpointCutoffGuard:
    """Reference local cutoff guard for a future iOS sender or TV receiver.

    It uses only the endpoint's own monotonic clock and never extends a
    deadline from media frames, server wall clocks, or a longer server value.
    After five seconds without a fresh allowed decision, or after any local
    stop/lock/revoke/disconnect event, it latches stopped and refuses to
    restart. A real receiver MUST independently enforce this cutoff and clear
    its frame/stop playback even if direct media is still arriving and the hub
    is unreachable.

    Wire-bound decisions carry a ``probe_id`` and must match a pending probe
    registered with :meth:`begin_probe`. The resulting deadline is measured
    from the local probe send time, not the reply receipt time, so a delayed
    reply can never extend authorization beyond five seconds from probe send.
    """

    _PROBE_ID_RE = re.compile(r"[A-Za-z0-9._:-]{1,64}\Z")

    def __init__(
        self,
        *,
        session_id: str,
        party: MirroringParty | str,
        clock: Callable[[], float] = time.monotonic,
        timeout_seconds: float = AUTHORIZATION_TIMEOUT_SECONDS,
        check_interval_seconds: float = FRESHNESS_INTERVAL_SECONDS,
    ) -> None:
        if (
            isinstance(timeout_seconds, bool)
            or not isinstance(timeout_seconds, (int, float))
            or not math.isfinite(timeout_seconds)
            or not (0.0 < timeout_seconds <= AUTHORIZATION_TIMEOUT_SECONDS)
        ):
            raise PolicyViolationError("local cutoff must not exceed five seconds")
        if (
            isinstance(check_interval_seconds, bool)
            or not isinstance(check_interval_seconds, (int, float))
            or not math.isfinite(check_interval_seconds)
            or not (0.0 < check_interval_seconds <= FRESHNESS_INTERVAL_SECONDS)
        ):
            raise PolicyViolationError("freshness check interval must not exceed one second")
        try:
            parsed_party = MirroringParty(party)
        except (TypeError, ValueError):
            raise InvalidPartyError("unknown mirroring party") from None
        self._session_id = session_id
        self._party = parsed_party
        self._clock = clock
        self._timeout_seconds = float(timeout_seconds)
        self._check_interval_seconds = float(check_interval_seconds)
        self._created_mono = self._clock()
        self._deadline_mono: float | None = None
        self._next_check_mono: float | None = None
        self._last_sequence: int | None = None
        self._last_probe_sequence: int = 0
        self._pending_probe: tuple[str, int, float] | None = None
        self._stopped = False
        self._stop_reason: str | None = None

    @property
    def session_id(self) -> str:
        return self._session_id

    @property
    def party(self) -> MirroringParty:
        return self._party

    @property
    def stopped(self) -> bool:
        return self._stopped

    @property
    def stop_reason(self) -> str | None:
        return self._stop_reason

    @property
    def deadline_mono(self) -> float | None:
        return self._deadline_mono

    @property
    def last_sequence(self) -> int | None:
        return self._last_sequence

    @property
    def next_probe_sequence(self) -> int:
        return max(self._last_sequence or 0, self._last_probe_sequence) + 1

    def begin_probe(
        self,
        probe_id: str,
        *,
        sequence: int | None = None,
        now: float | None = None,
    ) -> int:
        """Register the locally sent probe and return its strict sequence."""
        if self._stopped:
            raise InvalidStateError("endpoint guard is stopped; a new session is required")
        if (
            not isinstance(probe_id, str)
            or self._PROBE_ID_RE.fullmatch(probe_id) is None
        ):
            raise InvalidProbeError("probe identifier is invalid")
        if sequence is None:
            sequence = self.next_probe_sequence
        if isinstance(sequence, bool) or not isinstance(sequence, int) or sequence <= 0:
            raise InvalidSequenceError("authorization sequence must be a positive integer")
        if sequence <= self._last_probe_sequence or (
            self._last_sequence is not None and sequence <= self._last_sequence
        ):
            raise StaleProbeError("authorization probe sequence is stale")
        sent_at = self._clock() if now is None else now
        self._last_probe_sequence = sequence
        self._pending_probe = (probe_id, sequence, sent_at)
        return sequence

    def accept_decision(
        self,
        decision: AuthorizationDecision,
        *,
        probe_id: str | None = None,
        now: float | None = None,
    ) -> bool:
        if decision.session_id != self._session_id or decision.party is not self._party:
            raise EndpointDecisionError("decision does not match endpoint")
        if decision.auto_restart:
            raise PolicyViolationError("automatic restart is forbidden")
        if self._stopped:
            raise InvalidStateError("endpoint guard is stopped; a new session is required")
        if (
            isinstance(decision.sequence, bool)
            or not isinstance(decision.sequence, int)
            or decision.sequence <= 0
        ):
            raise InvalidSequenceError("authorization sequence must be a positive integer")
        if self._last_sequence is not None and decision.sequence <= self._last_sequence:
            raise StaleReplayError("authorization decision is stale")
        current = self._clock() if now is None else now
        base_time = current
        if probe_id is not None:
            pending = self._pending_probe
            if (
                pending is None
                or pending[0] != probe_id
                or pending[1] != decision.sequence
            ):
                raise StaleProbeError("authorization decision does not match pending probe")
            self._pending_probe = None
            base_time = pending[2]
        if not decision.allowed or decision.stop_local or decision.state is not SessionState.ACTIVE:
            self.stop(decision.reason or "not_authorized")
            return False
        raw_validity = decision.valid_for_seconds
        if (
            isinstance(raw_validity, bool)
            or not isinstance(raw_validity, (int, float))
            or not math.isfinite(raw_validity)
            or raw_validity <= 0.0
        ):
            self.stop("invalid_validity")
            return False
        valid_for = min(self._timeout_seconds, float(raw_validity))
        deadline = base_time + valid_for
        if probe_id is not None and current + _TIME_EPSILON >= deadline:
            self._pending_probe = None
            self.stop("authorization_timeout")
            return False
        self._last_sequence = decision.sequence
        self._deadline_mono = deadline
        self._next_check_mono = current + self._check_interval_seconds
        return True

    def media_allowed(self, now: float | None = None) -> bool:
        current = self._clock() if now is None else now
        if self._stopped:
            return False
        if self._deadline_mono is None:
            initial_deadline = self._created_mono + self._timeout_seconds
            if current + _TIME_EPSILON >= initial_deadline:
                self.stop("authorization_timeout")
            return False
        if current + _TIME_EPSILON >= self._deadline_mono:
            self.stop("authorization_timeout")
            return False
        return True

    def should_cutoff(self, now: float | None = None) -> bool:
        return not self.media_allowed(now)

    def refresh_due(self, now: float | None = None) -> bool:
        current = self._clock() if now is None else now
        if self._stopped or self._next_check_mono is None:
            return True
        return current + _TIME_EPSILON >= self._next_check_mono

    def stop(self, reason: str) -> None:
        if not self._stopped:
            self._stopped = True
            self._stop_reason = reason
            self._pending_probe = None
