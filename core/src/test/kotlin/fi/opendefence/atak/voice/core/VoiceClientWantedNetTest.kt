package fi.opendefence.atak.voice.core

import fi.opendefence.atak.voice.core.fixtures.FakeMurmur
import fi.opendefence.atak.voice.core.session.Event
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Talk only in the net the user last joined. The server places the session at the sync and moves it at will: with
 * no actor when its net, or one above, is renamed or deleted, or on an admin's word. Anywhere else canSpeak is false,
 * so no frame and no key-up goes out (root A mirrors it to the service, which ends a burst and denies a press), until
 * the session is back in the user's net; so too while a join of ours elsewhere is unanswered, as Murmur may carry it
 * out ahead of the next frame. A move not ours out of the user's net, or the loss of its channel, ends the standing
 * join ([VoiceState.lostNet]): only the user's next join brings talk back. Events reach the client through `onEvent`
 * on a ManualScheduler; what it sends crosses a real TLS link to the scripted fake Murmur. Nets: 10 `Units/A`, 11
 * `Units/A/Red`, 12 `Teams/Red`, 13 `Missions/Red`.
 */
class VoiceClientWantedNetTest {
    private val rig = ClientRig(murmur = true, beacons = true)
    private lateinit var peer: FakeMurmur.Peer

    @AfterTest
    fun close() = rig.close()

    /** Secured, and synced with our session in channel [at]; [without] leaves a channel out of the tree. */
    private fun synced(
        at: Int = 0,
        without: Int? = null,
    ) {
        peer = rig.secured()
        rig.sync(without = without, at = at)
        peer.expectQueries(if (without == null) TREE_SIZE else TREE_SIZE - 1)
    }

    /** Fresh answers with Enter and Speak in each of [ids]. */
    private fun open(vararg ids: Int) = ids.forEach { rig.message(permissions(it, ENTER or SPEAK)) }

    /** The user joins [path], net [id]: no talk before Murmur carries the join out, talk after. Then the gap ends. */
    private fun joined(
        path: String,
        id: Int,
    ) {
        rig.client.join(path)
        rig.pump()
        assertEquals(id, peer.expectJoin())
        assertFalse(rig.state.canSpeak, "before the move")
        rig.message(user(SELF, channel = id, actor = SELF))
        assertTrue(rig.state.canSpeak, "${rig.state}")
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
    }

    /** The user leaves [from] for Missions/Red, net 13, and goes back before Murmur answers that join. */
    private fun backBeforeTheAnswer(from: String) {
        rig.client.join("Missions/Red")
        rig.pump()
        assertEquals(13, peer.expectJoin())
        rig.client.join(from)
        rig.pump()
    }

    /** A press's key-up and a frame that ends its burst go out, before anything else. */
    private fun assertTalks() {
        assertTrue(rig.state.canSpeak, "${rig.state}")
        rig.client.keyUp()
        rig.client.sendVoice(byteArrayOf(1), true)
        rig.pump()
        repeat(2) { peer.expect(MumbleMessageType.UDP_TUNNEL) }
    }

    /** Neither a press's key-ups nor its frame goes out, and nothing else does either. */
    private fun assertSilent() {
        assertFalse(rig.state.canSpeak, "${rig.state}")
        rig.client.keyUp()
        rig.pump()
        rig.scheduler.advance(VoiceClient.BEACON_MS)
        rig.client.sendVoice(byteArrayOf(1), true)
        rig.client.unkey()
        rig.pump()
        peer.assertNothingSent()
    }

    @Test
    fun `a net removed under the session moves it up with no actor, and nothing goes out until the user joins again`() {
        synced()
        open(10, 11)
        joined("Units/A/Red", 11)
        // A rename or delete: Murmur flushes us, moves the session up to the nearest net it may enter with no actor,
        // then removes the channel.
        rig.message(flush())
        peer.expectQueries()
        rig.message(user(SELF, channel = 10))
        rig.message(channelRemove(11))
        assertEquals("Units/A", rig.state.currentPath)
        assertFalse(rig.state.inWantedNet)
        assertEquals("Units/A/Red", rig.state.lostNet)
        assertSilent() // Speak in Units/A counts for nothing
        rig.message(flush())
        peer.expectQueries(TREE_SIZE - 1)
        open(10)
        assertSilent()
        rig.message(channel(20, 10, "Red")) // the path again, a new channel: a mission's name used again, say
        assertEquals(listOf(20), peer.expectQueries(1))
        open(20)
        assertSilent() // the standing join ended with the net, so nothing joins what took its path
        rig.client.join("Units/A") // the user picks the net the session is in: nothing to send
        rig.pump()
        assertNull(rig.state.lostNet)
        assertTalks()
    }

