// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.Random
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * VOX's level gate on seeded signals (VOICE-ROADMAP M6b), so every run decides the same. The tests read decisions only,
 * as nothing outside the gate reads a level. Noise levels are RMS after the reference high-pass; tones and DC are raw.
 * Each signal starts on a fresh gate, whose warm-up takes its first second, and whose tail source gives the shortest
 * hold (u = 0) unless a test says otherwise.
 */
class VoxGateTest {
    /** The least u whose tail reaches the cap: the longest hold. */
    private val longest = 1 - 2.0.pow(-4.8)

    private fun gate(u: Double = 0.0) = VoxGate(VOX_WARM_FRAMES) { u }

    /** A gate with the shortest hold that counts the tails it draws. */
    private class Counted {
        var draws = 0
        val gate =
            VoxGate(VOX_WARM_FRAMES) {
                draws++
                0.0
            }
    }

    @Test
    fun `the high-pass keeps hum and DC out and lets speech through`() {
        // From 3 s over -60 dBFS white noise, at raw levels: after a 2nd-order filter 50 Hz is 5.9 dB over the noise (a
        // 1st-order one leaves 15, which opens), 100 Hz is 10.2 dB over it, and 300 Hz 12.7.
        fun opens(over: DoubleArray) = gate().decide(Noise.WHITE.of(-60.0, 8.0, 1).mix(over, samples(3.0))).opens().size
        assertEquals(0, opens(sine(50.0, -35.0, 4.0)), "50 Hz at +25 dB")
        assertEquals(0, opens(sine(100.0, -42.0, 4.0)), "100 Hz at +18 dB")
        assertEquals(1, opens(sine(300.0, -47.0, 4.0)), "300 Hz at +13 dB")
        assertEquals(0, opens(DoubleArray(samples(5.0)) { 10_000.0 }), "a DC step of 10,000 LSB")
    }

    @Test
    fun `12 dB and a tenth over a steady floor opens on the step's second frame, a tenth less never does`() {
        // A 1 kHz sine has 20 periods a frame, so every frame reads the same and the floor settles on it; the step comes
        // at frame 100, in phase.
        fun opens(stepDb: Double) = gate().decide(sine(1000.0, -50.0, 2.0) + sine(1000.0, -50.0 + stepDb, 10.0)).opens()
        assertEquals(listOf(101), opens(12.1))
        assertEquals(emptyList(), opens(11.9))
    }

