package io.github.davidrotner.masach.update.verification

import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_EXPIRES_AT
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_KEY_ID
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.DEFAULT_NOW_EPOCH_SECONDS
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.canonicalJson
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.ephemeralKey
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures.officialUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.time.Instant

class UpdateMetadataVerificationTest {

    private fun verifySigned(
        metadata: ByteArray,
        signature: ByteArray = key.sign(metadata),
        anchor: UpdateTrustAnchor? = key.trustAnchor,
        installedVersionCode: Int = 1,
        deviceApi: Int = 28,
        nowEpochSeconds: Long = DEFAULT_NOW_EPOCH_SECONDS,
    ): UpdateVerificationResult = UpdateMetadataVerifier(anchor).verify(
        metadataBytes = metadata,
        signatureBytes = signature,
        installedVersionCode = installedVersionCode,
        deviceApi = deviceApi,
        nowEpochSeconds = nowEpochSeconds,
    )

    private fun assertRejected(
        expected: UpdateRejectionReason,
        metadata: ByteArray,
        signature: ByteArray = key.sign(metadata),
        anchor: UpdateTrustAnchor? = key.trustAnchor,
        installedVersionCode: Int = 1,
        deviceApi: Int = 28,
        nowEpochSeconds: Long = DEFAULT_NOW_EPOCH_SECONDS,
    ) {
        assertEquals(
            UpdateVerificationResult.Rejected(expected),
            verifySigned(
                metadata = metadata,
                signature = signature,
                anchor = anchor,
                installedVersionCode = installedVersionCode,
                deviceApi = deviceApi,
                nowEpochSeconds = nowEpochSeconds,
            ),
        )
    }

    @Test
    fun validSignedMetadataIsVerifiedWithAllFields() {
        val result = verifySigned(canonicalJson())
        assertTrue(result is UpdateVerificationResult.Verified)
        val metadata = (result as UpdateVerificationResult.Verified).metadata
        assertEquals(1, metadata.schema)
        assertEquals("tv", metadata.product)
        assertEquals("io.github.davidrotner.masach", metadata.packageName)
        assertEquals("stable", metadata.channel)
        assertEquals(2, metadata.versionCode)
        assertEquals("1.1.0", metadata.versionName)
        assertEquals(28, metadata.minApi)
        assertEquals(2_120_000L, metadata.sizeBytes)
        assertEquals(UpdateVerificationTestFixtures.DEFAULT_SHA256, metadata.sha256)
        assertEquals(DEFAULT_EXPIRES_AT, metadata.expiresAt)
        assertEquals("davidrotner/masach-launcher", metadata.repository)
        assertEquals("https", metadata.protocol)
        assertEquals(officialUrl("1.1.0"), metadata.url)
        assertEquals(DEFAULT_KEY_ID, metadata.keyId)
    }

    @Test
    fun missingTrustAnchorFailsClosed() {
        assertRejected(
            UpdateRejectionReason.MISSING_TRUST_ANCHOR,
            canonicalJson(),
            anchor = null,
        )
    }

    @Test
    fun trustAnchorValidationRejectsWeakMalformedAndBadKeyIds() {
        val weakPair = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        assertThrows(IllegalArgumentException::class.java) {
            UpdateTrustAnchor.fromPublicKey("test-key", weakPair.public)
        }
        assertNull(UpdateTrustAnchor.fromSpkiDer("test-key", weakPair.public.encoded))
        assertNull(UpdateTrustAnchor.fromSpkiDer("test-key", ByteArray(0)))
        assertNull(UpdateTrustAnchor.fromSpkiDer("test-key", byteArrayOf(1, 2, 3)))
        assertNull(UpdateTrustAnchor.fromSpkiDer("test-key", ByteArray(4097) { 1 }))
        assertThrows(IllegalArgumentException::class.java) {
            UpdateTrustAnchor.fromPublicKey("UPPER", key.keyPair.public)
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateTrustAnchor.fromPublicKey("a".repeat(33), key.keyPair.public)
        }

        val parsed = UpdateTrustAnchor.fromSpkiDer(DEFAULT_KEY_ID, key.keyPair.public.encoded)
        assertNotNull(parsed)
        val result = verifySigned(canonicalJson(), anchor = parsed)
        assertTrue(result is UpdateVerificationResult.Verified)
        assertEquals(256, key.trustAnchor.signatureLengthBytes)
    }

