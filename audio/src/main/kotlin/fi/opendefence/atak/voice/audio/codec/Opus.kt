// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/OpusEncoder.kt and app/src/main/java/com/atakmap/android/xv/audio/OpusDecoder.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.codec

/** Opus runs at 48 kHz mono, as Mumble's legacy voice packets and the browser client carry it. */
internal const val SAMPLE_RATE_HZ = 48_000

/** One transmitted frame, also the browser's frame (plan §5.3). */
internal const val FRAME_MS = 20

/** 960 samples. */
internal const val FRAME_SAMPLES = SAMPLE_RATE_HZ / 1000 * FRAME_MS

/**
 * The audio an Opus [packet] carries, in samples at 48 kHz: its TOC byte's frame duration (CELT 2.5, 5, 10 or 20 ms,
 * hybrid 10 or 20, SILK 10, 20, 40 or 60) times its frame count (RFC 6716 §3.1); 0 for a packet too short to tell.
 */
internal fun opusSamples(packet: ByteArray): Int {
    if (packet.isEmpty()) return 0
    val toc = packet[0].toInt() and 0xFF
    val frames =
        when (toc and 0x3) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 0
        }
    val size = (toc shr 3) and 0x3
    val frame =
        when {
            toc and 0x80 != 0 -> SAMPLE_RATE_HZ / 400 shl size
            toc and 0x60 == 0x60 -> if (toc and 0x08 != 0) SAMPLE_RATE_HZ / 50 else SAMPLE_RATE_HZ / 100
            size == 3 -> SAMPLE_RATE_HZ * 3 / 50
            else -> SAMPLE_RATE_HZ / 100 shl size
        }
    return frames * frame
}

/** Fixed (N14): the binder has no bitrate setting, so the server's max_bandwidth is only logged, never obeyed. */
internal const val OPUS_BITRATE = 32_000

/**
 * PCM to raw Opus packets, the form Mumble's legacy voice packet carries. Stateful: one instance per outgoing
 * stream, used from one thread. The one implementation is [MediaCodecOpusEncoder]; the interface is the test seam
 * the transmit tests use (plan §11.8).
 */
internal interface OpusEncoder {
    /**
     * Encodes one [FRAME_SAMPLES] frame. Returns every packet the codec has ready, oldest first: this frame's, after
     * any an earlier call could not wait for. Empty while the codec still holds its output.
     */
    fun encode(pcm: ShortArray): List<ByteArray>

    /**
     * Ends the stream: one more packet carrying the audio the codec still holds back, after any still due; none for
     * an encoder never given a frame. Only close may follow.
     */
    fun finish(): List<ByteArray>

    /** Releases the codec. The encoder is unusable afterwards. */
    fun close()
}

/**
 * Raw Opus packets to mono PCM. Stateful: one instance per speaker, used from one thread. The one
 * implementation is [MediaCodecOpusDecoder]; the interface is the test seam the playback tests use.
 */
internal interface OpusDecoder {
    /**
     * Decodes one packet of any frame duration. The result may be empty while the codec holds its output; the
     * codec's configuration output is never returned. Throws on a packet the codec cannot take.
     */
    fun decode(opus: ByteArray): ShortArray

    /** At a burst's end: the audio the codec still holds of the packets decoded, empty when it holds none. */
    fun drain(): ShortArray

    /** Whether the codec still holds output of a packet decoded, which a later decode or [drain] returns. */
    val holding: Boolean
        get() = false

    /** Releases the codec. The decoder is unusable afterwards. */
    fun close()
}
