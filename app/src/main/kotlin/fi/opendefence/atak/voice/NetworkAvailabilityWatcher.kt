// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/transport/NetworkAvailabilityWatcher.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Watches Android's default network and calls [onChange] on the main thread once per change (plan §3.1), so
 * the voice client redials at once instead of waiting for its read timeout:
 * - a swap from one network to another, such as Wi-Fi to LTE;
 * - a network that comes back after a loss, such as leaving airplane mode;
 * - a loss that no network replaces within [LOST_FIRE_DELAY_MS], so a dead link is noticed early.
 *
 * Only the first callback after [start] is not a change: Android reports the current network then. A burst of
 * callbacks within [DEBOUNCE_MS] gives one call. Android delivers the callbacks on the main Handler, so every
 * field here belongs to the main thread, and [start] and [stop] run there too.
 *
 * [context] must be ATAK's own: Android checks the caller's package against its UID, and the plugin's package
 * is not ATAK's.
 */
class NetworkAvailabilityWatcher(
    context: Context,
    private val onChange: () -> Unit,
) {
    private val connectivity: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var registered = false

    private var primed = false // the first callback since start() has arrived

    @Volatile private var current: Network? = null

    /** False only while the watcher knows of no default network; true when nothing is watched. Any thread. */
    val online: Boolean
        get() = !registered || current != null

    private val fire = guardedTask("network change") { onChange() }

    // A replacement network cancels this; a late one that loses the race is caught by the check.
    private val fireIfStillOffline = guardedTask("network change") { if (current == null) onChange() }

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = guarded("network callback") { available(network) }

            override fun onLost(network: Network) = guarded("network callback") { lost(network) }
        }

    private fun available(network: Network) {
        val previous = current
        current = network
        main.removeCallbacks(fireIfStillOffline)
        if (!primed) {
            primed = true // the network at registration is not a change
        } else if (network != previous) {
            Log.i(TAG, "network changed")
            main.removeCallbacks(fire)
            main.postDelayed(fire, DEBOUNCE_MS)
        }
    }

    private fun lost(network: Network) {
        primed = true
        if (network != current) return
        Log.i(TAG, "network lost")
        current = null
        main.removeCallbacks(fireIfStillOffline)
        main.postDelayed(fireIfStillOffline, LOST_FIRE_DELAY_MS)
    }

    /**
     * Starts watching; without a ConnectivityManager or a registration, network changes go unwatched. The call
     * runs in ATAK's process under ATAK's ACCESS_NETWORK_STATE; the plugin APK requests no permission.
     */
    @SuppressLint("MissingPermission")
    fun start() {
        val manager = connectivity
        if (manager == null) {
            Log.w(TAG, "no ConnectivityManager: network changes not watched")
            return
        }
        if (registered) return
        try {
            manager.registerDefaultNetworkCallback(callback, main)
            registered = true
        } catch (e: RuntimeException) {
            // The voice client still retries on its own timers; it only notices network changes later.
            Log.w(TAG, "network changes not watched: ${e.javaClass.simpleName}")
        }
    }

    /** Stops watching; [onChange] is not called after this returns. */
    fun stop() {
        main.removeCallbacks(fire)
        main.removeCallbacks(fireIfStillOffline)
        if (registered) {
            registered = false
            connectivity?.unregisterNetworkCallback(callback)
        }
        primed = false
        current = null
    }

    private companion object {
        // A cellular bounce or a Wi-Fi reassociation fires 3-5 callbacks within about 200 ms (plan §11.7).
        const val DEBOUNCE_MS = 250L

        // About the time Android needs to bring up the cellular default route after Wi-Fi goes.
        const val LOST_FIRE_DELAY_MS = 2_000L
    }
}
