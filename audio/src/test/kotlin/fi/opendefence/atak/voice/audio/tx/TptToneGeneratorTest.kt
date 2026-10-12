// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TptToneGeneratorTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The synthesized tones are deterministic functions of their sines and envelopes, so their shape is pinned here:
 * lengths, silent gaps, the sample range and the level. A change to any of them changes what operators hear, and
 * has to change this test too.
 */
class TptToneGeneratorTest {
    private fun samplesFor(ms: Int): Int = SAMPLE_RATE_HZ * ms / 1000

    private fun assertSilent(
        pcm: ShortArray,
        from: Int,
        until: Int,
        what: String,
    ) {
        for (i in from until until) assertEquals(0.toShort(), pcm[i], "$what at sample $i is silent")
    }

    @Test
    fun `the tones run at the mixer's 48 kHz`() {
        assertEquals(48_000, SAMPLE_RATE_HZ)
    }

    @Test
    fun `the permit tone is 150 ms of triple chirp`() {
        // 30 ms tone, 20 ms silence, 30 ms tone, 20 ms silence, 50 ms tone.
        val pcm = TptToneGenerator.generate(TptTone.PERMIT)
        assertEquals(samplesFor(150), pcm.size)
        assertEquals(150L, TptToneGenerator.durationMs(TptTone.PERMIT))
        assertSilent(pcm, samplesFor(30), samplesFor(50), "the first gap")
        assertSilent(pcm, samplesFor(80), samplesFor(100), "the second gap")
    }

    @Test
    fun `the deny tone is two 140 ms slides 50 ms apart`() {
        val pcm = TptToneGenerator.generate(TptTone.DENY)
        assertEquals(samplesFor(330), pcm.size)
        assertEquals(330L, TptToneGenerator.durationMs(TptTone.DENY))
        assertSilent(pcm, samplesFor(140), samplesFor(190), "the gap between the slides")
        assertTrue(pcm.copyOfRange(0, samplesFor(140)).any { it.toInt() != 0 })
        assertTrue(pcm.copyOfRange(samplesFor(190), pcm.size).any { it.toInt() != 0 })
    }

    @Test
    fun `the deny tone slides down in pitch`() {
        // Zero crossings per 20 ms: more at the start of a slide (380 Hz) than at its end (260 Hz).
        val pcm = TptToneGenerator.generate(TptTone.DENY)

        fun crossings(from: Int): Int = (from + 1 until from + samplesFor(20)).count { (pcm[it - 1] < 0) != (pcm[it] < 0) }
        assertTrue(crossings(samplesFor(10)) > crossings(samplesFor(110)))
    }

    @Test
    fun `the warning is two 50 ms beeps 90 ms apart`() {
        val pcm = TptToneGenerator.generate(TptTone.WARNING)
        assertEquals(samplesFor(190), pcm.size)
        assertEquals(190L, TptToneGenerator.durationMs(TptTone.WARNING))
        assertSilent(pcm, samplesFor(50), samplesFor(140), "the gap between the beeps")
    }

    @Test
    fun `every tone stays below full scale and starts and ends without a click`() {
        for (tone in TptTone.entries) {
            val pcm = TptToneGenerator.generate(tone)
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue(peak <= (0.85 * Short.MAX_VALUE).toInt() + 1, "$tone peaks at $peak")
            assertTrue(peak > Short.MAX_VALUE / 2, "$tone is loud enough to hear over voice")
            assertEquals(0.toShort(), pcm.first(), "$tone starts at zero")
            assertTrue(abs(pcm.last().toInt()) < Short.MAX_VALUE / 100, "$tone ends faded out")
        }
    }

    @Test
    fun `generation is deterministic`() {
        for (tone in TptTone.entries) {
            assertEquals(TptToneGenerator.generate(tone).toList(), TptToneGenerator.generate(tone).toList())
        }
    }

    @Test
    fun `the permit chirps sound at 910 Hz and the warning beeps at 850 Hz`() {
        // A sine of f Hz crosses zero 2f times a second: 91 times in the permit tone's last 50 ms chirp.
        fun crossings(
            pcm: ShortArray,
            fromMs: Int,
            ms: Int,
        ): Int {
            val from = samplesFor(fromMs)
            return (from + 1 until from + samplesFor(ms)).count { (pcm[it - 1] < 0) != (pcm[it] < 0) }
        }
        assertTrue(crossings(TptToneGenerator.generate(TptTone.PERMIT), 100, 50) in 89..93)
        assertTrue(crossings(TptToneGenerator.generate(TptTone.WARNING), 0, 50) in 83..87)
        assertNotEquals(
            crossings(TptToneGenerator.generate(TptTone.PERMIT), 100, 50),
            crossings(TptToneGenerator.generate(TptTone.WARNING), 0, 50),
        )
    }
}