    @Test
    fun signatureCoversExactBytesAndRejectsTampering() {
        val metadata = canonicalJson()
        val signature = key.sign(metadata)
        assertTrue(verifySigned(metadata, signature) is UpdateVerificationResult.Verified)

        val tamperedMetadata = metadata.copyOf()
        tamperedMetadata[tamperedMetadata.size - 2] = '3'.code.toByte()
        assertRejected(UpdateRejectionReason.INVALID_SIGNATURE, tamperedMetadata, signature)

        val tamperedSignature = signature.copyOf()
        tamperedSignature[0] = (tamperedSignature[0].toInt() xor 1).toByte()
        assertRejected(UpdateRejectionReason.INVALID_SIGNATURE, metadata, tamperedSignature)

        val padded = metadata + "\n".toByteArray(Charsets.UTF_8)
        assertRejected(UpdateRejectionReason.INVALID_SIGNATURE, padded, signature)
        assertTrue(verifySigned(padded, key.sign(padded)) is UpdateVerificationResult.Verified)
    }

    @Test
    fun malformedMetadataIsNeverParsedBeforeSignatureVerification() {
        val malformed = "{not valid json".toByteArray(Charsets.UTF_8)
        val randomSignature = ByteArray(key.trustAnchor.signatureLengthBytes)
        assertRejected(
            UpdateRejectionReason.INVALID_SIGNATURE,
            malformed,
            signature = randomSignature,
        )
        assertRejected(
            UpdateRejectionReason.MALFORMED_METADATA,
            malformed,
            signature = key.sign(malformed),
        )
    }

    @Test
    fun signatureFromAnotherKeyIsRejected() {
        val otherKey = ephemeralKey()
        val metadata = canonicalJson()
        assertRejected(
            UpdateRejectionReason.INVALID_SIGNATURE,
            metadata,
            signature = otherKey.sign(metadata),
        )
    }

    @Test
    fun signatureLengthMustMatchTrustAnchorModulus() {
        val metadata = canonicalJson()
        assertRejected(
            UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
            metadata,
            signature = ByteArray(0),
        )
        assertRejected(
            UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
            metadata,
            signature = ByteArray(255),
        )
        assertRejected(
            UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
            metadata,
            signature = ByteArray(257),
        )
    }

    @Test
    fun keyIdMustMatchTrustAnchorAndContractFormat() {
        assertRejected(
            UpdateRejectionReason.KEY_ID_MISMATCH,
            canonicalJson(keyId = "tv-update-test-2"),
        )
        assertRejected(
            UpdateRejectionReason.INVALID_KEY_ID,
            canonicalJson(keyId = "Bad_Key"),
        )
        assertRejected(
            UpdateRejectionReason.INVALID_KEY_ID,
            canonicalJson(keyId = "a".repeat(33)),
        )
    }

    @Test
    fun identityFieldsMustMatchStableTvContract() {
        assertRejected(
            UpdateRejectionReason.UNSUPPORTED_SCHEMA,
            canonicalJson(schema = 2),
        )
        assertRejected(
            UpdateRejectionReason.UNSUPPORTED_PRODUCT,
            canonicalJson(product = "hub"),
        )
        assertRejected(
            UpdateRejectionReason.UNSUPPORTED_PACKAGE,
            canonicalJson(packageName = "io.github.davidrotner.masach.debug"),
        )
        assertRejected(
            UpdateRejectionReason.UNSUPPORTED_CHANNEL,
            canonicalJson(channel = "beta"),
        )
        assertRejected(
            UpdateRejectionReason.UNSUPPORTED_REPOSITORY,
            canonicalJson(repository = "someone/masach-launcher"),
        )
        assertRejected(
            UpdateRejectionReason.UNSUPPORTED_PROTOCOL,
            canonicalJson(protocol = "http"),
        )
    }

    @Test
    fun versionNameMustBeStableSemverWithoutPrereleaseOrLeadingZeros() {
        val invalidNames = listOf(
            "1.1",
            "1.1.0.0",
            "01.1.0",
            "1.01.0",
            "1.1.00",
            "1.1.0-beta",
            "1.1.0+build",
            "1.1.0-rc.1",
            "v1.1.0",
            "1..0",
            "",
            "1.1.1000000000",
        )
        invalidNames.forEach { name ->
            assertRejected(
                UpdateRejectionReason.INVALID_VERSION_NAME,
                canonicalJson(versionName = name),
            )
        }
    }

    @Test
    fun versionCodeMustIncreaseAndRejectRollbackOrInvalidRange() {
        assertRejected(
            UpdateRejectionReason.VERSION_NOT_NEWER,
            canonicalJson(versionCode = 2),
            installedVersionCode = 2,
        )
        assertRejected(
            UpdateRejectionReason.VERSION_NOT_NEWER,
            canonicalJson(versionCode = 1),
            installedVersionCode = 2,
        )
        assertTrue(
            verifySigned(canonicalJson(versionCode = 3), installedVersionCode = 2) is
                UpdateVerificationResult.Verified
        )
        assertRejected(
            UpdateRejectionReason.INVALID_VERSION_CODE,
            canonicalJson(versionCode = 0),
        )
        assertRejected(
            UpdateRejectionReason.INVALID_VERSION_CODE,
            canonicalJson(versionCode = 2_100_000_001),
        )
    }

