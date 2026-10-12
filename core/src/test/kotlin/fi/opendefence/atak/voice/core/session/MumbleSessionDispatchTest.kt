// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/transport/mumble/MumbleSessionDispatchTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.session

import fi.opendefence.atak.voice.core.channel
import fi.opendefence.atak.voice.core.channelRemove
import fi.opendefence.atak.voice.core.denied
import fi.opendefence.atak.voice.core.permissions
import fi.opendefence.atak.voice.core.sync
import fi.opendefence.atak.voice.core.user
import fi.opendefence.atak.voice.core.userRemove
import fi.opendefence.atak.voice.core.voicePacket
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Which event each server frame becomes. Rewritten from XVoice's MockK suite: frames go over a real TLS link
 * from the scripted fake Murmur instead of a test-only dispatch seam, and the session posts events instead of
 * calling a listener. The TextMessage and VX call-signal cases are gone with the code they tested.
 */
class MumbleSessionDispatchTest {
    private val rig = SessionRig()
    private val peer = rig.secured().second

    @AfterTest
    fun close() = rig.close()

    // A frame that must reach the client; sent after one that must not, it proves the first was dropped.
    private fun sentinel() {
        peer.send(MumbleMessageType.CHANNEL_REMOVE, channelRemove(999))
        assertEquals(999, rig.message<Mumble.ChannelRemove>().channelId)
    }

    @Test
    fun `ServerSync gives Synced with our session`() {
        peer.send(MumbleMessageType.SERVER_SYNC, sync(42, maxBandwidth = 60_000))
        assertEquals(42, assertIs<Event.Synced>(rig.next()).session)
    }

    @Test
    fun `channel, user and permission messages arrive parsed and whole`() {
        val sent =
            listOf(
                MumbleMessageType.CHANNEL_STATE to channel(6, parent = 0, name = "REACT"),
                MumbleMessageType.CHANNEL_STATE to channel(6), // a partial update is passed on as it is
                MumbleMessageType.CHANNEL_REMOVE to channelRemove(6),
                MumbleMessageType.USER_STATE to user(31, name = "Alpha---a3f8b2VS1", channel = 0),
                MumbleMessageType.USER_REMOVE to userRemove(31, "kicked for spam"),
                MumbleMessageType.PERMISSION_QUERY to permissions(6, 0x0C),
                MumbleMessageType.PERMISSION_DENIED to denied(Mumble.PermissionDenied.DenyType.Permission, 6),
            )
        sent.forEach { (type, message) -> peer.send(type, message) }
        sent.forEach { (type, message) ->
            val e = assertIs<Event.Message>(rig.next())
            assertEquals(type, e.type)
            assertEquals(message, e.body)
        }
    }

    @Test
    fun `a voice packet arrives parsed`() {
        val opus = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        peer.sendRaw(MumbleMessageType.UDP_TUNNEL, voicePacket(session = 5, sequence = 9, opus = opus))
        val v = assertIs<Event.Voice>(rig.next()).packet
        assertEquals(5L, v.session)
        assertEquals(9L, v.sequence)
        assertContentEquals(opus, v.opusPayload)
    }

    @Test
    fun `a malformed voice packet is dropped`() {
        peer.sendRaw(MumbleMessageType.UDP_TUNNEL, byteArrayOf(0x80.toByte()))
        sentinel()
    }

    @Test
    fun `unknown types, pings and the other unused messages are dropped`() {
        peer.sendRaw(99, byteArrayOf(1, 2, 3))
        peer.send(
            MumbleMessageType.PING,
            Mumble.Ping
                .newBuilder()
                .setTimestamp(123_456_789L)
                .build(),
        )
        peer.send(
            MumbleMessageType.VERSION,
            Mumble.Version
                .newBuilder()
                .setVersion(0x10500)
                .build(),
        )
        peer.sendRaw(11, byteArrayOf()) // TextMessage: v1 reads no chat
        peer.sendRaw(15, byteArrayOf()) // CryptSetup: voice stays in the TCP tunnel
        sentinel()
    }

    @Test
    fun `garbage in a known type is dropped and the link stays up`() {
        peer.sendRaw(MumbleMessageType.CHANNEL_STATE, byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
        sentinel()
        peer.send(MumbleMessageType.SERVER_SYNC, sync(7))
        assertTrue(assertIs<Event.Synced>(rig.next()).session == 7)
    }
}
