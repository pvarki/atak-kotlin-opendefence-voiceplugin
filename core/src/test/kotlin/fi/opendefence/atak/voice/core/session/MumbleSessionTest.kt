// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.Refusal
import fi.opendefence.atak.voice.core.channel
import fi.opendefence.atak.voice.core.fixtures.LoopbackServer
import fi.opendefence.atak.voice.core.logged
import fi.opendefence.atak.voice.core.sync
import fi.opendefence.atak.voice.core.warnings
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import fi.opendefence.atak.voice.core.wire.MumbleVoicePacket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One connection's life (plan §11.2, §11.3): dial, handshake, framing, the cap, and close from any thread. */
class MumbleSessionTest {
    private val rig = SessionRig()

    @AfterTest
    fun close() = rig.close()

    @Test
    fun `secured follows a TLS 1_3 handshake with the client key, on the session thread`() {
        rig.secured()
        val seen = rig.murmur.nextHandshake()!!
        assertEquals("TLSv1.3", seen.protocol)
        assertEquals(
            "CN=Alpha",
            seen.clientChain
                .first()
                .subjectX500Principal.name,
        )
        assertEquals(MumbleSession.THREAD, rig.threads.poll())
    }

    @Test
    fun `send writes one frame that the server reads`() {
        val (session, peer) = rig.secured()
        val version =
            Mumble.Version
                .newBuilder()
                .setVersion(0x10400)
                .build()
        session.send(MumbleMessageType.VERSION, version)
        assertEquals(version, Mumble.Version.parseFrom(peer.expect(MumbleMessageType.VERSION).body))
    }

    @Test
    fun `sendVoice tunnels the packet as it is, and drops one over the voice cap`() {
        val (session, peer) = rig.secured()
        val packet = MumbleVoicePacket.buildOutbound(0, 4, byteArrayOf(1, 2, 3), false)
        session.sendVoice(ByteArray(MumbleVoicePacket.VOICE_PACKET_MAX + 1))
        session.sendVoice(packet)
        assertContentEquals(packet, peer.expect(MumbleMessageType.UDP_TUNNEL).body)
        assertNull(peer.next(100))
    }

    @Test
    fun `a frame at the cap is read, and one byte more ends the link before its body`() {
        val (_, peer) = rig.secured()
        peer.sendRaw(99, ByteArray(MumbleSession.FRAME_CAP_BYTES))
        peer.send(MumbleMessageType.SERVER_SYNC, sync(3))
        assertEquals(3, assertIs<Event.Synced>(rig.next()).session)
        lateinit var ended: Event.Ended
        val records =
            logged {
                peer.sendHeader(MumbleMessageType.USER_STATE, MumbleSession.FRAME_CAP_BYTES + 1L)
                ended = assertIs<Event.Ended>(rig.next())
            }
        assertEquals(Refusal.LINK_LOST, ended.refusal)
        assertNull(ended.serverText)
        assertTrue(warnings(records).any { "over the" in it }, "${warnings(records)}")
        assertTrue(peer.awaitGone(), "the socket stayed open")
    }

    @Test
    fun `a length past Int MAX_VALUE is read unsigned, so it is over the cap too`() {
        val (_, peer) = rig.secured()
        lateinit var ended: Event.Ended
        val records =
            logged {
                peer.sendHeader(MumbleMessageType.USER_STATE, 0xFFFF_FFFFL)
                ended = assertIs<Event.Ended>(rig.next())
            }
        assertEquals(Refusal.LINK_LOST, ended.refusal)
        assertTrue(warnings(records).any { "over the" in it }, "${warnings(records)}")
    }

    @Test
    fun `the server dropping the link ends it once, as lost, with the socket closed first`() {
        val (session, peer) = rig.secured()
        peer.close()
        assertEquals(Refusal.LINK_LOST, assertIs<Event.Ended>(rig.next()).refusal)
        rig.assertClosedBeforeEnded()
        rig.assertExits(session)
        rig.assertQuiet()
    }

    @Test
    fun `a refused post closes the session and ends its thread`() {
        val (session, peer) = rig.secured()
        rig.accepting = false // the core scheduler shut down
        peer.send(MumbleMessageType.CHANNEL_STATE, channel(1, 0, "Units"))
        rig.assertExits(session)
        assertTrue(peer.awaitGone(), "the socket stayed open")
    }

    @Test
    fun `a refused connection ends as lost`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val session = rig.session(port).apply { start() }
        assertEquals(Refusal.LINK_LOST, assertIs<Event.Ended>(rig.next()).refusal)
        rig.assertExits(session)
    }

    @Test
    fun `close unblocks a stuck read, is idempotent, and posts nothing`() {
        val (session, peer) = rig.secured()
        session.close()
        session.close()
        rig.assertExits(session)
        assertTrue(peer.awaitGone())
        rig.assertQuiet()
    }

    @Test
    fun `close unblocks a write stuck on a server that stopped reading`() {
        val deaf =
            rig.using(
                LoopbackServer.tls(rig.ca.server(HOST), setOf(rig.ca.cert)) { socket ->
                    while (!socket.isClosed) Thread.sleep(20) // never reads
                },
            )
        val session = rig.session(deaf.port).apply { start() }
        assertIs<Event.Secured>(rig.next())
        val written = AtomicLong()
        val packet = MumbleVoicePacket.buildOutbound(0, 0, ByteArray(900), false)
        val writer =
            thread(name = "test-writer") {
                while (!session.socketClosed) {
                    session.sendVoice(packet) // the writer stands in for the core thread
                    written.incrementAndGet()
                }
            }
        var seen = -1L
        while (written.get() != seen) { // stuck once 500 ms pass without a frame
            seen = written.get()
            Thread.sleep(500)
        }
        assertTrue(writer.isAlive && seen > 0, "the writer never blocked")
        val started = System.nanoTime()
        session.close()
        writer.join(1_000)
        assertTrue(!writer.isAlive, "close did not unblock the write")
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
        rig.assertExits(session)
        rig.assertQuiet()
    }

    @Test
    fun `close during the handshake ends the session at once, with no event`() {
        val silent = rig.using(LoopbackServer.silent())
        val session = rig.session(silent.port).apply { start() }
        Thread.sleep(200) // connected; the handshake waits for a server that never answers
        val started = System.nanoTime()
        session.close()
        rig.assertExits(session)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000, "close did not unblock the handshake")
        session.send(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance()) // no socket output yet: dropped
        rig.assertQuiet()
    }

    @Test
    fun `close before start posts nothing`() {
        val session = rig.session()
        session.close()
        session.start()
        rig.assertExits(session)
        rig.assertQuiet()
    }

    @Test
    fun `a write after the link ended is dropped quietly`() {
        val (session, peer) = rig.secured()
        peer.close()
        assertIs<Event.Ended>(rig.next())
        session.send(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance())
        rig.assertQuiet()
    }

    @Test
    fun `a max_bandwidth below 40 kbps is logged, and a higher one is not`() {
        val (_, peer) = rig.secured()
        val records =
            logged {
                peer.send(MumbleMessageType.SERVER_SYNC, sync(1, maxBandwidth = 32_000))
                assertIs<Event.Synced>(rig.next())
                peer.send(MumbleMessageType.SERVER_SYNC, sync(1, maxBandwidth = 72_000))
                assertIs<Event.Synced>(rig.next())
            }
        assertEquals(listOf("server max_bandwidth 32000 is below 40000"), warnings(records))
    }
}
