// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.ManualScheduler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The writer against a simulated device (FakeTrack), its writes driven by step on the test's thread, and on a real
 * thread where parking is the point. The mix is a stand-in: [level] in every sample (0 is silence, and not audible),
 * and the tone's end in pull [toneEndsAt].
 */
class PlayoutTest {
    private val clock = ManualScheduler()
    private val track = FakeTrack(clock)
    private var level: Short = 0
    private var pulls = 0
    private var toneEndsAt = 0
    private val tonesDone = mutableListOf<String>()
    private val idles = mutableListOf<Int>()
    private val failures = mutableListOf<Int>()
    private val threads = mutableListOf<Thread>()

    @AfterTest
    fun joinThreads() = threads.forEach { it.join(5_000) }

    private fun playout(threads: ThreadFactory = NO_THREAD) =
        Playout(
            threads = threads,
            pull = { out ->
                pulls++
                out.fill(level)
                (if (level != 0.toShort()) PULLED_AUDIBLE else 0) or (if (pulls == toneEndsAt) PULLED_TONE_END else 0)
            },
            toneWritten = { played, queuedMs -> tonesDone += "played=$played queued=$queuedMs writes=${track.writes}" },
            idle = { idles += it },
            failed = { failures += it },
        )

    /** Writes for [ms] of the device's time. */
    private fun Playout.writeFor(ms: Long) {
        val until = clock.now + ms
        while (clock.now < until) check(step()) { "the writer stopped" }
    }

    @Test
    fun `no writer thread exists before a track is attached, however long the service is bound`() {
        var made = 0
        val p = playout(ThreadFactory { Thread {}.also { made++ } })
        clock.advance(60_000) // bound, and maybe attached, but no burst and no press
        assertFalse(p.running)
        assertEquals(0, made)
        assertEquals(0, pulls)
        p.attach(track.open(), 0)
        assertTrue(p.running)
        assertEquals(1, made)
    }

    @Test
    fun `the device's clock paces the writer, 10 ms a write once the buffer is full`() {
        val p = playout()
        p.attach(track.open(), 0)
        level = 1 // audible all along: the buffer keeps its size
        var filling = 0
        while (clock.now == 0L) {
            assertTrue(p.step())
            filling++
        }
        assertTrue(filling > 1, "the first writes fill the buffer at once")
        assertEquals(10L, clock.now, "then one waits for the device's first take")
        repeat(100) { assertTrue(p.step()) }
        assertEquals(1_010L, clock.now)
        assertEquals(0, track.allUnderruns)
    }

    @Test
    fun `a track is reported idle after every TRACK_IDLE_MS of silence written`() {
        val p = playout()
        val n = p.attach(track.open(), 0)
        level = 1
        repeat(10) { p.step() }
        level = 0
        repeat(IDLE_WRITES - 1) { p.step() }
        assertEquals(emptyList(), idles)
        p.step()
        assertEquals(listOf(n), idles)
        repeat(IDLE_WRITES - 1) { p.step() }
        assertEquals(listOf(n), idles)
        p.step()
        assertEquals(listOf(n, n), idles, "a sink back to playing with nothing audible hears of it again")
        repeat(IDLE_WRITES / 2) { p.step() }
        level = 1
        p.step()
        level = 0
        repeat(IDLE_WRITES - 1) { p.step() }
        assertEquals(listOf(n, n), idles, "an audible write starts the count again")
        p.step()
        assertEquals(listOf(n, n, n), idles)
    }

    @Test
    fun `a pad of silence goes first, and the mix waits behind it`() {
        val p = playout()
        level = 1
        p.attach(track.open(), PREROLL_SAMPLES)
        repeat(PREROLL_SAMPLES / PULL_SAMPLES) { p.step() }
        assertEquals(0, pulls, "the pad is not the mix")
        p.step()
        assertEquals(1, pulls)
        assertEquals(PREROLL_SAMPLES, track.leadIn)
    }

    @Test
    fun `a tone is done after the write that carried its last sample, with what the track held then`() {
        val p = playout()
        p.attach(track.open(), 0)
        level = 1
        toneEndsAt = 6
        repeat(5) { p.step() }
        assertEquals(emptyList(), tonesDone)
        p.step()
        assertEquals(listOf("played=true queued=${track.pendingMs()} writes=6"), tonesDone)
    }

