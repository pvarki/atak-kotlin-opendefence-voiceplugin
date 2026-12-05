package fi.opendefence.atak.voice.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class VoiceStateTest {
    @Test
    fun `every refusal has the retry tier of plan section 5_3`() {
        val expected =
            mapOf(
                Refusal.TLS to Retry.STOP,
                Refusal.NO_IDENTITY to Retry.STOP,
                Refusal.WRONG_USER_PW to Retry.LONG,
                Refusal.KICKED to Retry.LONG,
                Refusal.AUTHENTICATOR_FAIL to Retry.SHORT,
                Refusal.WRONG_SERVER_PW to Retry.NORMAL,
                Refusal.SERVER_FULL to Retry.NORMAL,
                Refusal.OTHER_REJECT to Retry.NORMAL,
                Refusal.NO_SERVER to Retry.NORMAL,
                Refusal.LINK_LOST to Retry.NORMAL,
            )
        assertEquals(Refusal.entries.toSet(), expected.keys)
        Refusal.entries.forEach { assertEquals(expected[it], it.retry, it.name) }
    }

    @Test
    fun `a schedule walks its delays, then repeats the last`() {
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 10_000, 10_000), (0..5).map { Retry.SHORT.delayMs(it) })
        assertEquals(listOf(1_000L, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000, 60_000), (0..7).map { Retry.NORMAL.delayMs(it) })
        assertEquals(listOf(30_000L, 60_000, 120_000, 300_000, 300_000), (0..4).map { Retry.LONG.delayMs(it) })
        assertEquals(1_000L, Retry.NORMAL.delayMs(-1))
        assertEquals(60_000L, Retry.NORMAL.delayMs(Int.MAX_VALUE))
    }

    @Test
    fun `stop has no timer`() = assertNull(Retry.STOP.delayMs(0))

    @Test
    fun `a new state is closed, in no net, and cannot speak`() {
        val s = VoiceState()
        assertEquals(Link.CLOSED, s.link)
        assertNull(s.refusal)
        assertNull(s.serverText)
        assertNull(s.currentPath)
        assertEquals(emptySet(), s.listening)
        assertEquals(emptyList(), s.nets)
        assertEquals(emptyList(), s.talkers)
        assertFalse(s.canSpeak)
    }
}
