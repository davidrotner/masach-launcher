package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.IpAddress
import io.github.davidrotner.masach.remote.links.ResolverFailure
import io.github.davidrotner.masach.remote.links.ResolverOutcome
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Synthetic-friendly address lookup seam; production uses the platform resolver. */
fun interface AddressLookup {
    fun lookup(host: String): List<String>
}

object SystemAddressLookup : AddressLookup {
    override fun lookup(host: String): List<String> {
        val answers = InetAddress.getAllByName(host)
        return answers.map { address -> address.hostAddress ?: "" }
    }
}

/**
 * Real Android/JVM resolver adapter for remote.links HostResolver.
 *
 * It returns every IPv4 and IPv6 answer from the platform resolver unchanged so
 * DnsLinkResolver can reject empty, oversized or mixed public/private answers
 * as a whole. It never filters down to one family and never invents an answer.
 * Optional timeout bounds a classification attempt; a blocked platform lookup
 * is best-effort cancelled through interruption.
 */
class AndroidHostResolver(
    private val lookup: AddressLookup = SystemAddressLookup,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) : HostResolver {
    private val executor = Executors.newCachedThreadPool(object : ThreadFactory {
        override fun newThread(runnable: Runnable): Thread =
            Thread(runnable, "masach-media-dns").apply { isDaemon = true }
    })

    override fun resolve(host: String): ResolverOutcome {
        if (!isPlausibleHostName(host)) return ResolverOutcome.Failure(ResolverFailure.UNKNOWN)
        val future = try {
            executor.submit<List<String>> { lookup.lookup(host) }
        } catch (_: Exception) {
            return ResolverOutcome.Failure(ResolverFailure.UNKNOWN)
        }
        val rawAnswers = try {
            if (timeoutMs <= 0L) future.get() else future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            return ResolverOutcome.Failure(ResolverFailure.TIMEOUT)
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            return ResolverOutcome.Failure(ResolverFailure.UNKNOWN)
        } catch (failure: ExecutionException) {
            return ResolverOutcome.Failure(failureCause(failure))
        } catch (_: Exception) {
            future.cancel(true)
            return ResolverOutcome.Failure(ResolverFailure.UNKNOWN)
        }

        val parsed = ArrayList<IpAddress>(rawAnswers.size)
        for (raw in rawAnswers) {
            val address = IpAddress.parseStrict(raw)
                ?: return ResolverOutcome.Failure(ResolverFailure.UNKNOWN)
            parsed += address
        }
        return ResolverOutcome.Answers(parsed)
    }

    private fun failureCause(failure: ExecutionException): ResolverFailure {
        val cause = failure.cause
        return when (cause) {
            is TimeoutException, is SocketTimeoutException -> ResolverFailure.TIMEOUT
            is UnknownHostException -> ResolverFailure.NETWORK_UNAVAILABLE
            else -> ResolverFailure.UNKNOWN
        }
    }

    private fun isPlausibleHostName(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (host.any { it.code <= 0x20 || it.code == 0x7F || it.code > 0x7E }) return false
        if (host.contains('/') || host.contains('\\') || host.contains('@') || host.contains(':')) return false
        return true
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 1500L
    }
}
