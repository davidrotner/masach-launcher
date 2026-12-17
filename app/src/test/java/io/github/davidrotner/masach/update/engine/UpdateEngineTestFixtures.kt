package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.download.FakeResponseSpec
import io.github.davidrotner.masach.update.download.FakeUpdateFileSystem
import io.github.davidrotner.masach.update.download.FakeUpdateTransport
import io.github.davidrotner.masach.update.download.InstalledUpdateIdentity
import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.download.UpdateDownloadConfig
import io.github.davidrotner.masach.update.download.UpdateEndpoints
import io.github.davidrotner.masach.update.download.UpdateHttpTransport
import io.github.davidrotner.masach.update.download.UpdateSleeper
import io.github.davidrotner.masach.update.download.TestRelease
import io.github.davidrotner.masach.update.download.releasesJson
import io.github.davidrotner.masach.update.install.ApkArchiveInspector
import io.github.davidrotner.masach.update.install.ApkArchiveSnapshot
import io.github.davidrotner.masach.update.install.InstallStartOutcome
import io.github.davidrotner.masach.update.install.InstalledAppIdentity
import io.github.davidrotner.masach.update.install.UpdateInstallOutcome
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures as VF
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.ArrayDeque

internal val ENGINE_FIXED_NOW: Long = Instant.parse("2026-12-16T00:00:00Z").epochSecond
internal const val ENGINE_FUTURE_EXPIRY: String = "2099-01-15T00:00:00Z"
internal val ENGINE_INSTALLED_ARTIFACT_SHA: String = "a".repeat(64)

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        "%02x".format(it.toInt() and 0xFF)
    }

