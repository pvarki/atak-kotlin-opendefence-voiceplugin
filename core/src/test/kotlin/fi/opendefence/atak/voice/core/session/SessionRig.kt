// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.tls.Tls
import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The address every session test dials; the fake Murmur's certificate names it in an IP SAN. */
internal const val HOST = "127.0.0.1"

/**
 * A session against a [FakeMurmur], or against any loopback port, with its events in a queue. The fake
 * Murmur's certificate comes from the platform CA, which is also the client's only anchor.
 */
internal class SessionRig(
    private val readTimeoutMs: Int = MumbleSession.READ_TIMEOUT_MS,
    private val timing: Boolean = false,
) : Closeable {
    val ca = TestCa.root("Platform CA")
    val factory = Tls.socketFactory(Dial(ca.client("Alpha"), setOf(ca.cert), "Alpha---a3f8b2VS1"))
    val murmur: FakeMurmur by lazy { FakeMurmur.start(ca.server(HOST), setOf(ca.cert)).also { closeables += it } }
    val events = LinkedBlockingQueue<Event>()
    val threads = LinkedBlockingQueue<String>()

    /** For each [Event.Ended], whether the session's socket was already closed when it was posted. */
    val closedAtEnd = LinkedBlockingQueue<Boolean>()

    /** False: every post is refused, as after the core scheduler shut down. */
    @Volatile
    var accepting = true
    private val closeables = mutableListOf<Closeable>()
    private val sessions = mutableListOf<MumbleSession>()

    fun session(port: Int = murmur.port): MumbleSession {
        lateinit var s: MumbleSession
        s =
            MumbleSession(factory, HOST, port, { e ->
                if (accepting) {
                    threads += Thread.currentThread().name
                    if (e is Event.Ended) closedAtEnd += s.socketClosed
                    events += e
                }
                accepting
            }, readTimeoutMs = readTimeoutMs, timing = timing)
        return s.also { sessions += it }
    }

    /** Fails unless the last [Event.Ended] was posted after the socket closed (plan §11.4). */
    fun assertClosedBeforeEnded() = assertEquals(true, closedAtEnd.poll(), "Ended was posted with the socket open")

    /** A started session that reached [Event.Secured], and the fake Murmur's side of it. */
    fun secured(): Pair<MumbleSession, FakeMurmur.Peer> {
        val s = session().apply { start() }
        assertIs<Event.Secured>(next())
        return s to murmur.accept()
    }

    fun next(timeoutMs: Long = 5_000): Event? = events.poll(timeoutMs, TimeUnit.MILLISECONDS)

    /** The next event, which must be a message of type [T]. */
    inline fun <reified T> message(): T {
        val e = assertIs<Event.Message>(next())
        return assertIs<T>(e.body)
    }

    fun assertQuiet(ms: Long = 200) = assertNull(next(ms), "an unexpected event")

    fun <T : Closeable> using(c: T): T = c.also { closeables += it }

    /** Fails unless [s]'s thread ends within [ms]. */
    fun assertExits(
        s: MumbleSession,
        ms: Long = 2_000,
    ) {
        s.thread.join(ms)
        assertTrue(!s.thread.isAlive, "the session thread is still running")
    }

    override fun close() {
        sessions.forEach { it.close() }
        closeables.forEach { it.close() }
    }
}
