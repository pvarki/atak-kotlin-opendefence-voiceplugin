// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/audio/BtAudioPolicy.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.route

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Long enough to absorb the burst of needsSco calls around one press; device events invalidate it anyway. */
internal const val CLASSIFY_CACHE_MS = 250L

/**
 * Says whether the Bluetooth audio path needs SCO, for playback and transmit alike: a headset with HFP has its
 * microphone only over SCO, so playback uses SCO too and both share one path. A device with A2DP only (earbuds, a
 * car kit) needs none: playback reaches it without SCO, and the microphone stays local, as without Bluetooth.
 *
 * The verdict comes from the HEADSET profile's connected devices and the platform's outputs. The profile keeps a
 * powered-off device for seconds after it is gone, so an ACL disconnect overrides it until the device connects
 * again. Verdicts are cached for [CLASSIFY_CACHE_MS]. [needsSco] is safe from any thread.
 *
 * [headsetAddresses] are the HEADSET profile's connected devices (empty without the profile or
 * BLUETOOTH_CONNECT), [hasScoOutput] says the platform has a Bluetooth SCO output, [watch] starts the platform
 * callbacks and returns their stop, and [deviceClass] reads a device's Bluetooth class.
 */
internal class BtAudioPolicy(
    private val now: () -> Long,
    private val headsetAddresses: () -> List<String>,
    private val hasScoOutput: () -> Boolean,
    private val watch: (BtAudioPolicy) -> () -> Unit,
    private val deviceClass: (address: String) -> Int? = { null },
) {
    private val aclDisconnected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val lock = Any()
    private var cached: Pair<Boolean, Long>? = null // the verdict and when, guarded by lock
    private var generation = 0 // each invalidate's, guarded by lock: a verdict it overtook is never cached

    private var unwatch: (() -> Unit)? = null

    fun start() {
        if (unwatch == null) unwatch = watch(this)
    }

    fun stop() {
        unwatch?.invoke()
        unwatch = null
        aclDisconnected.clear()
        invalidate()
    }

    fun needsSco(): Boolean {
        val t = now()
        val g =
            synchronized(lock) {
                cached?.let { (verdict, at) -> if (t - at < CLASSIFY_CACHE_MS) return verdict }
                generation
            }
        val scoOutput = hasScoOutput()
        val verdict = needsScoFrom(headsetAddresses(), aclDisconnected, scoOutput)
        synchronized(lock) { if (g == generation) cached = verdict to t }
        return verdict
    }

    fun invalidate() =
        synchronized(lock) {
            generation++
            cached = null
        }

    /** The Bluetooth class [address] reports (BluetoothClass.Device), or null: no grant, no adapter, no device. Any thread. */
    fun classOf(address: String): Int? = deviceClass(address)

    /** An ACL link to [address] came up or went down. */
    fun onAcl(
        address: String,
        connected: Boolean,
    ) {
        val changed = if (connected) aclDisconnected.remove(address) else aclDisconnected.add(address)
        if (changed) invalidate()
    }

    companion object {
        /**
         * An SCO output needs SCO, also when the profile is slow or empty (some vendor stacks never report the
         * headset); so do HEADSET devices that are not ACL-disconnected.
         */
        internal fun needsScoFrom(
            hfpProxyMacs: List<String>,
            aclDisconnectedMacs: Set<String>,
            hasScoOutput: Boolean,
        ): Boolean = hasScoOutput || hfpProxyMacs.any { it !in aclDisconnectedMacs }

        /**
         * The policy on the platform: the HEADSET profile proxy and the ACL and adapter-state broadcasts. Without
         * BLUETOOTH_CONNECT granted the profile reports no device and the broadcasts never arrive, so the
         * outputs alone decide. The adapter's state also goes to [onAdapter], on the main thread: on at STATE_ON,
         * off at STATE_TURNING_OFF and STATE_OFF.
         *
         * The proxy is asked for once. BluetoothAdapter keeps it registered and reconnects it itself when Bluetooth
         * comes back, calling onServiceConnected again, so it is never rebound here: XV's rebind on disconnect and
         * on STATE_ON added a proxy per toggle that nothing closed. stop() closes the one proxy, connected or not,
         * and a connection that arrives after stop() is closed at once.
         */
        fun create(
            context: Context,
            now: () -> Long,
            onAdapter: (on: Boolean) -> Unit,
        ): BtAudioPolicy {
            val am = checkNotNull(context.getSystemService(AudioManager::class.java))
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter

            val headset = AtomicReference<BluetoothHeadset?>() // the proxy while its service is connected
            return BtAudioPolicy(
                now = now,
                headsetAddresses = { connectedAddresses(headset.get()) },
                hasScoOutput = { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } },
                deviceClass = { address -> classOf(adapter, address) },
                watch = { policy ->
                    val proxy = AtomicReference<BluetoothProfile?>() // the one proxy, connected or not
                    val stopped = AtomicBoolean(false)
                    val close = { p: BluetoothProfile -> adapter?.closeProfileProxy(BluetoothProfile.HEADSET, p) }
                    val profile =
                        object : BluetoothProfile.ServiceListener {
                            override fun onServiceConnected(
                                profile: Int,
                                connected: BluetoothProfile,
                            ) {
                                if (profile != BluetoothProfile.HEADSET) return
                                proxy.set(connected)
                                // stop() may run on another thread meanwhile: whoever sees both closes it once.
                                if (stopped.get()) {
                                    proxy.getAndSet(null)?.let(close)
                                    return
                                }
                                headset.set(connected as BluetoothHeadset)
                                policy.invalidate()
                            }

                            override fun onServiceDisconnected(profile: Int) {
                                if (profile != BluetoothProfile.HEADSET) return
                                headset.set(null)
                                policy.invalidate()
                            }
                        }
                    val events =
                        object : BroadcastReceiver() {
                            override fun onReceive(
                                ctx: Context,
                                intent: Intent,
                            ) {
                                when (intent.action) {
                                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                                        when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                                            BluetoothAdapter.STATE_ON -> {
                                                policy.invalidate()
                                                onAdapter(true)
                                            }

                                            BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                                                headset.set(null)
                                                policy.invalidate()
                                                onAdapter(false)
                                            }
                                        }
                                    }

                                    else -> {
                                        val device = deviceOf(intent) ?: return
                                        policy.onAcl(device.address, intent.action == BluetoothDevice.ACTION_ACL_CONNECTED)
                                    }
                                }
                            }
                        }
                    adapter?.getProfileProxy(context, profile, BluetoothProfile.HEADSET)
                    // Protected broadcasts: only the platform can send them, and receiving them needs
                    // BLUETOOTH_CONNECT. The Bluetooth app (uid bluetooth, not system) sends the ACL ones, and an
                    // unexported receiver hears only system, root and its own uid, so from API 33 it is exported.
                    val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
                    filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        context.registerReceiver(events, filter, Context.RECEIVER_EXPORTED)
                    } else {
                        context.registerReceiver(events, filter)
                    }
                    val stop: () -> Unit = {
                        stopped.set(true)
                        context.unregisterReceiver(events)
                        headset.set(null)
                        proxy.getAndSet(null)?.let(close)
                    }
                    stop
                },
            )
        }
    }
}

/** Without the BLUETOOTH_CONNECT grant reading the class throws SecurityException, and a bad address throws too. */
private fun classOf(
    adapter: BluetoothAdapter?,
    address: String,
): Int? =
    try {
        adapter?.getRemoteDevice(address)?.bluetoothClass?.deviceClass
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

/** Without the BLUETOOTH_CONNECT grant the profile call throws SecurityException: no device, then. */
private fun connectedAddresses(headset: BluetoothHeadset?): List<String> =
    try {
        headset?.connectedDevices.orEmpty().map { it.address }
    } catch (_: SecurityException) {
        emptyList()
    }

private fun deviceOf(intent: Intent): BluetoothDevice? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
        @Suppress("DEPRECATION") // the typed form exists from API 33
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
    }
