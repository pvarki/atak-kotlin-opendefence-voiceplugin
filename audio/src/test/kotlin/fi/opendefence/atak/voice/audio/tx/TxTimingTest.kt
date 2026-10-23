// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.timings
import org.junit.Rule
import org.junit.rules.TestRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Transmit's M2 timing lines (VOICE-ROADMAP M2): they change nothing about a burst, a VOX open's too, and each emit
 * names the captured frame it encodes, across the warning tone's gap too.
 */
class TxTimingTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    /** One burst: the rig after it, and the frames fed after the priming frame, which is capture index 0. */
    private class Burst(
        val rig: TxRig,
        val fed: List<ShortArray>,
    ) {
        val delivered = rig.delivered.map { it.toList() }
        val emitted = rig.emitted.map { it.first.toList() to it.second }
    }

    // A press of [input], frames, the warning (whose tone closes the gate when tones are on), frames, then the release.
    private fun burst(
        timing: Boolean,
        tones: Boolean,
        input: String = INPUT_SCREEN,
    ): Burst {
        Timing.on = timing
        val rig = TxRig().also { it.tx.tones = tones }
        if (tones) {
            rig.talk(input)
        } else {
            assertTrue(rig.tx.start(input))
            rig.feed(level = 1_000)
        }
        val fed = rig.feedMany(8).toMutableList()
        rig.tx.warn()
        fed += rig.feedMany(4)
        if (tones) {
            rig.toneDone()
            rig.scheduler.advance(rig.gateMs())
        }
        fed += rig.feedMany(6)
        rig.tx.stop()
        return Burst(rig, fed)
    }

    @Test
    fun `the timing hooks never change the frames delivered, the packets emitted or their order`() {
        for (tones in listOf(false, true)) {
            for (input in listOf(INPUT_SCREEN, INPUT_GATT)) {
                val timed = burst(timing = true, tones = tones, input)
                val plain = burst(timing = false, tones = tones, input)
                assertTrue(timed.delivered.isNotEmpty())
                assertEquals(plain.delivered, timed.delivered, "tones=$tones $input")
                assertEquals(plain.emitted, timed.emitted, "tones=$tones $input")
            }
        }
    }

    @Test
    fun `each emit names the capture index of the frame it encodes, across the warning tone's gap`() {
        // Frames 9 to 12 fall under the warning tone; the BLE button's tail holds three back and drops them at the release.
        val frames = mapOf(INPUT_SCREEN to (1L..8L) + (13L..18L), INPUT_GATT to (1L..8L) + (13L..15L))
        for ((input, indices) in frames) {
            Log.lines.clear()
            val b = burst(timing = true, tones = true, input)
            val expected = b.rig.delivered.map { d -> b.fed.indexOfFirst { it === d } + 1L }
            assertEquals(indices, expected, input)
            val emits = timings().filter { it.startsWith("tx.emit ") }
            assertEquals(expected + -1L, emits.map { Regex("f=(-?\\d+)").find(it)!!.groupValues[1].toLong() }, "then the terminator")
            assertTrue(emits.all { Regex("tx.emit b=1 f=-?\\d+ enc=\\d+ out=1").matches(it) }, "$emits")
        }
    }

    @Test
    fun `the burst's start, the end of priming, and TALKING with the encoder's creation time are logged`() {
        burst(timing = true, tones = false)
        val lines = timings()
        assertEquals(listOf("tx.start b=1 warm=0 screen=1", "tx.prime b=1 exit=1"), lines.take(2))
        assertTrue(Regex("tx.talking b=1 enc_new=\\d+").matches(lines[2]), lines[2])
        assertEquals(lines.size, 3 + lines.count { it.startsWith("tx.emit ") }, "$lines")
    }

    @Test
    fun `each start says whether focus and the mode were still held, and whether the screen was on`() {
        Timing.on = true
        val rig = TxRig().also { it.tx.tones = false }
        assertTrue(rig.tx.start())
        rig.tx.stop() // focus and the mode stay held through the cool-down
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        rig.screenOn = false
        assertTrue(rig.tx.start())
        val starts = timings().filter { it.startsWith("tx.start ") }
        assertEquals(listOf("tx.start b=1 warm=0 screen=1", "tx.start b=2 warm=1 screen=0"), starts)
    }

    /** The end-of-priming line of a burst with [tones] whose frames come at [levels], after which [waitMs] pass. */
    private fun primeExit(
        tones: Boolean,
        levels: List<Int>,
        waitMs: Long = 0,
    ): String {
        Log.lines.clear()
        Timing.on = true
        val rig = TxRig().also { it.tx.tones = tones }
        assertTrue(rig.tx.start())
        levels.forEach { rig.feed(level = it) }
        rig.scheduler.advance(waitMs)
        return timings().single { it.startsWith("tx.prime ") }
    }

    @Test
    fun `the end of priming is logged with its reason`() {
        assertEquals("tx.prime b=1 exit=1", primeExit(tones = false, listOf(0)), "the first frame: no tones, no SCO")
        assertEquals("tx.prime b=1 exit=2", primeExit(tones = true, listOf(PRIME_RMS_FLOOR)), "a frame at the floor")
        assertEquals("tx.prime b=1 exit=3", primeExit(tones = true, listOf(0, 0, 0)), "the frame count")
        assertEquals("tx.prime b=1 exit=4", primeExit(tones = true, listOf(0), PRIME_MS), "the timeout on silence")
    }

    @Test
    fun `a frame that yields no packet is logged with out=0, and nothing is emitted for it`() {
        Timing.on = true
        val rig = TxRig().also { it.tx.tones = false }
        assertTrue(rig.tx.start())
        rig.feed(level = 1_000)
        rig.encoders.single().throwNext = true // a fresh encoder takes the next frame
        rig.feedMany(2)
        val emits = timings().filter { it.startsWith("tx.emit ") }.map { it.replace(Regex(" enc=\\d+"), "") }
        assertEquals(listOf("tx.emit b=1 f=0 out=1", "tx.emit b=1 f=1 out=0", "tx.emit b=1 f=2 out=1"), emits)
        assertEquals(2, rig.voiceFrames)
    }

    @Test
    fun `out counts the packets each emit sent, the terminator with the end of the stream ahead of it`() {
        Timing.on = true
        val rig =
            TxRig().also {
                it.tx.tones = false
                it.encodersHoldFirst = true
                it.encoderTail = listOf(byteArrayOf(-1))
            }
        assertTrue(rig.tx.start())
        rig.feed(level = 1_000)
        rig.feedUntilDelivered(2)
        rig.tx.stop()
        val emits = timings().filter { it.startsWith("tx.emit ") }.map { it.replace(Regex(" enc=\\d+"), "") }
        assertEquals(listOf("tx.emit b=1 f=0 out=0", "tx.emit b=1 f=1 out=2", "tx.emit b=1 f=-1 out=2"), emits)
    }

    @Test
    fun `with timing off, transmit logs no timing line and never asks whether the screen is on`() {
        for (tones in listOf(true, false)) {
            val b = burst(timing = false, tones = tones)
            assertTrue(b.delivered.isNotEmpty())
            assertEquals(0, b.rig.screenReads, "tones=$tones")
        }
        assertEquals(emptyList(), timings())
    }

    // VOX's open of -2 on the encoder built ahead, the onset's two frames and four more, then the gate's close.
    private fun voxBurst(timing: Boolean): Burst {
        Timing.on = timing
        val rig = TxRig().also { it.scheduler.runUntilIdle() }
        assertTrue(rig.tx.start(INPUT_VOX, -2))
        val fed = rig.feedMany(6)
        rig.tx.stop()
        return Burst(rig, fed)
    }

    @Test
    fun `a VOX burst logs its start with no screen read, then TALKING, then each frame from the onset's first`() {
        val b = voxBurst(timing = true)
        val lines = timings().map { it.replace(Regex(" enc(_new)?=\\d+"), "") }
        val emits = (0..5).map { "tx.emit b=-2 f=$it out=1" } + "tx.emit b=-2 f=-1 out=1"
        assertEquals(listOf("tx.start b=-2 warm=0", "tx.talking b=-2") + emits, lines)
        assertEquals(0, b.rig.screenReads)
        assertEquals(b.fed, b.rig.delivered, "f=0 and f=1 are the onset's two frames")
    }

    @Test
    fun `the timing hooks change no frame or packet of a VOX burst`() {
        val timed = voxBurst(timing = true)
        val plain = voxBurst(timing = false)
        assertEquals(6, timed.delivered.size)
        assertEquals(plain.delivered, timed.delivered)
        assertEquals(plain.emitted, timed.emitted)
    }
}
