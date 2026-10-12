// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.session.Event
import fi.opendefence.atak.voice.core.session.MumbleSession
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the client sends (plan §5.3, §5.4, §11.2): the wanted net, permission queries, pings and voice. Events
 * reach the client through `onEvent` on a ManualScheduler; what it sends crosses a real TLS link to the
 * scripted fake Murmur.
 */
class VoiceClientSendTest {
    private val rig = ClientRig(murmur = true)
    private lateinit var peer: FakeMurmur.Peer

    @AfterTest
    fun close() = rig.close()

    private fun secured() {
        peer = rig.secured()
    }

    /** The channels the client asked permissions for, in order, until [count] queries arrived. */
    private fun queries(count: Int): List<Int> =
        List(count) { Mumble.PermissionQuery.parseFrom(peer.expect(MumbleMessageType.PERMISSION_QUERY).body).channelId }

    private fun expectJoin(): Int {
        val u = Mumble.UserState.parseFrom(peer.expect(MumbleMessageType.USER_STATE).body)
        assertEquals(SELF, u.session)
        return u.channelId
    }

    /** No frame but pings arrives within a short wait. */
    private fun assertNothingSent() {
        while (true) {
            val frame = peer.next(150) ?: return
            assertEquals(MumbleMessageType.PING, frame.type, "sent a frame of type ${frame.type}")
        }
    }

    // A client-to-server voice packet: header, sequence, Opus header, payload; values below 0x4000.
    private class Outbound(
        val sequence: Int,
        val terminator: Boolean,
        val opus: ByteArray,
    )

    private fun nextVoice(): Outbound {
        val b = peer.expect(MumbleMessageType.UDP_TUNNEL).body
        var i = 1

        fun varint(): Int {
            val b0 = b[i++].toInt() and 0xFF
            return if (b0 < 0x80) b0 else ((b0 and 0x3F) shl 8) or (b[i++].toInt() and 0xFF)
        }
        assertEquals(0x80, b[0].toInt() and 0xFF, "Opus to the normal target")
        val sequence = varint()
        val header = varint()
        return Outbound(sequence, header and 0x2000 != 0, b.copyOfRange(i, b.size))
    }

    @Test
    fun `version 1_4_0 and authenticate carry the username, opus and no password or tokens`() {
        rig.connect()
        val peer = rig.murmur.accept()
        rig.awaitTask()
        rig.pump()
        val version = Mumble.Version.parseFrom(peer.expect(MumbleMessageType.VERSION).body)
        assertEquals(0x0001_0400, version.version)
        assertTrue(version.release.isNotEmpty())
        val auth = Mumble.Authenticate.parseFrom(peer.expect(MumbleMessageType.AUTHENTICATE).body)
        assertEquals(USERNAME, auth.username)
        assertTrue(auth.opus)
        assertTrue(!auth.hasPassword(), "a password field")
        assertEquals(0, auth.tokensCount)
    }

    @Test
    fun `the core pings every PING_MS once secured, and stops when the session ends`() {
        secured()
        rig.scheduler.advance(MumbleSession.PING_MS - 1)
        assertNull(peer.next(100))
        rig.scheduler.advance(1)
        peer.expect(MumbleMessageType.PING)
        rig.scheduler.advance(MumbleSession.PING_MS)
        peer.expect(MumbleMessageType.PING)
        rig.disconnect()
        assertTrue(peer.awaitGone(GONE_MS), "disconnect() left the session's socket open")
    }

    @Test
    fun `a drop closes the link and its ping, so the next session has exactly one ping`() {
        secured()
        val old = peer
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertTrue(old.awaitGone(GONE_MS), "the dropped session's socket stayed open")
        peer = rig.secured() // connect() in a NORMAL backoff redials at once
        rig.scheduler.advance(MumbleSession.PING_MS)
        peer.expect(MumbleMessageType.PING)
        assertNull(peer.next(150), "a ping timer outlived its session")
    }

    @Test
    fun `connect while synced closes the old link before the new one is accepted`() {
        secured()
        rig.sync()
        queries(10)
        val old = peer
        rig.connect()
        assertTrue(old.awaitGone(GONE_MS), "the old link stayed open")
        val again = rig.murmur.accept()
        rig.awaitTask()
        rig.pump()
        again.expect(MumbleMessageType.VERSION)
    }