    @Test
    fun minApiMustBeSupportedAndNotAboveDevice() {
        assertRejected(UpdateRejectionReason.INVALID_MIN_API, canonicalJson(minApi = 27))
        assertRejected(UpdateRejectionReason.INVALID_MIN_API, canonicalJson(minApi = 35))
        assertRejected(
            UpdateRejectionReason.DEVICE_API_TOO_LOW,
            canonicalJson(minApi = 34),
            deviceApi = 28,
        )
        assertTrue(
            verifySigned(canonicalJson(minApi = 34), deviceApi = 34) is
                UpdateVerificationResult.Verified
        )
    }

    @Test
    fun sizeBytesMustBeWithinContractLimits() {
        assertRejected(UpdateRejectionReason.INVALID_SIZE, canonicalJson(sizeBytes = 0))
        assertRejected(
            UpdateRejectionReason.INVALID_SIZE,
            canonicalJson(sizeBytes = UpdateMetadataVerifier.MAX_APK_BYTES + 1),
        )
        assertTrue(
            verifySigned(canonicalJson(sizeBytes = UpdateMetadataVerifier.MAX_APK_BYTES)) is
                UpdateVerificationResult.Verified
        )
    }

    @Test
    fun sha256MustBeLowercaseSixtyFourHexCharacters() {
        val invalidHashes = listOf(
            "",
            "a".repeat(63),
            "a".repeat(65),
            UpdateVerificationTestFixtures.DEFAULT_SHA256.uppercase(),
            "g".repeat(64),
            "a".repeat(62) + "  ",
            "a".repeat(62) + "zz",
        )
        invalidHashes.forEach { hash ->
            assertRejected(
                UpdateRejectionReason.INVALID_SHA256,
                canonicalJson(sha256 = hash),
            )
        }
        assertTrue(
            verifySigned(canonicalJson(sha256 = "0".repeat(64))) is
                UpdateVerificationResult.Verified
        )
    }

    @Test
    fun urlMustBeExactOfficialStableReleaseUrl() {
        val invalidUrls = listOf(
            "http://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk",
            "https://github.com/someone/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk",
            "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.1/Masach-1.1.0.apk",
            "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.1.apk",
            "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk?x=1",
            "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk#frag",
            "https://user@github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk",
            "https://github.com:443/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk",
            "https://GITHUB.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk",
            "https://github.com/davidrotner/masach-launcher/releases/tag/tv-v1.1.0",
            "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/Masach-1.1.0.apk/",
            "https://github.com/davidrotner/masach-launcher/releases/download/tv-v1.1.0/../Masach-1.1.0.apk",
            "",
        )
        invalidUrls.forEach { url ->
            assertRejected(
                UpdateRejectionReason.INVALID_URL,
                canonicalJson(url = url),
            )
        }
    }

    @Test
    fun expiryMustBeStrictUtcAndInTheFuture() {
        val expiresSeconds = Instant.parse(DEFAULT_EXPIRES_AT).epochSecond
        assertRejected(
            UpdateRejectionReason.EXPIRED,
            canonicalJson(expiresAt = DEFAULT_EXPIRES_AT),
            nowEpochSeconds = expiresSeconds,
        )
        assertRejected(
            UpdateRejectionReason.EXPIRED,
            canonicalJson(expiresAt = DEFAULT_EXPIRES_AT),
            nowEpochSeconds = expiresSeconds + 1,
        )
        assertTrue(
            verifySigned(
                canonicalJson(expiresAt = DEFAULT_EXPIRES_AT),
                nowEpochSeconds = expiresSeconds - 1,
            ) is UpdateVerificationResult.Verified
        )

        val invalidExpiries = listOf(
            "2027-01-15",
            "2027-01-15T00:00:00+00:00",
            "2027-01-15T00:00:00.000Z",
            "2027-01-15t00:00:00Z",
            "2027-02-30T00:00:00Z",
            "2027-13-01T00:00:00Z",
            "2027-01-15T24:00:00Z",
            "2027-01-15T00:00:60Z",
            " 2027-01-15T00:00:00Z",
            "2027-01-15T00:00:00Z ",
            "",
        )
        invalidExpiries.forEach { expiry ->
            assertRejected(
                UpdateRejectionReason.INVALID_EXPIRY,
                canonicalJson(expiresAt = expiry),
            )
        }
    }

