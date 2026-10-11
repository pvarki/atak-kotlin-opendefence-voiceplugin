// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/transport/mumble/MumbleVoicePacketTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.core.wire

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wire-format tests for Mumble voice packets: the build path (we emit, the server parses) and the parse path
 * (the server emits, we decode). A varint regression in either direction cannot be debugged from a field log:
 * the Opus payload arrives under the wrong session or sequence, or the server silently drops it.
 */
class MumbleVoicePacketTest {
    // The server-to-client shape of an outbound packet: the server inserts the speaker's session after byte 0.
    private fun serverShape(
        outbound: ByteArray,
        session: ByteArray = byteArrayOf(0x05),
    ) = byteArrayOf(outbound[0]) + session + outbound.copyOfRange(1, outbound.size)

    private fun frame(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    @Test
    fun `outbound packet header encodes type 4 and target 0 for normal talk`() {
        val bytes = MumbleVoicePacket.buildOutbound(MumbleVoicePacket.TARGET_NORMAL_TALK, 1L, byteArrayOf(1, 2, 3), false)
        assertEquals(0x80.toByte(), bytes[0]) // (4 shl 5) or 0
    }

    @Test
    fun `outbound packet preserves the target in the low 5 bits`() {
        val bytes = MumbleVoicePacket.buildOutbound(target = 7, sequence = 1L, opusPayload = byteArrayOf(0), terminator = false)
        assertEquals(0x87.toByte(), bytes[0])
    }

    @Test
    fun `small sequence encodes in one byte`() {
        // header(1) + sequence(1) + opus header(1) + opus(3)
        assertEquals(6, MumbleVoicePacket.buildOutbound(0, 1L, byteArrayOf(1, 2, 3), false).size)
    }

    @Test
    fun `sequence at the 14-bit boundary encodes in two bytes`() {
        val bytes = MumbleVoicePacket.buildOutbound(0, 0x80L, byteArrayOf(1), false)
        assertEquals(5, bytes.size) // header(1) + sequence(2) + opus header(1) + opus(1)
        assertEquals(0x80.toByte(), bytes[1])
    }

    @Test
    fun `every varint length round-trips at its boundaries`() {
        val lengths =
            mapOf(
                0L to 1,
                0x7FL to 1,
                0x80L to 2,
                0x3FFFL to 2,
                0x4000L to 3,
                0x1FFFFFL to 3,
                0x200000L to 4,
                0xFFFFFFFL to 4,
                0x10000000L to 5,
                0xFFFFFFFFL to 5,
                0x100000000L to 9,
                Long.MAX_VALUE to 9,
            )
        for ((sequence, length) in lengths) {
            val bytes = MumbleVoicePacket.buildOutbound(0, sequence, byteArrayOf(0x42), false)
            assertEquals(1 + length + 1 + 1, bytes.size, "sequence $sequence")
            val parsed = assertNotNull(MumbleVoicePacket.parse(serverShape(bytes)), "sequence $sequence")
            assertEquals(sequence, parsed.sequence)
            assertEquals(5L, parsed.session)
            assertContentEquals(byteArrayOf(0x42), parsed.opusPayload)
        }
    }

    @Test
    fun `terminator flag is encoded in opus header bit 13`() {
        val with = MumbleVoicePacket.buildOutbound(0, 1L, byteArrayOf(1), terminator = true)
        val without = MumbleVoicePacket.buildOutbound(0, 1L, byteArrayOf(1), terminator = false)
        // 1 or 0x2000 leaves the 7-bit range, so the opus header grows by one byte.
        assertEquals(without.size + 1, with.size)
        assertTrue(assertNotNull(MumbleVoicePacket.parse(serverShape(with))).terminator)
    }

    @Test
    fun `a terminator-only packet round-trips with an empty payload`() {
        val bytes = MumbleVoicePacket.buildOutbound(0, 9L, ByteArray(0), terminator = true)
        val parsed = assertNotNull(MumbleVoicePacket.parse(serverShape(bytes)))
        assertTrue(parsed.terminator)
        assertEquals(9L, parsed.sequence)
        assertEquals(0, parsed.opusPayload.size)
    }

    @Test
    fun `a terminator-only packet from the server parses`() {
        // opus header 0x2000: terminator, length 0, as a 14-bit varint (0xA0 0x00).
        val parsed = assertNotNull(MumbleVoicePacket.parse(frame(0x80, 0x05, 0x07, 0xA0, 0x00)))
        assertTrue(parsed.terminator)
        assertEquals(5L, parsed.session)
        assertEquals(0, parsed.opusPayload.size)
    }

    @Test
    fun `build refuses what parse would refuse`() {
        assertFailsWith<IllegalArgumentException> { MumbleVoicePacket.buildOutbound(0, 1L, ByteArray(0), false) }
        // header(1) + sequence(1) + opus header(2) + opus: one byte over the cap
        assertFailsWith<IllegalArgumentException> {
            MumbleVoicePacket.buildOutbound(0, 1L, ByteArray(MumbleVoicePacket.VOICE_PACKET_MAX - 3), false)
        }
        assertFailsWith<IllegalArgumentException> { MumbleVoicePacket.buildOutbound(0, -1L, byteArrayOf(1), false) }
    }

    @Test
    fun `build refuses a target outside 0 to 30 instead of masking it`() {
        // Masked, -1 became 31 (server loopback: the net hears nothing) and 32 became 0 (normal talk).
        for (target in listOf(-1, 31, 32)) {
            assertFailsWith<IllegalArgumentException>("target $target") {
                MumbleVoicePacket.buildOutbound(target, 1L, byteArrayOf(1), false)
            }
        }
        assertEquals(0x9E.toByte(), MumbleVoicePacket.buildOutbound(30, 1L, byteArrayOf(1), false)[0])
    }

    @Test
    fun `the largest outbound packet fills the voice packet cap`() {
        // header(1) + sequence(1) + opus header(2) + opus
        val opus = ByteArray(MumbleVoicePacket.VOICE_PACKET_MAX - 4) { it.toByte() }
        assertEquals(MumbleVoicePacket.VOICE_PACKET_MAX, MumbleVoicePacket.buildOutbound(0, 1L, opus, false).size)
    }

    @Test
    fun `a server packet at the voice packet cap parses`() {
        val len = MumbleVoicePacket.VOICE_PACKET_MAX - 5 // header, session, sequence and a two-byte opus header
        val opus = ByteArray(len) { it.toByte() }
        val bytes = frame(0x80, 0x05, 0x07, 0x80 or (len shr 8), len and 0xFF) + opus
        assertEquals(MumbleVoicePacket.VOICE_PACKET_MAX, bytes.size)
        assertContentEquals(opus, assertNotNull(MumbleVoicePacket.parse(bytes)).opusPayload)
    }

    @Test
    fun `parse rejects an empty payload`() {
        assertNull(MumbleVoicePacket.parse(ByteArray(0)))
    }

    @Test
    fun `parse rejects non-Opus packet types`() {
        assertNull(MumbleVoicePacket.parse(frame(1 shl 5, 0, 0, 0))) // type 1, ping
    }

    @Test
    fun `parse extracts session sequence and opus payload from a server-shaped frame`() {
        val opus = frame(0x11, 0x22, 0x33, 0x44)
        val parsed = assertNotNull(MumbleVoicePacket.parse(frame(0x80, 0x05, 0x07, opus.size) + opus))
        assertEquals(0, parsed.target)
        assertEquals(5L, parsed.session)
        assertEquals(7L, parsed.sequence)
        assertFalse(parsed.terminator)
        assertContentEquals(opus, parsed.opusPayload)
    }

    @Test
    fun `parse ignores trailing positional audio`() {
        val parsed = assertNotNull(MumbleVoicePacket.parse(frame(0x80, 0x05, 0x07, 1, 0x42) + ByteArray(12)))
        assertContentEquals(byteArrayOf(0x42), parsed.opusPayload)
    }

    @Test
    fun `parse detects the terminator bit`() {
        // opus header 0x2001: terminator, length 1, as a 14-bit varint (0xA0 0x01).
        val parsed = assertNotNull(MumbleVoicePacket.parse(frame(0x80, 0x01, 0x01, 0xA0, 0x01, 0x42)))
        assertTrue(parsed.terminator)
        assertContentEquals(byteArrayOf(0x42), parsed.opusPayload)
    }

    @Test
    fun `parse rejects a declared opus length past the end`() {
        assertNull(MumbleVoicePacket.parse(frame(0x80, 0x01, 0x01, 100, 0x01, 0x02, 0x03, 0x04)))
    }

    @Test
    fun `parse rejects a zero opus length without the terminator`() {
        assertNull(MumbleVoicePacket.parse(frame(0x80, 0x01, 0x01, 0x00)))
    }

    @Test
    fun `parse rejects a packet over the voice packet cap`() {
        val bytes = serverShape(MumbleVoicePacket.buildOutbound(0, 1L, byteArrayOf(1), false))
        assertNull(MumbleVoicePacket.parse(bytes + ByteArray(MumbleVoicePacket.VOICE_PACKET_MAX + 1 - bytes.size)))
    }

    @Test
    fun `parse rejects truncated varints`() {
        val truncated =
            listOf(
                frame(0x80), // no session
                frame(0x80, 0x05), // no sequence
                frame(0x80, 0x05, 0x07), // no opus header
                frame(0x80, 0x85), // 14-bit session, one byte short
                frame(0x80, 0xC1, 0x00), // 21-bit
                frame(0x80, 0xE1, 0x00, 0x00), // 28-bit
                frame(0x80, 0xF0, 0x00, 0x00, 0x00), // 32-bit
                frame(0x80, 0xF4, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00), // 64-bit
            )
        for (bytes in truncated) assertNull(MumbleVoicePacket.parse(bytes), bytes.joinToString { "%02x".format(it) })
    }

    @Test
    fun `parse rejects negative varints`() {
        val negative =
            listOf(
                frame(0x80, 0xFC, 0x01, 0x01, 0x42), // -1, two-bit form
                frame(0x80, 0xF8, 0x05, 0x01, 0x01, 0x42), // recursive negative form
                frame(0x80, 0xF4, 0x80, 0, 0, 0, 0, 0, 0, 0, 0x01, 0x01, 0x42), // 64-bit with the sign bit
            )
        for (bytes in negative) assertNull(MumbleVoicePacket.parse(bytes), bytes.joinToString { "%02x".format(it) })
    }
}
