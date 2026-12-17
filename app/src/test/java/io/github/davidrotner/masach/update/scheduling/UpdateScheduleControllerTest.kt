package io.github.davidrotner.masach.update.scheduling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateScheduleControllerTest {
    private class FakeStore(
        initial: UpdateBackgroundMode = UpdateBackgroundMode.MANUAL,
    ) : UpdateScheduleStore {
        var mode: UpdateBackgroundMode = initial
        var failWrite = false
        var writes = 0

        override fun readMode(): UpdateBackgroundMode = mode

        override fun writeMode(mode: UpdateBackgroundMode): Boolean {
            writes++
            if (failWrite) return false
            this.mode = mode
            return true
        }
    }

    private class FakePort : UpdateJobSchedulerPort {
        var pending: DailyUpdateJobSpec? = null
        var scheduleCalls = 0
        var cancelCalls = 0
        var scheduleResult = true
        var throwOnSchedule = false
        var throwOnCancel = false
        var throwOnIsScheduled = false
        val cancelledJobIds = mutableListOf<Int>()

        override fun isScheduled(spec: DailyUpdateJobSpec): Boolean {
            if (throwOnIsScheduled) throw IllegalStateException("read failure")
            return pending == spec
        }

        override fun schedule(spec: DailyUpdateJobSpec): Boolean {
            scheduleCalls++
            if (throwOnSchedule) throw IllegalStateException("schedule failure")
            if (!scheduleResult) return false
            pending = spec
            return true
        }

        override fun cancel(jobId: Int) {
            cancelCalls++
            cancelledJobIds += jobId
            if (throwOnCancel) throw IllegalStateException("cancel failure")
            if (pending?.jobId == jobId) {
                pending = null
            }
        }
    }

    @Test
    fun reconcileManualDefaultCancelsAnyStaleJobWithoutScheduling() {
        val store = FakeStore()
        val port = FakePort().apply {
            pending = UpdateBackgroundPolicy.DAILY_JOB_SPEC
        }
        val controller = UpdateScheduleController(store, port)

        val outcome = controller.reconcile()

        assertEquals(UpdateBackgroundMode.MANUAL, controller.currentMode())
        assertEquals(UpdateBackgroundMode.MANUAL, outcome.mode)
        assertEquals(UpdateScheduleStatus.CANCELLED, outcome.status)
        assertNull(port.pending)
        assertEquals(0, port.scheduleCalls)
        assertEquals(listOf(UpdateBackgroundPolicy.DAILY_JOB_ID), port.cancelledJobIds)
    }

    @Test
    fun applyCheckNotifyPersistsAndSchedulesOnceIdempotently() {
        val store = FakeStore()
        val port = FakePort()
        val controller = UpdateScheduleController(store, port)

        val first = controller.applyMode(UpdateBackgroundMode.CHECK_NOTIFY)
        val second = controller.applyMode(UpdateBackgroundMode.CHECK_NOTIFY)

        assertEquals(UpdateBackgroundMode.CHECK_NOTIFY, store.mode)
        assertEquals(UpdateScheduleStatus.SCHEDULED, first.status)
        assertEquals(UpdateScheduleStatus.ALREADY_SCHEDULED, second.status)
        assertEquals(1, port.scheduleCalls)
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_SPEC, port.pending)
        assertEquals(0, port.cancelCalls)
    }

    @Test
    fun switchingBetweenAutomaticModesKeepsSingleJobAndUpdatesStoredMode() {
        val store = FakeStore()
        val port = FakePort()
        val controller = UpdateScheduleController(store, port)

        controller.applyMode(UpdateBackgroundMode.CHECK_NOTIFY)
        val outcome = controller.applyMode(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD)

        assertEquals(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD, store.mode)
        assertEquals(UpdateScheduleStatus.ALREADY_SCHEDULED, outcome.status)
        assertEquals(1, port.scheduleCalls)
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_SPEC, port.pending)
    }

    @Test
    fun mismatchedStaleJobSpecIsReplacedOnAutomaticApply() {
        val store = FakeStore(UpdateBackgroundMode.CHECK_NOTIFY)
        val stale = UpdateBackgroundPolicy.DAILY_JOB_SPEC.copy(
            networkRequirement = UpdateBackgroundNetworkRequirement.CONNECTED,
            intervalMs = 60L * 60L * 1000L,
            flexMs = 5L * 60L * 1000L,
        )
        val port = FakePort().apply { pending = stale }
        val controller = UpdateScheduleController(store, port)

        val outcome = controller.reconcile()

        assertEquals(UpdateScheduleStatus.SCHEDULED, outcome.status)
        assertEquals(1, port.scheduleCalls)
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_SPEC, port.pending)
        assertTrue(port.pending != stale)
    }

    @Test
    fun optOutToManualCancelsAndRepeatedManualAlwaysCancelsAgain() {
        val store = FakeStore()
        val port = FakePort()
        val controller = UpdateScheduleController(store, port)
        controller.applyMode(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD)
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_SPEC, port.pending)

        val first = controller.applyMode(UpdateBackgroundMode.MANUAL)
        val second = controller.applyMode(UpdateBackgroundMode.MANUAL)

        assertEquals(UpdateBackgroundMode.MANUAL, store.mode)
        assertEquals(UpdateScheduleStatus.CANCELLED, first.status)
        assertEquals(UpdateScheduleStatus.CANCELLED, second.status)
        assertNull(port.pending)
        assertEquals(2, port.cancelCalls)
        assertEquals(1, port.scheduleCalls)
    }

    @Test
    fun persistFailureStillAttemptsCancelAndReportsFailure() {
        val store = FakeStore(UpdateBackgroundMode.CHECK_NOTIFY).apply {
            failWrite = true
        }
        val port = FakePort().apply {
            pending = UpdateBackgroundPolicy.DAILY_JOB_SPEC
        }
        val controller = UpdateScheduleController(store, port)

        val outcome = controller.applyMode(UpdateBackgroundMode.MANUAL)

        assertEquals(UpdateBackgroundMode.CHECK_NOTIFY, store.mode)
        assertEquals(UpdateScheduleStatus.FAILED, outcome.status)
        assertEquals(UpdateScheduleFailureStage.PERSIST_MODE, outcome.failureStage)
        assertEquals(1, port.cancelCalls)
        assertNull(port.pending)
    }

    @Test
    fun automaticPersistFailureDoesNotScheduleOrReportSuccess() {
        val store = FakeStore().apply { failWrite = true }
        val port = FakePort()
        val controller = UpdateScheduleController(store, port)

        val outcome = controller.applyMode(UpdateBackgroundMode.CHECK_NOTIFY)

        assertEquals(UpdateBackgroundMode.MANUAL, store.mode)
        assertEquals(UpdateScheduleStatus.FAILED, outcome.status)
        assertEquals(UpdateScheduleFailureStage.PERSIST_MODE, outcome.failureStage)
        assertEquals(0, port.scheduleCalls)
        assertEquals(0, port.cancelCalls)
    }

    @Test
    fun scheduleFailureIsReportedAndModeRemainsPersistedForRetry() {
        val store = FakeStore()
        val port = FakePort().apply { scheduleResult = false }
        val controller = UpdateScheduleController(store, port)

        val outcome = controller.applyMode(UpdateBackgroundMode.CHECK_NOTIFY)

        assertEquals(UpdateBackgroundMode.CHECK_NOTIFY, store.mode)
        assertEquals(UpdateScheduleStatus.FAILED, outcome.status)
        assertEquals(UpdateScheduleFailureStage.SCHEDULE_JOB, outcome.failureStage)
        assertEquals(1, port.scheduleCalls)

        port.scheduleResult = true
        val retried = controller.reconcile()
        assertEquals(UpdateScheduleStatus.SCHEDULED, retried.status)
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_SPEC, port.pending)
    }

    @Test
    fun scheduleAndCancelPortExceptionsFailSafely() {
        val scheduledStore = FakeStore()
        val scheduledPort = FakePort().apply {
            throwOnIsScheduled = true
            throwOnSchedule = true
        }
        val scheduledOutcome = UpdateScheduleController(
            scheduledStore,
            scheduledPort,
        ).applyMode(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD)
        assertEquals(UpdateScheduleStatus.FAILED, scheduledOutcome.status)
        assertEquals(UpdateScheduleFailureStage.SCHEDULE_JOB, scheduledOutcome.failureStage)

        val manualStore = FakeStore(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD)
        val manualPort = FakePort().apply { throwOnCancel = true }
        val manualOutcome = UpdateScheduleController(
            manualStore,
            manualPort,
        ).applyMode(UpdateBackgroundMode.MANUAL)
        assertEquals(UpdateScheduleStatus.FAILED, manualOutcome.status)
        assertEquals(UpdateScheduleFailureStage.CANCEL_JOB, manualOutcome.failureStage)
        assertEquals(UpdateBackgroundMode.MANUAL, manualStore.mode)
    }

    @Test
    fun processRecreationReconcilesFromPersistedStore() {
        val store = FakeStore(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD)
        val port = FakePort()
        val firstProcess = UpdateScheduleController(store, port)
        assertEquals(UpdateScheduleStatus.SCHEDULED, firstProcess.reconcile().status)

        val recreatedProcess = UpdateScheduleController(store, port)
        val recreatedOutcome = recreatedProcess.reconcile()

        assertEquals(UpdateScheduleStatus.ALREADY_SCHEDULED, recreatedOutcome.status)
        assertEquals(1, port.scheduleCalls)
        assertEquals(UpdateBackgroundPolicy.DAILY_JOB_SPEC, port.pending)
        assertEquals(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD, recreatedProcess.currentMode())
    }

    @Test
    fun processRecreationInManualRemovesJobEvenWhenNoPendingStateKnown() {
        val store = FakeStore(UpdateBackgroundMode.MANUAL)
        val port = FakePort().apply {
            pending = UpdateBackgroundPolicy.DAILY_JOB_SPEC
        }
        val recreated = UpdateScheduleController(store, port)

        val outcome = recreated.reconcile()

        assertEquals(UpdateScheduleStatus.CANCELLED, outcome.status)
        assertNull(port.pending)
        assertEquals(0, port.scheduleCalls)
    }
}
