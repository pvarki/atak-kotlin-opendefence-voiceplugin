// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.tx.COLD_SCO_HOLD_MS
import fi.opendefence.atak.voice.audio.tx.PRIME_ALIVE_COLD_MS
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

/**
 * The live frames VOX's gate decides nothing after each new input, 1 s: transmit's cold-SCO path, which waits for
 * [PRIME_ALIVE_COLD_MS] of live audio and then [COLD_SCO_HOLD_MS] more while the uplink modem underruns. Kept here, so
 * VoxGate.kt imports nothing from transmit.
 */
internal const val VOX_WARM_FRAMES = ((PRIME_ALIVE_COLD_MS + COLD_SCO_HOLD_MS) / FRAME_MS).toInt()

/** The frames of a second: each DEBUG line of levels covers this many. */
private const val SECOND_FRAMES = 1_000 / FRAME_MS

/** [x] to a tenth, as every level and time the detector logs. */
private fun tenths(x: Double) = "%.1f".format(Locale.ROOT, x)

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
 * contends for it. Each frame is judged once, at its time on [now]'s clock, for [whose] audio may play in it: busy
 * frames decide no onset (VoxBusy).
 *
 * It logs one numbers-only summary per armed run ([summary], on the audio thread), so a release build shows VOX
 * sending over audio that plays, or kept from sending by it: the run's frames and the all-zero ones; VOX's opens that
 * went on air and their time there in whole seconds ([onAir], from Vox); the frames those bursts sent while our audio
 * or another app's played; the samples of incoming voice playback drained unheard while they were on air, on the
 * half-duplex routes ([drained]); the onsets playback suppressed; and the opens Vox refused as busy ([refusedBusy]) or
 * as the phone was locked on a USB headset ([refusedLockedUsb]). In TIMING it adds the longest gap between frames,
 * which the device check reads, the gate's opens and open frames, which a silent dry run counts, and the busy frames.
 *
 * It keeps no frame. From what the gate shows around each frame it logs at INFO each open of the gate, with the opening
 * frame's level and the threshold, and each close, a new input's reset among them, with the time the gate stayed open;
 * and with [levels], at DEBUG, for each second of an input's frames the highest and lowest frame level, the floor, the
 * threshold and the loud frames. Levels are in dBFS and times in seconds, to a tenth; no line is logged per frame.
 */
