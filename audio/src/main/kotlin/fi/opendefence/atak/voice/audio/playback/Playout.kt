// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What the writer takes from the mix and writes at a time: 10 ms. */
internal const val PULL_SAMPLES = SAMPLE_RATE_HZ / 100

/**
 * A pull's flags: a speaker or the tone played in it; it holds the tone's last sample; a burst played out in it, its
 * terminator come, with no other speaker's audio playing or waiting.
 */
internal const val PULLED_AUDIBLE = 1
internal const val PULLED_TONE_END = 2
internal const val PULLED_BURST_END = 4

/** A track's capacity, and the most of it the tuner lets the writer fill: 200 ms. */
internal const val TRACK_CAPACITY_FRAMES = SAMPLE_RATE_HZ / 5

/** The effective buffer the writer keeps filled before the tuner has learned one: 40 ms. */
internal const val OUT_START_FRAMES = 4 * PULL_SAMPLES

/** The tuner's step, and its floor: 10 ms. */
internal const val OUT_STEP_FRAMES = PULL_SAMPLES

/** Writes of silence without an underrun before the tuner lowers the buffer: one second. */
internal const val TUNE_WRITES = SAMPLE_RATE_HZ / PULL_SAMPLES

/**
 * Writes, from a track's first and from each rise, whose underruns the tuner leaves out (100 ms when paced): a start
 * and a stall's tail underrun whatever the size.
 */
internal const val GRACE_WRITES = 10

/** Writes of silence after which a track counts as idle: [TRACK_IDLE_MS]. */
internal const val IDLE_WRITES = (TRACK_IDLE_MS * SAMPLE_RATE_HZ / 1000 / PULL_SAMPLES).toInt()

/** The longest a detach waits for the write in progress before the track is released under it. */
internal const val WRITE_WAIT_MS = 100L

/**
 * A playback track as the writer drives it: PcmTrack's AudioTrack on the device, a fake in the tests. No call throws,
 * also once the track was released under the writer by a detach that gave up waiting.
 */
internal interface OutTrack {
    /** Blocks until all of [pcm] is queued and returns its size; less, or negative, when the track would not wait. */
    fun write(pcm: ShortArray): Int

    /** Underruns since the track started. */
    val underruns: Int

    /** Sets the effective buffer in frames; returns the size the track took, or a negative error. */
    fun resize(frames: Int): Int

    /** The audio written and not yet played, in milliseconds, rounded up. */
    fun pendingMs(): Long
}

/**
 * The writer, odvoice-out: while a track is attached, it pulls [PULL_SAMPLES] of the mix ([pull], silence while
 * nobody talks) and writes it with a blocking write, so the device's clock paces playout (WebRTC's AudioTrack
 * thread). It parks on a condition whenever no track is attached, and after a write that did not block (a stopped or
 * failed track), which it reports once through [failed]; it never writes that track again, so it cannot spin. The
 * thread comes from [threads] (production: odvoice-out at THREAD_PRIORITY_URGENT_AUDIO) at the first [attach], never
 * earlier, and goes at [end]; a later attach starts it again. Only that thread writes, at most one at a time.
 *
 * The playback thread attaches each track once it plays, numbered, and [detach]es it before releasing it: the detach
 * waits up to [WRITE_WAIT_MS] for the write in progress, and past that the track may be released under the writer
 * ([OutTrack]). A track over SCO first gets the silence [attach] is given, in whole writes, and keeps
 * [PREROLL_SAMPLES] of effective buffer, untuned, so all of it fits (SCO gets its own step, VOICE-LATENCY-PLAN R4).
 * A track's first writes, as many as its effective buffer takes at once, the silence included, fill it ahead of its
 * clock: the mix is told so ([pull]'s filling), so a speaker's jitter cushion does not go into the track.
 *
 * After each write: the tone whose last sample it carried is done ([toneWritten]), played when the write took it
 * all into a track still attached, with the audio the track then held; a burst that played out in it is reported
 * through [ended]; an audible write into the attached track is reported through [audible], with the audio the track
 * then held and whether it is over SCO, so VOX hears no onset while it plays (VoxBusy); the buffer tuner runs; and the
 * track is reported idle through [idle] after [IDLE_WRITES] silent writes in a row, and again after each [IDLE_WRITES]
 * more.
 *
 * The tuner follows WebRTC's LowLatencyAudioBufferManager, in silence only: each track starts at the effective
 * buffer learned so far ([OUT_START_FRAMES] at first, kept for the service's life), which drops [OUT_STEP_FRAMES]
 * after each [TUNE_WRITES] silent writes without an underrun, down to [OUT_STEP_FRAMES] or the least the track takes,
 * and rises [OUT_STEP_FRAMES], up to [TRACK_CAPACITY_FRAMES], at the first silent write after the underrun count
 * rose; like WebRTC's, it never lowers again to a size that underran. Underruns in a track's first [GRACE_WRITES]
 * writes, and in as many after a rise, do not count: an SM-A356B's fast track underran 10-20 ms after its start at 30
 * to 50 ms of buffer, and a stall's catch-up underran again, each a lasting 10 ms more (VOICE-250MS-PLAN). While
 * anything is audible it never changes, so the echo canceller sees a steady delay.
 */
