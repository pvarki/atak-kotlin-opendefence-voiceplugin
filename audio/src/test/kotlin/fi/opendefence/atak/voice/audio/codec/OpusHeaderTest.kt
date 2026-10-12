// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.codec

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The stream header MediaCodec's Opus decoder needs before the first packet. A wrong byte here fails only on a
 * device, as a decoder that refuses to configure or plays at the wrong rate, so the layout is pinned on the JVM.
 */
class OpusHeaderTest {
    private fun ByteBuffer.bytes(): ByteArray = ByteArray(remaining()).also { duplicate().get(it) }

    @Test
    fun `OpusHead follows RFC 7845 for one channel at 48 kHz`() {
        val head = opusHead()
        assertEquals(19, head.remaining())
        val bytes = head.bytes()
        assertContentEquals("OpusHead".toByteArray(Charsets.US_ASCII), bytes.copyOfRange(0, 8))
        assertEquals(1, bytes[8].toInt(), "version")
        assertEquals(1, bytes[9].toInt(), "channels")
        val le = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(PRE_SKIP_SAMPLES, le.getShort(10).toInt(), "pre-skip")
        assertEquals(SAMPLE_RATE_HZ, le.getInt(12), "input sample rate")
        assertEquals(0, le.getShort(16).toInt(), "output gain")
        assertEquals(0, bytes[18].toInt(), "mapping family")
    }

    @Test
    fun `csd values are 64-bit nanoseconds in native order`() {
        val value = nanos(SEEK_PRE_ROLL_NS)
        assertEquals(Long.SIZE_BYTES, value.remaining())
        assertEquals(SEEK_PRE_ROLL_NS, ByteBuffer.wrap(value.bytes()).order(ByteOrder.nativeOrder()).getLong())
    }

    @Test
    fun `frames are 20 ms of 48 kHz mono at a fixed 32 kbps`() {
        assertEquals(960, FRAME_SAMPLES)
        assertEquals(32_000, OPUS_BITRATE)
    }
}
