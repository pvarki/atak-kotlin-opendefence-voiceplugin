// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.nets

import fi.opendefence.atak.voice.core.Net
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `desiredListens` (plan §5.4, §11.2) over the tree the voice server keeps (PV channels.py at 841f2da): Guard by
 * default, missions by Enter, and the team and role nets named exactly as the server names them.
 */
class DesiredListensTest {
    private fun net(
        path: String,
        enter: Boolean = false,
        listen: Boolean = false,
    ) = Net(path, enter = enter, listen = listen, speak = false, whisper = false)

    // Every fixed net the server creates, a few unit and mission nets, and Guard without any permission.
    private val tree =
        TEAM_COLOURS.map { net("Teams/$it") } + ROLES.map { net("Roles/$it") } +
            listOf(
                net("Units/A", enter = true),
                net("Units/A/Red", enter = true),
                net("Missions/Guard"),
                net("Missions/Red", enter = true),
                net("Missions/Alpha", enter = true),
                net("Missions/Bravo"),
                net("Missions/Red/Huddle", enter = true), // a temporary channel inside a mission
            )

    @Test
    fun `Guard is listened to by default, whatever its permissions, and only if the tree has it`() {
        assertEquals(setOf("Missions/Guard"), desiredListens(listOf(net("Missions/Guard"), net("Units/A", enter = true)), null, null))
        assertEquals(setOf("Missions/Guard"), desiredListens(listOf(net("Missions/Guard", enter = true)), null, null))
        assertEquals(emptySet(), desiredListens(listOf(net("Missions/Red")), null, null), "no Guard in the tree")
        assertEquals(emptySet(), desiredListens(emptyList(), "Red", "HQ"), "no tree yet")
    }

    @Test
    fun `missions are followed by Enter, never a channel inside one, and never a Units net`() {
        assertEquals(setOf("Missions/Guard", "Missions/Alpha", "Missions/Red"), desiredListens(tree, null, null))
    }

    @Test
    fun `a mission is followed while either Enter or Listen is open, so a refused join keeps it`() {
        val nets = listOf(net("Missions/Red", listen = true), net("Missions/Alpha", enter = true), net("Missions/Bravo"))
        assertEquals(setOf("Missions/Red", "Missions/Alpha"), desiredListens(nets, null, null))
    }

    @Test
    fun `every team colour and role maps to its net by its exact name`() {
        for (colour in TEAM_COLOURS) {
            assertEquals(setOf("Missions/Guard", "Teams/$colour"), desiredListens(tree.filter { !it.enter }, colour, null), colour)
        }
        for (role in ROLES) {
            assertEquals(setOf("Missions/Guard", "Roles/$role"), desiredListens(tree.filter { !it.enter }, null, role), role)
        }
        assertEquals(
            setOf("Missions/Guard", "Missions/Alpha", "Missions/Red", "Teams/Dark Blue", "Roles/Forward Observer"),
            desiredListens(tree, "Dark Blue", "Forward Observer"),
        )
    }

    @Test
    fun `an absent team or role adds nothing, and neither does a name the server does not use`() {
        val base = desiredListens(tree, null, null)
        assertEquals(base + "Roles/HQ", desiredListens(tree, null, "HQ"), "no team")
        assertEquals(base + "Teams/Red", desiredListens(tree, "Red", null), "no role")
        for (name in listOf("red", "Dark blue", " Red", "Red ", "", "Blue/..", "Red/Huddle", "Purple/")) {
            assertEquals(base, desiredListens(tree, name, name), "'$name'")
        }
        assertEquals(base + "Teams/Red", desiredListens(tree, "Red", "Red"), "Red is a colour, not a role")
    }

    @Test
    fun `a team or role net missing from the tree is not followed`() {
        val withoutRed = tree.filter { it.path != "Teams/Red" && it.path != "Roles/HQ" }
        assertEquals(setOf("Missions/Guard", "Missions/Alpha", "Missions/Red"), desiredListens(withoutRed, "Red", "HQ"))
        val nested = listOf(net("Teams/Red/Huddle"), net("Roles/HQ/Huddle"))
        assertEquals(emptySet(), desiredListens(nested, "Red/Huddle", "HQ/Huddle"), "only a direct child of the container")
    }

    private companion object {
        // PV mumble/src/mumblermapi/channels.py at 841f2da: TEAM_COLOURS and ROLES.
        val TEAM_COLOURS =
            listOf(
                "White",
                "Yellow",
                "Orange",
                "Magenta",
                "Red",
                "Maroon",
                "Purple",
                "Dark Blue",
                "Blue",
                "Cyan",
                "Teal",
                "Green",
                "Dark Green",
                "Brown",
            )
        val ROLES = listOf("Team Member", "Team Lead", "HQ", "Sniper", "Medic", "Forward Observer", "RTO", "K9")
    }
}
