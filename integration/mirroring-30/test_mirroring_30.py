from __future__ import annotations

import base64
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from hub.mirroring.coordinator import (  # noqa: E402
    AuthorizationDecision,
    EndpointCutoffGuard,
    EndpointDecisionError,
    InvalidProbeError,
    InvalidSequenceError,
    InvalidStateError,
    MirroringCoordinator,
    MirroringParty,
    MirroringError,
    PolicyViolationError,
    SessionState,
    StaleProbeError,
    StaleReplayError,
    StopReason,
    TvApprovalSource,
)
from hub.mirroring.wire import (  # noqa: E402
    MAX_WIRE_FRAME_BYTES,
    WIRE_PROTOCOL_VERSION,
    AuthenticatedMirroringEndpoint,
    AuthenticatedMirroringPrincipal,
    MirroringWireAuthenticationError,
    MirroringWireBindingError,
    MirroringWireEndpointAdapter,
    MirroringWireServerAdapter,
    WireDecision,
    WireError,
    WireFormatError,
    WireProbe,
    decode_decision,
    decode_error,
    decode_probe,
    encode_decision,
    encode_error,
    encode_probe,
)

WIRE_VECTORS = HERE / "vectors" / "wire-vectors.json"
GUARD_VECTORS = HERE / "vectors" / "guard-vectors.json"
KOTLIN_HARNESS = HERE / "android" / "MirroringWireCheck.kt"
KOTLIN_SOURCES = [
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringModels.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringReceiverGuard.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringReceiverController.kt",
    REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/mirroring/MirroringWire.kt",
]

_KOTLIN_CACHE: dict[str, Any] | None = None


