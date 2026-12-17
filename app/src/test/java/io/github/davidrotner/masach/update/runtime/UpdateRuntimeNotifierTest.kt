package io.github.davidrotner.masach.update.runtime

import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateEvent
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRuntimeNotifierTest {
    private class FakeSink : UpdateNotificationSink {
        val events = mutableListOf<String>()

        override fun post(content: UpdateNotificationContent) {
            events += "post:${content.kind}:${content.versionName}:${content.versionCode}"
        }

        override fun cancel() {
            events += "cancel"
        }
    }

    @Test
    fun collectsAutomaticEventsAndHonorsDynamicConsentAndMode() {
        val sharedEvents = MutableSharedFlow<UpdateEvent>(extraBufferCapacity = 8)
        val state = MutableStateFlow(UpdateState(mode = UpdateMode.CHECK_AND_NOTIFY))
        val sink = FakeSink()
        var allowed = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val notifier = UpdateRuntimeNotifier(
            events = sharedEvents,
            state = state,
            sink = sink,
            notificationsAllowed = { allowed },
        )
        val job = notifier.start(scope)
        assertTrue(job != null)
        assertTrue(notifier.start(scope) == null)

        sharedEvents.tryEmit(
            UpdateEvent.CheckFinished(
                operationId = "c1",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UPDATE_AVAILABLE,
                versionName = "1.2.0",
                versionCode = 3,
            ),
        )
        assertEquals(listOf("post:UPDATE_AVAILABLE:1.2.0:3"), sink.events)

        allowed = false
        sharedEvents.tryEmit(
            UpdateEvent.CheckFinished(
                operationId = "c2",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UPDATE_AVAILABLE,
                versionName = "1.3.0",
                versionCode = 4,
            ),
        )
        assertEquals(1, sink.events.size)

        allowed = true
        state.value = UpdateState(mode = UpdateMode.MANUAL)
        sharedEvents.tryEmit(
            UpdateEvent.CheckFinished(
                operationId = "c3",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UPDATE_AVAILABLE,
                versionName = "1.4.0",
                versionCode = 5,
            ),
        )
        assertEquals(1, sink.events.size)

        state.value = UpdateState(mode = UpdateMode.AUTO_DOWNLOAD)
        sharedEvents.tryEmit(
            UpdateEvent.DownloadFinished(
                operationId = "d1",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                versionName = "1.2.0",
                completed = true,
            ),
        )
        assertEquals(
            listOf(
                "post:UPDATE_AVAILABLE:1.2.0:3",
                "post:READY_TO_INSTALL:1.2.0:null",
            ),
            sink.events,
        )

        sharedEvents.tryEmit(UpdateEvent.DownloadDeleted(UpdateCommandOrigin.TV_LOCAL, "1.2.0"))
        assertEquals("cancel", sink.events.last())
        scope.cancel()
    }

    @Test
    fun sinkFailuresDoNotStopCollectorAndUpToDateCancels() {
        val sharedEvents = MutableSharedFlow<UpdateEvent>(extraBufferCapacity = 8)
        val state = MutableStateFlow(UpdateState(mode = UpdateMode.CHECK_AND_NOTIFY))
        var posts = 0
        val sink = object : UpdateNotificationSink {
            override fun post(content: UpdateNotificationContent) {
                posts++
                throw IllegalStateException("notification service failure")
            }

            override fun cancel() {
                posts += 100
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        UpdateRuntimeNotifier(sharedEvents, state, sink) { true }.start(scope)

        sharedEvents.tryEmit(
            UpdateEvent.CheckFinished(
                operationId = "c1",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UPDATE_AVAILABLE,
                versionName = "1.2.0",
                versionCode = 3,
            ),
        )
        sharedEvents.tryEmit(
            UpdateEvent.CheckFinished(
                operationId = "c2",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UP_TO_DATE,
                versionName = "1.1.0",
                versionCode = 2,
            ),
        )
        assertEquals(101, posts)
        scope.cancel()
    }
}
