// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo

/** An audio device as the headset check sees it, built on the JVM too: its type, the platform's id and its address. */
internal data class Port(
    val type: Int,
    val id: Int,
    val address: String,
)

/**
 * What the headset check reads, at one moment: the listed [inputs]; [output], the device voice plays on
 * (AudioRouter's pick, null for none); [scoClass], the Bluetooth class of the SCO device ScoLink would pin (null when
 * unknown, as without BLUETOOTH_CONNECT); and [routed], the live record's input, null before a record runs.
 */
internal class RouteSnapshot(
    val inputs: List<Port>,
    val output: Port?,
    val scoClass: Int?,
    val routed: Port?,
)

/**
 * D4's Bluetooth switch (VOICE-ROADMAP M6a), on since the owner's decision of 2026-10-23: Bluetooth headsets of the
 * allowed classes arm VOX. VOX on Bluetooth holds a call for as long as it is armed, which moves alarms and
 * notification sounds to the headset, takes notifications' vibration and gives other apps' recordings silence; of
 * these, the plugin's Settings hint names only the first (and more battery, for every headset): the owner kept it short
 * and accepted the others without it (D4, 2026-10-24). A car kit or speakerphone that reports an allowed class would
 * arm VOX too: the car-kit check (M6a's device checks) is still open, and runs before a release (D4). Off, every
 * Bluetooth device is OTHER.
 */
internal const val VOX_BLUETOOTH = true

/** Where VOX may listen: a qualifying headset's own microphone, wired or Bluetooth, or nowhere (OTHER). */
internal sealed interface HeadsetVerdict {
    /** The headset's own microphone; null for OTHER. */
    val input: Port?

    data class Wired(
        override val input: Port,
    ) : HeadsetVerdict

    data class Bluetooth(
        override val input: Port,
    ) : HeadsetVerdict

    data object Other : HeadsetVerdict {
        override val input: Port? = null
    }
}

/**
 * VOX's headset rule (VOICE-ROADMAP §1.3): it listens only to a headset with its own microphone, which voice plays on
 * too, and only while the live record uses that microphone. A wired (3.5 mm) or USB headset qualifies by its input;
 * a Bluetooth HFP device by the class the device it carries the call audio on reports: a wearable headset or
 * headphones (AirPods report headphones). Everything else is OTHER: the phone's own speaker, earpiece and microphone,
 * headphones without a microphone, A2DP-only devices, LE Audio, hearing aids, and car kits, speakerphones, watches and
 * hands-free devices, until a logged class says otherwise. An unknown class is OTHER, so is a USB device that is not a
 * headset, and so is a qualifying headset whose record routed elsewhere.
 */
internal object HeadsetRoute {
    /** BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET and AUDIO_VIDEO_HEADPHONES, as plain values for the JVM. */
    internal val ALLOWED_CLASSES = setOf(0x0404, 0x0418)

    private val WIRED_HEADSETS = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET)

    fun classify(
        s: RouteSnapshot,
        bluetooth: Boolean = VOX_BLUETOOTH,
    ): HeadsetVerdict {
        val output = s.output ?: return HeadsetVerdict.Other
        val input =
            when {
                output.type in WIRED_HEADSETS -> {
                    s.inputs.firstOrNull { it.type == output.type && it.address == output.address }
                }

                output.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && bluetooth && s.scoClass in ALLOWED_CLASSES -> {
                    s.inputs.firstOrNull { it.type == output.type && it.address == output.address }
                }

                else -> {
                    null
                }
            } ?: return HeadsetVerdict.Other
        val routed = s.routed
        if (routed != null && (routed.type != input.type || routed.address != input.address)) return HeadsetVerdict.Other
        return if (input.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) HeadsetVerdict.Bluetooth(input) else HeadsetVerdict.Wired(input)
    }
}
