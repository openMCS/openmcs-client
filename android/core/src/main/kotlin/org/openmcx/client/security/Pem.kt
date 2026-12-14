//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.security

import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/** PEM certificates and PKCS#8 keys, and TLS contexts built from them. */
object Pem {
    fun certificates(pem: String): List<X509Certificate> =
        CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.toByteArray()))
            .map { it as X509Certificate }

    /** An unencrypted PKCS#8 private key (`BEGIN PRIVATE KEY`), RSA or EC. */
    fun privateKey(pem: String): PrivateKey {
        val der = block(pem, "PRIVATE KEY")
        val spec = PKCS8EncodedKeySpec(der)
        return listOf("RSA", "EC").firstNotNullOfOrNull { runCatching { KeyFactory.getInstance(it).generatePrivate(spec) }.getOrNull() }
            ?: throw IllegalArgumentException("unsupported private key")
    }

    fun block(pem: String, label: String): ByteArray {
        val body = pem.substringAfter("-----BEGIN $label-----", "").substringBefore("-----END $label-----", "")
        require(body.isNotBlank()) { "no $label block" }
        return Base64.getMimeDecoder().decode(body)
    }

    /** A trust store holding [ca] as the only anchors. */
    fun trustStore(ca: List<X509Certificate>): KeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        ca.forEachIndexed { i, cert -> setCertificateEntry("ca$i", cert) }
    }

    /**
     * A TLS context trusting only [trust] and presenting [keys] (null: no client certificate); with [revocation], the
     * peer's certificates are checked against the CRLs of their distribution points too (TS 33.310 clause 6.3.1).
     */
    fun sslContext(trust: KeyStore, keys: KeyStore?, password: CharArray = CharArray(0), revocation: CrlRevocation? = null): SSLContext {
        val kmf = keys?.let { KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(it, password) } }
        return SSLContext.getInstance("TLS").apply { init(kmf?.keyManagers, trustManagers(trust, revocation), null) }
    }

    /**
     * The trust managers of [trust]: server certificates in the profile of TS 33.310 clause 6.1 only ([CertificateProfile]),
     * with the revocation check of [revocation] when given (clause 6.3.1).
     */
    fun trustManagers(trust: KeyStore, revocation: CrlRevocation? = null): Array<javax.net.ssl.TrustManager> =
        arrayOf(checked(platformManager(trust), revocation))

    /** The platform's trust manager of [store] (null: the system's CAs). It is an extended one, on Android and on the JVM. */
    private fun platformManager(store: KeyStore?): X509ExtendedTrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            .trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()

    private fun checked(inner: X509ExtendedTrustManager, revocation: CrlRevocation?): X509ExtendedTrustManager =
        CertificateProfile.wrap(inner).let { if (revocation != null) CrlTrust.wrap(it, revocation) else it }

    /**
     * A TLS context trusting [ca] and the system's CAs, for IdMS: an external IdMS (Keycloak, for example) may have a
     * certificate of a public CA, which the system browser that shows its login page trusts too (TS 33.180 annex B.4.2).
     * With [revocation], as [sslContext].
     */
    fun sslContextWithSystem(ca: List<X509Certificate>, revocation: CrlRevocation? = null): SSLContext =
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(checked(trustWithSystem(ca), revocation)), null)
        }

    /**
     * The trust of [sslContextWithSystem]: a server certificate [ca] or the system's CAs issued. An extended trust manager,
     * which hands the connection on: Android's checks the server's name against the certificate (TS 24.482 annex A.2.1.2,
     * RFC 9110 section 4.3.4) only when it is given the connection, and a plain X509TrustManager is never given it.
     */
    fun trustWithSystem(ca: List<X509Certificate>): X509ExtendedTrustManager {
        val own = platformManager(trustStore(ca))
        val system = platformManager(null)
        fun either(check: (X509ExtendedTrustManager) -> Unit) {
            try {
                check(own)
            } catch (e: CertificateException) {
                check(system)
            }
        }
        fun refuse(): Nothing = throw CertificateException("no client certificates here")
        return object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = refuse()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = refuse()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = refuse()
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
                either { it.checkServerTrusted(chain, authType) }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
                either { it.checkServerTrusted(chain, authType, socket) }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
                either { it.checkServerTrusted(chain, authType, engine) }
            override fun getAcceptedIssuers() = own.acceptedIssuers + system.acceptedIssuers
        }
    }

    /** A key store holding the client key and its chain, in memory. */
    fun keyStore(key: PrivateKey, chain: List<X509Certificate>, password: CharArray = CharArray(0)): KeyStore =
        KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("client", key, password, chain.toTypedArray())
        }
}
