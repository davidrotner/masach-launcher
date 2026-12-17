package io.github.davidrotner.masach.update.verification

import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_EXPIRES_AT
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_KEY_ID
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_NOW_EPOCH_SECONDS
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_SHA256
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_VERSION_CODE
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_VERSION_NAME
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.canonicalJson
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.ephemeralKey
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.officialUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class UpdateLatestReleaseCheckTest {

    private fun checkSigned(
        metadata: ByteArray,
        signature: ByteArray = key.sign(metadata),
        anchor: UpdateTrustAnchor? = key.trustAnchor,
        installedVersionCode: Int = DEFAULT_VERSION_CODE,
        installedVersionName: String = DEFAULT_VERSION_NAME,
        installedArtifactSha256: String? = DEFAULT_SHA256,
        deviceApi: Int = 28,
        nowEpochSeconds: Long = DEFAULT_NOW_EPOCH_SECONDS,
    ): UpdateLatestReleaseResult = UpdateMetadataVerifier(anchor).checkLatestRelease(
        metadataBytes = metadata,
        signatureBytes = signature,
        installedVersionCode = installedVersionCode,
        installedVersionName = installedVersionName,
        deviceApi = deviceApi,
        installedArtifactSha256 = installedArtifactSha256,
        nowEpochSeconds = nowEpochSeconds,
    )

    private fun assertLatestRejected(
        expected: UpdateRejectionReason,
        metadata: ByteArray,
        signature: ByteArray = key.sign(metadata),
        anchor: UpdateTrustAnchor? = key.trustAnchor,
        installedVersionCode: Int = DEFAULT_VERSION_CODE,
        installedVersionName: String = DEFAULT_VERSION_NAME,
        installedArtifactSha256: String? = DEFAULT_SHA256,
        deviceApi: Int = 28,
        nowEpochSeconds: Long = DEFAULT_NOW_EPOCH_SECONDS,
    ) {
        assertEquals(
            UpdateLatestReleaseResult.Rejected(expected),
            checkSigned(
                metadata = metadata,
                signature = signature,
                anchor = anchor,
                installedVersionCode = installedVersionCode,
                installedVersionName = installedVersionName,
                installedArtifactSha256 = installedArtifactSha256,
                deviceApi = deviceApi,
                nowEpochSeconds = nowEpochSeconds,
            ),
        )
    }

    @Test
    fun fullyVerifiedSameCodeNameAndHashIsCurrent() {
        val result = checkSigned(canonicalJson())
        assertTrue(result is UpdateLatestReleaseResult.Current)
        val metadata = (result as UpdateLatestReleaseResult.Current).metadata
        assertEquals(DEFAULT_VERSION_CODE, metadata.versionCode)
        assertEquals(DEFAULT_VERSION_NAME, metadata.versionName)
        assertEquals(DEFAULT_SHA256, metadata.sha256)
        assertEquals(officialUrl(DEFAULT_VERSION_NAME), metadata.url)
        assertEquals(DEFAULT_KEY_ID, metadata.keyId)
    }

    @Test
    fun fullyVerifiedSameCodeAndNameWithoutArtifactHashIsCurrent() {
        val result = checkSigned(canonicalJson(), installedArtifactSha256 = null)
        assertTrue(result is UpdateLatestReleaseResult.Current)
        assertEquals(
            DEFAULT_VERSION_CODE,
            (result as UpdateLatestReleaseResult.Current).metadata.versionCode,
        )
    }

    @Test
    fun strictlyNewerVerifiedVersionIsNewerRegardlessOfInstalledIdentityAndHash() {
        val cases = listOf(
            Triple(1, "1.0.0", "f".repeat(64)),
            Triple(1, "1.0.0", null),
            Triple(1, "9.9.9", "f".repeat(64)),
            Triple(0, DEFAULT_VERSION_NAME, null),
        )
        for ((installedCode, installedName, installedHash) in cases) {
            val result = checkSigned(
                canonicalJson(),
                installedVersionCode = installedCode,
                installedVersionName = installedName,
                installedArtifactSha256 = installedHash,
            )
            assertTrue(result is UpdateLatestReleaseResult.Newer)
            assertEquals(
                DEFAULT_VERSION_CODE,
                (result as UpdateLatestReleaseResult.Newer).metadata.versionCode,
            )
        }
        val higherMetadata = canonicalJson(versionCode = 3, versionName = "1.2.0")
        val newer = checkSigned(
            higherMetadata,
            installedVersionCode = 2,
            installedVersionName = "1.0.0",
            installedArtifactSha256 = "f".repeat(64),
        )
        assertTrue(newer is UpdateLatestReleaseResult.Newer)
        assertEquals("1.2.0", (newer as UpdateLatestReleaseResult.Newer).metadata.versionName)
        assertEquals(3, newer.metadata.versionCode)
    }

    @Test
    fun sameCodeWithMismatchedInstalledVersionNameIsRejectedNotCurrent() {
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH,
            canonicalJson(),
            installedVersionCode = 2,
            installedVersionName = "1.2.0",
            installedArtifactSha256 = DEFAULT_SHA256,
        )
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH,
            canonicalJson(),
            installedVersionCode = 2,
            installedVersionName = "1.0.0",
            installedArtifactSha256 = null,
        )
        val metadataWithOtherName = canonicalJson(versionName = "1.1.1")
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH,
            metadataWithOtherName,
            installedVersionCode = 2,
            installedVersionName = "1.1.0",
            installedArtifactSha256 = DEFAULT_SHA256,
        )
    }

    @Test
    fun sameCodeWithMismatchedInstalledArtifactHashIsRejectedNotCurrent() {
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH,
            canonicalJson(),
            installedVersionCode = 2,
            installedVersionName = "1.1.0",
            installedArtifactSha256 = "f".repeat(64),
        )
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH,
            canonicalJson(),
            installedVersionCode = 2,
            installedVersionName = "1.1.0",
            installedArtifactSha256 = DEFAULT_SHA256.uppercase(),
        )
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH,
            canonicalJson(),
            installedVersionCode = 2,
            installedVersionName = "1.1.0",
            installedArtifactSha256 = "",
        )
    }

    @Test
    fun sameCodeVersionNameMismatchTakesPrecedenceOverArtifactHashMismatch() {
        assertLatestRejected(
            UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH,
            canonicalJson(),
            installedVersionCode = 2,
            installedVersionName = "1.2.0",
            installedArtifactSha256 = "f".repeat(64),
        )
    }

    @Test
    fun olderVersionIsRejectedAsVersionNotNewerAfterFullValidation() {
        assertLatestRejected(
            UpdateRejectionReason.VERSION_NOT_NEWER,
            canonicalJson(),
            installedVersionCode = 3,
            installedVersionName = "1.2.0",
            installedArtifactSha256 = "f".repeat(64),
        )
        assertLatestRejected(
            UpdateRejectionReason.VERSION_NOT_NEWER,
            canonicalJson(versionCode = 1),
            installedVersionCode = 2,
            installedVersionName = DEFAULT_VERSION_NAME,
            installedArtifactSha256 = DEFAULT_SHA256,
        )

        // Full contract validation runs before the older-version decision, so an
        // older document with a later contract violation reports that violation.
        assertLatestRejected(
            UpdateRejectionReason.INVALID_URL,
            canonicalJson(versionCode = 1, url = "https://example.com/Masach-1.1.0.apk"),
            installedVersionCode = 2,
            installedVersionName = DEFAULT_VERSION_NAME,
            installedArtifactSha256 = DEFAULT_SHA256,
        )
        val expirySeconds = Instant.parse(DEFAULT_EXPIRES_AT).epochSecond
        assertLatestRejected(
            UpdateRejectionReason.EXPIRED,
            canonicalJson(versionCode = 1),
            installedVersionCode = 2,
            installedVersionName = DEFAULT_VERSION_NAME,
            installedArtifactSha256 = DEFAULT_SHA256,
            nowEpochSeconds = expirySeconds,
        )
    }

    @Test
    fun equalVersionMetadataIsNotCurrentWhenTamperedMalformedOrWronglySigned() {
        val metadata = canonicalJson()
        val signature = key.sign(metadata)

        assertLatestRejected(
            UpdateRejectionReason.INVALID_SIGNATURE,
            canonicalJson(versionCode = 3),
            signature = signature,
        )
        val tamperedSignature = signature.copyOf()
        tamperedSignature[0] = (tamperedSignature[0].toInt() xor 1).toByte()
        assertLatestRejected(
            UpdateRejectionReason.INVALID_SIGNATURE,
            metadata,
            signature = tamperedSignature,
        )
        val otherKey = ephemeralKey()
        assertLatestRejected(
            UpdateRejectionReason.INVALID_SIGNATURE,
            metadata,
            signature = otherKey.sign(metadata),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
            metadata,
            signature = ByteArray(0),
        )

        val malformed = "{not valid json".toByteArray(Charsets.UTF_8)
        assertLatestRejected(
            UpdateRejectionReason.INVALID_SIGNATURE,
            malformed,
            signature = ByteArray(key.trustAnchor.signatureLengthBytes),
        )
        assertLatestRejected(
            UpdateRejectionReason.MALFORMED_METADATA,
            malformed,
            signature = key.sign(malformed),
        )
        val missingField = metadata.decodeToString()
            .replace("\"protocol\":\"https\",", "")
            .toByteArray(Charsets.UTF_8)
        assertLatestRejected(
            UpdateRejectionReason.MALFORMED_METADATA,
            missingField,
            signature = key.sign(missingField),
        )
    }

    @Test
    fun equalVersionMetadataIsNotCurrentWhenIdentityOrFieldsAreInvalid() {
        assertLatestRejected(UpdateRejectionReason.UNSUPPORTED_SCHEMA, canonicalJson(schema = 2))
        assertLatestRejected(UpdateRejectionReason.UNSUPPORTED_PRODUCT, canonicalJson(product = "hub"))
        assertLatestRejected(
            UpdateRejectionReason.UNSUPPORTED_PACKAGE,
            canonicalJson(packageName = "io.github.davidrotner.masach.debug"),
        )
        assertLatestRejected(UpdateRejectionReason.UNSUPPORTED_CHANNEL, canonicalJson(channel = "beta"))
        assertLatestRejected(
            UpdateRejectionReason.UNSUPPORTED_REPOSITORY,
            canonicalJson(repository = "someone/masach-launcher"),
        )
        assertLatestRejected(
            UpdateRejectionReason.UNSUPPORTED_PROTOCOL,
            canonicalJson(protocol = "http"),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_VERSION_NAME,
            canonicalJson(versionName = "1.1.0-beta"),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_VERSION_CODE,
            canonicalJson(versionCode = 0),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_SIZE,
            canonicalJson(sizeBytes = 0),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_SHA256,
            canonicalJson(sha256 = "A".repeat(64)),
        )
    }

    @Test
    fun equalVersionMetadataIsNotCurrentWhenApiKeyOrIdentityBindingFails() {
        assertLatestRejected(
            UpdateRejectionReason.INVALID_MIN_API,
            canonicalJson(minApi = 27),
            deviceApi = 34,
        )
        assertLatestRejected(
            UpdateRejectionReason.DEVICE_API_TOO_LOW,
            canonicalJson(minApi = 34),
            deviceApi = 28,
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_KEY_ID,
            canonicalJson(keyId = "Bad_Key"),
        )
        assertLatestRejected(
            UpdateRejectionReason.KEY_ID_MISMATCH,
            canonicalJson(keyId = "tv-update-test-2"),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_URL,
            canonicalJson(url = officialUrl("1.1.1")),
        )
    }

    @Test
    fun equalVersionMetadataWithMismatchedInstalledIdentityStillFailsLaterContractChecks() {
        // A mismatched installed name/hash must never short-circuit expiry, API,
        // key or URL validation into an early Current result.
        val mismatchedName = "9.9.9"
        val expirySeconds = Instant.parse(DEFAULT_EXPIRES_AT).epochSecond
        assertLatestRejected(
            UpdateRejectionReason.EXPIRED,
            canonicalJson(),
            installedVersionName = mismatchedName,
            installedArtifactSha256 = "f".repeat(64),
            nowEpochSeconds = expirySeconds,
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_EXPIRY,
            canonicalJson(expiresAt = "2027-02-30T00:00:00Z"),
            installedVersionName = mismatchedName,
            installedArtifactSha256 = "f".repeat(64),
        )
        assertLatestRejected(
            UpdateRejectionReason.DEVICE_API_TOO_LOW,
            canonicalJson(minApi = 34),
            installedVersionName = mismatchedName,
            installedArtifactSha256 = "f".repeat(64),
            deviceApi = 28,
        )
        assertLatestRejected(
            UpdateRejectionReason.KEY_ID_MISMATCH,
            canonicalJson(keyId = "other-key-1"),
            installedVersionName = mismatchedName,
            installedArtifactSha256 = "f".repeat(64),
        )
        assertLatestRejected(
            UpdateRejectionReason.INVALID_URL,
            canonicalJson(url = "https://github.com/davidrotner/masach-launcher/releases/tag/tv-v1.1.0"),
            installedVersionName = mismatchedName,
            installedArtifactSha256 = "f".repeat(64),
        )
    }

    @Test
    fun missingTrustAnchorFailsClosedForLatestCheck() {
        assertLatestRejected(
            UpdateRejectionReason.MISSING_TRUST_ANCHOR,
            canonicalJson(),
            anchor = null,
        )
        assertLatestRejected(
            UpdateRejectionReason.MISSING_TRUST_ANCHOR,
            byteArrayOf(),
            signature = ByteArray(0),
            anchor = null,
        )
    }

    @Test
    fun originalVerifyStillStrictlyRejectsEqualAndOlderCodesForInstallation() {
        val verifier = UpdateMetadataVerifier(key.trustAnchor)
        val metadata = canonicalJson()
        val signature = key.sign(metadata)

        assertEquals(
            UpdateVerificationResult.Rejected(UpdateRejectionReason.VERSION_NOT_NEWER),
            verifier.verify(
                metadataBytes = metadata,
                signatureBytes = signature,
                installedVersionCode = DEFAULT_VERSION_CODE,
                deviceApi = 28,
                nowEpochSeconds = DEFAULT_NOW_EPOCH_SECONDS,
            ),
        )
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateRejectionReason.VERSION_NOT_NEWER),
            verifier.verify(
                metadataBytes = metadata,
                signatureBytes = signature,
                installedVersionCode = DEFAULT_VERSION_CODE + 1,
                deviceApi = 28,
                nowEpochSeconds = DEFAULT_NOW_EPOCH_SECONDS,
            ),
        )
        // The original verify keeps its documented early VERSION_NOT_NEWER
        // precedence for equal/older codes (later contract checks do not run).
        val expirySeconds = Instant.parse(DEFAULT_EXPIRES_AT).epochSecond
        assertEquals(
            UpdateVerificationResult.Rejected(UpdateRejectionReason.VERSION_NOT_NEWER),
            verifier.verify(
                metadataBytes = metadata,
                signatureBytes = signature,
                installedVersionCode = DEFAULT_VERSION_CODE,
                deviceApi = 28,
                nowEpochSeconds = expirySeconds,
            ),
        )
        assertTrue(
            verifier.verify(
                metadataBytes = metadata,
                signatureBytes = signature,
                installedVersionCode = DEFAULT_VERSION_CODE - 1,
                deviceApi = 28,
                nowEpochSeconds = DEFAULT_NOW_EPOCH_SECONDS,
            ) is UpdateVerificationResult.Verified,
        )
    }

    companion object {
        private val key = ephemeralKey()
    }
}
