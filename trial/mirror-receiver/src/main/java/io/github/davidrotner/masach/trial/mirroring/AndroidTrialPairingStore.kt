package io.github.davidrotner.masach.trial.mirroring

import android.content.Context
import io.github.davidrotner.masach.remote.pairing.AndroidKeystorePairingKeyStore
import io.github.davidrotner.masach.remote.pairing.FilePairingStorage
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingStorage
import io.github.davidrotner.masach.remote.pairing.TvPairingRepository
import java.io.File
import java.time.Clock

/**
 * Receiver-local pairing boundary for the trial app.
 *
 * Storage lives under this trial application's own noBackupFilesDir and keys
 * are generated in its own AndroidKeyStore UID by the included pairing key
 * store. The main Masach app's pairing directory, Keystore aliases and session
 * cookies are never read. Legacy manual-PKCS#12 files from the previous trial
 * enrollment are deleted rather than reused.
 */
class AndroidTrialPairingStore(context: Context) {
    private val appContext = context.applicationContext
    private val pairingDirectory = File(appContext.noBackupFilesDir, TRIAL_PAIRING_DIR)
    private val legacyDirectory = File(appContext.noBackupFilesDir, TRIAL_LEGACY_ENROLLMENT_DIR)
    private val keyStore = AndroidKeystorePairingKeyStore()

    val storage: PairingStorage = FilePairingStorage(File(pairingDirectory, "identity.json"))

    fun createRepository(
        clock: Clock = Clock.systemUTC(),
        config: PairingConfig = PairingConfig(),
    ): TvPairingRepository = TvPairingRepository(storage, keyStore, clock, config)

    fun cleanupLegacyAndOrphanedKeys(keepAlias: String?) {
        runCatching {
            if (!pairingDirectory.exists() && !pairingDirectory.mkdirs()) return@runCatching
            pairingDirectory.setReadable(false, false)
            pairingDirectory.setWritable(false, false)
            pairingDirectory.setExecutable(false, false)
            pairingDirectory.setReadable(true, true)
            pairingDirectory.setWritable(true, true)
            pairingDirectory.setExecutable(true, true)
        }
        runCatching {
            if (legacyDirectory.exists()) legacyDirectory.deleteRecursively()
        }
        runCatching {
            val store = AndroidKeystorePairingKeyStore.androidKeyStore()
            val allAliases = store.aliases().toList()
            for (alias in TrialBootstrapPolicy.pendingKeyAliasesToDelete(allAliases, keepAlias)) {
                runCatching { store.deleteEntry(alias) }
            }
        }
    }
}