def b64(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def unb64(text: str) -> bytes:
    return base64.b64decode(text.encode("ascii"), validate=True)


class FakeClock:
    def __init__(self, now: float = 0.0) -> None:
        self.now = now

    def __call__(self) -> float:
        return self.now

    def set(self, value: float) -> None:
        self.now = value

    def advance(self, delta: float) -> None:
        self.now += delta


def probe_from_message(message: dict[str, Any]) -> WireProbe:
    return WireProbe(
        probe_id=message["probeId"],
        session_id=message["sessionId"],
        owner_id=message["ownerId"],
        room_id=message["roomId"],
        party=message["party"],
        device_id=message["deviceId"],
        sequence=message["sequence"],
    )


def decision_from_message(message: dict[str, Any]) -> WireDecision:
    return WireDecision(
        probe_id=message["probeId"],
        session_id=message["sessionId"],
        owner_id=message["ownerId"],
        room_id=message["roomId"],
        party=message["party"],
        device_id=message["deviceId"],
        state=message["state"],
        allowed=message["allowed"],
        reason=message["reason"],
        sequence=message["sequence"],
        valid_for_millis=message["validForMillis"],
        check_interval_millis=message["checkIntervalMillis"],
        freshness_was_overdue=message["freshnessWasOverdue"],
        stop_local=message["stopLocal"],
        clear_frame=message["clearFrame"],
        stop_capture=message["stopCapture"],
        auto_restart=message["autoRestart"],
    )


def error_from_message(message: dict[str, Any]) -> WireError:
    return WireError(probe_id=message["probeId"], code=message["code"])


def encode_message(kind: str, message: dict[str, Any]) -> bytes:
    if kind == "probe":
        return encode_probe(probe_from_message(message))
    if kind == "decision":
        return encode_decision(decision_from_message(message))
    if kind == "error":
        return encode_error(error_from_message(message))
    raise AssertionError(f"unknown vector kind {kind}")


def decode_message(kind: str, frame: bytes) -> Any:
    if kind == "probe":
        return decode_probe(frame)
    if kind == "decision":
        return decode_decision(frame)
    if kind == "error":
        return decode_error(frame)
    raise AssertionError(f"unknown vector kind {kind}")


def expected_message(kind: str, message: dict[str, Any]) -> Any:
    if kind == "probe":
        return probe_from_message(message)
    if kind == "decision":
        return decision_from_message(message)
    if kind == "error":
        return error_from_message(message)
    raise AssertionError(f"unknown vector kind {kind}")


def load_wire_vectors() -> dict[str, Any]:
    return json.loads(WIRE_VECTORS.read_text(encoding="utf-8"))


def load_guard_vectors() -> dict[str, Any]:
    return json.loads(GUARD_VECTORS.read_text(encoding="utf-8"))


# ---------------------------------------------------------------------------
# Direct targeted Kotlin harness (no Gradle, no Android framework classes)
# ---------------------------------------------------------------------------


def _gradle_cache_root() -> Path:
    return Path.home() / ".gradle/caches/modules-2/files-2.1"


def _find_jar(module: str, artifact: str, preferred_version: str | None = None) -> Path | None:
    root = _gradle_cache_root() / module / artifact
    candidates = sorted(root.glob("*/*/*.jar")) if root.exists() else []
    # Prefer real JVM/runtime jars over KMP metadata-only `-all` jars or docs jars.
    regular = [
        p for p in candidates
        if not p.name.endswith(("-all.jar", "-sources.jar", "-javadoc.jar"))
    ]
    if regular:
        candidates = regular
    if preferred_version:
        matching = [p for p in candidates if p.parent.parent.name == preferred_version]
        if matching:
            return matching[-1]
    if candidates:
        return candidates[-1]
    wrapper = Path.home() / ".gradle/wrapper/dists"
    alt = sorted(wrapper.glob(f"**/{artifact}-*.jar"))
    return alt[-1] if alt else None


def ensure_kotlin_harness() -> dict[str, Any] | None:
    global _KOTLIN_CACHE
    if os.environ.get("MASACH_SKIP_KOTLIN") == "1":
        return None
    if _KOTLIN_CACHE is not None:
        return _KOTLIN_CACHE
    compiler = _find_jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable")
    if compiler is None:
        return None
    version = compiler.parent.parent.name
    stdlib = _find_jar("org.jetbrains.kotlin", "kotlin-stdlib", version)
    script_runtime = _find_jar("org.jetbrains.kotlin", "kotlin-script-runtime", version)
    daemon = _find_jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", version)
    coroutines = _find_jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm")
    annotations = _find_jar("org.jetbrains", "annotations")
    trove = _find_jar("org.jetbrains.intellij.deps", "trove4j")
    parts = [compiler, stdlib, script_runtime, daemon, coroutines, annotations]
    if trove is not None:
        parts.append(trove)
    if any(p is None or not p.is_file() for p in parts[:5]) or stdlib is None:
        return None
    compiler_cp = ":".join(str(p) for p in parts if p is not None and p.is_file())
    digest = hashlib.sha256()
    digest.update(version.encode("utf-8"))
    for source in [*KOTLIN_SOURCES, KOTLIN_HARNESS]:
        digest.update(source.name.encode("utf-8"))
        digest.update(b"\0")
        digest.update(source.read_bytes())
        digest.update(b"\0")
    key = digest.hexdigest()[:24]
    work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else Path(tempfile.gettempdir())
    cache_root = work_base / "masach-mirroring-30-kotlin"
    cache_root.mkdir(parents=True, exist_ok=True)
    build_dir = cache_root / key
    out_dir = build_dir / "classes"
    main_class_file = out_dir / "io/github/davidrotner/masach/remote/mirroring/MirroringWireCheckKt.class"
    if not main_class_file.is_file():
        temp_build = Path(tempfile.mkdtemp(prefix="build-", dir=str(cache_root)))
        temp_classes = temp_build / "classes"
        temp_classes.mkdir()
        cmd = [
            shutil.which("java") or "java",
            "-cp",
            compiler_cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-reflect",
            "-no-stdlib",
            "-cp",
            str(stdlib),
            "-d",
            str(temp_classes),
            *[str(p) for p in KOTLIN_SOURCES],
            str(KOTLIN_HARNESS),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
        if proc.returncode != 0:
            shutil.rmtree(temp_build, ignore_errors=True)
            raise RuntimeError(
                "failed to compile targeted Android mirroring Kotlin sources with Kotlin harness:\n"
                f"{proc.stdout}\n{proc.stderr}"
            )
        try:
            os.replace(temp_build, build_dir)
        except OSError:
            shutil.rmtree(temp_build, ignore_errors=True)
            main_class_file = out_dir / "io/github/davidrotner/masach/remote/mirroring/MirroringWireCheckKt.class"
    if not main_class_file.is_file():
                raise
    java_cp = f"{out_dir}:{stdlib}"
    _KOTLIN_CACHE = {
        "cp": java_cp,
        "java": shutil.which("java") or "java",
        "main": "io.github.davidrotner.masach.remote.mirroring.MirroringWireCheckKt",
    }
    return _KOTLIN_CACHE


def run_kotlin_harness(mode: str, *args: Path | str) -> str:
    harness = ensure_kotlin_harness()
    if harness is None:
        raise unittest.SkipTest("targeted Kotlin harness unavailable or MASACH_SKIP_KOTLIN=1")
    cmd = [harness["java"], "-cp", harness["cp"], harness["main"], mode, *[str(a) for a in args]]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    if proc.returncode != 0:
        raise AssertionError(
            f"Kotlin harness {mode} failed rc={proc.returncode}:\n{proc.stdout}\n{proc.stderr}"
        )
    return proc.stdout


# ---------------------------------------------------------------------------
# Python guard vector runner, matching the Kotlin scenario runner
# ---------------------------------------------------------------------------


def _guard_decision(pos: int, now_ms: int, frame: bytes, clock: FakeClock, adapter: MirroringWireEndpointAdapter) -> str:
    clock.set(now_ms / 1000.0)
    try:
        accepted = adapter.accept_decision(frame, now=clock.now)
    except WireFormatError as error:
        return f"decision:rejected:{error.code}"
    except MirroringWireBindingError as error:
        return f"decision:rejected:{error.code}"
    except StaleProbeError:
        return "decision:rejected:STALE_PROBE"
    except StaleReplayError:
        return "decision:rejected:STALE_SEQUENCE"
    except InvalidSequenceError:
        return "decision:rejected:INVALID_SEQUENCE"
    except InvalidStateError:
        return "decision:rejected:ALREADY_STOPPED"
    except PolicyViolationError:
        return "decision:rejected:AUTO_RESTART_FORBIDDEN"
    except EndpointDecisionError:
        return "decision:rejected:WRONG_SESSION"
    guard = adapter.guard
    if accepted:
        assert guard.deadline_mono is not None and guard.last_sequence is not None
        deadline_ms = int(round(guard.deadline_mono * 1000.0))
        return f"decision:accepted:{guard.last_sequence}:{deadline_ms}"
    if guard.stopped:
        return f"decision:stopped:{guard.stop_reason or 'not_authorized'}"
    return "decision:rejected:NOT_AUTHORIZED"


def run_python_guard_vectors(vectors: dict[str, Any]) -> dict[tuple[str, int], str]:
    binding = vectors["binding"]
    results: dict[tuple[str, int], str] = {}
    for scenario in vectors["scenarios"]:
        clock = FakeClock(0.0)
        boundary = AuthenticatedMirroringEndpoint(
            session_id=binding["sessionId"],
            owner_id=binding["ownerId"],
            room_id=binding["roomId"],
            party="tv",
            device_id=binding["tvDeviceId"],
        )
        adapter = MirroringWireEndpointAdapter(boundary, clock=clock)
        for index, step in enumerate(scenario["steps"]):
            at_s = step["atMs"] / 1000.0
            clock.set(at_s)
            op = step["op"]
            if op == "start":
                actual = "start:started"
            elif op == "probe":
                try:
                    probe = adapter.begin_probe(step["probeId"], now=at_s)
                    frame = encode_probe(probe)
                    actual = f"probe:prepared:{probe.sequence}:{b64(frame)}"
                except InvalidStateError:
                    actual = "probe:rejected:ALREADY_STOPPED"
                except InvalidProbeError:
                    actual = "probe:rejected:INVALID_PROBE"
                except StaleProbeError:
                    actual = "probe:rejected:STALE_PROBE"
                except InvalidSequenceError:
                    actual = "probe:rejected:INVALID_SEQUENCE"
            elif op == "decision":
                actual = _guard_decision(
                    index, step["atMs"], unb64(step["frameB64"]), clock, adapter
                )
            elif op == "media":
                allowed = adapter.media_allowed(now=at_s)
                guard = adapter.guard
                stopped = guard.stopped
                reason = guard.stop_reason if stopped else "none"
                actual = (
                    f"media:{str(allowed).lower()}:"
                    f"stopped={str(stopped).lower()}:reason={reason}"
                )
            else:
                raise AssertionError(f"unknown guard vector op {op}")
            results[(scenario["name"], index)] = actual
    return results


# ---------------------------------------------------------------------------
# Coordinator helpers
# ---------------------------------------------------------------------------


def setup_active_session(
    coord: MirroringCoordinator,
    *,
    owner: str = "owner-1",
    room: str = "room-1",
    tv: str = "tv-1",
    ios: str = "ios-1",
) -> str:
    coord.register_room(room, owner)
    coord.register_tv_device(tv, room)
    coord.register_ios_device(ios, room)
    snapshot = coord.request_session(
        owner_id=owner,
        room_id=room,
        tv_device_id=tv,
        ios_device_id=ios,
    )
    session_id = snapshot.session_id
    coord.approve_tv_physical(
        session_id=session_id,
        owner_id=owner,
        room_id=room,
        tv_device_id=tv,
        source=TvApprovalSource.PHYSICAL_TV,
    )
    coord.consent_ios(
        session_id=session_id,
        owner_id=owner,
        room_id=room,
        ios_device_id=ios,
        consent=True,
    )
    coord.start_session(
        session_id=session_id,
        owner_id=owner,
        room_id=room,
        tv_device_id=tv,
        ios_device_id=ios,
    )
    return session_id


def make_endpoint(binding: dict[str, Any], clock: FakeClock) -> MirroringWireEndpointAdapter:
    return MirroringWireEndpointAdapter(
        AuthenticatedMirroringEndpoint(
            session_id=binding["sessionId"],
            owner_id=binding["ownerId"],
            room_id=binding["roomId"],
            party="tv",
            device_id=binding["tvDeviceId"],
        ),
        clock=clock,
    )


class Mirroring30WireCodecVectorsTest(unittest.TestCase):
    def test_wire_vectors_python_exact_and_bounded(self) -> None:
        vectors = load_wire_vectors()
        self.assertEqual(vectors["protocolVersion"], WIRE_PROTOCOL_VERSION)
        self.assertEqual(vectors["maxFrameBytes"], MAX_WIRE_FRAME_BYTES)
        self.assertTrue(vectors["encoding"])
        self.assertTrue(vectors["decodeValid"])
        self.assertTrue(vectors["decodeInvalid"])
        for case in vectors["encoding"]:
            with self.subTest(case=case["name"]):
                encoded = encode_message(case["kind"], case["message"])
                self.assertEqual(b64(encoded), case["canonicalB64"])
                decoded = decode_message(case["kind"], encoded)
                self.assertEqual(decoded, expected_message(case["kind"], case["message"]))
                for forbidden in ("mono", "checked_at", "deadline", "media", "token", "secret"):
                    self.assertNotIn(forbidden.encode("utf-8"), encoded.lower())
                self.assertNotIn(b"mediaframe", encoded.lower())
                self.assertNotIn(b"framedata", encoded.lower())
        for case in vectors["decodeValid"]:
            with self.subTest(case=case["name"]):
                frame = unb64(case["frameB64"])
                decoded = decode_message(case["kind"], frame)
                self.assertEqual(decoded, expected_message(case["kind"], case["message"]))
                self.assertEqual(encode_message(case["kind"], case["message"]), frame)
        for case in vectors["decodeInvalid"]:
            with self.subTest(case=case["name"]):
                with self.assertRaises(WireFormatError) as ctx:
                    decode_message(case["kind"], unb64(case["frameB64"]))
                self.assertEqual(ctx.exception.code, case["code"])

    def test_wire_vectors_kotlin_cross_language(self) -> None:
        vectors = load_wire_vectors()
        output = run_kotlin_harness("vectors", WIRE_VECTORS)
        lines = [line for line in output.splitlines() if line.strip()]
        expected_lines = (
            len(vectors["encoding"])
            + len(vectors["decodeValid"])
            + len(vectors["decodeInvalid"])
        )
        self.assertEqual(len(lines), expected_lines)
        for line in lines:
            self.assertTrue(line.endswith("\tOK"), line)
        self.assertIn("ENCODE\tprobe-tv\tOK", output)
        self.assertIn("DECODE_VALID\tdecision-active-tv\tOK", output)
        self.assertIn("DECODE_INVALID\tframe-too-large\tOK", output)
        self.assertIn("DECODE_INVALID\tinvalid-schema-extra-media-field\tOK", output)


class Mirroring30GuardVectorsTest(unittest.TestCase):
    def test_guard_vectors_python_and_kotlin_match(self) -> None:
        vectors = load_guard_vectors()
        python_results = run_python_guard_vectors(vectors)
        expected = {}
        for scenario in vectors["scenarios"]:
            for index, step in enumerate(scenario["steps"]):
                expected[(scenario["name"], index)] = step["expect"]
        self.assertEqual(python_results, expected)

        output = run_kotlin_harness("guard", GUARD_VECTORS)
        kotlin_results: dict[tuple[str, int], str] = {}
        for line in output.splitlines():
            if not line.strip():
                continue
            parts = line.split("\t")
            self.assertEqual(parts[0], "GUARD", line)
            scenario_name = parts[1]
            index = int(parts[2])
            status = parts[3]
            actual = parts[4]
            self.assertEqual(status, "OK", line)
            kotlin_results[(scenario_name, index)] = actual
        self.assertEqual(kotlin_results, expected)
        self.assertEqual(kotlin_results, python_results)
        self.assertIn(
            ("delayed-reply-capped-at-probe-send-time", 2),
            kotlin_results,
        )
        self.assertEqual(
            kotlin_results[("delayed-reply-capped-at-probe-send-time", 2)],
            "decision:accepted:1:5000",
        )

    def test_kotlin_controller_generation_and_teardown_regressions(self) -> None:
        output = run_kotlin_harness("regressions")
        lines = [line for line in output.splitlines() if line.strip()]
        self.assertTrue(lines)
        for line in lines:
            self.assertTrue(line.endswith("\tOK"), line)
        self.assertIn("REGRESSION\tteardown-b\tOK", output)
        self.assertIn("REGRESSION\told-generation-frame-rejected\tOK", output)
        self.assertIn("REGRESSION\tpermission-revoke-teardown\tOK", output)


class Mirroring30CoordinatorIntegrationTest(unittest.TestCase):
    def test_no_shared_monotonic_origin_and_delayed_reply_capped(self) -> None:
        server_clock = FakeClock(5000.0)
        endpoint_clock = FakeClock(0.0)
        coord = MirroringCoordinator(clock=server_clock)
        session_id = setup_active_session(coord)
        server = MirroringWireServerAdapter(coord)
        principal = AuthenticatedMirroringPrincipal("owner-1", "room-1", "tv", "tv-1")
        endpoint = MirroringWireEndpointAdapter(
            AuthenticatedMirroringEndpoint(session_id, "owner-1", "room-1", "tv", "tv-1"),
            clock=endpoint_clock,
        )

        probe = endpoint.begin_probe("p1", now=0.0)
        probe_frame = encode_probe(probe)
        self.assertNotIn(b"mono", probe_frame.lower())
        # The hub processes the probe after its own independent clock advanced.
        server_clock.set(5000.5)
        decision_frame = server.handle_probe(principal, probe_frame)
        decision = decode_decision(decision_frame)
        self.assertEqual(decision.probe_id, "p1")
        self.assertEqual(decision.session_id, session_id)
        self.assertEqual(decision.owner_id, "owner-1")
        self.assertEqual(decision.room_id, "room-1")
        self.assertEqual(decision.device_id, "tv-1")
        self.assertEqual(decision.party, "tv")
        self.assertEqual(decision.state, "active")
        self.assertTrue(decision.allowed)
        self.assertEqual(decision.reason, "active")
        self.assertEqual(decision.sequence, 1)
        self.assertEqual(decision.valid_for_millis, 5000)
        self.assertEqual(decision.check_interval_millis, 1000)
        self.assertFalse(decision.auto_restart)
        raw = decision_frame.decode("utf-8")
        for forbidden in ("Mono", "checkedAt", "deadline", "media", "frame"):
            self.assertNotIn(forbidden, raw)

        # Reply is delayed 3 seconds; deadline must be probe send 0 + 5s, not receipt + 5s.
        endpoint_clock.set(3.0)
        self.assertTrue(endpoint.accept_decision(decision_frame, now=3.0))
        self.assertEqual(endpoint.guard.deadline_mono, 5.0)
        self.assertTrue(endpoint.media_allowed(now=4.999))
        self.assertFalse(endpoint.media_allowed(now=5.0))
        self.assertTrue(endpoint.guard.stopped)
        self.assertEqual(endpoint.guard.stop_reason, "authorization_timeout")

        # Hub independently expires on its own clock even though endpoint already stopped.
        server_clock.set(5006.0)
        expired = coord.tick()
        self.assertEqual([s.session_id for s in expired], [session_id])
        self.assertEqual(expired[0].stop_reason, StopReason.AUTHORIZATION_TIMEOUT)

    def test_authenticated_boundary_and_no_server_media(self) -> None:
        clock = FakeClock(100.0)
        coord = MirroringCoordinator(clock=clock)
        session_id = setup_active_session(coord)
        server = MirroringWireServerAdapter(coord)
        principal = AuthenticatedMirroringPrincipal("owner-1", "room-1", "tv", "tv-1")
        endpoint = MirroringWireEndpointAdapter(
            AuthenticatedMirroringEndpoint(session_id, "owner-1", "room-1", "tv", "tv-1"),
            clock=clock,
        )
        frame = encode_probe(endpoint.begin_probe("p1", now=100.0))

        with self.assertRaises(MirroringWireAuthenticationError):
            server.handle_probe(None, frame)  # type: ignore[arg-type]
        with self.assertRaises(MirroringWireAuthenticationError):
            server.handle_probe({"owner_id": "owner-1"}, frame)  # type: ignore[arg-type]
        with self.assertRaises(MirroringWireAuthenticationError):
            MirroringWireEndpointAdapter(None)  # type: ignore[arg-type]

        for wrong_principal in (
            AuthenticatedMirroringPrincipal("owner-2", "room-1", "tv", "tv-1"),
            AuthenticatedMirroringPrincipal("owner-1", "room-2", "tv", "tv-1"),
            AuthenticatedMirroringPrincipal("owner-1", "room-1", "ios", "tv-1"),
            AuthenticatedMirroringPrincipal("owner-1", "room-1", "tv", "tv-2"),
        ):
            with self.subTest(principal=wrong_principal):
                error_frame = server.handle_probe(wrong_principal, frame)
                error = decode_error(error_frame)
                self.assertEqual(error.probe_id, "p1")
                self.assertEqual(error.code, "denied")
                self.assertNotIn(session_id.encode(), error_frame)
                self.assertNotIn(b"tv-1", error_frame)
        snapshot = coord.get_session(session_id=session_id, owner_id="owner-1", room_id="room-1")
        self.assertEqual(snapshot.state, SessionState.ACTIVE)
        self.assertEqual(snapshot.tv_status.authorization_deadline_mono, 105.0)

        principal_keys = (
            "protocolVersion", "type", "probeId", "sessionId", "ownerId", "roomId",
            "party", "deviceId", "sequence",
        )
        decision_keys = (
            "protocolVersion", "type", "probeId", "sessionId", "ownerId", "roomId",
            "party", "deviceId", "state", "allowed", "reason", "sequence",
            "validForMillis", "checkIntervalMillis", "freshnessWasOverdue",
            "stopLocal", "clearFrame", "stopCapture", "autoRestart",
        )
        for keys in (principal_keys, decision_keys):
            for key in keys:
                self.assertNotIn("media", key.lower())
                self.assertNotIn("record", key.lower())
                self.assertNotIn("payload", key.lower())
        self.assertIn("clearFrame", decision_keys)
        for method in dir(server):
            if method.startswith("_"):
                continue
            for forbidden in ("media", "frame", "relay", "capture", "record", "send"):
                self.assertNotIn(forbidden, method.lower())
        # Media-like or unknown fields are rejected by the strict schema.
        import json as _json

        probe_payload = _json.loads(frame.decode("utf-8"))
        probe_payload["mediaFrame"] = "AAAA"
        with self.assertRaises(WireFormatError) as ctx:
            server.handle_probe(principal, _json.dumps(probe_payload).encode("utf-8"))
        self.assertEqual(ctx.exception.code, "INVALID_SCHEMA")

    def test_wrong_room_wrong_sequence_old_session_and_revocation(self) -> None:
        clock = FakeClock(0.0)
        coord = MirroringCoordinator(clock=clock)
        session_a = setup_active_session(coord, owner="owner-a", room="room-a", tv="tv-a", ios="ios-a")
        session_b = setup_active_session(coord, owner="owner-b", room="room-b", tv="tv-b", ios="ios-b")
        server = MirroringWireServerAdapter(coord)
        principal_a = AuthenticatedMirroringPrincipal("owner-a", "room-a", "tv", "tv-a")
        endpoint_clock = FakeClock(0.0)
        endpoint_a = MirroringWireEndpointAdapter(
            AuthenticatedMirroringEndpoint(session_a, "owner-a", "room-a", "tv", "tv-a"),
            clock=endpoint_clock,
        )

        # Wrong room probe identity/content is denied without touching either room.
        probe_a = endpoint_a.begin_probe("p1", now=0.0)
        wrong_probe = WireProbe(
            probe_id="p1",
            session_id=session_a,
            owner_id="owner-a",
            room_id="room-b",
            party="tv",
            device_id="tv-a",
            sequence=1,
        )
        error = decode_error(server.handle_probe(principal_a, encode_probe(wrong_probe)))
        self.assertEqual(error.code, "denied")
        self.assertEqual(coord.get_session(session_id=session_a, owner_id="owner-a", room_id="room-a").tv_status.authorization_deadline_mono, 5.0)
        self.assertEqual(coord.get_session(session_id=session_b, owner_id="owner-b", room_id="room-b").tv_status.authorization_deadline_mono, 5.0)
        wrong_room_principal = AuthenticatedMirroringPrincipal("owner-a", "room-b", "tv", "tv-a")
        error = decode_error(server.handle_probe(wrong_room_principal, encode_probe(probe_a)))
        self.assertEqual(error.code, "denied")

        decision_frame = server.handle_probe(principal_a, encode_probe(probe_a))
        # A decision carrying a foreign room is rejected by the authenticated device boundary.
        foreign_room = encode_decision(
            WireDecision(
                probe_id="p1", session_id=session_a, owner_id="owner-a", room_id="room-b",
                party="tv", device_id="tv-a", state="active", allowed=True, reason="active",
                sequence=1, valid_for_millis=5000, check_interval_millis=1000,
                freshness_was_overdue=False, stop_local=False, clear_frame=False,
                stop_capture=False, auto_restart=False,
            )
        )
        endpoint_clock.set(1.0)
        with self.assertRaises(MirroringWireBindingError) as ctx:
            endpoint_a.accept_decision(foreign_room, now=1.0)
        self.assertEqual(ctx.exception.code, "WRONG_ROOM")
        self.assertEqual(endpoint_a.guard.deadline_mono, None)
        self.assertFalse(endpoint_a.guard.stopped)

        # Correct reply still matches the pending probe and uses probe send 0 + 5s.
        self.assertTrue(endpoint_a.accept_decision(decision_frame, now=1.0))
        self.assertEqual(endpoint_a.guard.deadline_mono, 5.0)
        self.assertTrue(endpoint_a.media_allowed(now=4.999))

        # Duplicate sequence on the hub is rejected without extending authorization.
        before = coord.get_session(session_id=session_a, owner_id="owner-a", room_id="room-a").tv_status.authorization_deadline_mono
        duplicate = decode_error(server.handle_probe(principal_a, encode_probe(probe_a)))
        self.assertEqual(duplicate.code, "denied")
        after = coord.get_session(session_id=session_a, owner_id="owner-a", room_id="room-a").tv_status.authorization_deadline_mono
        self.assertEqual(before, after)

        # Duplicate/old probe decisions on the endpoint are rejected without extending.
        probe_a2 = endpoint_a.begin_probe("p2", now=1.0)
        decision2 = server.handle_probe(principal_a, encode_probe(probe_a2))
        endpoint_clock.set(2.0)
        with self.assertRaises(StaleReplayError):
            endpoint_a.accept_decision(decision_frame, now=2.0)
        self.assertEqual(endpoint_a.guard.deadline_mono, 5.0)
        self.assertTrue(endpoint_a.accept_decision(decision2, now=2.0))
        self.assertEqual(endpoint_a.guard.deadline_mono, 6.0)
        endpoint_clock.set(2.1)
        with self.assertRaises(StaleReplayError):
            endpoint_a.accept_decision(decision2, now=2.1)
        self.assertEqual(endpoint_a.guard.deadline_mono, 6.0)

        # Old session cannot be reused; new session is a brand-new binding/generation.
        coord.stop_session(
            session_id=session_a, owner_id="owner-a", room_id="room-a",
            party=MirroringParty.TV, device_id="tv-a",
        )
        session_a2 = setup_active_session(coord, owner="owner-a", room="room-a", tv="tv-a", ios="ios-a")
        self.assertNotEqual(session_a2, session_a)
        probe_new = WireProbe("p1", session_a2, "owner-a", "room-a", "tv", "tv-a", 1)
        decision_new = server.handle_probe(principal_a, encode_probe(probe_new))
        endpoint_clock.set(3.0)
        with self.assertRaises(MirroringWireBindingError) as ctx:
            endpoint_a.accept_decision(decision_new, now=3.0)
        self.assertEqual(ctx.exception.code, "WRONG_SESSION")
        self.assertEqual(endpoint_a.guard.deadline_mono, 6.0)

        endpoint_new = MirroringWireEndpointAdapter(
            AuthenticatedMirroringEndpoint(session_a2, "owner-a", "room-a", "tv", "tv-a"),
            clock=endpoint_clock,
        )
        probe_new_ep = endpoint_new.begin_probe("p1", now=3.0)
        endpoint_clock.set(3.1)
        self.assertTrue(endpoint_new.accept_decision(decision_new, now=3.1))
        self.assertEqual(endpoint_new.guard.deadline_mono, 8.0)

        # Owner revocation produces a bounded denied decision that stops immediately.
        coord.revoke_authorization(session_id=session_a2, owner_id="owner-a", room_id="room-a")
        probe_revoked = endpoint_new.begin_probe("p2", now=3.2)
        endpoint_clock.set(3.2)
        revoked_frame = server.handle_probe(principal_a, encode_probe(probe_revoked))
        revoked = decode_decision(revoked_frame)
        self.assertFalse(revoked.allowed)
        self.assertEqual(revoked.state, "stopped")
        self.assertEqual(revoked.reason, "authorization_revoked")
        self.assertEqual(revoked.valid_for_millis, 0)
        self.assertTrue(revoked.stop_local and revoked.clear_frame and revoked.stop_capture)
        self.assertFalse(revoked.auto_restart)
        endpoint_clock.set(3.3)
        self.assertFalse(endpoint_new.accept_decision(revoked_frame, now=3.3))
        self.assertTrue(endpoint_new.guard.stopped)
        self.assertEqual(endpoint_new.guard.stop_reason, "authorization_revoked")
        self.assertFalse(endpoint_new.media_allowed(now=3.3))
        with self.assertRaises(InvalidStateError):
            endpoint_new.begin_probe("p3", now=3.4)

    def test_hub_expiry_and_lost_packets_never_extend_continuous_frames(self) -> None:
        server_clock = FakeClock(1000.0)
        endpoint_clock = FakeClock(0.0)
        coord = MirroringCoordinator(clock=server_clock)
        session_id = setup_active_session(coord)
        server = MirroringWireServerAdapter(coord)
        principal = AuthenticatedMirroringPrincipal("owner-1", "room-1", "tv", "tv-1")
        endpoint = MirroringWireEndpointAdapter(
            AuthenticatedMirroringEndpoint(session_id, "owner-1", "room-1", "tv", "tv-1"),
            clock=endpoint_clock,
        )
        probe1 = endpoint.begin_probe("p1", now=0.0)
        server_clock.set(1000.2)
        decision1 = server.handle_probe(principal, encode_probe(probe1))
        endpoint_clock.set(0.2)
        self.assertTrue(endpoint.accept_decision(decision1, now=0.2))
        self.assertEqual(endpoint.guard.deadline_mono, 5.0)

        # Probes at 1s and 2s are lost; continuous frames never extend authorization.
        lost_probe_ids = []
        for step in range(1, 50):
            t = step / 10.0
            endpoint_clock.set(t)
            if step in (10, 20):
                lost = endpoint.begin_probe(f"lost-{step}", now=t)
                lost_probe_ids.append(lost.probe_id)
            self.assertTrue(
                endpoint.media_allowed(now=t),
                f"frame at {t:.1f}s must still be allowed",
            )
        self.assertEqual(lost_probe_ids, ["lost-10", "lost-20"])
        endpoint_clock.set(5.0)
        self.assertFalse(endpoint.media_allowed(now=5.0))
        self.assertTrue(endpoint.guard.stopped)
        self.assertEqual(endpoint.guard.stop_reason, "authorization_timeout")

        # Hub clock independently expired the session and denies a late probe.
        server_clock.set(1005.2)
        expired = coord.tick()
        self.assertEqual([s.session_id for s in expired], [session_id])
        late_probe = WireProbe("late-1", session_id, "owner-1", "room-1", "tv", "tv-1", 9)
        denied_frame = server.handle_probe(principal, encode_probe(late_probe))
        denied = decode_decision(denied_frame)
        self.assertFalse(denied.allowed)
        self.assertEqual(denied.reason, "authorization_timeout")
        self.assertEqual(denied.state, "stopped")
        self.assertEqual(denied.valid_for_millis, 0)
        self.assertTrue(denied.stop_local and denied.clear_frame and denied.stop_capture)

    def test_python_endpoint_delayed_probe_stale_and_expired(self) -> None:
        clock = FakeClock(0.0)
        coord = MirroringCoordinator(clock=clock)
        session_id = setup_active_session(coord)
        server = MirroringWireServerAdapter(coord)
        principal = AuthenticatedMirroringPrincipal("owner-1", "room-1", "tv", "tv-1")
        endpoint = MirroringWireEndpointAdapter(
            AuthenticatedMirroringEndpoint(session_id, "owner-1", "room-1", "tv", "tv-1"),
            clock=clock,
        )
        probe1 = endpoint.begin_probe("p1", now=0.0)
        decision1 = server.handle_probe(principal, encode_probe(probe1))
        # Reply arrives at 5.0s after probe send: it must not resurrect authorization.
        clock.set(5.0)
        self.assertFalse(endpoint.accept_decision(decision1, now=5.0))
        self.assertTrue(endpoint.guard.stopped)
        self.assertEqual(endpoint.guard.stop_reason, "authorization_timeout")
        self.assertFalse(endpoint.media_allowed(now=5.0))
        with self.assertRaises(InvalidStateError):
            endpoint.accept_decision(decision1, now=5.1)

        # A fresh session starts cleanly; malformed non-finite validity is fail-closed
        # in the Python reference guard as well (parity with Kotlin).
        coord.stop_session(
            session_id=session_id, owner_id="owner-1", room_id="room-1",
            party=MirroringParty.TV, device_id="tv-1",
        )
        session2 = setup_active_session(coord)
        guard = EndpointCutoffGuard(
            session_id=session2, party=MirroringParty.TV, clock=clock
        )
        decision = AuthorizationDecision(
            session_id=session2,
            party=MirroringParty.TV,
            state=SessionState.ACTIVE,
            allowed=True,
            reason="active",
            sequence=1,
            checked_at_mono=0.0,
            valid_for_seconds=float("nan"),
            check_interval_seconds=1.0,
            authorization_deadline_mono=None,
            next_check_due_mono=None,
            freshness_was_overdue=False,
            stop_local=False,
            clear_frame=False,
            stop_capture=False,
            auto_restart=False,
        )
        self.assertFalse(guard.accept_decision(decision))
        self.assertTrue(guard.stopped)
        self.assertEqual(guard.stop_reason, "invalid_validity")


if __name__ == "__main__":
    unittest.main(verbosity=2)
