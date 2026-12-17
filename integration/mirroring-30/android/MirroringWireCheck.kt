// Test-only direct Kotlin harness compiled with the real Android mirroring
// protocol/guard sources. No Gradle, Android framework, network, or device.
package io.github.davidrotner.masach.remote.mirroring

import java.io.File
import java.util.Base64
import kotlin.system.exitProcess

private fun MirroringWireJsonValue.asObj(): MirroringWireJsonValue.Obj =
    this as? MirroringWireJsonValue.Obj ?: error("expected object")
private fun MirroringWireJsonValue.asArr(): MirroringWireJsonValue.Arr =
    this as? MirroringWireJsonValue.Arr ?: error("expected array")
private fun MirroringWireJsonValue.asStr(): String =
    (this as? MirroringWireJsonValue.Str)?.value ?: error("expected string")
private fun MirroringWireJsonValue.asNum(): Long =
    (this as? MirroringWireJsonValue.Num)?.raw?.toLongOrNull() ?: error("expected int")
private fun MirroringWireJsonValue.asBool(): Boolean =
    (this as? MirroringWireJsonValue.Bool)?.value ?: error("expected bool")
private fun MirroringWireJsonValue.Obj.get(key: String): MirroringWireJsonValue =
    values[key] ?: error("missing key $key")

private fun encodeB64(bytes: ByteArray): String =
    Base64.getEncoder().encodeToString(bytes)
private fun decodeB64(value: String): ByteArray =
    Base64.getDecoder().decode(value)

private fun parseJsonFile(file: File): MirroringWireJsonValue.Obj =
    MirroringWireJson.parse(file).asObj()

private fun MirroringWireJson.parse(file: File): MirroringWireJsonValue {
    val bytes = file.readBytes()
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    val text = decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    return parse(text, maxLength = 2_000_000)
}

private fun buildProbe(obj: MirroringWireJsonValue.Obj): MirroringWireProbe =
    MirroringWireProbe(
        probeId = obj.get("probeId").asStr(),
        sessionId = obj.get("sessionId").asStr(),
        ownerId = obj.get("ownerId").asStr(),
        roomId = obj.get("roomId").asStr(),
        party = MirroringParty.fromWire(obj.get("party").asStr()) ?: error("party"),
        deviceId = obj.get("deviceId").asStr(),
        sequence = obj.get("sequence").asNum(),
    )

private fun buildDecision(obj: MirroringWireJsonValue.Obj): MirroringWireDecision =
    MirroringWireDecision(
        probeId = obj.get("probeId").asStr(),
        sessionId = obj.get("sessionId").asStr(),
        ownerId = obj.get("ownerId").asStr(),
        roomId = obj.get("roomId").asStr(),
        party = MirroringParty.fromWire(obj.get("party").asStr()) ?: error("party"),
        deviceId = obj.get("deviceId").asStr(),
        state = MirroringSessionState.fromWire(obj.get("state").asStr()) ?: error("state"),
        allowed = obj.get("allowed").asBool(),
        reason = obj.get("reason").asStr(),
        sequence = obj.get("sequence").asNum(),
        validForMillis = obj.get("validForMillis").asNum().toInt(),
        checkIntervalMillis = obj.get("checkIntervalMillis").asNum().toInt(),
        freshnessWasOverdue = obj.get("freshnessWasOverdue").asBool(),
        stopLocal = obj.get("stopLocal").asBool(),
        clearFrame = obj.get("clearFrame").asBool(),
        stopCapture = obj.get("stopCapture").asBool(),
        autoRestart = obj.get("autoRestart").asBool(),
    )

private fun buildError(obj: MirroringWireJsonValue.Obj): MirroringWireError =
    MirroringWireError(
        probeId = obj.get("probeId").asStr(),
        code = obj.get("code").asStr(),
    )

private fun encodeKind(kind: String, message: MirroringWireJsonValue.Obj): ByteArray = when (kind) {
    "probe" -> MirroringWire.encodeProbe(buildProbe(message))
    "decision" -> MirroringWire.encodeDecision(buildDecision(message))
    "error" -> MirroringWire.encodeError(buildError(message))
    else -> error("unknown kind $kind")
}

private fun decodeKind(kind: String, frame: ByteArray): Any = when (kind) {
    "probe" -> MirroringWire.decodeProbe(frame)
    "decision" -> MirroringWire.decodeDecision(frame)
    "error" -> MirroringWire.decodeError(frame)
    else -> error("unknown kind $kind")
}

private fun expectedKind(kind: String, message: MirroringWireJsonValue.Obj): Any = when (kind) {
    "probe" -> buildProbe(message)
    "decision" -> buildDecision(message)
    "error" -> buildError(message)
    else -> error("unknown kind $kind")
}