internal class VoxDetector(
    private val gate: VoxGate = VoxGate(VOX_WARM_FRAMES),
    private val now: () -> Long = System::nanoTime,
    // Each second's levels: with log.tag.ODVoice at DEBUG as the voice service starts, which Timing reads too.
    private val levels: Boolean = Log.isLoggable(TAG, Log.DEBUG),
    private val whose: (at: Long) -> Int, // whose audio may play in a frame read at [at]: VoxBusy.whose's flags
) {
    private val frames = AtomicLong()
    private val zero = AtomicLong()
    private val opens = AtomicLong()
    private val openFrames = AtomicLong()
    private val busyFrames = AtomicLong()
    private val suppressed = AtomicLong()
    private val sentOurs = AtomicLong() // frames VOX's bursts sent while our audio played
    private val sentOthers = AtomicLong() // and while another app's did
    private val unheard = AtomicLong() // incoming voice samples drained while VOX's burst was on air

    /** The hold of the input [gate] hears, under [onFrame]'s lock like the gate. Holds count from 1. */
    private var epoch = 0

    // Under onFrame's lock too: the frames the gate has stayed open, and the second of levels under way.
    private var openFor = 0
    private var second = 0
    private var top = 0.0
    private var bottom = 0.0
    private var loud = 0

    @Volatile private var last = 0L

    @Volatile private var longestGap = 0L

    /** VOX's burst is on air: the audio thread's ([onAir]), read on the capture thread. */
    @Volatile private var sending = false

    // The audio thread's, like summary(): VOX's opens on air, their time there so far, and its opens refused as busy
    // and as locked on USB.
    private var aired = 0L
    private var airNs = 0L
    private var since = 0L // the running burst's time on air counts from here
    private var refused = 0L
    private var lockedUsb = 0L

    /** A frame released under [hold]: the gate decides on it, and the decision is counted. True while the gate is open. */
    @Synchronized fun onFrame(
        pcm: ShortArray,
        hold: Int,
    ): Boolean {
        if (hold < epoch) return false // a stopped run's last read: holds only grow, as one count serves every run
        val was = gate.open // ahead of a reset, so its close is logged too
        if (hold != epoch) {
            epoch = hold
            gate.reset()
            second = 0 // a new input's levels start a second of their own
        }
        val t = now()
        val playing = whose(t)
        val threshold = gate.threshold // what this frame must reach to be loud
        val open = gate.frame(pcm, playing != 0)
        frames.incrementAndGet()
        if (gate.zero) zero.incrementAndGet()
        if (gate.suppressed) suppressed.incrementAndGet()
        if (playing != 0) busyFrames.incrementAndGet()
        if (open && sending) { // a frame VOX's burst sends (CaptureLoop)
            if ((playing and BUSY_OURS) != 0) sentOurs.incrementAndGet()
            if ((playing and BUSY_OTHERS) != 0) sentOthers.incrementAndGet()
        }
        if (open) openFrames.incrementAndGet()
        if (open && !was) opens.incrementAndGet()
        logLevels(open, was, threshold)
        if (Timing.on) {
            if (last != 0L) longestGap = maxOf(longestGap, t - last)
            last = t
        }
        return open
    }

    /**
     * The gate's open or close after the frame it judged against [threshold], and with [levels] the second's levels:
     * from what the gate shows around a frame, never from how it decides.
     */
    private fun logLevels(
        open: Boolean,
        was: Boolean,
        threshold: Double,
    ) {
        val level = gate.level
        if (open) openFor++
        if (open && !was) Log.i(TAG, "VOX gate opened: level ${tenths(level)} dBFS, threshold ${tenths(threshold)} dBFS")
        if (was && !open) {
            Log.i(TAG, "VOX gate closed after ${tenths(openFor * FRAME_MS / 1_000.0)} s")
            openFor = 0
        }
        if (!levels) return
        if (second == 0) {
            top = level
            bottom = level
            loud = 0
        }
        top = maxOf(top, level)
        bottom = minOf(bottom, level)
        if (level >= threshold) loud++
        if (++second < SECOND_FRAMES) return
        second = 0
        Log.d(
            TAG,
            "VOX levels: max ${tenths(top)} dBFS, min ${tenths(bottom)} dBFS, floor ${tenths(gate.floor)} dBFS, " +
                "threshold ${tenths(gate.threshold)} dBFS, $loud loud frames",
        )
    }

    /**
     * VOX's burst went on air, or came off it (Vox, on the audio thread). The frames the gate holds open in between are
     * the ones the capture loop sends under the burst's number, but for a frame or two in flight at either end.
     */
    fun onAir(on: Boolean) {
        if (on == sending) return
        val t = now()
        if (on) {
            aired++
            since = t
        } else {
            airNs += t - since
        }
        sending = on
    }

    /**
     * Playback drained [samples] of incoming voice unheard (on the writer's thread): a wired or USB route plays none
     * while transmitting (half-duplex, D42). Counted while VOX's burst is on air, but for a pull or two at either end.
     */
    fun drained(samples: Int) {
        if (sending) unheard.addAndGet(samples.toLong())
    }

    /** Vox refused an open as busy (on the audio thread): voice waiting, queued or playing, or the frame rule. */
    fun refusedBusy() {
        refused++
    }

    /** Vox refused an open as the phone was locked on a USB headset (on the audio thread). */
    fun refusedLockedUsb() {
        lockedUsb++
    }

    /**
     * An armed run ended: its numbers, once. The gate stays as it is, as the next run's first frame resets it. A burst
     * still on air counts its time so far here, the rest with the next run.
     */
    fun summary() {
        val n = frames.getAndSet(0)
        val z = zero.getAndSet(0)
        val o = opens.getAndSet(0)
        val f = openFrames.getAndSet(0)
        val b = busyFrames.getAndSet(0)
        val u = suppressed.getAndSet(0)
        val ours = sentOurs.getAndSet(0)
        val others = sentOthers.getAndSet(0)
        val d = unheard.getAndSet(0)
        if (sending) {
            val t = now()
            airNs += t - since
            since = t
        }
        val a = aired
        val s = (airNs / 1e9).roundToLong() // whole seconds, to the nearest
        val r = refused
        val l = lockedUsb
        aired = 0L
        airNs = 0L
        refused = 0L
        lockedUsb = 0L
        val gap = longestGap
        last = 0L
        longestGap = 0L
        if (n == 0L) return
        val sent =
            "$a opens on air for $s s, $ours frames sent while ours played, $others while other apps' played, " +
                "$d incoming voice samples drained unheard"
        Log.i(TAG, "VOX armed run: $n frames, $z all zero, $sent, $u onsets suppressed, $r refused busy, $l refused locked on USB")
        Timing.event("vox.run frames=%d zero=%d gap=%d opens=%d open=%d", n, z, gap, o, f)
        Timing.event("vox.busy frames=%d", b)
    }
}
