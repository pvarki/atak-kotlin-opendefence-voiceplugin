// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.fixtures.TestCa.Companion.hoursFromNow
import fi.opendefence.atak.voice.core.identity.MumbleInstallId
import fi.opendefence.atak.voice.core.tls.ClientKey
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AtakIdentityTest {
    private val ca = TestCa.root("Platform CA")
    private val publicCa = TestCa.root("Public Root") // ATAK's truststore also holds a public chain
    private val uid = "test-device-uid"

    // Stands in for SslCertificate, which android.jar stubs on the JVM. Fixture leaves carry a single CN.
    private val cnOf: (X509Certificate) -> String? = { it.subjectX500Principal.getName(X500Principal.RFC2253).removePrefix("CN=") }

    private fun KeyStore.PrivateKeyEntry.leaf() = certificate as X509Certificate

    private fun selected(vararg entries: Pair<String, KeyStore.PrivateKeyEntry>): KeyStore.PrivateKeyEntry {
        val password = TestCa.password()
        return ClientKey.select(TestCa.pkcs12(password.copyOf(), entries.toMap()), password)
    }

    @Test
    fun `the anchors are only the CAs named as the leaf's issuer`() {
        val other = TestCa.root("Other CA")
        val leaf = ca.client("Alpha").leaf()
        assertEquals(setOf(ca.cert), anchorsFor(leaf, listOf(publicCa.cert, ca.cert, other.cert)))
    }

    @Test
    fun `an intermediate issuer is the anchor, not its root`() {
        val issuing = ca.intermediate("Platform Issuing CA")
        val leaf = issuing.client("Alpha").leaf()
        assertEquals(setOf(issuing.cert), anchorsFor(leaf, listOf(ca.cert, issuing.cert, publicCa.cert)))
    }

    @Test
    fun `no CA named as the issuer gives no anchors, and no system anchor is added`() {
        val leaf = ca.client("Alpha").leaf()
        assertEquals(emptySet(), anchorsFor(leaf, listOf(publicCa.cert)))
        assertEquals(emptySet(), anchorsFor(leaf, emptyList()))
    }

    @Test
    fun `a CA named as the issuer in the client chain is no anchor unless it signed the leaf`() {
        val impostor = TestCa.root("Platform CA")
        val leaf = ca.client("Alpha").leaf()
        assertEquals(emptySet(), anchorsFor(leaf, emptyList(), listOf(impostor.cert)))
        assertEquals(setOf(ca.cert), anchorsFor(leaf, emptyList(), listOf(impostor.cert, ca.cert)))
    }

    @Test
    fun `the client chain gives its issuer when the truststore holds only a public chain`() {
        val issuing = ca.intermediate("Platform Issuing CA")
        val key = selected("k" to issuing.client("Alpha"))
        assertEquals(setOf(issuing.cert), dialOf(key, listOf(publicCa.cert), uid, cnOf).anchors)
    }

    @Test
    fun `a bare client leaf and no truststore give no anchors`() {
        val alpha = ca.client("Alpha")
        val bare = KeyStore.PrivateKeyEntry(alpha.privateKey, arrayOf(alpha.certificate))
        assertEquals(emptySet(), dialOf(bare, emptyList(), uid, cnOf).anchors)
    }

    @Test
    fun `a CA re-keyed under the same name is an anchor beside the old one`() {
        val rekeyed = TestCa.root("Platform CA")
        val leaf = ca.client("Alpha").leaf()
        assertEquals(setOf(ca.cert, rekeyed.cert), anchorsFor(leaf, listOf(rekeyed.cert, publicCa.cert, ca.cert)))
    }

    @Test
    fun `the username is the selected leaf's CN and the device slot`() {
        val old = ca.client("Old Name", notBefore = hoursFromNow(-48))
        val new = ca.client("Alpha 1", notBefore = hoursFromNow(-2))
        val key = selected("a" to old, "b" to new)
        val dial = dialOf(key, listOf(publicCa.cert, ca.cert), uid, cnOf)
        assertEquals("Alpha_1---" + MumbleInstallId.slot(uid), dial.username)
        assertEquals(setOf(ca.cert), dial.anchors)
        assertSame(key, dial.key)
    }

    @Test
    fun `the CN is read from the selected leaf only`() {
        val key = selected("k" to ca.client("Alpha"))
        val seen = mutableListOf<X509Certificate>()
        dialOf(key, emptyList(), uid) { leaf ->
            seen += leaf
            "Alpha"
        }
        assertEquals(listOf(key.leaf()), seen)
    }

    @Test
    fun `a missing CN or one the server would read differently is refused`() {
        val key = selected("k" to ca.client("Alpha"))
        listOf(null, "", "   ", "Alpha---1", "Alpha-").forEach { cn ->
            assertFailsWith<IllegalArgumentException>("CN <$cn>") { dialOf(key, listOf(ca.cert), uid) { cn } }
        }
    }

    @Test
    fun `a missing or blank device UID is refused, never replaced`() {
        val key = selected("k" to ca.client("Alpha"))
        listOf(null, "", "  ").forEach { deviceUid ->
            assertFailsWith<IllegalArgumentException>("UID <$deviceUid>") { dialOf(key, listOf(ca.cert), deviceUid, cnOf) }
        }
    }

    private fun Pair<ByteArray, CharArray>.zeroed() = first.all { it == 0.toByte() } && second.all { it == '\u0000' }

    private fun clientStore(cn: String = "Alpha"): Pair<ByteArray, CharArray> {
        val password = TestCa.password()
        return TestCa.pkcs12(password.copyOf(), mapOf("k" to ca.client(cn))) to password
    }

    private fun trustStore(): Pair<ByteArray, CharArray> {
        val password = TestCa.password()
        return TestCa.pkcs12(password.copyOf(), emptyMap(), mapOf("platform" to ca.cert, "public" to publicCa.cert)) to password
    }

    @Test
    fun `both stores are zeroed once the dial is built`() {
        val client = clientStore()
        val trust = trustStore()
        val dial = dialFrom({ trust }, { client }, uid, cnOf)
        assertEquals(setOf(ca.cert), dial.anchors)
        assertTrue(client.zeroed())
        assertTrue(trust.zeroed())
    }

    @Test
    fun `no client certificate throws, and the truststore is still zeroed`() {
        val trust = trustStore()
        assertFailsWith<GeneralSecurityException> { dialFrom({ trust }, { null }, uid, cnOf) }
        assertTrue(trust.zeroed())
    }

    @Test
    fun `a truststore that does not load throws before the client store is read`() {
        val trust = trustStore().let { (p12, _) -> p12 to TestCa.password() } // the wrong password
        var clientRead = false
        val client: () -> Pair<ByteArray, CharArray>? = {
            clientRead = true
            clientStore()
        }
        assertFailsWith<IOException> { dialFrom({ trust }, client, uid, cnOf) }
        assertTrue(trust.zeroed())
        assertFalse(clientRead)
    }

    @Test
    fun `a refused CN throws, and both stores are still zeroed`() {
        val client = clientStore("Alpha---1")
        val trust = trustStore()
        assertFailsWith<IllegalArgumentException> { dialFrom({ trust }, { client }, uid, cnOf) }
        assertTrue(client.zeroed())
        assertTrue(trust.zeroed())
    }

    @Test
    fun `no truststore takes the anchor from the client chain`() {
        val client = clientStore()
        assertEquals(setOf(ca.cert), dialFrom({ null }, { client }, uid, cnOf).anchors)
        assertTrue(client.zeroed())
    }

    @Test
    fun `a password read that throws zeroes the store read before it`() {
        val p12 = clientStore().first
        assertFailsWith<IllegalStateException> { withPassword(p12) { error("credentials store failed") } }
        assertTrue(p12.all { it == 0.toByte() })
    }

    @Test
    fun `the truststore gives every certificate and is zeroed`() {
        val password = TestCa.password()
        val p12 = TestCa.pkcs12(password.copyOf(), emptyMap(), mapOf("platform" to ca.cert, "public" to publicCa.cert))
        assertEquals(setOf(ca.cert, publicCa.cert), certificatesIn(p12, password).toSet())
        assertTrue(p12.all { it == 0.toByte() })
        assertTrue(password.all { it == '\u0000' })
    }

    @Test
    fun `a truststore with the wrong password throws and is still zeroed`() {
        val p12 = TestCa.pkcs12(TestCa.password(), emptyMap(), mapOf("platform" to ca.cert))
        val wrong = TestCa.password()
        assertFailsWith<IOException> { certificatesIn(p12, wrong) }
        assertTrue(p12.all { it == 0.toByte() })
        assertTrue(wrong.all { it == '\u0000' })
    }
}
