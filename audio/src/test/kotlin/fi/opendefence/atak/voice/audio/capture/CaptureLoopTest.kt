// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.capture

import android.util.Log
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_CAPTURE
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The capture read loop without AudioRecord: frames, burst and hold tags, in-place restarts, faults and silencing. */
class CaptureLoopTest {
    private val frames = mutableListOf<Pair<Int, ShortArray>>()
    private val faults = mutableListOf<Int>()
    private val silencing = mutableListOf<Pair<Int, Boolean>>()
    private val loop =
        CaptureLoop({ burst, pcm -> frames += burst to pcm }, { faults += it }, { burst, s -> silencing += burst to s })

    @Test
    fun `a read that throws reaches onFault once the restarts are spent`() {
        loop.running.set(true)
        var reopens = 0
        val gaveUp = loop.pump(read = { error("the input died") }, reopen = { reopens++ < MAX_INPLACE_RESTARTS })
        assertTrue(gaveUp)
        assertEquals(listOf(FAULT_CAPTURE), faults)
        assertEquals(MAX_INPLACE_RESTARTS, reopens)
        assertFalse(loop.running.get())
        assertTrue(frames.isEmpty())
    }

    @Test
    fun `a stop that lands after the last failed read, before its fault, wins`() {
        loop.running.set(true)
        // stop() from the audio thread once the loop has seen it running: the give-up's log line comes in between.
        Log.onLine = { if ("keeps failing" in it) loop.running.set(false) }
        try {
            assertTrue(loop.pump(read = { -1 }, reopen = { true }))
        } finally {
            Log.onLine = {}
        }
        assertTrue(faults.isEmpty(), "a stopped capture reports no fault")
        assertFalse(loop.running.get())
    }

    @Test
    fun `a failed reopen ends the loop without a second fault`() {
        loop.running.set(true)
        // The reopen reports its own fault (no permission, no device), so the loop adds none.
        val gaveUp = loop.pump(read = { -1 }, reopen = { false })
        assertTrue(gaveUp)
        assertTrue(faults.isEmpty())
        assertFalse(loop.running.get())
    }

    @Test
    fun `frames carry the burst they were read for, and a short read is padded with silence`() {
        loop.running.set(true)
        loop.burst = 7
        var reads = 0
        loop.pump(
            read = { frame ->
                reads++
                frame.fill(100, 0, 10)
                when (reads) {
                    1 -> {
                        FRAME_SAMPLES
                    }

                    2 -> {
                        loop.burst = 8 // a new press while capture runs
                        10
                    }

                    else -> {
                        loop.running.set(false) // stop() from the audio thread
                        FRAME_SAMPLES
                    }
                }
            },
            reopen = { error("no restart expected") },
        )
        assertEquals(listOf(7, 8), frames.map { it.first })
        val short = frames[1].second
        assertEquals(FRAME_SAMPLES, short.size)
        assertTrue(short.drop(10).all { it == 0.toShort() })
        assertEquals(2L, loop.frames)
        assertTrue(faults.isEmpty())
    }

    @Test
    fun `a requested restart reopens in place and capture goes on`() {
        loop.running.set(true)
        var reads = 0
        var reopens = 0
        val gaveUp =
            loop.pump(
                read = {
                    reads++
                    if (reads == 1) loop.requestRestart() // the route changed under a read
                    if (reads == 4) loop.running.set(false)
                    FRAME_SAMPLES
                },
                reopen = {
                    reopens++
                    true
                },
            )
        assertFalse(gaveUp)
        assertEquals(1, reopens)
        assertEquals(2, frames.size) // the read that raced the restart is dropped, and so is the one after stop
        assertTrue(faults.isEmpty())
    }

    @Test
    fun `a healthy stretch between route changes renews the restart budget`() {
        loop.running.set(true)
        val changes = MAX_INPLACE_RESTARTS + 2 // more than one budget, each after a healthy stretch: an armed hour
        var reads = 0
        var reopens = 0
        val gaveUp =
            loop.pump(
                read = {
                    if (++reads % (HEALTHY_FRAMES + 1) == 0) loop.requestRestart()
                    if (reopens == changes) loop.running.set(false)
                    FRAME_SAMPLES
                },
                reopen = {
                    reopens++
                    true
                },
            )
        assertFalse(gaveUp)
        assertEquals(changes, reopens)
        assertTrue(faults.isEmpty())
    }

    @Test
    fun `each change of the platform's silencing is reported once, for the burst frames carry`() {
        loop.running.set(true)
        loop.burst = 3
        loop.reportSilenced(false)
        assertTrue(silencing.isEmpty(), "not silenced is where a capture starts")
        loop.reportSilenced(true)
        loop.reportSilenced(true)
        loop.burst = 4 // a burst written directly repeats nothing; retag() does (below)
        loop.reportSilenced(false)
        assertEquals(listOf(3 to true, 4 to false), silencing)
    }

