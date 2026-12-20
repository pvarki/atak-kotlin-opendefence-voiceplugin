// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/aina/BitmaskGattPttReader.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.gatt

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.ipc.redactMac
import java.util.UUID
import java.util.concurrent.ScheduledExecutorService

/**
 * One BLE PTT device family: the scanner shows a device that advertises [service] or whose name starts
 * with [namePrefix]; the reader subscribes to [characteristic] in [service], and the PTT is down while the bit
 * [pttMask] of a notification's first byte is set. One mask per family: other buttons are not read.
 */
internal data class GattPttConfig(
    val namePrefix: String,
    val service: UUID,
    val characteristic: UUID,
    val pttMask: Int,
)

/** The direct reconnects, with growing delays, before the reader waits for the device with autoConnect. */
internal const val DIRECT_RETRIES = 4

private const val FIRST_RETRY_MS = 2_000L
private const val MAX_DIRECT_RETRY_MS = 16_000L
private const val AUTO_CONNECT_RETRY_MS = 5_000L

/** The Client Characteristic Configuration descriptor, which turns notifications on. */
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** The delay before reconnect [attempt] (0 first): 2, 4, 8 and 16 s, then 5 s before each autoConnect wait. */
internal fun retryDelayMs(attempt: Int): Long =
    if (attempt >= DIRECT_RETRIES) AUTO_CONNECT_RETRY_MS else (FIRST_RETRY_MS shl attempt).coerceAtMost(MAX_DIRECT_RETRY_MS)

/**
 * The masked bit of one characteristic's notifications as PTT edges: [onPtt] fires only when the bit
 * changes, so a device that repeats its state, or changes another bit, sends no edge. Starts released; a new link
 * starts a new one.
 */
internal class PttBit(
    private val mask: Int,
    private val onPtt: (down: Boolean) -> Unit,
) {
    private var down = false

    fun onValue(value: ByteArray?) {
        if (value == null || value.isEmpty()) return
        val now = (value[0].toInt() and 0xFF and mask) != 0
        if (now == down) return
        down = now
        onPtt(now)
    }
}

/** An open BLE PTT reader as root B's Plant drives it. Audio thread. */
internal interface PttReader {
    /** Disconnects for good; nothing is reported after this. */
    fun close()

    /** Bluetooth turned on, or is turning or turned off (the platform's adapter state). */
    fun bluetooth(on: Boolean)
}

/**
 * The BLE PTT reader of one device: only [address], the one the user selected, is ever opened.
 * [GattPttLink] holds its rules; this class gives it the platform's GATT calls over LE and posts the platform's
 * callbacks to it. Notifications and CCCD answers count only for the one characteristic subscribed to, by its handle
 * (instanceId) and UUID. The default connection parameters stay: no high-priority request.
 *
 * The reader never bonds a device: its GATT link is unauthenticated, an accepted residual risk, unless the device asks
 * for encryption and the user accepts Android's own pairing prompt. Without BLUETOOTH_CONNECT
 * it logs one WARNING and keeps retrying, so the device connects once the grant is there.
 *
 * Threads: [open], [close], [bluetooth] and the link's work run on [scheduler], odvoice-audio; the platform's GATT
 * callbacks only post there. Logs carry the address redacted.
 */
