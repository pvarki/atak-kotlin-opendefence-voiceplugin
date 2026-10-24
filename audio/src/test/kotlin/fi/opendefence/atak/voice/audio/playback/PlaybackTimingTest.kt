// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioDeviceInfo
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.focus.WARM_WINDOW_MS
import fi.opendefence.atak.voice.audio.timings
import org.junit.Rule
import org.junit.rules.TestRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Playback's timing lines (VOICE-ROADMAP M2, VOICE-LATENCY-PLAN M4): each packet's arrival and decode, a speaker's
 * start with whether the track was open already and the link's cushion, each burst that played out with what was
 * concealed, late, dropped and cut, and a track over SCO's silent pad, which tells where its voice starts. They change
 * nothing that is played.
 */
class PlaybackTimingTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    private val decoder =
        object : OpusDecoder {
            override fun decode(opus: ByteArray) = ShortArray(FRAME_SAMPLES) { if (opus.size == 1) 0 else (opus[1] * 1000).toShort() }

            override fun drain() = ShortArray(0)

            override fun close() = Unit
        }

    /**
     * Two speakers and a terminator; then, on a track already open, a speaker's next burst, which runs short, is
     * concealed, and ends with a packet too late to play: the mix the writer pulled, 10 ms at a time.
     */
    private fun play(timing: Boolean): List<List<Short>> {
        Timing.on = timing
        val scheduler = ManualScheduler()
        val pulled = mutableListOf<List<Short>>()
        val out = ShortArray(PULL_SAMPLES)
        var open = false
        val playback =
            AudioPlayback({ decoder }, { scheduler.now }, scheduler.delayed(), { open }, {}, halfDuplex = { false }, drained = {})

        fun pullFor(ms: Long) =
            repeat((ms / 10).toInt()) {
                scheduler.advance(10)
                playback.pull(out)
                pulled += out.toList()
            }
        playback.play(5, voice(1), false)
        playback.play(5, voice(2), false)
        playback.play(6, voice(3), false)
        playback.play(5, byteArrayOf(), true) // speaker 5's burst ends
        pullFor(100)
        open = true
        playback.play(5, voice(4), false)
        pullFor(100) // no terminator: it runs short mid-burst, and is concealed
        playback.play(5, voice(5), true)
        pullFor(100)
        return pulled
    }

    @Test
    fun `playback logs each arrival and decode, a speaker's start and each burst that played out, never the speaker`() {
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
                "rx.burst conceal=0 late=0 plc=0 quiet=0 cut=0", // speaker 5's
                "rx.play last=0",
                "rx.dec",
                "rx.mix warm=1 cushion=$CUSHION_START_MS", // speaker 5's next burst, on the open track; no delay counted yet
                "rx.play last=1",
                "rx.dec",
                "rx.burst conceal=35 late=20 plc=40 quiet=0 cut=0", // its last packet came after its concealment, which fades out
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
        rig.run(WARM_WINDOW_MS + TRACK_IDLE_MS)
        rig.burst(3)
        rig.run(200) // after the window: a new track again
        assertEquals(
            listOf(0, 1, 1, 0).map { warm -> "rx.mix warm=$warm cushion=$CUSHION_START_MS" }, // too few frames to learn
            timings().filter { it.startsWith("rx.mix") },
        )
    }

    @Test
    fun `a burst's line counts the quiet audio dropped and the audio cut`() {
        Timing.on = true
        val scheduler = ManualScheduler()
        val playback =
            AudioPlayback({ decoder }, { scheduler.now }, scheduler.delayed(), { true }, {}, halfDuplex = { false }, drained = {})
        val out = ShortArray(PULL_SAMPLES)
        repeat(4) { playback.play(1, voice(1), false) }
        scheduler.runUntilIdle()
        playback.pull(out) // it plays, 70 ms left
        repeat(CUT_ABOVE_MS / FRAME_MS + 1) { playback.play(1, voice(1), false) } // 1090 ms: past 80 + 1000
        repeat(4) { playback.play(1, voice(0), false) } // then 80 ms of silence, and 80 of voice
        repeat(4) { playback.play(1, voice(1), false) }
        playback.play(1, byteArrayOf(), true)
        scheduler.runUntilIdle()
        repeat(30) { playback.pull(out) }
        assertEquals(
            listOf("rx.burst conceal=0 late=0 plc=0 quiet=50 cut=1010"),
            timings().filter { it.startsWith("rx.burst") },
            "1090 ms down to 80; then the pause's inside, past its level and two pulls",
        )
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
