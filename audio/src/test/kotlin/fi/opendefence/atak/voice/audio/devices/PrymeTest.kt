// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/aina/BitmaskGattPttReaderTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.devices

import fi.opendefence.atak.voice.audio.gatt.advertisedBy
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Pryme config: its HM-10 service is scanned for, and any non-zero state byte is the PTT held. */
class PrymeTest {
    @Test
    fun `the device list holds Pryme and Aina, in that order`() = assertEquals(listOf(PRYME, AINA), DEVICES)

    @Test
    fun `the full mask makes any non-zero state byte the PTT held`() = assertEquals(0xFF, PRYME.pttMask)

    @Test
    fun `the scan finds it by the HM-10 service, and the Vx UUID is gone`() {
        assertTrue(PRYME.advertisedBy(null, listOf(UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"))))
        assertFalse(PRYME.advertisedBy(null, listOf(UUID.fromString("00420000-8f59-4420-870d-84f3b617e493"))))
    }
}
