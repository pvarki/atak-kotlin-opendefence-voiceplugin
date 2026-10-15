// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/AudioRouter.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.util.concurrent.Executor

/**
 * Picks the output for playback in one fixed order (plan §1): Bluetooth, wired, speaker, earpiece. There is no
 * route preference in v1. Of a headset's two Bluetooth outputs SCO wins over A2DP: BtAudioPolicy then says it
 * needs SCO, playback runs over SCO, and audio policy suspends A2DP meanwhile. A device that only the communication
 * device can select (LE Audio, a hearing aid) gets no explicit route rather than the speaker, so the net never plays
 * aloud next to an operator who wears one; the platform's own default (the earpiece) applies until such devices are
 * selected that way. [outputs] lists the current output devices and [watch] starts the platform callbacks,
 * returning their stop; [preferredDevice] is safe from any thread, everything else runs on the audio thread.
 *
 * A device change fans out to the listeners at once, except while [txActive]: swapping the route under a live
 * capture glitches the stream, so the change waits for [flushPendingRouteChange] when transmit returns to idle.
 * A route going quiet (ACTION_AUDIO_BECOMING_NOISY: headphones unplugged, a headset gone) re-routes at once,
 * transmit or not, so voice never keeps playing to a device that is no longer there.
 */
internal class AudioRouter(
    private val outputs: () -> List<Device>,
    private val watch: (AudioRouter) -> () -> Unit,
) {
    fun interface RouteListener {
        fun onPreferredDeviceChanged(device: AudioDeviceInfo?)
    }

    var txActive: () -> Boolean = { false }

    private val listeners = LinkedHashSet<RouteListener>()
    private var pendingChange = false
    private var unwatch: (() -> Unit)? = null

    fun start(listener: RouteListener) {
        listeners += listener
        if (unwatch == null) unwatch = watch(this)
    }

    fun stop() {
        unwatch?.invoke()
        unwatch = null
        listeners.clear()
        pendingChange = false
    }

    /** Any thread: the output playback should use now, or null when there is none. */
    fun preferredDevice(): AudioDeviceInfo? = pickPreferredDeviceFromCandidates(outputs())?.info

    /** An output device was added or removed. */
    fun onDevicesChanged() {
        if (listeners.isEmpty()) return
        if (txActive()) {
            pendingChange = true
            Log.i(TAG, "route change waits for transmit to end")
            return
        }
        fanOut()
    }

    /** The current loud route is going away. */
    fun onBecomingNoisy() {
        if (listeners.isEmpty()) return
        pendingChange = false
        fanOut()
    }

    /** Transmit is idle again: apply a change that waited. */
    fun flushPendingRouteChange() {
        if (!pendingChange) return
        pendingChange = false
        onDevicesChanged()
    }

    private fun fanOut() {
        val device = preferredDevice()
        for (l in listeners.toList()) l.onPreferredDeviceChanged(device)
    }

    companion object {
        /**
         * Bluetooth SCO, then A2DP, then wired (USB audio included); then null while an LE Audio or hearing-aid
         * output is present; then the speaker, then the earpiece; null for none of them.
         */
        internal fun pickPreferredDeviceFromCandidates(outputs: List<Device>): Device? {
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.let { return it }
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }?.let { return it }
            outputs.firstOrNull { it.type in WIRED }?.let { return it }
            if (outputs.any { it.type in COMMUNICATION_ONLY }) return null
            return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        }

        private val WIRED =
            setOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
            )

        /** Outputs that voice reaches only through setCommunicationDevice, which v1 does not do for them. */
        private val COMMUNICATION_ONLY =
            setOf(
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_HEARING_AID,
            )

        /** The router on the platform's AudioManager; device callbacks and BECOMING_NOISY reach it on [audio]. */
        fun create(
            context: Context,
            audio: Executor,
        ): AudioRouter {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            return AudioRouter(
                outputs = { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { Device(it.type, it) } },
                watch = { router ->
                    val devices =
                        object : AudioDeviceCallback() {
                            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                                audio.execute { router.onDevicesChanged() }
                            }

                            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                                audio.execute { router.onDevicesChanged() }
                            }
                        }
                    val noisy =
                        object : BroadcastReceiver() {
                            override fun onReceive(
                                ctx: Context,
                                intent: Intent,
                            ) {
                                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                                    audio.execute { router.onBecomingNoisy() }
                                }
                            }
                        }
                    am.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
                    // A protected system broadcast. From API 33 the receiver is also unexported.
                    val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        context.registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        context.registerReceiver(noisy, filter)
                    }
                    val stop: () -> Unit = {
                        am.unregisterAudioDeviceCallback(devices)
                        context.unregisterReceiver(noisy)
                    }
                    stop
                },
            )
        }
    }
}
