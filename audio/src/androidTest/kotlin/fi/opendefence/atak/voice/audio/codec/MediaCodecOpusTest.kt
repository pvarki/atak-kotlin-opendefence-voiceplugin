// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.codec

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The platform Opus codec on a real handset or emulator (the owner runs these; plan §8.2). The JVM has no
 * MediaCodec, so these are the only tests of [MediaCodecOpusEncoder] and [MediaCodecOpusDecoder].
 */
@RunWith(AndroidJUnit4::class)
class MediaCodecOpusTest {
    private fun tone(frame: Int): ShortArray =
        ShortArray(FRAME_SAMPLES) { i ->
            val t = (frame * FRAME_SAMPLES + i).toDouble() / SAMPLE_RATE_HZ
            (TONE_AMPLITUDE * sin(2 * PI * TONE_HZ * t)).toInt().toShort()
        }

    private fun rms(pcm: List<Short>): Double = sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)

    @Test
    fun roundTripKeepsTheSignal() {
        val encoder = MediaCodecOpusEncoder()
        val decoder = MediaCodecOpusDecoder()
        try {
            val packets = (0 until FRAMES).flatMap { encoder.encode(tone(it)) } + encoder.finish()
            assertTrue("the encoder emitted ${packets.size} packets for $FRAMES frames", packets.size >= FRAMES)
            packets.forEach { assertTrue("a ${it.size}-byte packet", it.size in 1..MAX_OPUS_BYTES) }
            val pcm = packets.flatMap { decoder.decode(it).asList() }
            assertTrue("decoded ${pcm.size} samples", pcm.size >= (packets.size - HELD_MAX) * FRAME_SAMPLES)
            // Past the codec's start-up, the tone comes back at roughly its level (a sine's RMS is amplitude/√2).
            val settled = rms(pcm.drop(pcm.size / 2))
            assertTrue("decoded RMS $settled", settled > TONE_AMPLITUDE / sqrt(2.0) / 2)
        } finally {
            encoder.close()
            decoder.close()
        }
    }

    @Test
    fun everyPacketIsTheSameSize() {
        // Silence, a tone and full-scale noise: at a variable bitrate their packet sizes would differ widely.
        val random = Random(SEED)
        val frames =
            List(FRAMES) { ShortArray(FRAME_SAMPLES) } +
                List(FRAMES) { tone(it) } +
                List(FRAMES) { ShortArray(FRAME_SAMPLES) { random.nextInt().toShort() } }
        val encoder = MediaCodecOpusEncoder()
        try {
            val sizes = frames.flatMap { encoder.encode(it) }.map { it.size }.toSet()
            assertEquals(setOf(CBR_BYTES), sizes)
        } finally {
            encoder.close()
        }
    }

    @Test
    fun everyFrameComesOutOfItsOwnCall() {
        val encoder = MediaCodecOpusEncoder()
        try {
            // The configuration output comes first and must not end the first call's wait (M2: one frame late).
            assertEquals(1, encoder.encode(tone(0)).size)
            val packets = (1 until FRAMES).sumOf { encoder.encode(tone(it)).size }
            assertEquals(FRAMES - 1, packets)
        } finally {
            encoder.close()
        }
    }

    @Test
    fun everyPacketTheCodecHeldComesOutOfTheNextCall() {
        val encoder = MediaCodecOpusEncoder(outputWaitUs = 0)
        try {
            // No wait: the codec falls behind, then catches up while nothing takes its output.
            val early = (0 until 3).sumOf { encoder.encode(tone(it)).size }
            Thread.sleep(CATCH_UP_MS)
            val late = encoder.encode(tone(3)).size
            assertTrue("$early packets early, then $late from one call", early + late >= 3)
        } finally {
            encoder.close()
        }
    }

    @Test
    fun theEndOfTheStreamGivesTheHeldAudio() {
        val encoder = MediaCodecOpusEncoder()
        try {
            val packets = (0 until FRAMES).sumOf { encoder.encode(tone(it)).size }
            val tail = encoder.finish()
            assertEquals(FRAMES, packets)
            assertTrue("${tail.size} packets at the end of the stream", tail.isNotEmpty())
            assertEquals(setOf(CBR_BYTES), tail.map { it.size }.toSet())
        } finally {
            encoder.close()
        }
    }

    @Test
    fun aDrainGivesEveryPacketsAudioTheCodecStillHolds() {
        val encoder = MediaCodecOpusEncoder()
        val decoder = MediaCodecOpusDecoder()
        try {
            val packets = (0 until FRAMES).flatMap { encoder.encode(tone(it)) }
            val decoded = packets.sumOf { decoder.decode(it).size }
            Thread.sleep(CATCH_UP_MS) // whatever the codec still holds is ready now
            val drained = decoder.drain().size
            val due = packets.size * FRAME_SAMPLES - PRE_SKIP_SAMPLES // all but the decoder's pre-skip
            assertTrue("$decoded samples decoded and $drained drained of $due", decoded + drained >= due)
            assertEquals("a second drain finds nothing", 0, decoder.drain().size)
        } finally {
            encoder.close()
            decoder.close()
        }
    }

    @Test
    fun malformedPacketIsRefusedWithoutHarm() {
        val decoder = MediaCodecOpusDecoder()
        try {
            assertThrows(IllegalArgumentException::class.java) { decoder.decode(ByteArray(0)) }
            assertThrows(IllegalArgumentException::class.java) { decoder.decode(ByteArray(OVERSIZED_PACKET)) }
            // A code-3 TOC byte that announces 63 frames with no data behind it: invalid by RFC 6716 §3.2.5.
            val garbage = byteArrayOf(0xFF.toByte(), 0xFF.toByte()) + ByteArray(8) { 0xFF.toByte() }
            try {
                val pcm = decoder.decode(garbage)
                assertTrue("${pcm.size} samples from a malformed packet", pcm.size <= MAX_FRAME_SAMPLES)
            } catch (e: IllegalStateException) {
                // MediaCodec rejected it; the caller replaces the decoder.
            }
        } finally {
            decoder.close()
        }
    }

    @Test
    fun oversizedPacketsLeaveTheDecoderWorking() {
        val encoder = MediaCodecOpusEncoder()
        val decoder = MediaCodecOpusDecoder()
        try {
            val packets = (0 until FRAMES).flatMap { encoder.encode(tone(it)) }
            // More refusals than a codec has input buffers: a refused packet must never hold one.
            repeat(OVERSIZED_REPEATS) {
                assertThrows(IllegalArgumentException::class.java) { decoder.decode(ByteArray(MAX_OPUS_BYTES + 1)) }
            }
            val pcm = packets.flatMap { decoder.decode(it).asList() }
            assertTrue("decoded ${pcm.size} samples after the refusals", pcm.size >= (packets.size - HELD_MAX) * FRAME_SAMPLES)
        } finally {
            encoder.close()
            decoder.close()
        }
    }

    @Test
    fun aPacketTooLateForItsCallComesOutOfTheNext() {
        val encoder = MediaCodecOpusEncoder(outputWaitUs = 0)
        try {
            // No wait: the codec cannot have encoded the first frame yet, and its configuration output is skipped.
            assertEquals(0, encoder.encode(tone(0)).size)
            var packets = 0
            for (frame in 1 until FRAMES) {
                Thread.sleep(FRAME_MS.toLong())
                packets += encoder.encode(tone(frame)).size
            }
            assertTrue("$packets packets once the codec had time", packets >= FRAMES - 1)
            assertThrows(IllegalArgumentException::class.java) { encoder.encode(ShortArray(FRAME_SAMPLES / 2)) }
        } finally {
            encoder.close()
        }
    }

    @Test
    fun aClosedCodecRefusesWork() {
        val encoder = MediaCodecOpusEncoder()
        encoder.close()
        assertThrows(IllegalStateException::class.java) { encoder.encode(tone(0)) }
        assertTrue("never given a frame, it has nothing to end", encoder.finish().isEmpty())
        val decoder = MediaCodecOpusDecoder()
        decoder.close()
        assertThrows(IllegalStateException::class.java) { decoder.decode(ByteArray(1)) }
    }

    private companion object {
        const val FRAMES = 50
        const val SEED = 7
        const val HELD_MAX = 3 // packets a decoder may still hold at the end of a stream
        const val TONE_HZ = 440.0
        const val TONE_AMPLITUDE = 8_000.0
        const val CBR_BYTES = OPUS_BITRATE / Byte.SIZE_BITS * FRAME_MS / 1000
        const val CATCH_UP_MS = 200L
        const val MAX_OPUS_BYTES = 1000 // the binder's limit (plan §2.4)
        const val OVERSIZED_PACKET = 1 shl 20
        const val OVERSIZED_REPEATS = 64
        const val MAX_FRAME_SAMPLES = 5760 // 120 ms, Opus's longest frame
    }
}
