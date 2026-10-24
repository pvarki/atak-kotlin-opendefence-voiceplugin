// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * VOX's level gate on seeded signals (VOICE-ROADMAP M6b), so every run decides the same. The tests read decisions only;
 * VoxDetectorTest reads the levels it logs. Noise levels are RMS after the reference high-pass; tones and DC are raw.
 * Each signal starts on a fresh gate at the default thresholds, whose warm-up takes its first second.
 */
class VoxGateTest {
    private fun gate() = VoxGate(VOX_WARM_FRAMES)

    @Test
    fun `the continue threshold is nine tenths of the start's on Mumble's scale, and moves with it`() {
        assertEquals(-52.8, keepFor(-48.0), 1e-9, "at Mumla's default start, -48 dBFS")
        for (start in listOf(-96.0, -70.0, -30.0, 0.0)) assertEquals(0.9 * (1 + start / 96), 1 + keepFor(start) / 96, 1e-12)
        val g = gate()
        assertEquals(listOf(-48.0, keepFor(-48.0)), listOf(g.start, g.keep))
        g.startAt(-40.0)
        assertEquals(listOf(-40.0, keepFor(-40.0)), listOf(g.start, g.keep))
        // A step to -44 dBFS opens the default gate on its second frame, and this one never.
        val step = sine(1000.0, -60.0, 2.0) + sine(1000.0, -44.0, 2.0)
        assertEquals(listOf(101), gate().decide(step).opens())
        assertEquals(emptyList(), g.decide(step).opens())
    }

    @Test
    fun `the high-pass keeps hum and DC out and lets speech through`() {
        // From 3 s over -60 dBFS white noise, at raw levels: after a 2nd-order filter, 50 Hz with the noise reads -53.1
        // dBFS (a 1st-order one leaves -44.9, which opens) and 100 Hz -49.4, both under the start threshold, and 300 Hz
        // -47.0, over it.
        fun opens(over: DoubleArray) = gate().decide(Noise.WHITE.of(-60.0, 8.0, 1).mix(over, samples(3.0))).opens().size
        assertEquals(0, opens(sine(50.0, -35.0, 4.0)), "50 Hz at +25 dB")
        assertEquals(0, opens(sine(100.0, -42.0, 4.0)), "100 Hz at +18 dB")
        assertEquals(1, opens(sine(300.0, -47.0, 4.0)), "300 Hz at +13 dB")
        assertEquals(0, opens(DoubleArray(samples(5.0)) { 10_000.0 }), "a DC step of 10,000 LSB")
    }

    @Test
    fun `a tenth of a dB over the start threshold opens on the step's second frame, a tenth under never does`() {
        // A 1 kHz sine has 20 periods a frame, so every frame reads the same; the step comes at frame 100, in phase.
        fun opens(dbfs: Double) = gate().decide(sine(1000.0, -60.0, 2.0) + sine(1000.0, dbfs, 10.0)).opens()
        assertEquals(listOf(101), opens(-47.9))
        assertEquals(emptyList(), opens(-48.1))
    }

    @Test
    fun `an open gate stays open over the continue threshold, where a closed one never opens`() {
        // A 1 kHz sine at -60 dBFS, at -50 from frame 100 to 199, between the thresholds: alone it opens nothing; after
        // two frames at -40 dBFS it holds the gate open, and at -54, under both, the gate closes 13 frames after them.
        val quiet = sine(1000.0, -60.0, 2.0)
        assertEquals(emptyList(), gate().decide(quiet + sine(1000.0, -50.0, 2.0) + quiet).opens())

        fun after(dbfs: Double) = gate().decide(quiet + sine(1000.0, -40.0, 0.04) + sine(1000.0, dbfs, 1.96) + quiet)
        assertEquals(listOf(101), after(-50.0).opens())
        assertEquals(listOf(199 + 13 + 1), after(-50.0).closes())
        assertEquals(listOf(101 + 13 + 1), after(-54.0).closes())
    }

    @Test
    fun `an onset is decided within 60 ms at any phase`() {
        for (offset in 0 until FRAME_SAMPLES step 48) {
            // Independent noise 13 dB over the start threshold replaces -70 dBFS white noise from 3 s plus the offset.
            val onset = samples(3.0) + offset
            val open = gate().decide(Noise.WHITE.of(-70.0, 6.0, 2).put(Noise.WHITE.of(-35.0, 3.0, 3), onset)).opens()
            val decided = open.firstOrNull() ?: fail("the onset $offset samples into its frame never opened")
            val ms = ((decided + 1) * FRAME_SAMPLES - onset) * 1000.0 / SAMPLE_RATE_HZ
            assertTrue(ms > 0 && ms <= 60, "the onset $offset samples into its frame was decided $ms ms after it")
        }
    }