private fun runWireVectors(file: File): Int {
    val root = parseJsonFile(file)
    var checks = 0
    var failures = 0
    fun report(prefix: String, name: String, ok: Boolean, detail: String = "") {
        checks++
        if (ok) {
            println("$prefix\t$name\tOK")
        } else {
            failures++
            println("$prefix\t$name\tFAIL\t$detail")
        }
    }
    for (case in root.get("encoding").asArr().values) {
        val obj = case.asObj()
        val name = obj.get("name").asStr()
        val kind = obj.get("kind").asStr()
        val message = obj.get("message").asObj()
        val canonical = decodeB64(obj.get("canonicalB64").asStr())
        try {
            val encoded = encodeKind(kind, message)
            val decoded = decodeKind(kind, canonical)
            val ok = encoded.contentEquals(canonical) &&
                decoded == expectedKind(kind, message) &&
                encodeKind(kind, message).contentEquals(canonical)
            report("ENCODE", name, ok)
        } catch (error: Throwable) {
            report("ENCODE", name, false, error.javaClass.simpleName)
        }
    }
    for (case in root.get("decodeValid").asArr().values) {
        val obj = case.asObj()
        val name = obj.get("name").asStr()
        val kind = obj.get("kind").asStr()
        val message = obj.get("message").asObj()
        val frame = decodeB64(obj.get("frameB64").asStr())
        try {
            val decoded = decodeKind(kind, frame)
            val ok = decoded == expectedKind(kind, message)
            report("DECODE_VALID", name, ok)
        } catch (error: Throwable) {
            report("DECODE_VALID", name, false, error.javaClass.simpleName)
        }
    }
    for (case in root.get("decodeInvalid").asArr().values) {
        val obj = case.asObj()
        val name = obj.get("name").asStr()
        val kind = obj.get("kind").asStr()
        val frame = decodeB64(obj.get("frameB64").asStr())
        val expectedCode = obj.get("code").asStr()
        try {
            decodeKind(kind, frame)
            report("DECODE_INVALID", name, false, "accepted")
        } catch (error: MirroringWireFormatException) {
            report("DECODE_INVALID", name, error.code.name == expectedCode, error.code.name)
        } catch (error: Throwable) {
            report("DECODE_INVALID", name, false, error.javaClass.simpleName)
        }
    }
    if (failures > 0) {
        System.err.println("wire vector failures: $failures/$checks")
        exitProcess(1)
    }
    return 0
}

private class TestMainThread : MirroringMainThread {
    override fun isMainThread(): Boolean = true
    override fun runOnMainSync(action: () -> Unit) = action()
}

private class TestEvents {
    val names = ArrayList<String>()
    fun record(name: String) {
        names += name
    }
}

private class TestSurface(private val events: TestEvents) : MirroringVideoSurface {
    var calls = 0
    override fun maskAndClear() {
        calls++
        events.record("surface")
    }
}

private class TestMedia(private val events: TestEvents) : MirroringMediaTeardown {
    var calls = 0
    override fun tearDown() {
        calls++
        events.record("media")
    }
}

