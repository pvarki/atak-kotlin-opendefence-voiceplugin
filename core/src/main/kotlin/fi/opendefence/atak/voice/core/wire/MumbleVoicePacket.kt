// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleVoicePacket.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.wire

import java.io.ByteArrayOutputStream

/**
 * Mumble's legacy voice packet: the body of a TCP UDPTunnel frame. Murmur 1.5 keeps this format for a client
 * that announces 1.4.0.
 *
 * Wire format (Opus):
 * - byte 0: `type << 5 | target` (type 4 = Opus; to the server target 0 = normal talk; from it the context, how the
 *   audio reached us: 0 our channel, 1 a shout, 2 a whisper, 3 a channel we listen to);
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

    /** Murmur drops a larger voice packet. */
    const val VOICE_PACKET_MAX = 1024

    /** Contexts (Mumble's AudioContext): audio in our channel, and in a channel we listen to. */
    const val CONTEXT_NORMAL = 0
    const val CONTEXT_LISTEN = 3

    private const val TERMINATOR = 1L shl 13
    private const val LENGTH_MASK = 0x1FFFL

    /**
     * A client-to-server packet: the [parse] layout without the session, which the server fills in. The packet
     * is at most [VOICE_PACKET_MAX], and an empty [opusPayload] is allowed only as a [terminator]: an empty one
     * without it is a key-up ([buildKeyUp]).
     */
    fun buildOutbound(
        sequence: Long,
        opusPayload: ByteArray,
        terminator: Boolean,
    ): ByteArray {
        require(opusPayload.isNotEmpty() || terminator) { "an empty Opus payload must be a terminator" }
        val out = ByteArrayOutputStream(opusPayload.size + 8)
        out.write(TYPE_OPUS_AUDIO shl 5) // target 0: normal talk
        writeVarint(out, sequence)
        writeVarint(out, opusPayload.size.toLong() or (if (terminator) TERMINATOR else 0L))
        out.write(opusPayload)
        require(out.size() <= VOICE_PACKET_MAX) { "voice packet of ${out.size()} bytes" }
        return out.toByteArray()
    }

    /**
     * A key-up (D41): a speaker pressed and their audio is on its way. A voice packet with an empty payload that is not
     * a terminator, which no Opus encoder sends: Murmur 1.5 relays it, and receivers that predate D41 drop it unplayed
     * (this plugin's [parse] before it, the browser client's player).
     */
    fun buildKeyUp(sequence: Long): ByteArray {
        val out = ByteArrayOutputStream(8)
        out.write(TYPE_OPUS_AUDIO shl 5) // target 0: normal talk
        writeVarint(out, sequence)
        writeVarint(out, 0) // no payload, no terminator
        return out.toByteArray()
    }

    // Mumble's varint encoder for the values a voice packet carries, which are never negative.
    private fun writeVarint(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        require(value >= 0) { "negative varint $value" }
        if (value >= 0x1_0000_0000L) {
            out.write(0xF4)
            return writeBigEndian(out, value, 8)
        }
        // The length prefix ORed into the value's top byte; the 32-bit form puts 0xF0 in a byte of its own.
        when {
            value < 0x80L -> out.write(value.toInt())
            value < 0x4000L -> writeBigEndian(out, value or 0x8000L, 2)
            value < 0x20_0000L -> writeBigEndian(out, value or 0xC0_0000L, 3)
            value < 0x1000_0000L -> writeBigEndian(out, value or 0xE000_0000L, 4)
            else -> writeBigEndian(out, value or 0xF0_0000_0000L, 5)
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
        val session: Long,
        val sequence: Long,
        val opusPayload: ByteArray,
        val terminator: Boolean,
        val context: Int,
    )

    /**
     * A server-to-client packet, or null when it is not Opus or is malformed: over [VOICE_PACKET_MAX], a
     * truncated or negative varint, or a payload past the end. An empty payload without the terminator is a key-up.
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
        val opus = payload.copyOfRange(r.pos, r.pos + opusLen)
        return Parsed(session, sequence, opus, terminator, header and 0x1F)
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