    @Test
    fun validBoundaryMetadataIsAccepted() {
        val metadata = canonicalJson(
            versionCode = UpdateMetadataVerifier.MAX_VERSION_CODE,
            versionName = "999999999.999999999.999999999",
            minApi = 34,
            sizeBytes = UpdateMetadataVerifier.MAX_APK_BYTES,
            expiresAt = "2099-12-31T23:59:59Z",
        )
        val result = verifySigned(
            metadata,
            installedVersionCode = UpdateMetadataVerifier.MAX_VERSION_CODE - 1,
            deviceApi = 34,
        )
        assertTrue(result is UpdateVerificationResult.Verified)
    }

    @Test
    fun metadataSizeLimitIsInclusiveAndRejectsEmptyOrOversizeBytes() {
        val canonical = canonicalJson()
        val padded = canonical + ByteArray(UpdateMetadataVerifier.MAX_METADATA_BYTES - canonical.size) {
            ' '.code.toByte()
        }
        assertEquals(UpdateMetadataVerifier.MAX_METADATA_BYTES, padded.size)
        assertTrue(verifySigned(padded) is UpdateVerificationResult.Verified)

        assertRejected(
            UpdateRejectionReason.METADATA_SIZE_INVALID,
            byteArrayOf(),
            signature = ByteArray(key.trustAnchor.signatureLengthBytes),
        )
        assertRejected(
            UpdateRejectionReason.METADATA_SIZE_INVALID,
            padded + " ".toByteArray(Charsets.UTF_8),
            signature = ByteArray(key.trustAnchor.signatureLengthBytes),
        )
    }

    @Test
    fun supportedWhitespaceAndFieldOrderDoNotChangeParsedMetadata() {
        val base = canonicalJson().decodeToString()
        val pretty = "{\n  " +
            base.removePrefix("{").removeSuffix("}")
                .split(",")
                .joinToString(",\n  ") +
            "\n}\n"
        val prettyBytes = pretty.toByteArray(Charsets.UTF_8)
        assertTrue(verifySigned(prettyBytes) is UpdateVerificationResult.Verified)

        val reordered = "{" +
            "\"keyId\":\"$DEFAULT_KEY_ID\"," +
            "\"url\":\"${officialUrl("1.1.0")}\"," +
            "\"protocol\":\"https\"," +
            "\"repository\":\"davidrotner/masach-launcher\"," +
            "\"expiresAt\":\"$DEFAULT_EXPIRES_AT\"," +
            "\"sha256\":\"${UpdateVerificationTestFixtures.DEFAULT_SHA256}\"," +
            "\"sizeBytes\":2120000," +
            "\"minApi\":28," +
            "\"versionName\":\"1.1.0\"," +
            "\"versionCode\":2," +
            "\"channel\":\"stable\"," +
            "\"package\":\"io.github.davidrotner.masach\"," +
            "\"product\":\"tv\"," +
            "\"schema\":1" +
            "}"
        val reorderedBytes = reordered.toByteArray(Charsets.UTF_8)
        assertTrue(verifySigned(reorderedBytes) is UpdateVerificationResult.Verified)
    }

    @Test
    fun malformedOrNonContractJsonIsRejectedEvenWhenSigned() {
        val base = canonicalJson().decodeToString()
        val invalidDocuments = listOf(
            "{}",
            "{",
            base + "x",
            base + ",",
            base + "{}",
            "\uFEFF$base",
            base.replace("\"versionCode\":2", "\"versionCode\":\"2\""),
            base.replace("\"package\":\"io.github.davidrotner.masach\"", "\"package\":7"),
            base.replace("\"versionCode\":2", "\"versionCode\":02"),
            base.replace("\"versionCode\":2", "\"versionCode\":-2"),
            base.replace("\"versionCode\":2", "\"versionCode\":2.0"),
            base.replace("\"sizeBytes\":2120000", "\"sizeBytes\":2e6"),
            base.replace(
                "\"package\":\"io.github.davidrotner.masach\"",
                "\"package\":\"io.github.davidrotner.masach\\u0061\"",
            ),
            base.replace(
                "\"product\":\"tv\"",
                "\"product\":\"t\u0001v\"",
            ),
            base.replace(
                "\"product\":\"tv\"",
                "\"product\":\"t\u00e9\"",
            ),
            base.replace("\"schema\":1,", "\"schema\":1,\"schema\":1,"),
            base.replace("{", "{\"extra\":\"x\","),
            base.replace("\"protocol\":\"https\",", ""),
            base.replace("}", ",\"unknown\":true}"),
            base.replace("\"product\":\"tv\"", "\"product\":[\"tv\"]"),
        )
        invalidDocuments.forEach { document ->
            val bytes = document.toByteArray(Charsets.UTF_8)
            assertRejected(
                UpdateRejectionReason.MALFORMED_METADATA,
                bytes,
                signature = key.sign(bytes),
            )
        }
    }

    companion object {
        private val key = ephemeralKey()
    }
}
