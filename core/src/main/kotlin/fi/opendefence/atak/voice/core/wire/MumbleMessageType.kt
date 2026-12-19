// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/mumble/MumbleMessageType.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.wire

import java.nio.ByteBuffer

/**
 * Mumble's TCP control-channel message types and frame header. A frame is a uint16 big-endian type, a uint32
 * big-endian length and that many bytes of payload. Only the ids ODVoice sends or dispatches are kept; each is the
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

    /** One frame, header and [body] in a single array, so that it goes out in one write. */
    fun frame(
        type: Int,
        body: ByteArray,
    ): ByteArray {
        require(type in 0..0xFFFF) { "message type $type" }
        return ByteBuffer // big-endian
            .allocate(Short.SIZE_BYTES + Int.SIZE_BYTES + body.size)
            .putShort(type.toShort())
            .putInt(body.size)
            .put(body)
            .array()
    }
}
