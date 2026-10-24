// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.tx.COLD_SCO_HOLD_MS
import fi.opendefence.atak.voice.audio.tx.PRIME_ALIVE_COLD_MS
import java.util.concurrent.atomic.AtomicLong

/**
 * The live frames VOX's gate decides nothing after each new input, 1 s: transmit's cold-SCO path, which waits for
 * [PRIME_ALIVE_COLD_MS] of live audio and then [COLD_SCO_HOLD_MS] more while the uplink modem underruns. Kept here, so
 * VoxGate.kt imports nothing from transmit.
 */
internal const val VOX_WARM_FRAMES = ((PRIME_ALIVE_COLD_MS + COLD_SCO_HOLD_MS) / FRAME_MS).toInt()

/**
 * VOX's detector (VOICE-ROADMAP M6b, M6c): it runs [gate] on the armed record's frames ([onFrame], on the capture
 * thread), the idle ones and those of VOX's own bursts, so a burst's hold counts, and answers with the gate's state
 * after each: the capture loop hands VOX's onset over on it (CaptureLoop). It counts each decision, and itself sends,
 * posts and shows nothing. Each frame carries the hold it was released under, and each new hold is a new input (an
 * arm, a burst's end, a route change, a reopen, a headset re-check), whose first frame resets the gate and its warm-up.
 * A frame under a hold older than the gate's is a stopped run's late read, which neither the gate nor a count hears,
 * and which answers closed; one that comes before the next run's first frame is still heard and counted with that
 * run, whose first frame then resets the gate. [onFrame] is synchronized: a stopped run's last read and the next run's
 * first frames come from two capture threads that can overlap, and the gate is not thread safe. Only a run's boundary
 * contends for it. Each frame is judged [busy] or not once, at its time on [now]'s clock: busy frames decide no onset
 * (VoxBusy).
 *
 * It logs one numbers-only summary per armed run ([summary], on the audio thread): its frames and the all-zero ones,
 * and the opens Vox refused as the phone was locked on a USB headset ([refusedLockedUsb]); and in TIMING the longest
 * gap between frames, which the device check reads, the gate's opens and open frames, which a silent dry run counts,
 * and the busy frames. It keeps no frame and logs no level, floor or time of an open.
 */
internal class VoxDetector(
    private val gate: VoxGate = VoxGate(VOX_WARM_FRAMES),
    private val now: () -> Long = System::nanoTime,
    private val busy: (at: Long) -> Boolean,
) {
    private val frames = AtomicLong()
    private val zero = AtomicLong()
    private val opens = AtomicLong()
    private val openFrames = AtomicLong()
    private val busyFrames = AtomicLong()

    /** The hold of the input [gate] hears, under [onFrame]'s lock like the gate. Holds count from 1. */
    private var epoch = 0

    @Volatile private var last = 0L

    @Volatile private var longestGap = 0L

    private var lockedUsb = 0L // the audio thread's, like summary()

    /** A frame released under [hold]: the gate decides on it, and the decision is counted. True while the gate is open. */
    @Synchronized fun onFrame(
        pcm: ShortArray,
        hold: Int,
    ): Boolean {
        if (hold < epoch) return false // a stopped run's last read: holds only grow, as one count serves every run
        if (hold != epoch) {
            epoch = hold
            gate.reset()
        }
        val t = now()
        val playing = busy(t)
        val was = gate.open
        val open = gate.frame(pcm, playing)
        frames.incrementAndGet()
        if (gate.zero) zero.incrementAndGet()
        if (playing) busyFrames.incrementAndGet()
        if (open) openFrames.incrementAndGet()
        if (open && !was) opens.incrementAndGet()
        if (Timing.on) {
            if (last != 0L) longestGap = maxOf(longestGap, t - last)
            last = t
        }
        return open
    }

    /** Vox refused an open as the phone was locked on a USB headset (on the audio thread). */
    fun refusedLockedUsb() {
        lockedUsb++
    }

    /** An armed run ended: its numbers, once. The gate stays as it is, as the next run's first frame resets it. */
    fun summary() {
        val n = frames.getAndSet(0)
        val z = zero.getAndSet(0)
        val o = opens.getAndSet(0)
        val f = openFrames.getAndSet(0)
        val b = busyFrames.getAndSet(0)
        val l = lockedUsb
        lockedUsb = 0L
        val gap = longestGap
        last = 0L
        longestGap = 0L
        if (n == 0L) return
        Log.i(TAG, "VOX armed run: $n frames, $z all zero, $l refused locked on USB")
        Timing.event("vox.run frames=%d zero=%d gap=%d opens=%d open=%d", n, z, gap, o, f)
        Timing.event("vox.busy frames=%d", b)
    }
}
