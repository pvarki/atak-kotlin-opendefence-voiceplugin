// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.tls

import fi.opendefence.atak.voice.core.audits
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.logged
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Plan §7 S4 "Connection" and the hostname check, on the JVM's SunJSSE. Production runs Conscrypt; S8 repeats
 * the trust cases on a device.
 */
class TlsConnectionTest {
    private val ours = TestCa.root("Platform CA")
    private val client = ours.client("Alpha")
    private val factory = Tls.socketFactory(Dial(client, setOf(ours.cert), "Alpha---a3f8b2VS1"))
    private val servers = mutableListOf<LoopbackServer>()

    @AfterTest
    fun closeServers() = servers.forEach { it.close() }

    private fun LoopbackServer.used() = also { servers += it }

    private fun serve(
        identity: KeyStore.PrivateKeyEntry,
        protocols: List<String> = listOf("TLSv1.3"),
    ) = LoopbackServer.tls(identity, setOf(ours.cert), protocols).used()

    @Test
    fun `harden allows only TLS 1_3, names the host for SNI and turns on endpoint identification`() {
        (factory.createSocket() as SSLSocket).use { socket ->
            Tls.harden(socket, HOST)
            assertContentEquals(arrayOf("TLSv1.3"), socket.enabledProtocols)
            assertEquals("HTTPS", socket.sslParameters.endpointIdentificationAlgorithm)
            assertEquals(listOf(HOST), socket.sslParameters.serverNames.map { (it as javax.net.ssl.SNIHostName).asciiName })
        }
    }

    @Test
    fun `harden sends no SNI for an IP literal and refuses a name SNI cannot carry`() {
        (factory.createSocket() as SSLSocket).use { socket ->
            for (ip in listOf("10.0.0.5", "::1", "fe80::1")) {
                Tls.harden(socket, ip)
                assertEquals(emptyList(), socket.sslParameters.serverNames, ip)
            }
            assertFailsWith<BadServerName> { Tls.harden(socket, "tak_host.example") }
            assertFailsWith<BadServerName> { Tls.harden(socket, "") }
        }
    }

    @Test
    fun `an IPv6 literal host matches the server's IP address SAN, with no SNI`() {
        val server = serve(ours.server("::1"))
        dial(factory, server.port, host = "::1").close()
        assertEquals(emptyList(), server.nextHandshake()!!.serverNames)
    }

    @Test
    fun `a trailing dot is dropped from the SNI name`() {
        val server = serve(ours.server(HOST))
        dial(factory, server.port, host = "$HOST.").close()
        assertEquals(listOf(HOST), server.nextHandshake()!!.serverNames)
    }

    @Test
    fun `a good chain negotiates TLS 1_3 and sends SNI`() {
        val server = serve(ours.server("voice")) // no dot: the JVM would not send SNI for it on its own
        dial(factory, server.port, host = "voice").close()
        val seen = server.nextHandshake()!!
        assertEquals("TLSv1.3", seen.protocol)
        assertEquals(listOf("voice"), seen.serverNames)
    }

    @Test
    fun `a wrong host is refused in the handshake`() {
        assertHostRefused(assertFailsWith<SSLHandshakeException> { dial(factory, serve(ours.server("other.test")).port) })
    }

    @Test
    fun `a client certificate from our CA is never a server certificate`() {
        // Another user's certificate, even with a CN equal to the host: clientAuth only and no SAN.
        val e = assertFailsWith<SSLHandshakeException> { dial(factory, serve(ours.client(HOST)).port) }
        assertTrue(causes(e).any { it is CertificateException }, "not a certificate refusal: ${causes(e)}")
    }

    @Test
    fun `a server that offers only TLS 1_2 is refused in the handshake`() {
        val server = serve(ours.server(HOST), protocols = listOf("TLSv1.2"))
        val e = assertFailsWith<SSLHandshakeException> { dial(factory, server.port) }
        // The client offers TLS 1.3 only, so the server's protocol_version alert ends the handshake before any
        // session exists: no NotTls13 and no certificate failure, only the alert. Whether that is a TLS refusal
        // (plan §4.3 item 1, §5.3) or a lost link (§11.2 classify) is open with the owner; the alert is pinned
        // so either answer can rely on it.
        assertTrue(causes(e).none { it is NotTls13 || it is CertificateException }, "${causes(e)}")
        assertTrue("protocol_version" in e.message.orEmpty(), "not a protocol_version alert: ${e.message}")
        assertEquals(null, server.nextHandshake()!!.protocol)
    }

    @Test
    fun `requireTls13 refuses a completed TLS 1_2 session`() {
        val server = serve(ours.server(HOST), protocols = listOf("TLSv1.2"))
        val raw = Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.port), TIMEOUT_MS) }
        (factory.createSocket(raw, HOST, server.port, true) as SSLSocket).use { socket ->
            socket.enabledProtocols = arrayOf("TLSv1.2") // what a socket that skipped harden could negotiate
            socket.startHandshake()
            assertEquals("TLSv1.2", socket.session.protocol)
            assertFailsWith<NotTls13> { Tls.requireTls13(socket) }
        }
    }

    @Test
    fun `a server that accepts TCP but never answers TLS times out`() {
        val server = LoopbackServer.silent().used()
        val started = System.nanoTime()
        val e = assertFailsWith<Exception> { dial(factory, server.port, timeoutMs = 300) }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(causes(e).any { it is SocketTimeoutException }, "not a timeout: ${causes(e)}")
        assertTrue(ms in 250..TIMEOUT_MS, "timed out after $ms ms")
    }

    @Test
    fun `a close mid-handshake fails the handshake at once, with no audit line`() {
        val server = LoopbackServer.closingMidHandshake().used()
        lateinit var e: Exception
        val started = System.nanoTime()
        val records = logged { e = assertFailsWith<Exception> { dial(factory, server.port) } }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < TIMEOUT_MS / 4, "took $ms ms of a $TIMEOUT_MS ms timeout")
        assertTrue(causes(e).none { it is SocketTimeoutException || it is CertificateException }, "${causes(e)}")
        assertEquals(emptyList(), audits(records))
    }
}
