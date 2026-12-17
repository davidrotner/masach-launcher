package io.github.davidrotner.masach.update.verification

import java.security.GeneralSecurityException
import java.security.Signature
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * Verifies the signed TV stable-release metadata used by R2a.
 *
 * Byte order matters: size and signature are checked first, and metadata is
 * parsed only after the RSA signature over the exact metadata bytes succeeds.
 */
class UpdateMetadataVerifier(
    private val trustAnchor: UpdateTrustAnchor?,
) {

    /**
     * Installation/update verification: rejects equal or older version codes
     * with [UpdateRejectionReason.VERSION_NOT_NEWER] so callers only ever
     * receive metadata that is strictly newer than the installed code.
     */
    fun verify(
        metadataBytes: ByteArray,
        signatureBytes: ByteArray,
        installedVersionCode: Int,
        deviceApi: Int,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): UpdateVerificationResult = verifyMetadata(
        metadataBytes = metadataBytes,
        signatureBytes = signatureBytes,
        installedVersionCode = installedVersionCode,
        deviceApi = deviceApi,
        nowEpochSeconds = nowEpochSeconds,
        rejectNotNewer = true,
    )

    /**
     * Authenticated latest-release check for R2a status displays.
     *
     * Runs the full signature, metadata, expiry, API and identity contract
     * before classifying the verified document as [UpdateLatestReleaseResult.Newer],
     * [UpdateLatestReleaseResult.Current] or [UpdateLatestReleaseResult.Rejected].
     * Equal or older version codes are never returned as [VerifiedUpdateMetadata]
     * by [verify], which remains the strict installation path.
     *
     * [UpdateLatestReleaseResult.Current] requires the exact same versionCode
     * AND versionName as the installed app. When [installedArtifactSha256] is
     * provided (the lowercase SHA-256 of the installed APK), it must also match
     * the signed metadata's sha256.
     */
    fun checkLatestRelease(
        metadataBytes: ByteArray,
        signatureBytes: ByteArray,
        installedVersionCode: Int,
        installedVersionName: String,
        deviceApi: Int,
        installedArtifactSha256: String? = null,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): UpdateLatestReleaseResult {
        val result = verifyMetadata(
            metadataBytes = metadataBytes,
            signatureBytes = signatureBytes,
            installedVersionCode = installedVersionCode,
            deviceApi = deviceApi,
            nowEpochSeconds = nowEpochSeconds,
            rejectNotNewer = false,
        )
        return when (result) {
            is UpdateVerificationResult.Rejected ->
                UpdateLatestReleaseResult.Rejected(result.reason)

            is UpdateVerificationResult.Verified ->
                classifyVerifiedRelease(
                    metadata = result.metadata,
                    installedVersionCode = installedVersionCode,
                    installedVersionName = installedVersionName,
                    installedArtifactSha256 = installedArtifactSha256,
                )
        }
    }

    private fun classifyVerifiedRelease(
        metadata: VerifiedUpdateMetadata,
        installedVersionCode: Int,
        installedVersionName: String,
        installedArtifactSha256: String?,
    ): UpdateLatestReleaseResult = when {
        metadata.versionCode > installedVersionCode ->
            UpdateLatestReleaseResult.Newer(metadata)

        metadata.versionCode < installedVersionCode ->
            rejectedLatest(UpdateRejectionReason.VERSION_NOT_NEWER)

        metadata.versionName != installedVersionName ->
            rejectedLatest(UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH)

        installedArtifactSha256 != null && metadata.sha256 != installedArtifactSha256 ->
            rejectedLatest(UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH)

        else -> UpdateLatestReleaseResult.Current(metadata)
    }

    private fun verifyMetadata(
        metadataBytes: ByteArray,
        signatureBytes: ByteArray,
        installedVersionCode: Int,
        deviceApi: Int,
        nowEpochSeconds: Long,
        rejectNotNewer: Boolean,
    ): UpdateVerificationResult {
        val anchor = trustAnchor ?: return rejected(UpdateRejectionReason.MISSING_TRUST_ANCHOR)

        if (metadataBytes.isEmpty() || metadataBytes.size > MAX_METADATA_BYTES) {
            return rejected(UpdateRejectionReason.METADATA_SIZE_INVALID)
        }
        if (signatureBytes.size != anchor.signatureLengthBytes) {
            return rejected(UpdateRejectionReason.INVALID_SIGNATURE_LENGTH)
        }
        if (!isSignatureValid(anchor, metadataBytes, signatureBytes)) {
            return rejected(UpdateRejectionReason.INVALID_SIGNATURE)
        }

        // Never parse untrusted metadata bytes before the signature check above.
        val fields = FlatJsonParser(metadataBytes).parse()
            ?: return rejected(UpdateRejectionReason.MALFORMED_METADATA)
        if (fields.keys != REQUIRED_FIELDS) {
            return rejected(UpdateRejectionReason.MALFORMED_METADATA)
        }

        val schema = fields.integer("schema")
        val product = fields.text("product")
        val packageName = fields.text("package")
        val channel = fields.text("channel")
        val versionCodeLong = fields.integer("versionCode")
        val versionName = fields.text("versionName")
        val minApiLong = fields.integer("minApi")
        val sizeBytes = fields.integer("sizeBytes")
        val sha256 = fields.text("sha256")
        val expiresAt = fields.text("expiresAt")
        val repository = fields.text("repository")
        val protocol = fields.text("protocol")
        val url = fields.text("url")
        val keyId = fields.text("keyId")
        if (
            schema == null || product == null || packageName == null || channel == null ||
            versionCodeLong == null || versionName == null || minApiLong == null ||
            sizeBytes == null || sha256 == null || expiresAt == null || repository == null ||
            protocol == null || url == null || keyId == null
        ) {
            return rejected(UpdateRejectionReason.MALFORMED_METADATA)
        }

        if (schema != SCHEMA.toLong()) return rejected(UpdateRejectionReason.UNSUPPORTED_SCHEMA)
        if (product != PRODUCT) return rejected(UpdateRejectionReason.UNSUPPORTED_PRODUCT)
        if (packageName != PACKAGE_NAME) return rejected(UpdateRejectionReason.UNSUPPORTED_PACKAGE)
        if (channel != CHANNEL) return rejected(UpdateRejectionReason.UNSUPPORTED_CHANNEL)
        if (repository != REPOSITORY) return rejected(UpdateRejectionReason.UNSUPPORTED_REPOSITORY)
        if (protocol != PROTOCOL) return rejected(UpdateRejectionReason.UNSUPPORTED_PROTOCOL)

        if (!STABLE_VERSION_NAME_REGEX.matches(versionName)) {
            return rejected(UpdateRejectionReason.INVALID_VERSION_NAME)
        }

        if (versionCodeLong !in 1L..MAX_VERSION_CODE.toLong() || versionCodeLong > Int.MAX_VALUE) {
            return rejected(UpdateRejectionReason.INVALID_VERSION_CODE)
        }
        val versionCode = versionCodeLong.toInt()
        if (rejectNotNewer && versionCode <= installedVersionCode) {
            return rejected(UpdateRejectionReason.VERSION_NOT_NEWER)
        }

        if (minApiLong !in MIN_SUPPORTED_API.toLong()..MAX_SUPPORTED_API.toLong()) {
            return rejected(UpdateRejectionReason.INVALID_MIN_API)
        }
        val minApi = minApiLong.toInt()
        if (minApi > deviceApi) {
            return rejected(UpdateRejectionReason.DEVICE_API_TOO_LOW)
        }

        if (sizeBytes !in 1L..MAX_APK_BYTES) {
            return rejected(UpdateRejectionReason.INVALID_SIZE)
        }
        if (!SHA256_REGEX.matches(sha256)) {
            return rejected(UpdateRejectionReason.INVALID_SHA256)
        }
        if (!KEY_ID_REGEX.matches(keyId)) {
            return rejected(UpdateRejectionReason.INVALID_KEY_ID)
        }
        if (keyId != anchor.keyId) {
            return rejected(UpdateRejectionReason.KEY_ID_MISMATCH)
        }

        if (!EXPIRY_REGEX.matches(expiresAt)) {
            return rejected(UpdateRejectionReason.INVALID_EXPIRY)
        }
        val expiresAtEpochSeconds = try {
            Instant.parse(expiresAt).epochSecond
        } catch (_: DateTimeParseException) {
            return rejected(UpdateRejectionReason.INVALID_EXPIRY)
        }
        if (expiresAtEpochSeconds <= nowEpochSeconds) {
            return rejected(UpdateRejectionReason.EXPIRED)
        }

        val expectedUrl = "https://github.com/$REPOSITORY/releases/download/tv-v$versionName/" +
            "Masach-$versionName.apk"
        if (url != expectedUrl) {
            return rejected(UpdateRejectionReason.INVALID_URL)
        }

        return UpdateVerificationResult.Verified(
            VerifiedUpdateMetadata(
                schema = schema.toInt(),
                product = product,
                packageName = packageName,
                channel = channel,
                versionCode = versionCode,
                versionName = versionName,
                minApi = minApi,
                sizeBytes = sizeBytes,
                sha256 = sha256,
                expiresAt = expiresAt,
                repository = repository,
                protocol = protocol,
                url = url,
                keyId = keyId,
            )
        )
    }

    private fun isSignatureValid(
        anchor: UpdateTrustAnchor,
        metadataBytes: ByteArray,
        signatureBytes: ByteArray,
    ): Boolean {
        return try {
            val verifier = Signature.getInstance(SIGNATURE_ALGORITHM)
            verifier.initVerify(anchor.publicKey)
            verifier.update(metadataBytes)
            verifier.verify(signatureBytes)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun rejected(reason: UpdateRejectionReason): UpdateVerificationResult.Rejected =
        UpdateVerificationResult.Rejected(reason)

    private fun rejectedLatest(reason: UpdateRejectionReason): UpdateLatestReleaseResult.Rejected =
        UpdateLatestReleaseResult.Rejected(reason)

    companion object {
        const val SCHEMA = 1
        const val PRODUCT = "tv"
        const val PACKAGE_NAME = "io.github.davidrotner.masach"
        const val CHANNEL = "stable"
        const val REPOSITORY = "davidrotner/masach-launcher"
        const val PROTOCOL = "https"
        const val MIN_SUPPORTED_API = 28
        const val MAX_SUPPORTED_API = 34
        const val MAX_VERSION_CODE = 2_100_000_000
        const val MAX_METADATA_BYTES = 8 * 1024
        const val MAX_APK_BYTES = 64L * 1024L * 1024L
        const val SIGNATURE_ALGORITHM = "SHA256withRSA"

        private val STABLE_VERSION_NAME_REGEX =
            Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})$")
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val KEY_ID_REGEX = Regex(UpdateTrustAnchor.KEY_ID_PATTERN)
        private val EXPIRY_REGEX = Regex(
            "^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])" +
                "T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]Z$",
        )

        private val REQUIRED_FIELDS = setOf(
            "schema",
            "product",
            "package",
            "channel",
            "versionCode",
            "versionName",
            "minApi",
            "sizeBytes",
            "sha256",
            "expiresAt",
            "repository",
            "protocol",
            "url",
            "keyId",
        )
    }
}

