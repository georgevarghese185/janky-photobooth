package app.grapheneos.camera.photobooth

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * The server's self-signed certificate. The key lives in the Android Keystore, so both are made
 * once and reused until the app's data is cleared.
 */
object TlsCert {
    private const val ALIAS = "photobooth_tls"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    @Synchronized
    private fun keyStore(): KeyStore {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(ALIAS)) generate()
        return ks
    }

    private fun generate() {
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // NONE is required: Conscrypt signs a precomputed TLS hash with NONEwithECDSA
            .setDigests(
                KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512,
            )
            .setCertificateSubject(X500Principal("CN=Photobooth"))
            .setCertificateSerialNumber(BigInteger(64, SecureRandom()))
            .setCertificateNotBefore(Date(now - DAY_MS)) // the tablet's clock may be behind
            .setCertificateNotAfter(Date(now + 3653 * DAY_MS)) // 10 years
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    fun serverSocketFactory(): SSLServerSocketFactory {
        val ks = keyStore()
        val key = ks.getKey(ALIAS, null) as PrivateKey
        val chain = arrayOf(ks.getCertificate(ALIAS) as X509Certificate)
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(FixedKeyManager(key, chain)), null, null)
        return context.serverSocketFactory
    }

    fun isOwn(certificate: X509Certificate): Boolean =
        certificate.encoded.contentEquals(keyStore().getCertificate(ALIAS).encoded)

    /** SHA-256 of the certificate as colon-separated hex, the way browsers show it. */
    fun fingerprint(): String {
        val der = keyStore().getCertificate(ALIAS).encoded
        return MessageDigest.getInstance("SHA-256").digest(der)
            .joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    /** KeyManagerFactory's handling of Keystore keys varies by Android version, so skip it. */
    private class FixedKeyManager(
        private val key: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        override fun getPrivateKey(alias: String?) = key
        override fun getCertificateChain(alias: String?) = chain
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineServerAlias(
            keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?,
        ) = ALIAS

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(
            keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?,
        ): String? = null
    }
}
