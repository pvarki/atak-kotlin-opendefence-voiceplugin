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
 * A device change goes to [onRoute] at once, except while [txActive]: swapping the route under a live capture
 * glitches the stream, so the change waits for [flushPendingRouteChange] when transmit returns to idle. [onDevices]
 * hears every change at once, transmit or not: VOX's headset check.
 * A route going quiet (ACTION_AUDIO_BECOMING_NOISY: headphones unplugged, a headset gone) re-routes at once,
 * transmit or not, so voice never keeps playing to a device that is no longer there.
 */
internal class AudioRouter(
    private val outputs: () -> List<Device>,
    private val txActive: () -> Boolean,
    private val onRoute: (AudioDeviceInfo?) -> Unit,
    private val watch: (AudioRouter) -> () -> Unit,
    private val onDevices: () -> Unit = {},
) {
    private var pendingChange = false
    private var unwatch: (() -> Unit)? = null

    fun start() {
        if (unwatch == null) unwatch = watch(this)
    }

    fun stop() {
        unwatch?.invoke()
        unwatch = null
        pendingChange = false
    }

    /** Any thread: the output playback should use now, or null when there is none. */
    fun preferredDevice(): AudioDeviceInfo? = pickPreferredDeviceFromCandidates(outputs())?.info

    /** An output device was added or removed. */
    fun onDevicesChanged() {
        if (unwatch == null) return
        onDevices()
        if (txActive()) {
            pendingChange = true
            Log.i(TAG, "route change waits for transmit to end")
            return
        }
        onRoute(preferredDevice())
    }

    /** The current loud route is going away. */
    fun onBecomingNoisy() {
        if (unwatch == null) return
        pendingChange = false
        onRoute(preferredDevice())
    }

    /** Transmit is idle again: apply a change that waited. [onDevices] heard it when it came, and hears nothing again. */
    fun flushPendingRouteChange() {
        if (!pendingChange) return
        pendingChange = false
        if (unwatch != null) onRoute(preferredDevice())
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
            txActive: () -> Boolean,
            onRoute: (AudioDeviceInfo?) -> Unit,
            onDevices: () -> Unit,
        ): AudioRouter {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            return AudioRouter(
                outputs = { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { Device(it.type, it) } },
                txActive = txActive,
                onRoute = onRoute,
                onDevices = onDevices,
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
