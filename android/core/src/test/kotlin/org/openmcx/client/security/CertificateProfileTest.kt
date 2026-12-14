//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.security

import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509ExtendedTrustManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The profile of server certificates (TS 33.310 clause 6.1), on the certificates of resources/profile (make.sh). */
class CertificateProfileTest {
    private fun certificate(name: String): X509Certificate =
        Pem.certificates(javaClass.getResource("/profile/$name.crt")!!.readText()).single()

    @Test
    fun certificatesInTheProfile() {
        for (name in listOf("good", "good-rsa", "good-pss")) assertEquals(name, null, CertificateProfile.fault(certificate(name), ca = false))
        assertEquals(null, CertificateProfile.fault(certificate("ca"), ca = true))
        CertificateProfile.check(listOf(certificate("good"), certificate("ca")))
    }

    @Test
    fun certificatesOutsideTheProfile() {
        val faults = mapOf(
            "no-point" to "distribution point", "no-usage" to "key usage", "usage-not-critical" to "key usage",
            "other-usage" to "key usage", "exponent-3" to "exponent", "rsa-1024" to "1024", "p-224" to "224", "sha1" to "hash", "sha1-pss" to "hash",
        )
        for ((name, part) in faults) {
            val fault = CertificateProfile.fault(certificate(name), ca = false)
            assertNotNull(name, fault)
            assertTrue("$name: $fault", fault!!.contains(part))
        }
        assertNotNull("a server certificate is no CA", CertificateProfile.fault(certificate("good"), ca = true))
    }

    /** The trust managers of every TLS context, those for the IdMS too, refuse what the platform alone takes. */
    @Test
    fun theTrustManagersRefuseThem() {
        val ca = certificate("ca")
        val trust = Pem.trustManagers(Pem.trustStore(listOf(ca))).single() as X509ExtendedTrustManager
        trust.checkServerTrusted(arrayOf(certificate("good")), "ECDHE_ECDSA")
        Pem.trustWithSystem(listOf(ca)).checkServerTrusted(arrayOf(certificate("no-point")), "ECDHE_ECDSA")
        for (checked in listOf(trust, CertificateProfile.wrap(Pem.trustWithSystem(listOf(ca)))))
            assertThrows(CertificateException::class.java) { checked.checkServerTrusted(arrayOf(certificate("no-point")), "ECDHE_ECDSA") }
    }
}
