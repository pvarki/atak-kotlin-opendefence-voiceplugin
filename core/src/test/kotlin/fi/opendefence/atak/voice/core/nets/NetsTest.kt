// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.nets

import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.ENTER
import fi.opendefence.atak.voice.core.LISTEN
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.SPEAK
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.core.channel
import fi.opendefence.atak.voice.core.channelRemove
import fi.opendefence.atak.voice.core.flush
import fi.opendefence.atak.voice.core.permissions
import fi.opendefence.atak.voice.core.user
import fi.opendefence.atak.voice.core.userRemove
import fi.opendefence.atak.voice.core.wire.Mumble
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Plan §5.4 and §11.2, against the tree the voice server keeps (PV channels.py at 841f2da). */
class NetsTest {
    private val nets = Nets()

    /** Applies [message]; returns the channels Nets asks to query. */
    private fun apply(
        message: MessageLite,
        self: Int = SELF,
    ) = nets.apply(message, self)

    // Root, the four containers, and nets with the same name in three branches.
    private fun tree() {
        apply(channel(0, name = "Root"))
        listOf(1 to "Units", 2 to "Missions", 3 to "Teams", 4 to "Roles").forEach { (id, name) -> apply(channel(id, 0, name)) }
        apply(channel(10, 1, "A"))
        apply(channel(11, 10, "Red"))
        apply(channel(12, 3, "Red"))
        apply(channel(13, 2, "Red"))
        apply(channel(14, 2, "Guard"))
        apply(channel(15, 1, "B"))
    }

    /** A synced client's snapshot, the user having last joined [wanted]. */
    private fun synced(wanted: String? = "Teams/Red") = nets.into(VoiceState(link = Link.SYNCED), SELF, wanted)

    @Test
    fun `duplicate names in different branches are different nets`() {
        tree()
        assertEquals(11, nets.idOf("Units/A/Red"))
        assertEquals(12, nets.idOf("Teams/Red"))
        assertEquals(13, nets.idOf("Missions/Red"))
        assertNull(nets.idOf("Red"))
        assertNull(nets.idOf("Units/Red"))
        assertEquals("Missions/Red", nets.pathOf(13))
    }

    @Test
    fun `the root and the containers are never nets and cannot be joined`() {
        tree()
        (0..4).forEach { apply(permissions(it, ENTER or LISTEN or SPEAK)) }
        for (path in listOf("", "Root", "Units", "Missions", "Teams", "Roles")) {
            assertNull(nets.idOf(path), path)
            assertFalse(nets.canJoin(path), path)
            assertFalse(nets.canListen(path), path)
        }
        assertNull(nets.pathOf(0))
        val listed = synced().nets.map { it.path }
        assertTrue(listed.none { '/' !in it }, "$listed")
        apply(user(SELF, channel = 0))
        assertNull(synced().currentPath)
        apply(user(SELF, channel = 3, actor = SELF))
        assertNull(synced().currentPath, "a container is no net")
        assertFalse(synced().canSpeak)
    }

    @Test
    fun `a temporary channel, and any below it, is never a net, so it is not listed, joined, listened to or talked in`() {
        tree()
        apply(channel(20, 3, "Green", temporary = true)) // a user's own, where a net could be
        apply(channel(21, 20, "Sub"))
        listOf(20, 21).forEach { apply(permissions(it, ENTER or SPEAK or LISTEN)) }
        apply(channel(20, name = "Blue")) // a rename keeps it temporary
        for (path in listOf("Teams/Blue", "Teams/Blue/Sub")) {
            assertNull(nets.idOf(path), path)
            assertFalse(nets.canJoin(path), path)
            assertFalse(nets.canListen(path), path)
        }
        assertNull(nets.pathOf(21))
        apply(user(SELF, channel = 20, actor = 99))
        apply(user(8, "Bravo---b1VS1", channel = 21))
        val s = synced("Teams/Blue")
        assertTrue(s.nets.none { it.path.startsWith("Teams/Blue") }, "${s.nets}")
        assertNull(s.currentPath)
        assertFalse(s.inWantedNet)
        assertFalse(s.canSpeak)
        assertEquals(emptyMap(), s.members)
    }

    @Test
    fun `the Units filter keeps the ancestors of an enterable net and drops closed branches`() {
        tree()
        apply(permissions(11, ENTER))
        val listed = synced().nets.associateBy { it.path }
        assertEquals(Net("Units/A", enter = false, listen = false, answered = false), listed["Units/A"])
        assertTrue(listed.getValue("Units/A/Red").enter)
        assertNull(listed["Units/B"], "a closed Units branch is not listed")
        assertTrue("Missions/Red" in listed, "only Units is filtered")
        assertTrue("Teams/Red" in listed)
    }

