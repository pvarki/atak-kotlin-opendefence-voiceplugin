// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What the writer takes from the mix and writes at a time: 10 ms. */
internal const val PULL_SAMPLES = SAMPLE_RATE_HZ / 100

/** A pull's flags: a speaker or the tone played in it, and it holds the tone's last sample. */
internal const val PULLED_AUDIBLE = 1
internal const val PULLED_TONE_END = 2

/** A track's capacity: 200 ms. */
internal const val TRACK_CAPACITY_FRAMES = SAMPLE_RATE_HZ / 5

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
 * ([OutTrack]). A track over SCO first gets the silence [attach] is given, in whole writes.
 *
 * After each write: the tone whose last sample it carried is done ([toneWritten]), played when the write took it
 * all into a track still attached, with the audio the track then held; and the track is reported idle through [idle]
 * after [IDLE_WRITES] silent writes in a row, and again after each [IDLE_WRITES] more.
 */
internal class Playout(
    private val threads: ThreadFactory,
    private val pull: (ShortArray) -> Int,
    private val toneWritten: (played: Boolean, queuedMs: Long) -> Unit,
    private val idle: (track: Int) -> Unit,
    private val failed: (track: Int) -> Unit,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Under [lock].
    private var track: OutTrack? = null
    private var attached = 0 // the attached track's number
    private var pad = 0 // silence still to write ahead of the mix, in samples
    private var fresh = false // the attached track has had no write yet
    private var writing: OutTrack? = null // the track a write is in progress on
    private var stalled: OutTrack? = null // a write into it did not block: it is never written again
    private var thread: Thread? = null
    private var ending = false

    // The writer's own: the write in progress, as taken under [lock].
    private val out = ShortArray(PULL_SAMPLES)
    private var number = 0
    private var first = false
    private var padding = false
    private var quiet = 0 // silent writes since the last audible one or idle report

    /** Whether a writer thread exists. */
    internal val running: Boolean
        get() = lock.withLock { thread != null }

    /** The playback thread: [t] plays; the writer feeds it, [padSamples] of silence first. Returns its number. */
    fun attach(
        t: OutTrack,
        padSamples: Int,
    ): Int =
        lock.withLock {
            track = t
            pad = padSamples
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
        if (first) quiet = 0
        val flags =
            if (padding) {
                out.fill(0)
                PULLED_AUDIBLE // the voice waits behind it
            } else {
                pull(out)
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
        if (flags and PULLED_AUDIBLE != 0) {
            quiet = 0
            return true
        }
        if (++quiet == IDLE_WRITES) {
            quiet = 0
            idle(number)
        }
        return true
    }
}
