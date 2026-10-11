// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MumbleMessageTypeTest {
    @Test
    fun `the header is a big-endian uint16 type and uint32 length, then the body`() {
        val body = ByteArray(0x010203) { 7 }
        val frame = MumbleMessageType.frame(MumbleMessageType.PERMISSION_QUERY, body)
        assertContentEquals(byteArrayOf(0x00, 0x14, 0x00, 0x01, 0x02, 0x03), frame.copyOf(MumbleMessageType.HEADER_BYTES))
        assertEquals(MumbleMessageType.HEADER_BYTES + body.size, frame.size)
        assertContentEquals(body, frame.copyOfRange(MumbleMessageType.HEADER_BYTES, frame.size))
    }

    @Test
    fun `a header decodes what frame encodes`() {
        val header = MumbleMessageType.header(MumbleMessageType.frame(0xFFFF, ByteArray(300)))
        assertEquals(0xFFFF, header.type)
        assertEquals(300L, header.length)
    }

    @Test
    fun `a length above Int MAX_VALUE stays positive`() {
        // A hostile length must never turn negative and slip under a frame cap.
        val header = MumbleMessageType.header(byteArrayOf(0x00, 0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        assertEquals(MumbleMessageType.UDP_TUNNEL, header.type)
        assertEquals(0xFFFFFFFFL, header.length)
    }

    @Test
    fun `out-of-range types and short headers are refused`() {
        assertFailsWith<IllegalArgumentException> { MumbleMessageType.frame(-1, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { MumbleMessageType.frame(0x10000, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { MumbleMessageType.header(ByteArray(5)) }
    }

    @Test
    fun `type ids follow the Mumble protocol`() {
        // Each upstream Mumble.proto message name with its index there, so a swap of two ids fails.
        val expected =
            mapOf(
                "Version" to 0,
                "UDPTunnel" to 1,
                "Authenticate" to 2,
                "Ping" to 3,
                "Reject" to 4,
                "ServerSync" to 5,
                "ChannelRemove" to 6,
                "ChannelState" to 7,
                "UserRemove" to 8,
                "UserState" to 9,
                "PermissionDenied" to 12,
                "PermissionQuery" to 20,
            )
        val actual =
            with(MumbleMessageType) {
                mapOf(
                    "Version" to VERSION,
                    "UDPTunnel" to UDP_TUNNEL,
                    "Authenticate" to AUTHENTICATE,
                    "Ping" to PING,
                    "Reject" to REJECT,
                    "ServerSync" to SERVER_SYNC,
                    "ChannelRemove" to CHANNEL_REMOVE,
                    "ChannelState" to CHANNEL_STATE,
                    "UserRemove" to USER_REMOVE,
                    "UserState" to USER_STATE,
                    "PermissionDenied" to PERMISSION_DENIED,
                    "PermissionQuery" to PERMISSION_QUERY,
                )
            }
        assertEquals(expected, actual)
    }
}
