// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

/** The finds the picker keeps, as many as the service's scan reports; the selected device comes on top of them. */
internal const val MAX_PTT_DEVICES = 16

/** A BLE PTT device as the pane lists it; [connected] only for the selected one while its link is up. */
internal data class PttDevice(
    val address: String,
    val name: String?,
    val connected: Boolean,
)

/**
 * The PTT devices the pane's picker shows (plan §7 S11 commit 3), from the service's onPttDevice: the devices the
 * last scan found and the selected one, at most [MAX_PTT_DEVICES] + 1, and the link of the selected one. Memory
 * only; only the selected address is stored (VoicePrefs). Main thread.
 */
internal class PttDevices {
    private val known = LinkedHashMap<String, PttDevice>()

    /**
     * A new scan: its finds replace the old ones, apart from the [selected] device. A linked device may not advertise,
     * so the scan need not find it again.
     */
    fun clear(selected: String?) = known.keys.retainAll(setOfNotNull(selected))

    /** The service lost the link to every device: it was restarted, the plugin's attach ended, or another was picked. */
    fun unlink() = known.replaceAll { _, d -> d.copy(connected = false) }

    /** The user picked [address] over [previous]: a new pick starts unlinked, until its own reader reports. */
    fun picked(
        previous: String?,
        address: String?,
    ) {
        if (address != previous) unlink()
    }

    /**
     * A device found, or the selected one's link changed. A report without a name keeps the name known. A new device
     * other than the [selected] one is dropped once [MAX_PTT_DEVICES] others are known.
     */
    fun report(
        name: String?,
        address: String?,
        connected: Boolean,
        selected: String?,
    ) {
        if (address == null) return
        if (address !in known && address != selected && known.keys.count { it != selected } >= MAX_PTT_DEVICES) return
        known[address] = PttDevice(address, name ?: known[address]?.name, connected)
    }

    /** The selected device first, found or not, then the others in the order found; only the selected one connected. */
    fun rows(selected: String?): List<PttDevice> {
        val chosen = selected?.let { known[it] ?: PttDevice(it, null, false) }
        val others = known.values.filter { it.address != selected }.map { it.copy(connected = false) }
        return listOfNotNull(chosen) + others
    }
}
