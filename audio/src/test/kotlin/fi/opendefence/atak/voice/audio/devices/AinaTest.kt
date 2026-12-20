package fi.opendefence.atak.voice.audio.devices

import fi.opendefence.atak.voice.audio.gatt.PttBit
import fi.opendefence.atak.voice.audio.gatt.advertisedBy
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Aina Smart Button config: green is the PTT, and the red, yellow and toggle bits send no edge. */
class AinaTest {
    private fun edges(vararg values: Int): List<Boolean> {
        val seen = mutableListOf<Boolean>()
        val bit = PttBit(AINA.pttMask) { seen += it }
        values.forEach { bit.onValue(byteArrayOf(it.toByte())) }
        return seen
    }

    @Test
    fun `green held with the toggle bit is one press and one release`() =
        assertEquals(listOf(true, false), edges(0x01, 0x81, 0x01, 0x81, 0x00))

    @Test
    fun `red, yellow and the toggle bit alone never press`() = assertEquals(emptyList(), edges(0x02, 0x82, 0x04, 0x84, 0x80, 0x00))

    @Test
    fun `the scan finds it by its service or its ASB name`() {
        assertTrue(AINA.advertisedBy(null, listOf(UUID.fromString("127face1-cb21-11e5-93d0-0002a5d5c51b"))))
        assertTrue(AINA.advertisedBy("ASBD00000", emptyList()))
        assertFalse(AINA.advertisedBy("PTT-Z", emptyList()))
    }
}
