// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleVoicePacket.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.wire

import java.io.ByteArrayOutputStream

/**
 * Mumble's legacy voice packet: the body of a TCP UDPTunnel frame. Murmur 1.5 keeps this format for a client
 * that announces 1.4.0.
 *
 * Wire format (Opus):
 * - byte 0: `type << 5 | target` (type 4 = Opus; target 0 = normal talk);
 * - varint: the speaker's session (server to client only);
 * - varint: the sequence number;
 * - varint: the Opus header, bit 13 = terminator and bits 0..12 = payload length;
 * - the Opus payload, which a terminator may leave empty;
 * - optional positional audio, ignored.
 *
 * Varints follow Mumble's voice packet documentation: the top bits of the first byte select the length.
 */
internal object MumbleVoicePacket {
    const val TYPE_OPUS_AUDIO = 4
    const val TARGET_NORMAL_TALK = 0

    /** Murmur drops a larger voice packet. */
    const val VOICE_PACKET_MAX = 1024

    /** Targets 1..30 are whisper targets; 31 is the server loopback, which no client sends to its net. */
    private const val MAX_TARGET = 30

    private const val TERMINATOR = 1L shl 13
    private const val LENGTH_MASK = 0x1FFFL

    /**
     * A client-to-server packet: the [parse] layout without the session, which the server fills in.
     * [target] is 0..30, the packet at most [VOICE_PACKET_MAX], and an empty [opusPayload] is allowed only
     * as a [terminator].
     */
    fun buildOutbound(
        target: Int,
        sequence: Long,
        opusPayload: ByteArray,
        terminator: Boolean,
    ): ByteArray {
        require(target in 0..MAX_TARGET) { "voice target $target" }
        require(opusPayload.isNotEmpty() || terminator) { "an empty Opus payload must be a terminator" }
        val out = ByteArrayOutputStream(opusPayload.size + 8)
        out.write((TYPE_OPUS_AUDIO shl 5) or target)
        writeVarint(out, sequence)
        writeVarint(out, opusPayload.size.toLong() or (if (terminator) TERMINATOR else 0L))
        out.write(opusPayload)
        require(out.size() <= VOICE_PACKET_MAX) { "voice packet of ${out.size()} bytes" }
        return out.toByteArray()
    }

    // Mumble's varint encoder for the values a voice packet carries, which are never negative.
    private fun writeVarint(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        require(value >= 0) { "negative varint $value" }
        when {
            value < 0x80L -> {
                out.write(value.toInt())
            }

            value < 0x4000L -> {
                out.write(((value shr 8) or 0x80).toInt())
                out.write((value and 0xFF).toInt())
            }

            value < 0x200000L -> {
                out.write(((value shr 16) or 0xC0).toInt())
                out.write(((value shr 8) and 0xFF).toInt())
                out.write((value and 0xFF).toInt())
            }

            value < 0x10000000L -> {
                out.write(((value shr 24) or 0xE0).toInt())
                out.write(((value shr 16) and 0xFF).toInt())
                out.write(((value shr 8) and 0xFF).toInt())
                out.write((value and 0xFF).toInt())
            }

            value < 0x100000000L -> {
                out.write(0xF0)
                writeBigEndian(out, value, 4)
            }

            else -> {
                out.write(0xF4)
                writeBigEndian(out, value, 8)
            }
        }
    }

    private fun writeBigEndian(
        out: ByteArrayOutputStream,
        value: Long,
        bytes: Int,
    ) {
        for (shift in (bytes - 1) * 8 downTo 0 step 8) {
            out.write(((value ushr shift) and 0xFF).toInt())
        }
    }

    class Parsed(
        val target: Int,
        val session: Long,
        val sequence: Long,
        val opusPayload: ByteArray,
        val terminator: Boolean,
    )

    /**
     * A server-to-client packet, or null when it is not Opus or is malformed: over [VOICE_PACKET_MAX], a
     * truncated or negative varint, a payload past the end, or an empty payload without the terminator.
     */
    fun parse(payload: ByteArray): Parsed? {
        if (payload.isEmpty() || payload.size > VOICE_PACKET_MAX) return null
        val header = payload[0].toInt() and 0xFF
        if ((header shr 5) != TYPE_OPUS_AUDIO) return null
        val r = Reader(payload, 1)
        val session = r.readVarint() ?: return null
        val sequence = r.readVarint() ?: return null
        val opusHeader = r.readVarint() ?: return null
        val terminator = (opusHeader and TERMINATOR) != 0L
        val opusLen = (opusHeader and LENGTH_MASK).toInt()
        if (r.pos + opusLen > payload.size) return null
        if (opusLen == 0 && !terminator) return null
        val opus = payload.copyOfRange(r.pos, r.pos + opusLen)
        return Parsed(header and 0x1F, session, sequence, opus, terminator)
    }

    private class Reader(
        val buf: ByteArray,
        var pos: Int,
    ) {
        private fun next(): Long? = if (pos < buf.size) (buf[pos++].toLong() and 0xFF) else null

        private fun bigEndian(bytes: Int): Long? {
            var v = 0L
            repeat(bytes) { v = (v shl 8) or (next() ?: return null) }
            return v
        }

        /** Null for a truncated varint, or for a negative value, which no voice packet field carries. */
        fun readVarint(): Long? {
            val b0 = next() ?: return null
            return when {
                b0 and 0x80L == 0x00L -> b0
                b0 and 0xC0L == 0x80L -> bigEndian(1)?.let { ((b0 and 0x3F) shl 8) or it }
                b0 and 0xE0L == 0xC0L -> bigEndian(2)?.let { ((b0 and 0x1F) shl 16) or it }
                b0 and 0xF0L == 0xE0L -> bigEndian(3)?.let { ((b0 and 0x0F) shl 24) or it }
                b0 and 0xFCL == 0xF0L -> bigEndian(4)
                b0 and 0xFCL == 0xF4L -> bigEndian(8)?.takeIf { it >= 0 }
                else -> null
            }
        }
    }
}
