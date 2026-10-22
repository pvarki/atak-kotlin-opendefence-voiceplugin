// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioDeviceInfo.TYPE_USB_DEVICE
import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
import kotlin.test.Test
import kotlin.test.assertEquals

/** VOX's headset rule over the devices VOICE-ROADMAP M6a lists, each as the platform reports it. */
class HeadsetRouteTest {
    private val mic = Port(TYPE_BUILTIN_MIC, 1, "bottom")
    private val speaker = Port(TYPE_BUILTIN_SPEAKER, 2, "")
    private val wired = Port(TYPE_WIRED_HEADSET, 10, "")
    private val usb = Port(TYPE_USB_HEADSET, 20, "card=1;device=0")
    private val earbuds = Port(TYPE_BLUETOOTH_SCO, 30, "AA:BB:CC:00:00:01")
    private val carKit = Port(TYPE_BLUETOOTH_SCO, 31, "AA:BB:CC:00:00:02")

    private val headphones = 0x0418
    private val wearable = 0x0404
    private val handsFree = 0x0408
    private val loudspeaker = 0x0414
    private val carAudio = 0x0420
    private val watch = 0x0704

    private fun verdict(
        output: Port?,
        inputs: List<Port> = listOf(mic),
        scoClass: Int? = null,
        routed: Port? = null,
        bluetooth: Boolean = true,
    ) = HeadsetRoute.classify(RouteSnapshot(inputs, output, scoClass, routed), bluetooth)

    @Test
    fun `headsets with their own microphone qualify`() {
        assertEquals(HeadsetVerdict.Wired(wired), verdict(wired, listOf(mic, wired)), "a wired 3.5 mm headset")
        assertEquals(HeadsetVerdict.Wired(usb), verdict(usb, listOf(mic, usb)), "a USB headset")
        assertEquals(
            HeadsetVerdict.Bluetooth(earbuds),
            verdict(earbuds, listOf(mic, earbuds), scoClass = headphones),
            "AirPods-like HFP with A2DP: the router picks SCO, and they report headphones",
        )
        assertEquals(HeadsetVerdict.Bluetooth(earbuds), verdict(earbuds, listOf(mic, earbuds), scoClass = wearable))
    }

    @Test
    fun `everything else is OTHER`() {
        val other = HeadsetVerdict.Other
        assertEquals(other, verdict(speaker), "the phone itself")
        assertEquals(other, verdict(Port(TYPE_WIRED_HEADPHONES, 11, ""), listOf(mic)), "wired headphones without a microphone")
        assertEquals(other, verdict(usb, listOf(mic)), "USB headphones without a microphone")
        assertEquals(
            other,
            verdict(Port(TYPE_USB_DEVICE, 21, "card=2;device=0"), listOf(mic, Port(TYPE_USB_DEVICE, 22, "card=2;device=0"))),
            "a USB device that is not a headset, a conference speakerphone among them",
        )
        assertEquals(other, verdict(Port(TYPE_BLUETOOTH_A2DP, 32, "AA:BB:CC:00:00:03")), "an A2DP-only device")
        assertEquals(other, verdict(null, listOf(mic, Port(TYPE_BLE_HEADSET, 33, "AA:BB:CC:00:00:04"))), "LE Audio: the router picks none")
        assertEquals(other, verdict(null), "a hearing aid: the router picks none")
        assertEquals(other, verdict(carKit, listOf(mic, carKit), scoClass = carAudio), "a car kit")
        assertEquals(other, verdict(carKit, listOf(mic, carKit), scoClass = handsFree), "hands-free, until a logged class")
        assertEquals(other, verdict(carKit, listOf(mic, carKit), scoClass = loudspeaker), "a Bluetooth speaker or speakerphone")
        assertEquals(other, verdict(carKit, listOf(mic, carKit), scoClass = watch), "a watch")
        assertEquals(other, verdict(earbuds, listOf(mic, earbuds), scoClass = null), "no BLUETOOTH_CONNECT: the class is unknown")
    }

    @Test
    fun `with Bluetooth VOX off every Bluetooth headset is OTHER, and production has it on`() {
        assertEquals(HeadsetVerdict.Other, verdict(earbuds, listOf(mic, earbuds), scoClass = headphones, bluetooth = false))
        assertEquals(HeadsetVerdict.Wired(wired), verdict(wired, listOf(mic, wired), bluetooth = false), "wired is unaffected")
        val production = HeadsetRoute.classify(RouteSnapshot(listOf(mic, earbuds), earbuds, headphones, null))
        assertEquals(HeadsetVerdict.Bluetooth(earbuds), production)
    }

    @Test
    fun `with two Bluetooth devices the one ScoLink pins decides`() {
        assertEquals(
            HeadsetVerdict.Other,
            verdict(carKit, listOf(mic, carKit, earbuds), scoClass = carAudio),
            "earbuds beside a pinned car kit: no route preference in v1",
        )
    }

    @Test
    fun `a record that routed elsewhere disqualifies the headset`() {
        assertEquals(HeadsetVerdict.Bluetooth(earbuds), verdict(earbuds, listOf(mic, earbuds), headphones, routed = earbuds))
        assertEquals(HeadsetVerdict.Other, verdict(earbuds, listOf(mic, earbuds), headphones, routed = mic), "the built-in mic")
        assertEquals(HeadsetVerdict.Wired(usb), verdict(usb, listOf(mic, usb), routed = usb.copy(id = 99)), "same port, new id")
        assertEquals(HeadsetVerdict.Other, verdict(usb, listOf(mic, usb), routed = Port(TYPE_USB_HEADSET, 23, "card=3;device=0")))
    }
}
