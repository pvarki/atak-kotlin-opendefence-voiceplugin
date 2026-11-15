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
    fun `each container gets a heading in the server's order, and a net follows its parent in tree order`() {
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
                "Units" to 0,
                "Units/1st" to 1,
                "Units/1st/A" to 2,
                "Units/1st A" to 1,
                "Missions" to 0,
                "Missions/Red" to 1,
                "Teams" to 0,
                "Teams/Red" to 1,
            ),
            netTree(state, emptySet()).map { it.path to it.depth },
        )
        val names = netTree(state, emptySet()).map { it.name }
        assertEquals(listOf("Units", "1st", "A", "1st A", "Missions", "Red", "Teams", "Red"), names)
    }

    @Test
    fun `the containers go Units, Missions, Teams, Roles, then any other by name`() {
        val paths = listOf("Roles/Medic", "Zulu/A", "Teams/Red", "Alpha/A", "Missions/Guard", "Units/1st")
        val state = VoiceState(link = Link.SYNCED, nets = paths.map { net(it) })
        val headings = netTree(state, emptySet()).filter { it.depth == 0 }.map { it.name }
        assertEquals(listOf("Units", "Missions", "Teams", "Roles", "Alpha", "Zulu"), headings)
    }

    @Test
    fun `Missions, Teams and Roles fold unless the user joined a net there or tapped them open, and Units never folds`() {
        val state =
            VoiceState(
                link = Link.SYNCED,
                currentPath = "Teams/Red",
                inWantedNet = true,
                nets =
                    listOf(
                        net("Units/1st"),
                        net("Missions/Guard"),
                        net("Teams/Blue"),
                        net("Teams/Red"),
                        net("Roles/HQ"),
                        net("Roles/Medic"),
                    ),
            )
        val rows = netTree(state, setOf("Roles/Medic"))
        val shown = { taps: Map<String, Boolean> -> foldRows(rows, taps).map { it.path } }
        assertEquals(
            listOf("Units", "Units/1st", "Missions", "Teams", "Teams/Blue", "Teams/Red", "Roles"),
            shown(emptyMap()),
            "joined in Teams",
        )
        assertEquals(listOf("Teams/Red"), activeIn(rows, "Teams").map { it.path })
        assertEquals(listOf("Roles/Medic"), activeIn(rows, "Roles").map { it.path }, "a listen names the net, folded")
        assertEquals(listOf("Units", "Units/1st", "Missions", "Teams", "Roles"), shown(mapOf("Teams" to false)), "folded by a tap")
        assertEquals(listOf("Roles", "Roles/HQ", "Roles/Medic"), shown(mapOf("Roles" to true)).takeLast(3), "unfolded by a tap")
        val unjoined = netTree(state.copy(currentPath = null, inWantedNet = false), emptySet())
        assertEquals(false, isOpen(unjoined, "Teams", emptyMap()))
        assertEquals(listOf("Units", "Units/1st", "Missions", "Teams", "Roles"), foldRows(unjoined, emptyMap()).map { it.path })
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
