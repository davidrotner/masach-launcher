package io.github.davidrotner.masach.update.scheduling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class UpdateBackgroundJobSessionTest {
    private class ManualExecutor : Executor {
        val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runNext() {
            tasks.removeFirst().run()
        }

        fun runAll() {
            while (tasks.isNotEmpty()) runNext()
        }
    }

    private class ThrowingExecutor : Executor {
        override fun execute(command: Runnable) {
            throw RejectedExecutionException("shutdown")
        }
    }

    private class RecordingEngine(
        var outcome: UpdateBackgroundOutcome = UpdateBackgroundOutcome.UPDATE_AVAILABLE,
        private val onRun: (UpdateBackgroundRequest) -> Unit = {},
    ) : UpdateBackgroundEngine {
        var calls = 0
        var lastRequest: UpdateBackgroundRequest? = null

        override fun runBackgroundUpdate(request: UpdateBackgroundRequest): UpdateBackgroundOutcome {
            calls++
            lastRequest = request
            onRun(request)
            return outcome
        }
    }

    private fun connected(
        connectivity: UpdateBackgroundConnectivity = UpdateBackgroundConnectivity.METERED,
        usableBytes: Long = 256L * 1024L * 1024L,
    ) = UpdateBackgroundConditions(connectivity, usableBytes)

    @Test
    fun unsupportedApiManualAndOfflineSkipWithoutCallingEngine() {
        val executor = ManualExecutor()
        val engine = RecordingEngine()
        var mode = UpdateBackgroundMode.CHECK_NOTIFY
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { mode },
            executor = executor,
        )

        val unsupported = session.start(
            mode = mode,
            conditions = connected(),
            supportedApi = false,
        ) { }
        assertEquals(UpdateBackgroundStartResult.SKIPPED_UNSUPPORTED_API, unsupported)

        val manual = session.start(
            mode = UpdateBackgroundMode.MANUAL,
            conditions = connected(),
        ) { }
        assertEquals(UpdateBackgroundStartResult.SKIPPED_MANUAL, manual)

        val offline = session.start(
            mode = mode,
            conditions = UpdateBackgroundConditions(
                connectivity = UpdateBackgroundConnectivity.OFFLINE,
                usableDownloadBytes = 123L,
            ),
        ) { }
        assertEquals(UpdateBackgroundStartResult.SKIPPED_OFFLINE, offline)

        assertTrue(executor.tasks.isEmpty())
        assertEquals(0, engine.calls)
    }

    @Test
    fun meteredCheckNotifyRunsEngineAndDeliversOutcomeOnce() {
        val executor = ManualExecutor()
        val engine = RecordingEngine(UpdateBackgroundOutcome.UPDATE_AVAILABLE)
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = executor,
        )

        val started = session.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(UpdateBackgroundConnectivity.METERED),
        ) { outcomes += it }
        assertEquals(UpdateBackgroundStartResult.STARTED, started)
        assertEquals(0, engine.calls)
        assertTrue(outcomes.isEmpty())

        executor.runAll()

        assertEquals(1, engine.calls)
        val request = engine.lastRequest!!
        assertEquals(UpdateBackgroundMode.CHECK_NOTIFY, request.mode)
        assertEquals(UpdateBackgroundConnectivity.METERED, request.connectivity)
        assertEquals(256L * 1024L * 1024L, request.usableDownloadBytes)
        assertFalse(request.allowAutoDownload)
        assertFalse(request.cancellation.isCancelled())
        assertEquals(listOf(UpdateBackgroundOutcome.UPDATE_AVAILABLE), outcomes)
        assertFalse(session.stop())
    }

    @Test
    fun unmeteredAutoDownloadRequestAllowsOnlyWhenStorageSufficient() {
        val executor = ManualExecutor()
        val engine = RecordingEngine(UpdateBackgroundOutcome.DOWNLOADED)
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD },
            executor = executor,
        )
        session.start(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = connected(
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableBytes = 40L * 1024L * 1024L,
            ),
        ) { }
        executor.runAll()

        val request = engine.lastRequest!!
        assertTrue(request.allowAutoDownload)
        assertTrue(request.canAutoDownload(20L * 1024L * 1024L))
        assertFalse(request.canAutoDownload(40L * 1024L * 1024L))
    }

    @Test
    fun disabledDefaultEngineReturnsDisabledWithoutSideEffects() {
        val executor = ManualExecutor()
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val session = UpdateBackgroundJobSession(
            engineProvider = { UpdateBackgroundEngine.DISABLED },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = executor,
        )

        val started = session.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(),
        ) { outcomes += it }
        assertEquals(UpdateBackgroundStartResult.STARTED, started)
        executor.runAll()

        assertEquals(listOf(UpdateBackgroundOutcome.DISABLED), outcomes)
    }

    @Test
    fun stopBeforeExecutionCancelsAndSuppressesEngineAndCallback() {
        val executor = ManualExecutor()
        var engineProviderCalls = 0
        val engine = RecordingEngine()
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val session = UpdateBackgroundJobSession(
            engineProvider = {
                engineProviderCalls++
                engine
            },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = executor,
        )

        session.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(),
        ) { outcomes += it }
        assertTrue(session.stop())
        assertFalse(session.stop())
        executor.runAll()

        assertEquals(0, engineProviderCalls)
        assertEquals(0, engine.calls)
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun stopDuringEngineCancelsTokenAndSuppressesCallback() {
        val executor = ManualExecutor()
        lateinit var session: UpdateBackgroundJobSession
        var cancellationObservedInEngine = false
        val engine = RecordingEngine(UpdateBackgroundOutcome.DOWNLOADED) { request ->
            session.stop()
            cancellationObservedInEngine = request.cancellation.isCancelled()
        }
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD },
            executor = executor,
        )

        session.start(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = connected(UpdateBackgroundConnectivity.UNMETERED),
        ) { outcomes += it }
        executor.runAll()

        assertEquals(1, engine.calls)
        assertTrue(cancellationObservedInEngine)
        assertTrue(outcomes.isEmpty())
        assertFalse(session.stop())
    }

    @Test
    fun optOutModeChangeCancelsBeforeEngineCallButCompletesWithoutWork() {
        val executor = ManualExecutor()
        val engine = RecordingEngine()
        var mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { mode },
            executor = executor,
        )

        session.start(
            mode = mode,
            conditions = connected(UpdateBackgroundConnectivity.UNMETERED),
        ) { outcomes += it }
        mode = UpdateBackgroundMode.MANUAL
        executor.runAll()

        assertEquals(0, engine.calls)
        assertEquals(listOf(UpdateBackgroundOutcome.CANCELLED), outcomes)
        assertFalse(session.stop())
    }

    @Test
    fun engineRuntimeFailureDeliversFailedOutcome() {
        val executor = ManualExecutor()
        val engine = UpdateBackgroundEngine {
            throw IllegalStateException("engine failure")
        }
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = executor,
        )

        session.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(),
        ) { outcomes += it }
        executor.runAll()

        assertEquals(listOf(UpdateBackgroundOutcome.FAILED), outcomes)
    }

    @Test
    fun executorRejectionClearsActiveRunAndReportsSkipped() {
        val engine = RecordingEngine()
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = ThrowingExecutor(),
        )

        val result = session.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(),
        ) { }

        assertEquals(UpdateBackgroundStartResult.SKIPPED_EXECUTOR_REJECTED, result)
        assertFalse(session.stop())
        assertEquals(0, engine.calls)
    }

    @Test
    fun reentrantStartCancelsOlderRunAndDeliversOnlyNewOutcome() {
        val executor = ManualExecutor()
        val engine = RecordingEngine(UpdateBackgroundOutcome.UPDATE_AVAILABLE)
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val session = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD },
            executor = executor,
        )

        session.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(UpdateBackgroundConnectivity.METERED),
        ) { outcomes += it }
        session.start(
            mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            conditions = connected(UpdateBackgroundConnectivity.UNMETERED),
        ) { outcomes += it }

        executor.runAll()

        assertEquals(1, engine.calls)
        assertEquals(
            UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
            engine.lastRequest!!.mode,
        )
        assertEquals(listOf(UpdateBackgroundOutcome.UPDATE_AVAILABLE), outcomes)
    }

    @Test
    fun recreationWithNewSessionUsesFreshCancellationState() {
        val firstExecutor = ManualExecutor()
        val engine = RecordingEngine(UpdateBackgroundOutcome.UP_TO_DATE)
        val outcomes = mutableListOf<UpdateBackgroundOutcome>()
        val first = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = firstExecutor,
        )
        first.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(),
        ) { outcomes += it }
        assertTrue(first.stop())

        val secondExecutor = ManualExecutor()
        val second = UpdateBackgroundJobSession(
            engineProvider = { engine },
            modeProvider = { UpdateBackgroundMode.CHECK_NOTIFY },
            executor = secondExecutor,
        )
        val started = second.start(
            mode = UpdateBackgroundMode.CHECK_NOTIFY,
            conditions = connected(),
        ) { outcomes += it }
        assertEquals(UpdateBackgroundStartResult.STARTED, started)
        secondExecutor.runAll()

        assertEquals(1, engine.calls)
        assertFalse(engine.lastRequest!!.cancellation.isCancelled())
        assertEquals(UpdateBackgroundMode.CHECK_NOTIFY, engine.lastRequest!!.mode)
        assertEquals(listOf(UpdateBackgroundOutcome.UP_TO_DATE), outcomes)
    }
}
