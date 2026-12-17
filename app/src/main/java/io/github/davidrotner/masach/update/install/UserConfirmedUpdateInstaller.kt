package io.github.davidrotner.masach.update.install

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * User-confirmed system installer for verified R2a updates (API 28-34).
 *
 * There is deliberately no automatic/silent install entry point. Call
 * [startApprovedInstall] only from the main thread when an explicit local TV
 * approval dialog has just been confirmed and the activity is still resumed
 * and focused. The signed metadata bytes are re-verified with the configured
 * trust anchor and actual installed identity/time/API before opening a session
 * and again immediately before `commit`; permission and local approval
 * validity (single flight, unexpired, not invalidated by foreground loss) are
 * also rechecked before commit. A system confirmation intent always remains.
 *
 * The host must call [invalidateActiveApprovalOnLeaveForeground] from the
 * foreground Activity's `onStop` so a pending local approval cannot commit
 * after the user leaves. Manifest/permission integration is documented in
 * [UpdateInstallIntegration].
 */
class UserConfirmedUpdateInstaller(
    context: Context,
    trustAnchor: UpdateTrustAnchor?,
    privateDownloadsDir: File = downloadsDir(context),
    archiveInspector: ApkArchiveInspector = AndroidApkArchiveInspector(context),
    private val installedInspector: AndroidInstalledAppInspector =
        AndroidInstalledAppInspector(context),
    private val executor: Executor = defaultExecutor(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val appContext: Context = context.applicationContext
    private val privateDownloadsDir: File = privateDownloadsDir
    private val validator = UpdateInstallValidator(
        privateDownloadsDir = privateDownloadsDir,
        trustAnchor = trustAnchor,
        archiveInspector = archiveInspector,
    )
    private val store = UpdateInstallStore(appContext)
    private val approvalGate = InstallApprovalGate()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Performs the complete R2a APK gate without installing anything. Call off
     * the main thread; reads and hashes up to 64 MiB into a private `.apk`
     * staging file. A valid result owns that staging file until
     * [ValidatedApk.close] is called.
     */
    fun validateDownloadedApk(
        apkFile: File,
        signedMetadata: SignedUpdateMetadata,
        deviceApi: Int = Build.VERSION.SDK_INT,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): InstallValidationResult = validator.validate(
        apkFile = apkFile,
        signedMetadata = signedMetadata,
        installed = installedInspector.inspect(),
        deviceApi = deviceApi,
        nowEpochSeconds = nowEpochSeconds,
    )

    /**
     * Starts a user-confirmed install after explicit local foreground TV
     * approval. Returns immediately; validation/session progress and results
     * are delivered through [UpdateInstallResultDispatcher] and
     * [lastOutcome]. Only one unexpired install request may be pending.
     */
    fun startApprovedInstall(
        activity: Activity,
        apkFile: File,
        signedMetadata: SignedUpdateMetadata,
    ): InstallStartOutcome {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return InstallStartOutcome.Rejected(InstallStartRejection.NOT_MAIN_THREAD)
        }
        if (appContext.packageName != UpdateInstallPolicy.PRODUCTION_PACKAGE) {
            return InstallStartOutcome.Rejected(InstallStartRejection.NOT_PRODUCTION_APP)
        }
        if (Build.VERSION.SDK_INT !in
            UpdateInstallPolicy.MIN_SUPPORTED_API..UpdateInstallPolicy.MAX_SUPPORTED_API
        ) {
            return InstallStartOutcome.Rejected(InstallStartRejection.UNSUPPORTED_DEVICE_API)
        }
        if (activity.packageName != appContext.packageName ||
            activity.isFinishing ||
            activity.isDestroyed ||
            activity.window?.decorView?.hasWindowFocus() != true
        ) {
            return InstallStartOutcome.Rejected(InstallStartRejection.NOT_FOREGROUND)
        }
        if (!appContext.packageManager.canRequestPackageInstalls()) {
            return InstallStartOutcome.Rejected(InstallStartRejection.INSTALL_PERMISSION_REQUIRED)
        }

        val nowMs = clockMs()
        store.recoverExpired(nowMs)?.let { approvalGate.invalidateExpiredRequest(it) }
        if (store.activePending(nowMs) != null) {
            return InstallStartOutcome.Rejected(InstallStartRejection.INSTALL_IN_PROGRESS)
        }
        val requestId = UUID.randomUUID().toString()
        val expiresAtMs = nowMs + APPROVAL_TTL_MS
        val token = approvalGate.beginApproval(requestId, nowMs, expiresAtMs)
            ?: return InstallStartOutcome.Rejected(InstallStartRejection.INSTALL_IN_PROGRESS)
        if (!store.beginPending(requestId, nowMs, expiresAtMs)) {
            approvalGate.releaseFailed(token)
            return InstallStartOutcome.Rejected(InstallStartRejection.INSTALL_IN_PROGRESS)
        }
        try {
            executor.execute {
                executeApprovedInstall(token, apkFile, signedMetadata)
            }
        } catch (_: RuntimeException) {
            approvalGate.releaseFailed(token)
            val outcome = UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.SESSION_FAILURE,
            )
            store.completeTerminalIfOwned(requestId, outcome, clockMs())
            dispatchOutcome(outcome)
            return InstallStartOutcome.Rejected(InstallStartRejection.EXECUTOR_UNAVAILABLE)
        }
        return InstallStartOutcome.Started(requestId)
    }

    /**
     * Invalidates the active pre-commit local approval when the foreground
     * host leaves. Clears only the matching pending request; the worker later
     * terminates with [UpdateInstallOutcome.Failed] / [InstallFailure.CANCELLED].
     * Already committed sessions are left for the system callback.
     */
    fun invalidateActiveApprovalOnLeaveForeground() {
        val invalidatedId = approvalGate.invalidateForForegroundLoss() ?: return
        store.clearPendingIfMatches(invalidatedId)
    }

    /** Intent for the foreground UI to guide the user to grant "install unknown apps". */
    fun unknownSourcesSettingsIntent(): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}"),
        )

    /** Last callback outcome persisted in private local state. */
    fun lastOutcome(): UpdateInstallOutcome? = store.readLastOutcome()

    private fun executeApprovedInstall(
        token: InstallApprovalGate.ApprovalToken,
        apkFile: File,
        signedMetadata: SignedUpdateMetadata,
    ) {
        val requestId = token.requestId
        val terminalGuard = WorkerTerminalGuard()
        var validated: ValidatedApk? = null
        var committed = false
        try {
            val startMs = clockMs()
            if (!approvalGate.isValidForWork(token, startMs)) {
                finishWorkerTerminal(
                    terminalGuard,
                    token,
                    UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
                )
                return
            }
            val installed = installedInspector.inspect()
            val validation = validator.validate(
                apkFile = apkFile,
                signedMetadata = signedMetadata,
                installed = installed,
                deviceApi = Build.VERSION.SDK_INT,
                nowEpochSeconds = startMs / 1000L,
            )
            if (validation is InstallValidationResult.Rejected) {
                finishWorkerTerminal(
                    terminalGuard,
                    token,
                    UpdateInstallOutcome.VerificationRejected(requestId, validation.reason),
                )
                return
            }
            validated = (validation as InstallValidationResult.Valid).apk

            if (!approvalGate.isValidForWork(token, clockMs())) {
                finishWorkerTerminal(
                    terminalGuard,
                    token,
                    UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
                )
                return
            }
            if (!appContext.packageManager.canRequestPackageInstalls()) {
                finishWorkerTerminal(
                    terminalGuard,
                    token,
                    UpdateInstallOutcome.Failed(
                        requestId,
                        InstallFailure.PERMISSION_OR_BLOCKED,
                    ),
                )
                return
            }
            val prepareMs = clockMs()
            val prepared = store.updatePendingForCommit(
                requestId = requestId,
                expectedVersionCode = validated.apkVersionCode,
                expectedVersionName = validated.apkVersionName,
                previousVersionCode = validated.installedVersionCode,
                nowMs = prepareMs,
            )
            if (!prepared || store.statusPending(prepareMs)?.requestId != requestId) {
                finishWorkerTerminal(
                    terminalGuard,
                    token,
                    UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
                )
                return
            }

            when (val result = commitSession(token, validated)) {
                is CommitSessionResult.Committed -> committed = true
                is CommitSessionResult.Terminal -> finishWorkerTerminal(
                    terminalGuard,
                    token,
                    result.outcome,
                )
            }
        } catch (_: SecurityException) {
            finishWorkerTerminal(
                terminalGuard,
                token,
                UpdateInstallOutcome.Failed(requestId, InstallFailure.PERMISSION_OR_BLOCKED),
            )
        } catch (_: IOException) {
            finishWorkerTerminal(
                terminalGuard,
                token,
                UpdateInstallOutcome.Failed(requestId, InstallFailure.SESSION_FAILURE),
            )
        } catch (_: RuntimeException) {
            finishWorkerTerminal(
                terminalGuard,
                token,
                UpdateInstallOutcome.Failed(requestId, InstallFailure.SESSION_FAILURE),
            )
        } catch (_: Exception) {
            finishWorkerTerminal(
                terminalGuard,
                token,
                UpdateInstallOutcome.Failed(requestId, InstallFailure.SESSION_FAILURE),
            )
        } finally {
            if (!committed) {
                approvalGate.releaseFailed(token)
            }
            try {
                validated?.close()
            } catch (_: Exception) {
                // Best effort staging cleanup; no completed artifact is exposed.
            }
        }
    }

    private fun finishWorkerTerminal(
        terminalGuard: WorkerTerminalGuard,
        token: InstallApprovalGate.ApprovalToken,
        outcome: UpdateInstallOutcome,
    ) {
        if (!terminalGuard.claim()) return
        approvalGate.releaseFailed(token)
        store.completeTerminalIfOwned(outcome.requestId, outcome, clockMs())
        dispatchOutcome(outcome)
    }

    private fun dispatchOutcome(outcome: UpdateInstallOutcome) {
        mainHandler.post {
            UpdateInstallResultDispatcher.dispatch(outcome)
        }
    }

    private fun commitSession(
        token: InstallApprovalGate.ApprovalToken,
        validated: ValidatedApk,
    ): CommitSessionResult {
        val requestId = token.requestId
        val packageInstaller = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL,
        ).apply {
            setSize(validated.fileSizeBytes)
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            setAppPackageName(validated.metadata.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }

        val sessionId = packageInstaller.createSession(params)
        val session = try {
            packageInstaller.openSession(sessionId)
        } catch (e: Exception) {
            runCatching { packageInstaller.abandonSession(sessionId) }
            throw e
        }
        var commitAttempted = false
        try {
            var totalBytes = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            session.openWrite("base.apk", 0L, validated.fileSizeBytes).use { output ->
                FileInputStream(validated.stagingApkFile).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        totalBytes += count.toLong()
                        if (totalBytes > UpdateInstallPolicy.MAX_APK_BYTES ||
                            totalBytes > validated.fileSizeBytes
                        ) {
                            throw IOException("APK exceeds validated size")
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
                session.fsync(output)
            }
            if (totalBytes != validated.fileSizeBytes) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.VerificationRejected(
                        requestId,
                        InstallRejection.APK_SIZE_MISMATCH,
                    ),
                )
            }
            val copiedSha256 = digest.digest().toLowerHex()
            if (copiedSha256 != validated.fileSha256 ||
                copiedSha256 != validated.metadata.sha256
            ) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.VerificationRejected(
                        requestId,
                        InstallRejection.APK_SHA256_MISMATCH,
                    ),
                )
            }

            // Immediately before commit: re-read actual identity/time/API and
            // re-verify the exact signed bytes against the configured anchor.
            val freshInstalled = installedInspector.inspect()
            val nowMs = clockMs()
            val metadataCheck = validator.verifySignedMetadata(
                signedMetadata = validated.signedMetadata,
                installed = freshInstalled,
                deviceApi = Build.VERSION.SDK_INT,
                nowEpochSeconds = nowMs / 1000L,
            )
            if (metadataCheck is SignedMetadataCheck.Rejected) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.VerificationRejected(requestId, metadataCheck.reason),
                )
            }
            val freshMetadata = (metadataCheck as SignedMetadataCheck.Verified).metadata
            if (freshMetadata != validated.metadata ||
                freshMetadata.versionCode.toLong() <= freshInstalled.versionCode
            ) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.VerificationRejected(
                        requestId,
                        if (freshMetadata != validated.metadata) {
                            InstallRejection.INVALID_METADATA
                        } else {
                            InstallRejection.VERSION_NOT_NEWER
                        },
                    ),
                )
            }
            if (!appContext.packageManager.canRequestPackageInstalls()) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.Failed(
                        requestId,
                        InstallFailure.PERMISSION_OR_BLOCKED,
                    ),
                )
            }
            val pending = store.statusPending(nowMs)
            if (pending == null ||
                pending.requestId != requestId ||
                pending.expectedVersionCode != validated.apkVersionCode ||
                pending.expectedVersionName != validated.apkVersionName ||
                pending.previousVersionCode != validated.installedVersionCode
            ) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
                )
            }
            if (!approvalGate.tryBeginCommit(token, nowMs)) {
                return CommitSessionResult.Terminal(
                    UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
                )
            }

            val statusIntent = Intent(appContext, UpdateInstallResultReceiver::class.java).apply {
                action = UpdateInstallResultReceiver.ACTION_INSTALL_STATUS
                putExtra(UpdateInstallResultReceiver.EXTRA_REQUEST_ID, requestId)
                putExtra(
                    UpdateInstallResultReceiver.EXTRA_EXPECTED_VERSION_CODE,
                    validated.apkVersionCode,
                )
                putExtra(
                    UpdateInstallResultReceiver.EXTRA_EXPECTED_VERSION_NAME,
                    validated.apkVersionName,
                )
                putExtra(
                    UpdateInstallResultReceiver.EXTRA_PREVIOUS_VERSION_CODE,
                    validated.installedVersionCode,
                )
            }
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val statusReceiver = PendingIntent.getBroadcast(
                appContext,
                requestId.hashCode(),
                statusIntent,
                pendingFlags,
            )
            session.commit(statusReceiver.intentSender)
            commitAttempted = true
            approvalGate.markCommitted(token)
            return CommitSessionResult.Committed
        } finally {
            if (!commitAttempted) {
                runCatching { session.abandon() }
            }
            runCatching { session.close() }
        }
    }

    private sealed class CommitSessionResult {
        object Committed : CommitSessionResult()
        data class Terminal(val outcome: UpdateInstallOutcome) : CommitSessionResult()
    }

    companion object {
        /** Local approval remains valid for at most ten minutes. */
        const val APPROVAL_TTL_MS = 10 * 60 * 1000L

        /** Private non-backed-up directory for downloaded update APKs. */
        @JvmStatic
        fun downloadsDir(context: Context): File =
            UpdateInstallPolicy.defaultDownloadsDir(context.applicationContext.noBackupFilesDir)

        /** Exact path helper for the downloader's private APK file. */
        @JvmStatic
        fun downloadedApkFile(context: Context, versionName: String): File {
            require(STABLE_VERSION_NAME_REGEX.matches(versionName)) {
                "Invalid update versionName"
            }
            return File(downloadsDir(context), UpdateInstallPolicy.apkFileName(versionName))
        }

        @JvmStatic
        fun addResultListener(listener: UpdateInstallResultListener) {
            UpdateInstallResultDispatcher.addListener(listener)
        }

        @JvmStatic
        fun removeResultListener(listener: UpdateInstallResultListener) {
            UpdateInstallResultDispatcher.removeListener(listener)
        }

        private val STABLE_VERSION_NAME_REGEX =
            Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})$")

        private fun defaultExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "masach-update-install").apply { isDaemon = true }
            }
    }
}