internal class Playout(
    private val threads: ThreadFactory,
    private val pull: (out: ShortArray, filling: Boolean) -> Int,
    private val toneWritten: (played: Boolean, queuedMs: Long) -> Unit,
    private val idle: (track: Int) -> Unit,
    private val ended: (track: Int) -> Unit,
    private val failed: (track: Int) -> Unit,
    private val audible: (pendingMs: Long, overSco: Boolean) -> Unit,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Under [lock].
    private var track: OutTrack? = null
    private var attached = 0 // the attached track's number
    private var pad = 0 // silence still to write ahead of the mix, in samples
    private var sco = false // the attached track is over SCO
    private var fresh = false // the attached track has had no write yet
    private var writing: OutTrack? = null // the track a write is in progress on
    private var stalled: OutTrack? = null // a write into it did not block: it is never written again
    private var thread: Thread? = null
    private var ending = false

    // The writer's own: the write in progress, as taken under [lock], and the tuner.
    private val out = ShortArray(PULL_SAMPLES)
    private var number = 0
    private var first = false
    private var padding = false
    private var tuned = false
    private var underruns = 0
    private var steady = 0 // silent writes since the last underrun or size change
    private var floor = OUT_STEP_FRAMES // the least size the tuner lowers to, above every size that underran
    private var quiet = 0 // silent writes since the last audible one or idle report
    private var fill = 0 // the writes the track's buffer still takes at once
    private var grace = 0 // writes whose underruns the tuner still leaves out

    /** The effective buffer learned, in frames. */
    internal var size = OUT_START_FRAMES
        private set

    /** Whether a writer thread exists. */
    internal val running: Boolean
        get() = lock.withLock { thread != null }

    /**
     * The playback thread: [t] plays; the writer feeds it, [padSamples] of silence first, and tunes its buffer unless
     * it is [overSco]. Returns its number.
     */
    fun attach(
        t: OutTrack,
        padSamples: Int,
        overSco: Boolean = false,
    ): Int =
        lock.withLock {
            track = t
            pad = padSamples
            sco = overSco
            fresh = true
            stalled = null
            ending = false
            if (thread == null) thread = threads.newThread { run() }.also { it.start() }
            changed.signalAll()
            ++attached
        }

    /** The playback thread: the writer leaves the attached track alone, once the write in progress returned. */
    fun detach() =
        lock.withLock {
            track = null
            var left = TimeUnit.MILLISECONDS.toNanos(WRITE_WAIT_MS)
            while (writing != null && left > 0) left = changed.awaitNanos(left)
        }

    /** The attach's teardown, after [detach]: the writer thread ends. */
    fun end() =
        lock.withLock {
            track = null
            ending = true
            changed.signalAll()
        }

    /** One write on the calling thread, false when there is no track to write: the tests drive the writer with it. */
    internal fun step(): Boolean {
        val t = lock.withLock { if (writable()) take() else null } ?: return false
        return turn(t)
    }

    private fun run() {
        while (true) {
            val t =
                lock.withLock {
                    while (!ending && !writable()) changed.awaitUninterruptibly()
                    if (ending) {
                        thread = null
                        null
                    } else {
                        take()
                    }
                } ?: return
            turn(t)
        }
    }

    private fun writable(): Boolean = track != null && track !== stalled

    /** Under [lock]: the attached track, taken for one write. */
    private fun take(): OutTrack {
        val t = checkNotNull(track)
        writing = t
        number = attached
        first = fresh
        fresh = false
        padding = pad > 0
        if (padding) pad -= PULL_SAMPLES
        tuned = !sco
        return t
    }

    private fun turn(t: OutTrack): Boolean {
        val ok = write(t)
        lock.withLock {
            writing = null
            if (!ok) stalled = t
            changed.signalAll()
        }
        return ok
    }

    /** One write into [t]; false when it did not block. */
    private fun write(t: OutTrack): Boolean {
        if (first) {
            grace = GRACE_WRITES
            steady = 0
            quiet = 0
            if (tuned) resize(t, size) else t.resize(PREROLL_SAMPLES)
            fill = (if (tuned) size else PREROLL_SAMPLES) / PULL_SAMPLES
        }
        val filling = fill > 0
        if (filling) fill--
        val flags =
            if (padding) {
                out.fill(0)
                PULLED_AUDIBLE // the voice waits behind it
            } else {
                pull(out, filling)
            }
        val n = t.write(out)
        val current = lock.withLock { track === t }
        val played = n == out.size && current
        if (flags and PULLED_TONE_END != 0) toneWritten(played, if (played) t.pendingMs() else 0)
        if (n != out.size) {
            if (current) failed(number)
            return false
        }
        if (!current) return true
        if (grace > 0) {
            grace--
            underruns = t.underruns
        }
        if (flags and PULLED_BURST_END != 0) ended(number)
        if (flags and PULLED_AUDIBLE != 0) {
            audible(t.pendingMs(), !tuned)
            steady = 0
            quiet = 0
            return true
        }
        if (tuned) tune(t)
        if (++quiet == IDLE_WRITES) {
            quiet = 0
            idle(number)
        }
        return true
    }

    /** A silent write's turn of the tuner. */
    private fun tune(t: OutTrack) {
        val u = t.underruns
        if (u > underruns) {
            underruns = u
            floor = size + OUT_STEP_FRAMES
            resize(t, floor)
            grace = GRACE_WRITES
        } else if (++steady >= TUNE_WRITES) {
            if (size - OUT_STEP_FRAMES >= floor) resize(t, size - OUT_STEP_FRAMES) else steady = 0
        }
    }

    private fun resize(
        t: OutTrack,
        frames: Int,
    ) {
        val took = t.resize(frames.coerceIn(OUT_STEP_FRAMES, TRACK_CAPACITY_FRAMES))
        if (took > 0) size = took
        steady = 0
    }
}
