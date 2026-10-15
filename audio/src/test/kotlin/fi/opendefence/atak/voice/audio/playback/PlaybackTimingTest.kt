// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioDeviceInfo
import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import fi.opendefence.atak.voice.audio.timings
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Playback's timing lines (VOICE-ROADMAP M2, VOICE-LATENCY-PLAN M4): each packet's arrival and decode, a speaker's
 * start with whether the track was open already and the link's cushion, a dry run mid-burst, a trim, and a track over
 * SCO's silent pad, which tells where its voice starts. They change nothing that is played.
 */
class PlaybackTimingTest {
    @BeforeTest
    fun clearLog() = Log.lines.clear()

    private val initial = Timing.on // JUnit makes an instance per test: each leaves the value it found

    @AfterTest
    fun restore() {
        Timing.on = initial
    }

    private val decoder =
        object : OpusDecoder {
            override fun decode(opus: ByteArray) = ShortArray(FRAME_SAMPLES) { opus[0].toShort() }

            override fun drain() = ShortArray(0)

            override fun close() = Unit
        }

    /**
     * Two speakers and a terminator; then, on a track already open, a speaker's next burst, which runs dry and comes
     * back: the mix the writer pulled, 10 ms at a time.
     */
    private fun play(timing: Boolean): List<List<Short>> {
        Timing.on = timing
        val scheduler = ManualScheduler()
        val pulled = mutableListOf<List<Short>>()
        val out = ShortArray(PULL_SAMPLES)
        var open = false
        val playback = AudioPlayback({ decoder }, { scheduler.now }, scheduler.delayed(), { open }, {})

        fun pullFor(ms: Long) =
            repeat((ms / 10).toInt()) {
                scheduler.advance(10)
                playback.pull(out)
                pulled += out.toList()
            }
        playback.play(5, byteArrayOf(1), false)
        playback.play(5, byteArrayOf(2), false)
        playback.play(6, byteArrayOf(3), false)
        playback.play(5, byteArrayOf(), true) // speaker 5's burst ends: running dry next is no dry run
        pullFor(100)
        open = true
        playback.play(5, byteArrayOf(4), false)
        pullFor(100) // no terminator: it ran dry mid-burst
        playback.play(5, byteArrayOf(5), false)
        pullFor(100)
        return pulled
    }

    @Test
    fun `playback logs each arrival and decode, a speaker's start and a dry run mid-burst, never the speaker`() {
        play(timing = true)
        val lines = timings().map { it.replace(Regex(" dur=\\d+"), "") }
        assertEquals(
            listOf(
                "rx.play last=0", // speaker 5
                "rx.play last=0", // speaker 5
                "rx.play last=0", // speaker 6
                "rx.play last=1", // speaker 5's terminator: nothing to decode
                "rx.dec",
                "rx.dec",
                "rx.dec",
                "rx.mix warm=0 cushion=$CUSHION_START_MS", // speaker 5, after the cushion's time
                "rx.mix warm=0 cushion=$CUSHION_START_MS", // speaker 6, in the same pull
                "rx.play last=0",
                "rx.dec",
                "rx.mix warm=1 cushion=${CUSHION_START_MS - CUSHION_DOWN_MS}", // speaker 5's next burst, on the open track
                "rx.play last=0",
                "rx.dec",
                "rx.dry", // its burst's audio came after it had run dry: it plays on, with no new start
            ),
            lines,
        )
        assertTrue(timings().filter { it.startsWith("rx.dec ") }.all { Regex("rx.dec dur=\\d+").matches(it) })
    }

    @Test
    fun `a burst's start is warm while the sink's track plays, in the window too`() {
        Timing.on = true
        val rig = PlaybackRig()
        rig.burst(3)
        rig.run(200) // focus and a new track
        rig.burst(3)
        rig.run(200) // a reply within the idle time
        rig.run(TRACK_IDLE_MS + 200)
        rig.burst(3)
        rig.run(200) // a reply in the window
        assertEquals(1, rig.track.opens)
        rig.run(SCO_COOLDOWN_MS + TRACK_IDLE_MS)
        rig.burst(3)
        rig.run(200) // after the window: a new track again
        assertEquals(
            listOf(0, 1, 1, 0).mapIndexed { i, warm -> "rx.mix warm=$warm cushion=${CUSHION_START_MS - i * CUSHION_DOWN_MS}" },
            timings().filter { it.startsWith("rx.mix") },
        )
    }

    @Test
    fun `a trim logs the ms it dropped`() {
        Timing.on = true
        val scheduler = ManualScheduler()
        val playback = AudioPlayback({ decoder }, { scheduler.now }, scheduler.delayed(), { true }, {})
        repeat(3) { playback.play(1, byteArrayOf(1), false) }
        scheduler.runUntilIdle()
        playback.pull(ShortArray(PULL_SAMPLES)) // it plays, 50 ms left
        repeat(9) { playback.play(1, byteArrayOf(1), false) } // 50 + 160 ms: past 60 + 140 at the 8th
        scheduler.runUntilIdle()
        assertEquals(listOf("rx.trim ms=150"), timings().filter { it.startsWith("rx.trim") }, "210 ms down to 60")
    }

    @Test
    fun `the timing lines change nothing that is played`() {
        val timed = play(timing = true)
        assertTrue(timed.any { pull -> pull.any { it != 0.toShort() } })
        assertEquals(play(timing = false), timed)
    }

    @Test
    fun `with timing off, playback logs no timing line`() {
        play(timing = false)
        sco(timing = false)
        assertEquals(emptyList(), timings())
    }

    @Test
    fun `a track over SCO logs its pad as it opens, so its voice starts at position n, and one without SCO none`() {
        assertEquals(
            listOf("rx.pad n=${PREROLL_SAMPLES - FRAME_SAMPLES}", "rx.pad n=${PREROLL_SAMPLES - FRAME_SAMPLES}"),
            sco(timing = true),
        )
    }

    // A burst on the speaker, one over an HFP-only headset, then a reply on the warm link: the pad lines.
    private fun sco(timing: Boolean): List<String> {
        Timing.on = timing
        val rig = PlaybackRig()
        rig.burst(3)
        rig.run(TRACK_IDLE_MS + 200)
        rig.hfpOnly = true
        rig.sink.onRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) // the headset connects: the warm track goes
        rig.burst(3)
        rig.run(TRACK_IDLE_MS + 200) // played, and the track closed: SCO_HOT
        assertEquals(TrackSink.State.SCO_HOT, rig.sink.state)
        rig.burst(1)
        rig.run(100)
        assertEquals(3, rig.track.opens)
        return timings().filter { it.startsWith("rx.pad") }
    }
}
