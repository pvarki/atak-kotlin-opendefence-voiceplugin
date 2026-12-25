// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/aina/BitmaskGattPttReader.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.gatt

import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.after
import fi.opendefence.atak.voice.audio.ipc.redactMac
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

/** A connection that came up has this long to finish discovery and the CCCD write, or it is dropped and retried. */
internal const val SETUP_TIMEOUT_MS = 15_000L

/** The platform side of [GattPttLink], one connection [C] at a time. Every call runs on odvoice-audio. */
internal interface GattPort<C : Any> {
    /** Whether Bluetooth is on now. */
    fun isOn(): Boolean

    /** Starts a connection; null when the platform refused it. */
    fun connect(autoConnect: Boolean): C?

    /** Starts service discovery; false when it could not start. */
    fun discover(connection: C): Boolean

    /** The first of [configs] whose service and characteristic the device offers, or null. */
    fun find(
        connection: C,
        configs: List<GattPttConfig>,
    ): GattPttConfig?

    /** Turns notifications on for [config]'s characteristic and starts the CCCD write; false when it could not start. */
    fun subscribe(
        connection: C,
        config: GattPttConfig,
    ): Boolean

    /** Disconnects and releases [connection]. */
    fun close(connection: C)
}

/**
 * The link of the one selected BLE PTT device as a state machine over its connections, without the
 * platform: BitmaskGattPttReader gives it the platform calls ([port]) and posts the platform's callbacks to it, so the
 * JVM tests reach every rule here.
 *
 * - [open] connects. A connection that comes up discovers services and subscribes to the first of [configs] the
 *   device offers. The link is up ([onLink] true) only once the device confirmed the CCCD write; only then do
 *   notifications become edges ([PttBit]) and does the backoff start over.
 * - A connection that came up and has not had its CCCD write confirmed within [SETUP_TIMEOUT_MS] counts as lost: a
 *   device that never answers discovery or the write would otherwise hold the link down without a retry.
 * - A loss, a failed discovery, a failed subscription or the setup timeout closes the connection, reports a link that was up as down,
 *   and reconnects. A link that was up waits with autoConnect at once: the platform holds that connection and wakes
 *   the device when the PTT comes back, while an app timer stops in deep sleep (the APK holds no wakelock). Before
 *   the first link, and after a failed reconnect, it retries on timers: directly with growing delays
 *   ([retryDelayMs]), then with autoConnect. A device that offers none of [configs] is closed and not retried.
 * - Bluetooth off ([bluetooth] false, or found off at a connect) closes the connection: the platform drops its GATT
 *   clients without a callback. It reports a link that was up as down, and [onBluetoothOff] once per loss of the
 *   link, and keeps polling. Bluetooth on reconnects at once, from the first delay.
 * - After [close] nothing is reported. A callback of an older connection, or after [close], does nothing.
 *
 * Threads: everything runs on [scheduler], odvoice-audio. Logs carry the address redacted.
 */
internal class GattPttLink<C : Any>(
    private val port: GattPort<C>,
    private val configs: List<GattPttConfig>,
    private val address: String,
    private val scheduler: ScheduledExecutorService,
    private val onPtt: (down: Boolean) -> Unit,
    private val onLink: (connected: Boolean) -> Unit,
    private val onBluetoothOff: () -> Unit,
) {
    private var closed = false
    private var connection: C? = null
    private var subscribing: GattPttConfig? = null
    private var bit: PttBit? = null // set exactly while the link is up
    private var attempt = 0
    private var retry: ScheduledFuture<*>? = null
    private var setup: ScheduledFuture<*>? = null // armed from a connection's coming up until its subscription
    private var offReported = false

    fun open() = connect(autoConnect = false)

    /** Disconnects for good; nothing is reported after this. */
    fun close() {
        closed = true
        cancelRetry()
        drop()
    }

    fun connected(c: C) {
        if (!current(c)) return
        if (bit == null && setup == null) {
            setup =
                scheduler.after(SETUP_TIMEOUT_MS) {
                    setup = null
                    if (current(c) && bit == null) {
                        Log.w(TAG, "PTT device ${redactMac(address)}: not subscribed within ${SETUP_TIMEOUT_MS / 1000} s")
                        lost()
                    }
                }
        }
        if (!port.discover(c)) lost()
    }

    fun disconnected(c: C) {
        if (current(c)) lost()
    }

    fun discovered(
        c: C,
        ok: Boolean,
    ) {
        if (!current(c)) return
        if (!ok) {
            lost()
            return
        }
        val config = port.find(c, configs)
        if (config == null) {
            Log.w(TAG, "PTT device ${redactMac(address)}: offers no known PTT characteristic, not retried")
            drop()
            closed = true
            return
        }
        if (port.subscribe(c, config)) subscribing = config else lost()
    }

    /** The device answered the CCCD write of the characteristic being subscribed to. */
    fun subscribed(
        c: C,
        ok: Boolean,
    ) {
        if (!current(c) || bit != null) return
        val config = subscribing ?: return
        if (!ok) {
            lost()
            return
        }
        cancelSetup()
        attempt = 0
        offReported = false
        bit = PttBit(config.pttMask, onPtt)
        Log.i(TAG, "PTT device ${redactMac(address)}: subscribed")
        onLink(true)
    }

    /** A notification of the subscribed characteristic. */
    fun notified(
        c: C,
        value: ByteArray?,
    ) {
        if (current(c)) bit?.onValue(value)
    }

    /** Bluetooth turned on, or is turning or turned off. */
    fun bluetooth(on: Boolean) {
        if (closed) return
        if (!on) {
            drop()
            off()
            scheduleRetry() // polls, should the platform's state broadcast not come
            return
        }
        if (connection != null) return // an on with no off before it: the connection stands
        cancelRetry()
        attempt = 0
        connect(autoConnect = false)
    }

    private fun current(c: C) = !closed && c === connection

    private fun connect(autoConnect: Boolean) {
        if (closed) return
        if (!port.isOn()) {
            off()
            scheduleRetry()
            return
        }
        if (!autoConnect) {
            Log.i(TAG, "PTT device ${redactMac(address)}: connecting")
        } else if (attempt == DIRECT_RETRIES + 1) {
            Log.i(TAG, "PTT device ${redactMac(address)}: waiting for the device (autoConnect)")
        }
        connection = port.connect(autoConnect)
        if (connection == null) scheduleRetry()
    }

    private fun off() {
        if (offReported) return
        offReported = true
        onBluetoothOff()
    }

    // The connection went: report a link that was up, then reconnect, at once with autoConnect if it was up.
    private fun lost() {
        val wasUp = bit != null
        drop()
        if (!wasUp) {
            scheduleRetry()
            return
        }
        cancelRetry()
        attempt = DIRECT_RETRIES + 1 // past the direct retries: a failed wait retries with autoConnect
        connect(autoConnect = true)
    }

    // The connection goes; a link that was up is reported down, unless the reader is closed.
    private fun drop() {
        val c = connection
        connection = null
        subscribing = null
        cancelSetup()
        if (c != null) port.close(c)
        if (bit == null) return
        bit = null
        if (!closed) onLink(false)
    }

    private fun scheduleRetry() {
        if (closed || retry != null) return
        val auto = attempt >= DIRECT_RETRIES
        val delay = retryDelayMs(attempt++)
        retry =
            scheduler.after(delay) {
                retry = null
                connect(auto)
            }
    }

    private fun cancelRetry() {
        retry?.cancel(false)
        retry = null
    }

    private fun cancelSetup() {
        setup?.cancel(false)
        setup = null
    }
}
