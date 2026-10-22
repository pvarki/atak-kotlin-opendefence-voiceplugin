// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The M6a detector stub: numbers only, once per armed run. */
class VoxDetectorTest {
    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @Test
    fun `an armed run's summary counts its frames and the silent ones, once, and TIMING adds the longest gap`() {
        var t = 0L
        val detector = VoxDetector { t }
        detector.summary() // no run yet: no line
        Timing.on = true
        try {
            t = 1_000L
            detector.onFrame(ShortArray(FRAME_SAMPLES))
            t = 21_001_000L
            detector.onFrame(ShortArray(FRAME_SAMPLES) { 3 })
            detector.summary()
            detector.summary()
        } finally {
            Timing.on = false
        }
        assertEquals(
            listOf("VOX armed run: 2 frames, 1 all zero", "TIMING vox.run frames=2 zero=1 gap=21000000"),
            Log.lines.map { it.substringAfter(": ").substringBefore(" t=") },
        )
    }
}
