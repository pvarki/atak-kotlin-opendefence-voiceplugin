// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The high-pass's corner (VOICE-ROADMAP §1.3): hum, handling rumble and DC stay out of the level, and speech's formants
 * lose nothing. The response is -47 dB at 10 Hz, -19.1 at 50 (mains), -7.8 at 100, -3.0 at 150, -0.26 at 300, and 0
 * from 1 kHz.
 */
private const val HPF_HZ = 150.0

/** The default start threshold, -48 dBFS: Mumla's default detection threshold, 50 of 100 on a 1 + dB/96 scale. */
private const val START_DBFS = -48.0

/** The hold after the last frame at or over the continue threshold: Mumla's 250 ms, in 20 ms frames rounded up. */
private const val HOLD_FRAMES = 13

/**
 * The continue threshold for a start threshold of [start], both in dBFS: Mumble's own pair, as its Audio Wizard sets
 * the lower threshold to 0.9 times the upper on its 1 + dB/96 scale. That is 0.9 × [start] - 9.6 dB: -52.8 at -48.
 */
internal fun keepFor(start: Double): Double = 0.9 * start - 9.6

/** A level of 0 dBFS: a full-scale square wave's, whose mean square is 32768². */
private val FULL_SCALE_DB = 20 * log10(32768.0)

// RBJ's 2nd-order Butterworth high-pass (Q = 1/√2) at HPF_HZ, computed once and normalised by a0 = 1 + alpha; b2 is b0.
// Its pole radius is 0.98621, a 1.5 ms time constant, so a reset disturbs at most one frame, inside the warm-up.
private val W = 2 * PI * HPF_HZ / SAMPLE_RATE_HZ
private val ALPHA = sin(W) / sqrt(2.0)
private val B0 = (1 + cos(W)) / 2 / (1 + ALPHA)
private val B1 = -(1 + cos(W)) / (1 + ALPHA)
private val A1 = -2 * cos(W) / (1 + ALPHA)
private val A2 = (1 - ALPHA) / (1 + ALPHA)

/** The level of [energy] summed over [samples] high-passed samples, in dBFS: -∞ for none, which no threshold reaches. */
private fun dbfs(
    energy: Double,
    samples: Int,
): Double = 10 * log10(energy / samples) - FULL_SCALE_DB

/**
 * VOX's level gate (VOICE-ROADMAP §1.3, M6b), fed the armed record's frames one at a time ([frame]). A frame's level is
 * taken after a [HPF_HZ] high-pass, and the gate detects speech as Mumble's clients do, by that level against two fixed
 * thresholds, with no noise floor. A frame is loud at or over [threshold]: the start threshold ([start]) while the gate
 * is closed, the lower continue threshold ([keep]) while it is open. Two loud frames in a row open the gate, the second
 * one's last 10 ms as well, which keeps clicks out; it then stays open for [HOLD_FRAMES] frames after the last loud
 * one, as Mumble's desktop client keeps talking over the lower of its two thresholds and Mumla holds for 250 ms. An
 * all-zero frame (a silenced, dead or not yet live input) restarts the filter and only counts the hold down: neither the
 * warm-up nor an onset counts it.
 *
 * For its first [warmFrames] live frames after construction and each [reset] the gate decides nothing, so a new input's
 * cold start opens nothing: a cold SCO chipset's hiss and its uplink's underruns, which transmit's cold-SCO path waits
 * out too (VOX_WARM_FRAMES). This costs an onset in that time, never an open.
 *
 * A busy frame, one that may hold audio playing (VoxBusy, D3), still runs the filter, so its state stays continuous, but
 * earns no warm-up credit, decides no onset and leaves no loud frame for the next one to pair with: an onset's two
 * frames both come after the busy window (P18). An open gate counts its hold as before, and a loud busy frame refreshes
 * it, so the wearer's burst is not cut by incoming voice; so can the net's echo over SCO, or another app's sound, keep
 * a burst on air. A busy frame that would have decided an onset on a warm, closed gate is marked [suppressed], once a
 * loud stretch: an armed run's summary counts the onsets that playback kept from going out (VoxDetector).
 *
 * It keeps two filter values, the thresholds and the last frame's level, never a sample. A frame takes no lock and
 * allocates nothing. It is not thread safe: VoxDetector serializes the capture threads of successive runs, whose last
 * and first reads can overlap.
 */
