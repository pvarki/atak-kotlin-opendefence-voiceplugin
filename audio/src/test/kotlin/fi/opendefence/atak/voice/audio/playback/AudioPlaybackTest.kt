// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.WARN_EVERY_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.codec.PRE_SKIP_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.focus.WARM_WINDOW_MS
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Playback without a device: decoders are fakes that decode a [voice] packet to its level, in thousands, and a TOC
 * byte alone to [concealed] thousands, silence unless a test sets it (with [holdNext], as MediaCodec may, the next
 * decode puts out nothing, and that decoder's next decode or drain the audio held; with [loseNext] the next packet's
 * audio never comes out; with [preSkip] a new decoder's first output is short by the pre-skip, as MediaCodec's is;
 * with [concealNothing] a TOC byte alone puts out nothing; a TOC byte alone with frame code 2 or 3 is malformed and
 * throws, as libopus rejects it), the playback thread is a manual scheduler, and the test pulls the mix as the writer
 * would, 10 ms at a time.
 */
class AudioPlaybackTest {
    private val scheduler = ManualScheduler()
    private val built = mutableListOf<FakeDecoder>()
    private var buildFails = 0
    private var decodes = 0
    private var demands = 0
    private var trackOpen = false
    private var holdNext = false
    private var loseNext = false
    private var drainFails = false
    private var concealed = 0
    private var concealNothing = false
    private var halfDuplex = false
    private val drained = mutableListOf<Int>()
    private var preSkip = false
    private var lastInput: ByteArray? = null
    private var waitingAtDecode = -1 // what the last decode saw waiting, its own packet included
    private val out = ShortArray(PULL_SAMPLES)

    private inner class FakeDecoder : OpusDecoder {
        var closed = false
        var dead = false // its codec died while it idled: every call throws
        private var held = ShortArray(0)
        private var fresh = true

        override val holding: Boolean
            get() = held.isNotEmpty()

        override fun decode(opus: ByteArray): ShortArray {
            decodes++
            lastInput = opus
            waitingAtDecode = playback.waiting
            check(!dead) { "codec died" }
            check(opus[0] != THROW) { "corrupt packet" }
            check(opus.size > 1 || opus[0].toInt() and 2 == 0) { "a TOC byte alone with frame code 2 or 3" }
            if (opus.size == 1 && concealNothing) return ShortArray(0)
            if (loseNext) return ShortArray(0).also { loseNext = false }
            val level = if (opus.size == 1) concealed else opus[1].toInt()
            val frame = ShortArray(FRAME_SAMPLES) { (level * 1000).toShort() }
            val pcm = held + if (preSkip && fresh) frame.copyOfRange(PRE_SKIP_SAMPLES, FRAME_SAMPLES) else frame
            fresh = false
            held = if (holdNext) pcm else ShortArray(0)
            return if (holdNext) ShortArray(0).also { holdNext = false } else pcm
        }

        override fun drain(): ShortArray {
            check(!drainFails) { "codec error" }
            return held.also { held = ShortArray(0) }
        }

        override fun close() {
            closed = true
        }
    }

    private val playback =
        AudioPlayback(
            newDecoder = {
                if (buildFails > 0) {
                    buildFails--
                    throw IllegalStateException("no codec")
                }
                FakeDecoder().also { built += it }
            },
            now = { scheduler.now },
            schedule = scheduler.delayed(),
            trackOpen = { trackOpen },
            demand = { demands++ },
            halfDuplex = { halfDuplex },
            drained = { drained += it },
        )

    private fun packet(level: Int) = voice(level)

    /** [n] packets of [level] from [session] at once. */
    private fun packets(
        n: Int,
        level: Int = 1,
        session: Int = 1,
    ) = repeat(n) { playback.play(session, packet(level), false) }

    /** One pull's last sample, every sample of these tests' pulls being the same past a 5 ms fade-in: 0 for silence. */
    private fun pull(): Int {
        playback.pull(out)
        return out[PULL_SAMPLES - 1].toInt()
    }

    /** Pulls for [ms], 10 ms of the clock before each. */
    private fun pullFor(ms: Long): List<Int> =
        List((ms / 10).toInt()) {
            scheduler.advance(10)
            pull()
        }

    /**
     * [frames] packets from [session], frame i [late](i) ms after its place but none before the one ahead of it, as
     * TCP keeps their order, the last with the terminator; the writer pulls throughout, and 500 ms on.
     */
    private fun timed(
        frames: Int,
        session: Int = 1,
        late: (Int) -> Long = { 0 },
    ) {
        var at = 0L
        for (i in 0 until frames) {
            at = maxOf(at, i * FRAME_MS + late(i))
            scheduler.schedule(Runnable { playback.play(session, packet(1), i == frames - 1) }, at, TimeUnit.MILLISECONDS)
        }
        pullFor(at + 500)
    }

    @Test
    fun `decoders stay within the LRU bound and the least recently used one goes`() {
        for (session in 1..DECODER_LRU + 1) playback.play(session, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(DECODER_LRU + 1, built.size)
        assertEquals(listOf(true) + List(DECODER_LRU) { false }, built.map { it.closed })
        // Session 1 was evicted, so its next packet needs a new decoder.
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(DECODER_LRU + 2, built.size)
        assertEquals(DECODER_LRU, built.count { !it.closed })
    }

    @Test
    fun `idle decoders are closed with no further traffic`() {
        for (session in 1..DECODER_LRU) playback.play(session, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS - 1)
        assertEquals(0, built.count { it.closed })
        scheduler.advance(1)
        assertEquals(DECODER_LRU, built.count { it.closed }, "the timer closed them; no packet came")
        assertEquals(0, scheduler.queued, "nothing is left to time")
    }

    @Test
    fun `a packet keeps its decoder open past another one's timeout`() {
        playback.play(1, packet(1), false)
        playback.play(2, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS - 1)
        playback.play(2, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(1)
        assertEquals(listOf(true, false), built.map { it.closed })
        scheduler.advance(DECODER_IDLE_MS)
        assertEquals(listOf(true, true, false), built.map { it.closed }, "and the spare, built in quiet")
    }

    @Test
    fun `an idle decoder's close leaves one spare, which the next speaker takes`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS)
        assertEquals(listOf(true, false), built.map { it.closed }, "speaker 1's closed, a spare built")
        playback.play(2, packet(2), false)
        scheduler.runUntilIdle()
        assertEquals(2, built.size, "speaker 2 took the spare")
        playback.play(3, packet(3), false)
        scheduler.runUntilIdle()
        assertEquals(3, built.size, "one spare: speaker 3 built its own")
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(5000, pull(), "both play")
    }