private fun runGuardVectors(file: File): Int {
    val root = parseJsonFile(file)
    val bindingObj = root.get("binding").asObj()
    val binding = MirroringReceiverBinding(
        sessionId = bindingObj.get("sessionId").asStr(),
        ownerId = bindingObj.get("ownerId").asStr(),
        roomId = bindingObj.get("roomId").asStr(),
        tvDeviceId = bindingObj.get("tvDeviceId").asStr(),
    )
    var failures = 0
    for (scenarioValue in root.get("scenarios").asArr().values) {
        val scenario = scenarioValue.asObj()
        val scenarioName = scenario.get("name").asStr()
        var nowNanos = 0L
        val events = TestEvents()
        val surface = TestSurface(events)
        val media = TestMedia(events)
        val controller = MirroringReceiverController(
            surface = surface,
            media = media,
            mainThread = TestMainThread(),
            onProbeRequired = {},
            clock = { nowNanos },
        )
        val boundary = MirroringAuthenticatedReceiverBoundary(binding)
        val adapter = MirroringWireReceiverAdapter(boundary, controller)
        var index = 0
        for (stepValue in scenario.get("steps").asArr().values) {
            val step = stepValue.asObj()
            nowNanos = step.get("atMs").asNum() * 1_000_000L
            val actual = when (val op = step.get("op").asStr()) {
                "start" -> when (val result = adapter.startSession()) {
                    is MirroringSessionStartResult.Started -> "start:started"
                    is MirroringSessionStartResult.Rejected -> "start:rejected:${result.code.name}"
                }
                "probe" -> when (val result = adapter.prepareProbe(step.get("probeId").asStr())) {
                    is MirroringWireProbeFrameResult.Encoded ->
                        "probe:prepared:${result.request.sequence}:${encodeB64(result.frame)}"
                    is MirroringWireProbeFrameResult.Rejected ->
                        "probe:rejected:${result.code.name}"
                }
                "decision" -> when (val result = adapter.offerDecisionFrame(
                    decodeB64(step.get("frameB64").asStr()),
                )) {
                    is MirroringWireOfferResult.Rejected -> "decision:rejected:${result.code.name}"
                    is MirroringWireOfferResult.Offered -> when (val offered = result.result) {
                        is MirroringDecisionResult.Accepted ->
                            "decision:accepted:${offered.sequence}:${offered.deadlineMonoNanos / 1_000_000L}"
                        is MirroringDecisionResult.Stopped ->
                            "decision:stopped:${offered.reason.wireValue}"
                        is MirroringDecisionResult.Rejected ->
                            "decision:rejected:${offered.code.name}"
                    }
                }
                "media" -> {
                    val allowed = controller.onMediaFrame(binding.sessionId)
                    val snapshot = controller.snapshot()
                    val reason = snapshot.stopReason?.wireValue ?: "none"
                    "media:$allowed:stopped=${snapshot.stopped}:reason=$reason"
                }
                else -> error("unknown op $op")
            }
            val expected = step.get("expect").asStr()
            val snapshot = controller.snapshot()
            if (snapshot.stopped && (surface.calls == 0 || media.calls == 0)) {
                failures++
                println("GUARD\t$scenarioName\t$index\tFAIL\tteardown-not-run")
            } else if (actual == expected) {
                println("GUARD\t$scenarioName\t$index\tOK\t$actual")
            } else {
                failures++
                println("GUARD\t$scenarioName\t$index\tFAIL\t$actual\t!=\t$expected")
            }
            index++
        }
    }
    if (failures > 0) {
        System.err.println("guard vector failures: $failures")
        exitProcess(1)
    }
    return 0
}

private fun activeDecisionFrame(
    probeId: String,
    sessionId: String,
    ownerId: String,
    roomId: String,
    deviceId: String,
    sequence: Long,
): ByteArray = MirroringWire.encodeDecision(
    MirroringWireDecision(
        probeId = probeId,
        sessionId = sessionId,
        ownerId = ownerId,
        roomId = roomId,
        party = MirroringParty.TV,
        deviceId = deviceId,
        state = MirroringSessionState.ACTIVE,
        allowed = true,
        reason = "active",
        sequence = sequence,
        validForMillis = 5000,
        checkIntervalMillis = 1000,
        freshnessWasOverdue = false,
        stopLocal = false,
        clearFrame = false,
        stopCapture = false,
        autoRestart = false,
    ),
)

