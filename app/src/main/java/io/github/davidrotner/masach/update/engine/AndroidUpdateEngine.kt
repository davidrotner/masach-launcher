package io.github.davidrotner.masach.update.engine

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Looper
import io.github.davidrotner.masach.update.download.InstalledUpdateIdentity
import io.github.davidrotner.masach.update.download.UrlConnectionUpdateTransport
import io.github.davidrotner.masach.update.install.AndroidApkArchiveInspector
import io.github.davidrotner.masach.update.install.AndroidInstalledAppInspector
import io.github.davidrotner.masach.update.install.InstallStartOutcome
import io.github.davidrotner.masach.update.install.InstallStartRejection
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy
import io.github.davidrotner.masach.update.install.UpdateInstallResultDispatcher
import io.github.davidrotner.masach.update.install.UpdateInstallResultListener
import io.github.davidrotner.masach.update.install.UserConfirmedUpdateInstaller
import io.github.davidrotner.masach.update.scheduling.UpdateJobScheduler
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Android application-scoped factory for [UpdateCoordinator].
 *
 * Wiring contract for the later Android/UI/scheduler task:
 * - Call [getInstance] at application startup with the injected production
 *   [UpdateTrustAnchor]. Passing null is allowed and fails closed (no network
 *   checks, no downloads, no installs); this module embeds no production key.
 * - UI (About -> Updates), notification handling and the periodic scheduler call
 *   [getInstance] and use the SAME coordinator/state/events so TV and a future
 *   restricted owner-phone bridge cannot run duplicate checks/downloads.
 * - Download directory is [downloadsDir]: `noBackupFilesDir/update-downloads`.
 * - Register the existing `UpdateInstallResultReceiver` in the manifest and
 *   `INTERNET`/`REQUEST_INSTALL_PACKAGES` permissions (not done here).
 * - For local installation, after the user presses the explicit approve button
 *   on the foreground focused TV Activity, call
 *   `coordinator.approveLocalInstall(AndroidUpdateEngine.localInstallApproval(activity))`.
 *   Call [onForegroundLost] from the Activity's `onStop` so pending local
 *   approval is invalidated. Never call these from a remote/background path.
 * - The 2.0 owner phone may call `checkNow(OWNER_PHONE)`,
 *   `downloadUpdate(OWNER_PHONE)` and `setMode(mode, OWNER_PHONE)` only after
 *   hub/contracts authorization; there is no remote install API.
 */
object AndroidUpdateEngine {
    private val lock = Any()

    @Volatile
    private var instance: UpdateCoordinator? = null

    @Volatile
    private var registeredListener: UpdateInstallResultListener? = null

    @Volatile
    private var activeInstaller: UserConfirmedUpdateInstaller? = null

    @JvmStatic
    fun getInstance(
        context: Context,
        trustAnchor: UpdateTrustAnchor?,
    ): UpdateCoordinator {
        instance?.let { return it }
        synchronized(lock) {
            instance?.let { return it }
            val appContext = context.applicationContext
            val downloadsDir = downloadsDir(appContext)
            val archiveInspector = AndroidApkArchiveInspector(appContext)
            val installedInspector = AndroidInstalledAppInspector(appContext)
            val installer = UserConfirmedUpdateInstaller(
                context = appContext,
                trustAnchor = trustAnchor,
                privateDownloadsDir = downloadsDir,
                archiveInspector = archiveInspector,
                installedInspector = installedInspector,
            )
            val installedProvider = {
                val identity = installedInspector.inspect()
                val updateIdentity = buildUpdateIdentity(appContext, identity)
                ObservedInstalledApp(identity, updateIdentity)
            }
            val coordinator = UpdateCoordinator(
                trustAnchor = trustAnchor,
                privateDownloadsDir = downloadsDir,
                installedProvider = installedProvider,
                archiveInspector = archiveInspector,
                store = SharedPreferencesUpdateStateStore(appContext),
                installGateway = UpdateInstallGateway { approval, validatedApkFile, signedMetadata ->
                    val activity = approval.platformToken as? Activity
                        ?: return@UpdateInstallGateway InstallStartOutcome.Rejected(
                            InstallStartRejection.NOT_FOREGROUND,
                        )
                    installer.startApprovedInstall(
                        activity = activity,
                        apkFile = validatedApkFile,
                        signedMetadata = signedMetadata,
                    )
                },
                transport = UrlConnectionUpdateTransport(),
                deviceApi = Build.VERSION.SDK_INT,
                lastInstallOutcomeProvider = { installer.lastOutcome() },
            )
            val listener = UpdateInstallResultListener { outcome ->
                coordinator.onInstallOutcome(outcome)
            }
            UpdateInstallResultDispatcher.addListener(listener)
            registeredListener = listener
            activeInstaller = installer
            instance = coordinator
            return coordinator
        }
    }

