// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.WARN_EVERY_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Playback without a device: decoders are fakes whose first payload byte is the PCM level they decode to (with
 * [holdNext], as MediaCodec may, the next decode puts out nothing, and that decoder's next decode or drain the audio
 * held; with [loseNext] the next packet's audio never comes out), the playback thread is a manual scheduler, and the
 * test pulls the mix as the writer would, 10 ms at a time.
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
    private val out = ShortArray(PULL_SAMPLES)

    private inner class FakeDecoder : OpusDecoder {
        var closed = false
        private var held = ShortArray(0)

        override fun decode(opus: ByteArray): ShortArray {
            decodes++
            check(opus[0] != THROW) { "corrupt packet" }
            if (loseNext) return ShortArray(0).also { loseNext = false }
            val pcm = held + ShortArray(FRAME_SAMPLES) { (opus[0] * 1000).toShort() }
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
        )

    private fun packet(level: Int) = byteArrayOf(level.toByte())

    /** [n] packets of [level] from [session] at once. */
    private fun packets(
        n: Int,
        level: Int = 1,
        session: Int = 1,
    ) = repeat(n) { playback.play(session, packet(level), false) }

    /** One pull's first sample, every sample of these tests' pulls being the same: 0 for silence. */
    private fun pull(): Int {
        playback.pull(out)
        return out[0].toInt()
    }

    /** Pulls for [ms], 10 ms of the clock before each. */
    private fun pullFor(ms: Long): List<Int> =
        List((ms / 10).toInt()) {
            scheduler.advance(10)
            pull()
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
        assertEquals(listOf(true, true), built.map { it.closed })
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
        heard += pullFor(100)
        val audible = heard.filter { it != 0 }
        assertEquals(listOf(1000) + List(2 * PACKETS - 1) { 3000 } + listOf(2000), audible)
        assertEquals(1, scheduler.queued, "only the decoder expiry is left")
    }

    @Test
    fun `a speaker starts once it holds the cushion of audio, or once the cushion's time passed since its first packet`() {
        assertEquals(CUSHION_START_MS, playback.cushion)
        packets(2)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "40 ms held, too early")
        scheduler.advance(CUSHION_START_MS - 1L)
        assertEquals(0, pull())
        scheduler.advance(1)
        assertEquals(1000, pull(), "the cushion's time passed")
        packets(CUSHION_START_MS / FRAME_MS, level = 2, session = 2)
        scheduler.runUntilIdle()
        assertEquals(3000, pull(), "the cushion of audio: at once")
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
    fun `a speaker that runs dry mid-burst plays silence and resumes as soon as its audio comes, with no new wait`() {
        packets(3)
        scheduler.runUntilIdle()
        assertEquals(List(6) { 1000 }, List(6) { pull() })
        assertEquals(listOf(0, 0), List(2) { pull() }, "dry: silence")
        assertEquals(CUSHION_START_MS, playback.cushion, "not counted before its audio comes")
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(1000, pull(), "at once")
        assertEquals(70, playback.cushion)
    }

    @Test
    fun `the cushion rises at each dry run mid-burst and falls after each clean burst, within its bounds, for good`() {
        // One speaker runs dry 20 times in one burst: the cushion stops at its top.
        packets(3)
        repeat(20) {
            scheduler.runUntilIdle()
            repeat(8) { pull() } // 60 ms played, 20 of them dry
            packets(1)
        }
        scheduler.runUntilIdle()
        assertEquals(150, playback.cushion)
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        repeat(10) { pull() }
        assertEquals(150, playback.cushion, "a burst that ran dry lowers nothing")
        // A minute of silence later, the writer pulling all along, the next burst still waits the cushion learned.
        pullFor(60_000)
        packets(1, session = 3)
        playback.play(3, ByteArray(0), true)
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_MAX_MS - 1L)
        assertEquals(0, pull())
        scheduler.advance(1)
        assertEquals(1000, pull())
        pull()
        pull()
        // Clean bursts from another speaker, a minute apart: each lowers it, the gap nothing, down to the floor.
        repeat(100) {
            scheduler.advance(60_000)
            packets(3, session = 2)
            playback.play(2, ByteArray(0), true)
            pullFor(300)
            if (it == 0) assertEquals(CUSHION_MAX_MS - 2 * CUSHION_DOWN_MS, playback.cushion)
        }
        assertEquals(20, playback.cushion)
        playback.clear()
        scheduler.runUntilIdle()
        assertEquals(CUSHION_MIN_MS, playback.cushion, "kept for the service's life")
    }

    @Test
    fun `a burst that ran dry lowers nothing, and the speaker's next clean burst lowers the cushion again`() {
        packets(3)
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        packets(1)
        scheduler.runUntilIdle()
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        repeat(4) { pull() }
        assertEquals(70, playback.cushion)
        packets(3)
        playback.play(1, ByteArray(0), true)
        pullFor(300)
        assertEquals(68, playback.cushion)
    }

    @Test
    fun `a dry run left open by a lost terminator does not count in the speaker's next burst`() {
        packets(3)
        scheduler.runUntilIdle()
        repeat(8) { pull() } // dry, and the terminator never comes
        scheduler.advance(TRACK_IDLE_MS)
        packets(1)
        scheduler.runUntilIdle()
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "a clean burst, no dry run")
    }

    @Test
    fun `a burst that played out reports its end in the pull that took its last audio`() {
        packets(3)
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_START_MS.toLong()) // past the start wait
        val flags = List(8) { playback.pull(out) }
        assertEquals(1, flags.count { it and PULLED_BURST_END != 0 })
        val silentFrom = flags.indexOfFirst { it and PULLED_AUDIBLE == 0 }
        assertEquals(silentFrom - 1, flags.indexOfFirst { it and PULLED_BURST_END != 0 }, "with its last audio")
    }

    @Test
    fun `a dry run, or another speaker playing or waiting, is no burst's end`() {
        packets(3) // no terminator: running dry is no end
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_START_MS.toLong())
        assertTrue(List(8) { playback.pull(out) }.none { it and PULLED_BURST_END != 0 })
        packets(30, session = 2) // a second speaker
        packets(2) // the first speaker's next burst, ended at once
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        scheduler.advance(CUSHION_START_MS.toLong())
        assertTrue(List(8) { playback.pull(out) }.none { it and PULLED_BURST_END != 0 }, "the second speaker plays on")
    }

    @Test
    fun `a terminator that comes behind the last audio is no dry run`() {
        packets(3)
        scheduler.runUntilIdle()
        repeat(8) { pull() } // played out, and dry before the terminator came
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        pull()
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "a clean burst")
    }

    @Test
    fun `a packet TRACK_IDLE_MS after its speaker's last begins a new burst with its own start wait`() {
        packets(3) // a burst whose terminator never comes
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.advance(TRACK_IDLE_MS)
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a new start wait, not a resumed dry run")
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion)
        scheduler.advance(CUSHION_START_MS.toLong())
        assertEquals(1000, pull())
    }

    @Test
    fun `a burst after one that lost its terminator waits its own start, though its first packet puts out nothing`() {
        packets(3) // a burst whose terminator never comes
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.advance(TRACK_IDLE_MS)
        holdNext = true
        packets(1)
        scheduler.runUntilIdle()
        packets(1) // both frames
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a new start wait, not a resumed dry run")
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion)
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(1000, pull(), "the cushion of audio")
    }

    @Test
    fun `a burst after one that lost its terminator waits its own start, though its first packet fails to decode`() {
        packets(3) // a burst whose terminator never comes
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.advance(TRACK_IDLE_MS)
        playback.play(1, byteArrayOf(THROW), false)
        packets(1) // on a fresh decoder
        scheduler.runUntilIdle()
        assertEquals(2, built.size)
        assertEquals(0, pull(), "a new start wait, not a resumed dry run")
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion)
    }

    @Test
    fun `a burst that lost its terminator counts once its speaker's next burst begins, unless it ran dry`() {
        packets(3) // played out without a dry run, and the terminator never comes
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        assertEquals(CUSHION_START_MS, playback.cushion, "its end is not known yet")
        scheduler.advance(TRACK_IDLE_MS)
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "counted at the next burst's first audio")
        scheduler.advance(CUSHION_START_MS.toLong())
        repeat(4) { pull() } // this burst runs dry before its last packet
        packets(1)
        scheduler.runUntilIdle()
        repeat(4) { pull() } // and loses its terminator too
        val ranDry = CUSHION_START_MS - CUSHION_DOWN_MS + CUSHION_UP_MS
        assertEquals(ranDry, playback.cushion)
        scheduler.advance(TRACK_IDLE_MS)
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(ranDry, playback.cushion, "a burst that ran dry lowers nothing")
    }

    @Test
    fun `a burst begun by a stale gap counts its own dry runs and resumes them with no new wait`() {
        packets(3) // a burst whose terminator never comes
        scheduler.runUntilIdle()
        repeat(8) { pull() }
        scheduler.advance(TRACK_IDLE_MS)
        packets(3) // the cushion of audio: it starts at once
        scheduler.runUntilIdle()
        assertEquals(List(6) { 1000 } + listOf(0, 0), List(8) { pull() }, "dry before its burst is over")
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(1000, pull(), "resumed at once")
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS + CUSHION_UP_MS, playback.cushion, "the dry run counted")
    }

    @Test
    fun `a burst that begins while its speaker's last one still plays carries on with no start wait, and that one counts`() {
        packets(5)
        playback.play(1, ByteArray(0), true)
        scheduler.runUntilIdle()
        assertEquals(List(8) { 1000 }, List(8) { pull() }) // 20 ms of it left
        packets(1, level = 2) // the speaker's next burst
        scheduler.runUntilIdle()
        assertEquals(listOf(1000, 1000, 2000, 2000), List(4) { pull() })
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "the last burst played out without a dry run")
    }

    @Test
    fun `a terminator after the writer's last pull counts its burst, though the next burst begins first`() {
        packets(3)
        scheduler.runUntilIdle()
        assertEquals(List(6) { 1000 }, List(6) { pull() }) // played out, no dry run
        playback.play(1, ByteArray(0), true)
        packets(1) // a re-key before the writer pulls again
        scheduler.runUntilIdle()
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion)
        assertEquals(0, pull(), "its own start wait")
    }

    @Test
    fun `a terminator on a packet whose audio never comes out still ends the burst`() {
        packets(3)
        scheduler.runUntilIdle()
        assertEquals(List(6) { 1000 }, List(6) { pull() })
        loseNext = true
        playback.play(1, packet(1), true) // the burst's last packet
        scheduler.runUntilIdle()
        pull()
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "a clean burst")
    }

    @Test
    fun `a terminator on a packet that fails to decode still ends the burst`() {
        packets(3)
        scheduler.runUntilIdle()
        assertEquals(List(6) { 1000 }, List(6) { pull() })
        playback.play(1, byteArrayOf(THROW), true) // the burst's last packet, as Mumble clients send it
        scheduler.runUntilIdle()
        pull()
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "a clean burst")
        scheduler.advance(TRACK_IDLE_MS / 2)
        packets(1) // a re-key, on a fresh decoder
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a new start wait, not a resumed dry run")
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion)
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
    fun `a terminator alone brings the audio the speaker's decoder still held, and the wait for it is no dry run`() {
        packets(2)
        scheduler.runUntilIdle()
        holdNext = true
        packets(1) // the codec holds this one's audio
        assertEquals(List(5) { 0 } + List(4) { 1000 } + 0, pullFor(100), "the cushion's wait, two frames, then dry")
        playback.play(1, ByteArray(0), true)
        assertEquals(List(2) { 1000 }, pullFor(100).filter { it != 0 }, "the third frame")
        assertEquals(CUSHION_START_MS - CUSHION_DOWN_MS, playback.cushion, "a clean burst")
    }

    @Test
    fun `audio a decoder still held when its burst lost its terminator is dropped at the stale gap`() {
        packets(2)
        scheduler.runUntilIdle()
        holdNext = true
        packets(1) // the burst's last packet, its audio still in the codec, and the terminator never comes
        assertEquals(4, pullFor(200).count { it == 1000 })
        scheduler.advance(TRACK_IDLE_MS)
        packets(3, level = 2)
        assertEquals(List(6) { 2000 }, pullFor(200).filter { it != 0 }, "nothing of the burst before the gap")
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
        assertEquals(CUSHION_START_MS - 2 * CUSHION_DOWN_MS, playback.cushion, "both bursts ended")
    }

    @Test
    fun `after a failed sink dropped a playing speaker's audio, its next packet waits a fresh start and is no dry run`() {
        packets(3)
        scheduler.runUntilIdle()
        repeat(8) { pull() } // playing, and dry
        playback.discard()
        packets(1)
        scheduler.runUntilIdle()
        assertEquals(0, pull(), "a fresh start wait")
        assertEquals(CUSHION_START_MS, playback.cushion, "no dry run")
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
        packets(3)
        playback.play(2, packet(1), false)
        playback.tone(ShortArray(100)) { _, _ -> }
        scheduler.runUntilIdle()
        assertEquals(3 * FRAME_SAMPLES, playback.queued())
        pull()
        assertEquals(3 * FRAME_SAMPLES - PULL_SAMPLES, playback.queued())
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
        assertTrue(heard.count { it == 2000 } >= 2 * (window - 2), "session 2 played ${heard.count { it == 2000 }} pulls")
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
        assertTrue(heard.count { it != 0 } >= 2 * (window - 2), "session 2 played ${heard.count { it != 0 }} pulls")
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
                schedule = { ms, task ->
                    val future = thread.schedule(task, ms, TimeUnit.MILLISECONDS)
                    val cancel: () -> Unit = { future.cancel(false) }
                    cancel
                },
                trackOpen = { false },
                demand = {},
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
    fun `the writer takes every sample the playback thread queues, each once, on their own threads`() {
        val play = Executors.newSingleThreadScheduledExecutor()
        val p =
            AudioPlayback(
                newDecoder = {
                    object : OpusDecoder {
                        override fun decode(opus: ByteArray) = ShortArray(FRAME_SAMPLES) { 1 }

                        override fun drain() = ShortArray(0)

                        override fun close() = Unit
                    }
                },
                now = { System.nanoTime() / 1_000_000 },
                schedule = { ms, task ->
                    val future = play.schedule(task, ms, TimeUnit.MILLISECONDS)
                    val cancel: () -> Unit = { future.cancel(false) }
                    cancel
                },
                trackOpen = { false }, // so no trim drops a sample the writer fell behind on
                demand = {},
            )
        val taken = AtomicLong()
        val writer =
            thread(name = "writer") {
                val buffer = ShortArray(PULL_SAMPLES)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (taken.get() < STRESS_SAMPLES && System.nanoTime() < deadline) {
                    p.pull(buffer)
                    taken.addAndGet(buffer.sumOf { it.toLong() })
                }
            }
        val behind = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        repeat(STRESS_PACKETS) {
            while (p.waiting > PLAY_QUEUE_MAX / 2) { // none dropped at the queue's bound
                assertTrue(System.nanoTime() < behind, "the playback thread stayed behind for 30 s")
                Thread.sleep(1)
            }
            p.play(1 + it % 3, packet(1), false) // three speakers, so the queues grow, wrap and run dry
            if (it % 50 == 0) Thread.sleep(1)
        }
        writer.join(35_000)
        play.shutdownNow()
        assertEquals(STRESS_SAMPLES, taken.get(), "every sample once: none lost, none twice")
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
    fun `a playing speaker more than the cushion and TRIM_ABOVE_MS behind drops its oldest audio down to the cushion`() {
        trackOpen = true
        packets(3)
        scheduler.runUntilIdle()
        assertEquals(listOf(1000, 1000), List(2) { pull() })
        val keep = CUSHION_START_MS * SAMPLE_RATE_HZ / 1000
        val bound = keep + TRIM_ABOVE_MS * SAMPLE_RATE_HZ / 1000
        packets((bound - 2 * FRAME_SAMPLES) / FRAME_SAMPLES, level = 3) // a stall's packets, all at once
        scheduler.runUntilIdle()
        assertEquals(bound, playback.queued(), "at the bound: nothing dropped yet")
        packets(1, level = 3)
        scheduler.runUntilIdle()
        assertEquals(keep, playback.queued(), "down to the cushion, the newest audio kept")
        playback.pull(out)
        assertEquals(1000, out[0].toInt(), "the cut fades from the audio that would have played next")
        assertTrue(out.take(240).zipWithNext().all { (a, b) -> b >= a }, "a 5 ms ramp, no step")
        assertTrue(out.drop(240).all { it.toInt() == 3000 })
    }

    @Test
    fun `audio that came before the track played is never trimmed, and a speaker that ran empty is trimmed again`() {
        packets(20) // 400 ms while no track played: a cold start
        scheduler.runUntilIdle()
        trackOpen = true
        pull()
        packets(10, level = 2) // the speaker is far past the bound, and keeps playing behind
        scheduler.runUntilIdle()
        val heard = List(300) { pull() }
        assertEquals(20 * 2 - 1, heard.count { it == 1000 }, "every cold frame")
        assertEquals(10 * 2, heard.count { it == 2000 })
        packets(1) // after a dry run, the speaker holds no cold audio
        scheduler.runUntilIdle()
        pull()
        val keep = (CUSHION_START_MS + CUSHION_UP_MS) * SAMPLE_RATE_HZ / 1000 // the dry run grew the cushion
        packets((keep + TRIM_ABOVE_MS * SAMPLE_RATE_HZ / 1000 - PULL_SAMPLES) / FRAME_SAMPLES + 1)
        scheduler.runUntilIdle()
        assertEquals(keep, playback.queued(), "trimmed")
    }

    @Test
    fun `a tone plays at once over the voice, and is done once the write of its last sample returned`() {
        val done = mutableListOf<String>()
        playback.tone(ShortArray(PULL_SAMPLES + 10) { 100 }) { played, queuedMs -> done += "$played $queuedMs" }
        packets(3)
        scheduler.runUntilIdle()
        assertEquals(PULLED_AUDIBLE, playback.pull(out), "no start wait for the tone; the voice holds its cushion")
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
