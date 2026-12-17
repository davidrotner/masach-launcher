package io.github.davidrotner.masach.remote.socket

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SocketSupportTest {
    @Test
    fun reconnectPolicyIsExponentialJitteredAndCappedAtSixtySeconds() {
        val policy = ReconnectPolicy()
        assertEquals(1_000L, policy.baseDelayMs(1))
        assertEquals(2_000L, policy.baseDelayMs(2))
        assertEquals(4_000L, policy.baseDelayMs(3))
        assertEquals(60_000L, policy.baseDelayMs(7))
        assertEquals(60_000L, policy.baseDelayMs(30))
        assertEquals(60_000L, policy.maxDelayMs)

        val random = Random(42L)
        var sawJitter = false
        for (attempt in 1..40) {
            val first = policy.delayMs(attempt, random)
            val second = policy.delayMs(attempt, random)
            assertTrue(first in 0..60_000L)
            assertTrue(second in 0..60_000L)
            if (first != second) sawJitter = true
        }
        assertTrue(sawJitter)

        val noJitter = ReconnectPolicy(jitterFraction = 0.0)
        assertEquals(1_000L, noJitter.delayMs(1, Random(1L)))
        assertEquals(60_000L, noJitter.delayMs(10, Random(1L)))
    }

    @Test
    fun boundedQueueTracksUtf8BytesAndRejectsOverflow() {
        val queue = BoundedFrameQueue(maxFrames = 2, maxBytes = 20)
        assertTrue(queue.offer("hello"))
        assertTrue(queue.offer("שלום")) // 8 UTF-8 bytes
        assertEquals(2, queue.size)
        assertEquals(13L, queue.byteCount)
        assertFalse(queue.offer("x"))
        queue.clear()
        assertEquals(0, queue.size)
        assertEquals(0L, queue.byteCount)

        val bytesQueue = BoundedFrameQueue(maxFrames = 10, maxBytes = 10)
        assertFalse(bytesQueue.offer("12345678901"))
        assertTrue(bytesQueue.offer("1234567890"))
        assertFalse(bytesQueue.offer("a"))
        assertEquals("1234567890", bytesQueue.poll())
        assertEquals(0L, bytesQueue.byteCount)
        assertTrue(bytesQueue.isEmpty)
    }
}
