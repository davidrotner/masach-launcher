package io.github.davidrotner.masach.update.install

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Non-exported receiver for PackageInstaller status callbacks. Declare it in
 * AndroidManifest as documented in [UpdateInstallIntegration].
 *
 * Receiver work is offloaded with `goAsync`; archive/package inspection and
 * state transitions run on a worker thread. It launches the system
 * confirmation intent on the main thread for STATUS_PENDING_USER_ACTION,
 * ignores stale/expired callbacks whose request id no longer matches private
 * state, clears only the matching request, and delivers each terminal outcome
 * once after re-reading the installed production app and verifying the
 * expected, strictly higher version code.
 */
class UpdateInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_STATUS) return
        val appContext = context.applicationContext
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val statusCode = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val confirmationIntent = extractConfirmationIntent(intent)
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        val finish = {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult.finish() }
            }
        }
        val work = Runnable {
            processCallback(
                appContext = appContext,
                requestId = requestId,
                statusCode = statusCode,
                confirmationIntent = confirmationIntent,
                finish = finish,
            )
        }
        try {
            receiverExecutor.execute(work)
        } catch (_: RuntimeException) {
            // Executor rejection must still terminate this broadcast safely.
            work.run()
        }
    }

    private fun processCallback(
        appContext: Context,
        requestId: String,
        statusCode: Int,
        confirmationIntent: Intent?,
        finish: () -> Unit,
    ) {
        var openedStore: UpdateInstallStore? = null
        val nowMs = System.currentTimeMillis()
        try {
            val store = UpdateInstallStore(appContext)
            openedStore = store
            store.recoverExpired(nowMs)
            val pending = store.statusPending(nowMs)
            if (pending == null || pending.requestId != requestId) {
                finish()
                return
            }
            val expectedVersionCode = pending.expectedVersionCode ?: run {
                finish()
                return
            }
            val expectedVersionName = pending.expectedVersionName ?: run {
                finish()
                return
            }
            val previousVersionCode = pending.previousVersionCode ?: run {
                finish()
                return
            }

            val status = InstallStatusMapper.fromCode(statusCode)
            if (status == SystemInstallStatus.PENDING_USER_ACTION) {
                val pendingOutcome = InstallOutcomeEvaluator.forPendingUserAction(
                    requestId = requestId,
                    confirmationIntentPresent = confirmationIntent != null,
                )
                if (pendingOutcome is UpdateInstallOutcome.UserActionPending &&
                    confirmationIntent != null
                ) {
                    val posted = mainHandler.post {
                        try {
                            val launchIntent = Intent(confirmationIntent).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            try {
                                appContext.startActivity(launchIntent)
                                val saved = store.saveNonTerminalOutcomeIfCurrent(
                                    requestId = requestId,
                                    outcome = pendingOutcome,
                                    nowMs = System.currentTimeMillis(),
                                )
                                if (saved) {
                                    UpdateInstallResultDispatcher.dispatch(pendingOutcome)
                                }
                            } catch (_: RuntimeException) {
                                val failed = UpdateInstallOutcome.Failed(
                                    requestId,
                                    InstallFailure.MISSING_USER_ACTION_INTENT,
                                )
                                if (store.completeTerminalIfOwned(
                                        requestId,
                                        failed,
                                        System.currentTimeMillis(),
                                    )
                                ) {
                                    UpdateInstallResultDispatcher.dispatch(failed)
                                }
                            }
                        } finally {
                            finish()
                        }
                    }
                    if (!posted) finish()
                } else {
                    val terminal = pendingOutcome as UpdateInstallOutcome.Failed
                    deliverTerminal(store, requestId, terminal, finish)
                }
                return
            }

            val observed = if (status == SystemInstallStatus.SUCCESS) {
                try {
                    AndroidInstalledAppInspector(appContext).inspect()
                } catch (_: Exception) {
                    InstalledAppIdentity(
                        packageName = UpdateInstallPolicy.PRODUCTION_PACKAGE,
                        versionCode = 0L,
                        versionName = null,
                        signerCertificatesSha256 = emptyList(),
                        hasMultipleSigners = false,
                        malformed = true,
                    )
                }
            } else {
                null
            }
            val outcome = InstallOutcomeEvaluator.forStatus(
                requestId = requestId,
                status = status,
                expectedVersionCode = expectedVersionCode,
                expectedVersionName = expectedVersionName,
                previousVersionCode = previousVersionCode,
                observed = observed,
            )
            deliverTerminal(store, requestId, outcome, finish)
        } catch (_: Exception) {
            val failure = UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.SESSION_FAILURE,
            )
            try {
                if (openedStore?.completeTerminalIfOwned(
                        requestId,
                        failure,
                        System.currentTimeMillis(),
                    ) == true
                ) {
                    postDispatchThenFinish(failure, finish)
                    return
                }
            } catch (_: Exception) {
                // Fall through to finish; never crash the receiver.
            }
            finish()
        }
    }

    private fun deliverTerminal(
        store: UpdateInstallStore,
        requestId: String,
        outcome: UpdateInstallOutcome,
        finish: () -> Unit,
    ) {
        val owned = try {
            store.completeTerminalIfOwned(requestId, outcome, System.currentTimeMillis())
        } catch (_: Exception) {
            false
        }
        if (owned) {
            postDispatchThenFinish(outcome, finish)
        } else {
            finish()
        }
    }

    private fun postDispatchThenFinish(
        outcome: UpdateInstallOutcome,
        finish: () -> Unit,
    ) {
        val posted = mainHandler.post {
            try {
                UpdateInstallResultDispatcher.dispatch(outcome)
            } finally {
                finish()
            }
        }
        if (!posted) finish()
    }

    private fun extractConfirmationIntent(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS =
            "io.github.davidrotner.masach.update.install.INSTALL_STATUS"
        const val EXTRA_REQUEST_ID =
            "io.github.davidrotner.masach.update.install.extra.REQUEST_ID"
        const val EXTRA_EXPECTED_VERSION_CODE =
            "io.github.davidrotner.masach.update.install.extra.EXPECTED_VERSION_CODE"
        const val EXTRA_EXPECTED_VERSION_NAME =
            "io.github.davidrotner.masach.update.install.extra.EXPECTED_VERSION_NAME"
        const val EXTRA_PREVIOUS_VERSION_CODE =
            "io.github.davidrotner.masach.update.install.extra.PREVIOUS_VERSION_CODE"

        private val receiverExecutor: Executor by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "masach-update-install-receiver").apply { isDaemon = true }
            }
        }
        private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    }
}
