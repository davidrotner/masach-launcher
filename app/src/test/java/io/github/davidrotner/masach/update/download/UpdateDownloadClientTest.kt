package io.github.davidrotner.masach.update.download

import io.github.davidrotner.masach.update.verification.UpdateMetadataVerifier
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures as VF
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class UpdateDownloadClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val key get() = sharedKey

    private fun newTransport() = FakeUpdateTransport()

    private fun newClient(
        transport: UpdateHttpTransport,
        fileSystem: UpdateFileSystem = FakeUpdateFileSystem(),
        sleeper: UpdateSleeper = UpdateSleeper { _, _ -> true },
        config: UpdateDownloadConfig = UpdateDownloadConfig(retryDelayMs = 0),
        anchor: io.github.davidrotner.masach.update.verification.UpdateTrustAnchor? = key.trustAnchor,
        clock: () -> Long = { VF.DEFAULT_NOW_EPOCH_SECONDS },
    ) = UpdateDownloadClient(
        trustAnchor = anchor,
        transport = transport,
        fileSystem = fileSystem,
        sleeper = sleeper,
        config = config,
        clockEpochSeconds = clock,
    )

    private fun installed(
        versionCode: Int = 1,
        versionName: String = "1.0.0",
        artifactSha256: String = "a".repeat(64),
    ): InstalledUpdateIdentity = InstalledUpdateIdentity(
        versionCode = versionCode,
        versionName = versionName,
        artifactSha256 = artifactSha256,
    )

    private val acceptingApkVerifier = UpdateApkArtifactVerifier { _, _, _ -> true }

    private fun signedMetadataFor(
        apk: ByteArray,
        versionName: String = "1.1.0",
        versionCode: Int = 2,
        packageName: String = VF.DEFAULT_PACKAGE,
        channel: String = "stable",
        expiresAt: String = VF.DEFAULT_EXPIRES_AT,
        keyId: String = VF.DEFAULT_KEY_ID,
        url: String? = null,
    ): SignedUpdateMetadata {
        val (json, signature) = metadataFor(
            apk = apk,
            versionName = versionName,
            versionCode = versionCode,
            packageName = packageName,
            channel = channel,
            expiresAt = expiresAt,
            keyId = keyId,
            url = url,
        )
        return SignedUpdateMetadata(json, signature)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }

    private fun metadataFor(
        apk: ByteArray,
        versionName: String = "1.1.0",
        versionCode: Int = 2,
        packageName: String = VF.DEFAULT_PACKAGE,
        channel: String = "stable",
        expiresAt: String = VF.DEFAULT_EXPIRES_AT,
        keyId: String = VF.DEFAULT_KEY_ID,
        url: String? = null,
    ): Pair<ByteArray, ByteArray> {
        val json = VF.canonicalJson(
            versionName = versionName,
            versionCode = versionCode,
            packageName = packageName,
            channel = channel,
            sizeBytes = apk.size.toLong(),
            sha256 = sha256Hex(apk),
            expiresAt = expiresAt,
            keyId = keyId,
            url = url,
        )
        return json to key.sign(json)
    }

    private fun signedMetadata(
        apk: ByteArray,
        versionName: String = "1.1.0",
        versionCode: Int = 2,
        expiresAt: String = VF.DEFAULT_EXPIRES_AT,
        keyId: String = VF.DEFAULT_KEY_ID,
    ): SignedUpdateMetadata = signedMetadataFor(
        apk = apk,
        versionName = versionName,
        versionCode = versionCode,
        expiresAt = expiresAt,
        keyId = keyId,
    )

    private fun enqueueValidCheck(
        transport: FakeUpdateTransport,
        releases: ByteArray,
        versionName: String,
        metadataBytes: ByteArray,
        signatureBytes: ByteArray,
    ) {
        transport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        transport.enqueue(
            UpdateEndpoints.metadataUrl(versionName),
            FakeResponseSpec(body = metadataBytes),
        )
        transport.enqueue(
            UpdateEndpoints.signatureUrl(versionName),
            FakeResponseSpec(body = signatureBytes),
        )
    }

    private fun assertNoCredentialHeaders(transport: FakeUpdateTransport) {
        for (request in transport.requests) {
            for (name in request.headers.keys) {
                assertFalse(name.equals("Authorization", ignoreCase = true))
                assertFalse(name.equals("Proxy-Authorization", ignoreCase = true))
                assertFalse(name.equals("Cookie", ignoreCase = true))
            }
        }
    }

    private fun assertRejectedContains(result: UpdateCheckResult, failure: UpdateFailure) {
        assertEquals(UpdateCheckResult.Rejected(failure), result)
    }

    @Test
    fun checkFiltersStableTvTagsPicksHighestAndReturnsVerifiedMetadata() {
        val transport = newTransport()
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)
        val releases = releasesJson(
            TestRelease("hub-v9.9.9", body = "hub"),
            TestRelease("tv-v1.3.0", draft = true),
            TestRelease("tv-v1.2.0", prerelease = true),
            TestRelease("tv-v1.2.0-beta.1"),
            TestRelease("v9.0.0"),
            TestRelease("tv-v1.1.0", body = "שינויים\nבשורה"),
            TestRelease("tv-v1.0.1"),
        )
        enqueueValidCheck(transport, releases, "1.1.0", metadata, signature)
        val fileSystem = FakeUpdateFileSystem()

        val result = newClient(transport, fileSystem).checkForUpdate(
            installed = installed(1),
            deviceApi = 28,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )

        assertTrue(result is UpdateCheckResult.Available)
        val available = result as UpdateCheckResult.Available
        assertEquals(2, available.metadata.versionCode)
        assertEquals("1.1.0", available.metadata.versionName)
        assertEquals(3L, available.metadata.sizeBytes)
        assertEquals("שינויים\nבשורה", available.releaseNotes)
        assertEquals(
            listOf(
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.metadataUrl("1.1.0"),
                UpdateEndpoints.signatureUrl("1.1.0"),
            ),
            transport.requestUrls(),
        )
        assertNoCredentialHeaders(transport)
        for (request in transport.requests) {
            assertEquals(15_000, request.connectTimeoutMs)
            assertEquals(30_000, request.readTimeoutMs)
        }
        assertTrue(requestHeadersContain(transport.requests[0], "User-Agent"))
    }

    private fun requestHeadersContain(request: UpdateHttpRequest, name: String): Boolean =
        request.headers.keys.any { it.equals(name, ignoreCase = true) }

    @Test
    fun checkRejectsWhenNoStableTvReleaseExists() {
        val transport = newTransport()
        val releases = releasesJson(
            TestRelease("hub-v2.0.0"),
            TestRelease("tv-v2.0.0", prerelease = true),
            TestRelease("tv-v1.2.0", draft = true),
            TestRelease("tv-v2.0.0-beta.1"),
        )
        transport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))

        val result = newClient(transport).checkForUpdate(
            installed = installed(1),
            deviceApi = 28,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )

        assertRejectedContains(result, UpdateFailure.NoStableTvRelease(4))
        assertEquals(listOf(UpdateEndpoints.RELEASES_API_URL), transport.requestUrls())
    }

    @Test
    fun checkRejectsMalformedAndOversizedReleaseResponse() {
        val malformedTransport = newTransport()
        malformedTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(body = "{not json".toByteArray()),
        )
        assertRejectedContains(
            newClient(malformedTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.MalformedReleaseList,
        )

        val wrongShapeTransport = newTransport()
        wrongShapeTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(body = "[{\"tag_name\":\"tv-v1.1.0\",\"draft\":false}]".toByteArray()),
        )
        assertRejectedContains(
            newClient(wrongShapeTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.MalformedReleaseList,
        )

        val oversizedTransport = newTransport()
        val bigReleases = releasesJson(TestRelease("tv-v1.1.0", body = "x".repeat(100)))
        oversizedTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(body = bigReleases),
        )
        val config = UpdateDownloadConfig(
            retryDelayMs = 0,
            maxReleaseListBytes = 32,
        )
        assertRejectedContains(
            newClient(oversizedTransport, config = config).checkForUpdate(
                installed(1),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.ResponseTooLarge(32),
        )
    }

    @Test
    fun checkRejectsMetadataAndSignatureResponsesOverContractBounds() {
        val releases = releasesJson(TestRelease("tv-v1.1.0"))

        val metadataTransport = newTransport()
        metadataTransport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        metadataTransport.enqueue(
            UpdateEndpoints.metadataUrl("1.1.0"),
            FakeResponseSpec(
                body = ByteArray(UpdateMetadataVerifier.MAX_METADATA_BYTES + 1) { ' '.code.toByte() },
            ),
        )
        assertRejectedContains(
            newClient(metadataTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.ResponseTooLarge(UpdateMetadataVerifier.MAX_METADATA_BYTES.toLong()),
        )
        assertEquals(2, metadataTransport.requestUrls().size)

        val signatureTransport = newTransport()
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)
        signatureTransport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        signatureTransport.enqueue(
            UpdateEndpoints.metadataUrl("1.1.0"),
            FakeResponseSpec(body = metadata),
        )
        signatureTransport.enqueue(
            UpdateEndpoints.signatureUrl("1.1.0"),
            FakeResponseSpec(
                body = signature + ByteArray(UpdateEndpoints.MAX_SIGNATURE_BYTES - signature.size + 1),
            ),
        )
        assertRejectedContains(
            newClient(signatureTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.ResponseTooLarge(UpdateEndpoints.MAX_SIGNATURE_BYTES.toLong()),
        )
        assertTrue(signatureTransport.closedResponses.contains(200))
    }

    @Test
    fun checkDistinguishesFullyVerifiedCurrentFromOlderReplayAndRejectedCurrent() {
        val releases = releasesJson(TestRelease("tv-v1.1.0"))
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)

        val currentTransport = newTransport()
        enqueueValidCheck(currentTransport, releases, "1.1.0", metadata, signature)
        val current = newClient(currentTransport).checkForUpdate(
            installed = installed(2, "1.1.0", sha256Hex(apk)),
            deviceApi = 28,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertTrue(current is UpdateCheckResult.Current)
        assertEquals(2, (current as UpdateCheckResult.Current).metadata.versionCode)
        assertEquals(3, currentTransport.requestUrls().size)

        val olderTransport = newTransport()
        enqueueValidCheck(olderTransport, releases, "1.1.0", metadata, signature)
        assertRejectedContains(
            newClient(olderTransport).checkForUpdate(
                installed(3, "1.1.0", sha256Hex(apk)),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.VERSION_NOT_NEWER),
        )

        val expiredTransport = newTransport()
        enqueueValidCheck(expiredTransport, releases, "1.1.0", metadata, signature)
        val expiryInstant = Instant.parse(VF.DEFAULT_EXPIRES_AT).epochSecond
        assertRejectedContains(
            newClient(expiredTransport).checkForUpdate(
                installed(2, "1.1.0", sha256Hex(apk)),
                28,
                expiryInstant,
            ),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.EXPIRED),
        )

        val wrongKeyTransport = newTransport()
        val (wrongKeyMetadata, wrongKeySignature) = metadataFor(apk, keyId = "other-key-1")
        enqueueValidCheck(wrongKeyTransport, releases, "1.1.0", wrongKeyMetadata, wrongKeySignature)
        assertRejectedContains(
            newClient(wrongKeyTransport).checkForUpdate(
                installed(2, "1.1.0", sha256Hex(apk)),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.KEY_ID_MISMATCH),
        )
    }

    @Test
    fun checkRejectsUnsignedOrContractInvalidMetadataEvenWhenVersionMatches() {
        val releases = releasesJson(TestRelease("tv-v1.1.0"))
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)
        val badSignature = signature.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }

        val tamperedTransport = newTransport()
        enqueueValidCheck(tamperedTransport, releases, "1.1.0", metadata, badSignature)
        assertRejectedContains(
            newClient(tamperedTransport).checkForUpdate(
                installed(2, "1.1.0", sha256Hex(apk)),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.INVALID_SIGNATURE),
        )

        val betaMetadata = VF.canonicalJson(
            versionCode = 2,
            sizeBytes = apk.size.toLong(),
            sha256 = sha256Hex(apk),
            channel = "beta",
        )
        val betaTransport = newTransport()
        enqueueValidCheck(betaTransport, releases, "1.1.0", betaMetadata, key.sign(betaMetadata))
        assertRejectedContains(
            newClient(betaTransport).checkForUpdate(
                installed(2, "1.1.0", sha256Hex(apk)),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.UNSUPPORTED_CHANNEL),
        )
    }

    @Test
    fun missingTrustAnchorFailsClosedWithoutNetworkOrTempFiles() {
        val transport = newTransport()
        val client = newClient(transport, anchor = null)
        assertRejectedContains(
            client.checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.MISSING_TRUST_ANCHOR),
        )
        val directory = tempFolder.newFolder("anchor")
        val apk = "apk".toByteArray()
        val metadata = signedMetadata(apk)
        assertEquals(
            UpdateDownloadResult.Failed(
                UpdateFailure.VerificationRejected(UpdateRejectionReason.MISSING_TRUST_ANCHOR),
            ),
            client.downloadApk(
                signedMetadata = metadata,
                directory = directory,
                installed = installed(),
                deviceApi = 28,
                apkVerifier = acceptingApkVerifier,
                nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
        )
        assertTrue(transport.requests.isEmpty())
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun checkRejectsMetadataWhoseVersionDoesNotMatchSelectedReleaseTag() {
        val transport = newTransport()
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk, versionName = "1.1.0")
        val releases = releasesJson(TestRelease("tv-v1.2.0"))
        enqueueValidCheck(transport, releases, "1.2.0", metadata, signature)

        assertRejectedContains(
            newClient(transport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.ReleaseTagMismatch(
                expectedVersionName = "1.2.0",
                actualVersionName = "1.1.0",
            ),
        )
        assertEquals(
            listOf(
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.metadataUrl("1.2.0"),
                UpdateEndpoints.signatureUrl("1.2.0"),
            ),
            transport.requestUrls(),
        )
    }

    @Test
    fun validatedHttpsAssetRedirectsSucceedWithoutCredentialHeadersAndWithTimeouts() {
        val transport = newTransport()
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)
        val releases = releasesJson(TestRelease("tv-v1.1.0", body = "notes"))
        val metadataRedirect = "https://release-assets.githubusercontent.com/github-production-release-asset/meta?token=a"
        val signatureRedirect = "https://objects.githubusercontent.com/github-production-release-asset/sig?token=b"
        transport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        transport.enqueue(
            UpdateEndpoints.metadataUrl("1.1.0"),
            FakeResponseSpec(statusCode = 302, location = metadataRedirect),
        )
        transport.enqueue(metadataRedirect, FakeResponseSpec(body = metadata))
        transport.enqueue(
            UpdateEndpoints.signatureUrl("1.1.0"),
            FakeResponseSpec(statusCode = 302, location = signatureRedirect),
        )
        transport.enqueue(signatureRedirect, FakeResponseSpec(body = signature))
        val config = UpdateDownloadConfig(
            connectTimeoutMs = 1111,
            readTimeoutMs = 2222,
            retryDelayMs = 0,
            maxAttempts = 1,
        )

        val result = newClient(transport, config = config).checkForUpdate(
            installed(1),
            28,
            VF.DEFAULT_NOW_EPOCH_SECONDS,
        )

        assertTrue(result is UpdateCheckResult.Available)
        assertEquals(
            listOf(
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.metadataUrl("1.1.0"),
                metadataRedirect,
                UpdateEndpoints.signatureUrl("1.1.0"),
                signatureRedirect,
            ),
            transport.requestUrls(),
        )
        for (request in transport.requests) {
            assertEquals(1111, request.connectTimeoutMs)
            assertEquals(2222, request.readTimeoutMs)
        }
        assertNoCredentialHeaders(transport)
        assertEquals(2, transport.closedResponses.count { it == 302 })
    }

    @Test
    fun unsafeOrDisallowedRedirectsAreRejectedWithoutFollowing() {
        val releases = releasesJson(TestRelease("tv-v1.1.0"))

        val cases = listOf(
            "http://release-assets.githubusercontent.com/a" to RedirectRejection.HTTPS_REQUIRED,
            "https://example.com/a" to RedirectRejection.HOST_NOT_ALLOWED,
            "https://user:pass@release-assets.githubusercontent.com/a" to
                RedirectRejection.USER_INFO_NOT_ALLOWED,
            "https://release-assets.githubusercontent.com:8443/a" to
                RedirectRejection.PORT_NOT_ALLOWED,
            "https://release-assets.githubusercontent.com/a#frag" to
                RedirectRejection.FRAGMENT_NOT_ALLOWED,
            "https://release-assets.githubusercontent.com/a\nb" to
                RedirectRejection.MALFORMED_LOCATION,
            "https://release-assets.githubusercontent.com/a\\b" to
                RedirectRejection.MALFORMED_LOCATION,
            "//evil.example/a" to RedirectRejection.HOST_NOT_ALLOWED,
        )
        for ((location, expected) in cases) {
            val transport = newTransport()
            transport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
            transport.enqueue(
                UpdateEndpoints.metadataUrl("1.1.0"),
                FakeResponseSpec(statusCode = 302, location = location),
            )
            assertRejectedContains(
                newClient(transport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
                UpdateFailure.InvalidRedirect(expected),
            )
            assertEquals(
                listOf(UpdateEndpoints.RELEASES_API_URL, UpdateEndpoints.metadataUrl("1.1.0")),
                transport.requestUrls(),
            )
            assertTrue(transport.closedResponses.contains(302))
        }

        val missingLocationTransport = newTransport()
        missingLocationTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(body = releases),
        )
        missingLocationTransport.enqueue(
            UpdateEndpoints.metadataUrl("1.1.0"),
            FakeResponseSpec(statusCode = 302, location = null),
        )
        assertRejectedContains(
            newClient(missingLocationTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.InvalidRedirect(RedirectRejection.MISSING_LOCATION),
        )

        val apiRedirectTransport = newTransport()
        apiRedirectTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(
                statusCode = 302,
                location = "https://release-assets.githubusercontent.com/a",
            ),
        )
        assertRejectedContains(
            newClient(apiRedirectTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.InvalidRedirect(RedirectRejection.REDIRECT_NOT_ALLOWED),
        )
        assertEquals(listOf(UpdateEndpoints.RELEASES_API_URL), apiRedirectTransport.requestUrls())

        val tooManyTransport = newTransport()
        tooManyTransport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        val initial = UpdateEndpoints.metadataUrl("1.1.0")
        val hop1 = "https://release-assets.githubusercontent.com/1"
        val hop2 = "https://release-assets.githubusercontent.com/2"
        val hop3 = "https://release-assets.githubusercontent.com/3"
        tooManyTransport.enqueue(initial, FakeResponseSpec(statusCode = 302, location = hop1))
        tooManyTransport.enqueue(hop1, FakeResponseSpec(statusCode = 302, location = hop2))
        tooManyTransport.enqueue(hop2, FakeResponseSpec(statusCode = 302, location = hop3))
        val maxRedirectConfig = UpdateDownloadConfig(retryDelayMs = 0, maxRedirects = 2)
        assertRejectedContains(
            newClient(tooManyTransport, config = maxRedirectConfig).checkForUpdate(
                installed(1),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.TooManyRedirects,
        )
        assertEquals(
            listOf(UpdateEndpoints.RELEASES_API_URL, initial, hop1, hop2),
            tooManyTransport.requestUrls(),
        )

        val loopTransport = newTransport()
        loopTransport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        loopTransport.enqueue(initial, FakeResponseSpec(statusCode = 302, location = hop1))
        loopTransport.enqueue(hop1, FakeResponseSpec(statusCode = 302, location = hop1))
        assertRejectedContains(
            newClient(loopTransport).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.InvalidRedirect(RedirectRejection.REDIRECT_LOOP),
        )
        assertEquals(
            listOf(UpdateEndpoints.RELEASES_API_URL, initial, hop1),
            loopTransport.requestUrls(),
        )
    }

    @Test
    fun transientNetworkAndHttpFailuresRetrySafelyWithBoundedBackoff() {
        val transport = newTransport()
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)
        val releases = releasesJson(TestRelease("tv-v1.1.0"))
        transport.enqueueFailure(
            UpdateEndpoints.RELEASES_API_URL,
            SocketTimeoutException("timeout"),
        )
        transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(statusCode = 503),
        )
        transport.enqueue(UpdateEndpoints.RELEASES_API_URL, FakeResponseSpec(body = releases))
        transport.enqueueFailure(
            UpdateEndpoints.metadataUrl("1.1.0"),
            IOException("connection reset"),
        )
        transport.enqueue(UpdateEndpoints.metadataUrl("1.1.0"), FakeResponseSpec(body = metadata))
        transport.enqueue(
            UpdateEndpoints.signatureUrl("1.1.0"),
            FakeResponseSpec(body = signature),
        )
        val sleepCalls = mutableListOf<Long>()
        val sleeper = UpdateSleeper { millis, cancellation ->
            sleepCalls.add(millis)
            !cancellation.isCancelled()
        }
        val config = UpdateDownloadConfig(
            maxAttempts = 3,
            retryDelayMs = 123,
        )

        val result = newClient(
            transport,
            sleeper = sleeper,
            config = config,
        ).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS)

        assertTrue(result is UpdateCheckResult.Available)
        assertEquals(
            listOf(
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.metadataUrl("1.1.0"),
                UpdateEndpoints.metadataUrl("1.1.0"),
                UpdateEndpoints.signatureUrl("1.1.0"),
            ),
            transport.requestUrls(),
        )
        assertEquals(listOf(123L, 246L, 123L), sleepCalls)
    }

    @Test
    fun nonRetryableHttpAndVerificationFailuresAreNotRetried() {
        val transport = newTransport()
        transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(statusCode = 404),
        )
        val sleeperCalls = mutableListOf<Long>()
        val sleeper = UpdateSleeper { millis, _ ->
            sleeperCalls.add(millis)
            true
        }
        val config = UpdateDownloadConfig(maxAttempts = 3, retryDelayMs = 10)
        assertRejectedContains(
            newClient(transport, sleeper = sleeper, config = config).checkForUpdate(
                installed(1),
                28,
                VF.DEFAULT_NOW_EPOCH_SECONDS,
            ),
            UpdateFailure.Http(404),
        )
        assertEquals(listOf(UpdateEndpoints.RELEASES_API_URL), transport.requestUrls())
        assertTrue(sleeperCalls.isEmpty())

        val exhaustedTransport = newTransport()
        exhaustedTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(statusCode = 503),
        )
        exhaustedTransport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(statusCode = 503),
        )
        val exhaustedSleeperCalls = mutableListOf<Long>()
        assertRejectedContains(
            newClient(
                exhaustedTransport,
                sleeper = UpdateSleeper { millis, _ ->
                    exhaustedSleeperCalls.add(millis)
                    true
                },
                config = UpdateDownloadConfig(maxAttempts = 2, retryDelayMs = 0),
            ).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.Http(503),
        )
        assertEquals(2, exhaustedTransport.requestUrls().size)
        assertEquals(listOf(0L), exhaustedSleeperCalls)

        val badSignatureTransport = newTransport()
        val apk = "apk".toByteArray()
        val (metadata, signature) = metadataFor(apk)
        val badSignature = signature.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }
        enqueueValidCheck(
            badSignatureTransport,
            releasesJson(TestRelease("tv-v1.1.0")),
            "1.1.0",
            metadata,
            badSignature,
        )
        val verifySleeperCalls = mutableListOf<Long>()
        assertRejectedContains(
            newClient(
                badSignatureTransport,
                sleeper = UpdateSleeper { millis, _ ->
                    verifySleeperCalls.add(millis)
                    true
                },
                config = UpdateDownloadConfig(maxAttempts = 3, retryDelayMs = 10),
            ).checkForUpdate(installed(1), 28, VF.DEFAULT_NOW_EPOCH_SECONDS),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.INVALID_SIGNATURE),
        )
        assertEquals(3, badSignatureTransport.requestUrls().size)
        assertTrue(verifySleeperCalls.isEmpty())
    }

    @Test
    fun cancellationDuringRetryBackoffStopsBeforeAnotherRequest() {
        val transport = newTransport()
        transport.enqueueFailure(UpdateEndpoints.RELEASES_API_URL, IOException("reset"))
        val cancelled = AtomicBoolean(false)
        val cancellation = UpdateCancellation { cancelled.get() }
        val sleepCalls = mutableListOf<Long>()
        val sleeper = UpdateSleeper { millis, _ ->
            sleepCalls.add(millis)
            cancelled.set(true)
            false
        }
        val result = newClient(
            transport,
            sleeper = sleeper,
            config = UpdateDownloadConfig(maxAttempts = 3, retryDelayMs = 50),
        ).checkForUpdate(
            installed = installed(1),
            deviceApi = 28,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
            cancellation = cancellation,
        )
        assertEquals(UpdateCheckResult.Cancelled, result)
        assertEquals(listOf(UpdateEndpoints.RELEASES_API_URL), transport.requestUrls())
        assertEquals(listOf(50L), sleepCalls)
    }

    @Test
    fun downloadStreamsExactBytesToPrivateTempFileAndAtomicallyCompletesThroughValidatedRedirect() {
        val directory = tempFolder.newFolder("download-success")
        val apk = ByteArray(200_000) { (it % 251).toByte() }
        val metadata = signedMetadata(apk)
        val transport = newTransport()
        val assetUrl = "https://release-assets.githubusercontent.com/github-production-release-asset/apk?token=signed"
        transport.enqueue(
            UpdateEndpoints.apkUrl("1.1.0"),
            FakeResponseSpec(statusCode = 302, location = assetUrl),
        )
        transport.enqueue(assetUrl, FakeResponseSpec(body = apk, contentLength = apk.size.toLong()))
        val fileSystem = FakeUpdateFileSystem(
            availableSpace = apk.size.toLong() + 16L,
        )
        val config = UpdateDownloadConfig(
            retryDelayMs = 0,
            freeSpaceReserveBytes = 16L,
        )
        var hookTempFile: File? = null
        var finalExistedInHook = true
        val hook = UpdateApkArtifactVerifier { file, hookMetadata, _ ->
            hookTempFile = file
            finalExistedInHook = File(directory, UpdateEndpoints.apkFileName(hookMetadata.versionName)).exists()
            assertEquals(directory, file.parentFile)
            assertTrue(file.name.startsWith(".masach-update-"))
            assertTrue(file.name.endsWith(".staging.apk"))
            assertEquals(apk.size.toLong(), file.length())
            assertArrayEquals(apk, file.readBytes())
            try {
                val permissions = Files.getPosixFilePermissions(file.toPath())
                assertTrue(
                    permissions.none {
                        it.name.startsWith("GROUP") || it.name.startsWith("OTHERS")
                    }
                )
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystem in a test environment.
            }
            true
        }

        val result = newClient(transport, fileSystem, config = config).downloadApk(
            signedMetadata = metadata,
            directory = directory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = hook,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )

        assertTrue(result is UpdateDownloadResult.Completed)
        val completed = result as UpdateDownloadResult.Completed
        val finalFile = File(directory, "Masach-1.1.0.apk")
        assertEquals(finalFile, completed.file)
        assertEquals(apk.size.toLong(), completed.sizeBytes)
        assertEquals(sha256Hex(apk), completed.sha256)
        assertArrayEquals(apk, finalFile.readBytes())
        assertFalse(finalExistedInHook)
        assertTrue(hookTempFile != null)
        assertFalse(hookTempFile!!.exists())
        assertEquals(1, fileSystem.atomicMoves.size)
        assertEquals(finalFile, fileSystem.atomicMoves.single().second)
        assertEquals(emptyList<File>(), directory.listFiles()!!.filter { it.name.endsWith(".staging.apk") })
        assertEquals(listOf(UpdateEndpoints.apkUrl("1.1.0"), assetUrl), transport.requestUrls())
        assertNoCredentialHeaders(transport)
        assertTrue(transport.closedResponses.contains(302))
        for (request in transport.requests) {
            assertEquals(15_000, request.connectTimeoutMs)
            assertEquals(30_000, request.readTimeoutMs)
        }
    }

    @Test
    fun downloadRejectsLengthAndHashFailuresWithoutReplacingExistingArtifact() {
        val apk = ByteArray(16) { (it + 1).toByte() }

        fun runFailureCase(
            name: String,
            body: ByteArray,
            contentLength: Long?,
            expectedFailure: (UpdateFailure) -> Unit,
        ) {
            val directory = tempFolder.newFolder("failure-$name")
            val existing = File(directory, "Masach-1.1.0.apk")
            val sentinel = "existing-complete-artifact".toByteArray()
            existing.writeBytes(sentinel)
            val metadata = signedMetadata(apk)
            val transport = newTransport()
            transport.enqueue(
                UpdateEndpoints.apkUrl("1.1.0"),
                FakeResponseSpec(body = body, contentLength = contentLength),
            )
            val fileSystem = FakeUpdateFileSystem(availableSpace = Long.MAX_VALUE)
            val result = newClient(transport, fileSystem).downloadApk(
                signedMetadata = metadata,
                directory = directory,
                installed = installed(),
                deviceApi = 28,
                apkVerifier = acceptingApkVerifier,
                nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
            )
            assertTrue("$name expected failure", result is UpdateDownloadResult.Failed)
            expectedFailure((result as UpdateDownloadResult.Failed).failure)
            assertArrayEquals(sentinel, existing.readBytes())
            assertTrue(fileSystem.atomicMoves.isEmpty())
            assertTrue(directory.listFiles()!!.none { it.name.endsWith(".staging.apk") })
            assertEquals(1, transport.requests.size)
            assertEquals(1, fileSystem.createdTempFiles.size)
            assertFalse(fileSystem.createdTempFiles.single().exists())
        }

        runFailureCase(
            name = "content-length",
            body = apk,
            contentLength = apk.size.toLong() - 1,
        ) { failure ->
            assertEquals(UpdateFailure.SizeMismatch(apk.size.toLong(), apk.size.toLong() - 1), failure)
        }

        runFailureCase(
            name = "short-body",
            body = apk.copyOfRange(0, apk.size - 1),
            contentLength = null,
        ) { failure ->
            assertEquals(UpdateFailure.SizeMismatch(apk.size.toLong(), apk.size.toLong() - 1), failure)
        }

        runFailureCase(
            name = "extra-body",
            body = apk + byteArrayOf(9),
            contentLength = null,
        ) { failure ->
            assertEquals(UpdateFailure.SizeMismatch(apk.size.toLong(), apk.size.toLong() + 1), failure)
        }

        val wrongBody = apk.copyOf().also { it[0] = (it[0] + 1).toByte() }
        runFailureCase(
            name = "hash-mismatch",
            body = wrongBody,
            contentLength = apk.size.toLong(),
        ) { failure ->
            assertEquals(
                UpdateFailure.Sha256Mismatch(sha256Hex(apk), sha256Hex(wrongBody)),
                failure,
            )
        }
    }

    @Test
    fun downloadChecksFreeSpaceBeforeAndDuringStreaming() {
        val apk = ByteArray(100_000) { 7 }
        val metadata = signedMetadata(apk)
        val config = UpdateDownloadConfig(retryDelayMs = 0, freeSpaceReserveBytes = 100L)
        val required = apk.size.toLong() + 100L

        val directoryBefore = tempFolder.newFolder("space-before")
        val transportBefore = newTransport()
        val fsBefore = FakeUpdateFileSystem(availableSpace = required - 1)
        val before = newClient(transportBefore, fsBefore, config = config).downloadApk(
            signedMetadata = metadata,
            directory = directoryBefore,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertEquals(
            UpdateDownloadResult.Failed(
                UpdateFailure.InsufficientSpace(required, required - 1),
            ),
            before,
        )
        assertTrue(transportBefore.requests.isEmpty())
        assertTrue(fsBefore.createdTempFiles.isEmpty())
        assertTrue(directoryBefore.listFiles().isNullOrEmpty())

        val directoryDuring = tempFolder.newFolder("space-during")
        val transportDuring = newTransport()
        transportDuring.enqueue(UpdateEndpoints.apkUrl("1.1.0"), FakeResponseSpec(body = apk))
        val fsDuring = FakeUpdateFileSystem()
        var spaceCalls = 0
        fsDuring.spaceEvaluator = {
            spaceCalls++
            if (spaceCalls <= 1) Long.MAX_VALUE else 0L
        }
        val during = newClient(transportDuring, fsDuring, config = config).downloadApk(
            signedMetadata = metadata,
            directory = directoryDuring,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertTrue(during is UpdateDownloadResult.Failed)
        val failure = (during as UpdateDownloadResult.Failed).failure
        assertTrue(failure is UpdateFailure.InsufficientSpace)
        assertEquals(0L, (failure as UpdateFailure.InsufficientSpace).availableBytes)
        assertTrue(directoryDuring.listFiles()!!.none { it.name.endsWith(".staging.apk") })
        assertFalse(File(directoryDuring, "Masach-1.1.0.apk").exists())
        assertFalse(fsDuring.createdTempFiles.single().exists())
        assertEquals(1, transportDuring.requests.size)
    }

    @Test
    fun cancellationBeforeAndDuringDownloadCleansTempAndPreservesExistingArtifact() {
        val apk = ByteArray(100_000) { 3 }
        val metadata = signedMetadata(apk)

        val preCancelledDirectory = tempFolder.newFolder("cancel-before")
        val preTransport = newTransport()
        val preResult = newClient(preTransport).downloadApk(
            signedMetadata = metadata,
            directory = preCancelledDirectory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
            cancellation = UpdateCancellation { true },
        )
        assertEquals(UpdateDownloadResult.Cancelled, preResult)
        assertTrue(preTransport.requests.isEmpty())
        assertTrue(preCancelledDirectory.listFiles().isNullOrEmpty())

        val directory = tempFolder.newFolder("cancel-during")
        val existing = File(directory, "Masach-1.1.0.apk")
        val sentinel = "old-artifact".toByteArray()
        existing.writeBytes(sentinel)
        val cancelled = AtomicBoolean(false)
        val transport = newTransport()
        transport.enqueue(
            UpdateEndpoints.apkUrl("1.1.0"),
            FakeResponseSpec(
                body = apk,
                streamFactory = {
                    object : InputStream() {
                        private var pos = 0
                        override fun read(): Int {
                            if (pos >= apk.size) return -1
                            val value = apk[pos].toInt() and 0xFF
                            pos++
                            cancelled.set(true)
                            return value
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= apk.size) return -1
                            val count = minOf(len, 1024, apk.size - pos)
                            System.arraycopy(apk, pos, b, off, count)
                            pos += count
                            cancelled.set(true)
                            return count
                        }
                    }
                },
            ),
        )
        val fs = FakeUpdateFileSystem(availableSpace = Long.MAX_VALUE)
        val result = newClient(transport, fs).downloadApk(
            signedMetadata = metadata,
            directory = directory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
            cancellation = UpdateCancellation { cancelled.get() },
        )
        assertEquals(UpdateDownloadResult.Cancelled, result)
        assertArrayEquals(sentinel, existing.readBytes())
        assertTrue(fs.atomicMoves.isEmpty())
        assertTrue(directory.listFiles()!!.none { it.name.endsWith(".staging.apk") })
        assertFalse(fs.createdTempFiles.single().exists())
        assertTrue(transport.closedResponses.contains(200))
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun midStreamNetworkFailureRetriesFromScratchAndPromotesOnlyCompleteFile() {
        val directory = tempFolder.newFolder("retry-midstream")
        val apk = ByteArray(100_000) { ((it * 3) % 251).toByte() }
        val metadata = signedMetadata(apk)
        val transport = newTransport()
        transport.enqueue(
            UpdateEndpoints.apkUrl("1.1.0"),
            FakeResponseSpec(
                body = apk,
                streamFactory = {
                    object : InputStream() {
                        private var pos = 0
                        private var failed = false
                        override fun read(): Int = throw UnsupportedOperationException("not used")
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (failed) throw IOException("dropped")
                            if (pos >= 10_000) {
                                failed = true
                                throw IOException("connection dropped")
                            }
                            val count = minOf(len, 4096, 10_000 - pos, apk.size - pos)
                            System.arraycopy(apk, pos, b, off, count)
                            pos += count
                            return count
                        }
                    }
                },
            ),
        )
        transport.enqueue(
            UpdateEndpoints.apkUrl("1.1.0"),
            FakeResponseSpec(body = apk, contentLength = apk.size.toLong()),
        )
        val fs = FakeUpdateFileSystem(availableSpace = Long.MAX_VALUE)
        val sleepCalls = mutableListOf<Long>()
        val result = newClient(
            transport,
            fs,
            sleeper = UpdateSleeper { millis, _ ->
                sleepCalls.add(millis)
                true
            },
            config = UpdateDownloadConfig(maxAttempts = 2, retryDelayMs = 77),
        ).downloadApk(
            signedMetadata = metadata,
            directory = directory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )

        assertTrue(result is UpdateDownloadResult.Completed)
        val finalFile = (result as UpdateDownloadResult.Completed).file
        assertArrayEquals(apk, finalFile.readBytes())
        assertEquals(2, transport.requests.size)
        assertEquals(listOf(77L), sleepCalls)
        assertEquals(2, fs.createdTempFiles.size)
        assertFalse(fs.createdTempFiles[0].exists())
        assertFalse(fs.createdTempFiles[1].exists())
        assertEquals(1, fs.atomicMoves.size)
        val remainingFiles = directory.listFiles()!!.map { it.name }
        assertEquals(listOf(finalFile.name), remainingFiles)
        assertEquals(2, transport.closedResponses.count { it == 200 })
    }

    @Test
    fun artifactHookRejectionAndStorageFailuresCleanTempAndPreserveExistingArtifact() {
        val directory = tempFolder.newFolder("artifact-reject")
        val existing = File(directory, "Masach-1.1.0.apk")
        val sentinel = "existing".toByteArray()
        existing.writeBytes(sentinel)
        val apk = ByteArray(32) { it.toByte() }
        val metadata = signedMetadata(apk)
        val transport = newTransport()
        transport.enqueue(UpdateEndpoints.apkUrl("1.1.0"), FakeResponseSpec(body = apk))
        val fs = FakeUpdateFileSystem(availableSpace = Long.MAX_VALUE)
        val rejected = newClient(transport, fs).downloadApk(
            signedMetadata = metadata,
            directory = directory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = { _, _, _ -> false },
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertEquals(
            UpdateDownloadResult.Failed(UpdateFailure.ArtifactRejected),
            rejected,
        )
        assertArrayEquals(sentinel, existing.readBytes())
        assertTrue(fs.atomicMoves.isEmpty())
        assertFalse(fs.createdTempFiles.single().exists())
        assertTrue(directory.listFiles()!!.none { it.name.endsWith(".staging.apk") })

        val createTempTransport = newTransport()
        val createTempFs = FakeUpdateFileSystem(
            availableSpace = Long.MAX_VALUE,
            failCreateTemp = true,
        )
        val createTempResult = newClient(createTempTransport, createTempFs).downloadApk(
            signedMetadata = metadata,
            directory = tempFolder.newFolder("create-temp-fail"),
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertEquals(
            UpdateDownloadResult.Failed(UpdateFailure.Storage(StorageOperation.CREATE_TEMP_FILE)),
            createTempResult,
        )
        assertTrue(createTempTransport.requests.isEmpty())

        val atomicDirectory = tempFolder.newFolder("atomic-fail")
        val atomicExisting = File(atomicDirectory, "Masach-1.1.0.apk")
        atomicExisting.writeBytes(sentinel)
        val atomicTransport = newTransport()
        atomicTransport.enqueue(UpdateEndpoints.apkUrl("1.1.0"), FakeResponseSpec(body = apk))
        val atomicFs = FakeUpdateFileSystem(
            availableSpace = Long.MAX_VALUE,
            failAtomicMove = true,
        )
        val atomicResult = newClient(atomicTransport, atomicFs).downloadApk(
            signedMetadata = metadata,
            directory = atomicDirectory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertEquals(
            UpdateDownloadResult.Failed(UpdateFailure.Storage(StorageOperation.ATOMIC_MOVE)),
            atomicResult,
        )
        assertArrayEquals(sentinel, atomicExisting.readBytes())
        assertFalse(atomicFs.createdTempFiles.single().exists())
        assertTrue(atomicDirectory.listFiles()!!.none { it.name.endsWith(".staging.apk") })

        val notDirectory = tempFolder.newFile("not-a-directory")
        val directoryTransport = newTransport()
        val directoryResult = newClient(directoryTransport).downloadApk(
            signedMetadata = metadata,
            directory = notDirectory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = acceptingApkVerifier,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        assertEquals(
            UpdateDownloadResult.Failed(UpdateFailure.Storage(StorageOperation.DIRECTORY_UNAVAILABLE)),
            directoryResult,
        )
        assertTrue(directoryTransport.requests.isEmpty())
    }

    @Test
    fun checkUsesCheckLatestReleaseWithRealCodeNameAndInstalledArtifactHash() {
        val apk = "apk".toByteArray()
        val signed = signedMetadata(apk)
        val signedBytes = signed.metadataBytes()
        val signatureBytes = signed.signatureBytes()
        val releases = releasesJson(TestRelease("tv-v1.1.0"))
        val apkHash = sha256Hex(apk)

        fun checkWith(identity: InstalledUpdateIdentity): UpdateCheckResult {
            val transport = newTransport()
            enqueueValidCheck(transport, releases, "1.1.0", signedBytes, signatureBytes)
            return newClient(transport).checkForUpdate(
                installed = identity,
                deviceApi = 28,
                nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
            )
        }

        val current = checkWith(installed(2, "1.1.0", apkHash))
        assertTrue(current is UpdateCheckResult.Current)
        assertEquals(signed, (current as UpdateCheckResult.Current).signedMetadata)

        assertRejectedContains(
            checkWith(installed(2, "1.0.0", apkHash)),
            UpdateFailure.VerificationRejected(
                UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH,
            ),
        )
        assertRejectedContains(
            checkWith(installed(2, "1.1.0", "f".repeat(64))),
            UpdateFailure.VerificationRejected(
                UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH,
            ),
        )
        assertRejectedContains(
            checkWith(installed(3, "1.1.0", apkHash)),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.VERSION_NOT_NEWER),
        )
        val newer = checkWith(installed(1, "0.9.0", "f".repeat(64)))
        assertTrue(newer is UpdateCheckResult.Available)
        assertEquals(signed, (newer as UpdateCheckResult.Available).signedMetadata)
    }

    @Test
    fun signedMetadataMakesDefensiveCopiesAtEveryBoundary() {
        val apk = "apk".toByteArray()
        val (json, signature) = metadataFor(apk)
        val originalJson = json.copyOf()
        val originalSignature = signature.copyOf()
        val signed = SignedUpdateMetadata(json, signature)
        json[0] = (json[0].toInt() xor 1).toByte()
        signature[0] = (signature[0].toInt() xor 1).toByte()
        assertArrayEquals(originalJson, signed.metadataBytes())
        assertArrayEquals(originalSignature, signed.signatureBytes())

        val handedOutMetadata = signed.metadataBytes()
        val handedOutSignature = signed.signatureBytes()
        handedOutMetadata[0] = (handedOutMetadata[0].toInt() xor 1).toByte()
        handedOutSignature[0] = (handedOutSignature[0].toInt() xor 1).toByte()
        assertArrayEquals(originalJson, signed.metadataBytes())
        assertArrayEquals(originalSignature, signed.signatureBytes())

        val transport = newTransport()
        val releases = releasesJson(TestRelease("tv-v1.1.0"))
        enqueueValidCheck(transport, releases, "1.1.0", originalJson, originalSignature)
        val result = newClient(transport).checkForUpdate(
            installed = installed(1),
            deviceApi = 28,
            nowEpochSeconds = VF.DEFAULT_NOW_EPOCH_SECONDS,
        )
        val available = result as UpdateCheckResult.Available
        assertArrayEquals(originalJson, available.signedMetadata.metadataBytes())
        assertArrayEquals(originalSignature, available.signedMetadata.signatureBytes())
    }

    @Test
    fun downloadReverifiesSignedBytesBeforePromotionAndPreservesExistingArtifact() {
        val directory = tempFolder.newFolder("reverify-before-promotion")
        val existing = File(directory, "Masach-1.1.0.apk")
        val sentinel = "existing-complete-artifact".toByteArray()
        existing.writeBytes(sentinel)
        val apk = ByteArray(4096) { (it % 251).toByte() }
        val signed = signedMetadata(apk)
        val transport = newTransport()
        transport.enqueue(
            UpdateEndpoints.apkUrl("1.1.0"),
            FakeResponseSpec(body = apk, contentLength = apk.size.toLong()),
        )
        val expiry = Instant.parse(VF.DEFAULT_EXPIRES_AT).epochSecond
        val clock = AtomicLong(expiry - 10)
        val fileSystem = FakeUpdateFileSystem(availableSpace = Long.MAX_VALUE)
        val advancingHook = UpdateApkArtifactVerifier { _, _, _ ->
            clock.set(expiry)
            true
        }
        val result = newClient(
            transport,
            fileSystem,
            clock = { clock.get() },
        ).downloadApk(
            signedMetadata = signed,
            directory = directory,
            installed = installed(),
            deviceApi = 28,
            apkVerifier = advancingHook,
            nowEpochSeconds = expiry - 10,
        )

        assertEquals(
            UpdateDownloadResult.Failed(
                UpdateFailure.VerificationRejected(UpdateRejectionReason.EXPIRED),
            ),
            result,
        )
        assertArrayEquals(sentinel, existing.readBytes())
        assertTrue(fileSystem.atomicMoves.isEmpty())
        assertFalse(fileSystem.createdTempFiles.single().exists())
        assertTrue(directory.listFiles()!!.none { it.name.endsWith(".staging.apk") })
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun downloadRejectsInvalidExpiredWrongKeyAndUriSignedMetadataBeforeNetwork() {
        val apk = ByteArray(32) { it.toByte() }
        val directory = tempFolder.newFolder("invalid-metadata")
        val transport = newTransport()
        val client = newClient(transport)
        val apkHash = sha256Hex(apk)

        fun assertDownloadRejected(
            signed: SignedUpdateMetadata,
            expected: UpdateFailure,
            identity: InstalledUpdateIdentity = installed(),
            deviceApi: Int = 28,
            nowEpochSeconds: Long = VF.DEFAULT_NOW_EPOCH_SECONDS,
        ) {
            assertEquals(
                UpdateDownloadResult.Failed(expected),
                client.downloadApk(
                    signedMetadata = signed,
                    directory = directory,
                    installed = identity,
                    deviceApi = deviceApi,
                    apkVerifier = acceptingApkVerifier,
                    nowEpochSeconds = nowEpochSeconds,
                ),
            )
        }

        assertDownloadRejected(
            signedMetadataFor(apk, url = "https://example.com/Masach-1.1.0.apk"),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.INVALID_URL),
        )
        assertDownloadRejected(
            signedMetadataFor(apk, packageName = VF.DEFAULT_PACKAGE + ".debug"),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.UNSUPPORTED_PACKAGE),
        )
        assertDownloadRejected(
            signedMetadataFor(apk, channel = "beta"),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.UNSUPPORTED_CHANNEL),
        )
        assertDownloadRejected(
            signedMetadataFor(apk, expiresAt = VF.DEFAULT_EXPIRES_AT),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.EXPIRED),
            nowEpochSeconds = Instant.parse(VF.DEFAULT_EXPIRES_AT).epochSecond,
        )
        assertDownloadRejected(
            signedMetadataFor(apk, keyId = "other-key-1"),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.KEY_ID_MISMATCH),
        )
        val valid = signedMetadata(apk)
        val badSignature = valid.signatureBytes().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }
        assertDownloadRejected(
            SignedUpdateMetadata(valid.metadataBytes(), badSignature),
            UpdateFailure.VerificationRejected(UpdateRejectionReason.INVALID_SIGNATURE),
        )
        assertDownloadRejected(
            valid,
            UpdateFailure.VerificationRejected(UpdateRejectionReason.VERSION_NOT_NEWER),
            identity = installed(2, "1.1.0", apkHash),
        )
        assertDownloadRejected(
            valid,
            UpdateFailure.VerificationRejected(UpdateRejectionReason.DEVICE_API_TOO_LOW),
            deviceApi = 27,
        )
        assertTrue(transport.requests.isEmpty())
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun cleanupTemporaryFilesDeletesOnlyClientOwnedStagingFiles() {
        val directory = tempFolder.newFolder("cleanup")
        val ownedOne = File(directory, ".masach-update-123.staging.apk")
        val ownedTwo = File(directory, ".masach-update-old.staging.apk")
        val otherPart = File(directory, "unrelated.part")
        val otherStaging = File(directory, "unrelated.staging.apk")
        val artifact = File(directory, "Masach-1.1.0.apk")
        ownedOne.writeText("1")
        ownedTwo.writeText("2")
        otherPart.writeText("3")
        otherStaging.writeText("4")
        artifact.writeText("5")

        val client = newClient(newTransport())
        val deleted = client.cleanupTemporaryFiles(directory)

        assertEquals(2, deleted)
        assertFalse(ownedOne.exists())
        assertFalse(ownedTwo.exists())
        assertTrue(otherPart.exists())
        assertTrue(otherStaging.exists())
        assertTrue(artifact.exists())
    }

    private companion object {
        val sharedKey by lazy { VF.ephemeralKey() }
    }
}