    @Test
    fun `a click up to 10 ms never opens, 60 ms always does`() {
        // 40 onsets 24 samples apart cover every phase against the frames, each over its own -60 dBFS white noise.
        val noise = List(40) { Noise.WHITE.of(-60.0, 3.0, 100L + it) }

        fun opens(
            ms: Int,
            db: Double,
            k: Int,
        ) = gate().decide(noise[k].mix(hannBurst(ms, -60 + db, 200L + k), samples(2.0) + 24 * k)).opens().size
        for (ms in listOf(1, 2, 5, 10)) {
            for (db in listOf(20.0, 30.0, 40.0, 50.0)) {
                for (k in 0 until 40) assertEquals(0, opens(ms, db, k), "$ms ms at +$db dB, ${24 * k} samples on")
            }
        }
        for (k in 0 until 40) assertEquals(1, opens(60, 20.0, k), "60 ms at +20 dB, ${24 * k} samples on")
    }

    @Test
    fun `stationary noise opens nothing under the start threshold, and over it opens once and stays open`() {
        for (noise in Noise.entries) {
            for (dbfs in listOf(-90.0, -70.0, -54.0)) {
                // The warm-up's second, then a minute.
                val open = gate().decide(noise.of(dbfs, 61.0, 1_000L * noise.ordinal - dbfs.toLong())).opens()
                assertEquals(emptyList(), open, "$noise at $dbfs dBFS")
            }
            // As in Mumble: the start threshold belongs over the room's noise.
            val loud = gate().decide(noise.of(-40.0, 11.0, 7))
            assertEquals(listOf(VOX_WARM_FRAMES + 1), loud.opens(), "$noise at -40 dBFS")
            assertEquals(emptyList(), loud.closes(), "$noise at -40 dBFS")
        }
    }

    @Test
    fun `an all-zero frame joins no two loud frames`() {
        val split =
            Noise.PINK
                .of(-60.0, 4.0, 22)
                .put(Noise.PINK.of(-40.0, 0.02, 23), 100 * FRAME_SAMPLES)
                .put(DoubleArray(FRAME_SAMPLES), 101 * FRAME_SAMPLES)
                .put(Noise.PINK.of(-40.0, 0.02, 24), 102 * FRAME_SAMPLES)
        assertEquals(emptyList(), gate().decide(split).opens(), "loud, all zero, loud")
        val g = gate()
        g.frame(ShortArray(FRAME_SAMPLES))
        assertTrue(g.zero)
        g.frame(ShortArray(FRAME_SAMPLES) { if (it == FRAME_SAMPLES - 1) -1 else 0 })
        assertFalse(g.zero, "one sample of -1 is live")
        g.frame(ShortArray(0))
        assertTrue(g.zero, "an empty frame counts as all zero")
    }

    @Test
    fun `no decision in the warm-up, and a cold start opens nothing`() {
        // More all-zero frames than a warm-up, which earn it no credit: it still covers (a)'s burst and (b)'s hiss.
        val dead = DoubleArray((VOX_WARM_FRAMES + 10) * FRAME_SAMPLES)
        // (a) A burst 20 dB over the noise in live frames 10 to 29.
        val a = Noise.PINK.of(-50.0, 4.0, 1).put(Noise.PINK.of(-30.0, 0.4, 2), 10 * FRAME_SAMPLES)
        assertEquals(emptyList(), gate().decide(dead + a).opens(), "a burst in the warm-up")
        // (b) A cold chipset's hiss, rising from -90 to -20 dBFS over 300 ms and settling at -60.
        val b =
            Noise.BAND.of(-30.0, 6.0, 4).gain { t ->
                when {
                    t < 0.3 -> -60 + 70 * t / 0.3
                    t < 0.5 -> 10.0
                    else -> -30.0
                }
            }
        assertEquals(emptyList(), gate().decide(dead + b).opens(), "a cold start's hiss")

        // The warm-up is exactly its live frames: a two-frame burst from the last of them opens nothing, and one from
        // the frame after opens on its second frame.
        fun from(frame: Int) =
            gate().decide(Noise.PINK.of(-60.0, 4.0, 20).put(Noise.PINK.of(-40.0, 0.04, 21), frame * FRAME_SAMPLES)).opens()
        assertEquals(emptyList(), from(VOX_WARM_FRAMES - 1), "a burst from the warm-up's last frame")
        assertEquals(listOf(VOX_WARM_FRAMES + 1), from(VOX_WARM_FRAMES), "a burst from the first frame after it")
        // (c) A reset closes an open gate and starts the warm-up over: a burst in it opens nothing, a later one opens.
        val g = gate()
        g.decide(Noise.PINK.of(-60.0, 2.0, 6) + Noise.PINK.of(-40.0, 0.1, 7))
        assertTrue(g.open)
        g.reset()
        assertFalse(g.open)
        val again = g.decide(Noise.PINK.of(-40.0, 0.4, 8) + Noise.PINK.of(-60.0, 1.6, 9) + Noise.PINK.of(-40.0, 0.1, 10))
        assertEquals(listOf(101), again.opens(), "the warm-up's live frames 0 to 19 are loud, frame 100 starts a burst")
    }

