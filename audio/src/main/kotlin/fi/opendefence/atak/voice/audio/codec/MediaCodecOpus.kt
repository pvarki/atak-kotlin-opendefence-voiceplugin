// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.codec

import android.media.MediaCodec
import android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
import android.media.MediaFormat
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.MAX_OPUS_BYTES
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

// Opus on the platform's MediaCodec, so no codec library ships (spike Q7). The encoder needs API 29; minSdk is 31.
// Both classes are used from one thread each and never log audio.

private const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS

/** How long encode and decode wait for an input buffer, and for output. */
private const val CODEC_WAIT_US = 10_000L

private const val FRAME_US = FRAME_MS * 1_000L

/** RFC 7845 §5.1: libopus's encoder delay at 48 kHz. Peers encode with libopus. */
internal const val PRE_SKIP_SAMPLES = 312

/** RFC 7845 §4.6: the recommended seek pre-roll. */
internal const val SEEK_PRE_ROLL_NS = 80_000_000L

/** The process's first encoder logs its codec's component name, a platform name, for diagnosis. */
private val encoderNamed = AtomicBoolean()

/**
 * 48 kHz mono, [FRAME_MS] frames, [OPUS_BITRATE] at a constant bitrate, so every packet is the same size and packet
 * sizes on the wire do not follow the speech (RFC 6562 §3). A codec that cannot hold a constant bitrate is refused
 * with IllegalStateException, which denies the burst. Packets are raw Opus, one per frame, as Mumble's legacy
 * voice packet carries them. A call waits up to [outputWaitUs] in all until the codec has put out a packet for every
 * frame given so far, then returns every packet it has: one too late for its own call comes out of the next. The
 * codec's configuration output is skipped and never ends the wait. [finish] pushes libopus's last [PRE_SKIP_SAMPLES]
 * samples out with one frame of silence, in one more packet, on every Android version (END_OF_STREAM drains them on
 * some only); an encoder never given a frame returns none. Throws IllegalStateException when the codec takes no
 * input, which only a stalled codec does.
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
    private var ptsUs = 0L
    private var frames = 0L // given to the codec
    private var packets = 0L // put out by it

    init {
        if (encoderNamed.compareAndSet(false, true)) Log.i(TAG, "opus encoder ${codec.name}")
    }

    override fun encode(pcm: ShortArray): List<ByteArray> {
        require(pcm.size == FRAME_SAMPLES) { "expected $FRAME_SAMPLES samples, got ${pcm.size}" }
        val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
        check(index >= 0) { "the encoder took no input" }
        val input = checkNotNull(codec.getInputBuffer(index))
        input.clear()
        input.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm)
        codec.queueInputBuffer(index, 0, pcm.size * Short.SIZE_BYTES, ptsUs, 0)
        ptsUs += FRAME_US
        frames++
        return output { packets >= frames }
    }

    override fun finish(): List<ByteArray> = if (frames == 0L) emptyList() else encode(ShortArray(FRAME_SAMPLES))

    override fun close() = codec.stopAndRelease()

    /** Every packet the codec has, oldest first, once [done] or once [outputWaitUs] has passed. */
    private inline fun output(done: () -> Boolean): List<ByteArray> {
        val out = ArrayList<ByteArray>(1)
        val deadline = System.nanoTime() + outputWaitUs * 1_000
        while (true) {
            val waitUs = if (done()) 0L else ((deadline - System.nanoTime()) / 1_000).coerceAtLeast(0)
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return out
            if (index < 0) continue // the output format changed: nothing to read yet
            try {
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                    packets++
                    out += codec.outputAt(index, info).toByteArray()
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
        }
    }
}

/**
 * Raw Opus packets of any frame duration to 48 kHz mono PCM. The codec gets the stream header that MediaCodec
 * requires: csd-0 is an RFC 7845 OpusHead, csd-1 the pre-skip and csd-2 the seek pre-roll, both in nanoseconds.
 * An empty packet, or one over the binder's MAX_OPUS_BYTES, throws IllegalArgumentException and leaves the codec as it was.
 * A decode waits up to [CODEC_WAIT_US] for the codec's first output and returns every output it has; [drain] waits up
 * to [CODEC_WAIT_US] for the first only while a packet decoded has put out nothing yet, and then writes such packets
 * off, so a codec that drops one costs one wait.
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
    private var given = 0L // packets queued
    private var taken = 0L // outputs taken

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
        given++
        return outputs(CODEC_WAIT_US)
    }

    override fun drain(): ShortArray = outputs(if (taken < given) CODEC_WAIT_US else 0).also { given = taken }

    override fun close() = codec.stopAndRelease()

    /** Every output the codec has, waiting up to [firstWaitUs] for the first. */
    private fun outputs(firstWaitUs: Long): ShortArray {
        val pcm = ArrayList<ShortArray>(1)
        codec.drain(info, firstWaitUs) { out ->
            taken++
            val shorts = out.order(ByteOrder.nativeOrder()).asShortBuffer()
            pcm += ShortArray(shorts.remaining()).also { shorts.get(it) }
        }
        return if (pcm.size == 1) pcm[0] else pcm.flatMap { it.asList() }.toShortArray()
    }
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
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) take(outputAt(index, info))
        } finally {
            releaseOutputBuffer(index, false)
        }
    }
}

/** The output buffer at [index], set to the data [info] describes. */
private fun MediaCodec.outputAt(
    index: Int,
    info: MediaCodec.BufferInfo,
): ByteBuffer =
    checkNotNull(getOutputBuffer(index)).apply {
        position(info.offset)
        limit(info.offset + info.size)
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
