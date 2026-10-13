// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.codec

import android.media.MediaCodec
import android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
import android.media.MediaFormat
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Opus on the platform's MediaCodec, so no codec library ships (spike Q7). The encoder needs API 29; minSdk is 31.
// Both classes are used from one thread each and never log audio.

private const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS

/** How long encode and decode wait for an input buffer and for the first output buffer. */
private const val CODEC_WAIT_US = 10_000L

private const val FRAME_US = FRAME_MS * 1_000L

/** RFC 7845 §5.1: libopus's encoder delay at 48 kHz. Peers encode with libopus. */
internal const val PRE_SKIP_SAMPLES = 312

/** RFC 7845 §4.6: the recommended seek pre-roll. */
internal const val SEEK_PRE_ROLL_NS = 80_000_000L

/** Packets the encoder may hold for later calls; more means the codec emits faster than it is fed. */
private const val READY_MAX = 8

/**
 * 48 kHz mono, [FRAME_MS] frames, [OPUS_BITRATE] at a constant bitrate, so every packet is the same size and packet
 * sizes on the wire do not follow the speech (RFC 6562 §3). A codec that cannot hold a constant bitrate is refused
 * with IllegalStateException, which denies the burst. Packets are raw Opus, one per frame, as Mumble's legacy
 * voice packet carries them; the codec's configuration output is skipped. [outputWaitUs] is how long one call
 * waits for a packet: when none arrives in time, encode returns null and the packet comes out of a later call.
 * Throws IllegalStateException when the codec takes no input, which only a stalled codec does.
 */
internal class MediaCodecOpusEncoder(
    private val outputWaitUs: Long = CODEC_WAIT_US,
) : OpusEncoder {
    private val codec: MediaCodec =
        MediaCodec.createEncoderByType(MIME).apply {
            if (codecInfo.getCapabilitiesForType(MIME).encoderCapabilities?.isBitrateModeSupported(BITRATE_MODE_CBR) != true) {
                release()
                error("${codecInfo.name} has no constant bitrate")
            }
            val format =
                MediaFormat.createAudioFormat(MIME, SAMPLE_RATE_HZ, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, OPUS_BITRATE)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, BITRATE_MODE_CBR)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * Short.SIZE_BYTES)
                }
            startOrRelease(format, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    private val info = MediaCodec.BufferInfo()
    private val ready = ArrayDeque<ByteArray>()
    private var ptsUs = 0L

    override fun encode(pcm: ShortArray): ByteArray? {
        require(pcm.size == FRAME_SAMPLES) { "expected $FRAME_SAMPLES samples, got ${pcm.size}" }
        val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
        check(index >= 0) { "the encoder took no input" }
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm)
        codec.queueInputBuffer(index, 0, pcm.size * Short.SIZE_BYTES, ptsUs, 0)
        ptsUs += FRAME_US
        codec.drain(info, outputWaitUs) { out ->
            if (ready.size == READY_MAX) ready.removeFirst()
            ready.addLast(out.toByteArray())
        }
        return ready.removeFirstOrNull()
    }

    override fun close() = codec.stopAndRelease()
}

/**
 * Raw Opus packets of any frame duration to 48 kHz mono PCM. The codec gets the stream header that MediaCodec
 * requires: csd-0 is an RFC 7845 OpusHead, csd-1 the pre-skip and csd-2 the seek pre-roll, both in nanoseconds.
 * An empty packet, or one over the binder's MAX_OPUS_BYTES, throws IllegalArgumentException and leaves the codec as it was.
 */
internal class MediaCodecOpusDecoder : OpusDecoder {
    private val codec: MediaCodec =
        MediaCodec.createDecoderByType(MIME).apply {
            val format =
                MediaFormat.createAudioFormat(MIME, SAMPLE_RATE_HZ, 1).apply {
                    setByteBuffer("csd-0", opusHead())
                    setByteBuffer("csd-1", nanos(PRE_SKIP_SAMPLES * 1_000_000_000L / SAMPLE_RATE_HZ))
                    setByteBuffer("csd-2", nanos(SEEK_PRE_ROLL_NS))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_OPUS_BYTES) // every accepted packet fits
                }
            startOrRelease(format, 0)
        }
    private val info = MediaCodec.BufferInfo()
    private var ptsUs = 0L

    override fun decode(opus: ByteArray): ShortArray {
        // Checked before an input buffer is taken: a buffer dequeued and never queued is lost to the codec for good.
        require(opus.size in 1..MAX_OPUS_BYTES) { "Opus packet of ${opus.size} bytes" }
        val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
        check(index >= 0) { "the decoder took no input" }
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.put(opus)
        codec.queueInputBuffer(index, 0, opus.size, ptsUs, 0)
        ptsUs += FRAME_US
        val pcm = ArrayList<ShortArray>(1)
        codec.drain(info, CODEC_WAIT_US) { out ->
            val shorts = out.order(ByteOrder.nativeOrder()).asShortBuffer()
            pcm += ShortArray(shorts.remaining()).also { shorts.get(it) }
        }
        return if (pcm.size == 1) pcm[0] else pcm.flatMap { it.asList() }.toShortArray()
    }

    override fun close() = codec.stopAndRelease()
}

private fun MediaCodec.startOrRelease(
    format: MediaFormat,
    flags: Int,
) {
    try {
        configure(format, null, null, flags)
        start()
    } catch (e: IllegalStateException) {
        release()
        throw e
    } catch (e: IllegalArgumentException) {
        release()
        throw e
    }
}

/** Hands every non-configuration output buffer to [take], waiting up to [firstWaitUs] for the first one only. */
private inline fun MediaCodec.drain(
    info: MediaCodec.BufferInfo,
    firstWaitUs: Long,
    take: (ByteBuffer) -> Unit,
) {
    var waitUs = firstWaitUs
    while (true) {
        val index = dequeueOutputBuffer(info, waitUs)
        if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
        if (index < 0) continue // the output format changed: nothing to read yet
        waitUs = 0
        try {
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val out = checkNotNull(getOutputBuffer(index))
                out.position(info.offset)
                out.limit(info.offset + info.size)
                take(out)
            }
        } finally {
            releaseOutputBuffer(index, false)
        }
    }
}

private fun MediaCodec.stopAndRelease() {
    try {
        stop()
    } catch (_: IllegalStateException) {
        // Already stopped or in an error state; release still frees it.
    }
    release()
}

private fun ByteBuffer.toByteArray(): ByteArray = ByteArray(remaining()).also { get(it) }

/** RFC 7845 §5.1 identification header for one channel with no gain and mapping family 0. */
internal fun opusHead(): ByteBuffer =
    ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("OpusHead".toByteArray(Charsets.US_ASCII))
        put(1) // version
        put(1) // channels
        putShort(PRE_SKIP_SAMPLES.toShort())
        putInt(SAMPLE_RATE_HZ)
        putShort(0) // output gain
        put(0) // channel mapping family
        flip()
    }

/** A 64-bit value in native byte order, the form MediaCodec reads csd-1 and csd-2 in. */
internal fun nanos(value: Long): ByteBuffer =
    ByteBuffer
        .allocate(Long.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .putLong(value)
        .apply { flip() }
