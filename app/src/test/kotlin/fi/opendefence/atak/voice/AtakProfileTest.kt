// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The team and role from ATAK's preferences (plan §5.4): the provisional keys and defaults (N17, open). */
class AtakProfileTest {
    private val sp = MemoryPrefs()

    @Test
    fun `team and role are read from locationTeam and atakRoleType (N17, provisional)`() {
        sp.values["locationTeam"] = "Dark Blue"
        sp.values["atakRoleType"] = "Forward Observer"
        sp.values["atakRoleTypeAction"] = "HQ" // not read: N17 picks atakRoleType until the device step
        assertEquals(AtakProfile("Dark Blue", "Forward Observer"), AtakProfile.read(sp))
    }

    @Test
    fun `an absent value falls back to the provisional default (N17)`() {
        assertEquals(AtakProfile("Cyan", "Team Member"), AtakProfile.read(sp))
        sp.values["locationTeam"] = "Red"
        assertEquals(AtakProfile("Red", "Team Member"), AtakProfile.read(sp))
    }

    @Test
    fun `a blank or non-text value means no team or role`() {
        sp.values["locationTeam"] = " "
        sp.values["atakRoleType"] = 3
        assertEquals(AtakProfile(null, null), AtakProfile.read(sp))
    }

    @Test
    fun `only a team or role change, or a clear, is a profile change`() {
        assertTrue(AtakProfile.concerns("locationTeam"))
        assertTrue(AtakProfile.concerns("atakRoleType"))
        assertTrue(AtakProfile.concerns(null))
        assertFalse(AtakProfile.concerns("atakRoleTypeAction"))
        assertFalse(AtakProfile.concerns("locationCallsign"))
    }
}