/**
 * Required integration contract. This module intentionally does not edit the
 * app manifest; wire these items in the Android integration task.
 *
 * Manifest additions:
 * ```
 * <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES"/>
 * ```
 * and inside `<application>`:
 * ```
 * <receiver
 *     android:name="io.github.davidrotner.masach.update.install.UpdateInstallResultReceiver"
 *     android:exported="false"/>
 * ```
 * The downloader also needs `android.permission.INTERNET` for GitHub HTTPS
 * downloads/checks; this install module itself performs no network I/O.
 * Never request signature `INSTALL_PACKAGES`, root, ADB or a silent install
 * path. On API 28-34 the user must grant "install unknown apps"
 * (`PackageManager.canRequestPackageInstalls()`); if denied, show the manual
 * guide and launch [UserConfirmedUpdateInstaller.unknownSourcesSettingsIntent]
 * only from a foreground TV screen.
 *
 * UI/caller contract:
 * - Keep the exact `SignedUpdateMetadata` bytes and signature returned by
 *   `UpdateDownloadClient.checkForUpdate` (never reconstruct or persist only
 *   `VerifiedUpdateMetadata`). Display version/size/expiry only from verified
 *   results.
 * - Download the exact APK to
 *   [UserConfirmedUpdateInstaller.downloadsDir] under the canonical
 *   `Masach-<versionName>.apk` basename. Pass a mandatory archive verifier to
 *   `UpdateDownloadClient.downloadApk`; there is no accepting default.
 * - Construct one [UserConfirmedUpdateInstaller] with the configured
 *   [UpdateTrustAnchor] (never null/default in production) and keep it for the
 *   Activity lifetime.
 * - Show an explicit local TV approval modal. Only after the user presses
 *   approve on the foreground focused Activity, call
 *   [UserConfirmedUpdateInstaller.startApprovedInstall] on the main thread
 *   with the canonical APK file and `SignedUpdateMetadata`.
 * - Call [UserConfirmedUpdateInstaller.invalidateActiveApprovalOnLeaveForeground]
 *   from `Activity.onStop` so leaving the foreground cancels any pending
 *   pre-commit approval (expired/uncommitted requests cannot commit).
 * - Do not start another install while one is pending; the installer rejects
 *   a second flight and recovers expired pending requests.
 * - Register [UserConfirmedUpdateInstaller.addResultListener] while the UI is
 *   visible and remove it in `onStop`. Also check `lastOutcome()` on resume.
 * - Show installed success only for [UpdateInstallOutcome.InstalledVerified];
 *   never treat commit, [UpdateInstallOutcome.UserActionPending], or a failed
 *   status as success. Cancellation and permission denial are
 *   [UpdateInstallOutcome.Failed] outcomes.
 * - The result receiver is non-exported, offloads work and receives explicit
 *   PendingIntent callbacks; on pending user action it launches the system
 *   installer confirmation intent. No automatic or background install path
 *   exists.
 */
object UpdateInstallIntegration
