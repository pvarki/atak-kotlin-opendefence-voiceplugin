// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/ScoLink.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** How long an SCO request may take to reach CONNECTED. */
internal const val SCO_ACQUIRE_MS = 3_000L

/** How long transmit keeps SCO, and the audio mode, after a press, so a quick reply needs no set-up again. */
internal const val SCO_COOLDOWN_MS = 5_000L

/** Readiness checks after the request: a cold SCO link usually settles in about 200 ms. */
private const val READINESS_POLL_MS = 25L

/** A selection lost again this soon after it was re-asserted means the platform took the link: suspended. */
internal const val REPIN_WINDOW_MS = 1_000L

/** While anyone holds the link, a log line every 10 s names how many; past 90 s it is a WARNING (a leak). */
private const val WATCHDOG_MS = 10_000L
private const val WATCHDOG_WARN_MS = 90_000L

/**
 * The reference-counted Bluetooth SCO link that playback and transmit share: it is up while any holder has it
 * and goes down when the last one releases it, so back-and-forth between them never sets SCO up twice. Minimum
 * API 31's path only: [pin] selects a Bluetooth communication device, [pinned] says the platform routes there
 * now, and [unpin] clears the selection; the legacy startBluetoothSco path is not ported. Every call, and every
 * listener callback, runs on the audio thread, which [scheduler] is.
 *
 * SUSPENDED means the platform took the link (a phone call, an alarm, a link lost at range while the headset stays
 * paired) while holders remain: each holder either acquires again, which reconnects, or releases. The platform
 * reports it as the communication device leaving Bluetooth SCO ([onCommunicationDevice]). It also drops the
 * selection between bursts on its own, when no voice track needs the route for a moment, so the first loss is
 * answered by selecting the SCO device again; a selection that cannot be made, is not routed within
 * [SCO_ACQUIRE_MS], or is lost again within [REPIN_WINDOW_MS] suspends. A removed SCO device
 * ([onScoDeviceRemoved]) drops every holder instead.
 *
 * CONNECTED always means the platform routes to SCO: a selection made again under a link that was up (the loss
 * above, or a new holder finding the route gone) is only a request, which the platform accepts while SCO may never
 * come back, so the link is CONNECTING until [pinned] confirms it and publishes CONNECTED again.
 */