    @Test
    fun `the spare waits for the warm window's quiet, and looks again while traffic goes on`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS - 500)
        playback.play(2, packet(2), false) // the link is busy as speaker 1's decoder expires
        scheduler.runUntilIdle()
        scheduler.advance(WARM_WINDOW_MS - 1_000)
        playback.play(2, packet(2), false) // and again before the quiet it waits for
        scheduler.runUntilIdle()
        scheduler.advance(500)
        assertEquals(listOf(true, false), built.map { it.closed }, "no spare yet")
        scheduler.advance(WARM_WINDOW_MS - 501)
        assertEquals(2, built.size)
        scheduler.advance(1)
        assertEquals(3, built.size, "built once the link was quiet for the warm window")
    }

    @Test
    fun `a clear closes the spare, and cancels one still waiting`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS)
        playback.clear()
        scheduler.runUntilIdle()
        assertEquals(listOf(true, true), built.map { it.closed })
        playback.play(2, packet(2), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS - 500)
        playback.play(3, packet(3), false)
        scheduler.runUntilIdle()
        scheduler.advance(500) // speaker 2's decoder expires; the spare waits for quiet
        playback.clear()
        scheduler.runUntilIdle()
        assertEquals(0, scheduler.queued, "nothing waits after the clear")
        assertEquals(4, built.size)
        playback.play(4, packet(4), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS)
        assertEquals(6, built.size, "a later expiry builds a spare again")
    }

    @Test
    fun `a spare that fails to build costs nothing, and the next speaker builds its own and plays`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS - 1)
        buildFails = 1
        scheduler.advance(1)
        assertEquals(1, built.size, "no spare")
        playback.play(2, packet(2), false)
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(2000, pull())
    }

    @Test
    fun `a spare that died idle gives way to a fresh decoder for its packet, with no failure counted`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        scheduler.advance(DECODER_IDLE_MS)
        built.last().dead = true // the codec service restarted under the idle spare
        playback.play(2, packet(2), false)
        scheduler.runUntilIdle()
        assertEquals(listOf(true, true, false), built.map { it.closed }, "the spare closed, a fresh decoder took the packet")
        repeat(DECODE_FAILURES_MAX - 1) { playback.play(2, byteArrayOf(THROW), false) }
        playback.play(2, packet(2), false)
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(2000, pull(), "two more failures do not mute it: the spare's was not counted")
    }

    @Test
    fun `concurrent speakers are summed and clamped`() {
        playback.play(1, packet(1), false)
        playback.play(2, packet(2), false)
        playback.play(3, packet(30), false)
        playback.play(4, packet(30), false)
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(listOf(Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt()), List(2) { pull() }, "four speakers, one frame each")
        playback.play(1, packet(-30), false)
        playback.play(2, packet(-30), false)
        playback.play(3, packet(3), false)
        scheduler.runUntilIdle()
        assertEquals(listOf(Short.MIN_VALUE.toInt(), Short.MIN_VALUE.toInt(), 0), List(3) { pull() })
        playback.play(1, packet(1), false)
        playback.play(2, packet(2), false)
        scheduler.runUntilIdle()
        assertEquals(3000, pull())
    }

    @Test
    fun `two speakers whose packets interleave are summed sample by sample`() {
        // Each speaker sends one 20 ms packet every 20 ms, the second 10 ms after the first, for one second.
        val heard = mutableListOf<Int>()
        repeat(PACKETS) {
            playback.play(1, packet(1), false)
            heard += pullFor(10)
            playback.play(2, packet(2), false)
            heard += pullFor(10)
        }
        heard += pullFor(200) // past each speaker's concealment and stall
        val audible = heard.filter { it != 0 }
        assertEquals(listOf(1000) + List(2 * PACKETS - 1) { 3000 } + listOf(2000), audible)
        assertEquals(1, scheduler.queued, "only the decoder expiry is left")
    }

    @Test
    fun `a speaker starts once it holds its level, the cushion and a frame, or once the cushion's time passed since its first packet`() {
        assertEquals(CUSHION_START_MS, playback.cushion)
        packets(CUSHION_START_MS / FRAME_MS)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "the cushion's worth held, short of its level")
        scheduler.advance(CUSHION_START_MS - 1L)
        assertEquals(0, pull())
        scheduler.advance(1)
        assertEquals(1000, pull(), "the cushion's time passed")
        packets(CUSHION_START_MS / FRAME_MS + 1, level = 2, session = 2)
        scheduler.runUntilIdle()
        assertEquals(3000, pull(), "its level: at once")
    }

    @Test
    fun `the start wait counts from the burst's first packet, not its latest`() {
        packets(1)
        scheduler.advance(30)
        packets(1)
        scheduler.runUntilIdle()
        scheduler.advance(30)
        assertEquals(1000, pull())
    }

    @Test
    fun `a speaker that runs short mid-burst is concealed, and audio that comes before the concealment played replaces it`() {
        concealed = -1
        packets(4) // its level: it starts at once
        scheduler.runUntilIdle()
        assertEquals(List(8) { 1000 }, List(8) { pull() }, "the last pull leaves it short")
        assertEquals(4, decodes, "the concealment waits for the playback thread")
        scheduler.runUntilIdle()
        assertEquals(5, decodes, "its last packet's TOC byte, alone")
        packets(1) // in time after all
        scheduler.runUntilIdle()
        playback.pull(out)
        assertEquals(-1000, out[0].toInt(), "faded in from the concealment")
        assertTrue(out.take(FADE_SAMPLES).zipWithNext().all { (a, b) -> b >= a }, "a 5 ms ramp, no step")
        assertTrue(out.drop(FADE_SAMPLES).all { it.toInt() == 1000 })
        assertEquals(1000, pull(), "the packet whole: none of it late")
    }

    @Test
    fun `audio whose concealment played is dropped, and the rest replaces the concealment still queued`() {
        concealed = -1
        packets(4)
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.runUntilIdle()
        assertEquals(-1000, pull(), "10 ms of concealment heard")
        packets(1, level = 2) // 10 ms late
        scheduler.runUntilIdle()
        assertEquals(PULL_SAMPLES, playback.queued(), "its first half went")
        playback.pull(out)
        assertEquals(-1000, out[0].toInt(), "faded in from the concealment")
        assertTrue(out.drop(FADE_SAMPLES).all { it.toInt() == 2000 }, "its second half")
    }

    @Test
    fun `concealment stops after CONCEAL_MAX_SAMPLES in a row, fading out, and the speaker stalls owing nothing`() {
        concealed = -1
        packets(4)
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        val heard =
            List(12) {
                scheduler.runUntilIdle()
                playback.pull(out)
                out.copyOf()
            }
        val concealing = CONCEAL_MAX_SAMPLES / PULL_SAMPLES
        assertTrue(heard.take(concealing - 1).all { pull -> pull.all { it.toInt() == -1000 } })
        assertEquals(-1000, heard[concealing - 1].first().toInt())
        assertEquals(0, heard[concealing - 1].last().toInt(), "the last of it fades out")
        assertTrue(heard.drop(concealing).all { pull -> pull.all { it.toInt() == 0 } }, "then silence")
        assertEquals(4 + CONCEAL_MAX_SAMPLES / FRAME_SAMPLES, decodes)
        packets(2, level = 2) // the stall's audio at last, none of it late any more: too little to resume
        scheduler.runUntilIdle()
        assertEquals(0, pull())
        packets(1, level = 3)
        scheduler.runUntilIdle()
        playback.pull(out)
        assertEquals(0, out[0].toInt(), "it resumes fading in")
        assertEquals(listOf(2000, 2000, 2000, 3000, 3000), List(5) { pull() }, "re-anchored, every frame heard")
    }

    @Test
    fun `a stalled speaker plays out what it holds once its burst is over`() {
        packets(4)
        scheduler.runUntilIdle()
        repeat(20) {
            scheduler.runUntilIdle()
            pull()
        } // its audio, its concealment, then the stall
        packets(1) // too little to resume
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        assertEquals(listOf(PULLED_AUDIBLE, PULLED_AUDIBLE or PULLED_BURST_END, 0), List(3) { playback.pull(out) })
    }

    @Test
    fun `a speaker with no decoder to conceal with stalls once dry`() {
        packets(4)
        scheduler.runUntilIdle()
        repeat(7) { pull() }
        playback.play(1, byteArrayOf(THROW), false) // its decoder goes
        scheduler.runUntilIdle()
        repeat(4) {
            pull() // the first leaves it short
            scheduler.runUntilIdle()
        }
        assertEquals(5, decodes, "four packets and the bad one: no concealment, and no asking again")
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "stalled: it waits for half the cushion and a frame")
    }

    @Test
    fun `a speaker whose decoder still holds a frame is not concealed, and the frame plays when the next packet brings it`() {
        concealed = -1
        packets(4)
        scheduler.runUntilIdle()
        repeat(6) { pull() }
        holdNext = true
        packets(1) // its audio stays in the codec
        scheduler.runUntilIdle()
        assertEquals(listOf(1000, 1000), List(2) { pull() }, "the last pull leaves it short")
        scheduler.runUntilIdle()
        assertEquals(5, decodes, "no concealment while the codec holds a frame")
        packets(1, level = 2) // brings the held frame and its own
        scheduler.runUntilIdle()
        assertEquals(listOf(1000, 1000, 2000, 2000), List(4) { pull() })
    }

    @Test
    fun `concealment decodes a one-frame TOC, whatever frame code the speaker's packets carry`() {
        packets(3)
        playback.play(1, byteArrayOf((TOC_20MS.toInt() or 3).toByte(), 1), false) // code 3: one frame, its count in byte 1
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.runUntilIdle()
        assertContentEquals(byteArrayOf(TOC_20MS), lastInput, "code 0, the only code a TOC byte alone can carry")
        assertEquals(1, built.size, "the decoder took it")
    }

    @Test
    fun `a stalled speaker whose audio stops short of the resume level plays it half the cushion's time after it came`() {
        packets(4)
        scheduler.runUntilIdle()
        repeat(20) {
            scheduler.runUntilIdle()
            pull()
        } // its audio, its concealment, then the stall
        packets(1) // too little to resume, and its burst's terminator never comes
        scheduler.runUntilIdle()
        assertEquals(0, pull())
        scheduler.advance(CUSHION_START_MS / 2 - 1L)
        assertEquals(0, pull())
        scheduler.advance(1)
        assertEquals(listOf(1000, 1000), List(2) { pull() }, "half the cushion's time after it came")
        assertEquals(0, playback.queued(), "nothing is left to hold the track")
    }

    @Test
    fun `a speaker talks from its audio to its terminator, through a stall, until TRACK_IDLE_MS after its last audio`() {
        assertFalse(playback.talking())
        packets(4)
        scheduler.runUntilIdle()
        assertTrue(playback.talking(), "its audio waits to play")
        repeat(20) {
            scheduler.runUntilIdle()
            pull()
        } // its audio, its concealment, then the stall
        assertEquals(0, playback.queued())
        assertTrue(playback.talking(), "stalled mid-burst, with nothing queued")
        scheduler.advance(TRACK_IDLE_MS - 1)
        assertTrue(playback.talking())
        scheduler.advance(1)
        assertFalse(playback.talking(), "a terminator that never came holds it no longer")
        packets(1)
        scheduler.runUntilIdle()
        assertTrue(playback.talking(), "a burst after the gap")
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        assertFalse(playback.talking(), "its terminator came")
    }

    @Test
    fun `a packet counts as waiting through its decode, until its audio is queued`() {
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(1, waitingAtDecode, "VOX's open sees a packet in the decoder as waiting")
        assertEquals(0, playback.waiting)
        assertTrue(playback.queued() > 0)
    }

    @Test
    fun `late audio replaces the concealment queued behind the speaker's own audio`() {
        concealed = -1
        preSkip = true // its first frame is short, so a pull leaves part of a frame behind
        packets(4)
        scheduler.advance(CUSHION_START_MS.toLong())
        repeat(7) { pull() }
        val left = 4 * FRAME_SAMPLES - PRE_SKIP_SAMPLES - 7 * PULL_SAMPLES
        assertTrue(left in 1 until PULL_SAMPLES, "short, with some of its own audio left")
        scheduler.runUntilIdle()
        packets(1, level = 2) // in time for the concealment queued behind that audio
        scheduler.runUntilIdle()
        playback.pull(out)
        assertEquals(1000, out[left - 1].toInt(), "its own audio first")
        assertEquals(-1000, out[left].toInt(), "then the fade from the concealment")
        assertEquals(2000, out[PULL_SAMPLES - 1].toInt())
    }

    @Test
    fun `speakers left short in one pull are concealed together`() {
        concealed = -1
        packets(4)
        packets(4, session = 2)
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.runUntilIdle()
        assertEquals(8 + 2, decodes, "each its own concealment")
        assertEquals(-2000, pull())
    }

    @Test
    fun `a concealment that puts out nothing spends the speaker's concealment, so it is not asked for again`() {
        concealNothing = true
        packets(4)
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        repeat(10) {
            scheduler.runUntilIdle()
            pull()
        }
        assertEquals(5, decodes, "one try")
    }

    @Test
    fun `a pull filling a new track takes from a speaker only what it holds past its level and a pull`() {
        packets(4) // its level
        scheduler.runUntilIdle()
        playback.pull(out, filling = true)
        assertEquals(0, out[PULL_SAMPLES - 1].toInt(), "its cushion stays its own")
        assertEquals(4 * FRAME_SAMPLES, playback.queued())
        packets(1)
        scheduler.runUntilIdle()
        playback.pull(out, filling = true)
        assertEquals(1000, out[PULL_SAMPLES - 1].toInt(), "past its level and a pull")
        assertEquals(1000, pull())
    }

    @Test
    fun `the cushion is the 99th percentile of the frames' delays, learned as each burst begins, within its bounds`() {
        timed(SETTLE_MS.toInt() / FRAME_MS) // the link's first SETTLE_MS: nothing counts
        timed(1)
        assertEquals(CUSHION_START_MS, playback.cushion, "until DELAYS_MIN frames counted")
        preSkip = true // a new speaker's decoder, its first output short by the pre-skip: its place still counts right
        timed(300, session = 2) { if (it == 100 || it == 200) 50 else 0 } // two holds, each with its clump: 50, 30, 10 ms
        assertEquals(CUSHION_START_MS, playback.cushion, "one frame counted as this burst began: too few")
        timed(1)
        assertEquals(30, playback.cushion, "1 % of 301 frames may come later: the fourth latest came 30 ms late")
        timed(DELAYS_KEPT) // a steady link: the old delays age out
        timed(1)
        assertEquals(CUSHION_MIN_MS, playback.cushion)
        timed(300) { if (it % 20 == 10) 200 else 0 }
        timed(1)
        assertEquals(CUSHION_MAX_MS, playback.cushion)
        playback.clear()
        scheduler.runUntilIdle()
        assertEquals(CUSHION_MAX_MS, playback.cushion, "kept for the service's life")
    }

    @Test
    fun `frames within SETTLE_MS of the link waking after LINK_QUIET_MS count in no delay`() {
        timed(SETTLE_MS.toInt() / FRAME_MS + DELAYS_MIN)
        timed(1)
        assertEquals(CUSHION_MIN_MS, playback.cushion)
        pullFor(LINK_QUIET_MS)
        timed(30) { if (it == 1) 300 else 0 } // a radio waking up holds the burst's start
        timed(1)
        assertEquals(CUSHION_MIN_MS, playback.cushion, "none of it counted")
        timed(30) { if (it == 25) 300 else 0 } // the same hold, once the link is awake
        timed(1)
        assertEquals(CUSHION_MAX_MS, playback.cushion)
    }

    @Test
    fun `a burst that played out reports its end in the pull that took its last audio, and was never concealed`() {
        packets(3)
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_START_MS.toLong()) // past the start wait
        val flags = List(8) { playback.pull(out) }
        assertEquals(1, flags.count { it and PULLED_BURST_END != 0 })
        val silentFrom = flags.indexOfFirst { it and PULLED_AUDIBLE == 0 }
        assertEquals(silentFrom - 1, flags.indexOfFirst { it and PULLED_BURST_END != 0 }, "with its last audio")
        scheduler.runUntilIdle()
        assertEquals(3, decodes)
    }

    @Test
    fun `running short, or another speaker playing or waiting, is no burst's end`() {
        packets(3) // no terminator: running short is no end
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_START_MS.toLong())
        assertTrue(List(8) { playback.pull(out) }.none { it and PULLED_BURST_END != 0 })
        packets(30, session = 2) // a second speaker
        packets(2) // the first speaker's audio, ended at once
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_START_MS.toLong())
        assertTrue(List(8) { playback.pull(out) }.none { it and PULLED_BURST_END != 0 }, "the second speaker plays on")
    }

    @Test
    fun `a terminator behind the last audio stops the concealment, and what it owed fades out`() {
        packets(4)
        scheduler.runUntilIdle()
        repeat(8) { pull() } // played out; the last pull asked for concealment
        scheduler.runUntilIdle()
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        assertEquals(FADE_SAMPLES, playback.queued(), "the owed concealment fades out at once")
        assertEquals(listOf(PULLED_AUDIBLE or PULLED_BURST_END, 0), List(2) { playback.pull(out) })
        scheduler.runUntilIdle()
        assertEquals(5, decodes, "one concealment, none after the terminator")
    }

    @Test
    fun `a packet TRACK_IDLE_MS after its speaker's last begins a new burst with its own start wait`() {
        packets(4) // a burst whose terminator never comes
        pullFor(TRACK_IDLE_MS) // its audio, its concealment, then the stall
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a new start wait, not a resume")
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(1000, pull())
    }

    @Test
    fun `a burst after one that lost its terminator waits its own start, though its first packet puts out nothing`() {
        packets(4) // a burst whose terminator never comes
        pullFor(TRACK_IDLE_MS)
        holdNext = true
        packets(1)
        scheduler.runUntilIdle()
        packets(1) // both frames
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a new start wait, not a resume")
        packets(2)
        scheduler.runUntilIdle()
        assertEquals(1000, pull(), "its level")
    }

    @Test
    fun `a burst after one that lost its terminator waits its own start, though its first packet fails to decode`() {
        packets(4) // a burst whose terminator never comes
        pullFor(TRACK_IDLE_MS)
        playback.play(1, byteArrayOf(THROW), false)
        packets(1) // on a fresh decoder
        scheduler.runUntilIdle()
        assertEquals(2, built.size)
        assertEquals(0, pull(), "a new start wait, not a resume")
    }

    @Test
    fun `a burst that begins while its speaker's last one still plays carries on with no start wait`() {
        packets(5)
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        assertEquals(List(8) { 1000 }, List(8) { pull() }) // 20 ms of it left
        packets(1, level = 2) // the speaker's next burst
        scheduler.runUntilIdle()
        assertEquals(listOf(1000, 1000, 2000, 2000), List(4) { pull() })
    }

    @Test
    fun `a terminator after the writer's last pull ends its burst, and the next one plays on behind its faded concealment`() {
        packets(4)
        scheduler.runUntilIdle()
        assertEquals(List(8) { 1000 }, List(8) { pull() }) // played out; the last pull asked for concealment
        playback.play(1, ByteArray(0), true)
        packets(1, level = 2) // a re-key before the writer pulls again
        scheduler.runUntilIdle()
        assertEquals(listOf(2000, 2000, 0, 0), List(4) { pull() }, "5 ms of concealment fading out, then the re-key")
    }

    @Test
    fun `a terminator on a packet whose audio never comes out still ends the burst`() {
        packets(4)
        scheduler.runUntilIdle()
        assertEquals(List(8) { 1000 }, List(8) { pull() })
        loseNext = true
        playback.play(1, packet(1), true) // the burst's last packet
        scheduler.runUntilIdle()
        assertTrue(List(3) { playback.pull(out) }.any { it and PULLED_BURST_END != 0 })
    }

    @Test
    fun `a terminator on a packet that fails to decode still ends the burst`() {
        packets(4)
        scheduler.runUntilIdle()
        assertEquals(List(8) { 1000 }, List(8) { pull() })
        playback.play(1, byteArrayOf(THROW), true) // the burst's last packet, as Mumble clients send it
        scheduler.runUntilIdle()
        assertTrue(List(3) { playback.pull(out) }.any { it and PULLED_BURST_END != 0 })
        scheduler.advance(TRACK_IDLE_MS / 2)
        packets(1) // a re-key, on a fresh decoder
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a new start wait")
    }

    @Test
    fun `a burst's last packet brings the audio its decoder still held, not the speaker's next burst`() {
        packets(2)
        scheduler.runUntilIdle()
        holdNext = true
        playback.play(1, packet(1), true) // the burst's last packet: the codec holds its audio
        assertEquals(6, pullFor(200).count { it == 1000 }, "every frame of the burst")
        packets(3, level = 2) // the speaker's next burst
        assertEquals(List(6) { 2000 }, pullFor(200).filter { it != 0 }, "its own audio only")
    }

    @Test
    fun `a terminator alone brings the audio the speaker's decoder still held`() {
        packets(2)
        scheduler.runUntilIdle()
        holdNext = true
        packets(1) // the codec holds this one's audio
        playback.play(1, ByteArray(0), true)
        assertEquals(6, pullFor(200).count { it == 1000 }, "the third frame too")
        assertEquals(3, decodes, "and no concealment")
    }

    @Test
    fun `audio a decoder still held when its burst lost its terminator is dropped at the stale gap`() {
        holdNext = true
        packets(1) // the burst's one packet, its audio still in the codec, and the terminator never comes
        assertEquals(List(20) { 0 }, pullFor(200))
        scheduler.advance(TRACK_IDLE_MS)
        packets(3, level = 2)
        assertEquals(List(6) { 2000 }, pullFor(200).filter { it != 0 }, "nothing of the burst before the gap")
    }

    @Test
    fun `a terminator alone after a stale gap plays nothing a decoder held from before it`() {
        holdNext = true
        packets(1) // the burst's one packet, its audio still in the codec, and the terminator never comes
        assertEquals(List(20) { 0 }, pullFor(200))
        scheduler.advance(TRACK_IDLE_MS)
        playback.play(1, ByteArray(0), true) // a press with no audio ends with a terminator alone
        assertEquals(emptyList(), pullFor(200).filter { it != 0 }, "nothing of the burst before the gap")
    }

    @Test
    fun `a drain that fails costs only the audio the decoder held`() {
        drainFails = true
        packets(2)
        playback.play(1, packet(1), true) // the burst's last packet, decoded whole
        assertEquals(6, pullFor(200).count { it == 1000 }, "every frame decoded")
        packets(1, session = 2)
        playback.play(2, ByteArray(0), true) // a terminator alone
        assertEquals(2, pullFor(200).count { it == 1000 })
        assertEquals(4, decodes, "both bursts ended: no concealment")
    }

    @Test
    fun `after a failed sink dropped a playing speaker's audio, its next packet waits a fresh start`() {
        packets(4)
        scheduler.runUntilIdle()
        repeat(8) { pull() } // played out, and asked for concealment
        playback.discard()
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a fresh start wait")
        assertEquals(5, decodes, "no concealment")
    }

    @Test
    fun `new audio tells the sink once per batch of requests`() {
        playback.play(1, packet(1), false)
        playback.play(2, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(1, demands)
        playback.play(1, ByteArray(0), true) // a terminator alone is no audio
        scheduler.runUntilIdle()
        assertEquals(1, demands)
        playback.tone(ShortArray(10)) { _, _ -> }
        scheduler.runUntilIdle()
        assertEquals(2, demands)
    }

    @Test
    fun `a clear in the same batch drops the news of the audio before it`() {
        playback.play(1, packet(1), false)
        playback.clear() // a release with a packet still in flight
        scheduler.runUntilIdle()
        assertEquals(0, demands, "nothing asks for focus after the release")
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(1, demands, "later packets start afresh")
    }

    @Test
    fun `queued is the most audio a speaker or the tone holds`() {
        assertEquals(0, playback.queued())
        packets(4)
        playback.play(2, packet(1), false)
        playback.tone(ShortArray(100)) { _, _ -> }
        scheduler.runUntilIdle()
        assertEquals(4 * FRAME_SAMPLES, playback.queued())
        pull()
        assertEquals(4 * FRAME_SAMPLES - PULL_SAMPLES, playback.queued())
    }

    @Test
    fun `discard drops every speaker's audio and the tone, which is done unplayed`() {
        val done = mutableListOf<String>()
        playback.play(1, packet(1), false)
        playback.play(2, packet(2), false)
        playback.tone(ShortArray(FRAME_SAMPLES) { 5 }) { played, queuedMs -> done += "$played $queuedMs" }
        scheduler.runUntilIdle()
        playback.discard()
        assertEquals(listOf("false 0"), done)
        assertEquals(0, playback.queued())
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(0, pull())
        assertEquals(2, built.count { !it.closed }, "the decoders stay")
    }

    @Test
    fun `a decoder that fails to build mutes only its session`() {
        buildFails = 1
        playback.play(1, packet(1), false) // no decoder for session 1
        playback.play(2, packet(2), false)
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(1, built.size)
        assertEquals(2000, pull())
        scheduler.advance(DECODER_IDLE_MS - 1 - CUSHION_START_MS)
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(1, built.size, "still muted: no new decoder")
        scheduler.advance(1)
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(2, built.size, "unmuted after DECODER_IDLE_MS")
    }

    @Test
    fun `a flood of bad packets costs a few decoders and one warning while another speaker plays on`() {
        Log.lines.clear()
        val window = (DECODER_IDLE_MS / FRAME_MS).toInt()
        val heard = mutableListOf<Int>()
        repeat(window) {
            playback.play(1, byteArrayOf(THROW), false)
            playback.play(2, packet(2), false)
            heard += pullFor(FRAME_MS.toLong())
        }
        val session1Builds = built.size - 1 // session 2 keeps its one decoder
        assertTrue(session1Builds <= DECODE_FAILURES_MAX + 1, "session 1 built $session1Builds decoders")
        assertEquals(1, built.count { !it.closed }, "only session 2's decoder is open")
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: a speaker's decoder keeps failing") })
        assertTrue(Log.lines.none { it.contains("corrupt packet") }, "no exception text per packet")
        assertTrue(heard.count { it == 2000 } >= 2 * (window - 3), "session 2 played ${heard.count { it == 2000 }} pulls")
        assertTrue(heard.all { it == 0 || it == 2000 }, "nothing of session 1 reached the mix")
        // The mute ends: the next bad packet is decoded, and fails, with a fresh decoder.
        scheduler.advance(FRAME_MS.toLong() * DECODE_FAILURES_MAX)
        playback.play(1, byteArrayOf(THROW), false)
        scheduler.runUntilIdle()
        assertEquals(session1Builds + 2, built.size)
    }

    @Test
    fun `bad packets between good ones cannot rebuild a decoder per packet`() {
        Log.lines.clear()
        val window = (DECODER_IDLE_MS / FRAME_MS).toInt()
        val heard = mutableListOf<Int>()
        repeat(window) { i ->
            playback.play(1, if (i % 2 == 0) byteArrayOf(THROW) else packet(1), false)
            playback.play(2, packet(2), false)
            heard += pullFor(FRAME_MS.toLong())
        }
        val session1Builds = built.size - 1 // session 2 keeps its one decoder
        assertTrue(session1Builds <= DECODE_FAILURES_MAX, "session 1 built $session1Builds decoders in 30 s")
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: a speaker's decoder keeps failing") })
        assertTrue(heard.count { it != 0 } >= 2 * (window - 3), "session 2 played ${heard.count { it != 0 }} pulls")
    }

    @Test
    fun `failures further apart than DECODER_IDLE_MS never add up to a mute`() {
        repeat(DECODE_FAILURES_MAX * 2) {
            playback.play(1, byteArrayOf(THROW), false)
            scheduler.advance(DECODER_IDLE_MS)
        }
        playback.play(1, packet(1), false)
        assertEquals(List(5) { 0 } + listOf(1000, 1000, 0), pullFor(80), "never muted")
        scheduler.advance(DECODER_IDLE_MS)
        assertEquals(0, scheduler.queued, "the failure counts expired with the decoder")
    }

    @Test
    fun `one bad packet only replaces the decoder`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        playback.play(1, byteArrayOf(THROW), false)
        scheduler.runUntilIdle()
        assertTrue(built.single().closed)
        playback.play(1, packet(1), false)
        assertEquals(4, pullFor(100).count { it == 1000 }, "both frames, on a fresh decoder")
        assertEquals(2, built.size, "no mute")
    }

    @Test
    fun `a terminator alone plays nothing and builds nothing`() {
        playback.play(1, ByteArray(0), true)
        assertEquals(listOf(0, 0, 0), pullFor(30))
        assertTrue(built.isEmpty())
        assertEquals(0, demands)
    }

    @Test
    fun `10,000 posts while the playback thread is stuck never pass PLAY_QUEUE_MAX`() {
        repeat(10_000) { playback.play(1, packet(1), false) }
        assertEquals(PLAY_QUEUE_MAX, playback.waiting)
        scheduler.runUntilIdle()
        assertEquals(0, playback.waiting)
        assertEquals(PLAY_QUEUE_MAX, decodes)
    }

    @Test
    fun `10,000 posts to a slow decoder on a real thread never pass PLAY_QUEUE_MAX`() {
        val thread = Executors.newSingleThreadScheduledExecutor()
        val maxWaiting = AtomicInteger()
        lateinit var slow: AudioPlayback
        slow =
            AudioPlayback(
                newDecoder = {
                    object : OpusDecoder {
                        override fun decode(opus: ByteArray): ShortArray {
                            maxWaiting.accumulateAndGet(slow.waiting, ::maxOf)
                            Thread.sleep(0, 200_000)
                            return ShortArray(FRAME_SAMPLES)
                        }

                        override fun drain() = ShortArray(0)

                        override fun close() = Unit
                    }
                },
                now = { System.nanoTime() / 1_000_000 },
                schedule = thread.delayed(),
                trackOpen = { false },
                demand = {},
                halfDuplex = { false },
                drained = {},
            )
        repeat(10_000) {
            slow.play(1, packet(1), false)
            maxWaiting.accumulateAndGet(slow.waiting, ::maxOf)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (slow.waiting > 0 && System.nanoTime() < deadline) Thread.sleep(1)
        thread.shutdownNow()
        assertTrue(thread.awaitTermination(30, TimeUnit.SECONDS))
        assertTrue(maxWaiting.get() <= PLAY_QUEUE_MAX, "waiting peaked at ${maxWaiting.get()}")
        assertEquals(0, slow.waiting)
    }

    @Test
    fun `the writer takes every sample the playback thread queues at most once, on their own threads`() {
        val play = Executors.newSingleThreadScheduledExecutor()
        val tries = AtomicInteger() // concealments, each spent at once: a fade out, then a fade in as it resumes
        val p =
            AudioPlayback(
                newDecoder = {
                    object : OpusDecoder {
                        override fun decode(opus: ByteArray): ShortArray {
                            if (opus.size > 1) return ShortArray(FRAME_SAMPLES) { 1000 }
                            tries.incrementAndGet()
                            return ShortArray(0)
                        }

                        override fun drain() = ShortArray(0)

                        override fun close() = Unit
                    }
                },
                now = { System.nanoTime() / 1_000_000 },
                schedule = play.delayed(),
                trackOpen = { false }, // so no trim drops a sample the writer fell behind on
                demand = {},
                halfDuplex = { false },
                drained = {},
            )
        val taken = AtomicLong()
        val sent = AtomicBoolean()
        val writer =
            thread(name = "writer") {
                val buffer = ShortArray(PULL_SAMPLES)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (!(sent.get() && p.waiting == 0 && p.queued() == 0) && System.nanoTime() < deadline) {
                    if (!sent.get() && p.queued() < 3 * FRAME_SAMPLES) { // keeps pace with the packets, mostly
                        Thread.yield()
                        continue
                    }
                    p.pull(buffer)
                    taken.addAndGet(buffer.sumOf { it.toLong() } / 1000)
                }
            }
        val behind = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        repeat(STRESS_PACKETS) {
            while (p.waiting > PLAY_QUEUE_MAX / 2) { // none dropped at the queue's bound
                assertTrue(System.nanoTime() < behind, "the playback thread stayed behind for 30 s")
                Thread.sleep(1)
            }
            p.play(1 + it % 3, packet(1), false) // three speakers, so the queues grow, wrap, and now and then run short
            if (it % 50 == 0) Thread.sleep(1)
        }
        for (session in 1..3) p.play(session, ByteArray(0), true)
        sent.set(true)
        writer.join(35_000)
        play.shutdownNow()
        val lost = STRESS_SAMPLES - taken.get()
        assertTrue(lost >= 0, "none twice: ${taken.get()} of $STRESS_SAMPLES taken")
        assertTrue(lost <= 2L * FADE_SAMPLES * tries.get(), "$lost lost, against ${tries.get()} fades each way")
    }

    @Test
    fun `a full queue warns once per WARN_EVERY_MS`() {
        Log.lines.clear()
        repeat(PLAY_QUEUE_MAX + 3) { playback.play(1, packet(1), false) }
        scheduler.advance(WARN_EVERY_MS - 1) // the packets are taken, so drop more
        repeat(PLAY_QUEUE_MAX + 1) { playback.play(1, packet(1), false) }
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: playback queue full") })
        scheduler.advance(1)
        repeat(PLAY_QUEUE_MAX + 1) { playback.play(1, packet(1), false) }
        assertEquals(2, Log.lines.count { it.startsWith("W/ODVoice: playback queue full") })
    }

    @Test
    fun `a speaker's decoded backlog is capped, the oldest audio going first`() {
        // The writer is not pulling while one speaker floods: past the cap, the oldest audio goes.
        repeat(PLAY_QUEUE_MAX) { playback.play(1, packet(1 + it / 128), false) }
        scheduler.runUntilIdle()
        assertEquals(SPEAKER_BACKLOG_SAMPLES, playback.queued())
        val heard = pullFor(SPEAKER_BACKLOG_SAMPLES / PULL_SAMPLES * 10L + 100)
        assertEquals(SPEAKER_BACKLOG_SAMPLES / PULL_SAMPLES, heard.count { it != 0 })
        val kept = SPEAKER_BACKLOG_SAMPLES / FRAME_SAMPLES
        assertEquals(kept - 128, heard.count { it == 1000 } / 2, "the oldest frames, all of level 1, went")
        assertEquals(128, heard.count { it == 2000 } / 2)
    }

    @Test
    fun `a playing speaker past its level drops the quiet chunks inside a pause, never voice`() {
        packets(2)
        packets(6, level = 0) // a radio hold: 200 ms at once, the talker silent in the middle
        packets(2, level = 2)
        scheduler.runUntilIdle()
        val heard = List(20) { pull() }
        // The pause's first chunk plays; then, past its level and two pulls, 50 ms of the pause goes.
        assertEquals(List(4) { 1000 } + List(7) { 0 } + List(4) { 2000 } + List(5) { 0 }, heard)
    }

    @Test
    fun `a stop between voiced frames is never dropped`() {
        packets(3)
        packets(1, level = 0) // 20 ms, two quiet chunks with voice on either side
        packets(6)
        scheduler.runUntilIdle()
        assertEquals(List(6) { 1000 } + listOf(0, 0) + List(12) { 1000 }, List(20) { pull() })
    }

    @Test
    fun `warm audio more than CUT_ABOVE_MS past the level is cut down to it`() {
        trackOpen = true
        packets(4)
        scheduler.runUntilIdle()
        assertEquals(1000, pull())
        val level = CUSHION_START_MS * SAMPLE_RATE_HZ / 1000 + FRAME_SAMPLES
        val bound = level + CUT_ABOVE_MS * SAMPLE_RATE_HZ / 1000
        packets((bound - playback.queued()) / FRAME_SAMPLES, level = 3) // a stall's packets, all at once
        scheduler.runUntilIdle()
        assertTrue(playback.queued() <= bound, "at the bound: nothing cut yet")
        packets(1, level = 3)
        scheduler.runUntilIdle()
        assertEquals(level, playback.queued(), "down to its level, the newest audio kept")
        playback.pull(out)
        assertEquals(1000, out[0].toInt(), "the cut fades from the audio that would have played next")
        assertTrue(out.take(FADE_SAMPLES).zipWithNext().all { (a, b) -> b >= a }, "a 5 ms ramp, no step")
        assertTrue(out.drop(FADE_SAMPLES).all { it.toInt() == 3000 })
    }

    @Test
    fun `audio that came before the track played is never cut, and a speaker's next burst is cut again`() {
        packets(CUT_ABOVE_MS / FRAME_MS + 10) // 1.2 s while no track played: a cold start
        scheduler.runUntilIdle()
        trackOpen = true
        packets(1)
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        val cold = CUT_ABOVE_MS / FRAME_MS + 11
        assertEquals(cold * FRAME_SAMPLES, playback.queued(), "nothing cut")
        assertEquals(2 * cold, List(2 * cold + 10) { pull() }.count { it == 1000 }, "every cold frame")
        packets(4) // its next burst comes while the track plays
        scheduler.runUntilIdle()
        pull()
        packets(CUT_ABOVE_MS / FRAME_MS + 1)
        scheduler.runUntilIdle()
        assertEquals(CUSHION_START_MS * SAMPLE_RATE_HZ / 1000 + FRAME_SAMPLES, playback.queued(), "cut")
    }

    @Test
    fun `half-duplex takes the speakers' audio and plays none of it, telling how much, and a tone still plays`() {
        packets(4)
        scheduler.runUntilIdle()
        assertEquals(1000, pull())
        halfDuplex = true
        assertEquals(0, pull(), "taken, not heard")
        assertEquals(4 * FRAME_SAMPLES - 2 * PULL_SAMPLES, playback.queued(), "its schedule went on")
        playback.tone(ShortArray(PULL_SAMPLES) { 7 }) { _, _ -> }
        scheduler.runUntilIdle()
        assertEquals(7, pull())
        halfDuplex = false
        assertEquals(1000, pull())
        assertEquals(listOf(PULL_SAMPLES, PULL_SAMPLES), drained, "each muted pull tells what it took, and only those")
    }

    @Test
    fun `a tone plays at once over the voice, and is done once the write of its last sample returned`() {
        val done = mutableListOf<String>()
        playback.tone(ShortArray(PULL_SAMPLES + 10) { 100 }) { played, queuedMs -> done += "$played $queuedMs" }
        packets(4)
        scheduler.runUntilIdle()
        assertEquals(PULLED_AUDIBLE, playback.pull(out), "no start wait for the tone; the voice holds its level")
        assertTrue(out.all { it.toInt() == 1100 })
        assertEquals(PULLED_AUDIBLE or PULLED_TONE_END, playback.pull(out))
        assertContentEquals(ShortArray(10) { 1100 }, out.copyOf(10))
        assertTrue(out.drop(10).all { it.toInt() == 1000 })
        assertEquals(emptyList(), done, "not before its write returned")
        playback.toneWritten(true, 37)
        assertEquals(listOf("true 37"), done)
        playback.toneWritten(true, 0)
        assertEquals(1, done.size)
    }

    @Test
    fun `an empty tone ends at the first pull, which plays nothing`() {
        var done = 0
        playback.tone(ShortArray(0)) { _, _ -> done++ }
        scheduler.runUntilIdle()
        assertEquals(PULLED_TONE_END, playback.pull(out))
        playback.toneWritten(true, 0)
        assertEquals(1, done)
        assertEquals(0, playback.pull(out))
    }

    @Test
    fun `a cancelled tone stops and never reports done`() {
        var done = 0
        val cancel = playback.tone(ShortArray(FRAME_SAMPLES * 10) { 100 }) { _, _ -> done++ }
        scheduler.runUntilIdle()
        assertEquals(100, pull())
        cancel()
        scheduler.runUntilIdle()
        assertEquals(List(20) { 0 }, pullFor(200))
        playback.toneWritten(true, 0)
        assertEquals(0, done)
    }

    @Test
    fun `a newer tone replaces an older one`() {
        val calls = mutableListOf<String>()
        playback.tone(ShortArray(PULL_SAMPLES) { 1 }) { _, _ -> calls += "old" }
        playback.tone(ShortArray(PULL_SAMPLES) { 2 }) { _, _ -> calls += "new" }
        scheduler.runUntilIdle()
        assertEquals(2, pull())
        playback.toneWritten(true, 0)
        assertEquals(listOf("new"), calls)
    }

    @Test
    fun `clear closes every decoder, drops queued audio and the tone, and stops the timers`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        var done = 0
        playback.tone(ShortArray(FRAME_SAMPLES) { 1 }) { _, _ -> done++ }
        playback.clear()
        assertEquals(List(10) { 0 }, pullFor(100))
        assertTrue(built.single().closed)
        assertEquals(0, done)
        assertEquals(0, scheduler.queued)
    }

    private companion object {
        const val THROW: Byte = 0x7F
        const val PACKETS = 50
        const val STRESS_PACKETS = 3_000
        const val STRESS_SAMPLES = STRESS_PACKETS.toLong() * FRAME_SAMPLES
    }
}
