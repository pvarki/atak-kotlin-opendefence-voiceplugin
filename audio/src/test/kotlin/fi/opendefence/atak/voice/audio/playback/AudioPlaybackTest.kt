// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.OpusDecoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Playback without a device: decoders are fakes whose first payload byte is the PCM level they decode to, and the
 * playback thread is a manual scheduler, so its clock and the frame clock move only when the test says so.
 */
class AudioPlaybackTest {
    private val scheduler = ManualScheduler()
    private val written = mutableListOf<ShortArray>()
    private val built = mutableListOf<FakeDecoder>()
    private var buildFails = 0
    private var decodes = 0

    private inner class FakeDecoder : OpusDecoder {
        var closed = false

        override fun decode(opus: ByteArray): ShortArray {
            decodes++
            check(opus[0] != THROW) { "corrupt packet" }
            return ShortArray(FRAME_SAMPLES) { (opus[0] * 1000).toShort() }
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
            write = { written += it },
            now = { scheduler.now },
            schedule = scheduler.delayed(),
            trackOpen = { false },
        )

    private fun packet(level: Int) = byteArrayOf(level.toByte())

    private fun ShortArray.isLevel(level: Int) = all { it.toInt() == level }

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
        scheduler.advance(FRAME_MS.toLong())
        assertEquals(1, written.size, "four speakers make one frame")
        assertTrue(written[0].all { it == Short.MAX_VALUE })
        playback.play(1, packet(-30), false)
        playback.play(2, packet(-30), false)
        playback.play(3, packet(3), false)
        scheduler.advance(FRAME_MS.toLong())
        assertTrue(written[1].all { it == Short.MIN_VALUE })
        playback.play(1, packet(1), false)
        playback.play(2, packet(2), false)
        scheduler.advance(FRAME_MS.toLong())
        assertTrue(written[2].isLevel(3000))
        assertEquals(3, written.size)
    }

    @Test
    fun `two speakers whose packets interleave are summed at the frame rate`() {
        // Each speaker sends one 20 ms packet every 20 ms, the second 10 ms after the first, for one second.
        repeat(PACKETS) {
            playback.play(1, packet(1), false)
            scheduler.advance(FRAME_MS / 2L)
            playback.play(2, packet(2), false)
            scheduler.advance(FRAME_MS / 2L)
        }
        assertEquals(PACKETS, written.size, "one frame per 20 ms, never more")
        assertEquals(PACKETS - 1, written.count { it.isLevel(3000) }, "every frame but the first holds both speakers")
        scheduler.advance(1_000)
        assertEquals(PACKETS + 1, written.size, "the second speaker's last packet plays alone, then the clock stops")
        assertTrue(written.first().isLevel(1000))
        assertTrue(written.last().isLevel(2000))
        assertEquals(1, scheduler.queued, "only the decoder expiry is left")
    }

    @Test
    fun `a decoder that fails to build mutes only its session`() {
        buildFails = 1
        playback.play(1, packet(1), false) // no decoder for session 1
        playback.play(2, packet(2), false)
        scheduler.advance(FRAME_MS.toLong())
        assertEquals(1, built.size)
        assertTrue(written.single().isLevel(2000))
        scheduler.advance(DECODER_IDLE_MS - 1 - FRAME_MS)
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
        repeat(window) {
            playback.play(1, byteArrayOf(THROW), false)
            playback.play(2, packet(2), false)
            scheduler.advance(FRAME_MS.toLong())
        }
        val session1Builds = built.size - 1 // session 2 keeps its one decoder
        assertTrue(session1Builds <= DECODE_FAILURES_MAX + 1, "session 1 built $session1Builds decoders")
        assertEquals(1, built.count { !it.closed }, "only session 2's decoder is open")
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: a speaker's decoder keeps failing") })
        assertTrue(Log.lines.none { it.contains("corrupt packet") }, "no exception text per packet")
        assertTrue(written.size >= window - 1, "session 2 played ${written.size} of $window frames")
        assertTrue(written.all { it.isLevel(2000) }, "nothing of session 1 reached the mix")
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
        repeat(window) { i ->
            playback.play(1, if (i % 2 == 0) byteArrayOf(THROW) else packet(1), false)
            playback.play(2, packet(2), false)
            scheduler.advance(FRAME_MS.toLong())
        }
        val session1Builds = built.size - 1 // session 2 keeps its one decoder
        assertTrue(session1Builds <= DECODE_FAILURES_MAX, "session 1 built $session1Builds decoders in 30 s")
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: a speaker's decoder keeps failing") })
        assertTrue(written.size >= window - 1, "session 2 played ${written.size} of $window frames")
    }