internal class VoxGate(
    private val warmFrames: Int,
) {
    private var s1 = 0.0 // the high-pass's state, in transposed direct form II
    private var s2 = 0.0
    private var live = 0 // warm-up frames so far
    private var prevLoud = false
    private var hold = 0 // frames the gate stays open after this one, while nothing is loud
    private var wasLoud = false // the last frame was loud, busy or not: a suppressed onset's first frame
    private var heldBack = false // an onset was suppressed since the last frame that was not loud

    /** Whether the gate is open after the last frame. */
    var open = false
        private set

    /** Whether the last frame was all zero (M6a's counter). */
    var zero = false
        private set

    /** Whether the last frame was busy and would have decided an onset, but for the busy rule: once a loud stretch. */
    var suppressed = false
        private set

    /** The last frame's level after the high-pass, in dBFS: -∞ for an all-zero one. */
    var level = Double.NEGATIVE_INFINITY
        private set

    /** The start threshold, in dBFS: two frames in a row at or over it open a closed gate. */
    var start = START_DBFS
        private set

    /** The continue threshold, in dBFS: each frame at or over it refreshes an open gate's hold. */
    var keep = keepFor(START_DBFS)
        private set

    /** The level that makes the next frame loud, in dBFS: [start] while the gate is closed, [keep] while it is open. */
    val threshold: Double
        get() = if (open) keep else start

    /** The start threshold becomes [dbfs], and the continue threshold the one that goes with it ([keepFor]). */
    fun startAt(dbfs: Double) {
        start = dbfs
        keep = keepFor(dbfs)
    }

    /** Whether the gate is open after [pcm], [busy] or not: one pass over it, then the decision. */
    fun frame(
        pcm: ShortArray,
        busy: Boolean = false,
    ): Boolean {
        val half = pcm.size / 2
        var any = 0
        var e1 = 0.0 // the first half's energy
        var e2 = 0.0 // the last half's
        var z1 = s1
        var z2 = s2
        for (i in pcm.indices) {
            val s = pcm[i].toInt()
            any = any or s
            val x = s.toDouble()
            val y = B0 * x + z1
            z1 = B1 * x - A1 * y + z2
            z2 = B0 * x - A2 * y
            if (i < half) e1 += y * y else e2 += y * y
        }
        zero = any == 0
        suppressed = false
        if (zero) {
            level = Double.NEGATIVE_INFINITY
            s1 = 0.0
            s2 = 0.0
            prevLoud = false
            wasLoud = false
            heldBack = false
            countDown()
            return open
        }
        s1 = z1
        s2 = z2
        level = dbfs(e1 + e2, pcm.size)
        val loud = level >= threshold
        val afterLoud = wasLoud
        wasLoud = loud
        if (!loud) heldBack = false
        if (busy) {
            prevLoud = false
            if (open) {
                if (loud) hold = HOLD_FRAMES else countDown()
            } else if (live >= warmFrames && afterLoud && loud && !heldBack && dbfs(e2, pcm.size - half) >= start) {
                suppressed = true // the onset this frame would decide, were nothing playing
                heldBack = true
            }
            return open
        }
        if (live < warmFrames) {
            live++
            return false
        }
        if (open) {
            if (loud) hold = HOLD_FRAMES else countDown()
        } else if (prevLoud && loud && dbfs(e2, pcm.size - half) >= start) {
            open = true
            hold = HOLD_FRAMES
        }
        prevLoud = loud
        return open
    }

    /** A new input: the filter and the warm-up start over, and an open gate closes. */
    fun reset() {
        s1 = 0.0
        s2 = 0.0
        live = 0
        prevLoud = false
        wasLoud = false
        heldBack = false
        open = false
    }

    /** One frame with nothing loud: the gate stays open for exactly the hold, and closes on the frame after it. */
    private fun countDown() {
        if (!open) return
        if (hold == 0) open = false else hold--
    }
}
