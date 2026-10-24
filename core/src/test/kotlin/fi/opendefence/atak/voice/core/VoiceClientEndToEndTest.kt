// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One client against the scripted fake Murmur over the S4 TLS fixtures, on a real single-thread executor
 * (plan §7 S5 "End to end", §11.5 b, d and e): connect, sync, auto-join, talk, hear, drop, reconnect, close.
 */
class VoiceClientEndToEndTest {
    private val ca = TestCa.root("Platform CA")
    private val murmur = FakeMurmur.start(ca.server(CLIENT_HOST), setOf(ca.cert))
    private val core = Executors.newSingleThreadScheduledExecutor { Thread(it, "odvoice-core") }
    private val states = LinkedBlockingQueue<VoiceState>()
    private val voices = LinkedBlockingQueue<Pair<Int, List<Byte>>>()
    private val threads = LinkedBlockingQueue<String>()
    private val client =
        VoiceClient({ Dial(ca.client("Alpha"), setOf(ca.cert), USERNAME) }, CLIENT_HOST, murmur.port, core).apply {
            onState = {
                threads += Thread.currentThread().name
                states += it
            }
            onVoice = { session, opus, _ -> voices += session to opus.toList() }
        }

    @AfterTest
    fun close() {
        client.disconnect()
        core.shutdownNow()
        murmur.close()
    }

    /** The first published state that matches [p], skipping the others; fails after 5 s. */
    private fun await(p: (VoiceState) -> Boolean): VoiceState {
        while (true) {
            val s = states.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no matching state within 5 s")
            if (p(s)) return s
        }
    }

    private fun FakeMurmur.Peer.handshake() {
        assertEquals(0x10400, Mumble.Version.parseFrom(expect(MumbleMessageType.VERSION).body).version)
        assertEquals(USERNAME, Mumble.Authenticate.parseFrom(expect(MumbleMessageType.AUTHENTICATE).body).username)
        send(MumbleMessageType.CHANNEL_STATE, channel(0, name = "Root"))
        send(MumbleMessageType.CHANNEL_STATE, channel(3, 0, "Teams"))
        send(MumbleMessageType.CHANNEL_STATE, channel(12, 3, "Red"))
        send(MumbleMessageType.USER_STATE, user(SELF, USERNAME, channel = 0))
        send(MumbleMessageType.USER_STATE, user(8, "Bravo---b1VS1", channel = 12))
        send(MumbleMessageType.SERVER_SYNC, sync(SELF))
        repeat(3) { expect(MumbleMessageType.PERMISSION_QUERY) }
        send(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK or LISTEN))
        val join = Mumble.UserState.parseFrom(expect(MumbleMessageType.USER_STATE).body)
        assertEquals(12, join.channelId)
        send(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
    }

    @Test
    fun `connect, auto-join, talk, hear, drop, reconnect and close`() {
        client.join("Teams/Red")
        client.connect()
        val peer = murmur.accept()
        peer.handshake()
        val speaking = await { it.canSpeak }
        assertEquals(Link.SYNCED, speaking.link)
        assertEquals("Teams/Red", speaking.currentPath)
        assertTrue(threads.all { it == "odvoice-core" }, "$threads")

        client.sendVoice(byteArrayOf(1, 2, 3), false)
        client.sendVoice(byteArrayOf(), true)
        val first = peer.expect(MumbleMessageType.UDP_TUNNEL).body
        val last = peer.expect(MumbleMessageType.UDP_TUNNEL).body
        assertContentEquals(byteArrayOf(0x80.toByte(), 0, 3, 1, 2, 3), first)
        assertContentEquals(byteArrayOf(0x80.toByte(), 2, 0xA0.toByte(), 0), last) // sequence 2, terminator bit

        peer.sendRaw(MumbleMessageType.UDP_TUNNEL, voicePacket(8, 0, byteArrayOf(9, 9)))
        assertEquals(8 to listOf<Byte>(9, 9), voices.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf("Bravo---b1VS1"), await { it.talkers.isNotEmpty() }.talkers)

        peer.close() // the link drops
        val dropped = await { !it.canSpeak }
        assertEquals(Link.SYNCED, dropped.link, "canSpeak went false before the link changed")
        val backoff = await { it.link == Link.BACKOFF }
        assertEquals(Refusal.LINK_LOST, backoff.refusal)
        assertEquals(VoiceState(link = Link.BACKOFF, refusal = Refusal.LINK_LOST), backoff)

        val again = murmur.accept() // the NORMAL timer redials after 1 s; the wanted net survived
        again.handshake()
        assertTrue(await { it.canSpeak }.currentPath == "Teams/Red")

        client.disconnect()
        assertEquals(VoiceState(), await { it.link == Link.CLOSED })
        assertTrue(again.awaitGone())
        client.sendVoice(byteArrayOf(1), false)
        assertFalse(states.poll(200, TimeUnit.MILLISECONDS) != null, "a callback after disconnect()")
    }

