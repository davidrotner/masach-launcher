package io.github.davidrotner.masach.update.install

import java.util.concurrent.CopyOnWriteArrayList

/** Android PackageInstaller status codes mapped to a JVM-testable enum. */
enum class SystemInstallStatus {
    SUCCESS,
    FAILURE,
    BLOCKED,
    ABORTED,
    INVALID,
    CONFLICT,
    STORAGE,
    INCOMPATIBLE,
    TIMEOUT,
    PENDING_USER_ACTION,
    UNKNOWN,
}

/** Pure mapping of PackageInstaller.EXTRA_STATUS integer values on API 28-34. */
object InstallStatusMapper {
    fun fromCode(code: Int): SystemInstallStatus = when (code) {
        0 -> SystemInstallStatus.SUCCESS
        1 -> SystemInstallStatus.FAILURE
        2 -> SystemInstallStatus.BLOCKED
        3 -> SystemInstallStatus.ABORTED
        4 -> SystemInstallStatus.INVALID
        5 -> SystemInstallStatus.CONFLICT
        6 -> SystemInstallStatus.STORAGE
        7 -> SystemInstallStatus.INCOMPATIBLE
        8 -> SystemInstallStatus.TIMEOUT
        -1 -> SystemInstallStatus.PENDING_USER_ACTION
        else -> SystemInstallStatus.UNKNOWN
    }
}

/** Terminal or pending outcomes of a user-confirmed system install request. */
sealed class UpdateInstallOutcome {
    abstract val requestId: String

    data class VerificationRejected(
        override val requestId: String,
        val reason: InstallRejection,
    ) : UpdateInstallOutcome()

    data class UserActionPending(
        override val requestId: String,
    ) : UpdateInstallOutcome()

    data class InstalledVerified(
        override val requestId: String,
        val versionCode: Long,
        val versionName: String,
        val previousVersionCode: Long,
    ) : UpdateInstallOutcome()

    data class Failed(
        override val requestId: String,
        val failure: InstallFailure,
    ) : UpdateInstallOutcome()
}

enum class InstallFailure {
    CANCELLED,
    PERMISSION_OR_BLOCKED,
    INVALID_APK,
    CONFLICT,
    STORAGE,
    INCOMPATIBLE,
    TIMEOUT,
    STATUS_FAILURE,
    MISSING_USER_ACTION_INTENT,
    SESSION_FAILURE,
    OBSERVED_IDENTITY_MALFORMED,
    OBSERVED_PACKAGE_MISMATCH,
    OBSERVED_SIGNER_MISMATCH,
    OBSERVED_VERSION_MISMATCH,
    OBSERVED_VERSION_NOT_NEWER,
    OBSERVED_VERSION_NAME_MISMATCH,
}

enum class InstallStartRejection {
    NOT_MAIN_THREAD,
    NOT_PRODUCTION_APP,
    NOT_FOREGROUND,
    INSTALL_PERMISSION_REQUIRED,
    UNSUPPORTED_DEVICE_API,
    INSTALL_IN_PROGRESS,
    EXECUTOR_UNAVAILABLE,
}

sealed class InstallStartOutcome {
    data class Started(val requestId: String) : InstallStartOutcome()
    data class Rejected(val reason: InstallStartRejection) : InstallStartOutcome()
}

/** Pure evaluation of PackageInstaller status callbacks and observed app state. */
object InstallOutcomeEvaluator {
    fun forStatus(
        requestId: String,
        status: SystemInstallStatus,
        expectedVersionCode: Long,
        expectedVersionName: String,
        previousVersionCode: Long,
        observed: InstalledAppIdentity? = null,
    ): UpdateInstallOutcome = when (status) {
        SystemInstallStatus.PENDING_USER_ACTION -> UpdateInstallOutcome.UserActionPending(requestId)
        SystemInstallStatus.ABORTED ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED)
        SystemInstallStatus.BLOCKED ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.PERMISSION_OR_BLOCKED)
        SystemInstallStatus.INVALID ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.INVALID_APK)
        SystemInstallStatus.CONFLICT ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.CONFLICT)
        SystemInstallStatus.STORAGE ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.STORAGE)
        SystemInstallStatus.INCOMPATIBLE ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.INCOMPATIBLE)
        SystemInstallStatus.TIMEOUT ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.TIMEOUT)
        SystemInstallStatus.FAILURE, SystemInstallStatus.UNKNOWN ->
            UpdateInstallOutcome.Failed(requestId, InstallFailure.STATUS_FAILURE)
        SystemInstallStatus.SUCCESS -> verifyObservedInstall(
            requestId = requestId,
            expectedVersionCode = expectedVersionCode,
            expectedVersionName = expectedVersionName,
            previousVersionCode = previousVersionCode,
            observed = observed,
        )
    }

    fun forPendingUserAction(
        requestId: String,
        confirmationIntentPresent: Boolean,
    ): UpdateInstallOutcome = if (confirmationIntentPresent) {
        UpdateInstallOutcome.UserActionPending(requestId)
    } else {
        UpdateInstallOutcome.Failed(requestId, InstallFailure.MISSING_USER_ACTION_INTENT)
    }

    /**
     * Success is reported only when the freshly observed installed app is the
     * production package, signed by the pinned production certificate, with the
     * expected version name and a strictly higher expected version code.
     */
    fun verifyObservedInstall(
        requestId: String,
        expectedVersionCode: Long,
        expectedVersionName: String,
        previousVersionCode: Long,
        observed: InstalledAppIdentity?,
    ): UpdateInstallOutcome {
        if (expectedVersionCode <= previousVersionCode) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_VERSION_NOT_NEWER,
            )
        }
        if (observed == null || observed.malformed) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_IDENTITY_MALFORMED,
            )
        }
        if (observed.packageName != UpdateInstallPolicy.PRODUCTION_PACKAGE) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_PACKAGE_MISMATCH,
            )
        }
        val signers = observed.signerCertificatesSha256
        if (observed.hasMultipleSigners || signers.size != 1 ||
            !isLowerHexSha256(signers.singleOrNull().orEmpty()) ||
            signers.singleOrNull() != UpdateInstallPolicy.PRODUCTION_CERT_SHA256
        ) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_SIGNER_MISMATCH,
            )
        }
        if (observed.versionCode != expectedVersionCode) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_VERSION_MISMATCH,
            )
        }
        if (observed.versionCode <= previousVersionCode) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_VERSION_NOT_NEWER,
            )
        }
        if (observed.versionName != expectedVersionName) {
            return UpdateInstallOutcome.Failed(
                requestId,
                InstallFailure.OBSERVED_VERSION_NAME_MISMATCH,
            )
        }
        return UpdateInstallOutcome.InstalledVerified(
            requestId = requestId,
            versionCode = observed.versionCode,
            versionName = expectedVersionName,
            previousVersionCode = previousVersionCode,
        )
    }
}

/** In-process listener for install status. Receiver posts via its main Handler. */
fun interface UpdateInstallResultListener {
    fun onUpdateInstallOutcome(outcome: UpdateInstallOutcome)
}

/** Safe listener registry; one throwing listener cannot suppress other updates. */
object UpdateInstallResultDispatcher {
    private val listeners = CopyOnWriteArrayList<UpdateInstallResultListener>()

    fun addListener(listener: UpdateInstallResultListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: UpdateInstallResultListener) {
        listeners.remove(listener)
    }

    fun dispatch(outcome: UpdateInstallOutcome) {
        for (listener in listeners) {
            try {
                listener.onUpdateInstallOutcome(outcome)
            } catch (_: RuntimeException) {
                // A misbehaving UI listener must not break status delivery.
            }
        }
    }
}
