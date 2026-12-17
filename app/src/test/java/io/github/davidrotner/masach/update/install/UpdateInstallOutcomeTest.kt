package io.github.davidrotner.masach.update.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateInstallOutcomeTest {
    private val requestId = "request-1"

    private fun observed(
        packageName: String = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        versionCode: Long = 2L,
        versionName: String? = "1.1.0",
        signers: List<String> = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
        multiple: Boolean = false,
        malformed: Boolean = false,
    ): InstalledAppIdentity = InstalledAppIdentity(
        packageName = packageName,
        versionCode = versionCode,
        versionName = versionName,
        signerCertificatesSha256 = signers,
        hasMultipleSigners = multiple,
        malformed = malformed,
    )

    private fun outcome(
        status: SystemInstallStatus,
        observed: InstalledAppIdentity? = observed(),
        expectedVersionCode: Long = 2L,
        expectedVersionName: String = "1.1.0",
        previousVersionCode: Long = 1L,
    ): UpdateInstallOutcome = InstallOutcomeEvaluator.forStatus(
        requestId = requestId,
        status = status,
        expectedVersionCode = expectedVersionCode,
        expectedVersionName = expectedVersionName,
        previousVersionCode = previousVersionCode,
        observed = observed,
    )

    @Test
    fun statusCodesMapToStableSystemStatuses() {
        assertEquals(SystemInstallStatus.SUCCESS, InstallStatusMapper.fromCode(0))
        assertEquals(SystemInstallStatus.FAILURE, InstallStatusMapper.fromCode(1))
        assertEquals(SystemInstallStatus.BLOCKED, InstallStatusMapper.fromCode(2))
        assertEquals(SystemInstallStatus.ABORTED, InstallStatusMapper.fromCode(3))
        assertEquals(SystemInstallStatus.INVALID, InstallStatusMapper.fromCode(4))
        assertEquals(SystemInstallStatus.CONFLICT, InstallStatusMapper.fromCode(5))
        assertEquals(SystemInstallStatus.STORAGE, InstallStatusMapper.fromCode(6))
        assertEquals(SystemInstallStatus.INCOMPATIBLE, InstallStatusMapper.fromCode(7))
        assertEquals(SystemInstallStatus.TIMEOUT, InstallStatusMapper.fromCode(8))
        assertEquals(SystemInstallStatus.PENDING_USER_ACTION, InstallStatusMapper.fromCode(-1))
        assertEquals(SystemInstallStatus.UNKNOWN, InstallStatusMapper.fromCode(99))
    }

    @Test
    fun pendingUserActionIsNotReportedAsSuccess() {
        assertEquals(
            UpdateInstallOutcome.UserActionPending(requestId),
            outcome(SystemInstallStatus.PENDING_USER_ACTION, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.MISSING_USER_ACTION_INTENT,
            ),
            InstallOutcomeEvaluator.forPendingUserAction(
                requestId = requestId,
                confirmationIntentPresent = false,
            ),
        )
    }

    @Test
    fun cancelPermissionDenialAndSystemFailuresMapToFailures() {
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
            outcome(SystemInstallStatus.ABORTED, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.PERMISSION_OR_BLOCKED),
            outcome(SystemInstallStatus.BLOCKED, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.INVALID_APK),
            outcome(SystemInstallStatus.INVALID, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.CONFLICT),
            outcome(SystemInstallStatus.CONFLICT, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.STORAGE),
            outcome(SystemInstallStatus.STORAGE, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.INCOMPATIBLE),
            outcome(SystemInstallStatus.INCOMPATIBLE, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.TIMEOUT),
            outcome(SystemInstallStatus.TIMEOUT, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.STATUS_FAILURE),
            outcome(SystemInstallStatus.FAILURE, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.STATUS_FAILURE),
            outcome(SystemInstallStatus.UNKNOWN, observed = null),
        )
    }

    @Test
    fun successRequiresObservedProductionPackagePinnedSignerAndExpectedNewVersion() {
        assertEquals(
            UpdateInstallOutcome.InstalledVerified(
                requestId = requestId,
                versionCode = 2L,
                versionName = "1.1.0",
                previousVersionCode = 1L,
            ),
            outcome(SystemInstallStatus.SUCCESS),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_IDENTITY_MALFORMED),
            outcome(SystemInstallStatus.SUCCESS, observed = null),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_IDENTITY_MALFORMED),
            outcome(SystemInstallStatus.SUCCESS, observed = observed(malformed = true)),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_PACKAGE_MISMATCH),
            outcome(
                SystemInstallStatus.SUCCESS,
                observed = observed(packageName = "io.github.davidrotner.masach.debug"),
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_SIGNER_MISMATCH),
            outcome(SystemInstallStatus.SUCCESS, observed = observed(signers = emptyList())),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_SIGNER_MISMATCH),
            outcome(
                SystemInstallStatus.SUCCESS,
                observed = observed(signers = listOf("a".repeat(64))),
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_SIGNER_MISMATCH),
            outcome(
                SystemInstallStatus.SUCCESS,
                observed = observed(
                    signers = listOf(
                        UpdateInstallPolicy.PRODUCTION_CERT_SHA256,
                        "b".repeat(64),
                    ),
                ),
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_SIGNER_MISMATCH),
            outcome(
                SystemInstallStatus.SUCCESS,
                observed = observed(
                    signers = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
                    multiple = true,
                ),
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_VERSION_MISMATCH),
            outcome(
                SystemInstallStatus.SUCCESS,
                observed = observed(versionCode = 1L, versionName = "1.0.0"),
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_VERSION_NAME_MISMATCH),
            outcome(SystemInstallStatus.SUCCESS, observed = observed(versionName = "9.9.9")),
        )
    }

    @Test
    fun successIsNeverReportedWithoutStrictlyHigherExpectedCode() {
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_VERSION_NOT_NEWER),
            outcome(
                SystemInstallStatus.SUCCESS,
                expectedVersionCode = 2L,
                previousVersionCode = 2L,
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_VERSION_NOT_NEWER),
            outcome(
                SystemInstallStatus.SUCCESS,
                expectedVersionCode = 1L,
                previousVersionCode = 2L,
            ),
        )
        assertEquals(
            UpdateInstallOutcome.Failed(requestId, InstallFailure.OBSERVED_VERSION_NOT_NEWER),
            InstallOutcomeEvaluator.verifyObservedInstall(
                requestId = requestId,
                expectedVersionCode = 2L,
                expectedVersionName = "1.1.0",
                previousVersionCode = 2L,
                observed = observed(),
            ),
        )
    }


    private class InMemoryInstallBackend : InstallStateBackend {
        private val values = mutableMapOf<String, Any>()

        override fun getString(key: String): String? = values[key] as? String

        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default

        override fun edit(block: (InstallStateEditor) -> Unit): Boolean {
            val next = values.toMutableMap()
            block(object : InstallStateEditor {
                override fun putString(key: String, value: String) {
                    next[key] = value
                }

                override fun putLong(key: String, value: Long) {
                    next[key] = value
                }

                override fun remove(key: String) {
                    next.remove(key)
                }
            })
            values.clear()
            values.putAll(next)
            return true
        }
    }

    @Test
    fun pendingStoreSingleFlightExpiryRecoveryAndMatchingClear() {
        val store = UpdateInstallStore(InMemoryInstallBackend())
        assertNull(store.activePending(1000L))
        assertTrue(store.beginPending("req-1", 1000L, 2000L))
        assertFalse(store.beginPending("req-2", 1500L, 2500L))
        assertEquals("req-1", store.activePending(1500L)?.requestId)
        assertNull(store.statusPending(1500L))

        assertTrue(
            store.updatePendingForCommit(
                requestId = "req-1",
                expectedVersionCode = 2L,
                expectedVersionName = "1.1.0",
                previousVersionCode = 1L,
                nowMs = 1500L,
            ),
        )
        val status = store.statusPending(1500L)!!
        assertEquals("req-1", status.requestId)
        assertEquals(2L, status.expectedVersionCode)
        assertEquals("1.1.0", status.expectedVersionName)
        assertEquals(1L, status.previousVersionCode)
        assertFalse(
            store.updatePendingForCommit("req-1", 3L, "1.2.0", 2L, nowMs = 2000L),
        )

        assertFalse(store.clearPendingIfMatches("other"))
        assertEquals("req-1", store.activePending(1600L)?.requestId)
        assertNull(store.recoverExpired(1999L))
        assertEquals("req-1", store.recoverExpired(2000L))
        assertNull(store.activePending(2000L))

        assertTrue(store.beginPending("req-2", 2001L, 3001L))
        assertFalse(store.beginPending("req-3", 2100L, 3100L))
        assertFalse(store.clearPendingIfMatches("req-1"))
        assertEquals("req-2", store.activePending(2100L)?.requestId)
    }

    @Test
    fun terminalOutcomeIsDeliveredOnceAndNeverOverwritesNewerRequest() {
        val store = UpdateInstallStore(InMemoryInstallBackend())
        assertTrue(store.beginPending("req-1", 1000L, 2000L))
        assertTrue(
            store.updatePendingForCommit("req-1", 2L, "1.1.0", 1L, nowMs = 1100L),
        )
        val failedOne = UpdateInstallOutcome.Failed("req-1", InstallFailure.CANCELLED)
        assertTrue(store.completeTerminalIfOwned("req-1", failedOne, 1200L))
        assertNull(store.activePending(1200L))
        assertEquals(failedOne, store.readLastOutcome())
        assertFalse(store.completeTerminalIfOwned("req-1", failedOne, 1200L))

        val success = UpdateInstallOutcome.InstalledVerified("req-2", 3L, "1.2.0", 2L)
        assertTrue(store.beginPending("req-2", 1300L, 2300L))
        assertTrue(store.completeTerminalIfOwned("req-2", success, 1400L))
        assertEquals(success, store.readLastOutcome())

        // An old/superseded worker cannot clear or overwrite the newer request.
        assertTrue(store.beginPending("req-3", 1500L, 2500L))
        val stale = UpdateInstallOutcome.Failed("req-1", InstallFailure.SESSION_FAILURE)
        assertFalse(store.completeTerminalIfOwned("req-1", stale, 1600L))
        assertEquals("req-3", store.activePending(1600L)?.requestId)
        assertEquals(success, store.readLastOutcome())

        val pending = UpdateInstallOutcome.UserActionPending("req-3")
        assertTrue(store.saveNonTerminalOutcomeIfCurrent("req-3", pending, 1600L))
        assertFalse(store.saveNonTerminalOutcomeIfCurrent("req-3", pending, 1600L))
        assertEquals(pending, store.readLastOutcome())
    }

    @Test
    fun approvalGateAllowsSingleFlightAndBlocksInvalidatedOrExpiredCommit() {
        val gate = InstallApprovalGate()
        val first = gate.beginApproval("req-1", 1000L, 2000L)!!
        assertNull(gate.beginApproval("req-2", 1100L, 2100L))
        assertTrue(gate.isValidForWork(first, 1500L))
        assertFalse(gate.isValidForWork(first, 2000L))
        assertEquals("req-1", gate.invalidateForForegroundLoss())
        assertNull(gate.invalidateForForegroundLoss())
        assertFalse(gate.isValidForWork(first, 1200L))
        assertFalse(gate.tryBeginCommit(first, 1200L))

        val second = gate.beginApproval("req-2", 2001L, 3001L)!!
        assertTrue(gate.isValidForWork(second, 2002L))
        assertFalse(gate.tryBeginCommit(second, 3001L))
        assertNull(gate.invalidateForForegroundLoss())

        val third = gate.beginApproval("req-3", 3000L, 4000L)!!
        assertTrue(gate.tryBeginCommit(third, 3001L))
        assertNull(gate.invalidateForForegroundLoss())
        assertTrue(gate.markCommitted(third))
        assertFalse(gate.tryBeginCommit(third, 3002L))

        val fourth = gate.beginApproval("req-4", 4000L, 5000L)!!
        assertEquals("req-4", gate.invalidateForForegroundLoss())
        assertFalse(gate.isValidForWork(fourth, 4001L))
        val fifth = gate.beginApproval("req-5", 4001L, 5001L)!!
        assertTrue(gate.isValidForWork(fifth, 4002L))
    }

    @Test
    fun workerTerminalGuardClaimsDeliveryAtMostOnce() {
        val guard = WorkerTerminalGuard()
        assertTrue(guard.claim())
        assertFalse(guard.claim())
        assertFalse(guard.claim())
    }

    @Test
    fun dispatcherIsolatesThrowingListenersAndSupportsRemoval() {
        val received = mutableListOf<UpdateInstallOutcome>()
        val throwing = UpdateInstallResultListener { throw IllegalStateException("ui bug") }
        val healthy = UpdateInstallResultListener { received += it }
        val expected = UpdateInstallOutcome.Failed(
            requestId,
            InstallFailure.CANCELLED,
        )
        UpdateInstallResultDispatcher.addListener(throwing)
        UpdateInstallResultDispatcher.addListener(healthy)
        try {
            UpdateInstallResultDispatcher.dispatch(expected)
            assertEquals(listOf(expected), received)
            UpdateInstallResultDispatcher.removeListener(healthy)
            UpdateInstallResultDispatcher.dispatch(
                UpdateInstallOutcome.UserActionPending("request-2"),
            )
            assertEquals(1, received.size)
        } finally {
            UpdateInstallResultDispatcher.removeListener(throwing)
            UpdateInstallResultDispatcher.removeListener(healthy)
        }
        assertTrue(received.single() == expected)
    }
}
