package io.github.davidrotner.masach.ui.updates

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.davidrotner.masach.MasachApplication
import io.github.davidrotner.masach.update.engine.AndroidUpdateEngine
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Small injectable process-level provider that connects the UI to the single
 * application-scoped update engine. UI code must never construct a
 * `AndroidUpdateEngine` instance with a null anchor because the engine caches
 * the first anchor forever. Until the future `Application.onCreate` installs
 * a provider, [UpdatesProcessRegistry] serves a truthful unavailable fallback
 * (no update data, no enabled actions, all commands rejected as
 * RUNTIME_UNAVAILABLE, while permission state is still read live).
 *
 * Exact subsequent Application integration hook:
 * - The current `MasachApplication.onCreate` already starts
 *   `UpdateRuntimeBootstrap.start(this)` and exposes `updateEngine`. The UI
 *   registry binds that coordinator automatically when `context.applicationContext`
 *   is `MasachApplication` and `updateEngine` is initialized.
 * - For an explicit application-owned provider (or another Application class)
 *   call the hook below from `Application.onCreate` after starting the runtime:
 *
 * ```kotlin
 * // Application.onCreate
 * installAndroidUpdatesProcessProvider(
 *     context = applicationContext,
 *     trustAnchor = injectedProductionTrustAnchor, // null fails closed
 * )
 * ```
 *
 * That helper calls the current `AndroidUpdateEngine.installBackgroundRuntime`
 * API once with the injected anchor and installs
 * [AndroidUpdatesProcessProvider]. The Activity should also forward
 * `onStop` to `UpdatesProcessRegistry.onForegroundLost()` as a process-wide
 * safety net; while the Updates screen is mounted its own lifecycle observer
 * already invalidates the local confirmation and calls the same API.
 */
internal interface UpdatesProcessProvider {
    /** Binds a fresh screen session to the focused foreground Activity. */
    fun bind(activity: Activity): UpdatesProcessBinding

    /** Process-wide foreground-loss notification for the engine installer. */
    fun onForegroundLost()
}

/**
 * Session returned for one foreground Activity. [onLeaveForeground] must
 * invalidate any armed local confirmation and engine approval; it is called on
 * pause/stop and when the Updates screen is disposed/closed.
 */
internal data class UpdatesProcessBinding(
    val port: UpdatesEnginePort,
    val onLeaveForeground: () -> Unit = {},
)

internal object UpdatesProcessRegistry {
    @Volatile
    private var provider: UpdatesProcessProvider? = null

    @Volatile
    private var localApprovalObserver: ((Boolean) -> Unit)? = null

    @Synchronized
    fun install(provider: UpdatesProcessProvider) {
        this.provider = provider
    }

    /** Installs the process-wide local install confirmation observer used by remote command gating. */
    @Synchronized
    fun installLocalApprovalObserver(observer: (Boolean) -> Unit) {
        localApprovalObserver = observer
    }

    internal fun notifyLocalApprovalModal(visible: Boolean) {
        runCatching { localApprovalObserver?.invoke(visible) }
    }

    /** Test isolation only; production installs once from Application startup. */
    @Synchronized
    internal fun clearForTests() {
        provider = null
        localApprovalObserver = null
    }

    internal fun isInstalled(): Boolean = provider != null

    fun bind(context: Context, activity: Activity?): UpdatesProcessBinding {
        val active = provider ?: applicationProvider(context)
        if (active != null && activity != null) {
            try {
                return active.bind(activity)
            } catch (_: RuntimeException) {
                // Fall through to the truthful unavailable port below.
            }
        }
        return unavailableUpdatesBinding { AndroidUpdatesPermissions.read(context) }
    }

    private fun applicationProvider(context: Context): UpdatesProcessProvider? {
        val app = context.applicationContext as? MasachApplication ?: return null
        return runCatching {
            AndroidUpdatesProcessProvider(app.updateEngine)
        }.getOrNull()
    }

