package io.github.davidrotner.masach.update.verification

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant

/**
 * Ephemeral test-only RSA keypair and metadata builder. No production key,
 * credential or fixed private key is stored in the repository.
 */
internal object UpdateVerificationTestFixtures {
    const val DEFAULT_KEY_ID = "tv-update-test-1"
    const val DEFAULT_PACKAGE = "io.github.davidrotner.masach"
    const val DEFAULT_REPOSITORY = "davidrotner/masach-launcher"
    const val DEFAULT_VERSION_NAME = "1.1.0"
    const val DEFAULT_VERSION_CODE = 2
    const val DEFAULT_MIN_API = 28
    const val DEFAULT_SIZE_BYTES = 2_120_000L
    const val DEFAULT_SHA256 =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    const val DEFAULT_EXPIRES_AT = "2027-01-15T00:00:00Z"
    val DEFAULT_NOW_EPOCH_SECONDS: Long = Instant.parse("2027-01-14T00:00:00Z").epochSecond

    data class EphemeralReleaseKey(
        val keyPair: KeyPair,
        val trustAnchor: UpdateTrustAnchor,
        val keyId: String,
    ) {
        fun sign(metadataBytes: ByteArray): ByteArray {
            val signer = Signature.getInstance(UpdateMetadataVerifier.SIGNATURE_ALGORITHM)
            signer.initSign(keyPair.private)
            signer.update(metadataBytes)
            return signer.sign()
        }
    }

    fun ephemeralKey(
        keyId: String = DEFAULT_KEY_ID,
        rsaBits: Int = 2048,
    ): EphemeralReleaseKey {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(rsaBits)
        val keyPair = generator.generateKeyPair()
        return EphemeralReleaseKey(
            keyPair = keyPair,
            trustAnchor = UpdateTrustAnchor.fromPublicKey(keyId, keyPair.public),
            keyId = keyId,
        )
    }

    fun officialUrl(versionName: String): String =
        "https://github.com/$DEFAULT_REPOSITORY/releases/download/tv-v$versionName/" +
            "Masach-$versionName.apk"

    fun canonicalJson(
        schema: Int = 1,
        product: String = "tv",
        packageName: String = DEFAULT_PACKAGE,
        channel: String = "stable",
        versionCode: Int = DEFAULT_VERSION_CODE,
        versionName: String = DEFAULT_VERSION_NAME,
        minApi: Int = DEFAULT_MIN_API,
        sizeBytes: Long = DEFAULT_SIZE_BYTES,
        sha256: String = DEFAULT_SHA256,
        expiresAt: String = DEFAULT_EXPIRES_AT,
        repository: String = DEFAULT_REPOSITORY,
        protocol: String = "https",
        url: String? = null,
        keyId: String = DEFAULT_KEY_ID,
    ): ByteArray {
        val actualUrl = url ?: officialUrl(versionName)
        val json = "{" +
            "\"schema\":$schema," +
            "\"product\":\"$product\"," +
            "\"package\":\"$packageName\"," +
            "\"channel\":\"$channel\"," +
            "\"versionCode\":$versionCode," +
            "\"versionName\":\"$versionName\"," +
            "\"minApi\":$minApi," +
            "\"sizeBytes\":$sizeBytes," +
            "\"sha256\":\"$sha256\"," +
            "\"expiresAt\":\"$expiresAt\"," +
            "\"repository\":\"$repository\"," +
            "\"protocol\":\"$protocol\"," +
            "\"url\":\"$actualUrl\"," +
            "\"keyId\":\"$keyId\"" +
            "}"
        return json.toByteArray(Charsets.UTF_8)
    }
}
