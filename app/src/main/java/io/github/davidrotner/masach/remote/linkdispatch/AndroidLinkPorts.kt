package io.github.davidrotner.masach.remote.linkdispatch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.github.davidrotner.masach.remote.links.ApprovedBrowserConfig
import io.github.davidrotner.masach.remote.links.ApprovedBrowserDestination
import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.ApprovedServiceDestination
import io.github.davidrotner.masach.remote.links.GuardedPlayerOpenResult
import io.github.davidrotner.masach.remote.links.GuardedPlayerStopResult
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.launch.AndroidGuardedBrowserLauncher
import io.github.davidrotner.masach.remote.links.launch.AndroidGuardedServiceAppLauncher
import io.github.davidrotner.masach.remote.media.AndroidGuardedMediaPlayer
import io.github.davidrotner.masach.remote.media.GuardedPlayerPhase
import io.github.davidrotner.masach.remote.media.GuardedPlayerState
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Bounded main-thread handoff for launchers/Media3 that require the UI thread. */
internal class AndroidMainThreadRunner(
    private val timeoutMs: Long = 1_500L,
) {
    private val mainLooper = Looper.getMainLooper()
    private val handler = Handler(mainLooper)

    fun <T> run(block: () -> T): T {
        if (Looper.myLooper() == mainLooper) return block()
        val latch = CountDownLatch(1)
        val result = AtomicReference<Any?>()
        val failure = AtomicReference<Throwable?>()
        if (!handler.post {
                try {
                    result.set(block())
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    latch.countDown()
                }
            }
        ) {
            throw IllegalStateException("main thread unavailable")
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("main thread timeout")
        }
        failure.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }
}

/** Locally preselected browser: the platform's current https VIEW default when not a resolver/self. */
internal fun resolveApprovedBrowserPackage(context: Context): String? {
    val appContext = context.applicationContext
    val packageManager = appContext.packageManager
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.invalid/"))
        .addCategory(Intent.CATEGORY_BROWSABLE)
    fun acceptable(packageName: String?): Boolean =
        !packageName.isNullOrBlank() &&
            packageName != appContext.packageName &&
            packageName != "android" &&
            packageName != "com.android.internal.app.ResolverActivity"

    val resolved = runCatching {
        packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    }.getOrNull()
    if (acceptable(resolved)) return resolved
    return runCatching {
        packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .firstOrNull(::acceptable)
    }.getOrNull()
}

internal class AndroidLinkServiceLauncherPort(
    private val activityProvider: () -> Activity?,
    private val installedApps: InstalledApps,
    private val mainThread: AndroidMainThreadRunner,
) : LinkServiceLauncherPort {
    override fun launch(destination: ApprovedServiceDestination): HandoffLaunchResult {
        val activity = activityProvider() ?: return HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND)
        return try {
            mainThread.run {
                AndroidGuardedServiceAppLauncher(activity, installedApps).launch(destination)
            }
        } catch (_: RuntimeException) {
            HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND)
        }
    }
}

internal class AndroidLinkBrowserLauncherPort(
    private val activityProvider: () -> Activity?,
    private val installedApps: InstalledApps,
    private val browserPackageProvider: () -> String?,
    private val mainThread: AndroidMainThreadRunner,
) : LinkBrowserLauncherPort {
    override fun launch(destination: ApprovedBrowserDestination): HandoffLaunchResult {
        val activity = activityProvider() ?: return HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND)
        val approved = browserPackageProvider() ?: return HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
        return try {
            mainThread.run {
                AndroidGuardedBrowserLauncher(
                    activity = activity,
                    installedApps = installedApps,
                    approvedBrowser = ApprovedBrowserConfig(approved),
                ).launch(destination)
            }
        } catch (_: RuntimeException) {
            HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND)
        }
    }
}

data class AndroidLinkPlayerOverlay(
    val player: AndroidGuardedMediaPlayer,
)

/**
 * Production built-in player adapter. Only Media3's rendered-first-frame
 * transition reports first frame for the currently open request.
 */
internal class AndroidLinkPlayerPort(
    context: Context,
    resolver: HostResolver,
    config: LinkPolicyConfig = LinkPolicyConfig(),
    private val mainThread: AndroidMainThreadRunner = AndroidMainThreadRunner(),
    private val clock: Clock = Clock.systemUTC(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : DispatchMediaPlayer {
    private val player = AndroidGuardedMediaPlayer(context, resolver, config)
    private val _overlay = MutableStateFlow<AndroidLinkPlayerOverlay?>(null)
    val overlay: StateFlow<AndroidLinkPlayerOverlay?> = _overlay.asStateFlow()

    private val lock = Any()
    private var activeRequestId: String? = null
    private var activeListener: DispatchMediaListener? = null
    private var firstFrameReported: Boolean = false

    init {
        scope.launch {
            player.state.collect { state -> onPlayerState(state) }
        }
    }

    override fun openForRequest(
        destination: ApprovedPlayerDestination,
        requestId: String,
        listener: DispatchMediaListener,
    ): GuardedPlayerOpenResult {
        val result = try {
            mainThread.run { player.open(destination) }
        } catch (_: RuntimeException) {
            GuardedPlayerOpenResult.Failure(LinkFailureCode.DEVICE_BUSY, "main thread failed")
        }
        if (result is GuardedPlayerOpenResult.Opening) {
            synchronized(lock) {
                activeRequestId = requestId
                activeListener = listener
                firstFrameReported = false
            }
            _overlay.value = AndroidLinkPlayerOverlay(player)
        } else {
            synchronized(lock) {
                activeRequestId = null
                activeListener = null
                firstFrameReported = false
            }
            _overlay.value = null
        }
        return result
    }

    override fun stopBuiltInPlayer(): GuardedPlayerStopResult {
        return try {
            mainThread.run { player.stopBuiltInPlayer() }
        } catch (_: RuntimeException) {
            GuardedPlayerStopResult.Failure(LinkFailureCode.DEVICE_BUSY)
        }
    }

    fun release() {
        runCatching { stopBuiltInPlayer() }
        scope.cancel()
    }

    private fun onPlayerState(state: GuardedPlayerState) {
        when (state.phase) {
            GuardedPlayerPhase.PLAYING -> {
                val requestId: String
                val listener: DispatchMediaListener
                synchronized(lock) {
                    if (activeRequestId == null || firstFrameReported) return
                    if (state.firstFrameAtMs == null) return
                    firstFrameReported = true
                    requestId = activeRequestId!!
                    listener = activeListener ?: return
                }
                listener.onFirstFrame(requestId, Instant.now(clock))
            }
            GuardedPlayerPhase.FAILED -> {
                val listener = clearActive()
                if (listener != null) listener.onFailed(state.failureCode)
            }
            GuardedPlayerPhase.ENDED,
            GuardedPlayerPhase.STOPPED,
            -> {
                val listener = clearActive()
                if (listener != null) listener.onStopped()
            }
            else -> Unit
        }
    }

    private fun clearActive(): DispatchMediaListener? {
        val listener = synchronized(lock) {
            val current = activeListener
            activeRequestId = null
            activeListener = null
            firstFrameReported = false
            current
        }
        _overlay.value = null
        return listener
    }
}
