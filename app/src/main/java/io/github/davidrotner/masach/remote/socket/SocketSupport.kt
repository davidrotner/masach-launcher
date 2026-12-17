package io.github.davidrotner.masach.remote.socket

import java.util.Random

/**
 * Exponential reconnect delay with bounded jitter in [0.8, 1.2] of the base
 * delay, clamped to [maxDelayMs] (default 60 seconds). No wake lock or
 * platform scheduler is involved; the client schedules one timer at a time.
 */
data class ReconnectPolicy(
    val initialDelayMs: Long = 1_000L,
    val multiplier: Double = 2.0,
    val maxDelayMs: Long = SocketContract.RECONNECT_MAX_DELAY_MS,
    val jitterFraction: Double = 0.2,
) {
    init {
        require(initialDelayMs in 1..maxDelayMs) { "initialDelayMs" }
        require(multiplier > 1.0) { "multiplier" }
        require(maxDelayMs in 1..SocketContract.RECONNECT_MAX_DELAY_MS) { "maxDelayMs" }
        require(jitterFraction in 0.0..0.5) { "jitterFraction" }
    }

    fun baseDelayMs(attempt: Int): Long {
        require(attempt >= 1) { "attempt starts at 1" }
        var delay = initialDelayMs
        var index = 1
        while (index < attempt && delay < maxDelayMs) {
            val scaled = (delay.toDouble() * multiplier).toLong()
            delay = when {
                scaled <= delay -> maxDelayMs
                scaled >= maxDelayMs -> maxDelayMs
                else -> scaled
            }
            index++
        }
        return delay
    }

    fun delayMs(attempt: Int, random: Random): Long {
        val base = baseDelayMs(attempt)
        if (jitterFraction == 0.0) return base
        val magnitude = (base.toDouble() * jitterFraction * random.nextDouble()).toLong()
        val offset = if (random.nextBoolean()) magnitude else -magnitude
        return (base + offset).coerceIn(0L, maxDelayMs)
    }
}

/** Bounded outbound text-frame queue, measured in UTF-8 bytes and frame count. */
class BoundedFrameQueue(
    val maxFrames: Int = SocketContract.MAX_OUTBOUND_QUEUE_FRAMES,
    val maxBytes: Int = SocketContract.MAX_OUTBOUND_QUEUE_BYTES,
) {
    private data class Entry(val text: String, val bytes: Int)

    private val entries = ArrayDeque<Entry>()
    private var queuedBytes: Long = 0L

    init {
        require(maxFrames in 1..1024) { "maxFrames" }
        require(maxBytes in 1..SocketContract.MAX_TEXT_FRAME_BYTES * 4) { "maxBytes" }
    }

    val size: Int get() = entries.size
    val byteCount: Long get() = queuedBytes
    val isEmpty: Boolean get() = entries.isEmpty()

    fun offer(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (entries.size >= maxFrames) return false
        if (bytes > maxBytes || queuedBytes + bytes > maxBytes) return false
        entries.addLast(Entry(text, bytes))
        queuedBytes += bytes
        return true
    }

    fun poll(): String? {
        val entry = entries.removeFirstOrNull() ?: return null
        queuedBytes -= entry.bytes
        return entry.text
    }

    fun clear() {
        entries.clear()
        queuedBytes = 0L
    }
}

/** Minimal redacted transport failure passed from the WebSocket adapter. */
enum class SocketTransportFailureKind {
    TLS_VERIFICATION_FAILED,
    NETWORK_UNAVAILABLE,
    HTTP_UPGRADE_REJECTED,
    ENDPOINT_REJECTED,
    CLIENT_ERROR,
    OTHER,
}

data class SocketTransportFailure(
    val kind: SocketTransportFailureKind,
    val httpStatus: Int? = null,
) {
    override fun toString(): String =
        "SocketTransportFailure(kind=$kind${httpStatus?.let { ", httpStatus=$it" } ?: ""})"
}

/** Single-use cancellable timer used by the client state machine. */
fun interface SocketTimer {
    fun cancel()
}

/** Injectable scheduler; production uses daemon JVM threads, not a wake lock. */
fun interface SocketScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): SocketTimer
}

class DefaultSocketScheduler : SocketScheduler {
    private val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "masach-socket-timer").apply { isDaemon = true }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): SocketTimer {
        val future = executor.schedule(
            { runCatching { task() } },
            delayMs.coerceAtLeast(0L),
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        return SocketTimer { future.cancel(false) }
    }

    companion object {
        val shared: DefaultSocketScheduler by lazy { DefaultSocketScheduler() }
    }
}
