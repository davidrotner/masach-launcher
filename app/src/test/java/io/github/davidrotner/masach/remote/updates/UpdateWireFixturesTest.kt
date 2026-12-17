package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateRejection
import io.github.davidrotner.masach.remote.commands.UpdateRejectionCode
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class UpdateWireFixturesTest {
    @Test
    fun encodedUpdateResultsMatchContractFixturesExactly() {
        val applied = UpdateTerminal(
            requestId = "req_synthetic_upd_0001",
            sequence = 7,
            action = UpdateAction.CHECK,
            status = TerminalStatus.APPLIED,
            completedAt = Instant.parse("2026-12-16T10:00:02Z"),
            duplicate = false,
            rejection = null,
        )
        val appliedResult = UpdateWireCodec.encodeUpdateResult(
            deviceId = TEST_DEVICE_ID,
            instanceId = TEST_INSTANCE_ID,
            terminal = applied,
        )
        assertTrue(appliedResult is UpdateWireResult.Encoded)
        assertEquals(
            minifyJson(contractFixture("valid/ws-client-update-result-applied.json")),
            (appliedResult as UpdateWireResult.Encoded).json,
        )

        val rejected = UpdateTerminal(
            requestId = "req_synthetic_upd_0003",
            sequence = 8,
            action = UpdateAction.REQUEST_DOWNLOAD,
            status = TerminalStatus.REJECTED,
            completedAt = Instant.parse("2026-12-16T10:00:02Z"),
            duplicate = false,
            rejection = UpdateRejection(UpdateRejectionCode.UPDATE_BUSY),
        )
        val rejectedResult = UpdateWireCodec.encodeUpdateResult(
            deviceId = TEST_DEVICE_ID,
            instanceId = TEST_INSTANCE_ID,
            terminal = rejected,
        )
        assertTrue(rejectedResult is UpdateWireResult.Encoded)
        assertEquals(
            minifyJson(contractFixture("valid/ws-client-update-result-rejected.json")),
            (rejectedResult as UpdateWireResult.Encoded).json,
        )
    }

    @Test
    fun encodedUpdateStateMatchesContractFixtureExactly() {
        val state = ContractUpdateState(
            revision = 5,
            updatedAt = Instant.parse("2026-12-16T10:00:02Z"),
            installed = ContractInstalledVersion(
                versionName = "1.1.0",
                versionCode = 2,
                channel = ContractChannel.STABLE,
                gitRevision = "abcdef0",
            ),
            autoUpdate = ContractAutoUpdate(
                mode = ContractAutoUpdateMode.CHECK_NOTIFY,
                updatedAt = Instant.parse("2026-12-16T10:00:00Z"),
            ),
            lastCheck = ContractLastCheck(
                status = ContractCheckStatus.SUCCEEDED,
                checkedAt = Instant.parse("2026-12-16T10:00:02Z"),
                errorCode = null,
            ),
            availableUpdate = ContractAvailableUpdate(
                versionName = "1.2.0",
                versionCode = 3,
                channel = ContractChannel.STABLE,
                sizeBytes = 12_582_912L,
                releaseTag = "tv-v1.2.0",
            ),
            download = ContractDownload(
                status = ContractDownloadStatus.READY,
                bytesDownloaded = 12_582_912L,
                totalBytes = 12_582_912L,
                verifiedSha256 = "a".repeat(64),
                startedAt = Instant.parse("2026-12-16T10:00:02Z"),
                completedAt = Instant.parse("2026-12-16T10:00:10Z"),
                errorCode = null,
            ),
            install = ContractInstall(
                status = ContractInstallStatus.APPROVAL_AVAILABLE,
                requestedVersionCode = 3,
                approvedAt = null,
                installerOpenedAt = null,
                verifiedVersionCode = null,
                verifiedAt = null,
                errorCode = null,
            ),
            verification = ContractVerification(
                status = ContractVerificationStatus.UNVERIFIED,
                expectedVersionCode = 3,
                reportedVersionCode = 2,
                verifiedAt = null,
            ),
        )
        val result = UpdateWireCodec.encodeUpdateState(
            deviceId = TEST_DEVICE_ID,
            instanceId = TEST_INSTANCE_ID,
            state = state,
        )
        assertTrue(result is UpdateWireResult.Encoded)
        assertEquals(
            minifyJson(contractFixture("valid/ws-client-update-state.json")),
            (result as UpdateWireResult.Encoded).json,
        )
    }

    @Test
    fun wireEncoderRejectsInvalidOrContradictoryTruthClaims() {
        val valid = ContractUpdateState(
            revision = 1,
            updatedAt = TEST_T0,
            installed = ContractInstalledVersion("1.1.0", 2, ContractChannel.STABLE, "abcdef0"),
            autoUpdate = ContractAutoUpdate(ContractAutoUpdateMode.MANUAL, TEST_T0),
            lastCheck = ContractLastCheck(ContractCheckStatus.NEVER, null, null),
            availableUpdate = ContractAvailableUpdate("1.2.0", 3, sizeBytes = 100, releaseTag = "tv-v1.2.0"),
            download = ContractDownload(
                ContractDownloadStatus.NONE,
                0,
                null,
                null,
                null,
                null,
                null,
            ),
            install = ContractInstall(
                ContractInstallStatus.IDLE,
                requestedVersionCode = null,
                approvedAt = null,
                installerOpenedAt = null,
                verifiedVersionCode = null,
                verifiedAt = null,
                errorCode = null,
            ),
            verification = ContractVerification(
                ContractVerificationStatus.UNVERIFIED,
                expectedVersionCode = 3,
                reportedVersionCode = 2,
                verifiedAt = null,
            ),
        )
        assertTrue(UpdateContractRules.isValidUpdateState(valid))
        val encoded = UpdateWireCodec.encodeUpdateState(TEST_DEVICE_ID, TEST_INSTANCE_ID, valid)
        assertTrue(encoded is UpdateWireResult.Encoded)
        val json = (encoded as UpdateWireResult.Encoded).json
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= UpdateContractRules.MAX_FRAME_BYTES)

        // Available version must be newer than installed.
        assertTrue(
            UpdateWireCodec.encodeUpdateState(
                TEST_DEVICE_ID,
                TEST_INSTANCE_ID,
                valid.copy(
                    availableUpdate = valid.availableUpdate!!.copy(versionCode = 2),
                    verification = valid.verification.copy(expectedVersionCode = 2),
                ),
            ) is UpdateWireResult.Rejected,
        )
        // "verified" without matching report/expected/install is refused.
        val noReport = valid.copy(
            install = valid.install.copy(
                status = ContractInstallStatus.VERIFIED,
                approvedAt = TEST_T0,
                installerOpenedAt = TEST_T0,
                verifiedVersionCode = 3,
                verifiedAt = TEST_T0,
                requestedVersionCode = 3,
            ),
            verification = ContractVerification(
                ContractVerificationStatus.UNVERIFIED,
                expectedVersionCode = null,
                reportedVersionCode = null,
                verifiedAt = null,
            ),
        )
        assertTrue(
            UpdateWireCodec.encodeUpdateState(TEST_DEVICE_ID, TEST_INSTANCE_ID, noReport) is
                UpdateWireResult.Rejected,
        )
        val mismatch = valid.copy(
            install = valid.install.copy(
                status = ContractInstallStatus.VERIFIED,
                approvedAt = TEST_T0,
                installerOpenedAt = TEST_T0,
                verifiedVersionCode = 3,
                verifiedAt = TEST_T0,
                requestedVersionCode = 3,
            ),
            verification = ContractVerification(
                ContractVerificationStatus.VERIFIED,
                expectedVersionCode = 3,
                reportedVersionCode = 2,
                verifiedAt = TEST_T0,
            ),
        )
        assertTrue(
            UpdateWireCodec.encodeUpdateState(TEST_DEVICE_ID, TEST_INSTANCE_ID, mismatch) is
                UpdateWireResult.Rejected,
        )
        assertTrue(
            UpdateWireCodec.encodeUpdateState("bad", TEST_INSTANCE_ID, valid) is
                UpdateWireResult.Rejected,
        )
        assertFalse(
            UpdateWireCodec.encodeUpdateState(TEST_DEVICE_ID, TEST_INSTANCE_ID, valid)
                .let { it is UpdateWireResult.Encoded && it.json.contains("SECRET") },
        )
    }
}
