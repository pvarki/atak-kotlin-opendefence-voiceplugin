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
 * VOX's detector, a stub in M6a: it counts the armed record's frames ([onFrame], on the capture thread) and those
 * that are all zero, and logs one numbers-only summary per armed run ([summary], on the audio thread). It keeps no
 * frame and logs no level. TIMING adds the longest gap between frames, which the device check reads.
 */
internal class VoxDetector(
    private val now: () -> Long = System::nanoTime,
) {
    private val frames = AtomicLong()
    private val zero = AtomicLong()

    @Volatile private var last = 0L

    @Volatile private var longestGap = 0L

    fun onFrame(pcm: ShortArray) {
        frames.incrementAndGet()
        if (pcm.all { it == 0.toShort() }) zero.incrementAndGet()
        if (!Timing.on) return
        val t = now()
        if (last != 0L) longestGap = maxOf(longestGap, t - last)
        last = t
    }

    /** An armed run ended: its numbers, once. */
    fun summary() {
        val n = frames.getAndSet(0)
        val z = zero.getAndSet(0)
        val gap = longestGap
        last = 0L
        longestGap = 0L
        if (n == 0L) return
        Log.i(TAG, "VOX armed run: $n frames, $z all zero")
        Timing.event("vox.run frames=%d zero=%d gap=%d", n, z, gap)
    }
}
