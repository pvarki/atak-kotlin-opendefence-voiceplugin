// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/ptt/SamsungActiveKeyForegroundReaderTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.devices

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val KEY = KeyEvent.KEYCODE_VOLUME_UP
private const val DOWN = KeyEvent.ACTION_DOWN
private const val UP = KeyEvent.ACTION_UP

/**
 * A held key's events as PTT edges, for key 24 (volume up). XV's foreground reader test ran on Robolectric
 * KeyEvents; the key takes plain ints, so a recording fake replaces both.
 */
class HoldKeyTest {
    private val edges = mutableListOf<Boolean>()
    private val key = HoldKey(KEY) { edges += it }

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
        assertFalse(key.onKey(KeyEvent.KEYCODE_VOLUME_DOWN, UP, 0))
        assertFalse(key.onKey(SamsungKey.KEY_CODE, DOWN, 0))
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
