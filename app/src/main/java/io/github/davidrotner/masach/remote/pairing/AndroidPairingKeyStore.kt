package io.github.davidrotner.masach.remote.pairing

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/** Key store abstraction so pairing logic is testable on the JVM. */
interface TvPairingKeyStore {
    fun createKey(): PairingKey
    fun loadKey(alias: String, publicKeyJwk: PublicKeyJwk): PairingKey?
    fun deleteKey(alias: String)
    fun createKeyManager(alias: String, certificateChain: List<X509Certificate>): X509ExtendedKeyManager
}

/**
 * Android Keystore implementation: generates a non-exportable EC P-256 key
 * (API 28–34) used only for ES256 proof signatures and future mTLS. The
 * private key never leaves AndroidKeyStore; only the public JWK is persisted.
 */
class AndroidKeystorePairingKeyStore : TvPairingKeyStore {
    override fun createKey(): PairingKey {
        val alias = newAlias()
        val generator = java.security.KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_NONE,
            )
            .setUserAuthenticationRequired(false)
            .build()
        generator.initialize(spec)
        val pair = generator.generateKeyPair()
        val jwk = try {
            PublicKeyJwk.fromPublicKey(pair.public)
        } catch (_: Exception) {
            deleteKey(alias)
            throw PairingException(PairingFailureReason.UNSUPPORTED_KEY)
        }
        return AndroidKeystorePairingKey(alias, jwk)
    }

    override fun loadKey(alias: String, publicKeyJwk: PublicKeyJwk): PairingKey? {
        return try {
            val keyStore = androidKeyStore()
            if (!keyStore.containsAlias(alias)) return null
            val key = keyStore.getKey(alias, null) as? PrivateKey ?: return null
            // Touch the key handle; signing still loads it lazily from Keystore.
            if (key.algorithm != KeyProperties.KEY_ALGORITHM_EC) return null
            AndroidKeystorePairingKey(alias, publicKeyJwk)
        } catch (_: Exception) {
            null
        }
    }

    override fun deleteKey(alias: String) {
        try {
            val keyStore = androidKeyStore()
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        } catch (_: Exception) {
            // Unpair must still clear local storage; missing Keystore is already unpaired.
        }
    }

    override fun createKeyManager(
        alias: String,
        certificateChain: List<X509Certificate>,
    ): X509ExtendedKeyManager {
        if (certificateChain.isEmpty()) throw PairingException(PairingFailureReason.PAIRING_MISSING)
        return AndroidKeystoreKeyManager(alias, certificateChain.toTypedArray())
    }

    private class AndroidKeystorePairingKey(
        override val alias: String,
        private val jwk: PublicKeyJwk,
    ) : PairingKey {
        override fun publicKeyJwk(): PublicKeyJwk = jwk

        override fun signRaw(message: ByteArray): ByteArray {
            return try {
                val keyStore = AndroidKeystorePairingKeyStore.androidKeyStore()
                val key = keyStore.getKey(alias, null) as? PrivateKey
                    ?: throw PairingException(PairingFailureReason.KEY_LOST)
                Es256.signRaw(key, message)
            } catch (e: PairingException) {
                throw e
            } catch (_: Exception) {
                throw PairingException(PairingFailureReason.KEY_LOST)
            }
        }
    }

    private class AndroidKeystoreKeyManager(
        private val alias: String,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            arrayOf(alias)

        override fun chooseClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = alias

        override fun chooseEngineClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String = alias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = null

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) chain.copyOf() else null

        override fun getPrivateKey(alias: String?): PrivateKey? {
            if (alias != this.alias) return null
            return try {
                val keyStore = AndroidKeystorePairingKeyStore.androidKeyStore()
                keyStore.getKey(alias, null) as? PrivateKey
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        fun androidKeyStore(): KeyStore =
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        fun newAlias(): String {
            val random = ByteArray(16)
            SecureRandom().nextBytes(random)
            return "masach-tv-" + PairingBase64Url.encodeNoPadding(random)
        }
    }
}
