// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/util/SamsungActiveKeyTest.kt and app/src/test/java/com/atakmap/android/xv/ptt/SamsungActiveKeyForegroundReaderTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.devices

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val KEY = SamsungKey.KEY_CODE
private const val DOWN = KeyEvent.ACTION_DOWN
private const val UP = KeyEvent.ACTION_UP

/**
 * The Samsung Active Key: the models that have it, and its key events as PTT edges. XV's foreground reader test ran
 * on Robolectric KeyEvents; the key takes plain ints, so a recording fake replaces both.
 */
class SamsungKeyTest {
    private val edges = mutableListOf<Boolean>()
    private val key = SamsungKey { edges += it }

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
    fun `a press then a release is one down then one up, both consumed`() {
        assertTrue(key.onKey(KEY, DOWN, 0))
        assertTrue(key.onKey(KEY, UP, 0))
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `a key repeat is not a new press`() {
        key.onKey(KEY, DOWN, 0)
        assertTrue(key.onKey(KEY, DOWN, 1), "the repeat is still the key's")
        key.onKey(KEY, DOWN, 5)
        key.onKey(KEY, UP, 0)
        assertTrue(key.onKey(KEY, DOWN, 2), "a repeat after the release") // e.g. a dropped up, then the repeats
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `a repeat without a first down presses nothing`() {
        assertTrue(key.onKey(KEY, DOWN, 3)) // the press began while ATAK was in the background
        key.onKey(KEY, UP, 0)
        assertEquals(emptyList(), edges)
    }

    @Test
    fun `a second down at repeat 0 while held is dropped`() {
        key.onKey(KEY, DOWN, 0)
        key.onKey(KEY, DOWN, 0)
        assertEquals(listOf(true), edges)
    }

    @Test
    fun `a release without a press reports nothing`() {
        assertTrue(key.onKey(KEY, UP, 0))
        assertEquals(emptyList(), edges)
    }

    @Test
    fun `other keys and other actions pass through untouched`() {
        assertFalse(key.onKey(KeyEvent.KEYCODE_VOLUME_DOWN, DOWN, 0))
        assertFalse(key.onKey(KeyEvent.KEYCODE_VOLUME_UP, DOWN, 0))
        assertFalse(key.onKey(KeyEvent.KEYCODE_BACK, UP, 0))
        assertFalse(key.onKey(KEY, 2, 0)) // ACTION_MULTIPLE
        assertFalse(key.onKey(KEY, 99, 0))
        assertEquals(emptyList(), edges)
    }

    @Test
    fun `stopping during a press releases it, once`() {
        key.onKey(KEY, DOWN, 0)
        key.release()
        key.release()
        key.onKey(KEY, UP, 0) // the late up of that press
        assertEquals(listOf(true, false), edges)
    }

    @Test
    fun `stopping without a press reports nothing`() {
        key.release()
        assertEquals(emptyList(), edges)
    }
}
