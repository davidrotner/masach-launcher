package io.github.davidrotner.masach.update.download

import io.github.davidrotner.masach.update.verification.UpdateLatestReleaseResult
import io.github.davidrotner.masach.update.verification.UpdateMetadataVerifier
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Android/JVM update client for R2a.
 *
 * It only talks to fixed official GitHub endpoints, filters the releases feed
 * to stable TV tags, verifies the exact metadata/signature bytes with
 * [UpdateMetadataVerifier], and downloads an APK only from the verified URL.
 * The APK is streamed into an owner-only temp file, checked for exact size and
 * SHA-256, optionally checked by [UpdateApkArtifactVerifier], then atomically
 * promoted. Temp files are removed on every failure or cancellation.
 */
class UpdateDownloadClient(
    trustAnchor: UpdateTrustAnchor?,
    private val transport: UpdateHttpTransport = UrlConnectionUpdateTransport(),
    private val fileSystem: UpdateFileSystem = DefaultUpdateFileSystem,
    private val sleeper: UpdateSleeper = UpdateSleeper.DEFAULT,
    private val config: UpdateDownloadConfig = UpdateDownloadConfig(),
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private val verifier = UpdateMetadataVerifier(trustAnchor)
    private val trustAnchorKeyId: String? = trustAnchor?.keyId

    /**
     * Checks the fixed GitHub releases feed for the highest stable TV tag,
     * fetches its signed metadata and signature, and verifies the exact signed
     * bytes with [UpdateMetadataVerifier.checkLatestRelease] using the real
     * installed version code, version name and APK hash.
     *
     * Equal-version fully verified metadata is [UpdateCheckResult.Current];
     * older or mismatched signed metadata remains rejected and is never
     * reported as current.
     */
    fun checkForUpdate(
        installed: InstalledUpdateIdentity,
        deviceApi: Int,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        cancellation: UpdateCancellation = UpdateCancellation.NONE,
    ): UpdateCheckResult {
        require(deviceApi > 0) { "deviceApi must be positive" }
        if (trustAnchorKeyId == null) {
            return UpdateCheckResult.Rejected(
                UpdateFailure.VerificationRejected(UpdateRejectionReason.MISSING_TRUST_ANCHOR)
            )
        }
        if (cancellation.isCancelled()) return UpdateCheckResult.Cancelled

        return try {
            val releaseBytes = fetchBytes(
                url = UpdateEndpoints.RELEASES_API_URL,
                maxBytes = config.maxReleaseListBytes.toLong(),
                allowRedirects = false,
                headers = API_HEADERS,
                cancellation = cancellation,
            )
            val feed = ReleaseListParser.parse(releaseBytes)
                ?: return UpdateCheckResult.Rejected(UpdateFailure.MalformedReleaseList)
            val candidate = feed.stableTvCandidates.maxByOrNull { it.version }
                ?: return UpdateCheckResult.Rejected(
                    UpdateFailure.NoStableTvRelease(feed.releaseCount)
                )

            val metadataBytes = fetchBytes(
                url = UpdateEndpoints.metadataUrl(candidate.versionName),
                maxBytes = UpdateMetadataVerifier.MAX_METADATA_BYTES.toLong(),
                allowRedirects = true,
                headers = ASSET_HEADERS,
                cancellation = cancellation,
            )
            val signatureBytes = fetchBytes(
                url = UpdateEndpoints.signatureUrl(candidate.versionName),
                maxBytes = UpdateEndpoints.MAX_SIGNATURE_BYTES.toLong(),
                allowRedirects = true,
                headers = ASSET_HEADERS,
                cancellation = cancellation,
            )
            ensureNotCancelled(cancellation)

            val signedMetadata = SignedUpdateMetadata(metadataBytes, signatureBytes)
            val latest = verifier.checkLatestRelease(
                metadataBytes = metadataBytes,
                signatureBytes = signatureBytes,
                installedVersionCode = installed.versionCode,
                installedVersionName = installed.versionName,
                deviceApi = deviceApi,
                installedArtifactSha256 = installed.artifactSha256,
                nowEpochSeconds = nowEpochSeconds,
            )
            when (latest) {
                is UpdateLatestReleaseResult.Newer ->
                    classifyVerified(
                        metadata = latest.metadata,
                        candidate = candidate,
                        signedMetadata = signedMetadata,
                        isCurrent = false,
                    )

                is UpdateLatestReleaseResult.Current ->
                    classifyVerified(
                        metadata = latest.metadata,
                        candidate = candidate,
                        signedMetadata = signedMetadata,
                        isCurrent = true,
                    )

                is UpdateLatestReleaseResult.Rejected ->
                    UpdateCheckResult.Rejected(
                        UpdateFailure.VerificationRejected(latest.reason)
                    )
            }
        } catch (_: CancellationException) {
            UpdateCheckResult.Cancelled
        } catch (e: TransferException) {
            UpdateCheckResult.Rejected(e.failure)
        }
    }

    /**
     * Re-verifies [signedMetadata] against the configured trust anchor and the
     * real installed identity, then downloads [metadata].url into [directory],
     * enforcing exact size and SHA-256 before invoking the mandatory
     * [UpdateApkArtifactVerifier] on a private `.apk` staging file and
     * re-verifying the same signed bytes immediately before atomically
     * promoting `Masach-<versionName>.apk`.
     */
    fun downloadApk(
        signedMetadata: SignedUpdateMetadata,
        directory: File,
        installed: InstalledUpdateIdentity,
        deviceApi: Int,
        apkVerifier: UpdateApkArtifactVerifier,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        cancellation: UpdateCancellation = UpdateCancellation.NONE,
    ): UpdateDownloadResult {
        require(deviceApi > 0) { "deviceApi must be positive" }
        if (cancellation.isCancelled()) return UpdateDownloadResult.Cancelled
        val initialCheck = verifySignedUpdate(
            signedMetadata = signedMetadata,
            installed = installed,
            deviceApi = deviceApi,
            nowEpochSeconds = nowEpochSeconds,
        )
        if (initialCheck is SignedUpdateCheck.Rejected) {
            return UpdateDownloadResult.Failed(initialCheck.failure)
        }
        val metadata = (initialCheck as SignedUpdateCheck.Newer).metadata

        val directoryFailure = ensureDownloadDirectory(directory)
        if (directoryFailure != null) return UpdateDownloadResult.Failed(directoryFailure)

        val reserve = config.freeSpaceReserveBytes
        val required = safeAdd(metadata.sizeBytes, reserve)
            ?: return UpdateDownloadResult.Failed(
                UpdateFailure.InsufficientSpace(Long.MAX_VALUE, usableSpaceOrZero(directory))
            )
        val available = usableSpaceOrZero(directory)
        if (available < required) {
            return UpdateDownloadResult.Failed(
                UpdateFailure.InsufficientSpace(required, available)
            )
        }

        return try {
            runWithRetries(cancellation) {
                downloadAttempt(
                    signedMetadata = signedMetadata,
                    metadata = metadata,
                    directory = directory,
                    reserve = reserve,
                    installed = installed,
                    deviceApi = deviceApi,
                    nowEpochSeconds = nowEpochSeconds,
                    cancellation = cancellation,
                    apkVerifier = apkVerifier,
                )
            }
        } catch (_: CancellationException) {
            UpdateDownloadResult.Cancelled
        } catch (e: TransferException) {
            UpdateDownloadResult.Failed(e.failure)
        }
    }

    /**
     * Deletes only temp files created by this client's prefix/suffix inside
     * [directory]. Intended for startup/stale cleanup when no download is active.
     */
    fun cleanupTemporaryFiles(directory: File): Int {
        if (!directory.isDirectory) return 0
        val entries = try {
            fileSystem.listFiles(directory)
        } catch (_: Exception) {
            null
        } ?: return 0
        var deleted = 0
        for (entry in entries) {
            if (entry.isFile &&
                entry.name.startsWith(TEMP_PREFIX) &&
                entry.name.endsWith(TEMP_SUFFIX)
            ) {
                if (fileSystem.delete(entry)) deleted++
            }
        }
        return deleted
    }

    private fun classifyVerified(
        metadata: VerifiedUpdateMetadata,
        candidate: ReleaseCandidate,
        signedMetadata: SignedUpdateMetadata,
        isCurrent: Boolean,
    ): UpdateCheckResult {
        if (metadata.versionName != candidate.versionName) {
            return UpdateCheckResult.Rejected(
                UpdateFailure.ReleaseTagMismatch(
                    expectedVersionName = candidate.versionName,
                    actualVersionName = metadata.versionName,
                )
            )
        }
        return if (isCurrent) {
            UpdateCheckResult.Current(metadata, signedMetadata)
        } else {
            UpdateCheckResult.Available(metadata, candidate.releaseNotes, signedMetadata)
        }
    }

    private fun verifySignedUpdate(
        signedMetadata: SignedUpdateMetadata,
        installed: InstalledUpdateIdentity,
        deviceApi: Int,
        nowEpochSeconds: Long,
    ): SignedUpdateCheck {
        if (trustAnchorKeyId == null) {
            return SignedUpdateCheck.Rejected(
                UpdateFailure.VerificationRejected(UpdateRejectionReason.MISSING_TRUST_ANCHOR)
            )
        }
        val metadataBytes = signedMetadata.metadataBytes()
        val signatureBytes = signedMetadata.signatureBytes()
        val latest = verifier.checkLatestRelease(
            metadataBytes = metadataBytes,
            signatureBytes = signatureBytes,
            installedVersionCode = installed.versionCode,
            installedVersionName = installed.versionName,
            deviceApi = deviceApi,
            installedArtifactSha256 = installed.artifactSha256,
            nowEpochSeconds = nowEpochSeconds,
        )
        return when (latest) {
            is UpdateLatestReleaseResult.Newer ->
                SignedUpdateCheck.Newer(latest.metadata)

            is UpdateLatestReleaseResult.Current ->
                SignedUpdateCheck.Rejected(
                    UpdateFailure.VerificationRejected(UpdateRejectionReason.VERSION_NOT_NEWER)
                )

            is UpdateLatestReleaseResult.Rejected ->
                SignedUpdateCheck.Rejected(
                    UpdateFailure.VerificationRejected(latest.reason)
                )
        }
    }

    private fun usableSpaceOrZero(directory: File): Long =
        try {
            fileSystem.usableSpace(directory)
        } catch (_: Exception) {
            0L
        }

    private sealed class SignedUpdateCheck {
        data class Newer(val metadata: VerifiedUpdateMetadata) : SignedUpdateCheck()
        data class Rejected(val failure: UpdateFailure) : SignedUpdateCheck()
    }

    private fun ensureDownloadDirectory(directory: File): UpdateFailure? {
        return try {
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                return UpdateFailure.Storage(StorageOperation.DIRECTORY_UNAVAILABLE)
            }
            if (!directory.isDirectory || !directory.canWrite()) {
                UpdateFailure.Storage(StorageOperation.DIRECTORY_UNAVAILABLE)
            } else {
                null
            }
        } catch (_: SecurityException) {
            UpdateFailure.Storage(StorageOperation.DIRECTORY_UNAVAILABLE)
        }
    }

    private fun downloadAttempt(
        signedMetadata: SignedUpdateMetadata,
        metadata: VerifiedUpdateMetadata,
        directory: File,
        reserve: Long,
        installed: InstalledUpdateIdentity,
        deviceApi: Int,
        nowEpochSeconds: Long,
        cancellation: UpdateCancellation,
        apkVerifier: UpdateApkArtifactVerifier,
    ): UpdateDownloadResult {
        var tempFile: File? = null
        try {
            ensureNotCancelled(cancellation)
            val temp = try {
                fileSystem.createPrivateTempFile(directory, TEMP_PREFIX, TEMP_SUFFIX)
            } catch (_: IOException) {
                return UpdateDownloadResult.Failed(
                    UpdateFailure.Storage(StorageOperation.CREATE_TEMP_FILE)
                )
            }
            tempFile = temp

            val response = openResponse(
                initialUrl = metadata.url,
                allowRedirects = true,
                headers = ASSET_HEADERS,
                cancellation = cancellation,
            )
            response.use { opened ->
                val contentLength = opened.contentLength
                if (contentLength != null && contentLength != metadata.sizeBytes) {
                    return UpdateDownloadResult.Failed(
                        UpdateFailure.SizeMismatch(metadata.sizeBytes, contentLength)
                    )
                }
                val input = opened.bodyStream()
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                var written = 0L

                val output = try {
                    FileOutputStream(temp)
                } catch (_: IOException) {
                    return UpdateDownloadResult.Failed(
                        UpdateFailure.Storage(StorageOperation.WRITE)
                    )
                }
                try {
                    while (true) {
                        ensureNotCancelled(cancellation)
                        val read = try {
                            input.read(buffer)
                        } catch (e: IOException) {
                            throw e
                        }
                        if (read < 0) break
                        if (read == 0) continue
                        ensureNotCancelled(cancellation)
                        val nextTotal = written + read.toLong()
                        if (nextTotal > metadata.sizeBytes) {
                            return UpdateDownloadResult.Failed(
                                UpdateFailure.SizeMismatch(metadata.sizeBytes, nextTotal)
                            )
                        }
                        val remainingAfter = metadata.sizeBytes - nextTotal
                        val needed = safeAdd(remainingAfter, reserve)
                        if (needed == null) {
                            return UpdateDownloadResult.Failed(
                                UpdateFailure.InsufficientSpace(Long.MAX_VALUE, 0)
                            )
                        }
                        val available = try {
                            fileSystem.usableSpace(directory)
                        } catch (_: Exception) {
                            return UpdateDownloadResult.Failed(
                                UpdateFailure.Storage(StorageOperation.WRITE)
                            )
                        }
                        if (available < needed) {
                            return UpdateDownloadResult.Failed(
                                UpdateFailure.InsufficientSpace(needed, available)
                            )
                        }
                        try {
                            output.write(buffer, 0, read)
                        } catch (_: IOException) {
                            return UpdateDownloadResult.Failed(
                                UpdateFailure.Storage(StorageOperation.WRITE)
                            )
                        }
                        digest.update(buffer, 0, read)
                        written = nextTotal
                    }
                    try {
                        output.flush()
                        output.fd.sync()
                    } catch (_: IOException) {
                        return UpdateDownloadResult.Failed(
                            UpdateFailure.Storage(StorageOperation.WRITE)
                        )
                    }
                } finally {
                    try {
                        output.close()
                    } catch (_: IOException) {
                        // Best effort close; temp cleanup happens in the outer finally.
                    }
                }

                ensureNotCancelled(cancellation)
                if (written != metadata.sizeBytes) {
                    return UpdateDownloadResult.Failed(
                        UpdateFailure.SizeMismatch(metadata.sizeBytes, written)
                    )
                }
                val actualSha256 = digest.digest().toHexLower()
                if (actualSha256 != metadata.sha256) {
                    return UpdateDownloadResult.Failed(
                        UpdateFailure.Sha256Mismatch(metadata.sha256, actualSha256)
                    )
                }
                val lengthOnDisk = temp.length()
                if (lengthOnDisk != metadata.sizeBytes) {
                    return UpdateDownloadResult.Failed(
                        UpdateFailure.SizeMismatch(metadata.sizeBytes, lengthOnDisk)
                    )
                }

                val accepted = try {
                    apkVerifier.verify(temp, metadata, signedMetadata)
                } catch (_: Exception) {
                    false
                }
                if (!accepted) {
                    return UpdateDownloadResult.Failed(UpdateFailure.ArtifactRejected)
                }
                ensureNotCancelled(cancellation)

                val reverifyNow = maxOf(nowEpochSeconds, clockEpochSeconds())
                val reverified = verifySignedUpdate(
                    signedMetadata = signedMetadata,
                    installed = installed,
                    deviceApi = deviceApi,
                    nowEpochSeconds = reverifyNow,
                )
                if (reverified is SignedUpdateCheck.Rejected) {
                    return UpdateDownloadResult.Failed(reverified.failure)
                }
                val reverifiedMetadata = (reverified as SignedUpdateCheck.Newer).metadata
                if (reverifiedMetadata != metadata) {
                    return UpdateDownloadResult.Failed(UpdateFailure.InvalidMetadata)
                }

                val finalFile = File(directory, UpdateEndpoints.apkFileName(reverifiedMetadata.versionName))
                try {
                    fileSystem.atomicMove(temp, finalFile)
                } catch (_: IOException) {
                    return UpdateDownloadResult.Failed(
                        UpdateFailure.Storage(StorageOperation.ATOMIC_MOVE)
                    )
                }
                tempFile = null
                return UpdateDownloadResult.Completed(
                    file = finalFile,
                    metadata = reverifiedMetadata,
                    signedMetadata = signedMetadata,
                    sizeBytes = reverifiedMetadata.sizeBytes,
                    sha256 = reverifiedMetadata.sha256,
                )
            }
        } finally {
            val ownedTemp = tempFile
            if (ownedTemp != null) {
                try {
                    fileSystem.delete(ownedTemp)
                } catch (_: Exception) {
                    // Best effort cleanup; no completed artifact was promoted.
                }
            }
        }
    }

    private fun fetchBytes(
        url: String,
        maxBytes: Long,
        allowRedirects: Boolean,
        headers: Map<String, String>,
        cancellation: UpdateCancellation,
    ): ByteArray = runWithRetries(cancellation) {
        val response = openResponse(url, allowRedirects, headers, cancellation)
        response.use { opened ->
            val contentLength = opened.contentLength
            if (contentLength != null && contentLength > maxBytes) {
                throw TransferException(
                    UpdateFailure.ResponseTooLarge(maxBytes),
                    retryable = false,
                )
            }
            readBounded(opened.bodyStream(), maxBytes, cancellation)
        }
    }

    private fun readBounded(
        input: InputStream,
        maxBytes: Long,
        cancellation: UpdateCancellation,
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192L).toInt())
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0L
        while (true) {
            ensureNotCancelled(cancellation)
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read.toLong()
            if (total > maxBytes) {
                throw TransferException(
                    UpdateFailure.ResponseTooLarge(maxBytes),
                    retryable = false,
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun openResponse(
        initialUrl: String,
        allowRedirects: Boolean,
        headers: Map<String, String>,
        cancellation: UpdateCancellation,
    ): UpdateHttpResponse {
        var currentUrl = initialUrl
        var redirectCount = 0
        val visited = HashSet<String>()
        visited.add(currentUrl)
        while (true) {
            ensureNotCancelled(cancellation)
            val request = UpdateHttpRequest(
                url = currentUrl,
                headers = headers,
                connectTimeoutMs = config.connectTimeoutMs,
                readTimeoutMs = config.readTimeoutMs,
            )
            val response = transport.execute(request, cancellation)
            val status = response.statusCode
            if (status in REDIRECT_STATUSES) {
                val location = response.location
                response.close()
                if (!allowRedirects) {
                    throw TransferException(
                        UpdateFailure.InvalidRedirect(RedirectRejection.REDIRECT_NOT_ALLOWED),
                        retryable = false,
                    )
                }
                if (redirectCount >= config.maxRedirects) {
                    throw TransferException(UpdateFailure.TooManyRedirects, retryable = false)
                }
                if (location == null) {
                    throw TransferException(
                        UpdateFailure.InvalidRedirect(RedirectRejection.MISSING_LOCATION),
                        retryable = false,
                    )
                }
                val nextUrl = validateRedirect(currentUrl, location)
                if (!visited.add(nextUrl)) {
                    throw TransferException(
                        UpdateFailure.InvalidRedirect(RedirectRejection.REDIRECT_LOOP),
                        retryable = false,
                    )
                }
                redirectCount++
                currentUrl = nextUrl
                continue
            }
            if (status == 200) return response
            response.close()
            throw TransferException(
                UpdateFailure.Http(status),
                retryable = isRetryableStatus(status),
            )
        }
    }

    private fun validateRedirect(currentUrl: String, location: String): String {
        if (location.isEmpty() ||
            location.length > MAX_LOCATION_LENGTH ||
            location.any { it.code < 0x20 || it.code == 0x7F } ||
            location.contains('\\')
        ) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.MALFORMED_LOCATION),
                retryable = false,
            )
        }
        val resolved = try {
            val current = URI(currentUrl)
            current.resolve(location)
        } catch (_: Exception) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.MALFORMED_LOCATION),
                retryable = false,
            )
        }
        if (!"https".equals(resolved.scheme, ignoreCase = true)) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.HTTPS_REQUIRED),
                retryable = false,
            )
        }
        if (resolved.rawUserInfo != null || resolved.userInfo != null) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.USER_INFO_NOT_ALLOWED),
                retryable = false,
            )
        }
        val host = resolved.host?.lowercase(Locale.US)
        if (host.isNullOrEmpty()) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.MALFORMED_LOCATION),
                retryable = false,
            )
        }
        if (host !in ALLOWED_ASSET_REDIRECT_HOSTS) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.HOST_NOT_ALLOWED),
                retryable = false,
            )
        }
        if (resolved.port != -1 && resolved.port != 443) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.PORT_NOT_ALLOWED),
                retryable = false,
            )
        }
        if (resolved.rawFragment != null || resolved.fragment != null) {
            throw TransferException(
                UpdateFailure.InvalidRedirect(RedirectRejection.FRAGMENT_NOT_ALLOWED),
                retryable = false,
            )
        }
        return resolved.toASCIIString()
    }

    private fun <T> runWithRetries(
        cancellation: UpdateCancellation,
        block: () -> T,
    ): T {
        var attempt = 1
        var lastFailure: TransferException? = null
        while (true) {
            ensureNotCancelled(cancellation)
            try {
                return block()
            } catch (_: CancellationException) {
                throw UpdateOperationCancelledException()
            } catch (e: IOException) {
                lastFailure = TransferException(
                    UpdateFailure.Network(isTimeoutException(e)),
                    retryable = true,
                )
            } catch (e: TransferException) {
                if (!e.retryable) throw e
                lastFailure = e
            }
            if (attempt >= config.maxAttempts) {
                throw lastFailure ?: TransferException(UpdateFailure.Network(false), false)
            }
            if (!sleeper.sleep(retryDelayFor(attempt), cancellation)) {
                throw UpdateOperationCancelledException()
            }
            attempt++
        }
    }

    private fun retryDelayFor(failedAttempt: Int): Long {
        val base = config.retryDelayMs
        if (base == 0L) return 0L
        val shift = (failedAttempt - 1).coerceIn(0, 4)
        val multiplier = 1L shl shift
        return if (base > Long.MAX_VALUE / multiplier) {
            Long.MAX_VALUE
        } else {
            base * multiplier
        }
    }

    private fun ensureNotCancelled(cancellation: UpdateCancellation) {
        if (cancellation.isCancelled()) throw UpdateOperationCancelledException()
    }

    private fun safeAdd(a: Long, b: Long): Long? {
        if (a < 0 || b < 0 || a > Long.MAX_VALUE - b) return null
        return a + b
    }

    private fun ByteArray.toHexLower(): String {
        val hex = "0123456789abcdef"
        val builder = StringBuilder(size * 2)
        for (byte in this) {
            val value = byte.toInt() and 0xFF
            builder.append(hex[value ushr 4])
            builder.append(hex[value and 0x0F])
        }
        return builder.toString()
    }

    private class TransferException(
        val failure: UpdateFailure,
        val retryable: Boolean,
    ) : Exception()

    private companion object {
        const val TEMP_PREFIX = UpdateEndpoints.DOWNLOAD_TEMP_PREFIX
        const val TEMP_SUFFIX = UpdateEndpoints.DOWNLOAD_TEMP_SUFFIX
        const val STREAM_BUFFER_BYTES = 64 * 1024
        const val READ_BUFFER_BYTES = 8 * 1024
        const val MAX_LOCATION_LENGTH = 4096

        val API_HEADERS = mapOf(
            "Accept" to "application/vnd.github+json",
            "Accept-Encoding" to "identity",
            "User-Agent" to "Masach-TV-UpdateClient",
        )
        val ASSET_HEADERS = mapOf(
            "Accept" to "application/octet-stream",
            "Accept-Encoding" to "identity",
            "User-Agent" to "Masach-TV-UpdateClient",
        )
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        val ALLOWED_ASSET_REDIRECT_HOSTS = setOf(
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )
        val RETRYABLE_STATUSES = setOf(408, 500, 502, 503, 504)
        val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        val KEY_ID_REGEX = Regex(UpdateTrustAnchor.KEY_ID_PATTERN)
        val EXPIRY_REGEX = Regex(
            "^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])" +
                "T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]Z$",
        )

        fun isRetryableStatus(status: Int): Boolean = status in RETRYABLE_STATUSES
    }
}
