package io.github.davidrotner.masach.remote.linkdispatch

import io.github.davidrotner.masach.remote.commands.CommandRejectionCode
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkDisposition
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.links.ApprovedBrowserDestination
import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.ApprovedServiceDestination
import io.github.davidrotner.masach.remote.links.GuardedPlayerOpenResult
import io.github.davidrotner.masach.remote.links.GuardedPlayerStopResult
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkRouteOutcome
import java.time.Clock
import java.time.Instant

/** Notification surface from the player port; first frame is only a real rendered frame. */
interface DispatchMediaListener {
    fun onFirstFrame(requestId: String, at: Instant)
    fun onFailed(failureCode: LinkFailureCode?)
    fun onStopped()
}

/**
 * Media port seam for the built-in player. The production Android adapter owns
 * Media3 and the fullscreen overlay; it must only invoke [DispatchMediaListener.onFirstFrame]
 * from Media3's onRenderedFirstFrame for the active request.
 */
interface DispatchMediaPlayer {
    fun openForRequest(
        destination: ApprovedPlayerDestination,
        requestId: String,
        listener: DispatchMediaListener,
    ): GuardedPlayerOpenResult

    fun stopBuiltInPlayer(): GuardedPlayerStopResult
}

/** Coordinator callbacks for truthful playback projection updates. */
interface LinkPlaybackCallbacks {
    fun onLinkRouted(requestId: String, disposition: LinkDisposition)
    fun onFirstFrame(requestId: String, at: Instant)
    fun onPlaybackFailed(failureCode: String?)
    fun onPlaybackStopped()
}

/**
 * TV link dispatch adapter: routes a validated openLink through the guarded
 * policy/preflight, launches the approved destination, and tracks the built-in
 * player lifecycle so only first-frame events can report playing.
 */
class LinkDispatcher(
    private val router: LinkRuntimeRouter,
    private val serviceLauncher: LinkServiceLauncherPort,
    private val browserLauncher: LinkBrowserLauncherPort,
    private val mediaPlayer: DispatchMediaPlayer,
    private val clock: Clock = Clock.systemUTC(),
) : LinkControlPort, PlayerControlPort {
    @Volatile
    var callbacks: LinkPlaybackCallbacks? = null

    private val lock = Any()
    private var activePlayerRequestId: String? = null

    private val mediaListener = object : DispatchMediaListener {
        override fun onFirstFrame(requestId: String, at: Instant) {
            synchronized(lock) {
                if (activePlayerRequestId != requestId) return
            }
            callbacks?.onFirstFrame(requestId, at)
        }

        override fun onFailed(failureCode: LinkFailureCode?) {
            synchronized(lock) {
                if (activePlayerRequestId == null) return
                activePlayerRequestId = null
            }
            callbacks?.onPlaybackFailed(failureCode?.wire)
        }

        override fun onStopped() {
            synchronized(lock) {
                if (activePlayerRequestId == null) return
                activePlayerRequestId = null
            }
            callbacks?.onPlaybackStopped()
        }
    }

    override fun open(request: LinkOpenRequest): LinkOpenResult {
        val outcome = router.route(request, clock.millis())
        return when (outcome) {
            is LinkRouteOutcome.Routed -> dispatchRouted(request.requestId, outcome.destination)
            is LinkRouteOutcome.Rejected -> LinkOpenResult.Rejected(outcome.rejection.toCommandRejectionCode())
            is LinkRouteOutcome.RequiresGuestApproval ->
                LinkOpenResult.Rejected(CommandRejectionCode.APPROVAL_REJECTED)
        }
    }

    private fun dispatchRouted(
        requestId: String,
        destination: io.github.davidrotner.masach.remote.links.ApprovedLinkDestination,
    ): LinkOpenResult = when (destination) {
        is ApprovedServiceDestination -> when (val launched = serviceLauncher.launch(destination)) {
            is HandoffLaunchResult.Launched -> {
                if (!launched.handedOff) {
                    LinkOpenResult.Rejected(CommandRejectionCode.HANDOFF_NOT_CONTROLLABLE)
                } else {
                    val disposition = LinkDisposition.SERVICE_APP_HANDOFF
                    callbacks?.onLinkRouted(requestId, disposition)
                    LinkOpenResult.Opened(disposition, handedOff = true)
                }
            }
            is HandoffLaunchResult.Unavailable ->
                LinkOpenResult.Rejected(launched.failureCode.toCommandRejectionCode())
        }
        is ApprovedBrowserDestination -> when (val launched = browserLauncher.launch(destination)) {
            is HandoffLaunchResult.Launched -> {
                if (!launched.handedOff) {
                    LinkOpenResult.Rejected(CommandRejectionCode.HANDOFF_NOT_CONTROLLABLE)
                } else {
                    val disposition = LinkDisposition.EXTERNAL_BROWSER_HANDOFF
                    callbacks?.onLinkRouted(requestId, disposition)
                    LinkOpenResult.Opened(disposition, handedOff = true)
                }
            }
            is HandoffLaunchResult.Unavailable ->
                LinkOpenResult.Rejected(launched.failureCode.toCommandRejectionCode())
        }
        is ApprovedPlayerDestination -> {
            val opened = try {
                mediaPlayer.openForRequest(destination, requestId, mediaListener)
            } catch (_: RuntimeException) {
                GuardedPlayerOpenResult.Failure(
                    LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT,
                    "player port failed",
                )
            }
            when (opened) {
                is GuardedPlayerOpenResult.Opening -> {
                    synchronized(lock) { activePlayerRequestId = requestId }
                    val disposition = LinkDisposition.BUILT_IN_PLAYER_OPENING
                    callbacks?.onLinkRouted(requestId, disposition)
                    LinkOpenResult.Opened(disposition, handedOff = false)
                }
                is GuardedPlayerOpenResult.Failure -> LinkOpenResult.Rejected(
                    opened.failureCode?.toCommandRejectionCode()
                        ?: CommandRejectionCode.ACTION_NOT_SUPPORTED,
                )
            }
        }
    }

    override fun stopPlayback(): StopPlaybackResult {
        val requestId = synchronized(lock) { activePlayerRequestId } ?: return StopPlaybackResult.NotControllable
        val stopped = try {
            mediaPlayer.stopBuiltInPlayer()
        } catch (_: RuntimeException) {
            return StopPlaybackResult.NotControllable
        }
        return when (stopped) {
            is GuardedPlayerStopResult.Stopped -> {
                synchronized(lock) {
                    if (activePlayerRequestId == requestId) activePlayerRequestId = null
                }
                if (stopped.wasBuiltInPlayer) {
                    callbacks?.onPlaybackStopped()
                    StopPlaybackResult.Stopped
                } else {
                    StopPlaybackResult.NotControllable
                }
            }
            is GuardedPlayerStopResult.Failure -> StopPlaybackResult.NotControllable
        }
    }

    /** Local physical Back/lifecycle stop; same truth as remote stopPlayback. */
    fun stopLocalPlayback(): StopPlaybackResult = stopPlayback()

    fun release() {
        val hadPlayer = synchronized(lock) {
            val active = activePlayerRequestId != null
            activePlayerRequestId = null
            active
        }
        runCatching { mediaPlayer.stopBuiltInPlayer() }
        if (hadPlayer) callbacks?.onPlaybackStopped()
    }
}