    @Test
    fun `a silenced loop hands on no frame, and a retag reports the silencing again for its burst`() {
        loop.running.set(true)
        loop.burst = 5
        loop.reportSilenced(true)
        loop.retag(6) // a press takes a record the platform silenced before it began
        var reads = 0
        loop.pump(
            read = {
                if (++reads == 3) loop.running.set(false)
                FRAME_SAMPLES
            },
            reopen = { error("no restart expected") },
        )
        assertTrue(frames.isEmpty(), "zeros never reach a burst")
        assertEquals(2L, loop.frames, "they still count for the stall check")
        assertEquals(listOf(5 to true, 6 to true), silencing)
        loop.running.set(true)
        loop.reportSilenced(false)
        loop.retag(7)
        assertEquals(listOf(5 to true, 6 to true, 6 to false), silencing, "nothing to report again once lifted")
    }

    @Test
    fun `idle frames go to the detector alone, once the route is checked, and burst frames never do`() {
        val idle = mutableListOf<Int>() // the hold each idle frame carries
        val vox = CaptureLoop({ b, pcm -> frames += b to pcm }, { faults += it }, { b, x -> silencing += b to x }, { _, h -> idle += h })
        vox.running.set(true)
        vox.burst = IDLE_TAG
        val armed = vox.hold()
        var reads = 0
        vox.pump(
            read = {
                reads++
                if (reads == 2) vox.releaseHold(armed) // the owner checked the input the record reported
                if (reads == 4) vox.hold() // the route flipped: nothing from this frame on
                if (reads == 5) vox.retag(9) // burst frames ignore any hold
                if (reads == 7) vox.retag(IDLE_TAG) // its burst ended, with the route still unchecked
                if (reads == 9) vox.running.set(false)
                FRAME_SAMPLES
            },
            reopen = { error("no restart expected") },
        )
        assertEquals(listOf(armed, armed), idle, "reads 2 and 3 only, with the hold they were released under: none while one is in force")
        assertEquals(listOf(9, 9), frames.map { it.first }, "the burst's frames, held or not")
    }

    @Test
    fun `an idle frame carries the hold it was released under, even when a hold and its release fall inside one read`() {
        val holds = mutableListOf<Int>()
        val vox = CaptureLoop({ _, _ -> }, {}, { _, _ -> }, { _, h -> holds += h })
        vox.running.set(true)
        vox.burst = IDLE_TAG
        val g1 = vox.hold()
        var g2 = 0
        var reads = 0
        vox.pump(
            read = {
                reads++
                if (reads == 1) vox.releaseHold(g1) // the owner checked the armed record's input
                if (reads == 3) {
                    g2 = vox.hold() // a route change, and the owner's check of the new input, inside one read
                    vox.releaseHold(g2)
                }
                if (reads == 5) vox.running.set(false)
                FRAME_SAMPLES
            },
            reopen = { error("no restart expected") },
        )
        assertTrue(g2 > g1)
        assertEquals(listOf(g1, g1, g2, g2), holds, "the frame read after the new hold's release carries it")
    }

    @Test
    fun `an older hold's release leaves a newer hold in force, and a later loop never repeats a generation`() {
        val generations = AtomicInteger()
        val first = CaptureLoop({ _, _ -> }, {}, { _, _ -> }, { _, _ -> }, generations)
        val older = first.hold()
        val newer = first.hold() // the route changed again before the owner's check
        first.releaseHold(older)
        assertTrue(first.held)
        first.releaseHold(newer)
        assertFalse(first.held)
        val next = CaptureLoop({ _, _ -> }, {}, { _, _ -> }, { _, _ -> }, generations) // the capture's next run
        assertTrue(next.hold() > newer, "an earlier run's report never passes for this run's")
    }

    @Test
    fun `a stopped loop reports no silencing`() {
        loop.burst = 2
        loop.reportSilenced(true)
        assertTrue(silencing.isEmpty())
        assertFalse(loop.silenced)
    }

    @Test
    fun `a stopped loop reads nothing`() {
        assertFalse(loop.pump(read = { error("no read expected") }, reopen = { error("no reopen expected") }))
    }

    @Test
    fun `a record starts only while the loop runs, and the end waits for a start under way`() {
        assertFalse(loop.startWhileRunning { error("no start before the loop runs") })
        loop.running.set(true)
        var ended = false
        val stop = Thread { loop.end().also { ended = true } }
        val started =
            loop.startWhileRunning {
                stop.start()
                stop.join(100)
                assertFalse(ended, "the stop waits for the start")
            }
        stop.join()
        assertTrue(started)
        assertFalse(loop.running.get())
        assertFalse(loop.startWhileRunning { error("a reopen's record started after the stop") })
    }
}
