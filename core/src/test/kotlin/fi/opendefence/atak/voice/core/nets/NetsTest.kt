// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.nets

import com.google.protobuf.MessageLite
import fi.opendefence.atak.voice.core.ENTER
import fi.opendefence.atak.voice.core.LISTEN
import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.SPEAK
import fi.opendefence.atak.voice.core.VoiceState
import fi.opendefence.atak.voice.core.WHISPER
import fi.opendefence.atak.voice.core.channel
import fi.opendefence.atak.voice.core.channelRemove
import fi.opendefence.atak.voice.core.flush
import fi.opendefence.atak.voice.core.permissions
import fi.opendefence.atak.voice.core.user
import fi.opendefence.atak.voice.core.userRemove
import fi.opendefence.atak.voice.core.wire.Mumble
import fi.opendefence.atak.voice.core.wire.MumbleMessageType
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
    ): List<Int> {
        val type =
            when (message) {
                is Mumble.ChannelState -> MumbleMessageType.CHANNEL_STATE
                is Mumble.ChannelRemove -> MumbleMessageType.CHANNEL_REMOVE
                is Mumble.UserState -> MumbleMessageType.USER_STATE
                is Mumble.UserRemove -> MumbleMessageType.USER_REMOVE
                is Mumble.PermissionQuery -> MumbleMessageType.PERMISSION_QUERY
                else -> error("not a nets message")
            }
        return nets.apply(type, message, self)
    }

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

    private fun synced() = nets.into(VoiceState(link = Link.SYNCED), SELF)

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
    fun `the Units filter keeps the ancestors of an enterable net and drops closed branches`() {
        tree()
        apply(permissions(11, ENTER))
        val listed = synced().nets.associateBy { it.path }
        assertEquals(Net("Units/A", enter = false, listen = false, speak = false, whisper = false), listed["Units/A"])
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
        nets.block("Units/A/Red") // a ChannelFull, say
        nets.block("Teams/Red")
        val listed = synced().nets.associateBy { it.path }
        assertEquals(Net("Units/A/Red", enter = false, listen = false, speak = false, whisper = false), listed["Units/A/Red"])
        assertTrue("Units/A" in listed, "its ancestor")
        assertFalse(listed.getValue("Teams/Red").enter)
        assertFalse(nets.canJoin("Units/A/Red"))
    }

    @Test
    fun `nets are sorted by path and carry their permissions`() {
        tree()
        apply(permissions(12, ENTER or LISTEN or SPEAK or WHISPER))
        apply(permissions(14, LISTEN))
        val listed = synced().nets
        assertEquals(listed.map { it.path }.sorted(), listed.map { it.path })
        assertEquals(Net("Teams/Red", enter = true, listen = true, speak = true, whisper = true), listed.single { it.path == "Teams/Red" })
        val guard = listed.single { it.path == "Missions/Guard" }
        assertEquals(Net("Missions/Guard", enter = false, listen = true, speak = false, whisper = false), guard)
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
        assertFalse(nets.into(VoiceState(link = Link.CONNECTING), SELF).canSpeak)
        apply(user(SELF, channel = 13, actor = SELF))
        assertFalse(synced().canSpeak, "no Speak in Missions/Red")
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
        assertFalse(nets.canListen("Teams/Red"))
        assertFalse(synced().nets.single { it.path == "Teams/Red" }.enter)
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
    fun `block holds until a flush`() {
        tree()
        apply(permissions(13, ENTER or LISTEN))
        nets.block("Missions/Red")
        assertFalse(nets.canJoin("Missions/Red"))
        nets.flush()
        apply(permissions(13, ENTER or LISTEN))
        assertTrue(nets.canJoin("Missions/Red"))
        assertTrue(nets.canListen("Missions/Red"))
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
        nets.block("Teams/Red")
        assertEquals(listOf(0, 1, 2, 3, 4, 10, 11, 12, 13, 14, 15), apply(flush(14, LISTEN)))
        assertFalse(nets.canJoin("Missions/Red"), "a stale answer allows no join")
        assertTrue(nets.canListen("Missions/Guard"), "the flush's own answer is fresh")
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
        assertEquals(emptyList(), nets.apply(MumbleMessageType.PERMISSION_DENIED, Mumble.PermissionDenied.getDefaultInstance(), SELF))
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
