// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.tls

import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * Everything one dial needs that can change between dials (plan §11.2). The `dial` supplier builds a new one
 * before every dial, so a re-enrolled key or a changed truststore applies on the next dial, and no field
 * outside that call holds the key.
 *
 * The caller supplies the key and the anchors, never a socket factory: [Tls.socketFactory] is the only place
 * that turns them into TLS. Not a data class, so no generated toString ever renders it.
 */
class Dial(
    /** The client key and its chain, from [ClientKey.select]. */
    val key: KeyStore.PrivateKeyEntry,
    /** The only certificates the server's chain may end at (plan §5.2). Empty means refuse. */
    val anchors: Set<X509Certificate>,
    /** The Mumble username, from `Username.of`. */
    val username: String,
)
