package io.github.davidrotner.masach.ui.remotehome

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Executes a remote Home command synchronously on the Android main thread so
 * it can safely update Compose state. Called directly when already on main;
 * otherwise posts and waits with a bounded timeout. Timeout/teardown surfaces
 * as [RemoteHomeUnavailableException] so the command gate reports a retryable
 * device-busy rejection rather than applying a lost action.
 */
internal class AndroidMainThreadRemoteHomeExecutor(
    private val timeoutMs: Long = 1_200L,
) : RemoteHomeCommandExecutor {
    private val mainLooper = Looper.getMainLooper()
    private val handler = Handler(mainLooper)

    override fun <T> execute(block: () -> T): T {
        if (timeoutMs <= 0L) throw RemoteHomeUnavailableException()
        if (Looper.myLooper() == mainLooper) return block()

        val latch = CountDownLatch(1)
        val result = AtomicReference<Any?>()
        val failure = AtomicReference<Throwable?>()
        val posted = handler.post {
            try {
                result.set(block())
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) throw RemoteHomeUnavailableException()
        val completed = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) throw RemoteHomeUnavailableException()
        failure.get()?.let { error ->
            if (error is RuntimeException) throw error
            throw RemoteHomeUnavailableException()
        }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }
}