internal data class EngineReleaseArtifact(
    val apk: ByteArray,
    val signedMetadata: SignedUpdateMetadata,
    val versionName: String,
    val versionCode: Int,
    val packageName: String = UpdateInstallPolicy.PRODUCTION_PACKAGE,
    val minApi: Int = 28,
    val expiresAt: String = ENGINE_FUTURE_EXPIRY,
    val sha256: String = sha256Hex(apk),
    val keyId: String = VF.DEFAULT_KEY_ID,
) {
    fun snapshot(
        packageName: String? = this.packageName,
        versionCode: Long? = this.versionCode.toLong(),
        versionName: String? = this.versionName,
        minSdk: Int? = this.minApi,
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
}

internal class InMemoryUpdateStateStore : UpdateStateStore {
    @Volatile
    var stored: UpdatePersistedState = UpdatePersistedState()

    var failWrites: Boolean = false
    var writes: Int = 0

    @Synchronized
    override fun read(): UpdatePersistedState = stored.copy(
        metadataBytes = stored.metadataBytes?.copyOf(),
        signatureBytes = stored.signatureBytes?.copyOf(),
    )

    @Synchronized
    override fun write(state: UpdatePersistedState): Boolean {
        if (failWrites) return false
        writes++
        stored = state.copy(
            metadataBytes = state.metadataBytes?.copyOf(),
            signatureBytes = state.signatureBytes?.copyOf(),
        )
        return true
    }
}

internal class QueuedExecutor : java.util.concurrent.Executor {
    private val queue = ArrayDeque<Runnable>()

    @Synchronized
    override fun execute(command: Runnable) {
        queue.addLast(command)
    }

    @Synchronized
    fun pendingCount(): Int = queue.size

    fun runNext(): Boolean {
        val next = synchronized(this) { queue.pollFirst() } ?: return false
        next.run()
        return true
    }

    fun runAll() {
        while (runNext()) {
            // Drain queued tasks; tasks may enqueue more tasks.
        }
    }
}

internal data class GatewayCall(
    val approval: LocalInstallApproval,
    val apkFile: File,
    val signedMetadata: SignedUpdateMetadata,
)

internal class EngineHarness(
    root: File,
    val key: VF.EphemeralReleaseKey = VF.ephemeralKey(),
    val trustAnchor: UpdateTrustAnchor? = key.trustAnchor,
    var deviceApi: Int = 28,
    val store: InMemoryUpdateStateStore = InMemoryUpdateStateStore(),
    val transport: FakeUpdateTransport = FakeUpdateTransport(),
    val fileSystem: FakeUpdateFileSystem = FakeUpdateFileSystem(),
    val downloadsDir: File = File(root, "update-downloads").apply { mkdirs() },
    val defaultExecutor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
    initialNow: Long = ENGINE_FIXED_NOW,
    installedVersionCode: Long = 1L,
    installedVersionName: String = "1.0.0",
    installedArtifactSha256: String = ENGINE_INSTALLED_ARTIFACT_SHA,
) {
    var now: Long = initialNow
    var installedApp: InstalledAppIdentity = InstalledAppIdentity(
        packageName = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        versionCode = installedVersionCode,
        versionName = installedVersionName,
        signerCertificatesSha256 = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
        hasMultipleSigners = false,
        malformed = false,
    )
    var installedUpdateIdentity: InstalledUpdateIdentity? = try {
        InstalledUpdateIdentity(
            versionCode = installedVersionCode.toInt(),
            versionName = installedVersionName,
            artifactSha256 = installedArtifactSha256,
        )
    } catch (_: IllegalArgumentException) {
        null
    }

    @Volatile
    var archiveSnapshot: ApkArchiveSnapshot = ApkArchiveSnapshot(
        packageName = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        versionCode = 2L,
        versionName = "1.1.0",
        minSdk = 28,
        signerCertificatesSha256 = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
        hasMultipleSigners = false,
        malformed = false,
    )

    val inspectedApkFiles = mutableListOf<File>()
    val gatewayCalls = mutableListOf<GatewayCall>()
    var gatewayOutcome: (LocalInstallApproval, File, SignedUpdateMetadata) -> InstallStartOutcome =
        { _, _, _ -> InstallStartOutcome.Started("request-1") }
    var lastStoredInstallOutcome: UpdateInstallOutcome? = null

    val archiveInspector = ApkArchiveInspector { file ->
        inspectedApkFiles.add(file)
        archiveSnapshot
    }

    val installGateway = UpdateInstallGateway { approval, apkFile, signedMetadata ->
        gatewayCalls.add(GatewayCall(approval, apkFile, signedMetadata))
        gatewayOutcome(approval, apkFile, signedMetadata)
    }

    val coordinator: UpdateCoordinator = buildCoordinator()

    fun buildCoordinator(
        storeOverride: UpdateStateStore = store,
        transportOverride: UpdateHttpTransport = transport,
        executorOverride: java.util.concurrent.Executor = defaultExecutor,
        trustAnchorOverride: UpdateTrustAnchor? = trustAnchor,
        directory: File = downloadsDir,
        nowProvider: () -> Long = { now },
    ): UpdateCoordinator = UpdateCoordinator(
        trustAnchor = trustAnchorOverride,
        privateDownloadsDir = directory,
        installedProvider = { ObservedInstalledApp(installedApp, installedUpdateIdentity) },
        archiveInspector = archiveInspector,
        store = storeOverride,
        installGateway = installGateway,
        transport = transportOverride,
        deviceApi = deviceApi,
        fileSystem = fileSystem,
        sleeper = UpdateSleeper { _, _ -> true },
        downloadConfig = UpdateDownloadConfig(maxAttempts = 1, retryDelayMs = 0),
        nowEpochSeconds = nowProvider,
        executor = executorOverride,
        lastInstallOutcomeProvider = { lastStoredInstallOutcome },
    )

    fun makeArtifact(
        apk: ByteArray = "SYNTHETIC-APK-1.1.0".toByteArray(),
        versionName: String = "1.1.0",
        versionCode: Int = 2,
        minApi: Int = 28,
        expiresAt: String = ENGINE_FUTURE_EXPIRY,
        signerKey: VF.EphemeralReleaseKey = key,
        packageName: String = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        channel: String = "stable",
        keyIdOverride: String? = null,
        urlOverride: String? = null,
    ): EngineReleaseArtifact {
        val sha = sha256Hex(apk)
        val keyId = keyIdOverride ?: signerKey.keyId
        val json = VF.canonicalJson(
            packageName = packageName,
            channel = channel,
            versionCode = versionCode,
            versionName = versionName,
            minApi = minApi,
            sizeBytes = apk.size.toLong(),
            sha256 = sha,
            expiresAt = expiresAt,
            keyId = keyId,
            url = urlOverride,
        )
        val signed = SignedUpdateMetadata(json, signerKey.sign(json))
        return EngineReleaseArtifact(
            apk = apk,
            signedMetadata = signed,
            versionName = versionName,
            versionCode = versionCode,
            packageName = packageName,
            minApi = minApi,
            expiresAt = expiresAt,
            sha256 = sha,
            keyId = keyId,
        )
    }

    fun enqueueCheck(
        artifact: EngineReleaseArtifact,
        releaseNotes: String? = null,
        feed: ByteArray? = releasesJson(
            TestRelease("tv-v${artifact.versionName}", body = releaseNotes),
        ),
        metadataBody: ByteArray = artifact.signedMetadata.metadataBytes(),
        signatureBody: ByteArray = artifact.signedMetadata.signatureBytes(),
    ) {
        transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(body = feed ?: ByteArray(0)),
        )
        transport.enqueue(
            UpdateEndpoints.metadataUrl(artifact.versionName),
            FakeResponseSpec(body = metadataBody),
        )
        transport.enqueue(
            UpdateEndpoints.signatureUrl(artifact.versionName),
            FakeResponseSpec(body = signatureBody),
        )
    }

    fun enqueueDownload(
        artifact: EngineReleaseArtifact,
        body: ByteArray = artifact.apk,
        contentLength: Long? = body.size.toLong(),
        streamFactory: (() -> InputStream)? = null,
        url: String = UpdateEndpoints.apkUrl(artifact.versionName),
    ) {
        transport.enqueue(
            url,
            FakeResponseSpec(
                body = body,
                contentLength = contentLength,
                streamFactory = streamFactory,
            ),
        )
    }

    fun installVersion(
        versionCode: Long,
        versionName: String,
        artifactSha256: String = ENGINE_INSTALLED_ARTIFACT_SHA,
        packageName: String = UpdateInstallPolicy.PRODUCTION_PACKAGE,
        signers: List<String> = listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256),
        malformed: Boolean = false,
    ) {
        installedApp = InstalledAppIdentity(
            packageName = packageName,
            versionCode = versionCode,
            versionName = versionName,
            signerCertificatesSha256 = signers,
            hasMultipleSigners = false,
            malformed = malformed,
        )
        installedUpdateIdentity = if (!malformed &&
            packageName == UpdateInstallPolicy.PRODUCTION_PACKAGE &&
            signers == listOf(UpdateInstallPolicy.PRODUCTION_CERT_SHA256)
        ) {
            try {
                InstalledUpdateIdentity(
                    versionCode = versionCode.toInt(),
                    versionName = versionName,
                    artifactSha256 = artifactSha256,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        } else {
            null
        }
    }

    fun approval(
        foreground: Boolean = true,
        explicitConfirmation: Boolean = true,
    ): LocalInstallApproval = LocalInstallApproval(
        proof = LocalForegroundApprovalProof { foreground },
        platformToken = "fake-foreground-activity",
        explicitUserConfirmation = explicitConfirmation,
    )

    fun artifactFile(artifact: EngineReleaseArtifact): File =
        File(downloadsDir, UpdateInstallPolicy.apkFileName(artifact.versionName))

    fun collectEvents(block: () -> Unit): List<UpdateEvent> = runBlocking {
        val recorded = mutableListOf<UpdateEvent>()
        val job = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            coordinator.events.collect { event -> recorded.add(event) }
        }
        try {
            block()
        } finally {
            job.cancel()
        }
        recorded.toList()
    }
}
