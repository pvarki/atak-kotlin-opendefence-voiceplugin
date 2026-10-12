// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.nets.desiredListens
import fi.opendefence.atak.voice.core.session.Event
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Listeners on the wire (plan §2.5, §5.4, §11.2): the wanted listens survive drops, an add waits for Listen and
 * goes one at a time, a removal waits for no permission, only the UserState gap, a join goes alone, and a refusal
 * or the agent's removal waits for a flush (PV `agent.py` at 841f2da only ever removes a listener). Events reach
 * the client through `onEvent` on a ManualScheduler; what it sends crosses a real TLS link to the scripted fake
 * Murmur.
 */
class VoiceClientListenTest {
    private val rig = ClientRig(murmur = true)
    private lateinit var peer: FakeMurmur.Peer

    @AfterTest
    fun close() = rig.close()

    /** Secured, the standard tree (14 `Missions/Guard`, 13 `Missions/Red`, 12 `Teams/Red`), and its queries. */
    private fun synced() {
        peer = rig.secured()
        rig.sync()
        peer.expectQueries()
    }

    private fun expectListen(
        add: List<Int> = emptyList(),
        remove: List<Int> = emptyList(),
    ) {
        val u = peer.expectUserState()
        assertFalse(u.hasChannelId(), "a join")
        assertEquals(add, u.listeningChannelAddList, "added")
        assertEquals(remove, u.listeningChannelRemoveList, "removed")
    }

    private fun listen(
        path: String,
        on: Boolean = true,
    ) {
        rig.client.listen(path, on)
        rig.pump()
    }

    private fun answer(
        channel: Int,
        bits: Int,
    ) = rig.message(MumbleMessageType.PERMISSION_QUERY, permissions(channel, bits))

    /** Murmur carrying out our own request: it names our session as the actor. */
    private fun confirmed(
        add: List<Int> = emptyList(),
        remove: List<Int> = emptyList(),
    ) = rig.message(MumbleMessageType.USER_STATE, user(SELF, actor = SELF, listenAdd = add, listenRemove = remove))

