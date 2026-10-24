// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.timings
import org.junit.Rule
import org.junit.rules.TestRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * VOX's detector: the gate on each new input's frames, its state answered, its decisions counted per run and its levels
 * logged, numbers only.
 */
class VoxDetectorTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    /** The armed runs' summaries logged so far. */
    private fun runs() = Log.lines.filter { "armed run" in it }

    @Test
    fun `every line is numbers only, and an armed run's summary comes once`() {
        var t = 0L
        val detector = VoxDetector(now = { t }, whose = { 0 })
        detector.summary() // no run yet: no line
        Timing.on = true
        t = 1_000L
        detector.onFrame(ShortArray(FRAME_SAMPLES), 1)
        t = 21_001_000L
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 1)
        detector.summary()
        detector.summary()
        // On the shortest hold: the gate warms on -60 dBFS pink noise, a burst 20 dB over it in frames 150 to 179 opens it
        // after frame 151, and it closes after frame 220, 69 frames on.
        val burst = VoxDetector(VoxGate(VOX_WARM_FRAMES) { 0.0 }, now = { t }, whose = { 0 })
        for (frame in frames(Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES))) {
            t += 20_000_000L
            burst.onFrame(frame, 1)
        }
        burst.summary()
        burst.summary()
        val sent =
            "0 opens on air for 0 s, 0 frames sent while ours played, 0 while other apps' played, " +
                "0 incoming voice samples drained unheard"
        assertEquals(
            listOf(
                "VOX armed run: 2 frames, 1 all zero, $sent, 0 onsets suppressed, 0 refused busy, 0 refused locked on USB",
                "TIMING vox.run frames=2 zero=1 gap=21000000 opens=0 open=0",
                "TIMING vox.busy frames=0",
                "VOX gate opened: level -39.9 dBFS, threshold -48.3 dBFS",
                "VOX gate closed after 1.4 s",
                "VOX armed run: 500 frames, 0 all zero, $sent, 0 onsets suppressed, 0 refused busy, 0 refused locked on USB",
                "TIMING vox.run frames=500 zero=0 gap=20000000 opens=1 open=69",
                "TIMING vox.busy frames=0",
            ),
            Log.lines.filter { "VOX levels" !in it }.map { it.substringAfter(": ").substringBefore(" t=") },
        )
        val db = """-?\d+\.\d dBFS"""
        val release =
            Regex(
                """^I/ODVoice: VOX armed run: \d+ frames, \d+ all zero, \d+ opens on air for \d+ s, """ +
                    """\d+ frames sent while ours played, \d+ while other apps' played, \d+ incoming voice samples drained unheard, """ +
                    """\d+ onsets suppressed, \d+ refused busy, \d+ refused locked on USB$""",
            )
        val gate = Regex("""^I/ODVoice: VOX gate (opened: level $db, threshold $db|closed after \d+\.\d s)$""")
        val levels = Regex("""^D/ODVoice: VOX levels: max $db, min $db, floor $db, threshold $db, \d+ loud frames$""")
        val timing = Regex("""^D/ODVoice: TIMING vox\.(run( (frames|zero|gap|opens|open)=\d+)+|busy frames=\d+) t=\d+$""")
        for (line in Log.lines) assertTrue(listOf(release, gate, levels, timing).any { it.matches(line) }, "not numbers only: $line")
        assertEquals(10, Log.lines.count { levels.matches(it) }, "a line a second of the 500 frames")
    }

    @Test
    fun `each open logs its frame's level and the threshold, each close its time open, and DEBUG each second's levels`() {
        // A 1 kHz sine at -50 dBFS, 20 dB louder in frames 100 to 124, so every frame of a part reads the same: the gate
        // opens after frame 101 on the shortest hold, and closes after frame 165, 64 frames on.
        val x = frames(sine(1000.0, -50.0, 2.0) + sine(1000.0, -30.0, 0.5) + sine(1000.0, -50.0, 1.5))
        val gate = listOf("I/ODVoice: VOX gate opened: level -30.0 dBFS, threshold -38.0 dBFS", "I/ODVoice: VOX gate closed after 1.3 s")
        for (levels in listOf(true, false)) {
            Log.lines.clear()
            val detector = VoxDetector(VoxGate(VOX_WARM_FRAMES) { 0.0 }, levels = levels, whose = { 0 })
            for (frame in x) detector.onFrame(frame, 1)
            val second = { max: String, loud: Int ->
                "D/ODVoice: VOX levels: max $max dBFS, min -50.0 dBFS, floor -50.0 dBFS, threshold -38.0 dBFS, $loud loud frames"
            }
            val lines =
                if (levels) {
                    // The first second's first frame is loud against the warm-up's -72 dBFS floor, which then takes its level.
                    listOf(second("-50.0", 1), second("-50.0", 0), gate[0], second("-30.0", 25), gate[1], second("-50.0", 0))
                } else {
                    gate
                }
            assertEquals(lines, Log.lines, "levels=$levels")
        }
    }

    @Test
    fun `the summary counts VOX's opens on air and their time, frames sent over audio, held back onsets and refusals`() {
        Timing.on = false // the release line alone
        val frameNs = 20_000_000L
        var t = 0L
        var whose = { _: Int -> 0 }
        val detector = VoxDetector(VoxGate(VOX_WARM_FRAMES) { 0.0 }, now = { t }) { whose((it / frameNs).toInt()) }
        // Over -60 dBFS pink noise: a burst 20 dB up in frames 150 to 179, which the gate holds open to frame 220, then
        // a second in frames 300 to 309 while another app plays, and a third from frame 400, which Vox refuses.
        val x =
            Noise.PINK
                .of(-60.0, 10.0, 1)
                .put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES)
                .put(Noise.PINK.of(-40.0, 0.2, 3), 300 * FRAME_SAMPLES)
                .put(Noise.PINK.of(-40.0, 0.6, 4), 400 * FRAME_SAMPLES)
        // Our voice plays in the first burst and in the refused one, another app in the first one's hold and over the second.
        whose = { i ->
            when (i) {
                in 160 until 170, in 410 until 420 -> BUSY_OURS
                in 200 until 205, in 290 until 320 -> BUSY_OTHERS
                else -> 0
            }
        }
        for ((i, frame) in frames(x).withIndex()) {
            t = i * frameNs
            val open = detector.onFrame(frame, 1)
            if (i == 151) assertTrue(open, "the first burst's open, which Vox takes: on air")
            if (i == 151) detector.onAir(true)
            if (i == 220) assertFalse(open, "the gate's close ends the burst")
            if (i == 220) detector.onAir(false)
            if (i == 401) detector.refusedBusy() // the third burst's open: never on air
        }
        detector.summary()
        assertEquals(
            listOf(
                "I/ODVoice: VOX armed run: 500 frames, 0 all zero, 1 opens on air for 1 s, 10 frames sent while ours played, " +
                    "5 while other apps' played, 0 incoming voice samples drained unheard, 1 onsets suppressed, 1 refused busy, " +
                    "0 refused locked on USB",
            ),
            runs(),
            "1.38 s on air; no frame of the refused open counts as sent",
        )
    }

    @Test
    fun `a burst still on air at the run's end counts its time so far there, and the rest with the next run`() {
        Timing.on = false
        var t = 0L
        val detector = VoxDetector(now = { t }, whose = { 0 })
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 1)
        detector.onAir(true)
        t = 2_600_000_000L
        detector.summary()
        t = 2_900_000_000L
        detector.onAir(false)
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 2)
        detector.summary()
        val rest =
            "0 frames sent while ours played, 0 while other apps' played, 0 incoming voice samples drained unheard, " +
                "0 onsets suppressed, 0 refused busy, 0 refused locked on USB"
        assertEquals(
            listOf(
                "I/ODVoice: VOX armed run: 1 frames, 0 all zero, 1 opens on air for 3 s, $rest",
                "I/ODVoice: VOX armed run: 1 frames, 0 all zero, 0 opens on air for 0 s, $rest",
            ),
            Log.lines,
        )
    }

    @Test
    fun `each new hold restarts the warm-up, and an older one is dropped`() {
        Timing.on = false // the release line alone
        val gate = VoxGate(VOX_WARM_FRAMES) { 0.0 }
        val detector = VoxDetector(gate, whose = { 0 })
        // Hold 1: the warm-up's second over -60 dBFS pink noise, a second more, then a burst 20 dB over it opens the gate.
        val one = frames(Noise.PINK.of(-60.0, 2.0, 1) + Noise.PINK.of(-40.0, 0.1, 2)).map { detector.onFrame(it, 1) }
        assertEquals(listOf(101), one.toBooleanArray().opens(), "each answer is the gate's state after the frame")
        assertTrue(gate.open)
        // Hold 2, a new input: a burst in its live frames 10 to 29 falls in the warm-up, and one from frame 100 opens.
        val two =
            frames(
                Noise.PINK
                    .of(-60.0, 2.4, 3)
                    .put(Noise.PINK.of(-40.0, 0.4, 4), 10 * FRAME_SAMPLES)
                    .put(Noise.PINK.of(-40.0, 0.1, 5), 100 * FRAME_SAMPLES),
            )
        val open =
            BooleanArray(two.size) {
                detector.onFrame(two[it], 2).also { answer -> assertEquals(gate.open, answer) }
            }
        assertFalse(open[0], "the new hold's first frame closes the gate")
        assertEquals(listOf(101), open.opens(), "nothing opens before the warm-up's 50 live frames are over")
        // A stopped run's late read under hold 1, after hold 2's frames, reaches neither the gate nor a count, and answers
        // closed: all zero, it would reach both.
        assertFalse(detector.onFrame(ShortArray(FRAME_SAMPLES), 1))
        assertTrue(gate.open)
        detector.summary()
        assertEquals(
            listOf(
                "I/ODVoice: VOX armed run: 225 frames, 0 all zero, 0 opens on air for 0 s, 0 frames sent while ours played, " +
                    "0 while other apps' played, 0 incoming voice samples drained unheard, 0 onsets suppressed, 0 refused busy, " +
                    "0 refused locked on USB",
            ),
            runs(),
        )
        assertEquals(
            listOf(
                "opened: level -39.9 dBFS, threshold -48.8 dBFS",
                "closed after 0.1 s",
                "opened: level -39.0 dBFS, threshold -47.9 dBFS",
            ),
            Log.lines.filter { "VOX gate" in it }.map { it.substringAfter("VOX gate ") },
            "hold 2's reset closed hold 1's gate, 4 frames after its open",
        )
    }

    @Test
    fun `the summary counts the opens Vox refused as locked on a USB headset, each run its own`() {
        Timing.on = false // the release line alone
        val detector = VoxDetector(whose = { 0 })
        detector.onFrame(ShortArray(FRAME_SAMPLES), 1)
        detector.refusedLockedUsb()
        detector.refusedLockedUsb()
        detector.summary()
        detector.onFrame(ShortArray(FRAME_SAMPLES), 2)
        detector.summary()
        val run =
            "VOX armed run: 1 frames, 1 all zero, 0 opens on air for 0 s, 0 frames sent while ours played, " +
                "0 while other apps' played, 0 incoming voice samples drained unheard, 0 onsets suppressed, 0 refused busy"
        assertEquals(
            listOf(
                "I/ODVoice: $run, 2 refused locked on USB",
                "I/ODVoice: $run, 0 refused locked on USB",
            ),
            Log.lines,
        )
    }

    @Test
    fun `the summary counts the incoming voice drained unheard while VOX's burst was on air, and no other`() {
        Timing.on = false // the release line alone
        val detector = VoxDetector(now = { 0L }, whose = { 0 })
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 1)
        detector.drained(480) // a pull's 10 ms in a press's burst: not VOX's
        detector.onAir(true)
        detector.drained(480)
        detector.drained(240)
        detector.onAir(false)
        detector.drained(480)
        detector.summary()
        assertEquals(
            listOf(
                "I/ODVoice: VOX armed run: 1 frames, 0 all zero, 1 opens on air for 0 s, 0 frames sent while ours played, " +
                    "0 while other apps' played, 720 incoming voice samples drained unheard, 0 onsets suppressed, " +
                    "0 refused busy, 0 refused locked on USB",
            ),
            Log.lines,
        )
    }

    @Test
    fun `each frame is judged busy once, at its own time, and a busy onset opens nothing`() {
        Timing.on = true
        var t = 0L
        val frameNs = 20_000_000L
        val judged = mutableListOf<Long>()
        val detector =
            VoxDetector(VoxGate(VOX_WARM_FRAMES) { 0.0 }, now = { t }) { at ->
                judged += at
                if (at / frameNs in 140L until 190L) BUSY_OURS else 0 // audio plays over the burst
            }
        // The burst of the first test, 20 dB over -60 dBFS pink noise in frames 150 to 179.
        val x = frames(Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-40.0, 0.6, 2), 150 * FRAME_SAMPLES))
        val answers =
            x.mapIndexed { i, frame ->
                t = i * frameNs
                detector.onFrame(frame, 1)
            }
        assertEquals(List(x.size) { it * frameNs }, judged, "once a frame, at its own time")
        assertEquals(emptyList(), answers.toBooleanArray().opens())
        detector.summary()
        assertEquals(listOf("vox.run frames=500 zero=0 gap=20000000 opens=0 open=0", "vox.busy frames=50"), timings())
        assertTrue(
            runs().single().endsWith(" 1 onsets suppressed, 0 refused busy, 0 refused locked on USB"),
            "the onset playback held back",
        )
    }

    @Test
    fun `the warm-up is transmit's cold-SCO path`() =
        assertEquals(50, VOX_WARM_FRAMES, "300 ms of live audio to prime a cold SCO input, then 700 ms while the uplink modem underruns")
}
