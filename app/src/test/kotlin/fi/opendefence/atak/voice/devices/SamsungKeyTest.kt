// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/util/SamsungActiveKeyTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.devices

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Samsung Active Key: the models that have it, and its code as a [HoldKey]. */
class SamsungKeyTest {
    @Test
    fun `the listed Samsung models have the key, in any case`() {
        listOf("SM-X306B", "SM-X300", "SM-X308U", "SM-T636", "SM-T575", "SM-G736U", "SM-G556B", "sm-x306b").forEach {
            assertTrue(SamsungKey.supported("samsung", it), it)
        }
        assertTrue(SamsungKey.supported("SAMSUNG", "SM-X306B"))
    }

    @Test
    fun `other makers, other Samsung models and blanks do not`() {
        assertFalse(SamsungKey.supported("Google", "Pixel 9 Pro"))
        assertFalse(SamsungKey.supported("motorola", "moto g power (2024)"))
        assertFalse(SamsungKey.supported("Microsoft", "SM-X306B"))
        assertFalse(SamsungKey.supported("samsung", "SM-G998B"))
        assertFalse(SamsungKey.supported("samsung", "SM-A536B"))
        assertFalse(SamsungKey.supported("", "SM-X306B"))
        assertFalse(SamsungKey.supported("samsung", " "))
    }

    @Test
    fun `the Active Key's hold key takes its code and leaves the volume keys`() {
        val edges = mutableListOf<Boolean>()
        val key = HoldKey(SamsungKey.KEY_CODE) { edges += it }
        assertFalse(key.onKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0))
        assertTrue(key.onKey(SamsungKey.KEY_CODE, KeyEvent.ACTION_DOWN, 0))
        assertTrue(key.onKey(SamsungKey.KEY_CODE, KeyEvent.ACTION_UP, 0))
        assertEquals(listOf(true, false), edges)
    }
}