private sealed class JsonScalar {
    data class Text(val value: String) : JsonScalar()
    data class Integer(val value: Long) : JsonScalar()
}

private fun Map<String, JsonScalar>.text(name: String): String? =
    (this[name] as? JsonScalar.Text)?.value

private fun Map<String, JsonScalar>.integer(name: String): Long? =
    (this[name] as? JsonScalar.Integer)?.value

/**
 * Flat, strict ASCII JSON parser for the signed contract. Rejects duplicate or
 * escaped keys, unknown value types, leading-zero numbers and trailing bytes.
 */
private class FlatJsonParser(private val bytes: ByteArray) {
    private var pos = 0

    fun parse(): Map<String, JsonScalar>? {
        skipWhitespace()
        if (!expect('{'.code)) return null
        skipWhitespace()
        val fields = LinkedHashMap<String, JsonScalar>()
        if (pos < bytes.size && byteAt(pos) == '}'.code) {
            pos++
            skipWhitespace()
            return if (pos == bytes.size) fields else null
        }
        while (true) {
            skipWhitespace()
            val key = parseString() ?: return null
            if (fields.containsKey(key)) return null
            skipWhitespace()
            if (!expect(':'.code)) return null
            skipWhitespace()
            val value = parseValue() ?: return null
            fields[key] = value
            skipWhitespace()
            if (pos >= bytes.size) return null
            when (byteAt(pos)) {
                ','.code -> pos++
                '}'.code -> {
                    pos++
                    skipWhitespace()
                    return if (pos == bytes.size) fields else null
                }
                else -> return null
            }
        }
    }

