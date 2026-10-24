// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.fixtures.ManualScheduler
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.session.Event
import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import java.io.Closeable
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The address every client test dials; the fake Murmur's certificate names it in an IP SAN. */
internal const val CLIENT_HOST = "127.0.0.1"

/** Our username, and the session Murmur gives us in these tests. */
internal const val USERNAME = "Alpha---a3f8b2VS1"
internal const val SELF = 7

/**
 * The standard tree below the root (PV channels.py at 841f2da), as (id, parent, name). Nets 11 `Units/A/Red`, 12
 * `Teams/Red`, 13 `Missions/Red`, 14 `Missions/Guard`.
 */
private val TREE =
    listOf(
        Triple(1, 0, "Units"),
        Triple(2, 0, "Missions"),
        Triple(3, 0, "Teams"),
        Triple(4, 0, "Roles"),
        Triple(10, 1, "A"),
        Triple(11, 10, "Red"),
        Triple(12, 3, "Red"),
        Triple(13, 2, "Red"),
        Triple(14, 2, "Guard"),
    )

/** The channels of the standard tree with the root: the permission queries after a sync or a flush. */
internal val TREE_SIZE = TREE.size + 1

/** The channels the client asked permissions for, in order, until [count] queries arrived. */
internal fun FakeMurmur.Peer.expectQueries(count: Int = TREE_SIZE): List<Int> =
    List(count) { Mumble.PermissionQuery.parseFrom(expect(MumbleMessageType.PERMISSION_QUERY).body).channelId }

/** The next UserState the client sent, which is always about our own session. */
internal fun FakeMurmur.Peer.expectUserState(): Mumble.UserState =
    Mumble.UserState.parseFrom(expect(MumbleMessageType.USER_STATE).body).also { assertEquals(SELF, it.session) }

/** The channel of the next UserState, a join, which always goes alone: no listener change rides along. */
internal fun FakeMurmur.Peer.expectJoin(): Int {
    val u = expectUserState()
    assertTrue(u.hasChannelId(), "not a join")
    assertEquals(emptyList(), u.listeningChannelAddList, "added with the join")
    assertEquals(emptyList(), u.listeningChannelRemoveList, "removed with the join")
    return u.channelId
}

/** No frame but pings arrives within a short wait. */
internal fun FakeMurmur.Peer.assertNothingSent() {
    while (true) {
        val frame = next(150) ?: return
        assertEquals(MumbleMessageType.PING, frame.type, "sent a frame of type ${frame.type}")
    }
}

/**
 * A [VoiceClient] on a [ManualScheduler] (plan §11.8). Events reach it through [event], the `onEvent` seam, so
 * each test decides exactly what the server says. The client still dials for real: to a [FakeMurmur] when a
 * test reads what the client sends, otherwise to a server that accepts TCP and never answers, so the session
 * thread posts nothing on its own while the test runs.
 */
internal class ClientRig(
    murmur: Boolean = false,
    timing: Boolean = false,
    beacons: Boolean = false,
    version: String = "",
) : Closeable {
    val ca = TestCa.root("Platform CA")
    val scheduler = ManualScheduler()
    var dial: () -> Dial = { Dial(ca.client("Alpha"), setOf(ca.cert), USERNAME) }
    var dials = 0
        private set
    private val fake = if (murmur) FakeMurmur.start(ca.server(CLIENT_HOST), setOf(ca.cert)) else null
    private val silent = if (murmur) null else LoopbackServer.silent()
    val states = mutableListOf<VoiceState>()
    val voices = mutableListOf<Triple<Int, List<Byte>, Boolean>>()
    val keyUps = mutableListOf<Int>()
    var powerSaving = false
    var online = true
    val awakes = mutableListOf<Long>() // each keep-awake the client asked for, 0 to sleep
    val client =
        VoiceClient(
            {
                dials++
                dial()
            },
            CLIENT_HOST,
            fake?.port ?: silent!!.port,
            scheduler,
            timing,
            powerSaving = { powerSaving },
            network = { online },
            awake = { awakes += it },
            beacons = beacons,
            version = version,
        ).apply {
            onState = { states += it }
            onVoice = { session, opus, last -> voices += Triple(session, opus.toList(), last) }
            onKeyUp = { keyUps += it }
        }

    val state: VoiceState get() = states.lastOrNull() ?: VoiceState()
    val murmur: FakeMurmur get() = fake!!

    fun pump() = scheduler.runUntilIdle()

    /** Posts [e] with the current generation, and runs it. */
    fun event(e: Event) {
        client.onEvent(client.generation, e)
        pump()
    }

    fun message(body: com.google.protobuf.MessageLite) = event(Event.Message(body))

    fun connect() {
        client.connect()
        pump()
    }

    /** Disconnects from a helper thread while this thread pumps, as root A's main thread would. */
    fun disconnect() {
        val t = thread(name = "test-disconnect") { client.disconnect() }
        while (t.isAlive) {
            pump()
            t.join(2)
        }
        pump()
    }

    /** Connects to the fake Murmur, waits for the real handshake, and checks Version and Authenticate. */
    fun secured(): FakeMurmur.Peer {
        connect()
        val peer = murmur.accept()
        awaitTask()
        pump()
        val version = Mumble.Version.parseFrom(peer.expect(MumbleMessageType.VERSION).body)
        assertEquals(0x10400, version.version)
        val auth = Mumble.Authenticate.parseFrom(peer.expect(MumbleMessageType.AUTHENTICATE).body)
        assertEquals(USERNAME, auth.username)
        return peer
    }

    /** Waits until another thread queued a task on the scheduler. */
    fun awaitTask(ms: Long = 5_000) {
        val end = System.nanoTime() + ms * 1_000_000
        while (scheduler.pending == 0) {
            assertTrue(System.nanoTime() < end, "nothing was posted within $ms ms")
            Thread.sleep(2)
        }
    }

    /**
     * The root and the standard [TREE], our session in channel [at], then ServerSync. [without] leaves one channel out;
     * Murmur places a session in the root, or in the channel it remembers for the user.
     */
    fun sync(
        without: Int? = null,
        at: Int = 0,
    ) {
        message(channel(0, name = "Root"))
        TREE
            .filter { it.first != without }
            .forEach { (id, parent, name) -> message(channel(id, parent, name)) }
        message(user(SELF, USERNAME, channel = at))
        event(Event.Synced(SELF))
    }

    /** Synced into `Teams/Red`, the net the user joined, with Enter and Speak there: canSpeak, and no join went out. */
    fun speaking() {
        client.join("Teams/Red")
        sync(at = 12)
        message(permissions(12, ENTER or SPEAK))
        assertTrue(state.canSpeak, "$state")
    }

    override fun close() {
        if (!scheduler.isShutdown) disconnect()
        scheduler.shutdownNow()
        fake?.close()
        silent?.close()
    }
}
