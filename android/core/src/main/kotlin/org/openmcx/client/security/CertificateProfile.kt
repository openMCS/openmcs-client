//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.security

import java.math.BigInteger
import java.net.Socket
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

/**
 * The certificate profile that a TLS server's certificate must follow: TS 33.310 V19.5.0 clause 6.1, "TLS entities shall
 * check compliance of certificates with the NDS/AF profiles and shall only accept compliant certificates", which TS 33.180
 * V19.4.0 clause 6.1.1 refers to. The C++ programs check the same (mcx/certificate_profile.hpp in openmcs-server).
 *
 * Every certificate (clause 6.1.1): version 3, not signed with MD2, MD5 or SHA-1, an RSA key of at least 2048 bits with an
 * exponent of at least 65537, or a curve of at least 256 bits. The server's (clause 6.1.3a): critical key usage with
 * digitalSignature, a CRL distribution point. A CA's (clause 6.1.4a): key usage with keyCertSign. The trust anchor is the
 * operator's own configuration and is not looked at; nor are the form of the names, the relative strength of the CA's key
 * and the path length of a CA.
 */
object CertificateProfile {
    private const val KEY_USAGE = "2.5.29.15"
    private const val CRL_DISTRIBUTION_POINTS = "2.5.29.31"
    private const val DIGITAL_SIGNATURE = 0
    private const val KEY_CERT_SIGN = 5
    private val MIN_EXPONENT = BigInteger.valueOf(65537)

    /** Signatures with MD2, MD5 or SHA-1 (RSA, DSA and ECDSA signature OIDs). */
    private val REFUSED_SIGNATURES = setOf(
        "1.2.840.113549.1.1.2", "1.2.840.113549.1.1.4", "1.2.840.113549.1.1.5", "1.2.840.10040.4.3", "1.2.840.10045.4.1",
    )

    private const val RSA_PSS = "1.2.840.113549.1.1.10"

    /** The DER of the OIDs of SHA-256, SHA-384 and SHA-512 (2.16.840.1.101.3.4.2.1 to .3), without the last octet. */
    private val SHA2 = byteArrayOf(0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01, 0x65, 0x03, 0x04, 0x02)

    /**
     * Whether [parameters], the DER of RSASSA-PSS-params (RFC 4055 section 3.1), name a SHA-2 hash: in their first field,
     * [0] hashAlgorithm, whose absence means SHA-1.
     */
    private fun pssWithSha2(parameters: ByteArray?): Boolean {
        val der = parameters ?: return false
        val start = if (der.size > 1 && der[1] < 0) 2 + (der[1].toInt() and 0x7f) else 2
        // [0] { SEQUENCE { OID
        if (der.size < start + 4 + SHA2.size + 1 || der[start] != 0xa0.toByte()) return false
        return der.copyOfRange(start + 4, start + 4 + SHA2.size).contentEquals(SHA2) && der[start + 4 + SHA2.size] in 1..3
    }

    /** Throws [CertificateException] when the server certificate or a CA certificate of [chain] is outside the profile. */
    fun check(chain: List<X509Certificate>) {
        // The path from the server's certificate; what else a server sends has no part in it.
        val path = mutableListOf(chain.firstOrNull() ?: throw CertificateException("no certificate"))
        for (next in chain.drop(1)) if (next.subjectX500Principal == path.last().issuerX500Principal) path += next
        path.forEachIndexed { index, certificate ->
            if (index > 0 && certificate.subjectX500Principal == certificate.issuerX500Principal) return@forEachIndexed
            fault(certificate, ca = index > 0)?.let {
                throw CertificateException("certificate of ${certificate.subjectX500Principal} refused: $it")
            }
        }
    }

    /** What of [certificate] is outside the profile; null when nothing is. */
    fun fault(certificate: X509Certificate, ca: Boolean): String? {
        if (certificate.version != 3) return "not version 3 (TS 33.310 clause 6.1.1)"
        if (certificate.sigAlgOID in REFUSED_SIGNATURES || (certificate.sigAlgOID == RSA_PSS && !pssWithSha2(certificate.sigAlgParams)))
            return "signature hash (TS 33.310 clause 6.1.1)"
        keyFault(certificate.publicKey)?.let { return "$it (TS 33.310 clause 6.1.1)" }
        val usage = certificate.keyUsage
        if (ca) return if (usage != null && usage[KEY_CERT_SIGN]) null else "CA without keyCertSign (TS 33.310 clause 6.1.4a)"
        if (usage == null || !usage[DIGITAL_SIGNATURE] || KEY_USAGE !in certificate.criticalExtensionOIDs.orEmpty())
            return "no critical key usage with digitalSignature (TS 33.310 clause 6.1.3a)"
        if (certificate.getExtensionValue(CRL_DISTRIBUTION_POINTS) == null) return "no CRL distribution point (TS 33.310 clause 6.1.3a)"
        return null
    }

    private fun keyFault(key: PublicKey): String? = when (key) {
        is RSAPublicKey -> when {
            key.modulus.bitLength() < 2048 -> "RSA key of ${key.modulus.bitLength()} bits"
            key.publicExponent < MIN_EXPONENT -> "RSA exponent below 65537"
            else -> null
        }
        is ECPublicKey -> key.params.curve.field.fieldSize.let { if (it < 256) "curve of $it bits" else null }
        // "Except curve25519, ed25519, and W-25519".
        else -> if (key.algorithm in setOf("Ed25519", "EdDSA", "1.3.101.112")) null else "public key algorithm"
    }

    /** [inner], taking only server certificates in the profile. */
    fun wrap(inner: X509ExtendedTrustManager): X509ExtendedTrustManager = object : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = inner.checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
            inner.checkClientTrusted(chain, authType, socket)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
            inner.checkClientTrusted(chain, authType, engine)
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            inner.checkServerTrusted(chain, authType); check(chain.toList())
        }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
            inner.checkServerTrusted(chain, authType, socket); check(chain.toList())
        }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
            inner.checkServerTrusted(chain, authType, engine); check(chain.toList())
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = inner.acceptedIssuers
    }
}
