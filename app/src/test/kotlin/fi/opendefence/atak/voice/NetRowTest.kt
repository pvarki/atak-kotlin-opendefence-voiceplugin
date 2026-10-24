// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.core.Link
import fi.opendefence.atak.voice.core.Net
import fi.opendefence.atak.voice.core.VoiceState
import kotlin.test.Test
import kotlin.test.assertEquals

/** The pane's net tree (plan §7 S10 commit 4): headings, tree order, joins and listen toggles. */
class NetRowTest {
    private fun net(
        path: String,
        enter: Boolean = true,
        listen: Boolean = enter,
        answered: Boolean = true,
        listenBlocked: Boolean = false,
    ) = Net(path, enter, listen, answered = answered, listenBlocked = listenBlocked)

    @Test
    fun `a container shows only above a net that shows, and a net only for context above one`() {
        val state =
            VoiceState(
                link = Link.SYNCED,
                nets =
                    listOf(
                        net("Missions/Bravo", enter = false),
                        net("Units/1st", enter = false),
                        net("Units/1st/A", enter = false),
                        net("Units/1st/A/x"),
                        net("Units/2nd", enter = false),
                    ),
            )
        assertEquals(listOf("Units", "Units/1st", "Units/1st/A", "Units/1st/A/x"), netTree(state, emptySet()).map { it.path })
    }

    @Test
    fun `no state or no nets gives no rows`() {
        assertEquals(emptyList(), netTree(null, setOf("Missions/Guard")))
        assertEquals(emptyList(), netTree(VoiceState(link = Link.BACKOFF), emptySet()))
    }

    @Test
    fun `each container gets a heading, and a net follows its parent in tree order`() {
        val state =
            VoiceState(
                link = Link.SYNCED,
                // Sorted by full path, as the core sends them: "1st A" before "1st/A".
                nets =
                    listOf(
                        net("Missions/Red"),
                        net("Teams/Red"),
                        net("Units/1st", enter = false),
                        net("Units/1st A"),
                        net("Units/1st/A"),
                    ),
            )
        assertEquals(
            listOf(
                "Missions" to 0,
                "Missions/Red" to 1,
                "Teams" to 0,
                "Teams/Red" to 1,
                "Units" to 0,
                "Units/1st" to 1,
                "Units/1st/A" to 2,
                "Units/1st A" to 1,
            ),
            netTree(state, emptySet()).map { it.path to it.depth },
        )
        val names = netTree(state, emptySet()).map { it.name }
        assertEquals(listOf("Missions", "Red", "Teams", "Red", "Units", "1st", "A", "1st A"), names)
    }

    @Test
    fun `a net offers a join with Enter, a toggle when listenable, shows what is asked, heard or blocked, or is left out`() {
        val state =
            VoiceState(
                link = Link.SYNCED,
                currentPath = "Units/1st",
                inWantedNet = true,
                listening = setOf("Missions/Guard", "Roles/HQ"),
                nets =
                    listOf(
                        net("Missions/Alpha"), // asked, the listener not reported yet: not blocked
                        net("Missions/Bravo", enter = false), // closed and not asked: nothing to do there, not shown
                        net("Missions/Guard"),
                        net("Roles/HQ", enter = false), // reported by the server, not asked
                        net("Teams/Red", enter = false, listen = false, listenBlocked = true), // asked, listening blocked
                        net("Units/1st"),
                    ),
            )
        val asked = setOf("Missions/Alpha", "Missions/Guard", "Teams/Red")
        val rows = netTree(state, asked).filter { it.depth > 0 }.associateBy { it.path }
        assertEquals(
            NetRow("Missions/Alpha", "Alpha", 1, enter = true, listenable = true, listened = true),
            rows["Missions/Alpha"],
        )
        assertEquals(null, rows["Missions/Bravo"])
        assertEquals(
            NetRow("Missions/Guard", "Guard", 1, enter = true, listenable = true, listened = true, heard = true),
            rows["Missions/Guard"],
        )
        assertEquals(NetRow("Roles/HQ", "HQ", 1, listenable = true, heard = true), rows["Roles/HQ"])
        assertEquals(
            NetRow("Teams/Red", "Red", 1, listenable = true, listened = true, blocked = true),
            rows["Teams/Red"],
        )
        assertEquals(NetRow("Units/1st", "1st", 1, enter = true, joined = true, listenable = true), rows["Units/1st"])
    }

    @Test
    fun `a net the server put the session in is not joined, so it offers a join`() {
        val state = VoiceState(link = Link.SYNCED, currentPath = "Units/1st", nets = listOf(net("Units/1st")))
        val row = netTree(state, emptySet()).single { it.depth > 0 }
        assertEquals(NetRow("Units/1st", "1st", 1, enter = true, listenable = true), row)
    }

    @Test
    fun `an asked net with no permission answer yet is not blocked, nor is one without Listen`() {
        val state =
            VoiceState(
                link = Link.SYNCED,
                nets =
                    listOf(
                        net("Missions/Guard", enter = false, answered = false), // right after a connect
                        net("Teams/Red", enter = false), // answered: no Listen, which the core does not block
                    ),
            )
        val rows = netTree(state, setOf("Missions/Guard", "Teams/Red")).filter { it.depth > 0 }.associateBy { it.path }
        assertEquals(NetRow("Missions/Guard", "Guard", 1, listenable = true, listened = true), rows["Missions/Guard"])
        assertEquals(NetRow("Teams/Red", "Red", 1, listenable = true, listened = true), rows["Teams/Red"])
    }
}
