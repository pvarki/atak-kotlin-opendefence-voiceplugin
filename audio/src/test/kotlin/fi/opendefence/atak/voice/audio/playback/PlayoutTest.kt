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
    private val filled = mutableListOf<Boolean>() // each pull's filling
    private var toneEndsAt = 0
    private val tonesDone = mutableListOf<String>()
    private val idles = mutableListOf<Int>()
    private val endings = mutableListOf<Int>()
    private var burstEndsAt = 0
    private val failures = mutableListOf<Int>()
    private val heard = mutableListOf<String>() // each audible write's report, for VOX's busy rule
    private val threads = mutableListOf<Thread>()

    @AfterTest
    fun joinThreads() = threads.forEach { it.join(5_000) }

    private fun playout(threads: ThreadFactory = NO_THREAD) =
        Playout(
            threads = threads,
            pull = { out, filling ->
                pulls++
                filled += filling
                out.fill(level)
                (if (level != 0.toShort()) PULLED_AUDIBLE else 0) or (if (pulls == toneEndsAt) PULLED_TONE_END else 0) or
                    (if (pulls == burstEndsAt) PULLED_BURST_END else 0)
            },
            toneWritten = { played, queuedMs -> tonesDone += "played=$played queued=$queuedMs writes=${track.writes}" },
            idle = { idles += it },
            ended = { endings += it },
            failed = { failures += it },
            audible = { pendingMs, overSco -> heard += "pending=$pendingMs sco=$overSco" },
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
    fun `the write that carries a burst's last audio reports it for its track, once`() {
        val p = playout()
        val n = p.attach(track.open(), 0)
        level = 1
        burstEndsAt = 5
        p.writeFor(100)
        assertEquals(listOf(n), endings)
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
    fun `never more than the effective size is queued`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(5_000) // the tuner lowers it on the way
        assertTrue(track.most <= OUT_START_FRAMES, "held ${track.most}")
        assertTrue(track.sizes.all { it <= OUT_START_FRAMES })
        assertEquals(PULL_SAMPLES, p.size)
    }

    @Test
    fun `the tuner lowers the buffer 10 ms per silent second without an underrun, down to 10 ms`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(950)
        assertEquals(listOf(OUT_START_FRAMES), track.sizes, "the learned size is applied, then a second is written")
        p.writeFor(4_050)
        assertEquals(listOf(1920, 1440, 960, 480), track.sizes)
        assertEquals(0, track.allUnderruns)
    }

    @Test
    fun `an underrun raises the buffer 10 ms at the next silent write, and that size is never tried again`() {
        // The device takes 20 ms at a time: 10 ms of buffer always underruns, 20 ms never does.
        track.period = 2 * PULL_SAMPLES
        track.periodMs = 20
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(60_000)
        assertEquals(listOf(1920, 1440, 960, 480, 960), track.sizes, "one probe of 10 ms, then 20 ms for good")
        val underran = track.allUnderruns
        assertTrue(underran > 0)
        p.detach()
        val next = FakeTrack(clock, 2 * PULL_SAMPLES, 20)
        p.attach(next.open(), 0)
        p.writeFor(60_000)
        assertEquals(listOf(960), next.sizes, "the next track starts above the size that underran")
        assertEquals(0, next.allUnderruns)
    }

    @Test
    fun `one underrun is one step`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(200)
        var late = true
        track.during = {
            if (late) {
                late = false
                clock.block(50) // the writer was held up past the buffer's 40 ms
            }
        }
        p.writeFor(20)
        assertEquals(1, track.underruns)
        assertEquals(listOf(OUT_START_FRAMES, OUT_START_FRAMES + PULL_SAMPLES), track.sizes)
    }

    @Test
    fun `underruns in a track's first writes, and right after a rise, do not count`() {
        val p = playout()
        p.attach(track.open(), 0)
        var write = 0
        track.during = { if (++write in setOf(6, 30, 33)) clock.block(50) } // each past the buffer's 40 ms
        p.writeFor(500)
        assertEquals(4, track.underruns) // the stall at write 33 underran twice
        assertEquals(listOf(OUT_START_FRAMES, OUT_START_FRAMES + PULL_SAMPLES), track.sizes, "the stall at write 30 only")
    }

    @Test
    fun `a new track's underruns count from its own start`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(3_500)
        level = 1
        track.period = 2 * PULL_SAMPLES
        track.periodMs = 20
        p.writeFor(1_000) // an underrun at every take, while audible
        level = 0
        p.writeFor(10)
        p.detach()
        val learned = p.size
        val next = FakeTrack(clock, 3 * PULL_SAMPLES, 30)
        p.attach(next.open(), 0)
        p.writeFor(200)
        assertEquals(listOf(learned, learned + PULL_SAMPLES), next.sizes, "raised at its first underrun past its start")
    }

    @Test
    fun `audible audio between silent stretches restarts the second the tuner waits for`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(600)
        level = 1
        p.writeFor(100)
        level = 0
        p.writeFor(600)
        assertEquals(listOf(OUT_START_FRAMES), track.sizes)
    }

    @Test
    fun `the tuner keeps the size the track takes`() {
        track.least = 2 * PULL_SAMPLES
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(5_000)
        assertEquals(2 * PULL_SAMPLES, p.size)
    }

    @Test
    fun `a track over SCO keeps the pre-roll's buffer, untuned, and leaves the learned size alone`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(3_500)
        assertEquals(PULL_SAMPLES, p.size)
        p.detach()
        val sco = FakeTrack(clock, 962, 20) // a resampling SCO output
        p.attach(sco.open(), PREROLL_SAMPLES, overSco = true)
        p.writeFor(5_000)
        assertEquals(listOf(PREROLL_SAMPLES), sco.sizes)
        assertEquals(0, sco.allUnderruns)
        assertEquals(PULL_SAMPLES, p.size)
    }

    @Test
    fun `while anything is audible the buffer never changes, and an underrun under it counts once silence comes`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(3_500) // lowered to 10 ms in silence
        assertEquals(PULL_SAMPLES, p.size)
        val learned = track.sizes.size
        level = 1
        track.period = 2 * PULL_SAMPLES // now 10 ms of buffer underruns
        track.periodMs = 20
        p.writeFor(2_000)
        assertTrue(track.allUnderruns > 0)
        assertEquals(learned, track.sizes.size, "no change while audible")
        level = 0
        p.writeFor(10)
        assertEquals(2 * PULL_SAMPLES, track.sizes.last(), "raised at the first silent write")
    }

    @Test
    fun `the learned size carries over to the next track`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(3_500)
        p.detach()
        val next = FakeTrack(clock)
        p.attach(next.open(), 0)
        assertTrue(p.step())
        assertEquals(listOf(PULL_SAMPLES), next.sizes)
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
    fun `a new track's first writes, as many as its buffer takes at once, pull as filling it`() {
        val p = playout()
        p.attach(track.open(), 0)
        repeat(OUT_START_FRAMES / PULL_SAMPLES + 2) { p.step() }
        assertEquals(List(OUT_START_FRAMES / PULL_SAMPLES) { true } + listOf(false, false), filled)
        filled.clear()
        p.attach(track.open(), 2 * PULL_SAMPLES, overSco = true) // over SCO: the pad's two writes fill it too
        repeat(PREROLL_SAMPLES / PULL_SAMPLES + 1) { p.step() }
        assertEquals(List(PREROLL_SAMPLES / PULL_SAMPLES - 2) { true } + false, filled)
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
    fun `each audible write into the attached track tells VOX what the track then held, and whether over SCO`() {
        val p = playout()
        p.attach(track.open(), 0)
        p.writeFor(100)
        assertEquals(emptyList(), heard, "silence is never heard")
        level = 1 // a speaker's audio or a tone: the mix flags either audible
        repeat(3) {
            p.step()
            assertEquals("pending=${track.pendingMs()} sco=false", heard.last())
        }
        assertEquals(3, heard.size)
        // Over SCO, the pad of silence ahead of the voice counts as audible: the voice waits behind it.
        p.detach()
        val sco = FakeTrack(clock, 962, 20)
        level = 0
        heard.clear()
        p.attach(sco.open(), 2 * PULL_SAMPLES, overSco = true)
        p.step()
        assertEquals(listOf("pending=${sco.pendingMs()} sco=true"), heard)
        repeat(2) { p.step() } // the pad's second write, then the mix's silence
        assertEquals(2, heard.size)
        // A write into a track closed under it, and one the attached track refused, are never heard.
        level = 1
        sco.during = { p.attach(track.open(), 0) }
        p.step()
        sco.during = {}
        track.stopped = true
        assertFalse(p.step())
        assertEquals(2, heard.size)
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
                pull = { _, _ ->
                    pulled.incrementAndGet()
                    0
                },
                toneWritten = { _, _ -> },
                idle = {},
                ended = {},
                failed = {},
                audible = { _, _ -> },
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
                pull = { _, _ -> 0 },
                toneWritten = { _, _ -> },
                idle = {},
                ended = {},
                failed = { failed.incrementAndGet() },
                audible = { _, _ -> },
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
                pull = { _, _ -> 0 },
                toneWritten = { _, _ -> },
                idle = {},
                ended = {},
                failed = {},
                audible = { _, _ -> },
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
        override val underruns = 0

        override fun write(pcm: ShortArray): Int {
            writes.incrementAndGet()
            if (!blocks) return 0
            inside.incrementAndGet()
            Thread.sleep(10)
            inside.decrementAndGet()
            return pcm.size
        }

        override fun resize(frames: Int) = frames

        override fun pendingMs() = 0L
    }

    private companion object {
        const val PARK_CHECK_MS = 500L
    }
}
