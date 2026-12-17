package io.github.davidrotner.masach

import android.app.Application
import io.github.davidrotner.masach.ui.remotehome.AndroidRemoteRuntime
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import io.github.davidrotner.masach.update.runtime.UpdateRuntimeBootstrap

/**
 * Process-wide application entry point.
 *
 * [updateEngine] is the single application-scoped update coordinator shared by
 * About -> Updates, background scheduling and any future authorized 2.0
 * owner-phone bridge. Construction/inspection is kept off the main thread by
 * the coordinator; Home remains fully usable offline and with no trust anchor.
 */
class MasachApplication : Application() {
    @Volatile
    private var initializedEngine: UpdateCoordinator? = null

    /**
     * Application-scoped update engine for UI binding after [onCreate].
     *
     * There is no remote install surface here. Local installation still
     * requires the foreground TV Activity approval flow.
     */
    val updateEngine: UpdateCoordinator
        get() = initializedEngine ?: error("Update engine not initialized")

    /**
     * Process-wide 2.0 TV session runtime. It owns pairing/WSS lifecycle and
     * stays idle while unpaired or while no Activity is started.
     */
    internal lateinit var remoteRuntime: AndroidRemoteRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        io.github.davidrotner.masach.remote.pairing.HubLanRoute.install(this)
        val coordinator = UpdateRuntimeBootstrap.start(this)
        initializedEngine = coordinator
        remoteRuntime = AndroidRemoteRuntime(this, coordinator)
    }
}