    @Test
    fun `a blocked Units net with Enter stays listed, not joinable, and so do its ancestors`() {
        tree()
        apply(permissions(11, ENTER))
        apply(permissions(12, ENTER))
        nets.blockJoin("Units/A/Red") // a ChannelFull, say
        nets.blockJoin("Teams/Red")
        val listed = synced().nets.associateBy { it.path }
        assertEquals(Net("Units/A/Red", enter = false, listen = false), listed["Units/A/Red"])
        assertTrue("Units/A" in listed, "its ancestor")
        assertFalse(listed.getValue("Teams/Red").enter)
        assertFalse(nets.canJoin("Units/A/Red"))
    }

    @Test
    fun `nets are sorted by path and carry their permissions`() {
        tree()
        apply(permissions(12, ENTER or LISTEN or SPEAK))
        apply(permissions(14, LISTEN))
        val listed = synced().nets
        assertEquals(listed.map { it.path }.sorted(), listed.map { it.path })
        assertEquals(Net("Teams/Red", enter = true, listen = true), listed.single { it.path == "Teams/Red" })
        val guard = listed.single { it.path == "Missions/Guard" }
        assertEquals(Net("Missions/Guard", enter = false, listen = true), guard)
        assertTrue(nets.canJoin("Teams/Red"))
        assertTrue(nets.canListen("Missions/Guard"))
        assertFalse(nets.canJoin("Missions/Guard"))
    }

    @Test
    fun `canSpeak needs a synced link, a net and Speak there`() {
        tree()
        apply(permissions(12, ENTER or SPEAK))
        apply(permissions(13, ENTER))
        apply(user(SELF, "Alpha---a3f8b2VS1", channel = 12, actor = SELF))
        assertEquals("Teams/Red", synced().currentPath)
        assertTrue(synced().canSpeak)
        assertFalse(nets.into(VoiceState(link = Link.CONNECTING), SELF, "Teams/Red").canSpeak)
        apply(user(SELF, channel = 13, actor = SELF))
        assertFalse(synced("Missions/Red").canSpeak, "no Speak in Missions/Red")
        assertTrue(synced("Missions/Red").inWantedNet)
    }

    @Test
    fun `canSpeak needs the session in the net the user joined, whoever moved it there`() {
        tree()
        apply(permissions(12, ENTER or SPEAK))
        apply(permissions(13, ENTER or SPEAK))
        apply(user(SELF, channel = 13, actor = SELF)) // our own move
        assertTrue(synced("Missions/Red").canSpeak)
        assertFalse(synced("Teams/Red").canSpeak, "a join the user has replaced since")
        assertFalse(synced(null).canSpeak, "no net joined: the server's choice")
        apply(user(SELF, channel = 12, actor = 99)) // an admin's move
        assertTrue(synced("Teams/Red").canSpeak, "into the user's net")
        val elsewhere = synced("Missions/Red")
        assertEquals("Teams/Red", elsewhere.currentPath)
        assertFalse(elsewhere.inWantedNet)
        assertFalse(elsewhere.canSpeak, "Speak there, but not the user's net")
        apply(user(SELF, channel = 0))
        assertFalse(synced(null).inWantedNet, "the root is no net, though none is wanted either")
    }

    @Test
    fun `a server mute or deafen stops canSpeak until it is lifted`() {
        tree()
        apply(permissions(12, ENTER or SPEAK))
        apply(user(SELF, channel = 12, actor = SELF))
        assertTrue(synced().canSpeak)
        apply(user(SELF, mute = true))
        assertFalse(synced().canSpeak, "muted")
        apply(user(SELF, channel = 12)) // a partial update keeps the mute
        assertFalse(synced().canSpeak)
        apply(user(SELF, mute = false, deaf = false))
        assertTrue(synced().canSpeak)
        apply(user(SELF, deaf = true)) // Murmur's state for a deafened user carries deaf only
        assertFalse(synced().canSpeak, "deafened")
        apply(user(SELF, mute = false, deaf = false))
        apply(user(OTHER, mute = true))
        assertTrue(synced().canSpeak, "another user's mute")
    }