    @Test
    fun `a join in flight when the link drops is sent again on the next session`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin())
        rig.event(Event.Ended(Refusal.LINK_LOST, null)) // before the move arrives
        peer = rig.secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin())
    }

    @Test
    fun `an unanswered join's timer ends with its session`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin()) // at t = 0
        rig.scheduler.advance(DROP_AT_MS)
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        peer = rig.secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin()) // at DROP_AT_MS
        rig.scheduler.advance(VoiceClient.JOIN_TIMEOUT_MS - DROP_AT_MS)
        assertNothingSent() // the first session's timer would fire here
        rig.scheduler.advance(DROP_AT_MS - 1)
        assertNothingSent()
        rig.scheduler.advance(1)
        assertEquals(12, expectJoin()) // the new session's own timer, once
        assertNothingSent()
    }

    @Test
    fun `sync queries every channel, and a new channel is queried when it appears`() {
        secured()
        rig.sync()
        assertEquals(listOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14), queries(10))
        rig.message(MumbleMessageType.CHANNEL_STATE, channel(20, 3, "Blue"))
        assertEquals(listOf(20), queries(1))
        rig.message(MumbleMessageType.CHANNEL_STATE, channel(20, 3, "Teal")) // known: no query
        assertNothingSent()
    }

    @Test
    fun `a join made before Enter arrives is sent when it arrives, once`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, LISTEN))
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertEquals(12, expectJoin())
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(13, ENTER))
        assertNothingSent() // the request is out; no second join before the server answers
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        assertEquals("Teams/Red", rig.state.currentPath)
        assertTrue(rig.state.canSpeak)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK or LISTEN))
        assertNothingSent() // already there
    }

    @Test
    fun `a user join during sync replaces the stored net`() {
        rig.client.join("Teams/Red")
        secured()
        rig.message(MumbleMessageType.CHANNEL_STATE, channel(2, 0, "Missions"))
        rig.client.join("Missions/Red")
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(13, ENTER))
        assertEquals(13, expectJoin())
    }

    @Test
    fun `a join while synced goes out at once when allowed`() {
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(14, ENTER or SPEAK))
        rig.client.join("Missions/Guard")
        rig.pump()
        assertEquals(14, expectJoin())
    }

    @Test
    fun `a server move blocks the net until a flush re-queries it, with no retry before`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertEquals(12, expectJoin())
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS) // the gap is over: only the block holds a join back
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 0)) // the agent moves us out, with no actor
        assertNull(rig.state.currentPath)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, flush())
        assertEquals(listOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14), queries(10))
        assertNothingSent() // the answers are stale: still nothing before the new one
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertEquals(12, expectJoin())
    }

    @Test
    fun `a denied or full net is blocked until a flush, and the request is kept`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin())
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS) // the gap is over: only the block holds a join back
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.Permission, 12, permission = ENTER))
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, flush())
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin()) // the flush lifted the block, and the request was kept
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
        // No channel id: the full net is the one last requested.
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.ChannelFull))
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or LISTEN))
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, flush())
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin())
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.Permission, 13, permission = SPEAK))
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(13, ENTER))
        rig.client.join("Missions/Red")
        rig.pump()
        assertEquals(13, expectJoin()) // a Speak denial blocks nothing
    }

    @Test
    fun `a join Murmur drops without a word is sent again after JOIN_TIMEOUT_MS`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        assertEquals(12, expectJoin())
        rig.scheduler.advance(VoiceClient.JOIN_TIMEOUT_MS - 1) // the server stays silent
        assertNothingSent()
        rig.scheduler.advance(1)
        assertEquals(12, expectJoin())
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        rig.scheduler.advance(VoiceClient.JOIN_TIMEOUT_MS)
        assertNothingSent() // there now: no more joins
    }

    @Test
    fun `our UserStates go out at most one per SELF_STATE_GAP_MS`() {
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER))
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(13, ENTER))
        rig.client.join("Teams/Red")
        rig.pump()
        assertEquals(12, expectJoin())
        rig.client.join("Missions/Red")
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS - 1)
        assertNothingSent()
        rig.scheduler.advance(1)
        assertEquals(13, expectJoin())
    }

    @Test
    fun `our own move sends one join, through Murmur's flush and answers before the move`() {
        rig.client.join("Teams/Red")
        secured()
        rig.sync()
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertEquals(12, expectJoin())
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS) // the gap is over, so only the request holds a resend
        // Murmur's userEnterChannel: flush with the last channel queried, the new channel, its parent, the move.
        rig.message(MumbleMessageType.PERMISSION_QUERY, flush(14, ENTER or LISTEN))
        queries(10)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(3, 0))
        assertNothingSent()
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        assertEquals("Teams/Red", rig.state.currentPath)
        rig.scheduler.advance(VoiceClient.JOIN_TIMEOUT_MS)
        assertNothingSent()
    }

    @Test
    fun `a server-wide flush keeps canSpeak and the voice until the fresh answer`() {
        secured()
        rig.speaking()
        queries(10)
        val before = rig.states.size
        rig.message(MumbleMessageType.PERMISSION_QUERY, flush(14, ENTER or LISTEN)) // an ACL changed elsewhere
        queries(10)
        rig.client.sendVoice(byteArrayOf(1), false)
        rig.pump()
        assertContentEquals(byteArrayOf(1), nextVoice().opus)
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        assertTrue(rig.states.drop(before).all { it.canSpeak }, "${rig.states.drop(before)}")
        assertTrue(rig.state.canSpeak)
    }

    @Test
    fun `sendVoice advances the sequence by 2 per 20 ms packet and restarts it after a terminator`() {
        secured()
        rig.speaking()
        queries(10)
        repeat(3) { rig.client.sendVoice(byteArrayOf(it.toByte(), 9), false) }
        rig.client.sendVoice(byteArrayOf(), true)
        rig.client.sendVoice(byteArrayOf(7), false)
        rig.client.sendVoice(byteArrayOf(8), false)
        rig.pump()
        val sent = List(6) { nextVoice() }
        assertEquals(listOf(0, 2, 4, 6, 0, 2), sent.map { it.sequence })
        assertEquals(listOf(false, false, false, true, false, false), sent.map { it.terminator })
        assertContentEquals(byteArrayOf(1, 9), sent[1].opus)
        assertEquals(0, sent[3].opus.size)
    }

    @Test
    fun `voice is dropped unless canSpeak, and a drop restarts the sequence`() {
        secured()
        rig.sync()
        queries(10)
        rig.client.sendVoice(byteArrayOf(1), false) // in the root
        rig.pump()
        assertNothingSent()
        rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(12, ENTER or SPEAK))
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        rig.client.sendVoice(byteArrayOf(1), false)
        rig.client.sendVoice(byteArrayOf(2), false)
        rig.pump()
        assertEquals(listOf(0, 2), List(2) { nextVoice().sequence })
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 0)) // moved out mid-burst
        rig.client.sendVoice(byteArrayOf(3), false)
        rig.pump()
        assertNothingSent()
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        rig.client.sendVoice(byteArrayOf(4), false)
        rig.pump()
        assertEquals(0, nextVoice().sequence)
    }

    @Test
    fun `a frame the wire cannot carry is dropped with a warning`() {
        secured()
        rig.speaking()
        queries(10)
        val records =
            logged {
                rig.client.sendVoice(ByteArray(2_000), false)
                rig.client.sendVoice(byteArrayOf(), false) // empty without the terminator
                rig.pump()
            }
        assertEquals(2, warnings(records).count { "dropped a voice frame" in it })
        assertNothingSent()
    }

    @Test
    fun `sendVoice copies the frame before it returns`() {
        secured()
        rig.speaking()
        queries(10)
        val buffer = byteArrayOf(5, 6)
        rig.client.sendVoice(buffer, false)
        buffer.fill(0)
        rig.pump()
        assertContentEquals(byteArrayOf(5, 6), nextVoice().opus)
    }

    private companion object {
        const val GONE_MS = 1_000L

        /** When the link drops: before the first join's JOIN_TIMEOUT_MS, which then falls inside the new session. */
        const val DROP_AT_MS = 1_500L
    }
}
