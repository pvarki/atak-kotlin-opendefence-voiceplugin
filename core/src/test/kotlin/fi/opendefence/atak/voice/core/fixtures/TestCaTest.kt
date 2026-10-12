// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.fixtures

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The fixture itself: the chains it issues are what the TLS tests assume them to be.
class TestCaTest {
    private fun validates(
        chain: List<X509Certificate>,
        anchor: X509Certificate,
    ) {
        val params = PKIXParameters(setOf(TrustAnchor(anchor, null))).apply { isRevocationEnabled = false }
        CertPathValidator.getInstance("PKIX").validate(CertificateFactory.getInstance("X.509").generateCertPath(chain), params)
    }

    @Test
    fun `a server leaf names its host and chains through the intermediate to the root`() {
        val root = TestCa.root()
        val entry = root.intermediate().server("voice.test")
        val chain = entry.certificateChain.map { it as X509Certificate }
        assertEquals(3, chain.size)
        assertEquals(listOf(2 to "voice.test"), chain[0].subjectAlternativeNames.map { (it[0] as Int) to (it[1] as String) })
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), chain[0].extendedKeyUsage)
        assertEquals(-1, chain[0].basicConstraints)
        assertTrue(chain[1].basicConstraints >= 0)
        validates(chain.dropLast(1), root.cert)
    }

    @Test
    fun `a client leaf carries its CN, clientAuth only and no SAN`() {
        val chain =
            TestCa
                .root()
                .client("Alpha One")
                .certificateChain
                .map { it as X509Certificate }
        assertEquals("CN=Alpha One", chain[0].subjectX500Principal.name)
        assertEquals(listOf("1.3.6.1.5.5.7.3.2"), chain[0].extendedKeyUsage)
        assertEquals(null, chain[0].subjectAlternativeNames)
    }

    @Test
    fun `pkcs12 round-trips keys and certificates under their aliases`() {
        val ca = TestCa.root()
        val password = TestCa.password()
        val bytes = TestCa.pkcs12(password, mapOf("me" to ca.client("me")), mapOf("ca" to ca.cert))
        val store = KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(bytes), password) }
        assertTrue(store.isKeyEntry("me"))
        assertTrue(store.isCertificateEntry("ca"))
    }
}