    @Test
    fun `a move by someone else blocks the net we left until a flush, and an answer before it changes nothing`() {
        tree()
        apply(permissions(12, ENTER or LISTEN or SPEAK))
        apply(user(SELF, channel = 12, actor = SELF))
        assertTrue(nets.canJoin("Teams/Red"))
        apply(user(SELF, channel = 0)) // the agent parks us in the root
        assertFalse(nets.canJoin("Teams/Red"))
        assertTrue(nets.canListen("Teams/Red"), "a move blocks joining only")
        val red = synced().nets.single { it.path == "Teams/Red" }
        assertEquals(Net("Teams/Red", enter = false, listen = true), red)
        apply(permissions(12, ENTER or LISTEN or SPEAK))
        assertFalse(nets.canJoin("Teams/Red"), "no retry before a flush")
        assertEquals(listOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14, 15), nets.flush())
        assertFalse(nets.canJoin("Teams/Red"), "a stale answer allows no join")
        apply(permissions(12, ENTER))
        assertTrue(nets.canJoin("Teams/Red"))
    }

    @Test
    fun `a flush keeps the stale answers for the listing and Speak, and a fresh answer replaces them`() {
        tree()
        apply(permissions(12, ENTER or LISTEN or SPEAK))
        apply(permissions(14, LISTEN))
        apply(user(SELF, channel = 12, actor = SELF))
        val before = synced()
        assertTrue(before.canSpeak)
        apply(flush(14, LISTEN)) // Murmur's flush carries the last channel queried, not ours
        assertEquals(before, synced(), "a flush changes nothing shown")
        assertFalse(nets.canJoin("Teams/Red"), "no join on a stale answer")
        assertFalse(nets.canListen("Teams/Red"))
        assertTrue(nets.canListen("Missions/Guard"), "the flush's own answer is fresh")
        apply(permissions(12, ENTER or LISTEN))
        assertFalse(synced().canSpeak, "the fresh answer took Speak away")
        assertTrue(nets.canJoin("Teams/Red"))
    }

    @Test
    fun `an admin's move blocks too, our own move and moves before sync do not`() {
        tree()
        apply(permissions(12, ENTER))
        apply(permissions(13, ENTER))
        apply(user(SELF, channel = 12), self = 0) // before ServerSync, self is not known
        apply(user(SELF, channel = 13), self = 0)
        assertTrue(nets.canJoin("Teams/Red"))
        apply(user(SELF, channel = 12, actor = SELF))
        assertTrue(nets.canJoin("Missions/Red"), "our own move")
        apply(user(SELF, channel = 13, actor = 99))
        assertFalse(nets.canJoin("Teams/Red"), "moved out by an admin")
        apply(user(OTHER, channel = 13))
        apply(user(OTHER, channel = 12))
        assertTrue(nets.canJoin("Missions/Red"), "another user's move")
    }

    @Test
    fun `our listeners come from UserState by path, from before sync on, and a channel removal ends one`() {
        tree()
        apply(user(SELF, listenAdd = listOf(14, 0, 2)), self = 0) // Murmur's sync burst, before ServerSync
        assertEquals(setOf("Missions/Guard"), nets.listening(SELF), "never the root or a container")
        assertEquals(setOf(14, 0, 2), nets.listeningIds(SELF), "by id, the root and containers too")
        apply(user(SELF, listenAdd = listOf(12, 13), actor = SELF))
        apply(user(OTHER, listenAdd = listOf(11)))
        assertEquals(setOf("Missions/Guard", "Teams/Red", "Missions/Red"), synced().listening)
        apply(user(SELF, listenRemove = listOf(13), actor = SELF))
        apply(channelRemove(12))
        assertEquals(setOf("Missions/Guard"), synced().listening)
        assertEquals(emptySet(), nets.listening(OTHER + 1), "an unknown session")
    }

    @Test
    fun `a listener the agent removes blocks its net until a flush, our own removal does not`() {
        tree()
        apply(permissions(13, ENTER or LISTEN))
        apply(permissions(14, LISTEN))
        apply(user(SELF, listenAdd = listOf(13, 14), actor = SELF))
        apply(user(SELF, listenRemove = listOf(14), actor = SELF))
        assertTrue(nets.canListen("Missions/Guard"), "our own removal")
        apply(user(SELF, listenRemove = listOf(13))) // the agent: Murmur names no actor
        assertEquals(emptySet(), nets.listening(SELF))
        assertFalse(nets.canListen("Missions/Red"))
        assertTrue(nets.canJoin("Missions/Red"), "a listener removal blocks listening only")
        val red = synced().nets.single { it.path == "Missions/Red" }
        assertEquals(Net("Missions/Red", enter = true, listen = false, listenBlocked = true), red)
        apply(permissions(13, ENTER or LISTEN))
        assertFalse(nets.canListen("Missions/Red"), "no retry before a flush")
        apply(user(SELF, listenRemove = listOf(12))) // not a listener of ours: nothing to block
        apply(permissions(12, LISTEN))
        assertTrue(nets.canListen("Teams/Red"))
        nets.flush()
        apply(permissions(13, ENTER or LISTEN))
        assertTrue(nets.canListen("Missions/Red"))
    }

    @Test
    fun `an admin's listener removal blocks too, one before sync does not`() {
        tree()
        apply(permissions(13, LISTEN))
        apply(user(SELF, listenAdd = listOf(13)), self = 0)
        apply(user(SELF, listenRemove = listOf(13)), self = 0)
        assertTrue(nets.canListen("Missions/Red"), "before ServerSync, self is not known")
        apply(user(SELF, listenAdd = listOf(13), actor = SELF))
        apply(user(SELF, listenRemove = listOf(13), actor = 99))
        assertFalse(nets.canListen("Missions/Red"), "removed by an admin")
    }

    @Test
    fun `a join block and a listen block each hold until a flush, and neither touches the other`() {
        tree()
        apply(permissions(12, ENTER or LISTEN))
        apply(permissions(13, ENTER or LISTEN))
        nets.blockJoin("Missions/Red")
        nets.blockListen("Teams/Red")
        assertFalse(nets.canJoin("Missions/Red"))
        assertTrue(nets.canListen("Missions/Red"), "a refused join keeps the listener")
        assertFalse(nets.canListen("Teams/Red"))
        assertTrue(nets.canJoin("Teams/Red"), "a refused listener keeps the join")
        nets.flush()
        apply(permissions(12, ENTER or LISTEN))
        apply(permissions(13, ENTER or LISTEN))
        assertTrue(nets.canJoin("Missions/Red"))
        assertTrue(nets.canListen("Teams/Red"))
    }

    @Test
    fun `a net shows whether it is answered and whether listening there is blocked, and a flush clears the block`() {
        tree()
        val unanswered = synced().nets.single { it.path == "Missions/Guard" }
        assertEquals(Net("Missions/Guard", enter = false, listen = false, answered = false), unanswered)
        apply(permissions(14, LISTEN))
        apply(permissions(12, 0)) // answered: no permission at all, which is not a block
        nets.blockListen("Missions/Guard") // a Listen PermissionDenied
        val listed = synced().nets.associateBy { it.path }
        val blocked = Net("Missions/Guard", enter = false, listen = false, listenBlocked = true)
        assertEquals(blocked, listed["Missions/Guard"])
        assertEquals(Net("Teams/Red", enter = false, listen = false), listed["Teams/Red"])
        nets.flush()
        val stale = Net("Missions/Guard", enter = false, listen = true)
        assertEquals(stale, synced().nets.single { it.path == "Missions/Guard" }, "stale, still answered, no longer blocked")
    }

    @Test
    fun `an add Murmur refused is not a listener, though our own echo carries it`() {
        tree()
        apply(permissions(13, LISTEN))
        apply(permissions(14, LISTEN))
        nets.blockListen("Missions/Guard") // the PermissionDenied before the echo
        apply(user(SELF, channel = 12, actor = SELF, listenAdd = listOf(13, 14, 99)))
        assertEquals(setOf(13), nets.listeningIds(SELF), "neither the refused add nor an unknown channel")
        apply(user(SELF, listenAdd = listOf(14), actor = 99))
        assertEquals(setOf("Missions/Red", "Missions/Guard"), nets.listening(SELF), "an admin's add is real")
    }

    @Test
    fun `partial channel updates merge, a parent change moves the path, and a removal forgets the channel`() {
        tree()
        apply(permissions(12, ENTER))
        apply(channel(12)) // no name, no parent: nothing lost
        assertEquals("Teams/Red", nets.pathOf(12))
        apply(channel(12, parent = 2))
        assertEquals("Missions/Red", nets.pathOf(12))
        apply(channel(12, parent = 3, name = "Blue"))
        assertEquals("Teams/Blue", nets.pathOf(12))
        apply(channelRemove(12))
        assertNull(nets.pathOf(12))
        assertNull(nets.idOf("Teams/Blue"))
        apply(channelRemove(12)) // an unknown channel: nothing to forget
        assertEquals(listOf(12), apply(channel(12, 3, "Blue")), "the same id again is new")
        assertFalse(nets.canJoin("Teams/Blue"), "its old answer is gone")
    }

    @Test
    fun `channels that cannot be addressed by a path are never nets`() {
        tree()
        apply(channel(20, 3, "Red/Blue"))
        apply(channel(21, 3, ""))
        apply(channel(22, 99, "Orphan"))
        apply(channel(23, 3)) // no name yet
        apply(channel(30, 31, "Loop"))
        apply(channel(31, 30, "Back"))
        (20..31).forEach { assertNull(nets.pathOf(it), "$it") }
        assertTrue(synced().nets.none { it.path.contains("Red/Blue") || it.path.endsWith("Orphan") })
    }

    @Test
    fun `users are named from UserState and forgotten on UserRemove`() {
        apply(user(OTHER, "Bravo---b1VS1", channel = 0))
        assertEquals("Bravo---b1VS1", nets.nameOf(OTHER))
        apply(user(OTHER, channel = 0)) // a partial update keeps the name
        assertEquals("Bravo---b1VS1", nets.nameOf(OTHER))
        apply(userRemove(OTHER))
        assertNull(nets.nameOf(OTHER))
        apply(userRemove(OTHER)) // an unknown user: nothing to forget
    }

    @Test
    fun `each net lists who is in it by name, sorted, and the root and containers list nobody`() {
        tree()
        apply(user(SELF, "Charlie---c1VS1", channel = 12))
        apply(user(OTHER, "Bravo---b1VS1", channel = 12))
        apply(user(9, "Delta---d1VS1", channel = 14))
        apply(user(10, "Echo---e1VS1", channel = 3)) // a container
        apply(user(11, "Fox---f1VS1", channel = 0)) // the root
        apply(user(12, channel = 14)) // no name yet
        val before = mapOf("Teams/Red" to listOf("Bravo---b1VS1", "Charlie---c1VS1"), "Missions/Guard" to listOf("Delta---d1VS1"))
        assertEquals(before, synced().members)
        apply(user(OTHER, channel = 14)) // a move
        apply(userRemove(9))
        assertEquals(mapOf("Teams/Red" to listOf("Charlie---c1VS1"), "Missions/Guard" to listOf("Bravo---b1VS1")), synced().members)
    }

    @Test
    fun `a new channel is returned for a query once, and a known one is not`() {
        assertEquals(listOf(3), apply(channel(3, 0, "Teams")))
        assertEquals(listOf(12), apply(channel(12, 3, "Red")))
        assertEquals(emptyList(), apply(channel(12, 3, "Blue")))
        assertEquals(emptyList(), apply(channel(12)))
        assertEquals(emptyList(), apply(permissions(12, ENTER)))
        assertEquals(emptyList(), apply(user(SELF, channel = 12, actor = SELF)))
    }

    @Test
    fun `a flush message alone makes every answer stale, drops every block and returns every channel`() {
        tree()
        apply(permissions(12, ENTER))
        apply(permissions(13, ENTER))
        nets.blockJoin("Teams/Red")
        nets.blockListen("Missions/Guard")
        assertEquals(listOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14, 15), apply(flush(14, LISTEN)))
        assertFalse(nets.canJoin("Missions/Red"), "a stale answer allows no join")
        assertTrue(nets.canListen("Missions/Guard"), "the flush's own answer is fresh, and its block is gone")
        apply(permissions(12, ENTER))
        assertTrue(nets.canJoin("Teams/Red"), "the block is gone")
        assertEquals(listOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14, 15), apply(flush()), "a bare flush too")
        assertFalse(nets.canJoin("Teams/Red"))
    }

    @Test
    fun `messages without their key fields and other types change nothing`() {
        tree()
        apply(permissions(13, ENTER))
        val before = synced()
        assertEquals(emptyList(), apply(Mumble.ChannelState.getDefaultInstance()))
        assertEquals(emptyList(), apply(Mumble.UserState.getDefaultInstance()))
        assertEquals(emptyList(), apply(Mumble.PermissionDenied.getDefaultInstance()))
        val unanswered =
            Mumble.PermissionQuery
                .newBuilder()
                .setChannelId(12)
                .build()
        assertEquals(emptyList(), apply(unanswered))
        assertEquals(before, synced())
        assertFalse(nets.canJoin("Teams/Red"))
        assertTrue(nets.canJoin("Missions/Red"))
    }

    private companion object {
        const val SELF = 7
        const val OTHER = 8
    }
}
