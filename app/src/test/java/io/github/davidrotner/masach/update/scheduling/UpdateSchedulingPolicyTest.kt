package io.github.davidrotner.masach.update.scheduling

import io.github.davidrotner.masach.update.download.UpdateCancellation
import io.github.davidrotner.masach.update.download.UpdateDownloadConfig
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateSchedulingPolicyTest {
    @Test
    fun modeWireValuesMatchV1ContractAndManualIsDefaultSemantics() {
        assertEquals("manual", UpdateBackgroundMode.MANUAL.wireValue)
        assertEquals("check_notify", UpdateBackgroundMode.CHECK_NOTIFY.wireValue)
        assertEquals("check_auto_download", UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD.wireValue)
        assertFalse(UpdateBackgroundMode.MANUAL.schedulesDailyCheck)
        assertTrue(UpdateBackgroundMode.CHECK_NOTIFY.schedulesDailyCheck)
        assertTrue(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD.schedulesDailyCheck)
        assertEquals(UpdateBackgroundMode.MANUAL, UpdateBackgroundMode.fromWireValue("manual"))
        assertEquals(
            UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            UpdateBackgroundMode.fromWireValue("check_auto_download"),
        )
        assertNull(UpdateBackgroundMode.fromWireValue(null))
        assertNull(UpdateBackgroundMode.fromWireValue(""))
        assertNull(UpdateBackgroundMode.fromWireValue("auto"))
        assertNull(UpdateBackgroundMode.fromWireValue("MANUAL"))
        assertNull(UpdateBackgroundMode.fromWireValue("beta"))
    }

    @Test
    fun onlyApi28Through34IsSupported() {
        assertFalse(UpdateBackgroundPolicy.isSupportedApi(26))
        assertFalse(UpdateBackgroundPolicy.isSupportedApi(27))
        assertTrue(UpdateBackgroundPolicy.isSupportedApi(28))
        assertTrue(UpdateBackgroundPolicy.isSupportedApi(29))
        assertTrue(UpdateBackgroundPolicy.isSupportedApi(31))
        assertTrue(UpdateBackgroundPolicy.isSupportedApi(34))
        assertFalse(UpdateBackgroundPolicy.isSupportedApi(35))
        assertFalse(UpdateBackgroundPolicy.isSupportedApi(0))
    }

    @Test
    fun dailyJobIsSingleConnectedBestEffortPeriodicJob() {
        val spec = UpdateBackgroundPolicy.DAILY_JOB_SPEC
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_ID, spec.jobId)
        assertEquals(24L * 60L * 60L * 1000L, spec.intervalMs)
        assertEquals(6L * 60L * 60L * 1000L, spec.flexMs)
        assertTrue(spec.flexMs < spec.intervalMs)
        assertEquals(
            UpdateBackgroundNetworkRequirement.CONNECTED,
            spec.networkRequirement,
        )
        assertTrue(UpdateBackgroundPolicy.DAILY_JOB_ID > 0)
    }

    @Test
    fun manualModeNeverDispatchesEvenWhenConnectedAndUnmetered() {
        val dispatch = UpdateBackgroundPolicy.dispatch(
            mode = UpdateBackgroundMode.MANUAL,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableDownloadBytes = Long.MAX_VALUE / 2,
            ),
        )
        assertEquals(
            UpdateBackgroundDispatch.Skipped(UpdateBackgroundSkipReason.MANUAL),
            dispatch,
        )
    }

    @Test
    fun offlineConditionsSkipChecksForBothAutomaticModes() {
        listOf(
            UpdateBackgroundMode.CHECK_NOTIFY,
            UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
        ).forEach { mode ->
            val dispatch = UpdateBackgroundPolicy.dispatch(
                mode = mode,
                conditions = UpdateBackgroundConditions(
                    connectivity = UpdateBackgroundConnectivity.OFFLINE,
                    usableDownloadBytes = Long.MAX_VALUE / 2,
                ),
            )
            assertEquals(
                UpdateBackgroundDispatch.Skipped(UpdateBackgroundSkipReason.OFFLINE),
                dispatch,
            )
        }
    }

    @Test
    fun checkNotifyRunsOnMeteredAndNeverAllowsAutoDownload() {
        listOf(
            UpdateBackgroundConnectivity.METERED,
            UpdateBackgroundConnectivity.UNMETERED,
        ).forEach { connectivity ->
            val request = runRequest(
                mode = UpdateBackgroundMode.CHECK_NOTIFY,
                conditions = UpdateBackgroundConditions(
                    connectivity = connectivity,
                    usableDownloadBytes = Long.MAX_VALUE / 2,
                ),
            )
            assertEquals(connectivity, request.connectivity)
            assertFalse(request.allowAutoDownload)
            assertFalse(request.canAutoDownload(1024L))
        }
    }

    @Test
    fun autoDownloadChecksOnMeteredButOnlyDownloadsOnUnmeteredWithSpace() {
        val metered = runRequest(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.METERED,
                usableDownloadBytes = Long.MAX_VALUE / 2,
            ),
        )
        assertEquals(UpdateBackgroundConnectivity.METERED, metered.connectivity)
        assertFalse(metered.allowAutoDownload)
        assertFalse(metered.canAutoDownload(1024L))

        val unmeteredNoSpace = runRequest(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableDownloadBytes = 1024L +
                    UpdateDownloadConfig.DEFAULT_FREE_SPACE_RESERVE_BYTES - 1L,
            ),
        )
        assertTrue(unmeteredNoSpace.allowAutoDownload)
        assertFalse(unmeteredNoSpace.canAutoDownload(1024L))

        val unmeteredExact = runRequest(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableDownloadBytes = 1024L +
                    UpdateDownloadConfig.DEFAULT_FREE_SPACE_RESERVE_BYTES,
            ),
        )
        assertTrue(unmeteredExact.allowAutoDownload)
        assertTrue(unmeteredExact.canAutoDownload(1024L))
        assertFalse(unmeteredExact.canAutoDownload(1025L))
    }

    @Test
    fun autoDownloadRejectsInvalidSizesAndOverflow() {
        val base = runRequest(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableDownloadBytes = Long.MAX_VALUE,
            ),
        )
        assertFalse(base.canAutoDownload(0L))
        assertFalse(base.canAutoDownload(-1L))
        assertFalse(base.canAutoDownload(UpdateInstallPolicy.MAX_APK_BYTES + 1L))
        assertTrue(base.canAutoDownload(UpdateInstallPolicy.MAX_APK_BYTES))

        val overflow = UpdateBackgroundRequest(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            connectivity = UpdateBackgroundConnectivity.UNMETERED,
            usableDownloadBytes = Long.MAX_VALUE,
            freeSpaceReserveBytes = Long.MAX_VALUE,
        )
        assertFalse(overflow.canAutoDownload(1L))
    }

    @Test
    fun dispatchSanitizesNegativeStorageAndPropagatesCancellation() {
        var cancelled = true
        val dispatch = UpdateBackgroundPolicy.dispatch(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableDownloadBytes = -500L,
            ),
            cancellation = UpdateCancellation { cancelled },
        )
        val request = (dispatch as UpdateBackgroundDispatch.Run).request
        assertEquals(0L, request.usableDownloadBytes)
        assertTrue(request.cancellation.isCancelled())
        assertFalse(request.canAutoDownload(1L))
        cancelled = false
        assertFalse(request.cancellation.isCancelled())
    }

    @Test
    fun systemStopRetriesAutomaticModesButDropsManualOptOut() {
        assertFalse(UpdateBackgroundPolicy.shouldRetryAfterSystemStop(UpdateBackgroundMode.MANUAL))
        assertTrue(
            UpdateBackgroundPolicy.shouldRetryAfterSystemStop(
                UpdateBackgroundMode.CHECK_NOTIFY,
            ),
        )
        assertTrue(
            UpdateBackgroundPolicy.shouldRetryAfterSystemStop(
                UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            ),
        )
    }

    @Test
    fun disabledEngineIsSafeNoOpDefault() {
        val request = runRequest(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableDownloadBytes = Long.MAX_VALUE / 2,
            ),
        )
        assertEquals(
            UpdateBackgroundOutcome.DISABLED,
            UpdateBackgroundEngine.DISABLED.runBackgroundUpdate(request),
        )
    }

    @Test
    fun runtimeDefaultsToDisabledAndCanBeInstalledAndReset() {
        try {
            UpdateBackgroundRuntime.resetToDisabled()
            assertSame(
                UpdateBackgroundEngine.DISABLED,
                UpdateBackgroundRuntime.currentEngine(),
            )
            val engine = UpdateBackgroundEngine { UpdateBackgroundOutcome.UP_TO_DATE }
            UpdateBackgroundRuntime.installEngine(engine)
            assertSame(engine, UpdateBackgroundRuntime.currentEngine())
        } finally {
            UpdateBackgroundRuntime.resetToDisabled()
        }
        assertSame(
            UpdateBackgroundEngine.DISABLED,
            UpdateBackgroundRuntime.currentEngine(),
        )
    }

    private fun runRequest(
        mode: UpdateBackgroundMode,
        conditions: UpdateBackgroundConditions,
    ): UpdateBackgroundRequest {
        val dispatch = UpdateBackgroundPolicy.dispatch(
            mode = mode,
            conditions = conditions,
        )
        return (dispatch as UpdateBackgroundDispatch.Run).request
    }
}
