// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** VoicePrefs over an in-memory SharedPreferences: the two values, and clear content removing both. */
class VoicePrefsTest {
    private val sp = MemoryPrefs()
    private val prefs = VoicePrefs(sp)

    @Test
    fun `both values are stored and read back`() {
        assertNull(prefs.netPath)
        assertNull(prefs.pttAddress)
        prefs.netPath = "Teams/Red"
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        assertEquals("Teams/Red", VoicePrefs(sp).netPath)
        assertEquals("AA:BB:CC:DD:EE:FF", VoicePrefs(sp).pttAddress)
    }

    @Test
    fun `clear removes both values, synchronously, and nothing else`() {
        sp.values["someone_else"] = "kept"
        prefs.netPath = "Missions/Alpha"
        prefs.pttAddress = "AA:BB:CC:DD:EE:FF"
        prefs.clear()
        assertNull(prefs.netPath)
        assertNull(prefs.pttAddress)
        assertEquals(mapOf<String, Any?>("someone_else" to "kept"), sp.values)
        assertEquals(1, sp.commits)
    }
}
