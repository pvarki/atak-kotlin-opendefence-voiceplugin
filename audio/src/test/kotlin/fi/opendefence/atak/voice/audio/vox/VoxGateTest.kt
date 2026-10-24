// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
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
        assertEquals(-45.6, keepFor(-40.0), 1e-9, "at the default start, -40 dBFS")
        for (start in listOf(-96.0, -70.0, -30.0, 0.0)) assertEquals(0.9 * (1 + start / 96), 1 + keepFor(start) / 96, 1e-12)
        val g = gate()
        assertEquals(listOf(-40.0, keepFor(-40.0)), listOf(g.start, g.keep))
        g.startAt(-32.0)
        assertEquals(listOf(-32.0, keepFor(-32.0)), listOf(g.start, g.keep))
        // A step to -36 dBFS opens the default gate on its second frame, and this one never.
        val step = sine(1000.0, -60.0, 2.0) + sine(1000.0, -36.0, 2.0)
        assertEquals(listOf(101), gate().decide(step).opens())
        assertEquals(emptyList(), g.decide(step).opens())
    }

    @Test
    fun `the default sensitivity starts at -40 dBFS, 0 at -15 and 100 at -47, in steps of 50 and 14 hundredths of a dB`() {
        assertEquals(gate().start, startFor(VOX_SENSITIVITY_DEFAULT), "a new gate's start")
        assertEquals(-40.0, startFor(VOX_SENSITIVITY_DEFAULT), 1e-9)
        assertEquals(-15.0, startFor(0), 1e-9, "the least sensitive")
        assertEquals(-47.0, startFor(VOX_SENSITIVITY_MAX), 1e-9, "the most sensitive")
        for (position in 1..VOX_SENSITIVITY_DEFAULT) assertEquals(-0.5, startFor(position) - startFor(position - 1), 1e-9)
        for (position in VOX_SENSITIVITY_DEFAULT + 1..VOX_SENSITIVITY_MAX) {
            assertEquals(-0.14, startFor(position) - startFor(position - 1), 1e-9)
        }
    }

    @Test
    fun `the high-pass keeps hum and DC out and lets speech through`() {
        // From 3 s over -60 dBFS white noise, at raw levels: after a 2nd-order filter, 50 Hz with the noise reads -46.0
        // dBFS (a 1st-order one leaves -37.0, which opens) and 100 Hz -41.8, both under the start threshold, and 300 Hz
        // -39.2, over it.
        fun opens(over: DoubleArray) = gate().decide(Noise.WHITE.of(-60.0, 8.0, 1).mix(over, samples(3.0))).opens().size
        assertEquals(0, opens(sine(50.0, -27.0, 4.0)), "50 Hz at +33 dB")
        assertEquals(0, opens(sine(100.0, -34.0, 4.0)), "100 Hz at +26 dB")
        assertEquals(1, opens(sine(300.0, -39.0, 4.0)), "300 Hz at +21 dB")
        assertEquals(0, opens(DoubleArray(samples(5.0)) { 10_000.0 }), "a DC step of 10,000 LSB")
    }

    @Test
    fun `a tenth of a dB over the start threshold opens on the step's second frame, a tenth under never does`() {
        // A 1 kHz sine has 20 periods a frame, so every frame reads the same; the step comes at frame 100, in phase.
        fun opens(dbfs: Double) = gate().decide(sine(1000.0, -60.0, 2.0) + sine(1000.0, dbfs, 10.0)).opens()
        assertEquals(listOf(101), opens(-39.9))
        assertEquals(emptyList(), opens(-40.1))
    }

    @Test
    fun `an open gate stays open over the continue threshold, where a closed one never opens`() {
        // A 1 kHz sine at -60 dBFS, at -42 from frame 100 to 199, between the thresholds: alone it opens nothing; after
        // two frames at -32 dBFS it holds the gate open, and at -47, under both, the gate closes 13 frames after them.
        val quiet = sine(1000.0, -60.0, 2.0)
        assertEquals(emptyList(), gate().decide(quiet + sine(1000.0, -42.0, 2.0) + quiet).opens())

        fun after(dbfs: Double) = gate().decide(quiet + sine(1000.0, -32.0, 0.04) + sine(1000.0, dbfs, 1.96) + quiet)
        assertEquals(listOf(101), after(-42.0).opens())
        assertEquals(listOf(199 + 13 + 1), after(-42.0).closes())
        assertEquals(listOf(101 + 13 + 1), after(-47.0).closes())
    }

    @Test
    fun `an onset is decided within 60 ms at any phase`() {
        for (offset in 0 until FRAME_SAMPLES step 48) {
            // Independent noise 13 dB over the start threshold replaces -70 dBFS white noise from 3 s plus the offset.
            val onset = samples(3.0) + offset
            val open = gate().decide(Noise.WHITE.of(-70.0, 6.0, 2).put(Noise.WHITE.of(-27.0, 3.0, 3), onset)).opens()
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
            for (db in listOf(28.0, 38.0, 48.0, 58.0)) {
                for (k in 0 until 40) assertEquals(0, opens(ms, db, k), "$ms ms at +$db dB, ${24 * k} samples on")
            }
        }
        for (k in 0 until 40) assertEquals(1, opens(60, 28.0, k), "60 ms at +28 dB, ${24 * k} samples on")
    }

    @Test
    fun `stationary noise opens nothing under the start threshold, and over it opens once and stays open`() {
        for (noise in Noise.entries) {
            for (dbfs in listOf(-90.0, -70.0, -46.0)) {
                // The warm-up's second, then a minute.
                val open = gate().decide(noise.of(dbfs, 61.0, 1_000L * noise.ordinal - dbfs.toLong())).opens()
                assertEquals(emptyList(), open, "$noise at $dbfs dBFS")
            }
            // As in Mumble: the start threshold belongs over the room's noise.
            val loud = gate().decide(noise.of(-32.0, 11.0, 7))
            assertEquals(listOf(VOX_WARM_FRAMES + 1), loud.opens(), "$noise at -32 dBFS")
            assertEquals(emptyList(), loud.closes(), "$noise at -32 dBFS")
        }
    }

    @Test
    fun `an all-zero frame joins no two loud frames`() {
        val split =
            Noise.PINK
                .of(-60.0, 4.0, 22)
                .put(Noise.PINK.of(-32.0, 0.02, 23), 100 * FRAME_SAMPLES)
                .put(DoubleArray(FRAME_SAMPLES), 101 * FRAME_SAMPLES)
                .put(Noise.PINK.of(-32.0, 0.02, 24), 102 * FRAME_SAMPLES)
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
            gate().decide(Noise.PINK.of(-60.0, 4.0, 20).put(Noise.PINK.of(-32.0, 0.04, 21), frame * FRAME_SAMPLES)).opens()
        assertEquals(emptyList(), from(VOX_WARM_FRAMES - 1), "a burst from the warm-up's last frame")
        assertEquals(listOf(VOX_WARM_FRAMES + 1), from(VOX_WARM_FRAMES), "a burst from the first frame after it")
        // (c) A reset closes an open gate and starts the warm-up over: a burst in it opens nothing, a later one opens.
        val g = gate()
        g.decide(Noise.PINK.of(-60.0, 2.0, 6) + Noise.PINK.of(-32.0, 0.1, 7))
        assertTrue(g.open)
        g.reset()
        assertFalse(g.open)
        val again = g.decide(Noise.PINK.of(-32.0, 0.4, 8) + Noise.PINK.of(-60.0, 1.6, 9) + Noise.PINK.of(-32.0, 0.1, 10))
        assertEquals(listOf(101), again.opens(), "the warm-up's live frames 0 to 19 are loud, frame 100 starts a burst")
    }

    @Test
    fun `the hold is 13 frames after the last loud one, and a loud frame inside it refreshes it`() {
        // A burst 8 dB over the start threshold, over -60 dBFS pink noise, in frames 150 to 179.
        val one = Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-32.0, 0.6, 2), 150 * FRAME_SAMPLES)
        val open = gate().decide(one)
        assertEquals(listOf(151), open.opens())
        assertEquals(listOf(179 + 13 + 1), open.closes(), "open for exactly 13 frames after the last loud one")
        // A one-frame burst at frame 185, inside the hold, refreshes it.
        val two = gate().decide(one.put(Noise.PINK.of(-32.0, 0.02, 3), 185 * FRAME_SAMPLES))
        assertEquals(listOf(151), two.opens())
        assertEquals(listOf(185 + 13 + 1), two.closes())
    }
}