private fun runRegressions(): Int {
    var checks = 0
    var failures = 0
    fun check(name: String, condition: Boolean, detail: String = "") {
        checks++
        if (condition) {
            println("REGRESSION\t$name\tOK")
        } else {
            failures++
            println("REGRESSION\t$name\tFAIL\t$detail")
        }
    }

    var nowNanos = 0L
    val events = TestEvents()
    val surface = TestSurface(events)
    val media = TestMedia(events)
    val controller = MirroringReceiverController(
        surface = surface,
        media = media,
        mainThread = TestMainThread(),
        onProbeRequired = {},
        clock = { nowNanos },
    )
    val bindingA = MirroringReceiverBinding("session-a", "owner-1", "room-1", "tv-1")
    val adapterA = MirroringWireReceiverAdapter(
        MirroringAuthenticatedReceiverBoundary(bindingA),
        controller,
    )
    check("start-a", adapterA.startSession() == MirroringSessionStartResult.Started(1L))
    val preparedA = adapterA.prepareProbe("p1")
    check(
        "probe-a",
        preparedA is MirroringWireProbeFrameResult.Encoded &&
            preparedA.request.sequence == 1L,
    )
    val frameA = (preparedA as MirroringWireProbeFrameResult.Encoded).frame
    check(
        "decode-probe-a",
        MirroringWire.decodeProbe(frameA) == MirroringWireProbe(
            "p1", "session-a", "owner-1", "room-1", MirroringParty.TV, "tv-1", 1L,
        ),
    )
    val decisionA = activeDecisionFrame("p1", "session-a", "owner-1", "room-1", "tv-1", 1L)
    val acceptedA = adapterA.offerDecisionFrame(decisionA)
    check(
        "accept-a",
        acceptedA is MirroringWireOfferResult.Offered &&
            (acceptedA.result as? MirroringDecisionResult.Accepted)?.deadlineMonoNanos ==
            5_000_000_000L,
    )
    nowNanos = 100_000_000L
    check("media-a", controller.onMediaFrame("session-a"))
    val stopA = controller.stopLocal()
    check(
        "stop-a",
        stopA.teardownRan && surface.calls == 1 && media.calls == 1 &&
            events.names == listOf("surface", "media"),
    )

    val bindingB = MirroringReceiverBinding("session-b", "owner-1", "room-1", "tv-1")
    val adapterB = MirroringWireReceiverAdapter(
        MirroringAuthenticatedReceiverBoundary(bindingB),
        controller,
    )
    check("start-b-generation", adapterB.startSession() == MirroringSessionStartResult.Started(2L))
    val oldSessionDecision = adapterB.offerDecisionFrame(decisionA)
    check(
        "old-session-decision-rejected",
        oldSessionDecision == MirroringWireOfferResult.Rejected(
            MirroringWireOfferRejection.WRONG_SESSION,
        ),
    )
    check("old-session-frame-rejected", !controller.onMediaFrame("session-a", generation = 1L))
    check("old-generation-frame-rejected", !controller.onMediaFrame("session-b", generation = 1L))
    val beforeNewProbe = controller.snapshot()
    check(
        "old-frames-no-side-effect",
        !beforeNewProbe.stopped &&
            surface.calls == 1 &&
            media.calls == 1 &&
            beforeNewProbe.lastSequence == null,
    )

    nowNanos = 1_000_000_000L
    val preparedB = adapterB.prepareProbe("p1")
    check(
        "probe-b",
        preparedB is MirroringWireProbeFrameResult.Encoded &&
            preparedB.request.sequence == 1L && preparedB.request.sessionId == "session-b",
    )
    nowNanos = 1_200_000_000L
    val decisionB = activeDecisionFrame("p1", "session-b", "owner-1", "room-1", "tv-1", 1L)
    val acceptedB = adapterB.offerDecisionFrame(decisionB)
    check(
        "accept-b-deadline-from-probe-send",
        acceptedB is MirroringWireOfferResult.Offered &&
            (acceptedB.result as? MirroringDecisionResult.Accepted)?.deadlineMonoNanos ==
            6_000_000_000L,
    )
    var continuousAllowed = true
    for (step in 13 until 60) {
        nowNanos = step * 100_000_000L
        if (!controller.onMediaFrame("session-b", generation = 2L)) {
            continuousAllowed = false
            break
        }
    }
    check("continuous-frames-before-cutoff", continuousAllowed)
    nowNanos = 6_000_000_000L
    check("cutoff-b", !controller.onMediaFrame("session-b", generation = 2L))
    val stoppedB = controller.snapshot()
    check(
        "teardown-b",
        stoppedB.stopped &&
            stoppedB.stopReason == MirroringStopReason.AUTHORIZATION_TIMEOUT &&
            surface.calls == 2 &&
            media.calls == 2 &&
            events.names.takeLast(2) == listOf("surface", "media"),
    )
    check(
        "retired-session-cannot-restart",
        controller.startSession(bindingA) == MirroringSessionStartResult.Rejected(
            MirroringRejectionCode.SESSION_RETIRED,
        ),
    )

    val bindingC = MirroringReceiverBinding("session-c", "owner-1", "room-1", "tv-1")
    val adapterC = MirroringWireReceiverAdapter(
        MirroringAuthenticatedReceiverBoundary(bindingC),
        controller,
    )
    check("start-c", adapterC.startSession() == MirroringSessionStartResult.Started(3L))
    val preparedC = adapterC.prepareProbe("p1")
    check("probe-c", preparedC is MirroringWireProbeFrameResult.Encoded)
    val decisionC = activeDecisionFrame("p1", "session-c", "owner-1", "room-1", "tv-1", 1L)
    check("accept-c", adapterC.offerDecisionFrame(decisionC) is MirroringWireOfferResult.Offered)
    val revoked = controller.onPermissionRevoked()
    check(
        "permission-revoke-teardown",
        revoked.teardownRan &&
            revoked.stopReason == MirroringStopReason.PERMISSION_REVOKED &&
            surface.calls == 3 &&
            media.calls == 3,
    )
    check(
        "stopped-c-probe-rejected",
        adapterC.prepareProbe("p2") == MirroringWireProbeFrameResult.Rejected(
            MirroringRejectionCode.ALREADY_STOPPED,
        ),
    )
    check(
        "old-generation-after-stop",
        !controller.onMediaFrame("session-c", generation = 2L) &&
            !controller.onMediaFrame("session-c", generation = 3L),
    )
    if (failures > 0) {
        System.err.println("regression failures: $failures/$checks")
        exitProcess(1)
    }
    return 0
}

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "vectors" -> {
            require(args.size == 2) { "vectors requires wire-vectors.json" }
            runWireVectors(File(args[1]))
        }
        "guard" -> {
            require(args.size == 2) { "guard requires guard-vectors.json" }
            runGuardVectors(File(args[1]))
        }
        "regressions" -> runRegressions()
        else -> error("usage: vectors <file> | guard <file> | regressions")
    }
}
