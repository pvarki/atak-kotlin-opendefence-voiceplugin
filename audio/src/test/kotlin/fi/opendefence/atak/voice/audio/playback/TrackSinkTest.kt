// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioDeviceInfo
import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The playback track's focus, SCO and idle lifecycle against a recording fake of the hardware. Like the audio
 * thread, the fake answers each focus request with a task posted back to the playback thread (the manual clock).
 */
class TrackSinkTest {
    private val clock = ManualScheduler()
    private val events = mutableListOf<String>()
    private val played = mutableListOf<ShortArray>()
    private val opensOverSco = mutableListOf<Boolean>()
    private var hfpOnly = false
    private var scoFails = false
    private var opens = true
    private var grant = true
    private var pending = 0L
    private var routed: Int? = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER

    private val sink: TrackSink =
        TrackSink(
            schedule = clock.delayed(),
            focus = { on ->
                events += if (on) "focus" else "unfocus"
                val granted = grant
                if (on) clock.execute { sink.onFocus(granted) }
            },
            needsSco = { hfpOnly },
            sco = { on ->
                events += if (on) "sco" else "unsco"
                if (on && scoFails) clock.execute { sink.onScoDown() }
            },
            open = { _, overSco ->
                events += "open"
                opensOverSco += overSco
                opens
            },
            put = { played += it },
            close = { events += "close" },
            pendingMs = { pending },
            routedType = { routed },
            retarget = { events += "retarget" },
        )

    private fun frame(level: Int) = ShortArray(960) { level.toShort() }

    private fun warnings() = Log.lines.count { it.startsWith("W/") }