    @Test
    fun `a rename of the session's net, or of a net above it, stops talk and sends no join`() {
        synced()
        open(11, 12)
        joined("Teams/Red", 12)
        rig.message(channel(12, name = "Blue")) // in place: the same channel at a new path
        assertEquals("Teams/Blue", rig.state.currentPath)
        assertFalse(rig.state.inWantedNet)
        assertEquals("Teams/Red", rig.state.lostNet)
        assertSilent()
        rig.message(channel(15, 3, "Green"))
        assertEquals(listOf(15), peer.expectQueries(1))
        open(15)
        rig.message(channel(15, name = "Red")) // another channel renamed onto the path
        assertSilent()
        joined("Units/A/Red", 11)
        rig.message(channel(10, name = "B"))
        assertEquals("Units/B/Red", rig.state.currentPath)
        assertEquals("Units/A/Red", rig.state.lostNet)
        assertSilent()
    }

    @Test
    fun `an admin's move ends the standing join, so talk waits for the user's next join`() {
        synced()
        open(12, 13)
        joined("Teams/Red", 12)
        rig.message(user(SELF, channel = 13, actor = 99)) // into Missions/Red, with Speak there
        assertEquals("Missions/Red", rig.state.currentPath)
        assertEquals("Teams/Red", rig.state.lostNet)
        assertSilent()
        rig.message(flush())
        peer.expectQueries()
        open(12, 13)
        assertSilent() // Teams/Red admits the user again, and still no join goes out
        rig.client.join("Missions/Red") // the user picks the net the admin moved the session to
        rig.pump()
        assertTalks()
    }

    @Test
    fun `the agent's move out of the user's net ends the standing join, even once the net admits the user again`() {
        synced()
        open(12)
        joined("Teams/Red", 12)
        rig.message(user(SELF, channel = 0)) // no actor: off the net's invitation list, say
        assertEquals("Teams/Red", rig.state.lostNet)
        rig.message(flush())
        peer.expectQueries()
        open(12) // invited again
        assertSilent()
    }

    @Test
    fun `a move not ours out of the user's net logs its channels and actor, the user's own joins and moves nothing`() {
        synced()
        open(12, 13)
        val own =
            logged {
                joined("Teams/Red", 12)
                joined("Missions/Red", 13) // out of Teams/Red by the user's own move
            }
        assertEquals(emptyList(), infos(own))
        val admin = logged { rig.message(user(SELF, channel = 12, actor = 99)) }
        assertEquals(listOf("moved out of the joined net from=13 to=12 admin=1"), infos(admin))
        val server =
            logged {
                rig.client.join("Teams/Red") // where the admin put the session: no move
                rig.pump()
                assertTalks()
                rig.message(user(SELF, channel = 0)) // no actor
            }
        assertEquals(listOf("moved out of the joined net from=12 to=0 admin=0"), infos(server))
    }

    @Test
    fun `a lost net stays lost across a reconnect, even where Murmur places the session in it`() {
        synced()
        open(12)
        joined("Teams/Red", 12)
        rig.message(user(SELF, channel = 0, actor = 99))
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        synced(at = 12)
        open(12)
        assertEquals("Teams/Red", rig.state.lostNet)
        assertFalse(rig.state.inWantedNet)
        assertSilent()
    }

    @Test
    fun `a deliberate join talks in the new net once Murmur moves the session, and in neither meanwhile`() {
        synced()
        open(12, 13)
        joined("Teams/Red", 12)
        assertTalks()
        rig.client.join("Missions/Red")
        rig.pump()
        assertEquals(13, peer.expectJoin())
        assertEquals("Teams/Red", rig.state.currentPath)
        assertSilent()
        rig.message(user(SELF, channel = 13, actor = SELF))
        assertTalks()
    }

    @Test
    fun `our own move talks only in the net the user wants now, not in one a replaced join reached`() {
        synced()
        open(12, 13)
        rig.client.join("Teams/Red")
        rig.pump()
        assertEquals(12, peer.expectJoin())
        rig.client.join("Missions/Red") // within the gap, so it waits
        rig.pump()
        rig.message(user(SELF, channel = 12, actor = SELF)) // Murmur carries out the first
        assertEquals("Teams/Red", rig.state.currentPath)
        assertSilent()
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
        assertEquals(13, peer.expectJoin())
        rig.message(user(SELF, channel = 13, actor = SELF))
        assertTalks()
    }

    @Test
    fun `back in the session's net before Murmur answers a join elsewhere, nothing goes out until it does`() {
        synced()
        open(12, 13)
        joined("Teams/Red", 12)
        backBeforeTheAnswer("Teams/Red") // Murmur moves the session to Missions/Red ahead of any frame
        assertEquals("Teams/Red", rig.state.currentPath)
        assertFalse(rig.state.inWantedNet)
        assertSilent()
        rig.message(user(SELF, channel = 13, actor = SELF)) // the answer
        assertSilent()
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
        assertEquals(12, peer.expectJoin()) // back to the user's net
        rig.message(user(SELF, channel = 12, actor = SELF))
        assertTalks()
    }

    @Test
    fun `a join Murmur drops unanswered holds talk back only until the answer timeout`() {
        synced()
        open(12, 13)
        joined("Teams/Red", 12)
        backBeforeTheAnswer("Teams/Red")
        assertSilent()
        rig.scheduler.advance(VoiceClient.ANSWER_TIMEOUT_MS) // no answer: Murmur dropped it
        assertTalks()
    }

