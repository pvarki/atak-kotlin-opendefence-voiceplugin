package fi.opendefence.atak.voice.audio.tls

import androidx.test.ext.junit.runners.AndroidJUnit4
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.VoiceClient
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.tls.Dial
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The loopback address, which the servers' certificates name as an IP address. */
private const val HOST = "127.0.0.1"

/** Well inside FakeMurmur's 5 s idle timeout during a handshake. */
private const val WAIT_MS = 3_000L

/** Mumble's message types, as the server sees them (:core's own constants are internal). */
private const val VERSION = 0
private const val AUTHENTICATE = 2
private const val SERVER_SYNC = 5

/** A ServerSync with session 1: field 1, varint. */
private val SERVER_SYNC_SESSION_1 = byteArrayOf(0x08, 0x01)

/**
 * The S4 trust cases on a device (plan §7 S8 commit 4, J3): the same :core code on the platform's Conscrypt and
 * PKIX, through the public VoiceClient against the test fixtures' fake Murmur on loopback, under the test APK's
 * default network security config. The test CAs exist only in memory, in no system trust store, so the cases that
 * reach SYNCED (the root, and an intermediate, as the only anchor) show that the platform's factory honours the
 * supplied anchors (plan §4.3 item 4). The wrong-CA case shows only that an unknown root is refused, which the system
 * anchors would refuse too. The owner runs it at S9 and at every release.
 */
@RunWith(AndroidJUnit4::class)
class TlsOnDeviceTest {
    private val ca = TestCa.root("Platform CA")
    private val core = Executors.newSingleThreadScheduledExecutor { Thread(it, "odvoice-core") }
    private val states = LinkedBlockingQueue<VoiceState>()
    private val audits = LinkedBlockingQueue<String>()
    private val servers = mutableListOf<FakeMurmur>()
    private val clients = mutableListOf<VoiceClient>()
    private val logger = Logger.getLogger("ODVoice")
    private val audit =
        object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.level.intValue() > Level.SEVERE.intValue()) audits += record.message
            }

            override fun flush() = Unit

            override fun close() = Unit
        }

    @Before
    fun listen() = logger.addHandler(audit)

    @After
    fun close() {
        clients.forEach { it.disconnect() }
        core.shutdownNow()
        servers.forEach { it.close() }
        logger.removeHandler(audit)
    }

    /** A fake Murmur presenting [identity] over [protocols], and a client dialing it that trusts [anchors]. */
    private fun dial(
        identity: KeyStore.PrivateKeyEntry,
        anchors: Set<X509Certificate>,
        protocols: List<String> = listOf("TLSv1.3"),
    ): FakeMurmur {
        val murmur = FakeMurmur.start(identity, setOf(ca.cert), protocols).also { servers += it }
        val client = VoiceClient({ Dial(ca.client("Alpha"), anchors, "Alpha---a3f8b2VS1") }, HOST, murmur.port, core)
        clients += client
        client.onState = { states += it }
        client.connect()
        return murmur
    }

    /** The first published state that matches [p]; fails after [WAIT_MS]. */
    private fun await(p: (VoiceState) -> Boolean): VoiceState {
        while (true) {
            val s = states.poll(WAIT_MS, TimeUnit.MILLISECONDS) ?: throw AssertionError("no matching state within $WAIT_MS ms")
            if (p(s)) return s
        }
    }

    private fun assertRefused(reason: String) {
        val refused = await { it.link == Link.REFUSED || it.link == Link.BACKOFF }
        assertEquals(Link.REFUSED, refused.link)
        assertEquals(Refusal.TLS, refused.refusal)
        assertEquals("tls_rejected reason=$reason", audits.poll(WAIT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aServerUnderAnotherCaIsRefused() {
        dial(TestCa.root("Public CA").server(HOST), setOf(ca.cert))
        assertRefused("anchor")
    }

    @Test
    fun aServerCertificateForAnotherHostIsRefused() {
        dial(ca.server("voice.test"), setOf(ca.cert))
        assertRefused("host")
    }

    @Test
    fun aTls12OnlyServerIsRefusedAsProtocol() {
        dial(ca.server(HOST), setOf(ca.cert), protocols = listOf("TLSv1.2"))
        assertRefused("protocol") // Conscrypt's form of the protocol_version alert
    }

    /** The handshake completed and the client authenticated: a ServerSync brings it to SYNCED, with no AUDIT line. */
    private fun assertSyncs(murmur: FakeMurmur) {
        val peer = murmur.accept(WAIT_MS)
        peer.expect(VERSION, WAIT_MS) // the client's first frame, as in Mumble's handshake
        peer.expect(AUTHENTICATE, WAIT_MS)
        peer.sendRaw(SERVER_SYNC, SERVER_SYNC_SESSION_1)
        assertEquals(Link.SYNCED, await { it.link != Link.CONNECTING }.link)
        assertEquals(null, audits.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aServerUnderTheRootAnchorSyncs() {
        assertSyncs(dial(ca.server(HOST), setOf(ca.cert)))
    }

    @Test
    fun anIntermediateCaAsTheAnchorSyncs() {
        val intermediate = ca.intermediate()
        assertSyncs(dial(intermediate.server(HOST), setOf(intermediate.cert)))
    }
}
