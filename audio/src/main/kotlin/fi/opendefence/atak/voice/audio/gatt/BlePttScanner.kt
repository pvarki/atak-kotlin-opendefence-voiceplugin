// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/main/java/com/atakmap/android/xv/aina/BlePttScanner.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.gatt

import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG
import fi.opendefence.atak.voice.audio.after
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant
import fi.opendefence.atak.voice.audio.ipc.redactMac
import java.util.UUID
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

/** A scan stops on its own after this long: the binder's figure, which the plugin's pane counts down too. */
internal const val SCAN_MS = IVoicePlant.PTT_SCAN_MS.toLong()

/** A scan reports at most this many devices, then stops: anyone in range can advertise a family's service or name. */
internal const val MAX_FOUND = 16

/** A reported name is cut to this many characters: an extended advertisement can carry about 248 bytes of it. */
internal const val MAX_NAME_CHARS = 32

/**
 * An advertised name as plain text for the picker, or null when nothing is left. Anyone in range sets it (N9), so
 * control, format (the bidirectional controls among them), line and paragraph separator and lone surrogate
 * characters are dropped, and it is cut to [MAX_NAME_CHARS]: it cannot fake or reorder the picker's label.
 */
internal fun plainName(name: String?): String? {
    if (name == null) return null
    val out = StringBuilder()
    var i = 0
    while (i < name.length) {
        val cp = name.codePointAt(i)
        i += Character.charCount(cp)
        if (unsafe(cp)) continue
        if (out.length + Character.charCount(cp) > MAX_NAME_CHARS) break
        out.appendCodePoint(cp)
    }
    return out.toString().trim().ifEmpty { null }
}

private fun unsafe(cp: Int): Boolean =
    when (Character.getType(cp).toByte()) {
        Character.CONTROL,
        Character.FORMAT,
        Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR,
        Character.SURROGATE,
        -> true

        else -> false
    }

/**
 * The scanner filter (plan §11.2): a device that advertises the family's service, or whose advertised name starts
 * with its name prefix, ignoring case. An empty prefix matches no name. Either can be spoofed: the filter only keeps
 * unrelated devices out of the list, and the user picks the one to open.
 */
internal fun GattPttConfig.advertisedBy(
    name: String?,
    services: Collection<UUID>,
): Boolean = service in services || (namePrefix.isNotEmpty() && name?.startsWith(namePrefix, ignoreCase = true) == true)

/**
 * The scan's lifecycle over the platform's scans [S], without the platform: BlePttScanner gives it the start and stop
 * calls and posts each scan's results and failure to it, so the JVM tests reach every rule here.
 *
 * - [start] begins a scan ([begin], null when it could not) that [stop]s on its own after [SCAN_MS]. A start while a
 *   scan runs keeps it, pushes its end back and reports its finds again: the platform refuses an app that starts
 *   scans too often, and the plugin clears its list before a scan.
 * - A result that matches one of [configs] is reported to [onFound] once per address per scan, with its name as
 *   [plainName]; one without an address, or matching none, is dropped. At [MAX_FOUND] finds the scan stops.
 * - A result or failure of a scan that is no longer the running one does nothing; a failure ends the scan.
 *
 * Threads: everything runs on [scheduler], odvoice-audio.
 */
