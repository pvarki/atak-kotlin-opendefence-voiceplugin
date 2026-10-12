// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.tls

import fi.opendefence.atak.voice.core.Audit
import fi.opendefence.atak.voice.core.log
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory

/**
 * The one place the voice link's TLS is built (crown jewel J3, plan §4.3). Platform JSSE only: PKIX over
 * exactly the anchors of a [Dial], never the system anchors, the platform defaults or a hand-written trust
 * manager.
 */
internal object Tls {
    // An in-memory store type that exists on the JVM and on Android; KeyStore.getDefaultType() is BKS there.
    private const val STORE_TYPE = "PKCS12"
    private const val TEMP_PASSWORD_CHARS = 32
    private val random = SecureRandom()

    /**
     * A socket factory that trusts exactly [Dial.anchors] and presents [Dial.key]. An empty anchor set writes
     * AUDIT `tls_rejected reason=no_anchor` and throws [GeneralSecurityException] before any connection.
     */
    fun socketFactory(d: Dial): SSLSocketFactory {
        if (d.anchors.isEmpty()) {
            log.log(Audit, "tls_rejected reason=no_anchor")
            throw GeneralSecurityException("no trust anchor")
        }
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers(d.key), trustManagers(d.anchors), null)
        return context.socketFactory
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
