package fi.opendefence.atak.voice.core.tls

import fi.opendefence.atak.voice.core.Audit
import fi.opendefence.atak.voice.core.log
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory

/**
 * The one place the voice link's TLS is built (crown jewel J3, plan §4.3). Platform JSSE only: PKIX over
 * exactly the anchors of a [Dial], never the system anchors, the platform defaults or a hand-written trust
 * manager. Every connection goes through [secure]: [harden]ed before its handshake and checked with
 * [requireTls13] after it.
 */
internal object Tls {
    // An in-memory store type that exists on the JVM and on Android; KeyStore.getDefaultType() is BKS there.
    private const val STORE_TYPE = "PKCS12"
    private const val TEMP_PASSWORD_CHARS = 32
    private const val TLS13 = "TLSv1.3"
    private val random = SecureRandom()

    /**
     * A socket factory that trusts exactly [Dial.anchors] and presents [Dial.key], from a TLSv1.3 context. A
     * context's name only sets its sockets' defaults, so [harden] still pins each socket to TLS 1.3. An empty
     * anchor set writes AUDIT `tls_rejected reason=no_anchor` and throws [GeneralSecurityException] before any
     * connection.
     */
    fun socketFactory(d: Dial): SSLSocketFactory {
        if (d.anchors.isEmpty()) {
            log.log(Audit, "tls_rejected reason=no_anchor")
            throw GeneralSecurityException("no trust anchor")
        }
        val context = SSLContext.getInstance(TLS13)
        context.init(keyManagers(d.key), trustManagers(d.anchors), null)
        return context.socketFactory
    }

    /** Layers TLS over the connected [socket] and completes the handshake. Closing the result closes [socket]. */
    fun secure(
        factory: SSLSocketFactory,
        socket: Socket,
        host: String,
        port: Int,
    ): SSLSocket {
        val tls = factory.createSocket(socket, host, port, true) as SSLSocket
        harden(tls, host)
        tls.startHandshake()
        requireTls13(tls)
        return tls
    }

    /**
     * Call before the handshake. TLS 1.3 only, with no fallback (B4); SNI is [host] without one trailing dot,
     * and none for an IP literal; and the platform checks that the server's certificate names [host]
     * (endpoint identification "HTTPS") during the handshake, so a chain from a trusted CA for another name
     * never completes one. Voice sets no hostname verifier of its own; on Android, Conscrypt makes this check with
     * the process's default hostname verifier, which ATAK and its plugins share. A host SNI cannot carry throws
     * [BadServerName].
     */
    fun harden(
        s: SSLSocket,
        host: String,
    ) {
        val params = s.sslParameters
        params.protocols = arrayOf(TLS13)
        params.serverNames = listOfNotNull(serverName(host))
        params.endpointIdentificationAlgorithm = "HTTPS"
        s.sslParameters = params
    }

    /** Call after the handshake: fails closed with [NotTls13] if anything but TLS 1.3 was negotiated. */
    fun requireTls13(s: SSLSocket) {
        if (s.session.protocol != TLS13) throw NotTls13()
    }

    // SNI carries DNS names only (RFC 6066 section 3). An IP literal is recognised by its form, with no lookup.
    private fun serverName(host: String): SNIHostName? {
        val name = host.removeSuffix(".")
        if (':' in name || (name.isNotEmpty() && name.all { it.isDigit() || it == '.' })) return null
        return try {
            SNIHostName(name)
        } catch (e: IllegalArgumentException) {
            throw BadServerName(e)
        }
    }

    private fun trustManagers(anchors: Set<X509Certificate>): Array<TrustManager> {
        val store = KeyStore.getInstance(STORE_TYPE)
        store.load(null, null)
        anchors.forEachIndexed { i, anchor -> store.setCertificateEntry("anchor$i", anchor) }
        val factory = TrustManagerFactory.getInstance("PKIX")
        factory.init(store)
        return factory.trustManagers
    }

    // The platform's default algorithm, which exists on the JVM (SunX509) and on Android (PKIX). The random
    // temporary password protects only this throwaway in-memory store, whose key the key manager holds anyway.
    // Our copy and its PasswordProtection are cleared here. SunX509 reads the entry at init; Conscrypt keeps a
    // clone of the password in the local factory until it is garbage-collected.
    private fun keyManagers(key: KeyStore.PrivateKeyEntry): Array<KeyManager> {
        val password = CharArray(TEMP_PASSWORD_CHARS) { 'a' + random.nextInt(26) }
        val protection = KeyStore.PasswordProtection(password)
        try {
            val store = KeyStore.getInstance(STORE_TYPE)
            store.load(null, null)
            store.setEntry("client", key, protection) // the selected entry only
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            factory.init(store, password)
            return factory.keyManagers
        } finally {
            password.fill('\u0000')
            protection.destroy()
        }
    }
}

/** A completed handshake that is not TLS 1.3. */
internal class NotTls13 : SSLException("negotiated protocol is not TLSv1.3")

/** A host that cannot be sent as a TLS server name (SNI); thrown by [Tls.harden], before the handshake. */
internal class BadServerName(
    cause: IllegalArgumentException,
) : SSLException("host is not a valid TLS server name", cause)
