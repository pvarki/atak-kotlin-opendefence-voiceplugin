package fi.opendefence.atak.voice

import android.net.http.SslCertificate
import com.atakmap.android.maps.MapView
import com.atakmap.comms.NetConnectString
import com.atakmap.comms.TAKServerListener
import com.atakmap.net.AtakAuthenticationDatabase
import com.atakmap.net.AtakCertificateDatabase
import fi.opendefence.atak.voice.core.identity.MumbleInstallId
import fi.opendefence.atak.voice.core.identity.Username
import fi.opendefence.atak.voice.core.tls.ClientKey
import fi.opendefence.atak.voice.core.tls.Dial
import gov.tak.api.engine.net.ICertificateStore
import gov.tak.api.engine.net.ICredentialsStore
import java.io.ByteArrayInputStream
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * The voice identity, read from ATAK (plan §5.1, §5.2, §11.2): ATAK's TAK servers, and for one dial the client key,
 * the server anchors and the username.
 *
 * Crown jewel J1. [load] reads ATAK's stores each time it runs, inside the voice client's dial supplier before
 * every dial, so a re-enrolled certificate applies on the next dial. It keeps nothing: the PKCS#12 bytes and our
 * CharArray copies of their passwords are zeroed before it returns or throws, and no field in :app holds a key, a
 * password or a [Dial]. ATAK returns each password as a String, which cannot be zeroed; :app keeps no reference
 * to it.
 */
object AtakIdentity {
    /** ATAK's configured TAK servers, in TAKServerListener order, each with its name and whether it is connected. */
    internal fun servers(): List<AtakServer> =
        TAKServerListener
            .getInstance()
            ?.servers
            .orEmpty()
            .mapNotNull { s ->
                NetConnectString
                    .fromString(s.connectString)
                    ?.takeIf { !it.host.isNullOrBlank() }
                    ?.let { AtakServer(TakServer(it.host, it.port), s.description?.takeIf(String::isNotBlank) ?: it.host, s.isConnected) }
            }

    /**
     * A [Dial] for [server] from ATAK's stores as they are now. It throws when ATAK holds no usable identity, which
     * the client turns into a NO_IDENTITY refusal. No issuer of the client leaf, in the truststore or the client's
     * own chain, gives no anchors, which the TLS builder refuses with AUDIT `tls_rejected reason=no_anchor`.
     */
    fun load(server: TakServer): Dial =
        dialFrom(
            trustStore = { read(ICertificateStore.TYPE_TRUST_STORE_CA, ICredentialsStore.Credentials.TYPE_caPassword, server) },
            clientStore = {
                read(ICertificateStore.TYPE_CLIENT_CERTIFICATE, ICredentialsStore.Credentials.TYPE_clientPassword, server)
            },
            deviceUid = MapView.getDeviceUid(),
            commonName = ::commonName,
        )

    // ATAK's entry for this server, else its default (plan §5.1). ATAK saves certificates per host and port; this
    // lookup tries the exact port, then the host alone, as KeyManagerFactory.getKeyManagers(NetConnectString) does
    // for ATAK's own TAK link. The password is keyed by host, as there, falling back to the default password when
    // ATAK keeps none for the server.
    private fun read(
        type: String,
        passwordType: String,
        server: TakServer,
    ): Pair<ByteArray, CharArray>? {
        val perServer = AtakCertificateDatabase.getCertificateForServerAndPort(type, server.host, server.port)
        val p12 = perServer ?: AtakCertificateDatabase.getCertificate(type) ?: return null
        return withPassword(p12) {
            val credentials =
                perServer?.let { AtakAuthenticationDatabase.getCredentials(passwordType, server.host) }
                    ?: AtakAuthenticationDatabase.getCredentials(passwordType)
            credentials?.password
        }
    }

    // The platform's own parser: identity parsing is never hand-rolled, and javax.naming is not on Android.
    private fun commonName(leaf: X509Certificate): String = SslCertificate(leaf).issuedTo.cName
}