    /**
     * Private no-backup download directory shared by the download client,
     * validator, installer and engine cleanup. Never points outside app sandbox.
     */
    @JvmStatic
    fun downloadsDir(context: Context): File =
        UserConfirmedUpdateInstaller.downloadsDir(context.applicationContext)

    /**
     * Application startup helper: gets the application-scoped coordinator and
     * installs its scheduler adapter into [UpdateBackgroundRuntime]. Call once
     * from Application.onCreate with the injected trust anchor (nullable).
     */
    @JvmStatic
    fun installBackgroundRuntime(
        context: Context,
        trustAnchor: UpdateTrustAnchor?,
    ): UpdateCoordinator {
        val coordinator = getInstance(context, trustAnchor)
        UpdateBackgroundEngineIntegration.install(coordinator)
        return coordinator
    }

    /**
     * Persists the engine mode then synchronizes the separate scheduling mode
     * store/JobScheduler (manual cancels the periodic job; automatic modes
     * ensure one daily connected job). UI/remote mode changes should call this
     * Android helper or perform both writes in this order.
     */
    @JvmStatic
    fun applyModeAndSchedule(
        context: Context,
        mode: UpdateMode,
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult {
        val coordinator = getInstance(context, null)
        val result = coordinator.setMode(mode, origin)
        if (result is UpdateCommandResult.Accepted) {
            UpdateJobScheduler(context.applicationContext).applyMode(mode.toBackgroundMode())
        }
        return result
    }

    /**
     * Host Activity `onStop` hook: invalidates any pending pre-commit local
     * approval in the existing UserConfirmedUpdateInstaller.
     */
    @JvmStatic
    fun onForegroundLost() {
        activeInstaller?.invalidateActiveApprovalOnLeaveForeground()
    }

    /**
     * Creates the foreground local approval proof for a TV Activity. Call only
     * immediately after explicit local user confirmation. The proof is checked
     * again synchronously by [UpdateCoordinator.approveLocalInstall] and by
     * [UserConfirmedUpdateInstaller.startApprovedInstall].
     */
    @JvmStatic
    fun localInstallApproval(activity: Activity): LocalInstallApproval {
        return LocalInstallApproval(
            proof = LocalForegroundApprovalProof {
                Looper.myLooper() == Looper.getMainLooper() &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    activity.packageName == activity.applicationContext.packageName &&
                    activity.packageName == UpdateInstallPolicy.PRODUCTION_PACKAGE &&
                    activity.window?.decorView?.hasWindowFocus() == true
            },
            platformToken = activity,
            explicitUserConfirmation = true,
        )
    }

    private fun buildUpdateIdentity(
        context: Context,
        identity: io.github.davidrotner.masach.update.install.InstalledAppIdentity,
    ): InstalledUpdateIdentity? {
        if (identity.malformed ||
            identity.packageName != UpdateInstallPolicy.PRODUCTION_PACKAGE ||
            identity.versionCode !in 1L..UpdateInstallPolicy.MAX_VERSION_CODE.toLong()
        ) {
            return null
        }
        val versionName = identity.versionName?.takeIf { it.isNotEmpty() } ?: return null
        val sha256 = installedArtifactSha256(context) ?: return null
        return try {
            InstalledUpdateIdentity(
                versionCode = identity.versionCode.toInt(),
                versionName = versionName,
                artifactSha256 = sha256,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * SHA-256 of the actual installed production APK. Returns null on any read
     * or size failure so update checks/downloads fail closed.
     */
    private fun installedArtifactSha256(context: Context): String? {
        return try {
            val appInfo = context.applicationContext.packageManager
                .getApplicationInfo(UpdateInstallPolicy.PRODUCTION_PACKAGE, 0)
            val source = File(appInfo.sourceDir)
            if (!source.isFile) return null
            val size = source.length()
            if (size <= 0L || size > UpdateInstallPolicy.MAX_APK_BYTES) return null
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(source).use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count.toLong()
                    if (total > UpdateInstallPolicy.MAX_APK_BYTES) return null
                    digest.update(buffer, 0, count)
                }
            }
            val bytes = digest.digest()
            val chars = CharArray(bytes.size * 2)
            val hex = "0123456789abcdef"
            for (index in bytes.indices) {
                val value = bytes[index].toInt() and 0xFF
                chars[index * 2] = hex[value ushr 4]
                chars[index * 2 + 1] = hex[value and 0x0F]
            }
            String(chars)
        } catch (_: Exception) {
            null
        }
    }
}