internal class BitmaskGattPttReader(
    private val context: Context,
    configs: List<GattPttConfig>,
    private val address: String,
    private val scheduler: ScheduledExecutorService,
    onPtt: (down: Boolean) -> Unit,
    onLink: (connected: Boolean) -> Unit,
    onBluetoothOff: () -> Unit,
) : PttReader {
    private var subscribed: BluetoothGattCharacteristic? = null
    private var refusalLogged = false

    private val port: GattPort<BluetoothGatt> =
        object : GattPort<BluetoothGatt> {
            override fun isOn() = adapter()?.isEnabled == true

            override fun connect(autoConnect: Boolean): BluetoothGatt? {
                val device = adapter()?.getRemoteDevice(address) ?: return null // the caller checked the format
                return try {
                    device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
                } catch (e: SecurityException) {
                    if (!refusalLogged) Log.w(TAG, "PTT device ${redactMac(address)}: no BLUETOOTH_CONNECT, not connected yet")
                    refusalLogged = true
                    null
                }
            }

            override fun discover(connection: BluetoothGatt) =
                try {
                    connection.discoverServices()
                } catch (e: SecurityException) {
                    Log.w(TAG, "PTT device ${redactMac(address)}: no BLUETOOTH_CONNECT for discovery")
                    false
                }

            override fun find(
                connection: BluetoothGatt,
                configs: List<GattPttConfig>,
            ) = configs.firstOrNull { characteristic(connection, it) != null }

            override fun subscribe(
                connection: BluetoothGatt,
                config: GattPttConfig,
            ): Boolean {
                val characteristic = characteristic(connection, config) ?: return false
                val cccd = characteristic.getDescriptor(CCCD) ?: return false
                val on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                val started =
                    try {
                        connection.setCharacteristicNotification(characteristic, true) &&
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                connection.writeDescriptor(cccd, on) == BluetoothStatusCodes.SUCCESS
                            } else {
                                @Suppress("DEPRECATION") // the value-taking form exists from API 33
                                cccd.value = on
                                @Suppress("DEPRECATION")
                                connection.writeDescriptor(cccd)
                            }
                    } catch (e: SecurityException) {
                        Log.w(TAG, "PTT device ${redactMac(address)}: no BLUETOOTH_CONNECT to subscribe")
                        false
                    }
                if (started) subscribed = characteristic
                return started
            }

            override fun close(connection: BluetoothGatt) {
                subscribed = null
                try {
                    connection.disconnect()
                    connection.close()
                } catch (e: SecurityException) {
                    Log.w(TAG, "PTT device ${redactMac(address)}: close refused: ${e.javaClass.simpleName}")
                }
            }
        }

    private val link: GattPttLink<BluetoothGatt> =
        GattPttLink(port, configs, address, scheduler, onPtt, onLink, onBluetoothOff)

    /** Audio thread: connects to [address]. */
    fun open() = link.open()

    override fun close() = link.close()

    override fun bluetooth(on: Boolean) = link.bluetooth(on)

    private fun adapter() = context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun characteristic(
        g: BluetoothGatt,
        config: GattPttConfig,
    ) = g.getService(config.service)?.getCharacteristic(config.characteristic)

    // Audio thread: the one characteristic subscribed to, by its handle and UUID.
    private fun isSubscribed(characteristic: BluetoothGattCharacteristic?): Boolean {
        val s = subscribed ?: return false
        return characteristic != null && characteristic.instanceId == s.instanceId && characteristic.uuid == s.uuid
    }

    // A platform callback, posted to the audio thread; the link drops one of an older connection.
    private fun onAudio(task: () -> Unit) = scheduler.execute { task() }

    private val callback: BluetoothGattCallback =
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                g: BluetoothGatt,
                status: Int,
                newState: Int,
            ) = onAudio {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> link.connected(g)
                    BluetoothProfile.STATE_DISCONNECTED -> link.disconnected(g)
                }
            }

            override fun onServicesDiscovered(
                g: BluetoothGatt,
                status: Int,
            ) = onAudio { link.discovered(g, status == BluetoothGatt.GATT_SUCCESS) }

            override fun onDescriptorWrite(
                g: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) = onAudio {
                if (descriptor.uuid == CCCD && isSubscribed(descriptor.characteristic)) {
                    link.subscribed(g, status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            // API 33 and later.
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) = notified(g, characteristic, value)

            // API 31 and 32: the value lives in the characteristic, so it is copied here, on the binder thread.
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) = notified(g, characteristic, characteristic.value?.copyOf())

            // Every notification's arrival is logged for the timing lines (Timing), before the post, so a press's
            // edge time always comes ahead of the burst it starts.
            private fun notified(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray?,
            ) {
                Timing.event("tx.ble")
                onAudio { if (isSubscribed(characteristic)) link.notified(g, value) }
            }
        }
}
