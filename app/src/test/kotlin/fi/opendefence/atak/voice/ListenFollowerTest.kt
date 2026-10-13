// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.VoiceState
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Root A's auto-follow (plan §5.4, §11.2): the difference between the nets to follow and the ones already asked
 * for goes to the client, Guard included, and nothing goes when nothing changed.
 */
class ListenFollowerTest {
    private val sent = mutableListOf<String>()
    private val follower = ListenFollower<String> { client, path, on -> sent += "$client ${if (on) "+" else "-"}$path" }

    private fun net(
        path: String,
        open: Boolean = true,
    ) = Net(path, enter = open, listen = open, speak = open, whisper = false)

    private val tree =
        listOf(
            net("Missions/Alpha"),
            net("Missions/Bravo", open = false),
            net("Missions/Guard"),
            net("Roles/HQ"),
            net("Roles/Medic"),
            net("Teams/Cyan"),
            net("Teams/Red"),
            net("Units/1st"),
        )

    private fun synced(nets: List<Net> = tree) = VoiceState(link = Link.SYNCED, nets = nets)

    private fun takeSent(): List<String> = sent.toList().also { sent.clear() }

    @Test
    fun `the first synced tree adds Guard, open missions, team and role, and nothing goes before it`() {
        follower.profile(AtakProfile("Red", "Medic"))
        follower.state("A", VoiceState(link = Link.CONNECTING))
        assertEquals(emptyList(), takeSent())
        follower.state("A", synced())
        assertEquals(listOf("A +Missions/Alpha", "A +Missions/Guard", "A +Roles/Medic", "A +Teams/Red"), takeSent())
        assertEquals(setOf("Missions/Alpha", "Missions/Guard", "Roles/Medic", "Teams/Red"), follower.wanted)
    }

    @Test
    fun `an unchanged result sends nothing`() {
        follower.profile(AtakProfile("Red", "Medic"))
        follower.state("A", synced())
        takeSent()
        follower.state("A", synced().copy(talkers = listOf("Bravo---x")))
        follower.profile(AtakProfile("Red", "Medic"))
        assertEquals(emptyList(), takeSent())
    }

    @Test
    fun `a team or role change removes the old net and adds the new one`() {
        follower.profile(AtakProfile("Red", "Medic"))
        follower.state("A", synced())
        takeSent()
        follower.profile(AtakProfile("Cyan", null))
        assertEquals(listOf("A -Roles/Medic", "A -Teams/Red", "A +Teams/Cyan"), takeSent())
    }

    @Test
    fun `a mission that closes or goes is removed, and one that opens is added`() {
        follower.state("A", synced())
        takeSent()
        val next = tree.filterNot { it.path == "Missions/Alpha" }.map { if (it.path == "Missions/Bravo") net(it.path) else it }
        follower.state("A", synced(next))
        assertEquals(listOf("A -Missions/Alpha", "A +Missions/Bravo"), takeSent())
    }

    @Test
    fun `a drop keeps what was asked, and the same tree after it sends nothing`() {
        follower.profile(AtakProfile("Red", null))
        follower.state("A", synced())
        takeSent()
        follower.state("A", VoiceState(link = Link.BACKOFF)) // carries no tree
        assertEquals(emptyList(), takeSent())
        // The client keeps its wanted listens across the drop, so a change meanwhile goes to it at once.
        follower.profile(AtakProfile("Cyan", null))
        assertEquals(listOf("A -Teams/Red", "A +Teams/Cyan"), takeSent())
        follower.state("A", synced())
        assertEquals(emptyList(), takeSent())
    }

    @Test
    fun `a reconnect's tree without answers yet keeps what was asked, and the answers then decide`() {
        follower.profile(AtakProfile("Red", null))
        follower.state("A", synced())
        takeSent()
        follower.state("A", VoiceState(link = Link.BACKOFF))
        // A new session lists every net before any PermissionQuery reply: enter and listen read false.
        val unanswered = tree.map { it.copy(enter = false, listen = false, speak = false, answered = false) }
        follower.state("A", synced(unanswered))
        assertEquals(emptyList(), takeSent())
        assertEquals(setOf("Missions/Alpha", "Missions/Guard", "Teams/Red"), follower.wanted)
        val closed = tree.map { if (it.path == "Missions/Alpha") net(it.path, open = false) else it }
        follower.state("A", synced(closed))
        assertEquals(listOf("A -Missions/Alpha"), takeSent())
    }

    @Test
    fun `a new client starts over, and the old one hears nothing more`() {
        follower.state("A", synced())
        takeSent()
        follower.state("B", VoiceState(link = Link.CONNECTING))
        follower.profile(AtakProfile("Red", null))
        assertEquals(emptyList(), takeSent())
        follower.state("B", synced())
        assertEquals(listOf("B +Missions/Alpha", "B +Missions/Guard", "B +Teams/Red"), takeSent())
    }
}
