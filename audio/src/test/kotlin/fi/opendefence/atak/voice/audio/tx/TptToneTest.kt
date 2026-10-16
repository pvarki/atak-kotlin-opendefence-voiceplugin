// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TptToneTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The tone set. XV stored a chosen permit-tone style, NONE among them, in a preference; here one setting turns all
 * the tones on or off, with no style to choose, so the lookup tests go and the set itself is what is pinned.
 */
class TptToneTest {
    @Test
    fun `the tones are exactly permit, deny and warning`() {
        assertEquals(listOf("PERMIT", "DENY", "WARNING"), TptTone.entries.map { it.name })
    }
}
