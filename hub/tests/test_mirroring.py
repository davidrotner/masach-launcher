from __future__ import annotations

import unittest
from dataclasses import replace

from hub.mirroring import (
    AUTHORIZATION_TIMEOUT_SECONDS,
    FRESHNESS_INTERVAL_SECONDS,
    MAX_RETAINED_SESSIONS,
    ApprovalRequiredError,
    ConcurrentSessionError,
    ConsentRequiredError,
    EndpointCutoffGuard,
    EndpointDecisionError,
    InvalidPartyError,
    InvalidSequenceError,
    InvalidStateError,
    MirroringConstraints,
    MirroringCoordinator,
    MirroringParty,
    PhysicalApprovalRequiredError,
    PolicyViolationError,
    RegistrationError,
    SessionAccessDeniedError,
    SessionState,
    StaleReplayError,
    StopReason,
    TvApprovalSource,
)


class FakeMonotonicClock:
    def __init__(self, start: float = 1000.0) -> None:
        self.now = start

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


class MirroringCoordinatorTest(unittest.TestCase):
    def setUp(self) -> None:
        self.clock = FakeMonotonicClock()
        self.coord = MirroringCoordinator(clock=self.clock)
        self.coord.register_room("room_living", "owner_a")
        self.coord.register_room("room_bedroom", "owner_b")
        self.coord.register_tv_device("tv_living", "room_living")
        self.coord.register_ios_device("ios_a", "room_living")
        self.coord.register_tv_device("tv_bedroom", "room_bedroom")
        self.coord.register_ios_device("ios_b", "room_bedroom")

    def _request(
        self,
        *,
        room_id: str = "room_living",
        owner_id: str = "owner_a",
        tv_device_id: str = "tv_living",
        ios_device_id: str = "ios_a",
    ) -> str:
        snapshot = self.coord.request_session(
            owner_id=owner_id,
            room_id=room_id,
            tv_device_id=tv_device_id,
            ios_device_id=ios_device_id,
        )
        return snapshot.session_id

    def _approve(
        self,
        session_id: str,
        *,
        room_id: str = "room_living",
        owner_id: str = "owner_a",
        tv_device_id: str = "tv_living",
        ios_device_id: str = "ios_a",
        source: TvApprovalSource | str = TvApprovalSource.PHYSICAL_TV,
    ) -> None:
        self.coord.approve_tv_physical(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            tv_device_id=tv_device_id,
            source=source,
        )
        self.coord.consent_ios(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            ios_device_id=ios_device_id,
            consent=True,
        )

    def _start(
        self,
        *,
        room_id: str = "room_living",
        owner_id: str = "owner_a",
        tv_device_id: str = "tv_living",
        ios_device_id: str = "ios_a",
    ) -> str:
        session_id = self._request(
            room_id=room_id,
            owner_id=owner_id,
            tv_device_id=tv_device_id,
            ios_device_id=ios_device_id,
        )
        self._approve(
            session_id,
            room_id=room_id,
            owner_id=owner_id,
            tv_device_id=tv_device_id,
            ios_device_id=ios_device_id,
        )
        self.coord.start_session(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            tv_device_id=tv_device_id,
            ios_device_id=ios_device_id,
        )
        return session_id

    def _check(
        self,
        session_id: str,
        party: MirroringParty,
        sequence: int,
        *,
        room_id: str = "room_living",
        owner_id: str = "owner_a",
        device_id: str | None = None,
    ):
        if device_id is None:
            device_id = "tv_living" if party is MirroringParty.TV else "ios_a"
        return self.coord.check_authorization(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            party=party,
            device_id=device_id,
            sequence=sequence,
        )

    def test_physical_tv_approval_and_ios_consent_required_before_start(self) -> None:
        session_id = self._request()
        snapshot = self.coord.get_session(
            session_id=session_id, owner_id="owner_a", room_id="room_living"
        )
        self.assertEqual(snapshot.state, SessionState.PENDING_APPROVAL)
        self.assertFalse(snapshot.tv_physical_approved)
        self.assertFalse(snapshot.ios_consent_granted)
        self.assertFalse(snapshot.can_start)
        self.assertFalse(snapshot.media_allowed)
        self.assertTrue(snapshot.stop_required)
        self.assertTrue(snapshot.clear_frame)
        self.assertTrue(snapshot.stop_capture)
        self.assertFalse(snapshot.auto_restart)
        self.assertEqual(snapshot.constraints, MirroringConstraints())

        with self.assertRaises(ApprovalRequiredError):
            self.coord.start_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                ios_device_id="ios_a",
            )
        for bad_source in ("remote", "network", "", None):
            with self.assertRaises(PhysicalApprovalRequiredError):
                self.coord.approve_tv_physical(
                    session_id=session_id,
                    owner_id="owner_a",
                    room_id="room_living",
                    tv_device_id="tv_living",
                    source=bad_source,
                )

        snapshot = self.coord.approve_tv_physical(
            session_id=session_id,
            owner_id="owner_a",
            room_id="room_living",
            tv_device_id="tv_living",
            source=TvApprovalSource.PHYSICAL_TV,
        )
        self.assertEqual(snapshot.state, SessionState.PENDING_APPROVAL)
        self.assertTrue(snapshot.tv_physical_approved)
        self.assertFalse(snapshot.ios_consent_granted)
        self.assertFalse(snapshot.can_start)
        with self.assertRaises(ApprovalRequiredError):
            self.coord.start_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                ios_device_id="ios_a",
            )
        with self.assertRaises(StaleReplayError):
            self.coord.approve_tv_physical(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                source="physical_tv",
            )

        for bad_consent in (False, 1, "yes", None):
            with self.assertRaises(ConsentRequiredError):
                self.coord.consent_ios(
                    session_id=session_id,
                    owner_id="owner_a",
                    room_id="room_living",
                    ios_device_id="ios_a",
                    consent=bad_consent,  # type: ignore[arg-type]
                )
        snapshot = self.coord.consent_ios(
            session_id=session_id,
            owner_id="owner_a",
            room_id="room_living",
            ios_device_id="ios_a",
            consent=True,
        )
        self.assertEqual(snapshot.state, SessionState.READY)
        self.assertTrue(snapshot.can_start)
        self.assertFalse(snapshot.media_allowed)
        self.assertTrue(snapshot.stop_required)
        with self.assertRaises(StaleReplayError):
            self.coord.consent_ios(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                ios_device_id="ios_a",
                consent=True,
            )

        with self.assertRaises(SessionAccessDeniedError):
            self.coord.start_session(
                session_id=session_id,
                owner_id="owner_b",
                room_id="room_living",
                tv_device_id="tv_living",
                ios_device_id="ios_a",
            )
        with self.assertRaises(SessionAccessDeniedError):
            self.coord.start_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="ios_a",
                ios_device_id="ios_a",
            )

        started = self.coord.start_session(
            session_id=session_id,
            owner_id="owner_a",
            room_id="room_living",
            tv_device_id="tv_living",
            ios_device_id="ios_a",
        )
        self.assertEqual(started.state, SessionState.ACTIVE)
        self.assertTrue(started.media_allowed)
        self.assertFalse(started.stop_required)
        self.assertFalse(started.clear_frame)
        self.assertFalse(started.stop_capture)
        self.assertEqual(started.started_at_mono, self.clock.now)
        self.assertFalse(started.auto_restart)
        self.assertIs(started.constraints.hub_transports_media, False)
        self.assertIs(started.constraints.recording, False)

    def test_explicit_owner_device_room_session_matching_and_two_rooms(self) -> None:
        with self.assertRaises(RegistrationError):
            self.coord.register_room("room_living", "owner_b")
        with self.assertRaises(RegistrationError):
            self.coord.register_tv_device("ios_a", "room_living")
        with self.assertRaises(RegistrationError):
            self.coord.register_ios_device("ios_b", "room_unknown")
        with self.assertRaises(RegistrationError):
            self.coord.register_tv_device("tv_bedroom", "room_living")

        with self.assertRaises(SessionAccessDeniedError):
            self._request(room_id="room_living", owner_id="owner_b")
        with self.assertRaises(SessionAccessDeniedError):
            self._request(
                room_id="room_living",
                owner_id="owner_a",
                tv_device_id="tv_bedroom",
            )
        with self.assertRaises(SessionAccessDeniedError):
            self._request(
                room_id="room_living",
                owner_id="owner_a",
                ios_device_id="ios_b",
            )
        with self.assertRaises(SessionAccessDeniedError):
            self._request(
                room_id="room_living",
                owner_id="owner_a",
                tv_device_id="ios_a",
                ios_device_id="tv_living",
            )

        living = self._start()
        bedroom = self._start(
            room_id="room_bedroom",
            owner_id="owner_b",
            tv_device_id="tv_bedroom",
            ios_device_id="ios_b",
        )
        self.assertNotEqual(living, bedroom)

        tv1 = self._check(living, MirroringParty.TV, 1)
        ios1 = self._check(living, MirroringParty.IOS, 1)
        tv2 = self.coord.check_authorization(
            session_id=bedroom,
            owner_id="owner_b",
            room_id="room_bedroom",
            party=MirroringParty.TV,
            device_id="tv_bedroom",
            sequence=1,
        )
        self.assertTrue(tv1.allowed)
        self.assertTrue(ios1.allowed)
        self.assertTrue(tv2.allowed)

        # Cross-room / cross-device / cross-session context is always denied.
        with self.assertRaises(SessionAccessDeniedError):
            self.coord.get_session(
                session_id=living, owner_id="owner_a", room_id="room_bedroom"
            )
        with self.assertRaises(SessionAccessDeniedError):
            self.coord.get_session(
                session_id=bedroom, owner_id="owner_a", room_id="room_bedroom"
            )
        with self.assertRaises(SessionAccessDeniedError):
            self._check(living, MirroringParty.IOS, 2, device_id="ios_b")
        with self.assertRaises(SessionAccessDeniedError):
            self._check(bedroom, MirroringParty.TV, 2, device_id="tv_living")
        with self.assertRaises(SessionAccessDeniedError):
            self._check(
                bedroom,
                MirroringParty.TV,
                2,
                room_id="room_bedroom",
                owner_id="owner_b",
                device_id="ios_b",
            )

        # Unknown session gets a generic denial without echoing the id.
        unknown_id = "unknown_session_identifier"
        with self.assertRaises(SessionAccessDeniedError) as ctx:
            self.coord.get_session(
                session_id=unknown_id, owner_id="owner_a", room_id="room_living"
            )
        self.assertNotIn(unknown_id, str(ctx.exception))

        # Ending one room does not end the other room.
        self.coord.stop_session(
            session_id=living,
            owner_id="owner_a",
            room_id="room_living",
            party=MirroringParty.TV,
            device_id="tv_living",
        )
        bedroom_snapshot = self.coord.get_session(
            session_id=bedroom, owner_id="owner_b", room_id="room_bedroom"
        )
        self.assertEqual(bedroom_snapshot.state, SessionState.ACTIVE)
        self.assertTrue(
            self.coord.check_authorization(
                session_id=bedroom,
                owner_id="owner_b",
                room_id="room_bedroom",
                party=MirroringParty.TV,
                device_id="tv_bedroom",
                sequence=2,
            ).allowed
        )
        living_snapshot = self.coord.get_session(
            session_id=living, owner_id="owner_a", room_id="room_living"
        )
        self.assertEqual(living_snapshot.state, SessionState.STOPPED)

    def test_concurrent_session_rejection_and_fresh_session_after_stop(self) -> None:
        self.coord.register_tv_device("tv_living_2", "room_living")
        session_id = self._request()
        with self.assertRaises(ConcurrentSessionError):
            self._request()
        with self.assertRaises(ConcurrentSessionError):
            self._request(tv_device_id="tv_living_2")
        self._approve(session_id)
        self.coord.start_session(
            session_id=session_id,
            owner_id="owner_a",
            room_id="room_living",
            tv_device_id="tv_living",
            ios_device_id="ios_a",
        )
        with self.assertRaises(ConcurrentSessionError):
            self._request()
        self.coord.stop_session(
            session_id=session_id,
            owner_id="owner_a",
            room_id="room_living",
            party=MirroringParty.IOS,
            device_id="ios_a",
        )
        new_id = self._request()
        self.assertNotEqual(new_id, session_id)
        new_snapshot = self.coord.get_session(
            session_id=new_id, owner_id="owner_a", room_id="room_living"
        )
        self.assertEqual(new_snapshot.state, SessionState.PENDING_APPROVAL)
        self.assertFalse(new_snapshot.tv_physical_approved)
        self.assertFalse(new_snapshot.ios_consent_granted)
        with self.assertRaises(InvalidStateError):
            self.coord.start_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                ios_device_id="ios_a",
            )

    def test_freshness_one_second_and_stale_replay(self) -> None:
        session_id = self._start()
        self.assertEqual(FRESHNESS_INTERVAL_SECONDS, 1.0)
        self.assertEqual(AUTHORIZATION_TIMEOUT_SECONDS, 5.0)
        start = self.clock.now
        tv = self._check(session_id, MirroringParty.TV, 1)
        ios = self._check(session_id, MirroringParty.IOS, 1)
        for decision in (tv, ios):
            self.assertTrue(decision.allowed)
            self.assertEqual(decision.valid_for_seconds, 5.0)
            self.assertEqual(decision.check_interval_seconds, 1.0)
            self.assertEqual(decision.authorization_deadline_mono, start + 5.0)
            self.assertEqual(decision.next_check_due_mono, start + 1.0)
            self.assertFalse(decision.freshness_was_overdue)
            self.assertFalse(decision.stop_local)
            self.assertFalse(decision.clear_frame)
            self.assertFalse(decision.auto_restart)

        self.clock.advance(1.0)
        tv2 = self._check(session_id, MirroringParty.TV, 2)
        ios2 = self._check(session_id, MirroringParty.IOS, 2)
        self.assertTrue(tv2.allowed)
        self.assertFalse(tv2.freshness_was_overdue)
        self.assertTrue(ios2.allowed)
        self.assertFalse(ios2.freshness_was_overdue)

        # Replaying or regressing a sequence is rejected and does not refresh.
        deadline_before = tv2.authorization_deadline_mono
        self.clock.advance(0.25)
        with self.assertRaises(StaleReplayError):
            self._check(session_id, MirroringParty.TV, 2)
        with self.assertRaises(StaleReplayError):
            self._check(session_id, MirroringParty.TV, 1)
        for bad_sequence in (0, -1, True):
            with self.assertRaises(InvalidSequenceError):
                self._check(session_id, MirroringParty.TV, bad_sequence)  # type: ignore[arg-type]
        snapshot = self.coord.get_session(
            session_id=session_id, owner_id="owner_a", room_id="room_living"
        )
        self.assertEqual(snapshot.tv_status.authorization_deadline_mono, deadline_before)

        # A late check (over 1s but under 5s) is flagged but still authorized.
        self.clock.advance(1.75)  # 2.0s since last accepted TV/iOS check
        tv3 = self._check(session_id, MirroringParty.TV, 3)
        ios3 = self._check(session_id, MirroringParty.IOS, 3)
        self.assertTrue(tv3.allowed)
        self.assertTrue(tv3.freshness_was_overdue)
        self.assertTrue(ios3.allowed)
        self.assertTrue(ios3.freshness_was_overdue)

    def test_independent_five_second_cutoff_even_without_hub(self) -> None:
        session_id = self._start()
        tv_decision = self._check(session_id, MirroringParty.TV, 1)
        ios_decision = self._check(session_id, MirroringParty.IOS, 1)
        tv_guard = EndpointCutoffGuard(
            session_id=session_id, party=MirroringParty.TV, clock=self.clock
        )
        ios_guard = EndpointCutoffGuard(
            session_id=session_id, party=MirroringParty.IOS, clock=self.clock
        )
        self.assertTrue(tv_guard.accept_decision(tv_decision))
        self.assertTrue(ios_guard.accept_decision(ios_decision))
        self.assertTrue(tv_guard.media_allowed())
        self.assertFalse(tv_guard.refresh_due())

        self.clock.advance(1.0)
        self.assertTrue(tv_guard.refresh_due())
        self.assertTrue(tv_guard.media_allowed())

        self.clock.advance(3.9)  # 4.9s since last authorization
        self.assertTrue(tv_guard.media_allowed())
        self.assertTrue(ios_guard.media_allowed())
        self.assertEqual(self.coord.tick(), ())

        # Hub is never contacted here; the receivers stop on their local clock.
        self.clock.advance(0.1)  # exactly 5.0s after last allowed decision
        self.assertFalse(tv_guard.media_allowed())
        self.assertTrue(tv_guard.should_cutoff())
        self.assertTrue(tv_guard.stopped)
        self.assertEqual(tv_guard.stop_reason, "authorization_timeout")
        self.assertFalse(ios_guard.media_allowed())
        self.assertTrue(ios_guard.should_cutoff())

        # Guard refuses to restart even if a later allowed decision arrives.
        fake_allowed = replace(tv_decision, sequence=2)
        self.assertTrue(fake_allowed.allowed)
        with self.assertRaises(InvalidStateError):
            tv_guard.accept_decision(fake_allowed)

        # Hub expiry independently tears down the same session.
        stopped = self.coord.tick()
        self.assertEqual(len(stopped), 1)
        self.assertEqual(stopped[0].state, SessionState.STOPPED)
        self.assertEqual(stopped[0].stop_reason, StopReason.AUTHORIZATION_TIMEOUT)
        self.assertTrue(stopped[0].stop_required)
        self.assertTrue(stopped[0].clear_frame)
        self.assertTrue(stopped[0].stop_capture)
        self.assertFalse(stopped[0].auto_restart)
        denied = self._check(session_id, MirroringParty.TV, 3)
        self.assertFalse(denied.allowed)
        self.assertEqual(denied.reason, StopReason.AUTHORIZATION_TIMEOUT.value)
        self.assertTrue(denied.stop_local)
        self.assertTrue(denied.clear_frame)
        self.assertTrue(denied.stop_capture)
        self.assertFalse(denied.auto_restart)

        # One silent side is enough to expire the session even if the other polls.
        self.clock.now = 2000.0
        second = self._start(
            room_id="room_bedroom",
            owner_id="owner_b",
            tv_device_id="tv_bedroom",
            ios_device_id="ios_b",
        )
        self.assertTrue(
            self.coord.check_authorization(
                session_id=second,
                owner_id="owner_b",
                room_id="room_bedroom",
                party=MirroringParty.TV,
                device_id="tv_bedroom",
                sequence=1,
            ).allowed
        )
        for seq in (2, 3, 4, 5):
            self.clock.advance(1.0)
            decision = self.coord.check_authorization(
                session_id=second,
                owner_id="owner_b",
                room_id="room_bedroom",
                party=MirroringParty.TV,
                device_id="tv_bedroom",
                sequence=seq,
            )
            self.assertTrue(decision.allowed)
        self.clock.advance(1.0)  # 5 seconds since iOS last had authorization
        expired = self.coord.tick()
        self.assertEqual([s.session_id for s in expired], [second])
        self.assertEqual(expired[0].stop_reason, StopReason.AUTHORIZATION_TIMEOUT)
        denied_tv = self.coord.check_authorization(
            session_id=second,
            owner_id="owner_b",
            room_id="room_bedroom",
            party=MirroringParty.TV,
            device_id="tv_bedroom",
            sequence=6,
        )
        self.assertFalse(denied_tv.allowed)
        self.assertTrue(denied_tv.stop_local)

    def test_guard_stale_decision_and_local_validity_cap(self) -> None:
        session_id = self._start()
        decision = self._check(session_id, MirroringParty.TV, 1)
        guard = EndpointCutoffGuard(
            session_id=session_id, party=MirroringParty.TV, clock=self.clock
        )
        accepted_at = self.clock.now
        stretched = replace(decision, valid_for_seconds=999.0)
        self.assertTrue(guard.accept_decision(stretched))
        self.assertEqual(guard.deadline_mono, accepted_at + 5.0)

        self.clock.advance(0.5)
        deadline = guard.deadline_mono
        with self.assertRaises(StaleReplayError):
            guard.accept_decision(decision)
        self.assertEqual(guard.deadline_mono, deadline)
        self.assertTrue(guard.media_allowed())

        wrong_session = EndpointCutoffGuard(
            session_id="other_session", party=MirroringParty.TV, clock=self.clock
        )
        with self.assertRaises(EndpointDecisionError):
            wrong_session.accept_decision(decision)
        wrong_party = EndpointCutoffGuard(
            session_id=session_id, party=MirroringParty.IOS, clock=self.clock
        )
        with self.assertRaises(EndpointDecisionError):
            wrong_party.accept_decision(decision)

        with self.assertRaises(PolicyViolationError):
            EndpointCutoffGuard(
                session_id=session_id,
                party=MirroringParty.TV,
                clock=self.clock,
                timeout_seconds=5.1,
            )
        with self.assertRaises(PolicyViolationError):
            EndpointCutoffGuard(
                session_id=session_id,
                party=MirroringParty.TV,
                clock=self.clock,
                check_interval_seconds=1.1,
            )
        with self.assertRaises(InvalidPartyError):
            EndpointCutoffGuard(
                session_id=session_id, party="remote", clock=self.clock
            )

    def test_teardown_lock_revoke_disconnect_stop_from_either_side(self) -> None:
        scenarios = [
            (
                "stop_tv",
                lambda sid: self.coord.stop_session(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.TV,
                    device_id="tv_living",
                ),
                StopReason.STOPPED_BY_TV,
            ),
            (
                "stop_ios",
                lambda sid: self.coord.stop_session(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.IOS,
                    device_id="ios_a",
                ),
                StopReason.STOPPED_BY_IOS,
            ),
            (
                "lock_tv",
                lambda sid: self.coord.lock_session(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.TV,
                    device_id="tv_living",
                ),
                StopReason.DEVICE_LOCKED,
            ),
            (
                "lock_ios",
                lambda sid: self.coord.lock_session(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.IOS,
                    device_id="ios_a",
                ),
                StopReason.DEVICE_LOCKED,
            ),
            (
                "permission_tv",
                lambda sid: self.coord.report_permission_revoked(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.TV,
                    device_id="tv_living",
                ),
                StopReason.PERMISSION_REVOKED,
            ),
            (
                "permission_ios",
                lambda sid: self.coord.report_permission_revoked(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.IOS,
                    device_id="ios_a",
                ),
                StopReason.PERMISSION_REVOKED,
            ),
            (
                "disconnect_tv",
                lambda sid: self.coord.disconnect_session(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.TV,
                    device_id="tv_living",
                ),
                StopReason.TV_DISCONNECTED,
            ),
            (
                "disconnect_ios",
                lambda sid: self.coord.disconnect_session(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.IOS,
                    device_id="ios_a",
                ),
                StopReason.IOS_DISCONNECTED,
            ),
            (
                "media_disconnect_tv",
                lambda sid: self.coord.report_media_disconnect(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.TV,
                    device_id="tv_living",
                ),
                StopReason.MEDIA_DISCONNECTED,
            ),
            (
                "media_disconnect_ios",
                lambda sid: self.coord.report_media_disconnect(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                    party=MirroringParty.IOS,
                    device_id="ios_a",
                ),
                StopReason.MEDIA_DISCONNECTED,
            ),
            (
                "owner_revoke",
                lambda sid: self.coord.revoke_authorization(
                    session_id=sid,
                    owner_id="owner_a",
                    room_id="room_living",
                ),
                StopReason.AUTHORIZATION_REVOKED,
            ),
        ]
        for label, teardown, expected_reason in scenarios:
            with self.subTest(label=label):
                session_id = self._start()
                self.assertTrue(self._check(session_id, MirroringParty.TV, 1).allowed)
                self.assertTrue(self._check(session_id, MirroringParty.IOS, 1).allowed)

                stopped = teardown(session_id)
                self.assertEqual(stopped.state, SessionState.STOPPED)
                self.assertEqual(stopped.stop_reason, expected_reason)
                self.assertEqual(stopped.stopped_at_mono, self.clock.now)
                self.assertTrue(stopped.stop_required)
                self.assertTrue(stopped.clear_frame)
                self.assertTrue(stopped.stop_capture)
                self.assertFalse(stopped.auto_restart)
                self.assertFalse(stopped.tv_status.authorized)
                self.assertFalse(stopped.ios_status.authorized)
                self.assertTrue(stopped.tv_status.clear_frame)
                self.assertTrue(stopped.ios_status.stop_capture)

                for party, device_id in (
                    (MirroringParty.TV, "tv_living"),
                    (MirroringParty.IOS, "ios_a"),
                ):
                    denied = self._check(session_id, party, 2, device_id=device_id)
                    self.assertFalse(denied.allowed)
                    self.assertEqual(denied.reason, expected_reason.value)
                    self.assertTrue(denied.stop_local)
                    self.assertTrue(denied.clear_frame)
                    self.assertTrue(denied.stop_capture)
                    self.assertFalse(denied.auto_restart)

                with self.assertRaises(InvalidStateError):
                    self.coord.start_session(
                        session_id=session_id,
                        owner_id="owner_a",
                        room_id="room_living",
                        tv_device_id="tv_living",
                        ios_device_id="ios_a",
                    )
                # Repeated stop is idempotent and preserves the original reason.
                repeated = teardown(session_id)
                self.assertEqual(repeated.state, SessionState.STOPPED)
                self.assertEqual(repeated.stop_reason, expected_reason)

        # Wrong device/party cannot tear down a session.
        session_id = self._start()
        with self.assertRaises(SessionAccessDeniedError):
            self.coord.stop_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                party=MirroringParty.TV,
                device_id="ios_a",
            )
        self.assertEqual(
            self.coord.get_session(
                session_id=session_id, owner_id="owner_a", room_id="room_living"
            ).state,
            SessionState.ACTIVE,
        )

    def test_no_recording_hub_media_or_auto_restart(self) -> None:
        for kwargs in (
            {"direct_encrypted_home_lan": False},
            {"recording": True},
            {"microphone": True},
            {"camera": True},
            {"hub_transports_media": True},
            {"auto_restart": True},
        ):
            with self.assertRaises(PolicyViolationError):
                MirroringConstraints(**kwargs)

        session_id = self._start()
        snapshot = self.coord.get_session(
            session_id=session_id, owner_id="owner_a", room_id="room_living"
        )
        self.assertTrue(snapshot.constraints.direct_encrypted_home_lan)
        self.assertFalse(snapshot.constraints.recording)
        self.assertFalse(snapshot.constraints.microphone)
        self.assertFalse(snapshot.constraints.camera)
        self.assertFalse(snapshot.constraints.hub_transports_media)
        self.assertFalse(snapshot.constraints.auto_restart)
        self.assertFalse(snapshot.auto_restart)

        # No media/frame API exists on the authorization state machine.
        for forbidden in (
            "send_frame",
            "transport_media",
            "record",
            "capture_screen",
            "relay_media",
        ):
            self.assertFalse(hasattr(self.coord, forbidden))

        self.coord.stop_session(
            session_id=session_id,
            owner_id="owner_a",
            room_id="room_living",
            party=MirroringParty.TV,
            device_id="tv_living",
        )
        with self.assertRaises(InvalidStateError):
            self.coord.start_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                ios_device_id="ios_a",
            )
        with self.assertRaises(InvalidStateError):
            self.coord.approve_tv_physical(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                source=TvApprovalSource.PHYSICAL_TV,
            )
        with self.assertRaises(InvalidStateError):
            self.coord.consent_ios(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                ios_device_id="ios_a",
                consent=True,
            )

    def test_bounded_stopped_retention_prunes_oldest_and_never_evicts_active(self) -> None:
        stopped_ids: list[str] = []
        for _ in range(MAX_RETAINED_SESSIONS + 5):
            self.clock.advance(1.0)
            session_id = self._start()
            self.coord.stop_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                party=MirroringParty.TV,
                device_id="tv_living",
            )
            stopped_ids.append(session_id)

        evicted = stopped_ids[:-MAX_RETAINED_SESSIONS]
        retained = stopped_ids[-MAX_RETAINED_SESSIONS:]
        for session_id in evicted:
            with self.assertRaises(SessionAccessDeniedError):
                self.coord.get_session(
                    session_id=session_id,
                    owner_id="owner_a",
                    room_id="room_living",
                )
        for session_id in retained:
            snapshot = self.coord.get_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
            )
            self.assertEqual(snapshot.state, SessionState.STOPPED)
            self.assertEqual(snapshot.stop_reason, StopReason.STOPPED_BY_TV)
            self.assertTrue(snapshot.stop_required)
            self.assertTrue(snapshot.clear_frame)
            self.assertTrue(snapshot.stop_capture)

        # A new non-terminal session is retained and evicts only the oldest
        # terminal session, never itself or another eligible session.
        self.clock.advance(1.0)
        active_id = self._start()
        with self.assertRaises(SessionAccessDeniedError):
            self.coord.get_session(
                session_id=retained[0],
                owner_id="owner_a",
                room_id="room_living",
            )
        active = self.coord.get_session(
            session_id=active_id,
            owner_id="owner_a",
            room_id="room_living",
        )
        self.assertEqual(active.state, SessionState.ACTIVE)
        self.assertTrue(active.media_allowed)
        self.assertFalse(active.stop_required)
        with self.assertRaises(InvalidStateError):
            self.coord.start_session(
                session_id=retained[-1],
                owner_id="owner_a",
                room_id="room_living",
                tv_device_id="tv_living",
                ios_device_id="ios_a",
            )

    def test_no_logging_and_no_identifiers_in_error_messages(self) -> None:
        with self.assertNoLogs(level="DEBUG"):
            session_id = self._start()
            self.assertTrue(self._check(session_id, MirroringParty.TV, 1).allowed)
            errors = []
            try:
                self.coord.get_session(
                    session_id=session_id,
                    owner_id="owner_b",
                    room_id="room_living",
                )
            except SessionAccessDeniedError as exc:
                errors.append(exc)
            try:
                self._check(session_id, MirroringParty.TV, 1)
            except StaleReplayError as exc:
                errors.append(exc)
            try:
                self.coord.start_session(
                    session_id=session_id,
                    owner_id="owner_a",
                    room_id="room_living",
                    tv_device_id="tv_living",
                    ios_device_id="ios_a",
                )
            except InvalidStateError as exc:
                errors.append(exc)
            self.assertEqual(len(errors), 3)
            for exc in errors:
                message = str(exc)
                self.assertNotIn(session_id, message)
                self.assertNotIn("tv_living", message)
                self.assertNotIn("ios_a", message)
            self.coord.stop_session(
                session_id=session_id,
                owner_id="owner_a",
                room_id="room_living",
                party=MirroringParty.TV,
                device_id="tv_living",
            )


if __name__ == "__main__":
    unittest.main()
