// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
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
        val detector = VoxDetector(now = { t })
        detector.summary() // no run yet: no line
        Timing.on = true
        t = 1_000L
        detector.onFrame(ShortArray(FRAME_SAMPLES), 1)
        t = 21_001_000L
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 1)
        detector.summary()
        detector.summary()
        // The gate warms on -60 dBFS pink noise, a burst 8 dB over the start threshold in frames 150 to 179 opens it
        // after frame 151, and it closes after frame 193, 42 frames on.
        val burst = VoxDetector(now = { t })
        for (frame in frames(Noise.PINK.of(-60.0, 10.0, 1).put(Noise.PINK.of(-32.0, 0.6, 2), 150 * FRAME_SAMPLES))) {
            t += 20_000_000L
            burst.onFrame(frame, 1)
        }
        burst.summary()
        burst.summary()
        val sent = "0 opens on air for 0 s, 0 incoming voice samples drained unheard, 0 refused locked on USB"
        assertEquals(
            listOf(
                "VOX armed run: 2 frames, 1 all zero, $sent",
                "TIMING vox.run frames=2 zero=1 gap=21000000 opens=0 open=0",
                "VOX gate opened: level -31.9 dBFS, threshold -40.0 dBFS",
                "VOX gate closed after 0.8 s",
                "VOX armed run: 500 frames, 0 all zero, $sent",
                "TIMING vox.run frames=500 zero=0 gap=20000000 opens=1 open=42",
            ),
            Log.lines.filter { "VOX levels" !in it }.map { it.substringAfter(": ").substringBefore(" t=") },
        )
        val db = """-?\d+\.\d dBFS"""
        val release =
            Regex(
                """^I/ODVoice: VOX armed run: \d+ frames, \d+ all zero, \d+ opens on air for \d+ s, """ +
                    """\d+ incoming voice samples drained unheard, \d+ refused locked on USB$""",
            )
        val gate = Regex("""^I/ODVoice: VOX gate (opened: level $db, threshold $db|closed after \d+\.\d s)$""")
        val levels = Regex("""^D/ODVoice: VOX levels: max $db, min $db, start $db, continue $db, \d+ loud frames$""")
        val timing = Regex("""^D/ODVoice: TIMING vox\.run( (frames|zero|gap|opens|open)=\d+)+ t=\d+$""")
        for (line in Log.lines) assertTrue(listOf(release, gate, levels, timing).any { it.matches(line) }, "not numbers only: $line")
        assertEquals(10, Log.lines.count { levels.matches(it) }, "a line a second of the 500 frames")
    }

    @Test
    fun `each open logs its frame's level and the threshold, each close its time open, and DEBUG each second's levels`() {
        // A 1 kHz sine at -60 dBFS, 30 dB louder in frames 100 to 124, so every frame of a part reads the same: the gate
        // opens after frame 101, and closes after frame 138, 37 frames on.
        val x = frames(sine(1000.0, -60.0, 2.0) + sine(1000.0, -30.0, 0.5) + sine(1000.0, -60.0, 1.5))
        val gate = listOf("I/ODVoice: VOX gate opened: level -30.0 dBFS, threshold -40.0 dBFS", "I/ODVoice: VOX gate closed after 0.7 s")
        for (levels in listOf(true, false)) {
            Log.lines.clear()
            val detector = VoxDetector(levels = levels)
            for (frame in x) detector.onFrame(frame, 1)
            val second = { max: String, loud: Int ->
                "D/ODVoice: VOX levels: max $max dBFS, min -60.0 dBFS, start -40.0 dBFS, continue -45.6 dBFS, $loud loud frames"
            }
            val lines =
                if (levels) {
                    listOf(second("-60.0", 0), second("-60.0", 0), gate[0], gate[1], second("-30.0", 25), second("-60.0", 0))
                } else {
                    gate
                }
            assertEquals(lines, Log.lines, "levels=$levels")
        }
    }

    @Test
    fun `a new sensitivity decides the next frame, and each change logs one line`() {
        // A 1 kHz sine at -46 dBFS, the same in every frame: under the default thresholds, -40 and -45.6 dBFS, and over
        // the most sensitive ones, -47 and -51.9. At 100 from frame 100, that frame is loud and the next one opens the
        // gate; back at the default from frame 150, none is, and the gate closes 13 frames on.
        val detector = VoxDetector(levels = false)
        val open =
            frames(sine(1000.0, -46.0, 4.0))
                .mapIndexed { i, frame ->
                    if (i == 100) detector.sensitivity(VOX_SENSITIVITY_MAX)
                    if (i == 150) repeat(2) { detector.sensitivity(VOX_SENSITIVITY_DEFAULT) }
                    detector.onFrame(frame, 1)
                }.toBooleanArray()
        assertEquals(listOf(101), open.opens())
        assertEquals(listOf(150 + 13), open.closes())
        assertEquals(
            listOf(
                "I/ODVoice: VOX sensitivity 100: start -47.0 dBFS, continue -51.9 dBFS",
                "I/ODVoice: VOX gate opened: level -46.0 dBFS, threshold -47.0 dBFS",
                "I/ODVoice: VOX sensitivity 50: start -40.0 dBFS, continue -45.6 dBFS",
                "I/ODVoice: VOX gate closed after 1.2 s",
            ),
            Log.lines,
            "the same position again changes nothing",
        )
    }

    @Test
    fun `the summary counts VOX's opens on air and their time there`() {
        Timing.on = false // the release line alone
        val frameNs = 20_000_000L
        var t = 0L
        val detector = VoxDetector(now = { t })
        // Over -60 dBFS pink noise: a burst 8 dB over the start threshold in frames 150 to 179, which the gate holds
        // open to frame 192, and a second from frame 400, which Vox refuses.
        val x =
            Noise.PINK
                .of(-60.0, 10.0, 1)
                .put(Noise.PINK.of(-32.0, 0.6, 2), 150 * FRAME_SAMPLES)
                .put(Noise.PINK.of(-32.0, 0.6, 4), 400 * FRAME_SAMPLES)
        for ((i, frame) in frames(x).withIndex()) {
            t = i * frameNs
            val open = detector.onFrame(frame, 1)
            if (i == 151) assertTrue(open, "the first burst's open, which Vox takes: on air")
            if (i == 151) detector.onAir(true)
            if (i == 193) assertFalse(open, "the gate's close ends the burst")
            if (i == 193) detector.onAir(false)
        }
        detector.summary()
        assertEquals(
            listOf(
                "I/ODVoice: VOX armed run: 500 frames, 0 all zero, 1 opens on air for 1 s, " +
                    "0 incoming voice samples drained unheard, 0 refused locked on USB",
            ),
            runs(),
            "0.84 s on air; the refused open never went on air",
        )
    }

    @Test
    fun `a burst still on air at the run's end counts its time so far there, and the rest with the next run`() {
        Timing.on = false
        var t = 0L
        val detector = VoxDetector(now = { t })
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 1)
        detector.onAir(true)
        t = 2_600_000_000L
        detector.summary()
        t = 2_900_000_000L
        detector.onAir(false)
        detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 }, 2)
        detector.summary()
        val rest = "0 incoming voice samples drained unheard, 0 refused locked on USB"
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
        val gate = VoxGate(VOX_WARM_FRAMES)
        val detector = VoxDetector(gate)
        // Hold 1: the warm-up's second over -60 dBFS pink noise, a second more, then a burst 8 dB over the start
        // threshold opens the gate.
        val one = frames(Noise.PINK.of(-60.0, 2.0, 1) + Noise.PINK.of(-32.0, 0.1, 2)).map { detector.onFrame(it, 1) }
        assertEquals(listOf(101), one.toBooleanArray().opens(), "each answer is the gate's state after the frame")
        assertTrue(gate.open)
        // Hold 2, a new input: a burst in its live frames 10 to 29 falls in the warm-up, and one from frame 100 opens.
        val two =
            frames(
                Noise.PINK
                    .of(-60.0, 2.4, 3)
                    .put(Noise.PINK.of(-32.0, 0.4, 4), 10 * FRAME_SAMPLES)
                    .put(Noise.PINK.of(-32.0, 0.4, 5), 100 * FRAME_SAMPLES),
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
                "I/ODVoice: VOX armed run: 225 frames, 0 all zero, 0 opens on air for 0 s, 0 incoming voice samples drained " +
                    "unheard, 0 refused locked on USB",
            ),
            runs(),
        )
        assertEquals(
            listOf(
                "opened: level -31.9 dBFS, threshold -40.0 dBFS",
                "closed after 0.1 s",
                "opened: level -31.0 dBFS, threshold -40.0 dBFS",
            ),
            Log.lines.filter { "VOX gate" in it }.map { it.substringAfter("VOX gate ") },
            "hold 2's reset closed hold 1's gate, 4 frames after its open",
        )
    }

    @Test
    fun `the summary counts the opens Vox refused as locked on a USB headset, each run its own`() {
        Timing.on = false // the release line alone
        val detector = VoxDetector()
        detector.onFrame(ShortArray(FRAME_SAMPLES), 1)
        detector.refusedLockedUsb()
        detector.refusedLockedUsb()
        detector.summary()
        detector.onFrame(ShortArray(FRAME_SAMPLES), 2)
        detector.summary()
        val run = "VOX armed run: 1 frames, 1 all zero, 0 opens on air for 0 s, 0 incoming voice samples drained unheard"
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
        val detector = VoxDetector(now = { 0L })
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
                "I/ODVoice: VOX armed run: 1 frames, 0 all zero, 1 opens on air for 0 s, 720 incoming voice samples drained " +
                    "unheard, 0 refused locked on USB",
            ),
            Log.lines,
        )
    }

    @Test
    fun `only a changed sensitivity reports a change, for its AUDIT line`() {
        val detector = VoxDetector(levels = false)
        assertFalse(detector.sensitivity(VOX_SENSITIVITY_DEFAULT), "the default it starts with")
        assertTrue(detector.sensitivity(VOX_SENSITIVITY_MAX))
        assertFalse(detector.sensitivity(VOX_SENSITIVITY_MAX), "a replay")
    }

    @Test
    fun `the warm-up is transmit's cold-SCO path`() =
        assertEquals(50, VOX_WARM_FRAMES, "300 ms of live audio to prime a cold SCO input, then 700 ms while the uplink modem underruns")
}
