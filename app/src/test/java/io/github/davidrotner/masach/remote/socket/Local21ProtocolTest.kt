package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandOutcome
import io.github.davidrotner.masach.remote.commands.CommandResultDetail
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.remote.screenshots.PngInspector
import io.github.davidrotner.masach.remote.screenshots.ScreenshotContract
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRejection
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRejectionCode
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultStatus
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadCodec
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadMeta
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Local21ProtocolTest {
    private val fixtureT0: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private val fixtureApp = TvVersionInfo("2.1.0", 4, "stable", "abcdef0")

    private fun enabledCapabilities(): TvDeviceCapabilities = TvDeviceCapabilities(
        supportedActions = setOf(
            CommandAction.NAV_LEFT,
            CommandAction.NAV_RIGHT,
            CommandAction.NAV_UP,
            CommandAction.NAV_DOWN,
            CommandAction.SELECT,
            CommandAction.BACK,
            CommandAction.OPEN_APP,
            CommandAction.OPEN_LINK,
            CommandAction.STOP_PLAYBACK,
            CommandAction.FIELD_TYPE,
        ),
        localFieldTyping = TvLocalFieldTypingCapabilities(supported = true),
        homeScreenshot = TvHomeScreenshotCapabilities(supported = true),
    )

    private fun assertSameJson(relative: String, actual: String) {
        assertEquals(
            PairingJson.parse(socketFixture(relative)),
            PairingJson.parse(actual),
        )
    }

    @Test
    fun helloAndStateAndFieldResultMatchLocal21FixturesExactly() {
        val hello = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            fixtureApp,
            enabledCapabilities(),
            17,
            fixtureT0,
        )
        assertSameJson("valid/ws-client-hello-local-2.1.json", hello)
        // Legacy default still omits optional 2.1 capability fields.
        val legacy = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            fixtureApp,
            TvDeviceCapabilities(),
            17,
            fixtureT0,
        )
        assertFalse(legacy.contains("localFieldTyping"))
        assertFalse(legacy.contains("homeScreenshot"))
        assertFalse(legacy.contains("field.type"))

        val state = TvDeviceState(
            stateRevision = 17,
            reportedAt = fixtureT0,
            foreground = ForegroundState.HOME,
            remote = TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
            playback = TvPlaybackState(
                status = io.github.davidrotner.masach.remote.commands.PlaybackStatus.IDLE,
                route = null,
                requestId = null,
                errorCode = null,
                firstFrameAt = null,
                updatedAt = fixtureT0,
            ),
            localApproval = LocalApprovalState.inactive(),
            profileRevision = 17,
            capabilities = enabledCapabilities(),
            localField = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001"),
        )
        assertSameJson(
            "valid/ws-client-state-local-field.json",
            SocketMessages.stateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, state),
        )

        // Supported capability state explicitly serializes null after blur.
        val blurredJson = SocketMessages.stateJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            state.copy(localField = null),
        )
        val blurredRoot = PairingJson.objectValue(blurredJson)
        val blurredState = (blurredRoot["state"] as JsonValue.Obj).values
        assertTrue(blurredState.containsKey("localField"))
        assertEquals(JsonValue.Null, blurredState["localField"])

        // Paused/external state cannot carry a localField.
        assertThrows(IllegalArgumentException::class.java) {
            state.copy(
                foreground = ForegroundState.EXTERNAL_APP,
                remote = TvRemoteState(RemoteControlStatus.PAUSED, false, "home_not_foreground"),
            )
        }

        val terminal = CommandTerminal(
            requestId = "req_synthetic_field_0001",
            sequence = 7,
            action = CommandAction.FIELD_TYPE,
            status = TerminalStatus.APPLIED,
            completedAt = Instant.parse("2026-12-16T10:00:00.250Z"),
            result = CommandResultDetail(CommandOutcome.FIELD_TYPED, null, false),
        )
        assertSameJson(
            "valid/ws-client-command-result-field-typed.json",
            SocketMessages.commandResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, terminal),
        )
        assertFalse(terminal.toString().contains("כינוי"))
    }

    @Test
    fun screenshotFixturesParseStrictlyAndNegativeFixturesFail() {
        val ack = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-hello-ack.json"),
        ) as SocketServerMessage.Ack
        assertTrue(ack.ack.hubLocalFieldTyping)
        assertTrue(ack.ack.hubHomeScreenshot)

        val request = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-screenshot-request.json"),
        ) as SocketServerMessage.ScreenshotRequestMessage
        assertEquals("shot_synthetic_0001", request.request.requestId)
        assertEquals("conn_synthetic_0001", request.request.connectionId)
        assertEquals("instance_synthetic_0001", request.request.targetInstanceId)
        assertEquals(ScreenshotContract.APPROVAL_MODE, request.request.approvalMode)
        assertEquals(ScreenshotContract.CAPTURE_SCOPE, request.request.captureScope)
        assertEquals("png", request.request.format)
        assertEquals(4_194_304, request.request.maxBytes)
        assertEquals(fixtureT0.plusSeconds(30), request.request.expiresAt)

        val family = assertThrows(SocketParseException::class.java) {
            SocketWireParser.parseServerMessage(
                socketFixture("invalid/ws-server-screenshot-request-family-role.json"),
            )
        }
        assertEquals(SocketParseFailure.INVALID_FIELD, family.failure)
        val tooLong = assertThrows(SocketParseException::class.java) {
            SocketWireParser.parseServerMessage(
                socketFixture("invalid/ws-server-screenshot-request-too-long-expiry.json"),
            )
        }
        assertEquals(SocketParseFailure.EXPIRY_TOO_LONG, tooLong.failure)

        val result = ScreenshotResultMessage(
            deviceId = SOCKET_DEVICE_ID,
            instanceId = SOCKET_INSTANCE_ID,
            requestId = "shot_synthetic_0001",
            status = ScreenshotResultStatus.REJECTED,
            completedAt = Instant.parse("2026-12-16T10:00:05Z"),
            rejection = ScreenshotRejection(ScreenshotRejectionCode.APPROVAL_REJECTED),
        )
        assertSameJson(
            "valid/ws-client-screenshot-result-rejected.json",
            SocketMessages.screenshotResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, result),
        )
        assertFalse(result.toString().contains("image"))
        assertThrows(IllegalArgumentException::class.java) {
            ScreenshotResultMessage(
                deviceId = SOCKET_DEVICE_ID,
                instanceId = SOCKET_INSTANCE_ID,
                requestId = "shot_synthetic_0001",
                status = ScreenshotResultStatus.REJECTED,
                completedAt = fixtureT0,
                rejection = null,
            )
        }
        val cancelled = result.copy(status = ScreenshotResultStatus.CANCELLED, rejection = null)
        val cancelledJson = SocketMessages.screenshotResultJson(cancelled)
        assertTrue(cancelledJson.contains("\"status\":\"cancelled\""))
        assertTrue(cancelledJson.contains("\"rejection\":null"))
    }

    @Test
    fun uploadRequestFixtureRoundTripsAndPngMetadataMatchesActualBytes() {
        val fixture = PairingJson.objectValue(socketFixture("valid/screenshot-upload-request.json"))
        val pngBase64 = (fixture["imageBase64"] as JsonValue.Str).value
        val png = Base64.getDecoder().decode(pngBase64)
        val meta = PngInspector.inspect(png)
        assertEquals(1, meta?.width)
        assertEquals(1, meta?.height)
        assertEquals(68, meta?.bytes)
        assertEquals((fixture["sha256"] as JsonValue.Str).value, meta?.sha256)

        val encoded = ScreenshotUploadCodec.encode(
            ScreenshotUploadMeta(
                requestId = "shot_synthetic_0001",
                deviceId = SOCKET_DEVICE_ID,
                instanceId = SOCKET_INSTANCE_ID,
                capturedAt = Instant.parse("2026-12-16T10:00:05Z"),
                width = 1,
                height = 1,
                bytes = 68,
                sha256 = meta!!.sha256,
            ),
            png,
        )
        try {
            assertSameJson(
                "valid/screenshot-upload-request.json",
                encoded.toString(Charsets.UTF_8),
            )
            assertFalse(String(encoded, Charsets.UTF_8).contains("requestId\":\"shot") == false)
        } finally {
            encoded.fill(0)
        }
        // Tampered hash/dimensions are rejected before any upload.
        val badHash = ScreenshotUploadMeta(
            requestId = "shot_synthetic_0001",
            deviceId = SOCKET_DEVICE_ID,
            instanceId = SOCKET_INSTANCE_ID,
            capturedAt = fixtureT0,
            width = 1,
            height = 1,
            bytes = 68,
            sha256 = "0".repeat(64),
        )
        assertThrows(IllegalArgumentException::class.java) {
            ScreenshotUploadCodec.encode(badHash, png)
        }
    }

    @Test
    fun socketHooksReceiveScreenshotRequestAndAcknowledgeResultExactlyOnce() {
        val (client, connector, hooks) = successfulClient()
        connector.text(socketFixture("valid/ws-server-screenshot-request.json"))
        assertEquals(1, hooks.screenshotRequests.size)
        assertEquals("shot_synthetic_0001", hooks.screenshotRequests.single().requestId)

        val result = ScreenshotResultMessage(
            deviceId = SOCKET_DEVICE_ID,
            instanceId = SOCKET_INSTANCE_ID,
            requestId = "shot_synthetic_0001",
            status = ScreenshotResultStatus.REJECTED,
            completedAt = Instant.parse("2026-12-16T10:00:05Z"),
            rejection = ScreenshotRejection(ScreenshotRejectionCode.APPROVAL_REJECTED),
        )
        assertEquals(SocketSendResult.Sent, client.acknowledgeScreenshotResult(result))
        val sent = connector.session().connection.lastJson()
        assertEquals("screenshot.result", jsonString(sent, "type"))
        assertEquals("shot_synthetic_0001", jsonString(sent, "requestId"))
        assertEquals("rejected", jsonString(sent, "status"))
        assertFalse(connector.session().connection.sent.any { it.contains("imageBase64") })
        client.stop()
        assertEquals(SocketSendResult.NotConnected, client.acknowledgeScreenshotResult(result))
    }
}
