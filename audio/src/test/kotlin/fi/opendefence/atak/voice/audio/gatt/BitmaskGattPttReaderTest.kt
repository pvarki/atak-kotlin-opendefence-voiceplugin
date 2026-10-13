// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/aina/BitmaskGattPttReaderTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.gatt

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The reader's pure parts: the masked bit as edges (plan §11.2: an edge only on a change of the masked bit) and the
 * reconnect delays. One mask per config, so XV's per-button sets and their diff are gone.
 */
class BitmaskGattPttReaderTest {
    private val edges = mutableListOf<Boolean>()

    private fun bit(mask: Int) = PttBit(mask) { edges += it }

    private fun PttBit.feed(vararg values: Int) = values.forEach { onValue(byteArrayOf(it.toByte())) }

    @Test
    fun `a set bit is a down and a cleared bit an up`() {
        bit(0x01).feed(0x01, 0x00)
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `an edge only when the masked bit changes`() {
        bit(0x01).feed(0x00, 0x01, 0x01, 0x03, 0x05, 0x02, 0x00, 0x02)
        assertEquals(listOf(true, false), edges, "a repeated state or another bit is no edge")
    }

    @Test
    fun `only the first byte counts, and an empty or missing value is no edge`() {
        val b = bit(0x80)
        b.onValue(byteArrayOf(0x00, 0x80.toByte()))
        b.onValue(ByteArray(0))
        b.onValue(null)
        assertEquals(emptyList(), edges)
        b.onValue(byteArrayOf(0x80.toByte(), 0x00))
        assertEquals(listOf(true), edges)
    }

    @Test
    fun `a full mask is down on any non-zero byte`() {
        val b = bit(0xFF)
        for (v in 0x01..0xFF) {
            b.feed(v, 0x00)
        }
        assertEquals(List(255) { listOf(true, false) }.flatten(), edges)
    }

    @Test
    fun `a fresh bit starts released`() {
        bit(0x01).feed(0x00)
        assertEquals(emptyList(), edges, "a released device sends no up on subscribe")
    }

    @Test
    fun `reconnects back off directly, then wait with autoConnect every 5 s`() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 5_000L, 5_000L), (0..5).map(::retryDelayMs))
        assertEquals(4, DIRECT_RETRIES)
    }
}
