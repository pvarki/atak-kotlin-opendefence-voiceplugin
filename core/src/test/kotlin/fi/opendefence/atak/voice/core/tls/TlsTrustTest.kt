// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.tls

import fi.opendefence.atak.voice.core.Audit
import fi.opendefence.atak.voice.core.audits
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.fixtures.TestCa.Companion.hoursFromNow
import fi.opendefence.atak.voice.core.logged
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Plan §7 S4 "Chains", on the JVM's SunJSSE. Production runs Conscrypt; S8 repeats these on a device.
 * Every server here is a loopback fixture with a CA made for the test.
 */
class TlsTrustTest {
    private val ours = TestCa.root("Platform CA")
    private val client = ours.client("Alpha")
    private val servers = mutableListOf<LoopbackServer>()

    @AfterTest
    fun closeServers() = servers.forEach { it.close() }

    private fun serve(identity: KeyStore.PrivateKeyEntry) = LoopbackServer.tls(identity, setOf(ours.cert)).also { servers += it }

    private fun dial(
        server: LoopbackServer,
        vararg anchors: X509Certificate,
    ) = dial(Tls.socketFactory(Dial(client, anchors.toSet(), "Alpha---a3f8b2VS1")), server.port)

    private fun leafOnly(entry: KeyStore.PrivateKeyEntry) = KeyStore.PrivateKeyEntry(entry.privateKey, arrayOf(entry.certificateChain[0]))

    @Test
    fun `a good chain is accepted and the client presents the dial's key`() {
        val server = serve(ours.server(HOST))
        dial(server, ours.cert).close()
        val seen = server.nextHandshake()!!
        assertEquals(null, seen.error)
        assertEquals(client.certificate, seen.clientChain.first())
    }

    @Test
    fun `a chain through an intermediate reaches the root anchor`() {
        dial(serve(ours.intermediate().server(HOST)), ours.cert).close()
    }

    @Test
    fun `a chain from a second, public CA for the right host is refused`() {
        val public = TestCa.root("Public CA")
        assertChainRefused(assertFailsWith<SSLHandshakeException> { dial(serve(public.server(HOST)), ours.cert) })
    }

    @Test
    fun `a CA the platform trusts by default is still refused`() {
        val public = TestCa.root("Public CA")
        val server = serve(public.server(HOST))
        withDefaultTrustStore(public.cert) {
            // The premise: the platform's default trust manager accepts this server.
            val defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
            val platform = SSLContext.getInstance("TLS").apply { init(null, defaults.trustManagers, null) }
            dial(platform.socketFactory, server.port).close()
            // Our anchors alone, never the platform's on top of them.
            assertChainRefused(assertFailsWith<SSLHandshakeException> { dial(server, ours.cert) })
        }
    }

    @Test
    fun `a leaf-only chain is accepted when its issuer is the anchor`() {
        dial(serve(leafOnly(ours.server(HOST))), ours.cert).close()
    }

    @Test
    fun `a leaf-only chain from an intermediate is refused when only the root is an anchor`() {
        val e = assertFailsWith<SSLHandshakeException> { dial(serve(leafOnly(ours.intermediate().server(HOST))), ours.cert) }
        assertChainRefused(e) // the client never fetches a missing intermediate
    }

    @Test
    fun `leaf, intermediate and root, with the intermediate as the anchor, is accepted`() {
        val intermediate = ours.intermediate()
        val identity = intermediate.server(HOST)
        assertEquals(3, identity.certificateChain.size)
        dial(serve(identity), intermediate.cert).close()
    }

    @Test
    fun `an expired server certificate is refused`() {
        val expired = ours.server(HOST, notBefore = hoursFromNow(-48), notAfter = hoursFromNow(-1))
        assertChainRefused(assertFailsWith<SSLHandshakeException> { dial(serve(expired), ours.cert) })
    }

    @Test
    fun `an empty anchor set writes the audit line and builds no factory`() {
        val records =
            logged {
                assertFailsWith<GeneralSecurityException> { Tls.socketFactory(Dial(client, emptySet(), "Alpha---a3f8b2VS1")) }
            }
        assertEquals(listOf(Audit to "tls_rejected reason=no_anchor"), records.map { it.level to it.message })
    }

    @Test
    fun `a good dial writes no audit line`() {
        val server = serve(ours.server(HOST))
        val records = logged { dial(server, ours.cert).close() }
        assertEquals(emptyList(), audits(records))
    }

    /** Runs [block] with the JVM's default trust store holding only [root], then restores the defaults. */
    private fun withDefaultTrustStore(
        root: X509Certificate,
        block: () -> Unit,
    ) {
        val properties = listOf("javax.net.ssl.trustStore", "javax.net.ssl.trustStoreType", "javax.net.ssl.trustStorePassword")
        val saved = properties.associateWith { System.getProperty(it) }
        val file = File.createTempFile("default-roots", ".p12")
        try {
            val password = TestCa.password()
            file.writeBytes(TestCa.pkcs12(password, emptyMap(), mapOf("public" to root)))
            System.setProperty(properties[0], file.path)
            System.setProperty(properties[1], "PKCS12")
            System.setProperty(properties[2], String(password))
            block()
        } finally {
            saved.forEach { (name, value) -> if (value == null) System.clearProperty(name) else System.setProperty(name, value) }
            file.delete()
        }
    }
}
