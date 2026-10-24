// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioAttributes.USAGE_GAME
import android.media.AudioAttributes.USAGE_MEDIA
import android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.tx.TONE_TAIL_MS
import fi.opendefence.atak.voice.audio.tx.TONE_TAIL_SCO_MS
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D3's busy rule on a manual clock: our audible audio, other apps' players, and our own player told apart by usage. */
class VoxBusyTest {
    private var t = 5_000_000_000L // ns, on the capture thread's clock
    private val busy = VoxBusy { t }
    private val rechecks = mutableListOf<Long>() // VOX's re-checks, in ms from each call

    private fun ms(n: Long) = MILLISECONDS.toNanos(n)

    private fun others(playing: Int) = busy.others(playing) { rechecks += it }

    @Test
    fun `our audible audio keeps VOX busy until it has played, with the tone tail, judged from a frame's first sample`() {
        assertFalse(busy.busy(), "nothing has played")
        val wrote = t
        busy.heard(40, overSco = false)
        // A frame read before 40 + 100 + 20 ms from the write starts inside the window.
        val until = wrote + ms(40 + TONE_TAIL_MS + FRAME_MS)
        assertTrue(busy.busy(until - 1))
        assertFalse(busy.busy(until))
        t += ms(1_000)
        busy.heard(40, overSco = true)
        val sco = t + ms(40 + TONE_TAIL_SCO_MS + FRAME_MS)
        assertTrue(busy.busy(sco - 1), "over SCO the tail is 450 ms")
        assertFalse(busy.busy(sco))
        t += ms(10)
        busy.heard(0, overSco = false) // a later write, less to play and a shorter tail: the later deadline stands
        assertTrue(busy.busy(sco - 1))
    }

    @Test
    fun `another app's player keeps VOX busy while it plays, and for 450 ms after the last one stops, checked again then`() {
        others(2)
        t += ms(60_000)
        assertTrue(busy.busy(), "however long it plays")
        others(1)
        assertTrue(busy.busy())
        others(0)
        val until = t + ms(TONE_TAIL_SCO_MS + FRAME_MS)
        assertTrue(busy.busy(until - 1))
        assertFalse(busy.busy(until))
        t = until + ms(5_000)
        others(0) // a change among our own players: no tail of its own
        assertFalse(busy.busy())
        assertEquals(listOf(0L, 0L, 0L, TONE_TAIL_SCO_MS + FRAME_MS), rechecks, "at each change, and once more at the tail's end")
    }

    @Test
    fun `whose audio may play tells ours from other apps', and busy is either`() {
        assertEquals(0, busy.whose(), "nothing plays")
        busy.heard(40, overSco = false)
        assertEquals(BUSY_OURS, busy.whose())
        others(1)
        assertEquals(BUSY_OURS or BUSY_OTHERS, busy.whose())
        t += ms(1_000) // ours has played, with its tail
        assertEquals(BUSY_OTHERS, busy.whose())
        others(0)
        assertEquals(BUSY_OTHERS, busy.whose(), "for 450 ms after the last one stops")
        assertTrue(busy.busy())
        t += ms(1_000)
        assertEquals(0, busy.whose())
        assertFalse(busy.busy())
    }

    @Test
    fun `our open track's player is told apart by its usage alone`() {
        assertEquals(0, othersAmong(listOf(USAGE_GAME), USAGE_GAME))
        assertEquals(1, othersAmong(listOf(USAGE_GAME, USAGE_GAME), USAGE_GAME), "another app's with our track's usage")
        assertEquals(1, othersAmong(listOf(USAGE_VOICE_COMMUNICATION), USAGE_GAME))
        for (usages in listOf(emptyList(), listOf(USAGE_GAME), listOf(USAGE_MEDIA, USAGE_VOICE_COMMUNICATION))) {
            assertEquals(usages.size, othersAmong(usages, 0), "no track of ours open")
        }
    }
}