internal class ScoLink(
    private val scheduler: ScheduledExecutorService,
    private val pin: () -> Boolean,
    private val pinned: () -> Boolean,
    private val unpin: () -> Unit,
    private val watch: (ScoLink) -> () -> Unit,
) {
    enum class State { DISCONNECTED, CONNECTING, CONNECTED, SUSPENDED }

    fun interface StateListener {
        fun onScoStateChanged(state: State)
    }

    var state = State.DISCONNECTED
        private set

    private val holders = LinkedHashSet<Any>()
    private val listeners = LinkedHashSet<StateListener>()
    private var ownsPin = false
    private var readiness: ScheduledFuture<*>? = null
    private var repinned: ScheduledFuture<*>? = null // the REPIN_WINDOW_MS after a re-assertion
    private var watchdog: ScheduledFuture<*>? = null
    private var heldMs = 0L
    private val unwatch = watch(this)

    /** Adds [l]; it hears the current state at once unless that is DISCONNECTED, which would read as a drop. */
    fun addStateListener(l: StateListener) {
        listeners += l
        if (state != State.DISCONNECTED) l.onScoStateChanged(state)
    }

    fun removeStateListener(l: StateListener) {
        listeners -= l
    }

    fun holdersCount(): Int = holders.size

    fun acquire(holder: Any) {
        if (!holders.add(holder)) return
        if (holders.size == 1) armWatchdog()
        when (state) {
            State.DISCONNECTED, State.SUSPENDED -> connect()

            // A guard for the race with onCommunicationDevice, whose report of a dropped selection may still be on
            // its way: every new holder gets a routed link.
            State.CONNECTED -> if (!pinned()) reselect()

            State.CONNECTING -> Unit
        }
    }

    fun release(holder: Any) {
        if (!holders.remove(holder)) return
        if (holders.isEmpty()) {
            disarmWatchdog()
            disconnect(State.DISCONNECTED)
        }
    }

    /** The platform took the link: clean up, keep the holders, publish SUSPENDED. */
    fun handleSystemSuspend() {
        if (state == State.DISCONNECTED) return
        Log.w(TAG, "SCO suspended by the system with ${holders.size} holder(s)")
        disarmWatchdog()
        disconnect(State.SUSPENDED)
    }

    /**
     * The platform's communication device is now of [type] (null: none). Leaving Bluetooth SCO while CONNECTED is
     * first taken for the platform dropping an idle selection, and the SCO device is selected again. When that fails,
     * is not routed within [SCO_ACQUIRE_MS], or the selection goes again within [REPIN_WINDOW_MS], the platform
     * stopped SCO audio although the device stays (at range, by the headset, a call): suspended.
     */
    fun onCommunicationDevice(type: Int?) {
        if (state != State.CONNECTED || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return
        if (repinned != null) {
            handleSystemSuspend()
            return
        }
        Log.i(TAG, "SCO selection dropped by the platform: selecting it again")
        repinned = scheduler.schedule(Runnable { repinned = null }, REPIN_WINDOW_MS, TimeUnit.MILLISECONDS)
        reselect()
    }

    /** The SCO device went away (powered off, out of range): every holder loses the link. */
    fun onScoDeviceRemoved() {
        if (state == State.DISCONNECTED) return
        Log.w(TAG, "SCO device removed while $state")
        holders.clear()
        disarmWatchdog()
        disconnect(State.DISCONNECTED)
    }

    /** Shutdown: tears the link down whoever holds it, and stops watching devices. */
    fun forceStop() {
        unwatch()
        holders.clear()
        disarmWatchdog()
        disconnect(State.DISCONNECTED)
    }

    private fun connect() {
        transitionTo(State.CONNECTING)
        if (!pin()) {
            Log.w(TAG, "no Bluetooth communication device for SCO")
            disconnect(State.DISCONNECTED)
            return
        }
        ownsPin = true
        checkReady(0, reselected = false)
    }

    /**
     * Selects the SCO device again under a link that was CONNECTED. setCommunicationDevice returns once the request
     * is posted, also when SCO then never comes back, and the platform reports no further change while the device
     * stays off SCO: so CONNECTING until [pinned] confirms it, and suspended when it does not within [SCO_ACQUIRE_MS].
     */
    private fun reselect() {
        if (!pin()) {
            handleSystemSuspend()
            return
        }
        ownsPin = true
        transitionTo(State.CONNECTING)
        checkReady(0, reselected = true)
    }

    private fun checkReady(
        attempt: Int,
        reselected: Boolean,
    ) {
        readiness =
            scheduler.schedule(
                Runnable {
                    if (state != State.CONNECTING) return@Runnable
                    when {
                        pinned() -> {
                            transitionTo(State.CONNECTED)
                        }

                        (attempt + 1) * READINESS_POLL_MS >= SCO_ACQUIRE_MS -> {
                            Log.w(TAG, "SCO not up after $SCO_ACQUIRE_MS ms")
                            if (reselected) handleSystemSuspend() else disconnect(State.DISCONNECTED)
                        }

                        else -> {
                            checkReady(attempt + 1, reselected)
                        }
                    }
                },
                READINESS_POLL_MS,
                TimeUnit.MILLISECONDS,
            )
    }

    private fun disconnect(next: State) {
        readiness?.cancel(false)
        readiness = null
        repinned?.cancel(false)
        repinned = null
        if (ownsPin) {
            ownsPin = false
            unpin()
        }
        transitionTo(next)
    }

    private fun transitionTo(next: State) {
        if (state == next) return
        Log.i(TAG, "SCO $state -> $next")
        state = next
        for (l in listeners.toList()) l.onScoStateChanged(next)
    }

    private fun armWatchdog() {
        disarmWatchdog()
        watchdog = scheduler.schedule(Runnable { onWatchdog() }, WATCHDOG_MS, TimeUnit.MILLISECONDS)
    }

    private fun disarmWatchdog() {
        watchdog?.cancel(false)
        watchdog = null
        heldMs = 0
    }

    private fun onWatchdog() {
        if (holders.isEmpty()) return
        heldMs += WATCHDOG_MS
        val line = "SCO held for $heldMs ms by ${holders.size} holder(s)"
        if (heldMs >= WATCHDOG_WARN_MS) Log.w(TAG, line) else Log.i(TAG, line)
        watchdog = scheduler.schedule(Runnable { onWatchdog() }, WATCHDOG_MS, TimeUnit.MILLISECONDS)
    }

    companion object {
        /**
         * v1 has no route preference (plan §1): the first Bluetooth SCO device. Only communication devices are
         * candidates, and setCommunicationDevice takes no other, so A2DP never appears.
         */
        internal fun pickBtCommDeviceFromCandidates(candidates: List<Device>): Device? =
            candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

        /** The link on the platform's AudioManager; device removals and communication-device changes reach it on [scheduler]. */
        fun create(
            context: Context,
            scheduler: ScheduledExecutorService,
        ): ScoLink {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            return ScoLink(
                scheduler = scheduler,
                pin = {
                    val pick = pickBtCommDeviceFromCandidates(am.availableCommunicationDevices.map { Device(it.type, it) })
                    val info = pick?.info
                    info != null && am.setCommunicationDevice(info)
                },
                pinned = { am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO },
                unpin = { am.clearCommunicationDevice() },
                watch = { link ->
                    val callback =
                        object : AudioDeviceCallback() {
                            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                                if (removedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) {
                                    scheduler.execute { link.onScoDeviceRemoved() }
                                }
                            }
                        }
                    val routed = AudioManager.OnCommunicationDeviceChangedListener { link.onCommunicationDevice(it?.type) }
                    am.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
                    am.addOnCommunicationDeviceChangedListener(scheduler, routed)
                    val stop: () -> Unit = {
                        am.unregisterAudioDeviceCallback(callback)
                        am.removeOnCommunicationDeviceChangedListener(routed)
                    }
                    stop
                },
            )
        }
    }
}