    fun onForegroundLost() {
        runCatching { provider?.onForegroundLost() }
    }
}

/**
 * Failsafe presentation port used when no process provider is installed or
 * binding fails. It never leaks or invents update data, never emits Accepted
 * for any command, and still re-reads real Android permissions on refresh.
 */
internal class UnavailableUpdatesPort(
    private val permissions: () -> UpdatesPermissions,
) : UpdatesEnginePort {
    private val state = MutableStateFlow(snapshot())

    override val snapshots: Flow<UpdatesSnapshot> = state
    override fun currentSnapshot(): UpdatesSnapshot = state.value

    override fun refresh() {
        state.value = snapshot()
    }

    override fun dispatch(command: UpdatesPortCommand): UpdatesCommandOutcome =
        UpdatesCommandOutcome.Rejected(UpdatesRejection.RUNTIME_UNAVAILABLE)

    private fun snapshot(): UpdatesSnapshot = UpdatesSnapshot(
        initialized = true,
        runtimeAvailable = false,
        trustAnchorConfigured = false,
        checkStatus = UpdatesCheckStatus.NEEDS_CHECK,
        permissions = permissions(),
    )
}

/** Pure fallback binding factory used by [UpdatesProcessRegistry] and tests. */
internal fun unavailableUpdatesBinding(permissions: () -> UpdatesPermissions): UpdatesProcessBinding =
    UpdatesProcessBinding(
        port = UnavailableUpdatesPort(permissions),
        onLeaveForeground = {},
    )

/**
 * Production provider built over the already initialized application-scoped
 * coordinator. Every screen session constructs a fresh presentation adapter
 * bound to the foreground Activity so permission state and the explicit local
 * approval proof cannot leak across Activities.
 */
internal class AndroidUpdatesProcessProvider(
    private val coordinator: UpdateCoordinator,
) : UpdatesProcessProvider {
    override fun bind(activity: Activity): UpdatesProcessBinding {
        val adapter = UpdatesPresentationAdapter(
            backend = CoordinatorUpdatesBackend(coordinator),
            permissions = { AndroidUpdatesPermissions.read(activity) },
            localInstallApproval = { AndroidUpdateEngine.localInstallApproval(activity) },
            applyScheduleMode = { mode -> bindUpdatesSchedulerMode(activity, mode) },
        )
        return UpdatesProcessBinding(
            port = adapter,
            onLeaveForeground = {
                adapter.invalidateLocalInstallConfirmation()
                AndroidUpdateEngine.onForegroundLost()
            },
        )
    }

    override fun onForegroundLost() {
        AndroidUpdateEngine.onForegroundLost()
    }
}

/**
 * Exact runtime hook for the future Application integration (not wired in this
 * task because Application/Gradle/manifest are out of scope). Uses the current
 * AndroidUpdateEngine API and installs the process provider atomically.
 */
internal fun installAndroidUpdatesProcessProvider(
    context: Context,
    trustAnchor: UpdateTrustAnchor?,
): UpdateCoordinator {
    val coordinator = AndroidUpdateEngine.installBackgroundRuntime(context, trustAnchor)
    UpdatesProcessRegistry.install(AndroidUpdatesProcessProvider(coordinator))
    return coordinator
}

/**
 * Host composable mounted under Home's About overlay. It resolves the current
 * process provider (or the truthful unavailable fallback) and delegates the
 * screen lifecycle, permission effects and local approval invalidation to
 * [UpdatesScreen].
 */
@Composable
internal fun UpdatesProcessHostScreen(
    onClose: () -> Unit,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val activity = remember(context) { AndroidUpdatesHostEffects.findActivity(context) }
    val binding = remember(context, activity) {
        UpdatesProcessRegistry.bind(context, activity)
    }
    UpdatesScreen(
        port = binding.port,
        onClose = onClose,
        modifier = modifier,
        onForegroundLost = { binding.onLeaveForeground() },
    )
}
