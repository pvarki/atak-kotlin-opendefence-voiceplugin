// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.timings
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Playback's M2 timing lines (VOICE-ROADMAP M2): each packet's arrival and decode, a speaker's first frame mixed with
 * whether its track was open already, and each new track's silent pad, which tells where its voice starts. They change
 * nothing that is played.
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

            override fun close() = Unit
        }

    /**
     * Two speakers, a terminator and a speaker coming back after running dry: the frames written, in order, to a track
     * that opens at the first write.
     */
    private fun play(timing: Boolean): List<List<Short>> {
        Timing.on = timing
        val scheduler = ManualScheduler()
        val written = mutableListOf<List<Short>>()
        val opened = { written.isNotEmpty() }
        val playback = AudioPlayback({ decoder }, { written += it.toList() }, { scheduler.now }, scheduler.delayed(), opened)
        playback.play(5, byteArrayOf(1), false)
        playback.play(5, byteArrayOf(2), false)
        playback.play(6, byteArrayOf(3), false)
        playback.play(5, byteArrayOf(), true)
        scheduler.advance(FRAME_MS * 5L)
        playback.play(5, byteArrayOf(4), false)
        scheduler.advance(FRAME_MS * 5L)
        return written
    }

    @Test
    fun `playback logs each arrival, each decode and a speaker's first frame mixed, never the speaker`() {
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
                "rx.mix warm=0", // speaker 5, two frames queued: no jitter wait; the track opens with it
                "rx.mix warm=1", // speaker 6, one frame: after the jitter wait
                "rx.play last=0",
                "rx.dec",
                "rx.mix warm=1", // speaker 5 back after running dry
            ),
            lines,
        )
        assertTrue(timings().filter { it.startsWith("rx.dec ") }.all { Regex("rx.dec dur=\\d+").matches(it) })
    }

    @Test
    fun `a burst's first frame mixed is warm while the sink's track is still open`() {
        Timing.on = true
        val clock = ManualScheduler()
        lateinit var sink: TrackSink
        sink =
            TrackSink(
                schedule = clock.delayed(),
                focus = { on -> if (on) clock.execute { sink.onFocus(true) } },
                needsSco = { false },
                sco = {},
                open = { _, _ -> true },
                put = {},
                close = {},
                pendingMs = { 0L },
                routedType = { null },
                retarget = {},
            )
        val playback = AudioPlayback({ decoder }, sink::write, { clock.now }, clock.delayed(), { sink.state == TrackSink.State.ACTIVE })

        fun burst() {
            repeat(3) { playback.play(5, byteArrayOf(1), false) }
            clock.advance(FRAME_MS * 5L)
        }
        burst() // focus and a new track
        burst() // a reply within the idle time
        clock.advance(TRACK_IDLE_MS)
        burst() // after the idle close: a new track again
        assertEquals(listOf("rx.mix warm=0", "rx.mix warm=1", "rx.mix warm=0"), timings().filter { it.startsWith("rx.mix") })
    }

    @Test
    fun `the timing lines change nothing that is played`() {
        val timed = play(timing = true)
        assertTrue(timed.isNotEmpty())
        assertEquals(play(timing = false), timed)
    }

    @Test
    fun `with timing off, playback logs no timing line`() {
        play(timing = false)
        sink(timing = false)
        assertEquals(emptyList(), timings())
    }

    @Test
    fun `each new track logs its silent pad once it is written, so its voice starts at position n`() {
        assertEquals(
            listOf(
                "put $PREROLL_SAMPLES",
                "rx.pad n=$PREROLL_SAMPLES", // focus came: a track behind the pre-roll
                "put 960",
                "put ${PREROLL_SAMPLES - 960}",
                "rx.pad n=${PREROLL_SAMPLES - 960}", // SCO came up: the cushion the buffered frame lacks
                "put 960",
                "put $PREROLL_SAMPLES",
                "rx.pad n=$PREROLL_SAMPLES", // a reply on warm SCO
                "put 960",
            ),
            sink(timing = true),
        )
    }

    // A burst on the speaker, one over an HFP-only headset, then a reply on the warm link: each put's size, and the
    // timing lines between them.
    private fun sink(timing: Boolean): List<String> {
        Timing.on = timing
        val clock = ManualScheduler()
        val trail = mutableListOf<String>()
        var hfpOnly = false
        var logged = 0

        // The timing lines logged since the last call, onto the trail.
        fun note() = timings().drop(logged).forEach { trail += it }.also { logged = timings().size }

        lateinit var sink: TrackSink
        sink =
            TrackSink(
                schedule = clock.delayed(),
                focus = { on -> if (on) clock.execute { sink.onFocus(true) } },
                needsSco = { hfpOnly },
                sco = {},
                open = { _, _ -> true },
                put = {
                    note()
                    trail += "put ${it.size}"
                },
                close = {},
                pendingMs = { 0L },
                routedType = { null },
                retarget = {},
            )
        val frame = ShortArray(960)
        sink.write(frame)
        clock.runUntilIdle()
        clock.advance(TRACK_IDLE_MS)
        hfpOnly = true
        sink.write(frame)
        clock.runUntilIdle()
        sink.onScoUp()
        clock.advance(TRACK_IDLE_MS)
        sink.write(frame)
        note()
        return trail
    }
}
