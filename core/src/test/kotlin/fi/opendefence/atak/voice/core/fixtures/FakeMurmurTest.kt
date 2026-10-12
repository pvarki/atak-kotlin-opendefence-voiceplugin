// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.fixtures

import fi.opendefence.atak.voice.core.tls.Dial
import fi.opendefence.atak.voice.core.tls.Tls
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The fixture itself: frames cross it both ways exactly as written.
class FakeMurmurTest {
    private val ca = TestCa.root()
    private val murmur = FakeMurmur.start(ca.server("voice.test"), setOf(ca.cert))
    private val client = connect()
    private val input = DataInputStream(client.inputStream)

    @AfterTest
    fun close() {
        client.close()
        murmur.close()
    }

    private fun connect(): SSLSocket {
        val raw = Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), murmur.port), 2_000) }
        val factory = Tls.socketFactory(Dial(ca.client("Alpha"), setOf(ca.cert), "Alpha---a3f8b2VS1"))
        return (factory.createSocket(raw, "voice.test", murmur.port, true) as SSLSocket).apply {
            soTimeout = 2_000
            Tls.harden(this, "voice.test")
            startHandshake()
        }
    }

    private fun readFrame(): Pair<Int, ByteArray> {
        val header = ByteArray(MumbleMessageType.HEADER_BYTES).also { input.readFully(it) }
        val h = MumbleMessageType.header(header)
        return h.type to ByteArray(h.length.toInt()).also { input.readFully(it) }
    }

    @Test
    fun `the client's frames reach the test, pings skipped when another type is expected`() {
        val peer = murmur.accept()
        assertEquals("TLSv1.3", murmur.nextHandshake()!!.protocol)
        val version =
            Mumble.Version
                .newBuilder()
                .setVersion(0x10400)
                .build()
        client.outputStream.write(MumbleMessageType.frame(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance().toByteArray()))
        client.outputStream.write(MumbleMessageType.frame(MumbleMessageType.VERSION, version.toByteArray()))
        assertEquals(version, Mumble.Version.parseFrom(peer.expect(MumbleMessageType.VERSION).body))
        client.outputStream.write(MumbleMessageType.frame(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance().toByteArray()))
        assertEquals(MumbleMessageType.PING, peer.expect(MumbleMessageType.PING).type)
        assertNull(peer.next(50))
    }

    @Test
    fun `the test's frames reach the client, including a bare oversized header`() {
        val peer = murmur.accept()
        val sync =
            Mumble.ServerSync
                .newBuilder()
                .setSession(5)
                .build()
        peer.send(MumbleMessageType.SERVER_SYNC, sync)
        peer.sendRaw(MumbleMessageType.UDP_TUNNEL, byteArrayOf(1, 2))
        peer.sendHeader(MumbleMessageType.USER_STATE, 0xFFFF_FFFFL)
        val (type, body) = readFrame()
        assertEquals(MumbleMessageType.SERVER_SYNC, type)
        assertEquals(sync, Mumble.ServerSync.parseFrom(body))
        assertEquals(MumbleMessageType.UDP_TUNNEL to listOf<Byte>(1, 2), readFrame().let { it.first to it.second.toList() })
        val header = ByteArray(MumbleMessageType.HEADER_BYTES).also { input.readFully(it) }
        assertEquals(0xFFFF_FFFFL, MumbleMessageType.header(header).length)
    }

    @Test
    fun `a client that leaves is seen, and a missing frame fails the expectation`() {
        val peer = murmur.accept()
        assertFailsWith<AssertionError> { peer.expect(MumbleMessageType.VERSION, timeoutMs = 50) }
        client.close()
        assertTrue(peer.awaitGone())
    }

    @Test
    fun `a quiet client is not gone, however long it stays silent`() {
        val peer = murmur.accept()
        assertFalse(peer.awaitGone(6_000), "the fake counted silence as a close") // past LoopbackServer's 5 s timeout
        client.outputStream.write(MumbleMessageType.frame(MumbleMessageType.PING, Mumble.Ping.getDefaultInstance().toByteArray()))
        assertEquals(MumbleMessageType.PING, peer.expect(MumbleMessageType.PING).type)
    }

    @Test
    fun `the test can drop the connection`() {
        murmur.accept().close()
        assertEquals(-1, input.read())
    }
}
