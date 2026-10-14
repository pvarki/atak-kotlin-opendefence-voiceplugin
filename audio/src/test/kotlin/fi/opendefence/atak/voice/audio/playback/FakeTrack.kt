// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.concurrent.ThreadFactory

/** A thread that never runs the writer: the test drives its writes with Playout.step. */
internal val NO_THREAD = ThreadFactory { Thread {} }

/**
 * A playback track on a simulated device, on the test's manual clock. From its first write the device takes [period]
 * frames at every [periodMs] mark, [phase] ms past it; a take that finds fewer is an underrun and plays what there
 * is. A write queues what fits in the effective size and blocks for the rest: the clock moves to the next take, as
 * the writer thread waits there while nothing else runs (ManualScheduler.block). A [stopped] track takes nothing, and
 * a write into it returns 0 at once, as an AudioTrack that stopped with its buffer full. It counts the voice (non-zero)
 * samples written and played, those a close dropped, the silence written ahead of a track's first voice, and the most
 * it held. [open] makes it a new track on the same device.
 */
internal class FakeTrack(
    private val clock: ManualScheduler,
    var period: Int = PULL_SAMPLES,
    var periodMs: Long = 10,
    private val phase: Long = 0,
) : OutTrack {
    var stopped = false
    var least = 1 // the smallest effective size the track takes
    var size = TRACK_CAPACITY_FRAMES
        private set
    val sizes = mutableListOf<Int>() // each size the writer set
    var during: () -> Unit = {} // runs inside each write, as another thread would meanwhile
    private val queue = ArrayDeque<Short>()
    private var at = clock.now
    private var started = false
    private var voiced = false
    override var underruns = 0
        private set
    var allUnderruns = 0
        private set
    var voice = 0
        private set
    var voiceWritten = 0
        private set
    var discarded = 0
        private set
    var leadIn = 0 // silence written ahead of this track's first voice sample
        private set
    var most = 0
        private set
    var writes = 0
        private set
    var opens = 0
        private set

    fun open(): FakeTrack {
        queue.clear()
        at = clock.now
        started = false
        voiced = false
        underruns = 0
        leadIn = 0
        size = TRACK_CAPACITY_FRAMES
        opens++
        return this
    }

    fun close() {
        catchUp()
        discarded += queue.count { it != 0.toShort() }
        queue.clear()
        started = false
    }

    override fun write(pcm: ShortArray): Int {
        writes++
        during()
        if (stopped) return 0
        var taken = 0
        while (taken < pcm.size) {
            catchUp()
            val room = size - queue.size
            if (room <= 0) {
                clock.block(nextTake() - clock.now)
                continue
            }
            for (i in taken until taken + minOf(room, pcm.size - taken)) {
                if (pcm[i] != 0.toShort()) {
                    voiced = true
                    voiceWritten++
                }
                if (!voiced) leadIn++
                queue.addLast(pcm[i])
            }
            taken += minOf(room, pcm.size - taken)
            started = true
        }
        most = maxOf(most, queue.size)
        return taken
    }

    override fun resize(frames: Int): Int {
        size = frames.coerceIn(least, TRACK_CAPACITY_FRAMES)
        sizes += size
        return size
    }

    override fun pendingMs(): Long {
        catchUp()
        return (queue.size * 1000L + SAMPLE_RATE_HZ - 1) / SAMPLE_RATE_HZ
    }

    private fun nextTake(): Long = at - Math.floorMod(at - phase, periodMs) + periodMs

    /** Runs the device's takes in (at, now]. */
    private fun catchUp() {
        var t = nextTake()
        while (t <= clock.now) {
            take()
            t += periodMs
        }
        at = clock.now
    }

    private fun take() {
        if (!started || stopped) return
        if (queue.size < period) {
            underruns++
            allUnderruns++
        }
        repeat(minOf(period, queue.size)) { if (queue.removeFirst() != 0.toShort()) voice++ }
    }
}