    private fun parseValue(): JsonScalar? {
        if (pos >= bytes.size) return null
        return when (byteAt(pos)) {
            '"'.code -> parseString()?.let { JsonScalar.Text(it) }
            in '0'.code..'9'.code -> parseNumber()
            else -> null
        }
    }

    private fun parseString(): String? {
        if (!expect('"'.code)) return null
        val builder = StringBuilder()
        while (pos < bytes.size) {
            val b = byteAt(pos)
            if (b == '"'.code) {
                pos++
                return builder.toString()
            }
            // Contract strings are printable ASCII without escapes or controls.
            if (b < 0x20 || b > 0x7E || b == '\\'.code) return null
            if (builder.length >= MAX_STRING_LENGTH) return null
            builder.append(b.toChar())
            pos++
        }
        return null
    }

    private fun parseNumber(): JsonScalar.Integer? {
        val start = pos
        if (byteAt(pos) == '0'.code) {
            pos++
            if (pos < bytes.size && byteAt(pos) in '0'.code..'9'.code) return null
        } else {
            while (pos < bytes.size && byteAt(pos) in '0'.code..'9'.code) {
                pos++
                if (pos - start > MAX_NUMBER_DIGITS) return null
            }
        }
        val value = String(bytes, start, pos - start, Charsets.US_ASCII).toLongOrNull() ?: return null
        return JsonScalar.Integer(value)
    }

    private fun skipWhitespace() {
        while (pos < bytes.size) {
            when (byteAt(pos)) {
                0x20, 0x09, 0x0A, 0x0D -> pos++
                else -> return
            }
        }
    }

    private fun expect(expected: Int): Boolean {
        if (pos >= bytes.size || byteAt(pos) != expected) return false
        pos++
        return true
    }

    private fun byteAt(index: Int): Int = bytes[index].toInt() and 0xFF

    private companion object {
        const val MAX_STRING_LENGTH = 512
        const val MAX_NUMBER_DIGITS = 10
    }
}
