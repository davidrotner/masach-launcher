package io.github.davidrotner.masach.remote.screenshots

import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotControllerTest {
    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
    private val t0: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private val png: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII=",
    )
    private val deviceId = "dev_synthetic_living"
    private val instanceId = "instance_synthetic_0001"
    private val connectionId = "conn_synthetic_0001"

    private fun request(
        requestId: String = "shot_synthetic_0001",
        maxBytes: Int = 4_194_304,
        issuedAt: Instant = t0,
        expiresAt: Instant = t0.plusSeconds(30),
        role: CommandRole = CommandRole.ROOM_OWNER,
    ) = ScreenshotRequest(
        connectionId = connectionId,
        targetInstanceId = instanceId,
        requestId = requestId,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
        role = role,
        grantId = "grant_synthetic_owner_001",
        approvalMode = ScreenshotContract.APPROVAL_MODE,
        captureScope = ScreenshotContract.CAPTURE_SCOPE,
        format = ScreenshotContract.FORMAT,
        maxBytes = maxBytes,
    )

    private fun context(
        capability: ScreenshotCapability = ScreenshotCapability(supported = true),
        homeCaptureSafe: Boolean = true,
        externalAppForeground: Boolean = false,
        protectedContent: Boolean = false,
        liveConnectionId: String? = connectionId,
        room: String = "room_synthetic_living",
        authorizationValid: Boolean = true,
        canShowApprovalUi: Boolean = true,
        canSendResult: Boolean = true,
        sensitiveContentGeneration: Long = 0L,
    ) = ScreenshotRuntimeContext(
        capability = capability,
        deviceId = deviceId,
        instanceId = instanceId,
        liveConnectionId = liveConnectionId,
        roomFingerprint = room,
        authorizationValid = authorizationValid,
        homeCaptureSafe = homeCaptureSafe,
        externalAppForeground = externalAppForeground,
        protectedContent = protectedContent,
        canShowApprovalUi = canShowApprovalUi,
        canSendResult = canSendResult,
        sensitiveContentGeneration = sensitiveContentGeneration,
    )

    private fun List<ScreenshotEffect>.result(): ScreenshotResultMessage? =
        filterIsInstance<ScreenshotEffect.SendResult>().singleOrNull()?.result

    private fun List<ScreenshotEffect>.show(): ScreenshotEffect.ShowApproval? =
        filterIsInstance<ScreenshotEffect.ShowApproval>().singleOrNull()

    private fun List<ScreenshotEffect>.startCapture(): ScreenshotCaptureAttempt? =
        filterIsInstance<ScreenshotEffect.StartCapture>().singleOrNull()?.attempt

    private fun List<ScreenshotEffect>.uploadJob(): ScreenshotUploadJob? =
        filterIsInstance<ScreenshotEffect.StartUpload>().singleOrNull()?.job

    private fun List<ScreenshotEffect>.hasFeedback(sent: Boolean): Boolean =
        filterIsInstance<ScreenshotEffect.Feedback>().any { it.sent == sent }

    @Test
    fun pairedOwnerCapturesCleanHomeWithoutApprovalOnlyWhenEnabled() {
        val direct = request().copy(approvalMode = ScreenshotContract.OWNER_MODE)
        val ctx = context(capability = ScreenshotCapability(supported = true, requiresPhysicalApprovalPerCapture = false))
        val effects = ScreenshotController().handleRequest(direct, t0, ctx)
        assertTrue(effects.single() is ScreenshotEffect.StartCapture)
        assertNull(ScreenshotController().handleRequest(direct, t0, context()).startCapture())
        assertNull(ScreenshotController().handleRequest(direct, t0, ctx.copy(protectedContent = true)).startCapture())
        assertNull(ScreenshotController().handleRequest(direct, t0, ctx.copy(externalAppForeground = true)).startCapture())
    }

    @Test
    fun defaultRejectRequiresFreshPhysicalOkPerRequestAndNoCaptureBeforeApproval() {
        val controller = ScreenshotController()
        val ctx = context()
        assertTrue(controller.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0, ctx).isEmpty())

        val effects = controller.handleRequest(request(), t0, ctx)
        assertNotNull(effects.show())
        assertEquals(1, effects.filterIsInstance<ScreenshotEffect.OpenLocalApprovalGate>().size)
        assertTrue(controller.isAwaitingPhysicalApproval)
        assertNull(effects.startCapture())
        assertNull(effects.uploadJob())

        assertTrue(controller.tick(t0.plusSeconds(29), ctx).isEmpty())

        val rejected = controller.onPhysicalDecision(ScreenshotPhysicalDecision.REJECT, t0.plusSeconds(1), ctx)
        assertEquals(ScreenshotResultStatus.REJECTED, rejected.result()?.status)
        assertEquals(ScreenshotRejectionCode.APPROVAL_REJECTED, rejected.result()?.rejection?.code)
        assertTrue(rejected.hasFeedback(false))
        assertNull(rejected.startCapture())
        assertFalse(controller.hasActiveRequest)

        val reused = controller.handleRequest(request(), t0.plusSeconds(2), ctx)
        assertNull(reused.show())
        assertEquals(ScreenshotRejectionCode.OUT_OF_ORDER, reused.result()?.rejection?.code)
        assertFalse(controller.hasActiveRequest)

        val second = controller.handleRequest(request(requestId = "shot_synthetic_0002"), t0.plusSeconds(3), ctx)
        assertNotNull(second.show())
        val expired = controller.tick(t0.plusSeconds(33), ctx)
        assertEquals(ScreenshotResultStatus.REJECTED, expired.result()?.status)
        assertEquals(ScreenshotRejectionCode.APPROVAL_EXPIRED, expired.result()?.rejection?.code)
        assertNull(expired.startCapture())
        assertFalse(controller.hasActiveRequest)
    }

    @Test
    fun physicalOkCapturesOnceUploadsOnceAndSuccessClearsBuffers() {
        val controller = ScreenshotController()
        val ctx = context()
        controller.handleRequest(request(), t0, ctx)
        val approved = controller.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx)
        val attempt = approved.startCapture()!!
        assertTrue(approved.any { it is ScreenshotEffect.HideApproval })
        assertEquals(4_194_304, attempt.maxBytes)
        assertEquals(4_096, attempt.maxWidth)
        assertFalse(controller.isUploading)

        assertTrue(controller.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).isEmpty())
        val stale = png.copyOf()
        assertTrue(controller.onCaptureResult(attempt.token + 99, ScreenshotCaptureOutcome.Captured(stale), t0, ctx).isEmpty())
        assertTrue(stale.all { it == 0.toByte() })

        val captured = png.copyOf()
        val uploading = controller.onCaptureResult(attempt.token, ScreenshotCaptureOutcome.Captured(captured), t0.plusSeconds(2), ctx)
        val job = uploading.uploadJob()!!
        assertTrue(captured.all { it == 0.toByte() })
        assertFalse(job.body.all { it == 0.toByte() })
        val text = job.body.toString(Charsets.UTF_8)
        val doc = PairingJson.objectValue(text)
        assertEquals(deviceId, (doc["deviceId"] as JsonValue.Str).value)
        assertEquals("shot_synthetic_0001", (doc["requestId"] as JsonValue.Str).value)
        assertEquals("1", (doc["width"] as JsonValue.Num).raw)
        assertEquals("true", (doc["physicalRemoteConfirmed"] as JsonValue.Bool).value.toString())
        assertEquals("masach_home_window", (doc["captureScope"] as JsonValue.Str).value)
        assertEquals("png", (doc["format"] as JsonValue.Str).value)

        assertTrue(controller.onCaptureResult(attempt.token, ScreenshotCaptureOutcome.Captured(png.copyOf()), t0.plusSeconds(2), ctx).isEmpty())

        val done = controller.onUploadResult(job.token, ScreenshotUploadOutcome.Sent, t0.plusSeconds(3), ctx)
        assertTrue(done.any { it is ScreenshotEffect.CloseLocalApprovalGate })
        assertTrue(done.hasFeedback(true))
        assertNull(done.result())
        assertFalse(controller.hasActiveRequest)
        assertTrue(job.body.all { it == 0.toByte() })
        assertTrue(controller.onUploadResult(job.token, ScreenshotUploadOutcome.Sent, t0.plusSeconds(4), ctx).isEmpty())
    }

    @Test
    fun focusLossAfterApprovalInvalidatesBeforeAndAfterCaptureAndDuringUpload() {
        val before = ScreenshotController()
        val ctx = context()
        before.handleRequest(request(), t0, ctx)
        val attempt = before.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).startCapture()!!
        val invalidated = before.invalidate(ScreenshotInvalidationReason.FOCUS_LOST, t0.plusSeconds(2), ctx)
        assertEquals(ScreenshotResultStatus.REJECTED, invalidated.result()?.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, invalidated.result()?.rejection?.code)
        assertTrue(invalidated.any { it is ScreenshotEffect.CancelCapture })
        assertNull(invalidated.uploadJob())
        val latePng = png.copyOf()
        assertTrue(before.onCaptureResult(attempt.token, ScreenshotCaptureOutcome.Captured(latePng), t0.plusSeconds(2), ctx).isEmpty())
        assertTrue(latePng.all { it == 0.toByte() })
        assertFalse(before.hasActiveRequest)

        val after = ScreenshotController()
        after.handleRequest(request(), t0, ctx)
        val attempt2 = after.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).startCapture()!!
        val png2 = png.copyOf()
        val late = after.onCaptureResult(
            attempt2.token,
            ScreenshotCaptureOutcome.Captured(png2),
            t0.plusSeconds(2),
            context(homeCaptureSafe = false),
        )
        assertNull(late.uploadJob())
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, late.result()?.rejection?.code)
        assertTrue(png2.all { it == 0.toByte() })

        val during = ScreenshotController()
        during.handleRequest(request(), t0, ctx)
        val attempt3 = during.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).startCapture()!!
        val job = during.onCaptureResult(
            attempt3.token,
            ScreenshotCaptureOutcome.Captured(png.copyOf()),
            t0.plusSeconds(2),
            ctx,
        ).uploadJob()!!
        val cancelled = during.invalidate(ScreenshotInvalidationReason.FOCUS_LOST, t0.plusSeconds(2), ctx)
        assertTrue(cancelled.any { it is ScreenshotEffect.CancelUpload && it.token == job.token })
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, cancelled.result()?.rejection?.code)
        assertTrue(job.body.all { it == 0.toByte() })
        assertTrue(during.onUploadResult(job.token, ScreenshotUploadOutcome.Sent, t0.plusSeconds(3), ctx).isEmpty())
        assertFalse(during.hasActiveRequest)
    }

    @Test
    fun cancellationRoomSessionProtectedExternalUnsupportedAndConnectionLossAreFailClosed() {
        val ctx = context()
        val room = ScreenshotController()
        room.handleRequest(request(), t0, ctx)
        val changedRoom = room.invalidate(ScreenshotInvalidationReason.ROOM_CHANGED, t0.plusSeconds(1), ctx)
        val cancelled = changedRoom.result()!!
        assertEquals(ScreenshotResultStatus.CANCELLED, cancelled.status)
        assertNull(cancelled.rejection)
        assertTrue(room.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).isEmpty())

        val disconnected = ScreenshotController()
        disconnected.handleRequest(request(), t0, ctx)
        val lost = disconnected.onConnectionClosed()
        assertTrue(lost.none { it is ScreenshotEffect.SendResult })
        assertTrue(lost.any { it is ScreenshotEffect.CloseLocalApprovalGate })
        assertFalse(disconnected.hasActiveRequest)

        val auth = ScreenshotController()
        auth.handleRequest(request(), t0, ctx)
        val authInvalid = auth.invalidate(
            ScreenshotInvalidationReason.AUTHORIZATION_CHANGED,
            t0.plusSeconds(1),
            context(authorizationValid = false),
        )
        assertEquals(ScreenshotResultStatus.CANCELLED, authInvalid.result()?.status)

        val noSend = ScreenshotController()
        noSend.handleRequest(request(), t0, ctx)
        val unauthorized = noSend.invalidate(
            ScreenshotInvalidationReason.SESSION_CHANGED,
            t0.plusSeconds(1),
            context(
                liveConnectionId = "conn_replacement_0002",
                authorizationValid = false,
                canSendResult = false,
            ),
        )
        assertNull(unauthorized.result())

        val replaced = ScreenshotController()
        val staleCtx = context(liveConnectionId = "conn_replacement_0002")
        val staleHandle = replaced.handleRequest(request(requestId = "shot_synthetic_0009"), t0, staleCtx)
        assertNull(staleHandle.show())
        assertNull(staleHandle.result())
        assertFalse(replaced.hasActiveRequest)

        for ((caseName, req, caseCtx, expected) in listOf(
            Quad("external", request(), context(externalAppForeground = true), ScreenshotRejectionCode.EXTERNAL_APP),
            Quad("protected", request(), context(protectedContent = true), ScreenshotRejectionCode.PROTECTED_CONTENT),
            Quad("notfg", request(), context(homeCaptureSafe = false), ScreenshotRejectionCode.NOT_FOREGROUND),
            Quad("unsupported", request(), context(capability = ScreenshotCapability(supported = false)), ScreenshotRejectionCode.UNSUPPORTED),
            Quad("family", request(role = CommandRole.FAMILY_REMOTE), context(), ScreenshotRejectionCode.UNSUPPORTED),
        )) {
            val c = ScreenshotController()
            val effects = c.handleRequest(req, t0, caseCtx)
            assertNull("$caseName must not show modal", effects.show())
            assertEquals("$caseName", expected, effects.result()?.rejection?.code)
            assertFalse("$caseName", c.hasActiveRequest)
        }

        val failed = ScreenshotController()
        failed.handleRequest(request(), t0, ctx)
        val attempt = failed.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).startCapture()!!
        val job = failed.onCaptureResult(
            attempt.token,
            ScreenshotCaptureOutcome.Captured(png.copyOf()),
            t0.plusSeconds(2),
            ctx,
        ).uploadJob()!!
        val failure = failed.onUploadResult(job.token, ScreenshotUploadOutcome.Failed(), t0.plusSeconds(3), ctx)
        assertEquals(ScreenshotResultStatus.FAILED, failure.result()?.status)
        assertEquals(ScreenshotRejectionCode.CAPTURE_FAILED, failure.result()?.rejection?.code)
        assertTrue(failure.hasFeedback(false))
        assertTrue(job.body.all { it == 0.toByte() })
    }

    @Test
    fun protectedAndExternalCaptureFailuresRejectFailureWithoutUpload() {
        for ((failure, status, code) in listOf(
            Triple(
                ScreenshotCaptureFailure.PROTECTED_CONTENT,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejectionCode.PROTECTED_CONTENT,
            ),
            Triple(
                ScreenshotCaptureFailure.EXTERNAL_APP,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejectionCode.EXTERNAL_APP,
            ),
            Triple(
                ScreenshotCaptureFailure.CAPTURE_FAILED,
                ScreenshotResultStatus.FAILED,
                ScreenshotRejectionCode.CAPTURE_FAILED,
            ),
        )) {
            val controller = ScreenshotController()
            val ctx = context()
            controller.handleRequest(request(), t0, ctx)
            val attempt = controller.onPhysicalDecision(
                ScreenshotPhysicalDecision.APPROVE,
                t0.plusSeconds(1),
                ctx,
            ).startCapture()!!
            val result = controller.onCaptureResult(
                attempt.token,
                ScreenshotCaptureOutcome.Failed(failure),
                t0.plusSeconds(2),
                ctx,
            )
            assertNull(result.uploadJob())
            assertEquals(status, result.result()?.status)
            assertEquals(code, result.result()?.rejection?.code)
            assertFalse(controller.hasActiveRequest)
        }
    }

    @Test
    fun privateContentInvalidationBeforeApprovalCaptureAndUploadClearsBuffersAndRejectsReplay() {
        // Pending approval: private transfer arrival invalidates before physical OK.
        val approval = ScreenshotController()
        val ctx = context()
        approval.handleRequest(request(), t0, ctx)
        val invalidApproval = approval.invalidate(
            ScreenshotInvalidationReason.PRIVATE_CONTENT,
            t0.plusMillis(100),
            ctx,
        )
        assertEquals(ScreenshotResultStatus.REJECTED, invalidApproval.result()?.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, invalidApproval.result()?.rejection?.code)
        assertTrue(invalidApproval.any { it is ScreenshotEffect.HideApproval })
        assertTrue(invalidApproval.any { it is ScreenshotEffect.CloseLocalApprovalGate })
        assertFalse(approval.hasActiveRequest)
        assertTrue(approval.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusMillis(200), ctx).isEmpty())
        val replay = approval.handleRequest(request(), t0.plusMillis(300), ctx)
        assertNull(replay.show())
        assertEquals(ScreenshotRejectionCode.OUT_OF_ORDER, replay.result()?.rejection?.code)

        // Capture in flight: late callback after invalidation is zeroed and never uploaded.
        val capture = ScreenshotController()
        capture.handleRequest(request(), t0, ctx)
        val attempt = capture.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).startCapture()!!
        val invalidCapture = capture.invalidate(
            ScreenshotInvalidationReason.PRIVATE_CONTENT,
            t0.plusSeconds(1),
            ctx,
        )
        assertEquals(ScreenshotResultStatus.REJECTED, invalidCapture.result()?.status)
        assertTrue(invalidCapture.any { it is ScreenshotEffect.CancelCapture && it.token == attempt.token })
        val late = png.copyOf()
        assertTrue(
            capture.onCaptureResult(
                attempt.token,
                ScreenshotCaptureOutcome.Captured(late),
                t0.plusSeconds(2),
                ctx,
            ).isEmpty(),
        )
        assertTrue(late.all { it == 0.toByte() })
        assertFalse(capture.hasActiveRequest)

        // Upload in flight: body zeroed, CancelUpload emitted, late Sent/retry ignored.
        val upload = ScreenshotController()
        upload.handleRequest(request(), t0, ctx)
        val attempt2 = upload.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx).startCapture()!!
        val job = upload.onCaptureResult(
            attempt2.token,
            ScreenshotCaptureOutcome.Captured(png.copyOf()),
            t0.plusSeconds(2),
            ctx,
        ).uploadJob()!!
        val invalidUpload = upload.invalidate(
            ScreenshotInvalidationReason.PRIVATE_CONTENT,
            t0.plusSeconds(2),
            ctx,
        )
        assertEquals(ScreenshotResultStatus.REJECTED, invalidUpload.result()?.status)
        assertTrue(invalidUpload.any { it is ScreenshotEffect.CancelUpload && it.token == job.token })
        assertTrue(job.body.all { it == 0.toByte() })
        val resultsAfterInvalidate = invalidUpload.result()
        assertTrue(upload.onUploadResult(job.token, ScreenshotUploadOutcome.Sent, t0.plusSeconds(3), ctx).isEmpty())
        assertTrue(upload.onUploadResult(job.token, ScreenshotUploadOutcome.Failed(), t0.plusSeconds(4), ctx).isEmpty())
        assertFalse(upload.hasActiveRequest)
        assertEquals("shot_synthetic_0001", resultsAfterInvalidate?.requestId)
    }

    @Test
    fun sensitiveContentGenerationChangeAbortsPendingDecisionCaptureAndUpload() {
        val ctx0 = context(sensitiveContentGeneration = 10L)
        val ctx1 = context(sensitiveContentGeneration = 11L)

        // Approval opened at epoch 10 cannot be approved after epoch 11.
        val approval = ScreenshotController()
        approval.handleRequest(request(requestId = "shot_synthetic_0101"), t0, ctx0)
        assertEquals(10L, approval.boundSensitiveContentGeneration())
        val staleApproval = approval.onPhysicalDecision(
            ScreenshotPhysicalDecision.APPROVE,
            t0.plusSeconds(1),
            ctx1,
        )
        assertNull(staleApproval.startCapture())
        assertEquals(ScreenshotResultStatus.CANCELLED, staleApproval.result()?.status)
        assertFalse(approval.hasActiveRequest)

        // Capture keep predicate and late callback both reject after epoch changes.
        val capture = ScreenshotController()
        capture.handleRequest(request(requestId = "shot_synthetic_0102"), t0, ctx0)
        val attempt = capture.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx0).startCapture()!!
        val latePng = png.copyOf()
        val staleCapture = capture.onCaptureResult(
            attempt.token,
            ScreenshotCaptureOutcome.Captured(latePng),
            t0.plusSeconds(2),
            ctx1,
        )
        assertNull(staleCapture.uploadJob())
        assertEquals(ScreenshotResultStatus.CANCELLED, staleCapture.result()?.status)
        assertTrue(latePng.all { it == 0.toByte() })

        // Upload in flight gets CANCELLED with body zeroed on epoch change.
        val upload = ScreenshotController()
        upload.handleRequest(request(requestId = "shot_synthetic_0103"), t0, ctx0)
        val attempt2 = upload.onPhysicalDecision(ScreenshotPhysicalDecision.APPROVE, t0.plusSeconds(1), ctx0).startCapture()!!
        val job = upload.onCaptureResult(
            attempt2.token,
            ScreenshotCaptureOutcome.Captured(png.copyOf()),
            t0.plusSeconds(2),
            ctx0,
        ).uploadJob()!!
        val staleUpload = upload.onUploadResult(job.token, ScreenshotUploadOutcome.Sent, t0.plusSeconds(3), ctx1)
        assertEquals(ScreenshotResultStatus.CANCELLED, staleUpload.result()?.status)
        assertTrue(job.body.all { it == 0.toByte() })
        assertFalse(upload.hasActiveRequest)
    }
}
