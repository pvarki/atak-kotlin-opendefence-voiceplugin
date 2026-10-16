// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.codec

import kotlin.test.Test
import kotlin.test.assertEquals

/** The audio a packet carries, read from its TOC byte (RFC 6716 §3.1), as the jitter buffer counts a burst's place. */
class OpusSamplesTest {
    private fun samples(vararg bytes: Int) = opusSamples(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test
    fun `one frame of each mode and size`() {
        assertEquals(FRAME_SAMPLES, samples(31 shl 3, 0), "CELT fullband 20 ms, as the platform encoder sends")
        assertEquals(120, samples(16 shl 3), "CELT 2.5 ms")
        assertEquals(480, samples(12 shl 3), "hybrid 10 ms")
        assertEquals(960, samples(13 shl 3), "hybrid 20 ms")
        assertEquals(480, samples(0), "SILK 10 ms")
        assertEquals(1920, samples(2 shl 3), "SILK 40 ms")
        assertEquals(2880, samples(3 shl 3), "SILK 60 ms")
    }

    @Test
    fun `frame counts multiply, and a packet too short to tell carries nothing`() {
        assertEquals(2 * FRAME_SAMPLES, samples(31 shl 3 or 1), "code 1: two frames")
        assertEquals(2 * FRAME_SAMPLES, samples(31 shl 3 or 2, 5), "code 2: two frames")
        assertEquals(3 * FRAME_SAMPLES, samples(31 shl 3 or 3, 3), "code 3: the count byte's frames")
        assertEquals(0, samples(31 shl 3 or 3), "code 3 with no count byte")
        assertEquals(0, samples())
    }
}
