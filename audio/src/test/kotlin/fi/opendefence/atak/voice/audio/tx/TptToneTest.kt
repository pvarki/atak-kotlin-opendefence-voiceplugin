// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TptToneTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The tone set. XV stored a chosen permit-tone style, NONE among them, in a preference; v1 has no tone setting, so
 * the lookup tests go and the set itself is what is pinned: a silent permit tone would let the microphone key
 * without the operator hearing it (REV 1).
 */
class TptToneTest {
    @Test
    fun `the tones are exactly permit, deny and warning`() {
        assertEquals(listOf("PERMIT", "DENY", "WARNING"), TptTone.entries.map { it.name })
    }

    @Test
    fun `every tone is audible`() {
        for (tone in TptTone.entries) {
            val pcm = TptToneGenerator.generate(tone)
            assertTrue(pcm.isNotEmpty(), "$tone has PCM")
            assertTrue(pcm.any { it.toInt() != 0 }, "$tone is not silence")
        }
    }

    @Test
    fun `no two tones sound the same`() {
        val pcm = TptTone.entries.map { TptToneGenerator.generate(it).toList() }
        for (i in pcm.indices) {
            for (j in i + 1 until pcm.size) {
                assertFalse(pcm[i] == pcm[j], "${TptTone.entries[i]} and ${TptTone.entries[j]} differ")
            }
        }
    }
}
