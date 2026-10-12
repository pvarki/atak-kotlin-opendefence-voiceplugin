// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/ScoLinkPickerTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * ScoLink's Bluetooth communication-device selector. Picking the wrong device routes audio away from the headset,
 * a silent failure in the field. v1 has no device preference (plan §1), so only the unpinned cases are ported, and
 * the A2DP fallback goes: A2DP is never a communication device.
 */
class ScoLinkPickerTest {
    private val sco = Device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private val sco2 = Device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private val speaker = Device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    private val earpiece = Device(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)

    @Test
    fun `the first SCO endpoint wins in iteration order`() {
        assertSame(sco, ScoLink.pickBtCommDeviceFromCandidates(listOf(speaker, sco, sco2)))
    }

    @Test
    fun `an empty candidate list gives nothing`() {
        assertNull(ScoLink.pickBtCommDeviceFromCandidates(emptyList()))
    }

    @Test
    fun `candidates of other types are ignored`() {
        assertNull(ScoLink.pickBtCommDeviceFromCandidates(listOf(speaker, earpiece)), "non-Bluetooth candidates are never picked")
    }
}
