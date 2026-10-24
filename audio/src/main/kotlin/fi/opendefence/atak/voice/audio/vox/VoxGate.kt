// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.security.SecureRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The high-pass's corner (VOICE-ROADMAP §1.3): hum, handling rumble and DC stay out of the level, and speech's formants
 * lose nothing. The response is -47 dB at 10 Hz, -19.1 at 50 (mains), -7.8 at 100, -3.0 at 150, -0.26 at 300, and 0
 * from 1 kHz.
 */
private const val HPF_HZ = 150.0

/**
 * A frame this far over the floor is loud (VOICE-ROADMAP §1.3). Stationary noise's 99.9th-percentile frame lies up to
 * 5.1 dB over its mean (an 80 Hz-wide whine; white noise 0.6), and the floor settles 0 to 1.9 dB under the mean, which
 * leaves about 5 dB of margin.
 */
private const val OPEN_DB = 12.0

/**
 * The floor's lower clamp, so the threshold never drops under -60 dBFS. Under the call mode's noise suppression the
 * floor sits near -110 dBFS (D51), where 12 dB more opens on any faint sound. -60 dBFS is 16 dB from each of transmit's
 * tuned levels (PRIME_RMS_FLOOR, -76 dBFS; PRIME_RMS_FLOOR_COLD, -44) and 34 dB under -26 dBFS speech. The floor is
 * clamped, not the threshold, so a quiet room re-adapts from -72 dBFS, not from -110.
 */
private const val FLOOR_MIN_DBFS = -72.0

/**
 * The floor's fall a frame, 50 dB/s: it follows a real fall in noise within a second. A near-silent dropout pulls it
 * down as fast, so the noise's return can open the gate once, the more readily the narrower the noise: in 300 trials
 * each, 10 frames (200 ms) never opened in white or pink noise, but opened 6 % of the time in brown noise and 30 to
 * 40 % in a drone or a whine. There 8 frames opened 1 to 3 %, and 6 frames opened the whine once in 2,000 trials.
 */
private const val FLOOR_DOWN_DB = 1.0

/**
 * The floor's rise a frame, 10 dB/s: it outruns an AGC that raises its gain in silence. WebRTC's AGC2 caps its gain
 * changes at 6 dB/s (max_gain_change_db_per_second, api/audio/audio_processing.h), and ramps of up to 12 dB/s opened
 * nothing.
 */
private const val FLOOR_UP_DB = 0.2

/**
 * Loud frames in a row (1 s) that leave the floor alone. Speech dips under the threshold within a second and a noise
 * step does not, so the floor climbs under the step, and a step that opened the gate is let go in 2.3 to 7.9 s.
 */
private const val SUSTAIN_FRAMES = 50

/** The hold's fixed part, 800 ms after the last loud frame (D3). */
private const val HOLD_FRAMES = 40

/** The half-life of the hold's random tail, 250 ms (VOICE-ROADMAP §1.3; RFC 6562 §4). */
private const val TAIL_HALF_LIFE_FRAMES = 12.5

/**
 * The whole hold's cap, 2 s: the roadmap's "capped at 2 s", read as a cap on the hold rather than on its tail (owner
 * question 1), so the tail is at most 60 frames.
 */
private const val HOLD_MAX_FRAMES = 100

/**
 * The frames the gate stays open after a burst's last loud frame, for a uniform [u] in [0, 1): [HOLD_FRAMES] and an
 * exponential tail, P(tail >= k frames) = 2^(-k/12.5) up to [HOLD_MAX_FRAMES] in all. The tail's median is 12 frames
 * (240 ms) and its mean 338 ms, and 3.6 % of tails reach the cap. Drawn once a burst, as RFC 6562's per-talkspurt
 * overhang (P16): where a burst ends does not mark where its speech ended.
 */
