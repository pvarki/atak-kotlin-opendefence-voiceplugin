// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/AudioRouterPickerTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * AudioRouter's output selector: where incoming voice and tones play. A regression here is the "audio came out of
 * the wrong speaker" field bug, visible to operators and invisible in logs. Only the fixed-order cases are ported:
 * v1 has no route preference, override or device hint (plan §1).
 */
class AudioRouterPickerTest {
    private fun bt(sco: Boolean = true) = Device(if (sco) AudioDeviceInfo.TYPE_BLUETOOTH_SCO else AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)

    private fun wired(type: Int = AudioDeviceInfo.TYPE_WIRED_HEADSET) = Device(type)

    private val speaker = Device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    private val earpiece = Device(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)

    private fun pick(vararg outputs: Device) = AudioRouter.pickPreferredDeviceFromCandidates(outputs.toList())

    @Test
    fun `Bluetooth wins over wired and internal`() {
        val bt = bt()
        assertSame(bt, pick(speaker, wired(), bt))
    }

    @Test
    fun `wired wins over internal when no Bluetooth is present`() {
        assertEquals(AudioDeviceInfo.TYPE_WIRED_HEADSET, pick(speaker, wired())?.type)
    }

    @Test
    fun `the speaker is the default when no external device is present`() {
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, pick(earpiece, speaker)?.type)
    }

    @Test
    fun `the earpiece is the last resort when there is no speaker`() {
        // Some devices (a folded dual-screen phone, some industrial handhelds) report no speaker.
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, pick(earpiece)?.type)
    }

    @Test
    fun `an empty list gives nothing`() {
        assertNull(pick())
    }

    @Test
    fun `of several Bluetooth outputs the first one wins`() {
        val first = bt()
        assertSame(first, pick(first, bt()))
    }

    @Test
    fun `each wired type is recognised`() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE, // a USB-C audio dongle
        )) {
            assertEquals(type, pick(speaker, wired(type))?.type)
        }
    }

    @Test
    fun `A2DP-only Bluetooth counts as Bluetooth and wins over wired and internal`() {
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, pick(wired(), speaker, bt(sco = false))?.type)
    }

    @Test
    fun `of a headset's A2DP and SCO outputs SCO wins, in either order`() {
        val sco = bt()
        val a2dp = bt(sco = false)
        assertSame(sco, pick(a2dp, sco), "A2DP is suspended while SCO carries the voice")
        assertSame(sco, pick(sco, a2dp))
    }

    @Test
    fun `an LE Audio or hearing-aid output means no explicit route, never the speaker`() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )) {
            assertNull(pick(Device(type), speaker, earpiece))
        }
        assertEquals(AudioDeviceInfo.TYPE_WIRED_HEADSET, pick(Device(AudioDeviceInfo.TYPE_BLE_HEADSET), wired(), speaker)?.type)
    }
}