    @Test
    fun `disconnect unblocks a core stuck writing to a server that stopped reading`() {
        val deaf =
            LoopbackServer.tls(ca.server(CLIENT_HOST), setOf(ca.cert)) { socket ->
                listOf(
                    MumbleMessageType.CHANNEL_STATE to channel(0, name = "Root"),
                    MumbleMessageType.CHANNEL_STATE to channel(3, 0, "Teams"),
                    MumbleMessageType.CHANNEL_STATE to channel(12, 3, "Red"),
                    MumbleMessageType.USER_STATE to user(SELF, USERNAME, channel = 12),
                    MumbleMessageType.SERVER_SYNC to sync(SELF),
                    MumbleMessageType.PERMISSION_QUERY to permissions(12, ENTER or SPEAK),
                ).forEach { (type, m) -> socket.outputStream.write(MumbleMessageType.frame(type, m.toByteArray())) }
                socket.outputStream.flush()
                while (!socket.isClosed) Thread.sleep(20) // never reads
            }
        var coreThread: Thread? = null
        val stuckCore = Executors.newSingleThreadScheduledExecutor { Thread(it, "odvoice-core").also { t -> coreThread = t } }
        val stuck = VoiceClient({ Dial(ca.client("Alpha"), setOf(ca.cert), USERNAME) }, CLIENT_HOST, deaf.port, stuckCore)
        stuck.onState = { states += it }
        try {
            stuck.join("Teams/Red") // where the server places the session, so no join goes out
            stuck.connect()
            await { it.canSpeak }
            repeat(FLOOD_FRAMES) { stuck.sendVoice(ByteArray(900), false) }
            val marker = CountDownLatch(1)
            stuckCore.execute { marker.countDown() }
            assertFalse(marker.await(500, TimeUnit.MILLISECONDS), "the core never blocked in a write")
            val stack = coreThread!!.stackTrace
            assertTrue(stack.any { it.className.endsWith(".MumbleSession") && it.methodName == "write" }, stack.joinToString())
            val started = System.nanoTime()
            stuck.disconnect()
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue(ms < VoiceClient.DRAIN_MS / 2, "disconnect() took $ms ms")
            assertEquals(VoiceState(), await { it.link == Link.CLOSED }, "CLOSED was not published")
        } finally {
            stuckCore.shutdownNow()
            deaf.close()
        }
    }

    @Test
    fun `a session whose core shut down closes the link at its next event`() {
        client.connect()
        val peer = murmur.accept()
        peer.expect(MumbleMessageType.VERSION)
        peer.expect(MumbleMessageType.AUTHENTICATE)
        core.shutdownNow() // a teardown that never reached disconnect()
        peer.send(MumbleMessageType.CHANNEL_STATE, channel(0, name = "Root"))
        assertTrue(peer.awaitGone(), "the session kept the link open")
    }

    private companion object {
        const val FLOOD_FRAMES = 10_000 // 9 MB: far more than the loopback socket buffers hold
    }
}
