// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.capture

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.FAULT_CAPTURE
import fi.opendefence.atak.voice.audio.timings
import org.junit.Rule
import org.junit.rules.TestRule
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The capture read loop without AudioRecord: frames, burst and hold tags, in-place restarts, faults and silencing, and
 * J2's fork, with VOX's onset handed over on the detector's scripted answers.
 */
class CaptureLoopTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    private val frames = mutableListOf<Pair<Int, ShortArray>>()
    private val faults = mutableListOf<Int>()
    private val silencing = mutableListOf<Pair<Int, Boolean>>()
    private val loop =
        CaptureLoop(
            onFrame = { burst, pcm -> frames += burst to pcm },
            onFault = { faults += it },
            onSilenced = { burst, s -> silencing += burst to s },
            onVoxClose = {},
        )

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
        loop.burst = 1 // a press's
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

    /** A detector that records the hold each frame it hears carries, and answers [open]. */
    private fun holdsInto(
        holds: MutableList<Int>,
        open: Boolean = false,
    ): (ShortArray, Int) -> Boolean =
        { _, h ->
            holds += h
            open
        }

    @Test
    fun `idle frames go to the detector alone, once the route is checked, and burst frames never do`() {
        val idle = mutableListOf<Int>() // the hold each idle frame carries
        val opens = mutableListOf<Int>()
        // VOX wired, and the gate open on every frame it hears: the read before the first was held, so no ring forms.
        val vox =
            CaptureLoop(
                onFrame = { b, pcm -> frames += b to pcm },
                onFault = { faults += it },
                onSilenced = { b, x -> silencing += b to x },
                detect = holdsInto(idle, open = true),
                onVoxOpen = { opens += it },
                onVoxClose = {},
            )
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
        assertEquals(emptyList(), opens)
    }

    @Test
    fun `an idle frame carries the hold it was released under, even when a hold and its release fall inside one read`() {
        val holds = mutableListOf<Int>()
        val vox = CaptureLoop({ _, _ -> }, {}, { _, _ -> }, holdsInto(holds), onVoxClose = {})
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
        val first = CaptureLoop({ _, _ -> }, {}, { _, _ -> }, { _, _ -> false }, generations, onVoxClose = {})
        val older = first.hold()
        val newer = first.hold() // the route changed again before the owner's check
        first.releaseHold(older)
        assertTrue(first.held)
        first.releaseHold(newer)
        assertFalse(first.held)
        val next = CaptureLoop({ _, _ -> }, {}, { _, _ -> }, { _, _ -> false }, generations, onVoxClose = {}) // the capture's next run
        assertTrue(next.hold() > newer, "an earlier run's report never passes for this run's")
    }

    /**
     * A loop of VOX's armed record, whose detector answers [open] for each read (counted from 1), with one ordered record
     * of what it posts and what the detector hears: a frame is named by its read.
     */
    private class VoxLoop(
        wired: Boolean = true,
        private val open: (read: Int) -> Boolean,
    ) {
        val events = mutableListOf<String>()
        private val reads = mutableListOf<ShortArray>()
        var inDetect: (read: Int) -> Unit = {} // runs inside the detector's call, as the audio thread would meanwhile

        val loop =
            CaptureLoop(
                onFrame = { b, pcm -> events += "frame $b f${read(pcm)}" },
                onFault = {},
                onSilenced = { _, _ -> },
                detect = { pcm, _ ->
                    val r = read(pcm)
                    events += "detect f$r"
                    inDetect(r)
                    open(r)
                },
                onVoxOpen = { b: Int -> events += "open $b" }.takeIf { wired },
                onVoxClose = { b -> events += "close $b" },
            )

        /** The read [pcm] came from, counted from 1. */
        fun read(pcm: ShortArray) = reads.indexOfFirst { it === pcm } + 1

        /** Runs [count] reads, with [during] inside each read, as the audio thread would meanwhile. */
        fun pump(
            count: Int,
            during: (read: Int) -> Unit = {},
        ) {
            loop.running.set(true)
            loop.burst = IDLE_TAG
            loop.pump(
                read = { frame ->
                    reads += frame
                    during(reads.size)
                    if (reads.size > count) loop.running.set(false)
                    FRAME_SAMPLES
                },
                reopen = { true },
            )
        }
    }

    /** The detector's frames 1 to 4, then the open on read 5: the open, then the onset ring, under VOX's first number. */
    private val opened =
        listOf("detect f1", "detect f2", "detect f3", "detect f4", "detect f5", "open -2", "frame -2 f4", "frame -2 f5")

    @Test
    fun `an open posts the onset ring and the burst's frames under a new number, and the gate's close ends it`() {
        Timing.on = true
        val vox = VoxLoop { it in 5..8 || it >= 11 } // the gate opens on read 5, closes on read 9 and opens again on 11
        vox.pump(12)
        assertEquals(
            opened + listOf("detect f6", "frame -2 f6", "detect f7", "frame -2 f7", "detect f8", "frame -2 f8") +
                listOf("detect f9", "close -2", "detect f10") +
                listOf("detect f11", "open -3", "frame -3 f10", "frame -3 f11", "detect f12", "frame -3 f12"),
            vox.events,
            "reads 1 to 3 and 9 reach the detector alone, the close ahead of anything else, and the next open draws -3",
        )
        assertEquals(listOf("vox.open b=-2 f=4", "vox.open b=-3 f=10"), timings().map { it.substringBefore(" dec=") })
    }

    @Test
    fun `a hold ends a VOX burst at its first held frame, and nothing goes anywhere until its release`() {
        val vox = VoxLoop { it in 5..10 } // the gate stays open through the hold
        var hold = 0
        vox.pump(11) {
            if (it == 7) hold = vox.loop.hold() // the route changed under VOX's burst
            if (it == 10) vox.loop.releaseHold(hold)
        }
        assertEquals(opened + listOf("detect f6", "frame -2 f6", "close -2", "detect f10", "detect f11"), vox.events)
        assertEquals(IDLE_TAG, vox.loop.burst)
    }

    @Test
    fun `a silencing ends a VOX burst at its first silenced frame, even one that lands on the onset`() {
        val vox = VoxLoop { it >= 5 }
        vox.pump(8) { if (it == 7) vox.loop.reportSilenced(true) } // the platform silences the record under the burst
        assertEquals(opened + listOf("detect f6", "frame -2 f6", "close -2"), vox.events)
        // The main thread silences the record while the capture thread decides the open: the onset still goes out.
        val raced = VoxLoop { it >= 5 }
        raced.inDetect = { if (it == 5) raced.loop.reportSilenced(true) }
        raced.pump(500) // 10 s silenced
        assertEquals(opened + "close -2", raced.events, "the first silenced frame ends the burst")
        assertEquals(IDLE_TAG, raced.loop.burst)
    }

    @Test
    fun `a restart ends a VOX burst, and no ring spans two records`() {
        val vox = VoxLoop { it >= 5 }
        vox.pump(10) { if (it == 7) vox.loop.requestRestart() } // the record reopens in place after read 7
        assertEquals(
            opened + listOf("detect f6", "frame -2 f6", "close -2", "detect f8", "detect f9", "detect f10"),
            vox.events,
            "the reopened record's first frame opens nothing: the read before it was the old record's",
        )
    }

    @Test
    fun `an untag returns frames to the detector alone, with no close, and nothing opens until the gate closes`() {
        val vox = VoxLoop { it in 5..8 || it >= 10 }
        vox.pump(11) { if (it == 7) vox.loop.untag(-2) } // VOX's burst ended on the audio thread
        assertEquals(
            opened + listOf("detect f6", "frame -2 f6", "detect f7", "detect f8", "detect f9") +
                listOf("detect f10", "open -3", "frame -3 f9", "frame -3 f10", "detect f11", "frame -3 f11"),
            vox.events,
        )
    }

    @Test
    fun `with no receiver wired, the gate's answers change nothing`() {
        val vox = VoxLoop(wired = false) { it >= 3 }
        vox.pump(6)
        assertEquals((1..6).map { "detect f$it" }, vox.events)
        assertEquals(IDLE_TAG, vox.loop.burst)
    }

    @Test
    fun `between reads the loop keeps at most the last read the detector heard closed, and none after any other`() {
        val vox = VoxLoop { it in 9..10 }
        val kept = mutableListOf<Int>() // at each read, the read the loop keeps, 0 for none
        var hold = 0
        vox.pump(12) {
            kept += vox.loop.prev?.let(vox::read) ?: 0
            when (it) {
                3 -> hold = vox.loop.hold()
                4 -> vox.loop.releaseHold(hold)
                5 -> vox.loop.reportSilenced(true)
                6 -> vox.loop.reportSilenced(false)
                7 -> vox.loop.requestRestart()
            }
        }
        // Held 3, silenced 5, restarted 7, the open on 9 and the burst's 10; the gate closes on 11, which stays idle.
        assertEquals(listOf(0, 1, 2, 0, 4, 0, 6, 0, 8, 0, 0, 11, 12), kept)
    }

    @Test
    fun `the loop moves the tag only by compare-and-set, so the audio thread's end of a burst wins`() {
        // The audio thread ends VOX's burst as the gate closes on the same frame: no close, as the burst ended there.
        val ended = VoxLoop { it in 5..6 }
        ended.inDetect = { if (it == 7) ended.loop.untag(-2) }
        ended.pump(8)
        assertEquals(opened + listOf("detect f6", "frame -2 f6", "detect f7", "detect f8"), ended.events)
        // Another tag written between the read and the decision stands (none is today: a press stops VOX's record).
        val retagged = VoxLoop { it >= 5 }
        retagged.inDetect = { if (it == 5) retagged.loop.retag(7) }
        retagged.pump(6)
        assertEquals((1..5).map { "detect f$it" } + "frame 7 f6", retagged.events, "the number drawn is never used")
        retagged.loop.untag(7)
        assertEquals(7, retagged.loop.burst, "an untag ends VOX's numbers only")
    }

    @Test
    fun `an arm right after an open's compare-and-set drops the number, so no frame or close follows under it`() {
        val vox = VoxLoop { it >= 5 }
        val tags = mutableListOf<Int>() // the tag at each read
        var hold = 0
        vox.pump(9) {
            tags += vox.loop.burst
            if (it == 6) {
                hold = vox.loop.hold() // Vox arms its record again before it hears of the open
                vox.loop.retag(IDLE_TAG)
            }
            if (it == 8) vox.loop.releaseHold(hold)
        }
        assertEquals(listOf(-1, -1, -1, -1, -1, -2, -1, -1, -1, -1), tags)
        assertEquals(opened + listOf("detect f8", "detect f9"), vox.events, "no frame under -2 after the ring")
    }

    @Test
    fun `a press takes the record over only from a press's burst`() {
        val vox = VoxLoop { it >= 5 }
        var taken = true
        vox.pump(8) { if (it == 7) taken = vox.loop.pressRetag(1) } // a press during VOX's burst
        assertFalse(taken, "AudioCapture.start stops the record instead")
        assertTrue("frame -2 f8" in vox.events && vox.events.none { it.startsWith("frame 1 ") }, "${vox.events}")
        loop.burst = IDLE_TAG // VOX's armed record
        assertFalse(loop.pressRetag(1))
        assertEquals(IDLE_TAG, loop.burst)
        loop.burst = 3 // a press's
        assertTrue(loop.pressRetag(4))
        assertEquals(4, loop.burst)
    }

    @Test
    fun `only a press's tag is above zero`() {
        assertTrue(pressTag(1))
        assertFalse(pressTag(0))
        assertFalse(pressTag(IDLE_TAG))
        assertFalse(pressTag(-2))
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
