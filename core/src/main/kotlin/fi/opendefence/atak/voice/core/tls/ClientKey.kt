// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleAuth.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.tls

import java.io.ByteArrayInputStream
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Picks the TLS client key from ATAK's client PKCS#12 (crown jewel J1). A re-enrolled device can hold the old
 * and the new certificate side by side, and alias order is implementation-defined, so the key is the entry
 * whose certificate is valid at `now` with the latest `notBefore`.
 */
object ClientKey {
    /**
     * The key entry valid at [now] with the latest `notBefore`. Throws [GeneralSecurityException] when no
     * entry is valid, and [java.io.IOException] for a malformed file or a wrong password.
     *
     * [p12] and [password] are zeroed before this returns or throws, so the caller holds no copy of the file
     * or its password afterwards. The returned entry is the only thing that outlives the call.
     */
    fun select(
        p12: ByteArray,
        password: CharArray,
        now: Date = Date(),
    ): KeyStore.PrivateKeyEntry {
        val protection = KeyStore.PasswordProtection(password) // a copy, destroyed below
        try {
            val store = KeyStore.getInstance("PKCS12")
            store.load(ByteArrayInputStream(p12), password)
            return store
                .aliases()
                .toList()
                .filter { store.isKeyEntry(it) }
                .mapNotNull { store.getEntry(it, protection) as? KeyStore.PrivateKeyEntry }
                .filter { (it.certificate as? X509Certificate)?.validAt(now) == true }
                .maxByOrNull { (it.certificate as X509Certificate).notBefore }
                ?: throw GeneralSecurityException("no client key valid now")
        } finally {
            p12.fill(0)
            password.fill('\u0000')
            protection.destroy()
        }
    }

    private fun X509Certificate.validAt(now: Date): Boolean =
        try {
            checkValidity(now)
            true
        } catch (_: CertificateException) {
            false // expired or not yet valid
        }
}
