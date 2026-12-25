package fi.opendefence.atak.voice.devices

import kotlin.test.Test
import kotlin.test.assertEquals

/** Two hold keys on the one key input: the press lasts from the first key down to the last key up. */
class KeyHoldsTest {
    private val edges = mutableListOf<Boolean>()
    private val holds = KeyHolds { edges += it }

    @Test
    fun `one key is one down and one up`() {
        holds.key(true)
        holds.key(false)
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `releasing one of two held keys keeps the press until the other is released`() {
        holds.key(true) // the Active Key
        holds.key(true) // volume up
        holds.key(false) // volume up released
        assertEquals(listOf(true), edges, "one key's release ended the other's press")
        holds.key(false)
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `an up with no key held reports nothing`() {
        holds.key(false)
        assertEquals(emptyList(), edges)
        holds.key(true)
        assertEquals(listOf(true), edges)
    }
}