/** A TAK server as ATAK keys its certificates: the host and port of its connect string. */
data class TakServer(
    val host: String,
    val port: Int,
)

/**
 * Option A of plan §5.2 (B3): only the CAs whose subject is the client leaf's issuer, from the truststore and from
 * the client's own [chain]; a chain CA must also have signed the leaf. A platform whose truststore holds only its
 * public chain still ships its CA beside the leaf. No public CA can then vouch for the voice server, and the CA
 * that vouches for this device vouches for the server. Option B would be `trust.toSet()`. System anchors are
 * never added.
 */
fun anchorsFor(
    leaf: X509Certificate,
    trust: Collection<X509Certificate>,
    chain: Collection<X509Certificate> = emptyList(),
): Set<X509Certificate> =
    (trust + chain.filter { it.signed(leaf) }).filterTo(HashSet()) { it.subjectX500Principal == leaf.issuerX500Principal }

private fun X509Certificate.signed(leaf: X509Certificate): Boolean =
    try {
        leaf.verify(publicKey)
        true
    } catch (e: GeneralSecurityException) {
        false
    }

/**
 * The [Dial] from ATAK's stores, as PKCS#12 bytes and a CharArray copy of their password: [trustStore] first,
 * then [clientStore]. Both arrays of every pair read are zeroed before it returns or throws. No client
 * certificate throws [GeneralSecurityException]; a truststore that does not load throws before the client store
 * is read.
 */
internal fun dialFrom(
    trustStore: () -> Pair<ByteArray, CharArray>?,
    clientStore: () -> Pair<ByteArray, CharArray>?,
    deviceUid: String?,
    commonName: (X509Certificate) -> String?,
): Dial {
    val trust = trustStore()?.let { (p12, password) -> certificatesIn(p12, password) }.orEmpty()
    val (p12, password) = clientStore() ?: throw GeneralSecurityException("no client certificate in ATAK")
    return dialOf(ClientKey.select(p12, password), trust, deviceUid, commonName)
}

/**
 * The [Dial] for a selected client [key]: the anchors for its leaf from [trust] and the key's chain, and the username
 * from the leaf's CN and the slot of [deviceUid]. A missing or refused CN and a blank UID throw
 * [IllegalArgumentException]; there is no fallback name and no fallback UID (plan §5.1).
 */
internal fun dialOf(
    key: KeyStore.PrivateKeyEntry,
    trust: Collection<X509Certificate>,
    deviceUid: String?,
    commonName: (X509Certificate) -> String?,
): Dial {
    val leaf = key.certificate as X509Certificate // ClientKey selects X.509 entries only
    val username = Username.of(commonName(leaf).orEmpty(), MumbleInstallId.slot(deviceUid.orEmpty()))
    val chain = key.certificateChain.drop(1).filterIsInstance<X509Certificate>() // never the leaf itself
    return Dial(key, anchorsFor(leaf, trust, chain), username)
}

/**
 * [p12] with a CharArray copy of the password [password] reads; [p12] is zeroed when that read throws. The String
 * itself cannot be zeroed: only the copy is, by whoever loads the pair.
 */
internal fun withPassword(
    p12: ByteArray,
    password: () -> String?,
): Pair<ByteArray, CharArray> =
    try {
        p12 to password().orEmpty().toCharArray()
    } catch (e: Throwable) {
        p12.fill(0)
        throw e
    }

/** Every certificate in a PKCS#12 truststore. [p12] and [password] are zeroed before it returns or throws. */
internal fun certificatesIn(
    p12: ByteArray,
    password: CharArray,
): List<X509Certificate> =
    try {
        val store = KeyStore.getInstance("PKCS12")
        store.load(ByteArrayInputStream(p12), password)
        store.aliases().toList().mapNotNull { store.getCertificate(it) as? X509Certificate }
    } finally {
        p12.fill(0)
        password.fill('\u0000')
    }
