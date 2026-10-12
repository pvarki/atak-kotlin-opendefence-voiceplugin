// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/TptToneGenerator.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import kotlin.math.PI
import kotlin.math.sin

/**
 * Synthesizes the [TptTone]s as 48 kHz mono PCM, the playback mixer's format. Every tone is a code-generated sine
 * shape from public approximations of land-mobile-radio cues; no sampled audio. The output is deterministic.
 */
internal object TptToneGenerator {
    /** Each tone is regenerated on request; none is longer than a third of a second. */
    fun generate(tone: TptTone): ShortArray =
        when (tone) {
            TptTone.PERMIT -> permit()
            TptTone.DENY -> deny()
            TptTone.WARNING -> warning()
        }

    /** The length of [tone]'s PCM in milliseconds. */
    fun durationMs(tone: TptTone): Long = generate(tone).size * 1000L / SAMPLE_RATE_HZ

    /** A triple chirp at 910 Hz, 30 ms twice with 20 ms gaps, then 50 ms: 150 ms in all (P25 style). */
    private fun permit(): ShortArray {
        val chirp = samples(30)
        val gap = samples(20)
        val out = ShortArray(2 * (chirp + gap) + samples(50))
        fillSine(out, 0, chirp, 910.0)
        fillSine(out, chirp + gap, chirp, 910.0)
        fillSine(out, 2 * (chirp + gap), samples(50), 910.0)
        return out
    }

    /**
     * Two descending slides, 380 to 260 Hz, of 140 ms each with 50 ms between them: 330 ms. Distinct from every
     * other tone, so a refusal is heard without looking at the screen.
     */
    private fun deny(): ShortArray {
        val toneN = samples(140)
        val gapN = samples(50)
        val out = ShortArray(toneN * 2 + gapN)
        val attack = samples(3)
        val release = samples(20)
        for (rep in 0..1) {
            var phase = 0.0
            val base = rep * (toneN + gapN)
            for (i in 0 until toneN) {
                val freq = 380.0 + (260.0 - 380.0) * i / toneN
                phase += 2.0 * PI * freq / SAMPLE_RATE_HZ
                out[base + i] = sample(sin(phase) * envelope(0.85, i, toneN, attack, release))
            }
        }
        return out
    }

    /** Two beeps at 850 Hz, 50 ms each with 90 ms between them: 190 ms. Reads as "heads up", not as a lost link. */
    private fun warning(): ShortArray {
        val beep = samples(50)
        val gap = samples(90)
        val out = ShortArray(beep * 2 + gap)
        fillSine(out, 0, beep, 850.0, peakAmp = 0.80)
        fillSine(out, beep + gap, beep, 850.0, peakAmp = 0.80)
        return out
    }

    /** A sine with an attack of at most 2 ms and a release of at most 4 ms, so segment edges never click. */
    private fun fillSine(
        out: ShortArray,
        offset: Int,
        n: Int,
        freqHz: Double,
        peakAmp: Double = 0.85,
    ) {
        val step = 2.0 * PI * freqHz / SAMPLE_RATE_HZ
        val attack = (n / 8).coerceAtMost(samples(2))
        val release = (n / 4).coerceAtMost(samples(4))
        for (i in 0 until n) out[offset + i] = sample(sin(step * i) * envelope(peakAmp, i, n, attack, release))
    }

    private fun envelope(
        peak: Double,
        i: Int,
        n: Int,
        attack: Int,
        release: Int,
    ): Double {
        var amp = peak
        if (attack > 0 && i < attack) amp *= i.toDouble() / attack
        val tailStart = n - release
        if (release > 0 && i > tailStart) amp *= (1.0 - (i - tailStart).toDouble() / release).coerceIn(0.0, 1.0)
        return amp
    }

    private fun sample(v: Double): Short =
        (v * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    private fun samples(ms: Int): Int = SAMPLE_RATE_HZ * ms / 1000
}
