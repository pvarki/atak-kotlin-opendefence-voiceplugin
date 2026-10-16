// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice

import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PTT_SCAN_MAX_FOUND
import kotlin.test.Test
import kotlin.test.assertEquals

private const val A = "00:11:22:33:44:55"
private const val B = "66:77:88:99:AA:BB"

/** The picker's list: the selected device first, the scan's finds after it, and only the selected one connected. */
class PttDevicesTest {
    private val devices = PttDevices()

    @Test
    fun `the selected device leads even before a scan found it`() {
        devices.report("b", B, false, null)
        assertEquals(listOf(PttDevice(A, null, false), PttDevice(B, "b", false)), devices.rows(A))
        assertEquals(listOf(PttDevice(B, "b", false)), devices.rows(null))
    }

    @Test
    fun `a link report keeps the name the scan found`() {
        devices.report("a", A, false, null)
        devices.report(null, A, true, A)
        assertEquals(listOf(PttDevice(A, "a", true)), devices.rows(A))
    }

    @Test
    fun `only the selected device shows connected`() {
        devices.report(null, A, true, B) // a link that belonged to a device since deselected
        assertEquals(listOf(PttDevice(B, null, false), PttDevice(A, null, false)), devices.rows(B))
    }

    @Test
    fun `a lost service unlinks every device, and a new scan forgets the old finds`() {
        devices.report("a", A, true, A)
        devices.report("b", B, false, null)
        devices.unlink()
        assertEquals(listOf(PttDevice(A, "a", false), PttDevice(B, "b", false)), devices.rows(A))
        devices.clear(null)
        assertEquals(listOf(PttDevice(A, null, false)), devices.rows(A))
    }

    @Test
    fun `a scan keeps the selected device's link`() {
        devices.report("a", A, true, A)
        devices.report("b", B, false, null)
        devices.clear(A) // a linked device may not advertise, so the scan may not find it again
        assertEquals(listOf(PttDevice(A, "a", true)), devices.rows(A))
    }

    @Test
    fun `re-selecting a device linked earlier starts not connected`() {
        devices.report("a", A, true, A)
        devices.picked(A, B)
        devices.picked(B, A)
        assertEquals(listOf(PttDevice(A, "a", false)), devices.rows(A))
        devices.report(null, A, true, A) // its new reader's link
        devices.picked(A, A) // the same pick again: the service keeps the open reader
        assertEquals(listOf(PttDevice(A, "a", true)), devices.rows(A))
    }

    @Test
    fun `the finds are capped, and the selected device still counts`() {
        for (i in 1..PTT_SCAN_MAX_FOUND + 5) devices.report("p$i", "00:00:00:00:00:%02X".format(i), false, null)
        assertEquals(PTT_SCAN_MAX_FOUND, devices.rows(null).size)
        devices.report(null, A, true, A)
        assertEquals(PTT_SCAN_MAX_FOUND + 1, devices.rows(A).size)
        assertEquals(PttDevice(A, null, true), devices.rows(A).first())
        devices.report("b", B, false, A)
        assertEquals(PTT_SCAN_MAX_FOUND + 1, devices.rows(A).size, "a find over the cap")
    }

    @Test
    fun `a report without an address is dropped`() {
        devices.report("x", null, true, null)
        assertEquals(emptyList(), devices.rows(null))
    }
}
