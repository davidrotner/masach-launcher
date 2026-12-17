package io.github.davidrotner.masach.ui.pairing

import android.content.Context
import io.github.davidrotner.masach.BuildConfig
import io.github.davidrotner.masach.remote.pairing.AndroidKeystorePairingKeyStore
import io.github.davidrotner.masach.remote.pairing.AndroidPairingStorage
import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.TvPairingRepository
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import java.lang.ref.WeakReference
import java.time.Clock

/**
 * Production wiring of the standalone pairing screen to the completed
 * `remote.pairing` facilities only:
 *
 * - local identity storage: [AndroidPairingStorage] (`noBackupFilesDir`, 0600,
 *   no secrets in logs or saved state);
 * - non-exportable EC P-256 key: [AndroidKeystorePairingKeyStore];
 * - repository lifecycle: [TvPairingRepository] (load/verify/enroll/unpair);
 * - console bootstrap: [DefaultPairingConsoleGateway] over [TvPairingClient]
 *   and verified HTTPS;
 * - phone pairing: [DefaultPairingPhoneGateway] over [TvPairingSessions] with
 *   the mTLS [TvClientIdentity] and the local [PairingApprovalHost] bridge;
 * - grant list/revocation: [DefaultPairingGrantsGateway] over mTLS contract
 *   endpoints for the paired device only.
 *
 * [approvalHost] should be [PairingHomeApprovalHost] wrapping the host's
 * [PairingHomeHooks] so the physical approval open callback pauses remote
 * control and clears its queue before any key is accepted. Inside Compose,
 * [PairingScreen] builds this factory with a stable host delegate that reads
 * the latest `homeHooks` value.
 *
 * NOTE for Home/manifest integration: this repository's main manifest does
 * not yet declare `android.permission.INTERNET` (out of this package's
 * ownership); the host integration must add it before any real network use.
 */
private val sharedRepositoryLock = Any()
private var sharedRepositoryContext: WeakReference<Context>? = null
private var sharedRepository: TvPairingRepository? = null

/**
 * One process-wide repository over the app-private pairing file and Android
 * Keystore so the pairing screen and the outbound WSS runtime observe the same
 * local identity and unpair/re-pair changes cannot race across instances.
 */
internal fun sharedAndroidPairingRepository(
    context: Context,
    clock: Clock = Clock.systemUTC(),
    config: PairingConfig = PairingConfig(),
): TvPairingRepository {
    val appContext = context.applicationContext
    synchronized(sharedRepositoryLock) {
        val existing = sharedRepository
        if (existing != null && sharedRepositoryContext?.get() === appContext) return existing
        val repository = TvPairingRepository(
            storage = AndroidPairingStorage(appContext),
            keyStore = AndroidKeystorePairingKeyStore(),
            clock = clock,
            config = config,
        )
        sharedRepositoryContext = WeakReference(appContext)
        sharedRepository = repository
        return repository
    }
}

internal fun createAndroidPairingGateways(
    context: Context,
    approvalHost: PairingApprovalHost?,
    clock: Clock = Clock.systemUTC(),
    config: PairingConfig = PairingConfig(),
    repository: TvPairingRepository = sharedAndroidPairingRepository(context, clock, config),
): PairingGateways {
    return PairingGateways(
        repository = AndroidPairingRepositoryGateway(repository),
        console = DefaultPairingConsoleGateway(repository, clock, config),
        phone = DefaultPairingPhoneGateway(repository, clock, config, approvalHost),
        grants = DefaultPairingGrantsGateway(repository, config),
    )
}

private val PAIRING_GIT_REVISION = Regex("^[0-9a-f]{7,40}$")

internal fun pairingVersionInfo(
    versionName: String = BuildConfig.VERSION_NAME,
    versionCode: Int = BuildConfig.VERSION_CODE,
    channel: String = BuildConfig.RELEASE_CHANNEL,
    gitRevision: String = BuildConfig.GIT_REVISION,
): TvVersionInfo = TvVersionInfo(
    versionName = versionName,
    versionCode = versionCode,
    channel = channel,
    gitRevision = gitRevision.takeIf { it == "unknown" || PAIRING_GIT_REVISION.matches(it) },
)