    @Test
    fun `an onset is decided within 60 ms at any phase`() {
        for (offset in 0 until FRAME_SAMPLES step 48) {
            // Independent noise 13 dB louder takes over from -70 dBFS white noise at 3 s plus the offset.
            val onset = samples(3.0) + offset
            val open = gate().decide(Noise.WHITE.of(-70.0, 6.0, 2).put(Noise.WHITE.of(-57.0, 3.0, 3), onset)).opens()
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
    fun `stationary noise never opens`() {
        for (noise in Noise.entries) {
            for (dbfs in listOf(-90.0, -70.0, -50.0, -35.0)) {
                // The warm-up's second, then a minute.
                val open = gate().decide(noise.of(dbfs, 61.0, 1_000L * noise.ordinal - dbfs.toLong())).opens()
                assertEquals(emptyList(), open, "$noise at $dbfs dBFS")
            }
        }
    }

    @Test
    fun `zeros do not drag the floor down`() {
        // A floor dragged to the clamp by the 30 s of zeros would open on the noise's return, 22 dB over it.
        val x = Noise.PINK.of(-50.0, 2.0, 1) + DoubleArray(samples(30.0)) + Noise.PINK.of(-50.0, 5.0, 2)
        assertEquals(emptyList(), gate().decide(x).opens())
        // Nor do they join two loud frames: one between them makes the gate forget the first.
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
    fun `the floor outruns an AGC ramp`() {
        // Pink noise at -60 dBFS gains 40 dB from 3 s: at 6 dB/s, the cap of WebRTC's AGC2, and at 10 dB/s.
        for (rate in listOf(6.0, 10.0)) {
            val x = Noise.PINK.of(-60.0, 3 + 40 / rate + 8, 7).gain { t -> (rate * (t - 3)).coerceIn(0.0, 40.0) }
            assertEquals(emptyList(), gate().decide(x).opens(), "$rate dB/s")
        }
    }

    @Test
    fun `the floor stops at its clamp and follows a fall in noise within a second`() {
        // Over noise far under the clamp the floor sits on it, at -72 dBFS, and the threshold at -60: a burst 5 dB under
        // the threshold opens nothing, one 5 dB over it opens.
        fun clamped(db: Double) = gate().decide(Noise.WHITE.of(-95.0, 3.0, 40).mix(Noise.PINK.of(db, 0.2, 41), samples(2.0))).opens()
        assertEquals(emptyList(), clamped(-65.0), "5 dB under the clamp's threshold")
        assertEquals(listOf(101), clamped(-55.0), "5 dB over it")
        // White noise falls 30 dB at 3 s, and a second later a burst 13 dB over the new noise opens.
        val fall = Noise.WHITE.of(-30.0, 3.0, 42) + Noise.WHITE.of(-60.0, 2.0, 43)
        assertEquals(listOf(201), gate().decide(fall.mix(Noise.WHITE.of(-47.0, 0.2, 44), 200 * FRAME_SAMPLES)).opens())
    }

    @Test
    fun `a noise step that opens is let go`() {
        val quiet = Noise.PINK.of(-70.0, 4.0, 3)
        val step = quiet + Noise.PINK.of(-40.0, 30.0, 4)
        val up30 = gate(longest).decide(step)
        assertEquals(1, up30.opens().size, "a +30 dB step opens once")
        val s = (up30.closes().single() * FRAME_SAMPLES - quiet.size).toDouble() / SAMPLE_RATE_HZ
        assertTrue(s <= 6, "and is let go $s s after the step")
        assertEquals(emptyList(), gate().decide(quiet + Noise.PINK.of(-60.0, 30.0, 4)).opens(), "a +10 dB step")
        // An all-zero frame in the step starts its loud run over: the floor waits for a second of loud frames from
        // there, not from the step, before it climbs, so the step is let go later.
        val zeroed = gate(longest).decide(step.put(DoubleArray(FRAME_SAMPLES), 230 * FRAME_SAMPLES)).closes().single()
        assertTrue(zeroed > up30.closes().single(), "with an all-zero frame at 230, let go after frame $zeroed")
    }

    @Test
    fun `no decision in the warm-up, and a cold start opens nothing`() {
        // More all-zero frames than a warm-up, which earn it no credit: it still covers (a)'s burst and (b)'s rise.
        val dead = DoubleArray((VOX_WARM_FRAMES + 10) * FRAME_SAMPLES)
        // (a) A burst 20 dB over the noise in live frames 10 to 29.
        val a = Noise.PINK.of(-50.0, 4.0, 1).put(Noise.PINK.of(-30.0, 0.4, 2), 10 * FRAME_SAMPLES)
        assertEquals(emptyList(), gate().decide(dead + a).opens(), "a burst in the warm-up")
        // (b) A cold chipset's hiss, rising from -90 to -20 dBFS over 300 ms and settling at -30.
        val b =
            Noise.BAND.of(-30.0, 6.0, 4).gain { t ->
                when {
                    t < 0.3 -> -60 + 70 * t / 0.3
                    t < 0.5 -> 10.0
                    else -> 0.0
                }
            }
        assertEquals(emptyList(), gate().decide(dead + b).opens(), "a cold start's hiss")

        // The warm-up is exactly its live frames: a burst from the last of them opens nothing, as the floor takes it
        // in, and one from the frame after opens on its second frame.
        fun from(frame: Int) =
            gate().decide(Noise.PINK.of(-60.0, 4.0, 20).put(Noise.PINK.of(-40.0, 0.1, 21), frame * FRAME_SAMPLES)).opens()
        assertEquals(emptyList(), from(VOX_WARM_FRAMES - 1), "a burst from the warm-up's last frame")
        assertEquals(listOf(VOX_WARM_FRAMES + 1), from(VOX_WARM_FRAMES), "a burst from the first frame after it")
        // (c) Talk at -26 dBFS over -60 dBFS noise through the first second and a half, then a burst from frame 150.
        var c = Noise.PINK.of(-60.0, 8.0, 5)
        for (n in 0 until 6) c = c.mix(Noise.PINK.of(-26.0, 0.15, 10L + n), samples(0.05 + 0.25 * n))
        assertEquals(listOf(151), gate().decide(c.mix(Noise.PINK.of(-26.0, 0.3, 30), 150 * FRAME_SAMPLES)).opens())
        // (d) A reset closes an open gate, drawing the next tail as any close does, and starts the warm-up over: a burst in
        // it opens nothing, a later one opens.
        val d = Counted()
        assertEquals(1, d.draws, "drawn at construction")
        d.gate.decide(Noise.PINK.of(-60.0, 2.0, 6) + Noise.PINK.of(-40.0, 0.1, 7))
        assertTrue(d.gate.open)
        assertEquals(1, d.draws, "an open draws nothing")
        d.gate.reset()
        assertFalse(d.gate.open)
        assertEquals(2, d.draws)
        val again = d.gate.decide(Noise.PINK.of(-40.0, 0.4, 8) + Noise.PINK.of(-60.0, 1.6, 9) + Noise.PINK.of(-40.0, 0.1, 10))
        assertEquals(listOf(101), again.opens(), "the warm-up's live frames 0 to 19 are loud, frame 100 starts a burst")
    }

    @Test
    fun `the hold is 800 ms plus the burst's tail, restarted by a loud frame`() {
        // A burst 20 dB over -60 dBFS pink noise in frames 150 to 179.
        val one = Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES)
        for ((u, hold) in listOf(0.0 to 40, 0.5 to 52, longest to 100)) {
            val open = gate(u).decide(one)
            assertEquals(listOf(151), open.opens())
            assertEquals(listOf(179 + hold + 1), open.closes(), "u = $u: open for exactly $hold frames after the last loud one")
        }
        // A one-frame burst at frame 210, inside the hold, restarts it. The tail is drawn at construction and at the
        // close: once a burst, and never at an open.
        val counted = Counted()
        val two = counted.gate.decide(one.put(Noise.PINK.of(-40.0, 0.02, 3), 210 * FRAME_SAMPLES))
        assertEquals(listOf(151), two.opens())
        assertEquals(listOf(210 + 40 + 1), two.closes())
        assertEquals(2, counted.draws)
    }

    @Test
    fun `a busy frame moves no floor, earns no warm-up credit and decides nothing`() {
        // Playback under the echo canceller: 2 s of -90 dBFS from frame 150. A floor that followed it down to the clamp
        // would open when the room's -50 dBFS noise returns, 22 dB over it, as it does when nothing marks it busy.
        val suppressed = Noise.PINK.of(-50.0, 3.0, 1) + Noise.PINK.of(-90.0, 2.0, 2) + Noise.PINK.of(-50.0, 3.0, 3)
        assertEquals(1, gate().decide(suppressed).opens().size, "not busy")
        assertEquals(emptyList(), gate().decide(suppressed) { it in 150 until 250 }.opens(), "busy")
        // A step 20 dB up whose first frame is busy opens on its third, two loud frames after the busy one.
        val step = Noise.PINK.of(-60.0, 4.0, 20).put(Noise.PINK.of(-40.0, 0.1, 21), 150 * FRAME_SAMPLES)
        assertEquals(listOf(151), gate().decide(step).opens())
        assertEquals(listOf(152), gate().decide(step) { it == 150 }.opens())

        // 50 busy frames, then the warm-up's 50 live ones: a burst from its last opens nothing, one from the frame after
        // opens on its second frame.
        fun from(frame: Int) =
            gate()
                .decide(Noise.PINK.of(-60.0, 4.0, 22).put(Noise.PINK.of(-40.0, 0.1, 23), frame * FRAME_SAMPLES)) {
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
        assertEquals(listOf(179 + 40 + 1), gate().decide(one, busy).closes())
        assertEquals(listOf(210 + 40 + 1), gate().decide(one.put(Noise.PINK.of(-40.0, 0.02, 3), 210 * FRAME_SAMPLES), busy).closes())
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

    @Test
    fun `a noise step that opened is let go through recurring playback`() {
        // A +15 dB step at 4 s, with the longest hold: a busy frame leaves the loud run as it is, so the floor climbs
        // under the step between busy frames, as it does with none.
        val quiet = Noise.PINK.of(-70.0, 4.0, 3)
        val step = quiet + Noise.PINK.of(-55.0, 30.0, 4)
        val at = quiet.size / FRAME_SAMPLES

        fun letGo(busy: (Int) -> Boolean): Double {
            val d = gate(longest).decide(step, busy)
            assertEquals(1, d.opens().size)
            return (d.closes().single() * FRAME_SAMPLES - quiet.size).toDouble() / SAMPLE_RATE_HZ
        }
        val each = letGo { it > at + 1 && (it - at) % 25 == 0 }
        assertTrue(each <= 6, "a busy frame every 0.5 s: let go $each s after the step")
        val traffic = letGo { it >= at + 25 && (it - at - 25) % 140 < 100 }
        assertTrue(traffic <= 15, "the net's 2 s bursts 0.8 s apart: let go $traffic s after the step")
    }

    /**
     * Ten frames of ±1 LSB dither let the floor fall 10 dB, short of the 12 that open when pink noise returns. A
     * drone's or a whine's frames spread wider: there 8 frames open now and then (FLOOR_DOWN_DB), so 6 are tested.
     */
    @Test
    fun `a near-silent dropout of 10 frames opens nothing, 6 in a drone or a whine`() {
        for ((noise, n) in listOf(Noise.PINK to 10, Noise.DRONE to 6, Noise.NARROW to 6)) {
            val r = Random(10)
            val dither = DoubleArray(n * FRAME_SAMPLES) { r.nextInt(3) - 1.0 }
            val x = noise.of(-40.0, 5.0, 1) + dither + noise.of(-40.0, 5.0, 2)
            assertEquals(emptyList(), gate().decide(x).opens(), "$n frames in $noise noise")
        }
    }

    @Test
    fun `the tail is exponential with a 250 ms half-life, capped at 2 s`() {
        assertEquals(listOf(40, 52, 65, 100, 100), listOf(0.0, 0.5, 0.75, longest, 0.9999).map(::holdFrames))
        // P(tail >= k frames) = 2^(-k/12.5) up to the cap: 0.514 for 12 frames, 0.250 for 25, and 0.0359 for all 60.
        val r = Random(42)
        val tails = IntArray(100_000) { holdFrames(r.nextDouble()) - 40 }
        assertEquals(0.514, tails.count { it >= 12 } / 1e5, 0.01)
        assertEquals(0.250, tails.count { it >= 25 } / 1e5, 0.01)
        assertEquals(0.0359, tails.count { it == 60 } / 1e5, 0.003)
        assertEquals(60, tails.max())
        // The default source: 50 bursts through one gate, 10 frames each 20 dB over the noise, 120 frames apart.
        val x = Noise.PINK.of(-60.0, 122.0, 11)
        for (n in 0 until 50) for (i in (100 + 120 * n) * FRAME_SAMPLES until (110 + 120 * n) * FRAME_SAMPLES) x[i] *= 10
        val holds = VoxGate(VOX_WARM_FRAMES).decide(x).closes().mapIndexed { n, closed -> closed - (110 + 120 * n) }
        assertEquals(50, holds.size)
        assertTrue(holds.all { it in 40..100 } && holds.toSet().size > 1, "holds after each burst's last loud frame: $holds")
    }
}