    @Test
    fun `a tone whose write did not go into the attached track is not played`() {
        val p = playout()
        p.attach(track.open(), 0)
        toneEndsAt = 2
        p.step()
        track.during = { p.attach(FakeTrack(clock).open(), 0) } // closed, and another opened, under the write
        p.step()
        assertEquals(listOf("played=false queued=0 writes=2"), tonesDone)
        assertEquals(emptyList(), failures, "a track no longer attached is no failure")
    }

    @Test
    fun `a tone whose last write the attached track refused is not played`() {
        val p = playout()
        p.attach(track.open(), 0)
        toneEndsAt = 2
        p.step()
        track.stopped = true
        p.step()
        assertEquals(listOf("played=false queued=0 writes=2"), tonesDone)
    }

    @Test
    fun `a write that did not block is reported once, and that track is never written again`() {
        val p = playout()
        val n = p.attach(track.open(), 0)
        assertTrue(p.step())
        track.stopped = true
        assertFalse(p.step(), "a write that returned at once")
        assertEquals(listOf(n), failures)
        repeat(100) { assertFalse(p.step()) }
        assertEquals(2, track.writes)
        assertEquals(listOf(n), failures)
        val next = FakeTrack(clock)
        p.attach(next.open(), 0)
        assertTrue(p.step(), "a new track is written")
    }

    @Test
    fun `on its thread, the writer parks without a track, pulls nothing, and wakes for the next track`() {
        val pulled = AtomicInteger()
        val p =
            Playout(
                threads = ThreadFactory { Thread(it).also { t -> threads += t } },
                pull = {
                    pulled.incrementAndGet()
                    0
                },
                toneWritten = { _, _ -> },
                idle = {},
                failed = {},
            )
        p.attach(SleepingTrack(), 0)
        Thread.sleep(100)
        assertTrue(pulled.get() > 0)
        p.detach()
        val before = pulled.get()
        Thread.sleep(PARK_CHECK_MS)
        assertEquals(before, pulled.get(), "parked: no pull for $PARK_CHECK_MS ms")
        p.attach(SleepingTrack(), 0)
        Thread.sleep(100)
        assertTrue(pulled.get() > before, "the next track wakes the same thread")
        p.detach()
        p.end()
        threads.single().join(5_000)
        assertFalse(threads.single().isAlive, "the thread ends at the teardown")
        assertFalse(p.running)
        p.attach(SleepingTrack(), 0)
        assertEquals(2, threads.size, "a later track starts it again")
        p.detach()
        p.end()
    }

    @Test
    fun `on its thread, the writer never loops on a write that did not block`() {
        val track = SleepingTrack(blocks = false)
        val failed = AtomicInteger()
        val p =
            Playout(
                threads = ThreadFactory { Thread(it).also { t -> threads += t } },
                pull = { 0 },
                toneWritten = { _, _ -> },
                idle = {},
                failed = { failed.incrementAndGet() },
            )
        p.attach(track, 0)
        Thread.sleep(PARK_CHECK_MS)
        assertEquals(1, track.writes.get(), "one write, then parked")
        assertEquals(1, failed.get())
        p.end()
    }

    @Test
    fun `a detach waits for the write in progress, and no longer`() {
        val p =
            Playout(
                threads = ThreadFactory { Thread(it).also { t -> threads += t } },
                pull = { 0 },
                toneWritten = { _, _ -> },
                idle = {},
                failed = {},
            )
        val waits =
            List(5) {
                val track = SleepingTrack()
                p.attach(track, 0)
                Thread.sleep(30)
                val start = System.nanoTime()
                p.detach()
                val waited = (System.nanoTime() - start) / 1_000_000
                assertEquals(0, track.inside.get(), "no write is in progress once detach returns")
                waited
            }
        p.end()
        assertTrue(waits.sorted()[2] < WRITE_WAIT_MS / 2, "waited $waits ms")
    }

    /** A track whose write blocks 10 ms of real time, or returns at once with nothing when it does not [blocks]. */
    private class SleepingTrack(
        private val blocks: Boolean = true,
    ) : OutTrack {
        val writes = AtomicInteger()
        val inside = AtomicInteger()

        override fun write(pcm: ShortArray): Int {
            writes.incrementAndGet()
            if (!blocks) return 0
            inside.incrementAndGet()
            Thread.sleep(10)
            inside.decrementAndGet()
            return pcm.size
        }

        override fun pendingMs() = 0L
    }

    private companion object {
        const val PARK_CHECK_MS = 500L
    }
}
