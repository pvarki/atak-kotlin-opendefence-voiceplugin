// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleMessageType.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.wire

/**
 * Mumble's TCP control-channel message types and frame header. A frame is a uint16 big-endian type, a uint32
 * big-endian length and that many bytes of payload. Only the ids v1 sends or dispatches are kept; each is the
 * message's index in upstream Mumble.proto.
 */
internal object MumbleMessageType {
    const val VERSION = 0
    const val UDP_TUNNEL = 1
    const val AUTHENTICATE = 2
    const val PING = 3
    const val REJECT = 4
    const val SERVER_SYNC = 5
    const val CHANNEL_REMOVE = 6
    const val CHANNEL_STATE = 7
    const val USER_REMOVE = 8
    const val USER_STATE = 9
    const val PERMISSION_DENIED = 12
    const val PERMISSION_QUERY = 20

    /** The frame header: a 2-byte type and a 4-byte length. */
    const val HEADER_BYTES = 6

    /** A decoded frame header. [length] is the unsigned 32-bit value, so it is never negative. */
    class Header(
        val type: Int,
        val length: Long,
    )

    /** One frame, header and [body] in a single array, so that it goes out in one write. */
    fun frame(
        type: Int,
        body: ByteArray,
    ): ByteArray {
        require(type in 0..0xFFFF) { "message type $type" }
        val n = body.size
        val header =
            byteArrayOf(
                (type shr 8).toByte(),
                type.toByte(),
                (n ushr 24).toByte(),
                (n shr 16).toByte(),
                (n shr 8).toByte(),
                n.toByte(),
            )
        return header + body
    }

    /** Decodes the first [HEADER_BYTES] of [bytes]. */
    fun header(bytes: ByteArray): Header {
        require(bytes.size >= HEADER_BYTES) { "a header is $HEADER_BYTES bytes, got ${bytes.size}" }

        fun u(i: Int) = bytes[i].toLong() and 0xFF
        return Header(
            type = ((u(0) shl 8) or u(1)).toInt(),
            length = (u(2) shl 24) or (u(3) shl 16) or (u(4) shl 8) or u(5),
        )
    }
}
