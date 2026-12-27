package pg.audiobook.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.ProviderException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

class PhoneIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    /** SubjectPublicKeyInfo in DER. */
    val publicKey: ByteArray get() = certificate.publicKey.encoded

    companion object {
        private const val STORE = "AndroidKeyStore"

        /** Peers compare only the key, so the dates and name of the certificate have no meaning. */
        fun stored(alias: String): PhoneIdentity = try {
            load(alias)
        } catch (error: ProviderException) { // Unchecked, but the Keystore reports ordinary failures with it.
            throw KeyStoreException(error)
        }

        private fun load(alias: String): PhoneIdentity {
            val store = KeyStore.getInstance(STORE).apply { load(null) }
            if (!store.containsAlias(alias)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).run {
                    initialize(
                        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            // The TLS library hashes the handshake itself and signs with NONEwithECDSA.
                            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                            .setCertificateSubject(X500Principal("CN=PG Audiobook"))
                            .setCertificateSerialNumber(BigInteger.ONE)
                            .setCertificateNotBefore(Date(0))
                            .setCertificateNotAfter(Date(253_402_300_799_000))
                            .build(),
                    )
                    generateKeyPair()
                }
            }
            val key = store.getKey(alias, null) as? PrivateKey
            val certificate = store.getCertificate(alias) as? X509Certificate
            if (key == null || certificate == null) throw KeyStoreException("Incomplete key")
            return PhoneIdentity(key, certificate)
        }
    }
}
