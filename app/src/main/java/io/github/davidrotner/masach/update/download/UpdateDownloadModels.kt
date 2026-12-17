package io.github.davidrotner.masach.update.download

import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata
import java.io.File

/**
 * Fixed official GitHub endpoints for the TV stable update contract.
 *
 * Release assets are never taken from API-provided download URLs: the tag
 * version is extracted from the releases feed, then the metadata, signature
 * and APK URLs are always constructed from the contract's fixed pattern.
 */
object UpdateEndpoints {
    const val REPOSITORY = "davidrotner/masach-launcher"
    const val RELEASES_API_URL =
        "https://api.github.com/repos/davidrotner/masach-launcher/releases?per_page=100"

    /** Hard bound for the unsigned releases discovery response. */
    const val MAX_RELEASE_LIST_BYTES = 256 * 1024

    /** 8192-bit RSA signatures are the largest supported by UpdateTrustAnchor. */
    const val MAX_SIGNATURE_BYTES = 1024

    /** Owner-only in-progress download staging file pattern (ends with `.apk`). */
    const val DOWNLOAD_TEMP_PREFIX = ".masach-update-"
    const val DOWNLOAD_TEMP_SUFFIX = ".staging.apk"

    private const val RELEASE_DOWNLOAD_BASE =
        "https://github.com/$REPOSITORY/releases/download"

    fun releaseTag(versionName: String): String = "tv-v$versionName"

    fun metadataUrl(versionName: String): String =
        "$RELEASE_DOWNLOAD_BASE/${releaseTag(versionName)}/" +
            "Masach-$versionName.update.json"

    fun signatureUrl(versionName: String): String =
        "$RELEASE_DOWNLOAD_BASE/${releaseTag(versionName)}/" +
            "Masach-$versionName.update.sig"

    fun apkUrl(versionName: String): String =
        "$RELEASE_DOWNLOAD_BASE/${releaseTag(versionName)}/" +
            "Masach-$versionName.apk"

    fun apkFileName(versionName: String): String = "Masach-$versionName.apk"
}

/** Limits, timeouts and retry policy for one update client instance. */
data class UpdateDownloadConfig(
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000,
    /** Total attempts per logical GET, including the first one. */
    val maxAttempts: Int = 2,
    val retryDelayMs: Long = 250L,
    val maxReleaseListBytes: Int = UpdateEndpoints.MAX_RELEASE_LIST_BYTES,
    /** Headroom kept free beyond the APK size before and during streaming. */
    val freeSpaceReserveBytes: Long = DEFAULT_FREE_SPACE_RESERVE_BYTES,
    val maxRedirects: Int = 3,
) {
    init {
        require(connectTimeoutMs in 1..120_000) { "connectTimeoutMs out of range" }
        require(readTimeoutMs in 1..120_000) { "readTimeoutMs out of range" }
        require(maxAttempts in 1..3) { "maxAttempts out of range" }
        require(retryDelayMs in 0..60_000) { "retryDelayMs out of range" }
        require(maxReleaseListBytes in 1..UpdateEndpoints.MAX_RELEASE_LIST_BYTES) {
            "maxReleaseListBytes out of range"
        }
        require(freeSpaceReserveBytes in 0..MAX_FREE_SPACE_RESERVE_BYTES) {
            "freeSpaceReserveBytes out of range"
        }
        require(maxRedirects in 0..3) { "maxRedirects out of range" }
    }

    companion object {
        const val DEFAULT_FREE_SPACE_RESERVE_BYTES = 16L * 1024L * 1024L
        const val MAX_FREE_SPACE_RESERVE_BYTES = 1024L * 1024L * 1024L
    }
}

/** Polled by the client at request, redirect, stream and commit boundaries. */
fun interface UpdateCancellation {
    fun isCancelled(): Boolean

    companion object {
        val NONE = UpdateCancellation { false }
    }
}

enum class RedirectRejection {
    HTTPS_REQUIRED,
    USER_INFO_NOT_ALLOWED,
    HOST_NOT_ALLOWED,
    PORT_NOT_ALLOWED,
    FRAGMENT_NOT_ALLOWED,
    MALFORMED_LOCATION,
    MISSING_LOCATION,
    REDIRECT_NOT_ALLOWED,
    REDIRECT_LOOP,
}

enum class StorageOperation {
    DIRECTORY_UNAVAILABLE,
    CREATE_TEMP_FILE,
    WRITE,
    ATOMIC_MOVE,
}

/** Typed failures surfaced to the update engine. No raw URLs or bodies are included. */
sealed class UpdateFailure {
    data class Http(val statusCode: Int) : UpdateFailure()
    data class Network(val timeout: Boolean) : UpdateFailure()
    data class InvalidRedirect(val reason: RedirectRejection) : UpdateFailure()
    object TooManyRedirects : UpdateFailure()
    data class ResponseTooLarge(val limitBytes: Long) : UpdateFailure()
    object MalformedReleaseList : UpdateFailure()
    data class NoStableTvRelease(val releaseCount: Int) : UpdateFailure()
    data class VerificationRejected(val reason: UpdateRejectionReason) : UpdateFailure()
    data class ReleaseTagMismatch(
        val expectedVersionName: String,
        val actualVersionName: String,
    ) : UpdateFailure()
    object InvalidMetadata : UpdateFailure()
    data class InsufficientSpace(
        val requiredBytes: Long,
        val availableBytes: Long,
    ) : UpdateFailure()
    data class SizeMismatch(
        val expectedBytes: Long,
        val actualBytes: Long,
    ) : UpdateFailure()
    data class Sha256Mismatch(
        val expectedSha256: String,
        val actualSha256: String,
    ) : UpdateFailure()
    object ArtifactRejected : UpdateFailure()
    data class Storage(val operation: StorageOperation) : UpdateFailure()
}

/**
 * Result of checking the fixed GitHub releases feed and verifying its signed metadata.
 *
 * [Available] is returned only for a fully verified metadata document whose
 * versionCode is greater than the installed code. [Current] is returned only
 * for a fully verified metadata document whose versionCode equals the installed
 * code. A replayed older signed document is Rejected(VERSION_NOT_NEWER), never
 * Current.
 */
sealed class UpdateCheckResult {
    data class Available(
        val metadata: VerifiedUpdateMetadata,
        /** Unsigned GitHub release body for display only; never used for update decisions. */
        val releaseNotes: String?,
        /** Exact signed bytes and signature that produced [metadata]. */
        val signedMetadata: SignedUpdateMetadata,
    ) : UpdateCheckResult()

    data class Current(
        val metadata: VerifiedUpdateMetadata,
        /** Exact signed bytes and signature that produced [metadata]. */
        val signedMetadata: SignedUpdateMetadata,
    ) : UpdateCheckResult()

    data class Rejected(val failure: UpdateFailure) : UpdateCheckResult()

    object Cancelled : UpdateCheckResult()
}

/** Result of downloading and promoting one verified APK artifact. */
sealed class UpdateDownloadResult {
    data class Completed(
        val file: File,
        val metadata: VerifiedUpdateMetadata,
        /** Exact signed bytes and signature re-verified before promotion. */
        val signedMetadata: SignedUpdateMetadata,
        val sizeBytes: Long,
        val sha256: String,
    ) : UpdateDownloadResult()

    data class Failed(val failure: UpdateFailure) : UpdateDownloadResult()

    object Cancelled : UpdateDownloadResult()
}
