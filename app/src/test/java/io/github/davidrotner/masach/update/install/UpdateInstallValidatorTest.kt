package io.github.davidrotner.masach.update.install

import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.download.UpdateEndpoints
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures as VF
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant

class UpdateInstallValidatorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val releaseKey by lazy { VF.ephemeralKey() }
    private val otherKey by lazy { VF.ephemeralKey(keyId = "other-key-1") }

    private val privateRoot: File by lazy {
        File(temp.root, "update-downloads").apply { mkdirs() }
    }
    private val fixedNow: Long = Instant.parse("2026-12-16T00:00:00Z").epochSecond

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }

    private fun writePrivateApk(
        content: ByteArray = DEFAULT_APK_BYTES,
        name: String = UpdateInstallPolicy.apkFileName("1.1.0"),
    ): File = File(privateRoot, name).apply { writeBytes(content) }

    private fun signedMetadata(
        apkBytes: ByteArray = DEFAULT_APK_BYTES,
        packageName: String = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        versionCode: Int = 2,
        versionName: String = "1.1.0",
        minApi: Int = 28,
        sizeBytes: Long = apkBytes.size.toLong(),
        sha256: String = sha256(apkBytes),
        expiresAt: String = "2099-01-15T00:00:00Z",
        schema: Int = 1,
        product: String = "tv",
        channel: String = "stable",
        repository: String = "davidrotner/masach-launcher",
        protocol: String = "https",
        url: String? = null,
        keyId: String = releaseKey.keyId,
        signer: VF.EphemeralReleaseKey = releaseKey,
    ): SignedUpdateMetadata {
        val json = VF.canonicalJson(
            schema = schema,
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
        return SignedUpdateMetadata(json, signer.sign(json))
    }

    private fun installed(
        packageName: String = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        versionCode: Long = 1L,
        versionName: String? = "1.0.0",
        signers: List<String> = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
        multiple: Boolean = false,
        malformed: Boolean = false,
    ): InstalledAppIdentity = InstalledAppIdentity(
        packageName = packageName,
        versionCode = versionCode,
        versionName = versionName,
        signerCertificatesSha256 = signers,
        hasMultipleSigners = multiple,
        malformed = malformed,
    )

    private fun snapshot(
        packageName: String? = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        versionCode: Long? = 2L,
        versionName: String? = "1.1.0",
        minSdk: Int? = 28,
        signers: List<String> = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
        multiple: Boolean = false,
        malformed: Boolean = false,
    ): ApkArchiveSnapshot = ApkArchiveSnapshot(
        packageName = packageName,
        versionCode = versionCode,
        versionName = versionName,
        minSdk = minSdk,
        signerCertificatesSha256 = signers,
        hasMultipleSigners = multiple,
        malformed = malformed,
    )

    private fun validate(
        file: File = writePrivateApk(),
        signed: SignedUpdateMetadata = signedMetadata(),
        installed: InstalledAppIdentity = installed(),
        archive: ApkArchiveSnapshot = snapshot(),
        inspector: ApkArchiveInspector = ApkArchiveInspector { archive },
        deviceApi: Int = 28,
        now: Long = fixedNow,
        root: File = privateRoot,
        trustAnchor: UpdateTrustAnchor? = releaseKey.trustAnchor,
    ): InstallValidationResult = UpdateInstallValidator(root, trustAnchor, inspector).validate(
        apkFile = file,
        signedMetadata = signed,
        installed = installed,
        deviceApi = deviceApi,
        nowEpochSeconds = now,
    )

    private fun assertNoStagingFiles(root: File = privateRoot) {
        val leftovers = root.listFiles().orEmpty().filter {
            it.name.startsWith(UpdateInstallPolicy.STAGING_PREFIX)
        }
        assertEquals(emptyList<File>(), leftovers)
    }

    private fun assertRejected(
        expected: InstallRejection,
        result: InstallValidationResult,
        root: File = privateRoot,
    ) {
        assertEquals(InstallValidationResult.Rejected(expected), result)
        assertNoStagingFiles(root)
    }

    @Test
    fun validPrivateApkMatchingSignedMetadataAndInstalledAppIsAcceptedOnPrivateStagingFile() {
        val source = writePrivateApk()
        var inspectedFile: File? = null
        val result = validate(
            file = source,
            inspector = ApkArchiveInspector { file ->
                inspectedFile = file
                assertNotEquals(source, file)
                assertEquals(privateRoot.canonicalFile, file.parentFile!!.canonicalFile)
                assertTrue(file.name.startsWith(UpdateInstallPolicy.STAGING_PREFIX))
                assertTrue(file.name.endsWith(".apk"))
                assertArrayEquals(DEFAULT_APK_BYTES, file.readBytes())
                try {
                    val permissions = Files.getPosixFilePermissions(file.toPath())
                    assertTrue(
                        permissions.none {
                            it.name.startsWith("GROUP") || it.name.startsWith("OTHERS")
                        },
                    )
                } catch (_: UnsupportedOperationException) {
                    // Non-POSIX filesystem in a test environment.
                }
                snapshot()
            },
        )
        assertTrue(result is InstallValidationResult.Valid)
        val apk = (result as InstallValidationResult.Valid).apk
        try {
            assertEquals(source, apk.sourceApkFile)
            assertEquals(inspectedFile, apk.stagingApkFile)
            assertNotEquals(source, apk.stagingApkFile)
            assertTrue(apk.stagingApkFile.exists())
            assertTrue(apk.stagingApkFile.name.endsWith(".apk"))
            assertEquals(1L, apk.installedVersionCode)
            assertEquals(DEFAULT_APK_BYTES.size.toLong(), apk.fileSizeBytes)
            assertEquals(sha256(DEFAULT_APK_BYTES), apk.fileSha256)
            assertEquals(2L, apk.apkVersionCode)
            assertEquals("1.1.0", apk.apkVersionName)
            assertEquals(28, apk.apkMinSdk)
            assertEquals(UpdateInstallPolicy.PRODUCTION_CERT_SHA256, apk.signerCertificateSha256)
            assertEquals(apk.metadata.sha256, apk.fileSha256)
        } finally {
            apk.close()
        }
        assertFalse(apk.stagingApkFile.exists())
        assertTrue(source.exists())
        assertNoStagingFiles()
    }

    @Test
    fun fileOutsidePrivateRootOrNonCanonicalBasenameIsRejected() {
        val outside = File(temp.root, "Masach-1.1.0.apk").apply { writeBytes(DEFAULT_APK_BYTES) }
        assertRejected(InstallRejection.APK_NOT_PRIVATE, validate(file = outside))

        val nonCanonical = writePrivateApk(name = "Masach-1.1.0.apk.copy")
        assertRejected(InstallRejection.APK_NOT_PRIVATE, validate(file = nonCanonical))

        val nestedDir = File(privateRoot, "nested").apply { mkdirs() }
        val nested = File(nestedDir, "Masach-1.1.0.apk").apply { writeBytes(DEFAULT_APK_BYTES) }
        assertRejected(InstallRejection.APK_NOT_PRIVATE, validate(file = nested))
    }

    @Test
    fun symlinkInsidePrivateRootIsRejected() {
        val outside = File(temp.root, "outside.apk").apply { writeBytes(DEFAULT_APK_BYTES) }
        val link = File(privateRoot, UpdateInstallPolicy.apkFileName("1.1.0")).toPath()
        Files.createSymbolicLink(link, outside.toPath())
        assertRejected(InstallRejection.APK_NOT_PRIVATE, validate(file = link.toFile()))
    }

    @Test
    fun missingOrDirectoryFileIsRejected() {
        assertRejected(
            InstallRejection.APK_NOT_REGULAR_FILE,
            validate(file = File(privateRoot, UpdateInstallPolicy.apkFileName("1.1.0"))),
        )
        val directory = File(privateRoot, UpdateInstallPolicy.apkFileName("1.1.0")).apply { mkdirs() }
        assertRejected(InstallRejection.APK_NOT_REGULAR_FILE, validate(file = directory))
    }

    @Test
    fun emptyFileIsRejectedBySizeGate() {
        val empty = writePrivateApk(content = byteArrayOf())
        assertRejected(InstallRejection.APK_SIZE_OUT_OF_RANGE, validate(file = empty))
    }

    @Test
    fun tamperedFileOfSameSizeFailsExactSha256() {
        val tampered = DEFAULT_APK_BYTES.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        assertRejected(
            InstallRejection.APK_SHA256_MISMATCH,
            validate(file = writePrivateApk(content = tampered)),
        )
    }

    @Test
    fun fileSizeMustMatchMetadataExactly() {
        assertRejected(
            InstallRejection.APK_SIZE_MISMATCH,
            validate(signed = signedMetadata(sizeBytes = DEFAULT_APK_BYTES.size.toLong() + 1)),
        )
    }

    @Test
    fun metadataMustBeSignedAndContractWellFormed() {
        val invalidMetadata = listOf(
            signedMetadata(packageName = "io.github.davidrotner.masach.debug"),
            signedMetadata(versionCode = 0),
            signedMetadata(versionName = "1.1.0-beta"),
            signedMetadata(versionName = "01.1.0"),
            signedMetadata(minApi = 27),
            signedMetadata(minApi = 35),
            signedMetadata(sizeBytes = 0),
            signedMetadata(sizeBytes = UpdateInstallPolicy.MAX_APK_BYTES + 1),
            signedMetadata(sha256 = "A".repeat(64)),
            signedMetadata(sha256 = "a".repeat(63)),
            signedMetadata(expiresAt = "2099-02-30T00:00:00Z"),
            signedMetadata(schema = 2),
            signedMetadata(product = "hub"),
            signedMetadata(channel = "beta"),
            signedMetadata(repository = "someone/masach-launcher"),
            signedMetadata(protocol = "http"),
            signedMetadata(url = "https://example.com/Masach-1.1.0.apk"),
            signedMetadata(keyId = "Bad_Key"),
        )
        invalidMetadata.forEach { signed ->
            assertRejected(
                InstallRejection.INVALID_METADATA,
                validate(signed = signed),
            )
        }
    }

    @Test
    fun missingAnchorTamperedBytesWrongSignatureAndWrongKeyAreRejectedBeforeStaging() {
        assertRejected(
            InstallRejection.MISSING_TRUST_ANCHOR,
            validate(trustAnchor = null),
        )

        val valid = signedMetadata()
        val tamperedSignature = valid.signatureBytes().also {
            it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
        }
        assertRejected(
            InstallRejection.METADATA_SIGNATURE_INVALID,
            validate(signed = SignedUpdateMetadata(valid.metadataBytes(), tamperedSignature)),
        )
        val tamperedMetadata = valid.metadataBytes().also {
            val index = it.indexOf('2'.code.toByte())
            it[index] = '3'.code.toByte()
        }
        assertRejected(
            InstallRejection.METADATA_SIGNATURE_INVALID,
            validate(signed = SignedUpdateMetadata(tamperedMetadata, valid.signatureBytes())),
        )
        assertRejected(
            InstallRejection.METADATA_SIGNATURE_INVALID,
            validate(signed = signedMetadata(signer = otherKey)),
        )
    }

    @Test
    fun expiredMetadataIsRejectedAtInstallTime() {
        val signed = signedMetadata(expiresAt = "2099-01-15T00:00:00Z")
        val expiry = Instant.parse("2099-01-15T00:00:00Z").epochSecond
        assertRejected(
            InstallRejection.METADATA_EXPIRED,
            validate(signed = signed, now = expiry),
        )
        assertRejected(
            InstallRejection.METADATA_EXPIRED,
            validate(signed = signed, now = expiry + 1),
        )
        val valid = validate(signed = signed, now = expiry - 1)
        assertTrue(valid is InstallValidationResult.Valid)
        (valid as InstallValidationResult.Valid).apk.close()
        assertNoStagingFiles()
    }

    @Test
    fun deviceApiMustBeSupportedRange() {
        assertRejected(
            InstallRejection.UNSUPPORTED_DEVICE_API,
            validate(deviceApi = 27),
        )
        assertRejected(
            InstallRejection.UNSUPPORTED_DEVICE_API,
            validate(deviceApi = 35),
        )
    }

    @Test
    fun metadataMinApiAboveDeviceIsRejected() {
        assertRejected(
            InstallRejection.DEVICE_API_TOO_LOW,
            validate(
                signed = signedMetadata(minApi = 34),
                archive = snapshot(minSdk = 34),
                deviceApi = 28,
            ),
        )
    }

    @Test
    fun installedIdentityMustBeMalformedFreeProductionPackageAndPinnedSigner() {
        assertRejected(
            InstallRejection.INSTALLED_IDENTITY_MALFORMED,
            validate(installed = installed(malformed = true)),
        )
        assertRejected(
            InstallRejection.INSTALLED_IDENTITY_MALFORMED,
            validate(installed = installed(versionCode = 0L)),
        )
        assertRejected(
            InstallRejection.INSTALLED_PACKAGE_MISMATCH,
            validate(installed = installed(packageName = "io.github.davidrotner.masach.debug")),
        )
        assertRejected(
            InstallRejection.INSTALLED_UNSIGNED_OR_MISSING_SIGNER,
            validate(installed = installed(signers = emptyList())),
        )
        assertRejected(
            InstallRejection.INSTALLED_MULTIPLE_SIGNERS,
            validate(
                installed = installed(
                    signers = listOf(
                        UpdateInstallPolicy.PRODUCTION_CERT_SHA256,
                        "f".repeat(64),
                    ),
                ),
            ),
        )
        assertRejected(
            InstallRejection.INSTALLED_MULTIPLE_SIGNERS,
            validate(
                installed = installed(
                    signers = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
                    multiple = true,
                ),
            ),
        )
        assertRejected(
            InstallRejection.INSTALLED_UNEXPECTED_SIGNER,
            validate(installed = installed(signers = listOf("a".repeat(64)))),
        )
        assertRejected(
            InstallRejection.INSTALLED_UNEXPECTED_SIGNER,
            validate(installed = installed(signers = listOf("not-a-cert"))),
        )
    }

    @Test
    fun staleOrRollbackMetadataCodeIsRejected() {
        assertRejected(
            InstallRejection.VERSION_NOT_NEWER,
            validate(
                signed = signedMetadata(versionCode = 1),
                installed = installed(versionCode = 1L),
            ),
        )
        assertRejected(
            InstallRejection.VERSION_NOT_NEWER,
            validate(
                signed = signedMetadata(versionCode = 2),
                installed = installed(versionCode = 2L),
            ),
        )
        assertRejected(
            InstallRejection.VERSION_NOT_NEWER,
            validate(
                signed = signedMetadata(versionCode = 2),
                installed = installed(versionCode = 3L),
            ),
        )
    }

    @Test
    fun malformedArchiveOrInspectorFailureIsRejected() {
        assertRejected(
            InstallRejection.MALFORMED_APK,
            validate(archive = snapshot(malformed = true)),
        )
        assertRejected(
            InstallRejection.MALFORMED_APK,
            validate(inspector = ApkArchiveInspector { throw IllegalStateException("bad zip") }),
        )
        listOf(
            snapshot(packageName = null),
            snapshot(packageName = ""),
            snapshot(versionCode = null),
            snapshot(versionCode = 0L),
            snapshot(versionName = null),
            snapshot(versionName = ""),
            snapshot(minSdk = null),
            snapshot(minSdk = 0),
        ).forEach { bad ->
            assertRejected(InstallRejection.MALFORMED_APK, validate(archive = bad))
        }
    }

    @Test
    fun unsignedMultipleAndUnexpectedApkSignersAreRejected() {
        assertRejected(
            InstallRejection.UNSIGNED_APK,
            validate(archive = snapshot(signers = emptyList())),
        )
        assertRejected(
            InstallRejection.MULTIPLE_SIGNERS,
            validate(
                archive = snapshot(
                    signers = listOf(
                        UpdateInstallPolicy.PRODUCTION_CERT_SHA256,
                        "b".repeat(64),
                    ),
                ),
            ),
        )
        assertRejected(
            InstallRejection.MULTIPLE_SIGNERS,
            validate(
                archive = snapshot(
                    signers = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
                    multiple = true,
                ),
            ),
        )
        assertRejected(
            InstallRejection.UNEXPECTED_SIGNER,
            validate(archive = snapshot(signers = listOf("a".repeat(64)))),
        )
        assertRejected(
            InstallRejection.MALFORMED_APK,
            validate(archive = snapshot(signers = listOf("UPPER"))),
        )
    }

    @Test
    fun apkIdentityMustMatchMetadataAndProductionPackage() {
        assertRejected(
            InstallRejection.APK_PACKAGE_MISMATCH,
            validate(archive = snapshot(packageName = "io.github.davidrotner.masach.debug")),
        )
        assertRejected(
            InstallRejection.APK_VERSION_CODE_MISMATCH,
            validate(archive = snapshot(versionCode = 3L)),
        )
        assertRejected(
            InstallRejection.APK_VERSION_CODE_MISMATCH,
            validate(archive = snapshot(versionCode = 2_147_483_650L)),
        )
        assertRejected(
            InstallRejection.APK_VERSION_NAME_MISMATCH,
            validate(archive = snapshot(versionName = "1.1.1")),
        )
        assertRejected(
            InstallRejection.APK_MIN_SDK_MISMATCH,
            validate(archive = snapshot(minSdk = 29)),
        )
    }

    @Test
    fun lowerCandidateCodeDoesNotPassStaleGateEvenWhenMetadataIsHigher() {
        val result = validate(
            signed = signedMetadata(versionCode = 3),
            installed = installed(versionCode = 2L),
            archive = snapshot(versionCode = 2L, versionName = "1.1.0"),
        )
        assertRejected(InstallRejection.APK_VERSION_CODE_MISMATCH, result)
    }

    @Test
    fun downloadStagingFileIsArchiveVerifiedWithoutDeletingAndMustUsePrivateStagingName() {
        val staging = File(
            privateRoot,
            UpdateEndpoints.DOWNLOAD_TEMP_PREFIX + "123" + UpdateEndpoints.DOWNLOAD_TEMP_SUFFIX,
        ).apply { writeBytes(DEFAULT_APK_BYTES) }
        val validator = UpdateInstallValidator(privateRoot, releaseKey.trustAnchor, ApkArchiveInspector {
            file ->
            assertEquals(staging.canonicalFile, file.canonicalFile)
            assertTrue(file.name.endsWith(".apk"))
            assertArrayEquals(DEFAULT_APK_BYTES, file.readBytes())
            snapshot()
        })
        assertEquals(
            StagingArtifactCheck.Accepted,
            validator.checkDownloadStagingArtifact(
                apkFile = staging,
                signedMetadata = signedMetadata(),
                installed = installed(),
                deviceApi = 28,
                nowEpochSeconds = fixedNow,
            ),
        )
        assertTrue(staging.exists())

        val wrongName = writePrivateApk()
        assertEquals(
            StagingArtifactCheck.Rejected(InstallRejection.APK_NOT_PRIVATE),
            validator.checkDownloadStagingArtifact(
                apkFile = wrongName,
                signedMetadata = signedMetadata(),
                installed = installed(),
                deviceApi = 28,
                nowEpochSeconds = fixedNow,
            ),
        )
        val tampered = DEFAULT_APK_BYTES.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        staging.writeBytes(tampered)
        assertEquals(
            StagingArtifactCheck.Rejected(InstallRejection.APK_SHA256_MISMATCH),
            validator.checkDownloadStagingArtifact(
                apkFile = staging,
                signedMetadata = signedMetadata(),
                installed = installed(),
                deviceApi = 28,
                nowEpochSeconds = fixedNow,
            ),
        )
        assertTrue(staging.exists())
        assertEquals(
            StagingArtifactCheck.Rejected(InstallRejection.VERSION_NOT_NEWER),
            validator.checkDownloadStagingArtifact(
                apkFile = staging,
                signedMetadata = signedMetadata(),
                installed = installed(versionCode = 2L),
                deviceApi = 28,
                nowEpochSeconds = fixedNow,
            ),
        )
        staging.delete()
    }

    @Test
    fun validBoundaryValuesAtMaximumCodeAndApi34AreAccepted() {
        val maxName = "999999999.999999999.999999999"
        val maxFile = writePrivateApk(name = UpdateInstallPolicy.apkFileName(maxName))
        val signed = signedMetadata(
            versionCode = UpdateInstallPolicy.MAX_VERSION_CODE,
            versionName = maxName,
            minApi = 34,
            expiresAt = "2099-12-31T23:59:59Z",
        )
        val result = validate(
            file = maxFile,
            signed = signed,
            installed = installed(versionCode = UpdateInstallPolicy.MAX_VERSION_CODE - 1L),
            archive = snapshot(
                versionCode = UpdateInstallPolicy.MAX_VERSION_CODE.toLong(),
                versionName = maxName,
                minSdk = 34,
            ),
            deviceApi = 34,
        )
        assertTrue(result is InstallValidationResult.Valid)
        (result as InstallValidationResult.Valid).apk.close()
        assertNoStagingFiles()
    }

    private companion object {
        val DEFAULT_APK_BYTES = "synthetic-apk-bytes-for-install-gate".toByteArray(Charsets.UTF_8)
    }
}
