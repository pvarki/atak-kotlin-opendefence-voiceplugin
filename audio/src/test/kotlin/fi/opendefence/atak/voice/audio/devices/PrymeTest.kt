// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/aina/BitmaskGattPttReaderTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.devices

import fi.opendefence.atak.voice.audio.gatt.PttBit
import fi.opendefence.atak.voice.audio.gatt.advertisedBy
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Pryme config: its HM-10 service is scanned for, and any non-zero state byte is the PTT held. */
class PrymeTest {
    @Test
    fun `it is the only device family`() = assertEquals(listOf(PRYME), DEVICES)

    @Test
    fun `any non-zero state byte is the PTT held, zero released`() {
        val edges = mutableListOf<Boolean>()
        val bit = PttBit(PRYME.pttMask) { edges += it }
        for (v in 0x01..0xFF) {
            bit.onValue(byteArrayOf(v.toByte()))
            bit.onValue(byteArrayOf(0))
        }
        assertEquals(List(255) { listOf(true, false) }.flatten(), edges)
    }

    @Test
    fun `the scan finds it by the HM-10 service, and the Vx UUID is gone`() {
        assertTrue(PRYME.advertisedBy(null, listOf(UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"))))
        assertFalse(PRYME.advertisedBy(null, listOf(UUID.fromString("00420000-8f59-4420-870d-84f3b617e493"))))
    }
}