    private fun gap() = rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)

    private fun flushed() {
        rig.message(MumbleMessageType.PERMISSION_QUERY, flush())
        peer.expectQueries()
    }

    @Test
    fun `a listener is added once Listen allows it, reported once confirmed, and removed without waiting for a permission`() {
        synced()
        answer(14, LISTEN)
        listen("Missions/Guard")
        expectListen(add = listOf(14))
        assertEquals(emptySet(), rig.state.listening, "nothing is reported before Murmur confirms it")
        confirmed(add = listOf(14))
        assertEquals(setOf("Missions/Guard"), rig.state.listening)
        gap()
        flushed() // the answers are stale now, and a removal still needs no permission
        listen("Missions/Guard", on = false)
        expectListen(remove = listOf(14))
        confirmed(remove = listOf(14))
        assertEquals(emptySet(), rig.state.listening)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent()
    }

    @Test
    fun `a wanted listen made before Listen arrives is sent when it arrives, once`() {
        listen("Missions/Red")
        synced()
        peer.assertNothingSent()
        answer(13, ENTER)
        peer.assertNothingSent()
        answer(13, ENTER or LISTEN)
        expectListen(add = listOf(13))
        gap()
        answer(13, ENTER or LISTEN or SPEAK)
        peer.assertNothingSent() // the request is out; no second add before Murmur answers
        confirmed(add = listOf(13))
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent() // listening now: nothing more to send
    }

    @Test
    fun `after the agent removes a listener, no add goes out before a flush`() {
        listen("Missions/Guard")
        synced()
        answer(14, LISTEN)
        expectListen(add = listOf(14))
        confirmed(add = listOf(14))
        gap()
        rig.message(MumbleMessageType.USER_STATE, user(SELF, listenRemove = listOf(14))) // the agent: no actor
        assertEquals(emptySet(), rig.state.listening)
        answer(14, LISTEN)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent()
        flushed()
        peer.assertNothingSent() // the answers are stale: still nothing before the new one
        answer(14, LISTEN)
        expectListen(add = listOf(14)) // the request was kept
    }

    @Test
    fun `a refused listen is blocked until a flush, and the request is kept`() {
        listen("Missions/Red")
        synced()
        answer(13, LISTEN)
        expectListen(add = listOf(13))
        gap()
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.Permission, 13, permission = LISTEN))
        answer(13, LISTEN)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent()
        flushed()
        answer(13, LISTEN)
        expectListen(add = listOf(13))
        gap()
        // A listener limit names no channel: the one add in flight is the one refused.
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.ChannelListenerLimit))
        answer(13, LISTEN)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent()
        flushed()
        answer(13, LISTEN)
        expectListen(add = listOf(13))
    }

    @Test
    fun `a join goes alone and the listens follow in the next paced UserState, so a listen refusal stays hidden`() {
        rig.client.join("Teams/Red")
        listen("Missions/Red")
        listen("Missions/Guard")
        synced()
        answer(13, LISTEN)
        expectListen(add = listOf(13))
        confirmed(add = listOf(13))
        answer(12, ENTER) // within the gap: both wait for its end
        answer(14, LISTEN)
        peer.assertNothingSent()
        gap()
        assertEquals(12, peer.expectJoin())
        // Murmur flushes us on our own move, before the move itself arrives (Server.cpp userEnterChannel).
        flushed()
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        assertEquals("Teams/Red", rig.state.currentPath)
        answer(14, LISTEN)
        gap()
        expectListen(add = listOf(14))
        // Murmur refuses it and echoes the request whole, the refused add included (Messages.cpp msgUserState).
        // With no join in that UserState, no flush comes between the two.
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.Permission, 14, permission = LISTEN))
        confirmed(add = listOf(14))
        assertEquals(setOf("Missions/Red"), rig.state.listening, "Murmur refused the Guard listener")
        answer(14, LISTEN)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent() // not listening, and still no add before a flush
        flushed()
        answer(14, LISTEN)
        expectListen(add = listOf(14))
    }

    @Test
    fun `a refused join goes alone, so it costs no listener change`() {
        rig.client.join("Teams/Red")
        listen("Missions/Guard")
        synced()
        answer(14, LISTEN)
        expectListen(add = listOf(14))
        confirmed(add = listOf(14))
        answer(12, ENTER) // within the gap: the join and the removal below are both due at its end
        rig.message(MumbleMessageType.USER_STATE, user(SELF, listenAdd = listOf(13), actor = 99)) // an admin
        gap()
        assertEquals(12, peer.expectJoin())
        // Murmur checks the join first and returns: a listener change sent with it would be dropped unseen.
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.Permission, 12, permission = ENTER))
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS - 1)
        peer.assertNothingSent()
        rig.scheduler.advance(1)
        expectListen(remove = listOf(13)) // and no join: it is blocked until a flush
        confirmed(remove = listOf(13))
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent()
    }

    @Test
    fun `one listener add is in flight at a time, so a listener limit names it`() {
        synced()
        answer(12, ENTER)
        answer(13, LISTEN)
        answer(14, LISTEN)
        rig.client.join("Teams/Red")
        rig.pump()
        assertEquals(12, peer.expectJoin())
        rig.message(MumbleMessageType.USER_STATE, user(SELF, channel = 12, actor = SELF))
        listen("Missions/Red") // within the gap: both adds are due at its end
        listen("Missions/Guard")
        gap()
        expectListen(add = listOf(14)) // one goes, the first by path
        gap()
        peer.assertNothingSent() // and the other waits while it is unanswered
        // A limit names no channel: the one add in flight is the one refused, and Murmur made no other.
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.UserListenerLimit))
        expectListen(add = listOf(13))
        confirmed(add = listOf(14)) // the echo of the refused request still names its add
        assertEquals(emptySet(), rig.state.listening)
        confirmed(add = listOf(13))
        assertEquals(setOf("Missions/Red"), rig.state.listening)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent() // nothing to remove, and Guard is blocked until a flush
        flushed()
        answer(14, LISTEN)
        expectListen(add = listOf(14))
    }

    @Test
    fun `a full net we follow keeps its listener, so root A's difference removes nothing`() {
        synced()
        answer(13, ENTER or LISTEN)
        val follow = desiredListens(rig.state.nets, null, null)
        assertEquals(setOf("Missions/Guard", "Missions/Red"), follow)
        follow.forEach { listen(it) }
        expectListen(add = listOf(13)) // Guard waits for its Listen
        confirmed(add = listOf(13))
        gap()
        rig.client.join("Missions/Red")
        rig.pump()
        assertEquals(13, peer.expectJoin())
        rig.message(MumbleMessageType.PERMISSION_DENIED, denied(Mumble.PermissionDenied.DenyType.ChannelFull))
        assertEquals(follow, desiredListens(rig.state.nets, null, null), "a full net still wants its listener")
        assertEquals(setOf("Missions/Red"), rig.state.listening)
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent() // no removal, and no join before a flush
    }

    @Test
    fun `wanted listens survive a drop and go out again on the next session`() {
        listen("Missions/Guard")
        synced()
        answer(14, LISTEN)
        expectListen(add = listOf(14))
        confirmed(add = listOf(14))
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        assertEquals(emptySet(), rig.state.listening)
        synced()
        answer(14, LISTEN)
        expectListen(add = listOf(14))
    }

    @Test
    fun `a listener nobody wants is removed, even one the server adds`() {
        synced()
        rig.message(MumbleMessageType.USER_STATE, user(SELF, listenAdd = listOf(13), actor = 99)) // an admin
        expectListen(remove = listOf(13))
        confirmed(remove = listOf(13))
        assertEquals(emptySet(), rig.state.listening)
    }

    @Test
    fun `a listener on the root or a container is removed too, though it is never a net`() {
        listen("Missions") // a container is never a net: wanting it keeps nothing
        synced()
        rig.message(MumbleMessageType.USER_STATE, user(SELF, listenAdd = listOf(0, 2), actor = 99)) // an admin
        assertEquals(emptySet(), rig.state.listening, "never shown")
        expectListen(remove = listOf(0, 2))
        confirmed(remove = listOf(0, 2))
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS)
        peer.assertNothingSent()
    }

    @Test
    fun `an add waits while one is unanswered, and that one goes out again ANSWER_TIMEOUT_MS after our last UserState`() {
        synced()
        answer(13, LISTEN)
        answer(14, LISTEN)
        listen("Missions/Red")
        expectListen(add = listOf(13))
        listen("Missions/Guard")
        rig.message(MumbleMessageType.USER_STATE, user(SELF, listenAdd = listOf(2), actor = 99)) // an admin
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS - 1)
        peer.assertNothingSent()
        rig.scheduler.advance(1)
        expectListen(remove = listOf(2)) // a removal goes, but no second add while one is in flight
        confirmed(remove = listOf(2))
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS - 1)
        peer.assertNothingSent()
        rig.scheduler.advance(1)
        expectListen(add = listOf(14)) // the first add was never answered: forgotten, and the adds restart by path
        confirmed(add = listOf(14))
        gap()
        expectListen(add = listOf(13))
    }
}