    /** A burst over SCO that played and went quiet: the track closed, focus and SCO held. */
    private fun warmSco() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoUp()
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.SCO_HOT, sink.state)
    }

    @Test
    fun `a burst without Bluetooth gets focus and a track, then both go after the idle time`() {
        sink.write(frame(1))
        sink.write(frame(2))
        assertEquals(listOf("focus"), events, "nothing opens before focus is granted")
        assertEquals(TrackSink.State.AWAITING_FOCUS, sink.state)
        clock.runUntilIdle()
        assertEquals(listOf("focus", "open"), events)
        assertEquals(listOf(false), opensOverSco, "the router places a track that is not over SCO")
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf(PREROLL_SAMPLES, 960, 960), played.map { it.size })
        assertTrue(played[0].all { it == 0.toShort() }, "pre-roll is silence")
        clock.advance(TRACK_IDLE_MS - 1)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        clock.advance(1)
        assertEquals(listOf("focus", "open", "close", "unfocus"), events)
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `an HFP-only headset buffers until SCO is up, then plays everything in order`() {
        hfpOnly = true
        sink.write(frame(1))
        sink.write(frame(2))
        clock.runUntilIdle()
        assertEquals(listOf("focus", "sco"), events)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        clock.advance(TRACK_IDLE_MS * 3) // SCO set-up may outlast the idle time
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        assertTrue(played.isEmpty())
        sink.onScoUp()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf(true), opensOverSco, "the communication device places a track over SCO")
        assertEquals(listOf(0, 1, 2), played.map { it[0].toInt() })
        assertEquals(PREROLL_SAMPLES, played.sumOf { it.size }, "silence makes up the pre-roll the buffer lacks")
    }

    @Test
    fun `SCO that never answers ends the wait after SCO_PENDING_MAX_MS, releasing focus and SCO`() {
        Log.lines.clear()
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        clock.advance(SCO_PENDING_MAX_MS - 1)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        clock.advance(1)
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "unsco", "unfocus"), events)
        assertEquals(1, warnings())
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state, "the burst ended")
        assertEquals(0, clock.queued)
    }

    @Test
    fun `after a burst over SCO the link stays warm, a reply resumes at once, and the hold ends it`() {
        warmSco()
        assertEquals(listOf("focus", "sco", "open", "close"), events, "focus and SCO kept while warm")
        played.clear()
        sink.write(frame(3))
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf(PREROLL_SAMPLES, 960), played.map { it.size }, "the reply plays behind the pre-roll")
        assertEquals(3, played.last()[0].toInt())
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.SCO_HOT, sink.state)
        clock.advance(SCO_HOLD_MS - 1) // the hold counts from the track's close
        assertEquals(TrackSink.State.SCO_HOT, sink.state)
        clock.advance(1)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(listOf("unsco", "unfocus"), events.takeLast(2))
    }

    @Test
    fun `SCO going down while it is awaited drops the burst, holding nothing`() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoDown()
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "unsco", "unfocus"), events)
        sink.onScoUp() // a late CONNECTED changes nothing
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(4, events.size)
    }

    @Test
    fun `SCO going down at every request costs one focus, one SCO request and one warning per burst`() {
        Log.lines.clear()
        hfpOnly = true
        scoFails = true // e.g. the HEADSET profile still lists a headset that just powered off
        repeat(50) {
            sink.write(frame(1))
            clock.advance(FRAME_MS.toLong())
        }
        assertEquals(listOf("focus", "sco", "unsco", "unfocus"), events, "one second of frames, one attempt")
        assertEquals(1, warnings())
        assertTrue(played.isEmpty())
        assertEquals(TrackSink.State.FAILED, sink.state)
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state, "the next burst tries again")
    }

    @Test
    fun `SCO going down mid-burst drops the rest of the burst`() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onScoDown()
        assertEquals(TrackSink.State.FAILED, sink.state)
        repeat(10) { sink.write(frame(2)) }
        assertEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events)
        assertEquals(1, played.count { it[0] != 0.toShort() })
    }

    @Test
    fun `SCO ending during the hold tears down quietly`() {
        warmSco()
        Log.lines.clear()
        sink.onScoDown()
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(listOf("unsco", "unfocus"), events.takeLast(2))
        assertEquals(0, warnings(), "the platform ending an idle hold is no fault")
        assertEquals(0, clock.queued)
    }

    @Test
    fun `the SCO buffer keeps only the newest four seconds`() {
        hfpOnly = true
        val frames = SCO_PENDING_MAX_SAMPLES / 960 + 5
        for (i in 1..frames) sink.write(frame(i))
        clock.runUntilIdle()
        sink.onScoUp()
        assertEquals(SCO_PENDING_MAX_SAMPLES / 960, played.size)
        assertEquals(frames, played.last()[0].toInt())
        assertEquals(6, played.first()[0].toInt())
    }

    @Test
    fun `a track that will not open costs one focus request and one warning per burst`() {
        Log.lines.clear()
        opens = false
        repeat(50) {
            sink.write(frame(1))
            clock.advance(FRAME_MS.toLong())
        }
        assertEquals(listOf("focus", "open", "unfocus"), events, "one second of frames, one attempt")
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: no playback track") })
        assertEquals(TrackSink.State.FAILED, sink.state)
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state, "the burst ended")
        opens = true
        sink.write(frame(2))
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state, "the next burst tries again")
    }

    @Test
    fun `a track that will not open on warm SCO drops the rest of the burst once`() {
        warmSco()
        opens = false
        repeat(10) { sink.write(frame(2)) }
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "open", "close", "open", "unsco", "unfocus"), events)
    }

    @Test
    fun `refused focus opens nothing and drops the burst, holding nothing`() {
        grant = false
        repeat(50) {
            sink.write(frame(1))
            clock.advance(FRAME_MS.toLong())
        }
        assertEquals(listOf("focus", "unfocus"), events, "one request per burst, and no track")
        assertTrue(played.isEmpty())
        assertEquals(TrackSink.State.FAILED, sink.state)
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(0, clock.queued)
    }

    @Test
    fun `focus lost while playing closes the track and drops the rest of the burst`() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onFocusLost()
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events)
        sink.write(frame(2))
        assertEquals(1, played.count { it[0] != 0.toShort() }, "nothing more plays during the call")
        sink.onFocusLost() // nothing more to drop
        assertEquals(6, events.size)
    }

    @Test
    fun `a stale focus answer is not taken for a newer request`() {
        grant = false
        sink.write(frame(1)) // asks; the refusal is still due
        sink.teardown() // unbind before the answer
        grant = true
        sink.write(frame(2)) // asks again
        clock.runUntilIdle() // the refusal arrives first, then the grant
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(2, played.last()[0].toInt())
    }

    @Test
    fun `the idle close waits while the track plays out, and not for a track that stopped`() {
        sink.write(frame(1))
        clock.runUntilIdle()
        pending = 500 // the track has not played it yet, and never will
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.ACTIVE, sink.state, "closing now would drop it")
        clock.advance(499)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        clock.advance(1)
        assertEquals(TrackSink.State.IDLE, sink.state, "no progress since the last check: the track goes")
    }

    @Test
    fun `a 150 ms tone on a fresh track plays whole before the track goes`() {
        // The ASTRO-25 permit tone is 150 ms: shorter than the track's 200 ms of buffer.
        val track = FakeTrack()
        val playback = playbackInto(sinkOn(track, scoUpAt = null))
        playback.tone(ShortArray(TONE_SAMPLES) { 1 }) {}
        clock.advance(SCO_HOLD_MS)
        assertEquals(TONE_SAMPLES, track.renderedVoice)
        assertEquals(0, track.discarded, "the idle close dropped nothing")
        assertEquals(0, track.blocked)
    }

    @Test
    fun `a cold SCO burst reaches the track whole, and replaying the buffer never blocks`() {
        // One speaker sends 300 packets of 20 ms, one every 20 ms; SCO comes up after 2 s. A write that would block
        // would stall odvoice-play and its packets.
        val track = FakeTrack()
        coldScoBurst(track, packets = 300, scoUpAt = 2_000L)
        assertEquals(0, track.blocked, "no write waited for room")
        assertEquals(300 * FRAME_SAMPLES, track.renderedVoice, "every packet played")
        assertEquals(0, track.discarded)
    }

    @Test
    fun `a 1 s burst that ended before a 1_5 s SCO set-up still plays whole`() {
        val track = FakeTrack()
        coldScoBurst(track, packets = 50, scoUpAt = 1_500L)
        assertEquals(50 * FRAME_SAMPLES, track.renderedVoice)
        assertEquals(0, track.discarded)
    }

    @Test
    fun `the tail of a 5 s cold SCO burst is not cut`() {
        val track = FakeTrack()
        coldScoBurst(track, packets = 250, scoUpAt = 1_500L)
        assertEquals(250 * FRAME_SAMPLES, track.renderedVoice)
        assertEquals(0, track.discarded)
    }

    @Test
    fun `a burst on a link transmit holds and a warm SCO reply never underrun, at any mixer phase or SCO rate`() {
        // 962: AudioFlinger's period for a 48 kHz track on a resampling 16 or 8 kHz SCO output.
        for (period in listOf(FRAME_SAMPLES, FRAME_SAMPLES + 2)) {
            for (phase in 0L until FRAME_MS) {
                val track = FakeTrack(period, phase)
                val playback = playbackInto(warmLinkSinkOn(track))
                repeat(5) {
                    playback.play(1, byteArrayOf(1), false)
                    clock.advance(FRAME_MS.toLong())
                }
                clock.advance(TRACK_IDLE_MS + 100) // the track played out and closed: SCO_HOT
                clock.advance(3)
                repeat(250) {
                    playback.play(1, byteArrayOf(1), false)
                    clock.advance(FRAME_MS.toLong())
                }
                clock.advance(TRACK_IDLE_MS + SCO_HOLD_MS) // played out, closed, the hold over
                val at = "period $period, phase $phase"
                assertEquals(0, track.underruns, at)
                assertTrue(track.leastAhead >= 3 * FRAME_SAMPLES, "$at: ${track.leastAhead} queued")
                assertEquals(255 * FRAME_SAMPLES, track.renderedVoice, at)
            }
        }
    }

    @Test
    fun `a warm SCO reply rides out a write 10 ms late, at any mixer phase`() {
        for (phase in 0L until FRAME_MS) {
            val track = FakeTrack(phase = phase)
            val s = warmLinkSinkOn(track)
            repeat(5) {
                s.write(frame(1))
                clock.advance(FRAME_MS.toLong())
            }
            clock.advance(TRACK_IDLE_MS + 100)
            assertEquals(TrackSink.State.SCO_HOT, s.state)
            repeat(50) {
                s.write(frame(1))
                // Every tenth write comes 10 ms late, and the one after it on time again.
                clock.advance(
                    when (it % 10) {
                        4 -> 30L
                        5 -> 10L
                        else -> FRAME_MS.toLong()
                    },
                )
            }
            assertEquals(0, track.underruns, "phase $phase")
            s.teardown()
        }
    }

    @Test
    fun `leaving Bluetooth drops a track built for SCO`() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertContentEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events)
    }

    @Test
    fun `a track over SCO is never retargeted, A2DP included`() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onRoute(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) // suspended while SCO runs
        sink.onRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf("focus", "sco", "open"), events)
    }

    @Test
    fun `a flip between speaker and earpiece rebuilds the track, other changes retarget it`() {
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onRoute(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        assertEquals("retarget", events.last())
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // already playing there
        assertEquals("retarget", events.last())
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        assertEquals(TrackSink.State.IDLE, sink.state)
        sink.onRoute(null) // nothing to do while idle
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `teardown releases everything once and stops the timers`() {
        hfpOnly = true
        sink.write(frame(1))
        clock.runUntilIdle()
        sink.onScoUp()
        sink.teardown()
        sink.teardown()
        assertEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events)
        clock.advance(SCO_HOLD_MS * 2)
        assertEquals(0, clock.queued)
    }

    /** [packets] voice packets of 20 ms, one every 20 ms, through the mixer into a sink with SCO up at [scoUpAt]. */
    private fun coldScoBurst(
        track: FakeTrack,
        packets: Int,
        scoUpAt: Long,
    ) {
        val playback = playbackInto(sinkOn(track, scoUpAt))
        repeat(packets) {
            playback.play(1, byteArrayOf(1), false)
            clock.advance(FRAME_MS.toLong())
        }
        clock.advance(SCO_PENDING_MAX_MS + SCO_HOLD_MS)
    }

    /** A sink on [track], focus granted at once; over SCO when [scoUpAt] is set, which is when onScoUp comes. */
    private fun sinkOn(
        track: FakeTrack,
        scoUpAt: Long?,
    ): TrackSink {
        lateinit var s: TrackSink
        s =
            TrackSink(
                schedule = clock.delayed(),
                focus = { on -> if (on) clock.execute { s.onFocus(true) } },
                needsSco = { scoUpAt != null },
                sco = {},
                open = { backlog, _ -> track.open(backlog) },
                put = track::put,
                close = track::close,
                pendingMs = track::pendingMs,
                routedType = { null },
                retarget = {},
            )
        if (scoUpAt != null) clock.schedule(Runnable { s.onScoUp() }, scoUpAt, TimeUnit.MILLISECONDS)
        return s
    }

    /** A sink on [track] over a link already up for transmit: each SCO request is answered at once. */
    private fun warmLinkSinkOn(track: FakeTrack): TrackSink {
        lateinit var s: TrackSink
        s =
            TrackSink(
                schedule = clock.delayed(),
                focus = { on -> if (on) clock.execute { s.onFocus(true) } },
                needsSco = { true },
                sco = { on -> if (on) clock.execute { s.onScoUp() } },
                open = { backlog, _ -> track.open(backlog) },
                put = track::put,
                close = track::close,
                pendingMs = track::pendingMs,
                routedType = { null },
                retarget = {},
            )
        return s
    }

    private fun playbackInto(s: TrackSink) =
        AudioPlayback(
            newDecoder = {
                object : OpusDecoder {
                    override fun decode(opus: ByteArray) = ShortArray(FRAME_SAMPLES) { 1 }

                    override fun close() = Unit
                }
            },
            write = s::write,
            now = { clock.now },
            schedule = clock.delayed(),
            trackOpen = { s.state == TrackSink.State.ACTIVE },
        )

    /**
     * An AudioTrack as AudioFlinger runs PcmTrack's (Tracks.cpp Track::isReady, Threads.cpp prepareTracks_l). Its
     * capacity is 200 ms plus the backlog. It starts once it holds [FRAME_SAMPLES], the start threshold PcmTrack
     * sets. From then on a mixer cycle every 20 ms, [phase] ms past each 20 ms mark, takes [period] samples: after a
     * mixed cycle only a full period is mixed, and anything less is an underrun that plays silence; after an
     * underrun what there is gets mixed, and a short take is an underrun too. A write at a cycle's instant lands
     * after it. Closing drops what it has not played. It counts the voice (non-zero) samples played, the underruns
     * that a later write shows came mid-burst, and the least it held before a voice frame other than a track's first.
     */
    private inner class FakeTrack(
        private val period: Int = FRAME_SAMPLES,
        private val phase: Long = 0,
    ) {
        private val queue = ArrayDeque<Short>()
        private var capacity = 0
        private var started = false
        private var mixedLast = false
        private var at = 0L
        private var trailingUnderruns = 0
        private var voiceFrames = 0
        var renderedVoice = 0
        var discarded = 0
        var blocked = 0
        var underruns = 0
        var leastAhead = Int.MAX_VALUE

        fun open(backlog: Int): Boolean {
            capacity = TRACK_BUFFER_SAMPLES + backlog
            queue.clear()
            started = false
            mixedLast = false
            trailingUnderruns = 0
            voiceFrames = 0
            at = clock.now
            return true
        }

        /** Runs the mixer cycles in (at, now]. */
        private fun play() {
            var t = at - Math.floorMod(at - phase, MIX_MS) + MIX_MS
            while (t <= clock.now) {
                cycle()
                t += MIX_MS
            }
            at = clock.now
        }

        private fun cycle() {
            if (queue.size >= FRAME_SAMPLES) started = true
            if (!started) return
            if (queue.size < (if (mixedLast) period else 1)) {
                trailingUnderruns++
                mixedLast = false
                return
            }
            if (queue.size < period) trailingUnderruns++
            repeat(minOf(queue.size, period)) { if (queue.removeFirst() != 0.toShort()) renderedVoice++ }
            mixedLast = true
        }

        fun put(pcm: ShortArray) {
            play()
            underruns += trailingUnderruns // more audio came, so the track ran dry mid-burst
            trailingUnderruns = 0
            if (pcm.any { it != 0.toShort() }) {
                if (voiceFrames > 0) leastAhead = minOf(leastAhead, queue.size)
                voiceFrames++
            }
            if (queue.size + pcm.size > capacity) blocked++
            pcm.forEach { queue.addLast(it) }
        }

        fun pendingMs(): Long {
            play()
            return (queue.size * 1000L + SAMPLE_RATE_HZ - 1) / SAMPLE_RATE_HZ // rounded up, as PcmTrack's
        }

        fun close() {
            play()
            discarded += queue.count { it != 0.toShort() }
            queue.clear()
        }
    }

    private companion object {
        const val TONE_SAMPLES = SAMPLE_RATE_HZ * 150 / 1000
        const val TRACK_BUFFER_SAMPLES = SAMPLE_RATE_HZ / 5 // PcmTrack's usual 200 ms
        const val MIX_MS = FRAME_MS.toLong() // AudioFlinger's normal mixer period
    }
}