    @Test
    fun `failures further apart than DECODER_IDLE_MS never add up to a mute`() {
        repeat(DECODE_FAILURES_MAX * 2) {
            playback.play(1, byteArrayOf(THROW), false)
            scheduler.advance(DECODER_IDLE_MS)
        }
        playback.play(1, packet(1), false)
        scheduler.advance(FRAME_MS * 3L)
        assertTrue(written.single().isLevel(1000), "never muted")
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
        scheduler.advance(FRAME_MS * 3L)
        assertEquals(2, built.size, "a fresh decoder, no mute")
        assertEquals(2, written.size)
    }

    @Test
    fun `a terminator alone plays nothing and builds nothing`() {
        playback.play(1, ByteArray(0), true)
        scheduler.advance(FRAME_MS.toLong())
        assertTrue(built.isEmpty())
        assertTrue(written.isEmpty())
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

                        override fun close() = Unit
                    }
                },
                write = {},
                now = { System.nanoTime() / 1_000_000 },
                schedule = { ms, task ->
                    val future = thread.schedule(task, ms, TimeUnit.MILLISECONDS)
                    val cancel: () -> Unit = { future.cancel(false) }
                    cancel
                },
                trackOpen = { false },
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
    fun `a full queue warns once per DROP_WARN_EVERY_MS`() {
        Log.lines.clear()
        repeat(PLAY_QUEUE_MAX + 3) { playback.play(1, packet(1), false) }
        scheduler.advance(DROP_WARN_EVERY_MS - 1) // the packets are taken, so drop more
        repeat(PLAY_QUEUE_MAX + 1) { playback.play(1, packet(1), false) }
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: playback queue full") })
        scheduler.advance(1)
        repeat(PLAY_QUEUE_MAX + 1) { playback.play(1, packet(1), false) }
        assertEquals(2, Log.lines.count { it.startsWith("W/ODVoice: playback queue full") })
    }

    @Test
    fun `a speaker's decoded backlog is capped`() {
        // The thread is stuck while one speaker floods: past the cap, the oldest audio goes.
        repeat(PLAY_QUEUE_MAX) { playback.play(1, packet(1), false) }
        scheduler.advance(DECODER_IDLE_MS / 10)
        assertEquals(SPEAKER_BACKLOG_SAMPLES / FRAME_SAMPLES, written.size)
    }

    @Test
    fun `a tone plays at once, mixes over voice and reports done after its last sample`() {
        var done = 0
        playback.tone(ShortArray(FRAME_SAMPLES + 10) { 100 }) { done++ }
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        assertEquals(1, written.size, "the tone needs no jitter buffer")
        assertTrue(written[0].isLevel(100))
        scheduler.advance(FRAME_MS.toLong())
        assertEquals(2, written.size)
        assertContentEquals(ShortArray(10) { 1100 }, written[1].copyOf(10))
        assertTrue(written[1].drop(10).all { it.toInt() == 1000 })
        assertEquals(1, done)
    }

    @Test
    fun `an empty tone reports done without writing`() {
        var done = 0
        playback.tone(ShortArray(0)) { done++ }
        scheduler.advance(FRAME_MS * 3L)
        assertEquals(1, done)
        assertTrue(written.isEmpty())
        assertEquals(0, scheduler.queued, "the frame clock stopped")
    }

    @Test
    fun `a cancelled tone stops and never reports done`() {
        var done = 0
        val cancel = playback.tone(ShortArray(FRAME_SAMPLES * 10) { 100 }) { done++ }
        cancel()
        scheduler.advance(FRAME_MS * 10L)
        assertTrue(written.isEmpty())
        assertEquals(0, done)
    }

    @Test
    fun `a newer tone replaces an older one`() {
        val calls = mutableListOf<String>()
        playback.tone(ShortArray(FRAME_SAMPLES) { 1 }) { calls += "old" }
        playback.tone(ShortArray(FRAME_SAMPLES) { 2 }) { calls += "new" }
        scheduler.advance(FRAME_MS * 3L)
        assertEquals(listOf("new"), calls)
        assertTrue(written.single().isLevel(2))
    }

    @Test
    fun `clear closes every decoder, drops queued audio and the tone, and stops the timers`() {
        playback.play(1, packet(1), false)
        scheduler.runUntilIdle()
        var done = 0
        playback.tone(ShortArray(FRAME_SAMPLES) { 1 }) { done++ }
        playback.clear()
        scheduler.advance(FRAME_MS * 3L)
        assertTrue(built.single().closed)
        assertTrue(written.isEmpty())
        assertEquals(0, done)
        assertEquals(0, scheduler.queued)
    }

    private companion object {
        const val THROW: Byte = 0x7F
        const val PACKETS = 50
    }
}
