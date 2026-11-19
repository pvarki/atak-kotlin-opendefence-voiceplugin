package fi.opendefence.atak.voice.core.fixtures

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * A server on 127.0.0.1 and an ephemeral port, for tests that must stay offline. It serves one connection at
 * a time on a daemon thread until [close]. Build it with [tls], [silent] or [closingMidHandshake].
 */
class LoopbackServer private constructor(
    private val server: ServerSocket,
    private val handle: LoopbackServer.(Socket) -> Unit,
) : Closeable {
    /** What the TLS server saw of one connection. */
    class Handshake(
        /** The negotiated protocol, or null when the handshake failed. */
        val protocol: String?,
        /** The client's certificate chain; empty when it sent none. */
        val clientChain: List<X509Certificate>,
        /** Why the handshake or the exchange failed, if it did. */
        val error: Exception?,
        /** The SNI host names the client sent. */
        val serverNames: List<String> = emptyList(),
    )

    /** The port to dial on the loopback address. */
    val port: Int = server.localPort

    private val handshakes = LinkedBlockingQueue<Handshake>()
    private val open: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    private val thread = Thread(::serve, "loopback-server").apply { isDaemon = true }

    init {
        thread.start()
    }

    /** The next connection the TLS server finished with, waiting at most [timeoutMs]; null on a timeout. */
    fun nextHandshake(timeoutMs: Long = 5_000): Handshake? = handshakes.poll(timeoutMs, TimeUnit.MILLISECONDS)

    private fun serve() {
        while (true) {
            val socket =
                try {
                    server.accept()
                } catch (_: IOException) {
                    return // closed
                }
            open += socket
            try {
                socket.soTimeout = PEER_TIMEOUT_MS
                handle(socket)
            } catch (_: IOException) {
                // the peer went away; the next connection is served as usual
            } finally {
                open -= socket
                socket.close()
            }
        }
    }

    override fun close() {
        server.close()
        synchronized(open) { open.toList() }.forEach { it.close() }
        thread.join(PEER_TIMEOUT_MS.toLong())
    }

    companion object {
        /**
         * 127.0.0.1, which the test certificates name and the tests dial. Not `InetAddress.getLoopbackAddress()`: on
         * Android that is ::1, and a server there refuses a dial of 127.0.0.1.
         */
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** The byte the TLS server sends after its handshake, so a client can prove the data path. */
        const val GREETING = 42
        private const val PEER_TIMEOUT_MS = 5_000

        /**
         * A TLS server that presents [identity] (its chain exactly as given), accepts only [protocols] and asks
         * for a client certificate issued under [clientCa]. After a handshake it runs [exchange], which owns the
         * connection until it returns; the default sends [GREETING], then reads until the client goes away.
         */
        fun tls(
            identity: KeyStore.PrivateKeyEntry,
            clientCa: Set<X509Certificate>,
            protocols: List<String> = listOf("TLSv1.3"),
            exchange: (SSLSocket) -> Unit = ::greet,
        ): LoopbackServer {
            val factory = context(identity, clientCa).serverSocketFactory
            val server = factory.createServerSocket(0, 1, LOOPBACK) as SSLServerSocket
            server.enabledProtocols = protocols.toTypedArray()
            server.wantClientAuth = true
            return LoopbackServer(server) { socket ->
                val tls = socket as SSLSocket
                val outcome =
                    try {
                        tls.startHandshake()
                        val chain = tls.session.peerCertificatesOrEmpty()
                        val sni = (tls.session as ExtendedSSLSession).requestedServerNames.map { (it as SNIHostName).asciiName }
                        Handshake(tls.session.protocol, chain, null, sni)
                    } catch (e: IOException) {
                        Handshake(null, emptyList(), e)
                    }
                handshakes += outcome
                if (outcome.error == null) exchange(tls)
            }
        }

        private fun greet(socket: SSLSocket) {
            socket.outputStream.write(GREETING)
            socket.outputStream.flush()
            drain(socket)
        }

        /** Accepts TCP and reads what arrives, but never answers: a TLS handshake against it times out. */
        fun silent(): LoopbackServer = LoopbackServer(plain()) { drain(it) }

        /** Reads the first bytes of the client's hello, then closes the connection. */
        fun closingMidHandshake(): LoopbackServer =
            LoopbackServer(plain()) { socket ->
                DataInputStream(socket.inputStream).readFully(ByteArray(5)) // one TLS record header
            }

        private fun plain() = ServerSocket(0, 1, LOOPBACK)

        private fun drain(socket: Socket) {
            val buffer = ByteArray(1024)
            while (socket.getInputStream().read(buffer) >= 0) continue
        }

        private fun javax.net.ssl.SSLSession.peerCertificatesOrEmpty(): List<X509Certificate> =
            try {
                peerCertificates.map { it as X509Certificate }
            } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
                emptyList()
            }

        private fun context(
            identity: KeyStore.PrivateKeyEntry,
            clientCa: Set<X509Certificate>,
        ): SSLContext {
            val password = TestCa.password()
            val keys = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            keys.setEntry("server", identity, KeyStore.PasswordProtection(password))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
            val trust = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            clientCa.forEachIndexed { i, cert -> trust.setCertificateEntry("ca$i", cert) }
            val tmf = TrustManagerFactory.getInstance("PKIX").apply { init(trust) }
            // A TLSv1.3 context still serves TLS 1.2 when [tls] enables only that, for the refusal cases.
            return SSLContext.getInstance("TLSv1.3").apply { init(kmf.keyManagers, tmf.trustManagers, null) }
        }
    }
}