internal class PttScan<S : Any>(
    private val configs: List<GattPttConfig>,
    private val scheduler: ScheduledExecutorService,
    private val begin: () -> S?,
    private val end: (S) -> Unit,
    private val onFound: (name: String?, address: String) -> Unit,
) {
    private var scanning: S? = null
    private var timeout: ScheduledFuture<*>? = null
    private val found = LinkedHashMap<String, String?>() // address to name, in the order found

    fun start() {
        if (scanning == null) {
            val scan = begin() ?: return
            found.clear()
            scanning = scan
            Log.i(TAG, "PTT scan started")
        } else {
            found.forEach { (address, name) -> onFound(name, address) }
        }
        timeout?.cancel(false)
        timeout = scheduler.after(SCAN_MS) { stop() }
    }

    fun stop() {
        val scan = ended() ?: return
        end(scan)
        Log.i(TAG, "PTT scan stopped")
    }

    fun result(
        scan: S,
        address: String?,
        name: String?,
        services: Collection<UUID>,
    ) {
        if (scan !== scanning || address == null || address in found || configs.none { it.advertisedBy(name, services) }) return
        val shown = plainName(name)
        found[address] = shown
        Log.i(TAG, "PTT device found: ${redactMac(address)}")
        onFound(shown, address)
        if (found.size >= MAX_FOUND) stop()
    }

    /** The platform ended [scan] with [errorCode]. */
    fun failed(
        scan: S,
        errorCode: Int,
    ) {
        if (scan !== scanning) return
        ended()
        Log.w(TAG, "PTT scan failed: $errorCode")
    }

    private fun ended(): S? {
        val scan = scanning ?: return null
        scanning = null
        timeout?.cancel(false)
        timeout = null
        return scan
    }
}

/**
 * Scans for the BLE PTT devices of [configs] ([PttScan]); it opens nothing. Bluetooth off reports [onBluetoothOff];
 * without BLUETOOTH_SCAN (declared neverForLocation) it logs a WARNING and scans nothing.
 *
 * The platform filters nothing: a family is found by its service or its name prefix, and the platform's filter has
 * no prefix match. Names come from the scan record only, which needs no BLUETOOTH_CONNECT.
 *
 * A scan is stopped on the platform scanner that started it, never one looked up again: while Bluetooth turns off
 * the adapter hands out no scanner, yet the platform keeps an app's scan when it stays in LE-only mode (BLE_ON, as
 * with Location's Bluetooth scanning on). It drops the scan itself only when Bluetooth goes fully off.
 *
 * Threads: [start], [stop] and [onFound] run on [scheduler], odvoice-audio; the platform's callbacks only post there.
 */
internal class BlePttScanner(
    private val context: Context,
    configs: List<GattPttConfig>,
    private val scheduler: ScheduledExecutorService,
    onFound: (name: String?, address: String) -> Unit,
    private val onBluetoothOff: () -> Unit,
) {
    private val scan: PttScan<Callback> = PttScan(configs, scheduler, ::begin, ::end, onFound)

    /**
     * One platform scan, started on [scanner]: the callback is new each time, so a late result of an older scan is
     * dropped.
     */
    private inner class Callback(
        val scanner: BluetoothLeScanner,
    ) : ScanCallback() {
        override fun onScanResult(
            callbackType: Int,
            result: ScanResult,
        ) {
            val address = result.device?.address
            val record = result.scanRecord
            val name = record?.deviceName
            val services = record?.serviceUuids?.map { it.uuid }.orEmpty()
            scheduler.execute { scan.result(this, address, name, services) }
        }

        override fun onScanFailed(errorCode: Int) {
            scheduler.execute { scan.failed(this, errorCode) }
        }
    }

    fun start() = scan.start()

    fun stop() = scan.stop()

    private fun adapter() = context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun begin(): Callback? {
        val scanner = adapter()?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            onBluetoothOff()
            return null
        }
        val callback = Callback(scanner)
        return try {
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(null, settings, callback)
            callback
        } catch (e: SecurityException) {
            Log.w(TAG, "no BLUETOOTH_SCAN: no PTT scan")
            null
        }
    }

    private fun end(callback: Callback) {
        try {
            callback.scanner.stopScan(callback)
        } catch (e: SecurityException) {
            Log.w(TAG, "PTT scan stop refused: ${e.javaClass.simpleName}")
        } catch (e: IllegalStateException) {
            Log.w(TAG, "PTT scan stop refused: Bluetooth is off") // LE is down too: the platform ended the scan with it
        }
    }
}
