// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** VOX's lock over KeyguardManager's two reads (voxLocked). The reads themselves need a device. */
class VoxLockedTest {
    @Test
    fun `unlocked only while the lock screen is down and ATAK's user is unlocked`() {
        assertFalse(voxLocked(keyguardLocked = false, deviceLocked = false))
        assertTrue(voxLocked(keyguardLocked = true, deviceLocked = true))
    }

    @Test
    fun `a work profile locked by its own challenge is locked, though the lock screen is down`() {
        assertTrue(voxLocked(keyguardLocked = false, deviceLocked = true))
    }

    @Test
    fun `a lock screen that Smart Lock keeps unlocked, or one with no PIN, is locked`() {
        assertTrue(voxLocked(keyguardLocked = true, deviceLocked = false))
    }

    @Test
    fun `no KeyguardManager is locked`() {
        assertTrue(voxLocked(keyguardLocked = null, deviceLocked = null))
    }
}
