package io.github.davidrotner.masach.remote.profile

import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.remote.socket.SOCKET_CONNECTION_ID
import io.github.davidrotner.masach.remote.socket.SOCKET_DEVICE_ID
import io.github.davidrotner.masach.remote.socket.SOCKET_INSTANCE_ID
import io.github.davidrotner.masach.remote.socket.SOCKET_T0
import io.github.davidrotner.masach.remote.socket.SocketMessages
import io.github.davidrotner.masach.remote.socket.SocketParseException
import io.github.davidrotner.masach.remote.socket.SocketParseFailure
import io.github.davidrotner.masach.remote.socket.SocketServerMessage
import io.github.davidrotner.masach.remote.socket.SocketWireParser
import io.github.davidrotner.masach.remote.socket.TvDeviceCapabilities
import io.github.davidrotner.masach.remote.socket.TvDeviceState
import io.github.davidrotner.masach.remote.socket.TvPlaybackState
import io.github.davidrotner.masach.remote.socket.TvProfileCapabilities
import io.github.davidrotner.masach.remote.socket.TvRemoteState
import io.github.davidrotner.masach.remote.socket.socketFixture
import io.github.davidrotner.masach.remote.socket.socketFixtureJson
import io.github.davidrotner.masach.remote.socket.defaultTestConfig
import io.github.davidrotner.masach.remote.socket.helloAckFixture
import io.github.davidrotner.masach.remote.socket.testIdentity
import io.github.davidrotner.masach.remote.socket.SocketTestClock
import io.github.davidrotner.masach.remote.socket.ManualSocketScheduler
import io.github.davidrotner.masach.remote.socket.FakeSocketConnector
import io.github.davidrotner.masach.remote.socket.RecordingSocketHooks
import io.github.davidrotner.masach.remote.socket.TvSocketClient
import io.github.davidrotner.masach.remote.socket.TvSocketState
import io.github.davidrotner.masach.remote.socket.SocketErrorReason
import io.github.davidrotner.masach.remote.socket.SocketSendResult
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileProtocolTest {
    private fun assertSameJson(expectedFixture: String, actual: String) {
        assertEquals(
            PairingJson.parse(socketFixture(expectedFixture)),
            PairingJson.parse(actual),
        )
    }

    @Test
    fun profileCommitFixtureParsesWithExactTypedFieldsAndStrictRejections() {
        val message = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-profile-commit.json"),
        ) as SocketServerMessage.ProfileCommit
        val commit = message.commit
        assertEquals(SOCKET_CONNECTION_ID, commit.connectionId)
        assertEquals(SOCKET_INSTANCE_ID, commit.targetInstanceId)
        assertEquals("prof_synthetic_0001", commit.requestId)
        assertEquals(SOCKET_T0, commit.issuedAt)
        assertEquals(SOCKET_T0.plusSeconds(5), commit.expiresAt)
        assertEquals(17L, commit.expectedRevision)
        assertEquals("\"masach-profile-v1:17:owner\"", commit.expectedEtag)
        assertEquals(SelectionMode.ALL, commit.profile.selectionMode)
        assertEquals(
            listOf(
                "com.example.synthetic.gallery",
                "com.example.synthetic.maps",
                "com.example.synthetic.music",
            ),
            commit.profile.order,
        )
        assertEquals(emptyList<String>(), commit.profile.hidden)
        assertEquals("wallpaper_synthetic_01", commit.profile.wallpaperId)
        assertFalse(commit.profile.motionEnabled)
        assertEquals("כינוי בדיקה", commit.profile.nickname)
        assertEquals("סלון לדוגמה", commit.profile.roomName)
        assertFalse(commit.toString().contains("כינוי בדיקה"))
        assertFalse(commit.toString().contains("com.example"))

        val etagMismatch = assertThrows(SocketParseException::class.java) {
            SocketWireParser.parseServerMessage(
                socketFixture("invalid/ws-server-profile-commit-etag-mismatch.json"),
            )
        }
        assertEquals(SocketParseFailure.INVALID_FIELD, etagMismatch.failure)

        val tooLong = assertThrows(SocketParseException::class.java) {
            SocketWireParser.parseServerMessage(
                socketFixture("invalid/ws-server-profile-commit-too-long-expiry.json"),
            )
        }
        assertEquals(SocketParseFailure.EXPIRY_TOO_LONG, tooLong.failure)

        val unknownProfileField = socketFixture("valid/ws-server-profile-commit.json")
            .replace("\"roomName\": \"סלון לדוגמה\"", "\"roomName\": \"סלון לדוגמה\", \"secret\": true")
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(unknownProfileField)
            }.failure,
        )
    }

    @Test
    fun profileResultFixtureBuildersAreExactAndRejectInvalidCombinations() {
        val applied = ProfileResult(
            requestId = "prof_synthetic_0001",
            status = ProfileResultStatus.APPLIED,
            completedAt = Instant.parse("2026-12-16T10:00:00.250Z"),
            duplicate = false,
            revision = 18,
            etag = ProfileContract.ownerEtag(18),
            rejection = null,
        )
        assertSameJson(
            "valid/ws-client-profile-result-applied.json",
            SocketMessages.profileResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, applied),
        )

        val rejected = ProfileResult(
            requestId = "prof_synthetic_0001",
            status = ProfileResultStatus.REJECTED,
            completedAt = Instant.parse("2026-12-16T10:00:00.100Z"),
            duplicate = false,
            revision = 17,
            etag = ProfileContract.ownerEtag(17),
            rejection = ProfileRejection(ProfileRejectionCode.PROFILE_LOCKED),
        )
        assertSameJson(
            "valid/ws-client-profile-result-rejected.json",
            SocketMessages.profileResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, rejected),
        )
        assertTrue(rejected.rejection?.retryable == true)
        assertTrue(ProfileRejection(ProfileRejectionCode.EXPIRED).retryable)
        assertFalse(ProfileRejection(ProfileRejectionCode.INVALID_PROFILE).retryable)
        assertTrue(ProfileRejection(ProfileRejectionCode.APPROVAL_MODAL_ACTIVE).retryable)

        assertThrows(IllegalArgumentException::class.java) {
            ProfileResult(
                requestId = "prof_synthetic_0001",
                status = ProfileResultStatus.APPLIED,
                completedAt = SOCKET_T0,
                revision = 18,
                etag = ProfileContract.ownerEtag(17),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProfileResult(
                requestId = "prof_synthetic_0001",
                status = ProfileResultStatus.APPLIED,
                completedAt = SOCKET_T0,
                revision = 18,
                etag = ProfileContract.ownerEtag(18),
                rejection = ProfileRejection(ProfileRejectionCode.EXPIRED),
            )
        }
    }

    @Test
    fun capabilityAtomicCommitIsOptionalForOldFixturesAndAdvertisedWhenEnabled() {
        val app = TvVersionInfo("2.0.0", 3, "stable", "abcdef0")
        val legacyHello = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            app,
            TvDeviceCapabilities(),
            17,
            SOCKET_T0,
        )
        assertSameJson("valid/ws-client-hello.json", legacyHello)
        assertFalse(legacyHello.contains("atomicCommit"))

        val currentHello = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            app,
            TvDeviceCapabilities(profile = TvProfileCapabilities(atomicCommit = true)),
            17,
            SOCKET_T0,
        )
        val root = PairingJson.objectValue(currentHello)
        val caps = (root["capabilities"] as JsonValue.Obj).values
        val profile = (caps["profile"] as JsonValue.Obj).values
        assertEquals(true, (profile["atomicCommit"] as JsonValue.Bool).value)

        val ack = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-hello-ack.json"),
        ) as SocketServerMessage.Ack
        assertTrue(ack.ack.profileAtomicCommit)
        assertEquals(true, ack.ack.hubCapabilities["profileAtomicCommit"])

        val oldAck = socketFixture("valid/ws-server-hello-ack.json")
            .replace(",\n    \"profileAtomicCommit\": true", "")
            .replace(",\r\n    \"profileAtomicCommit\": true", "")
        val oldParsed = SocketWireParser.parseServerMessage(oldAck) as SocketServerMessage.Ack
        assertFalse(oldParsed.ack.profileAtomicCommit)
        assertNull(oldParsed.ack.hubCapabilities["profileAtomicCommit"])
    }

    @Test
    fun stateCarriesProfileRevisionAndOptionalProfileLockedOnlyWhenTrue() {
        val state = TvDeviceState(
            stateRevision = 18,
            reportedAt = SOCKET_T0,
            foreground = ForegroundState.HOME,
            remote = TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
            playback = TvPlaybackState(
                io.github.davidrotner.masach.remote.commands.PlaybackStatus.IDLE,
                null,
                null,
                null,
                null,
                SOCKET_T0,
            ),
            localApproval = LocalApprovalState.inactive(),
            profileRevision = 18,
            capabilities = TvDeviceCapabilities(),
            profileLocked = false,
        )
        assertSameJson(
            "valid/ws-client-state-home.json",
            SocketMessages.stateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, state.copy(stateRevision = 17, profileRevision = 17)),
        )
        val lockedJson = SocketMessages.stateJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            state.copy(profileLocked = true),
        )
        val lockedState = (PairingJson.objectValue(lockedJson)["state"] as JsonValue.Obj).values
        assertEquals(true, (lockedState["profileLocked"] as JsonValue.Bool).value)
    }

    @Test
    fun socketClientDeliversProfileCommitToHookAndAcknowledgementToWire() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val hooks = RecordingSocketHooks()
        val connector = FakeSocketConnector()
        val client = TvSocketClient(
            identity = testIdentity(),
            config = defaultTestConfig(),
            hooks = hooks,
            connector = connector,
            clock = clock,
            scheduler = scheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertTrue(client.start())
        connector.open()
        connector.text(helloAckFixture())
        assertEquals(TvSocketState.CONNECTED, client.status.state)

        connector.text(socketFixture("valid/ws-server-profile-commit.json"))
        assertEquals(1, hooks.profileCommits.size)
        assertEquals("prof_synthetic_0001", hooks.profileCommits.single().requestId)

        val applied = ProfileResult(
            requestId = "prof_synthetic_0001",
            status = ProfileResultStatus.APPLIED,
            completedAt = Instant.parse("2026-12-16T10:00:00.250Z"),
            duplicate = false,
            revision = 18,
            etag = ProfileContract.ownerEtag(18),
        )
        assertEquals(SocketSendResult.Sent, client.acknowledgeProfile(applied))
        assertEquals(
            PairingJson.objectValue(socketFixture("valid/ws-client-profile-result-applied.json")),
            connector.session().connection.lastJson(),
        )

        val stale = socketFixture("valid/ws-server-profile-commit.json")
            .replace(SOCKET_CONNECTION_ID, "conn_synthetic_other")
        connector.text(stale)
        assertEquals(1, hooks.profileCommits.size)
        assertEquals(SocketErrorReason.STALE_SESSION, hooks.errors.last().reason)
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
    }
}