internal fun holdFrames(u: Double): Int =
    HOLD_FRAMES + minOf(HOLD_MAX_FRAMES - HOLD_FRAMES, floor(-TAIL_HALF_LIFE_FRAMES * log2(1 - u)).toInt())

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
 * taken after a [HPF_HZ] high-pass, and the floor follows the noise under it. Two frames in a row [OPEN_DB] over the
 * floor open the gate, the second one's last 10 ms as well, which keeps clicks out; it then stays open for [holdFrames]
 * frames after the last loud one, drawn from [uniform] at construction and at each close, so an open draws nothing. An
 * all-zero frame (a silenced, dead or not yet live input) restarts the filter and only counts the hold down: neither the
 * floor nor the warm-up hears it.
 *
 * For its first [warmFrames] live frames after construction and each [reset] the gate decides nothing, and the floor
 * takes any rise at once while falling [FLOOR_DOWN_DB] a frame. This fails closed: a cold chipset's hiss, a settling AGC
 * or speech in the warm-up leaves the floor at or above the input, which costs a missed onset, never an open.
 *
 * A busy frame, one that may hold audio playing (VoxBusy, D3), still runs the filter, so its state stays continuous, but
 * earns no warm-up credit, moves no floor, decides no onset and leaves no loud frame for the next one to pair with: an
 * onset's two frames both come after the busy window (P18), and a floor the echo canceller pulled down under playback
 * cannot open the gate on the room's noise when it returns. It leaves the loud run as it is, so the floor still climbs
 * under a noise step between busy frames, and a step that opened the gate is let go through recurring playback. An
 * open gate counts its hold as before, and a loud busy frame refreshes it, so the wearer's burst is not cut by incoming
 * voice; so can the net's echo over SCO, or another app's sound, keep a burst on air. A busy frame that would have
 * decided an onset on a warm, closed gate is marked [suppressed], once a loud stretch: an armed run's summary counts
 * the onsets that playback kept from going out (VoxDetector).
 *
 * It keeps two filter values, the floor and the last frame's level, never a sample. A frame takes no lock and allocates
 * nothing, but for the close that ends each burst, in [frame] or [reset]: it draws the next hold from [uniform], whose
 * default SecureRandom locks and allocates. It is not thread safe: VoxDetector serializes the capture threads of
 * successive runs, whose last and first reads can overlap.
 */
internal class VoxGate(
    private val warmFrames: Int,
    private val uniform: () -> Double = SecureRandom()::nextDouble, // the tail's source; tests pass fixed values
) {
    private var s1 = 0.0 // the high-pass's state, in transposed direct form II
    private var s2 = 0.0
    private var live = 0 // warm-up frames so far
    private var prevLoud = false
    private var loudRun = 0 // loud frames in a row, busy ones not counted
    private var hold = 0 // frames the gate stays open after this one, while nothing is loud
    private var nextHold = holdFrames(uniform()) // the next burst's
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

    /** The noise floor, in dBFS. */
    var floor = FLOOR_MIN_DBFS
        private set

    /** The level that makes the next frame loud: [OPEN_DB] over the floor, in dBFS. */
    val threshold: Double
        get() = floor + OPEN_DB

    /** Whether the gate is open after [pcm], [busy] or not: one pass over it, then the decision and the floor's update. */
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
            loudRun = 0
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
                if (loud) hold = nextHold else countDown()
            } else if (live >= warmFrames && afterLoud && loud && !heldBack && dbfs(e2, pcm.size - half) >= threshold) {
                suppressed = true // the onset this frame would decide, were nothing playing
                heldBack = true
            }
            return open
        }
        if (live < warmFrames) {
            live++
            floor = maxOf(level, floor - FLOOR_DOWN_DB, FLOOR_MIN_DBFS)
            return false
        }
        if (open) {
            if (loud) hold = nextHold else countDown()
        } else if (prevLoud && loud && dbfs(e2, pcm.size - half) >= threshold) {
            open = true
            hold = nextHold
        }
        prevLoud = loud
        loudRun = if (loud) loudRun + 1 else 0
        // Falls with the level; rises when quiet, or a second into a loud run; else holds, as speech dips within a second.
        floor =
            when {
                level < floor -> max(level, floor - FLOOR_DOWN_DB)
                !loud || loudRun >= SUSTAIN_FRAMES -> min(level, floor + FLOOR_UP_DB)
                else -> floor
            }.coerceAtLeast(FLOOR_MIN_DBFS)
        return open
    }

    /** A new input: the filter, the floor and the warm-up start over, and an open gate closes. */
    fun reset() {
        s1 = 0.0
        s2 = 0.0
        floor = FLOOR_MIN_DBFS
        live = 0
        prevLoud = false
        wasLoud = false
        heldBack = false
        loudRun = 0
        if (open) close()
    }

    /** One frame with nothing loud: the gate stays open for exactly the hold, and closes on the frame after it. */
    private fun countDown() {
        if (!open) return
        if (hold == 0) close() else hold--
    }

    /** The burst is over: the next one's hold is drawn now, so an open draws nothing. */
    private fun close() {
        open = false
        nextHold = holdFrames(uniform())
    }
}
