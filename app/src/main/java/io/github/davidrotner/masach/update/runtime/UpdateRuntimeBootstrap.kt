package io.github.davidrotner.masach.update.runtime

import android.app.Application
import io.github.davidrotner.masach.update.engine.AndroidUpdateEngine
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import io.github.davidrotner.masach.update.scheduling.UpdateJobScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Application startup wiring for R2a updates.
 *
 * - Creates the process-wide coordinator once via [AndroidUpdateEngine] with
 *   the dedicated packaged trust anchor (or null -> fail closed, no network).
 * - Installs the background adapter used by [android.app.job.JobService].
 * - Starts consent-respecting update notifications on a daemon background
 *   scope; no notification permission is requested here and no install action
 *   exists.
 * - Reconciles the single daily JobScheduler job from the persisted scheduling
 *   mode; the default is manual, which cancels any stale job and performs no
 *   network work.
 *
 * Optional notification/reconcile failures are contained so the launcher Home
 * stays functional offline; the engine creation itself is minimal and its
 * inspection/hash/initialization runs on the coordinator's background executor.
 */
object UpdateRuntimeBootstrap {
    fun start(application: Application): UpdateCoordinator {
        val appContext = application.applicationContext
        val trustAnchor = UpdateRuntimeTrustAnchor.load(appContext)
        val coordinator = AndroidUpdateEngine.installBackgroundRuntime(appContext, trustAnchor)

        runCatching {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            UpdateRuntimeNotifier(
                events = coordinator.events,
                state = coordinator.state,
                sink = AndroidUpdateNotificationSink(appContext),
                notificationsAllowed = { UpdateNotificationConsent.canPost(appContext) },
            ).start(scope)
        }

        runCatching {
            UpdateJobScheduler(appContext).reconcile()
        }

        return coordinator
    }
}