    @Test
    fun `joining the session's net while the standing join is out talks only once Murmur answers that join`() {
        rig.client.join("Teams/Red")
        synced(at = 13) // Murmur placed the session in Missions/Red
        open(13, 12)
        assertEquals(12, peer.expectJoin()) // the standing join
        rig.client.join("Missions/Red") // the user picks the net the session is in
        rig.pump()
        assertSilent() // Murmur moves the session to Teams/Red first
        rig.message(user(SELF, channel = 12, actor = SELF))
        assertSilent()
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
        assertEquals(13, peer.expectJoin())
        rig.message(user(SELF, channel = 13, actor = SELF))
        assertTalks()
    }

    @Test
    fun `a refused join silences the old net too, and joining it again talks at once`() {
        synced()
        open(12, 13)
        joined("Teams/Red", 12)
        rig.client.join("Missions/Red")
        rig.pump()
        assertEquals(13, peer.expectJoin())
        rig.message(denied(Mumble.PermissionDenied.DenyType.ChannelFull))
        assertEquals("Teams/Red", rig.state.currentPath)
        assertSilent()
        rig.client.join("Teams/Red")
        rig.pump()
        assertTalks()
    }

    @Test
    fun `after a reconnect, talk waits for the session to be in the wanted net, wherever Murmur placed it`() {
        rig.client.join("Teams/Red")
        synced(at = 12) // the channel Murmur remembers for the user: the wanted net, so no join goes out
        open(12)
        assertTalks()
        rig.event(Event.Ended(Refusal.LINK_LOST, null))
        synced(at = 13) // another net, with Speak there
        open(13)
        assertSilent()
        open(12)
        assertEquals(12, peer.expectJoin())
        rig.message(user(SELF, channel = 12, actor = SELF))
        assertTalks()
    }

    @Test
    fun `a wanted net absent at the sync is not joined, and the session talks nowhere until the user picks one`() {
        rig.client.join("Units/A/Red") // stored before the net was deleted
        synced(at = 10, without = 11)
        open(10)
        assertEquals("Units/A", rig.state.currentPath)
        assertEquals("Units/A/Red", rig.state.lostNet)
        assertSilent()
        rig.message(channel(20, 10, "Red"))
        assertEquals(listOf(20), peer.expectQueries(1))
        open(20)
        assertSilent()
        rig.client.join("Units/A/Gone") // a path with no net, as a tap racing its removal
        rig.pump()
        assertEquals("Units/A/Gone", rig.state.lostNet)
        rig.client.join("Units/A")
        rig.pump()
        assertTalks()
    }

    @Test
    fun `a temporary channel at the path of the user's net is never joined`() {
        rig.client.join("Units/A/Red") // stored; the net went while the phone was away
        peer = rig.secured()
        rig.message(channel(20, 10, "Red", temporary = true)) // a user's own, at the freed path
        rig.sync(without = 11, at = 10)
        peer.expectQueries()
        open(10, 20)
        assertEquals("Units/A/Red", rig.state.lostNet)
        assertSilent()
    }

    @Test
    fun `a session the server places in a net before any join talks nowhere until the user joins it`() {
        synced(at = 12)
        open(12)
        assertEquals("Teams/Red", rig.state.currentPath)
        assertSilent()
        rig.client.join("Teams/Red")
        rig.pump()
        assertTalks()
    }

    @Test
    fun `a leave stops talk at once, moves the session to the root, and the next join talks again`() {
        synced()
        open(0, 12)
        joined("Teams/Red", 12)
        rig.client.leave()
        rig.pump()
        assertFalse(rig.state.canSpeak, "before the move")
        assertFalse(rig.state.inWantedNet)
        assertEquals(0, peer.expectJoin())
        rig.message(user(SELF, channel = 0, actor = SELF))
        assertNull(rig.state.currentPath)
        assertNull(rig.state.lostNet)
        rig.scheduler.advance(VoiceClient.SELF_STATE_GAP_MS)
        assertSilent()
        joined("Teams/Red", 12)
        assertTalks()
    }

    @Test
    fun `a leave waits for Enter in the root, and keeps the session in its net without talk meanwhile`() {
        synced()
        open(12)
        joined("Teams/Red", 12)
        rig.client.leave()
        rig.pump()
        assertEquals("Teams/Red", rig.state.currentPath)
        assertSilent()
        open(0)
        rig.pump()
        assertEquals(0, peer.expectJoin())
    }

    @Test
    fun `a leave forgets a lost net, and from no net it sends nothing, nor after a server move into one`() {
        synced()
        open(0, 12)
        joined("Teams/Red", 12)
        rig.message(user(SELF, channel = 0, actor = 99))
        assertEquals("Teams/Red", rig.state.lostNet)
        rig.client.leave()
        rig.pump()
        assertNull(rig.state.lostNet)
        assertSilent()
        rig.message(user(SELF, channel = 12))
        assertEquals("Teams/Red", rig.state.currentPath)
        assertSilent()
    }
}