    @Test
    fun `the hold is 13 frames after the last loud one, and a loud frame inside it refreshes it`() {
        // A burst 20 dB over -60 dBFS pink noise in frames 150 to 179.
        val one = Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES)
        val open = gate().decide(one)
        assertEquals(listOf(151), open.opens())
        assertEquals(listOf(179 + 13 + 1), open.closes(), "open for exactly 13 frames after the last loud one")
        // A one-frame burst at frame 185, inside the hold, refreshes it.
        val two = gate().decide(one.put(Noise.PINK.of(-40.0, 0.02, 3), 185 * FRAME_SAMPLES))
        assertEquals(listOf(151), two.opens())
        assertEquals(listOf(185 + 13 + 1), two.closes())
    }

    @Test
    fun `a busy frame earns no warm-up credit and decides nothing`() {
        // A step 20 dB up whose first frame is busy opens on its third, two loud frames after the busy one.
        val step = Noise.PINK.of(-60.0, 4.0, 20).put(Noise.PINK.of(-40.0, 0.1, 21), 150 * FRAME_SAMPLES)
        assertEquals(listOf(151), gate().decide(step).opens())
        assertEquals(listOf(152), gate().decide(step) { it == 150 }.opens())

        // 50 busy frames, then the warm-up's 50 live ones: a two-frame burst from its last opens nothing, one from the
        // frame after opens on its second frame.
        fun from(frame: Int) =
            gate()
                .decide(Noise.PINK.of(-60.0, 4.0, 22).put(Noise.PINK.of(-40.0, 0.04, 23), frame * FRAME_SAMPLES)) {
                    it < VOX_WARM_FRAMES
                }.opens()
        assertEquals(emptyList(), from(2 * VOX_WARM_FRAMES - 1), "a burst from the 50th live frame after 50 busy ones")
        assertEquals(listOf(2 * VOX_WARM_FRAMES + 1), from(2 * VOX_WARM_FRAMES))
    }

    @Test
    fun `an open gate counts its hold as before while busy, and a loud busy frame restarts it`() {
        // The hold test's burst, 20 dB over -60 dBFS pink noise in frames 150 to 179, with audio playing from frame 180.
        val one = Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES)
        val busy = { frame: Int -> frame >= 180 }
        assertEquals(listOf(179 + 13 + 1), gate().decide(one, busy).closes())
        assertEquals(listOf(185 + 13 + 1), gate().decide(one.put(Noise.PINK.of(-40.0, 0.02, 3), 185 * FRAME_SAMPLES), busy).closes())
    }

    @Test
    fun `an onset that playback holds back is marked once a loud stretch, never on an open or a warming gate`() {
        // The hold test's burst, 20 dB over -60 dBFS pink noise in frames 150 to 179, and a second in frames 200 to 209.
        val one = Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES)
        val two = one.put(Noise.PINK.of(-40.0, 0.2, 3), 200 * FRAME_SAMPLES)

        fun suppressed(
            x: DoubleArray,
            busy: (Int) -> Boolean,
        ): List<Int> {
            val g = gate()
            val marked = mutableListOf<Int>()
            for ((i, f) in frames(x).withIndex()) {
                g.frame(f, busy(i))
                if (g.suppressed) marked += i
            }
            return marked
        }
        assertEquals(listOf(151), suppressed(one) { it in 140 until 190 }, "the onset's second frame")
        assertEquals(listOf(151, 201), suppressed(two) { it in 140 until 260 }, "one a loud stretch")
        assertEquals(emptyList(), suppressed(one) { false }, "nothing plays: the gate opens instead")
        assertEquals(emptyList(), suppressed(one) { it >= 152 }, "playback once the gate is open")
        assertEquals(emptyList(), suppressed(one) { it < 160 }, "busy from the start: no warm-up, so nothing is decided")
    }
}
