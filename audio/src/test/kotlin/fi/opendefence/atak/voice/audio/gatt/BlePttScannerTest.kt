// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.gatt

import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PTT_SCAN_MAX_FOUND
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

private val SERVICE: UUID = UUID.fromString("0000aaa0-0000-1000-8000-00805f9b34fb")
private val OTHER: UUID = UUID.fromString("0000bbb0-0000-1000-8000-00805f9b34fb")
private val CONFIG = GattPttConfig("Btn-", SERVICE, UUID.fromString("0000aaa1-0000-1000-8000-00805f9b34fb"), 0x01)

/** The scanner (plan §7 S11): its filter, a device of a known family once per address, and the scan's lifecycle. */
class BlePttScannerTest {
    private val scheduler = ManualScheduler()
    private val found = mutableListOf<Pair<String?, String>>()
    private val begun = mutableListOf<Any>()
    private val ended = mutableListOf<Any>()
    private var refuse = false
    private val scan = scanOf(CONFIG)

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    private fun scanOf(config: GattPttConfig) =
        PttScan(
            listOf(config),
            scheduler,
            { if (refuse) null else Any().also { begun += it } },
            { ended += it },
            { name, address -> found += name to address },
        )

    private fun PttScan<Any>.offer(
        address: String?,
        name: String?,
        services: Collection<UUID>,
    ) = result(begun.last(), address, name, services)

    private fun started(s: PttScan<Any> = scan) = s.also { it.start() }

    @Test
    fun `a device that advertises the family's service is found`() {
        started().offer("00:00:00:00:00:01", null, listOf(OTHER, SERVICE))
        assertEquals(listOf<Pair<String?, String>>(null to "00:00:00:00:00:01"), found)
    }

    @Test
    fun `a device whose name starts with the family's prefix is found, ignoring case`() {
        started().offer("00:00:00:00:00:01", "Btn-7", emptyList())
        scan.offer("00:00:00:00:00:02", "btn-8", emptyList())
        assertEquals(listOf<Pair<String?, String>>("Btn-7" to "00:00:00:00:00:01", "btn-8" to "00:00:00:00:00:02"), found)
    }

    @Test
    fun `anything else is dropped`() {
        started().offer("00:00:00:00:00:01", "Headset", listOf(OTHER))
        scan.offer("00:00:00:00:00:02", "My Btn-", emptyList()) // the prefix only counts at the start
        scan.offer("00:00:00:00:00:03", null, emptyList())
        scan.offer(null, "Btn-1", listOf(SERVICE)) // no address to select
        assertEquals(emptyList(), found)
    }

    @Test
    fun `an empty prefix matches no name`() {
        started(scanOf(CONFIG.copy(namePrefix = ""))).run { offer("00:00:00:00:00:01", "Anything", emptyList()) }
        assertEquals(emptyList(), found)
    }

    @Test
    fun `each address is reported once per scan`() {
        started()
        repeat(3) { scan.offer("00:00:00:00:00:01", "Btn-1", listOf(SERVICE)) }
        assertEquals(1, found.size)
        scan.stop()
        started().offer("00:00:00:00:00:01", "Btn-1", listOf(SERVICE)) // a new scan
        assertEquals(2, found.size)
    }

    @Test
    fun `a name is reported as plain text, cut short, and null when nothing is left`() {
        started().offer("00:00:00:00:00:01", "Btn-1\nconnected\u202E\u2066x\u2069", emptyList())
        scan.offer("00:00:00:00:00:02", "Btn-" + "w".repeat(MAX_NAME_CHARS), emptyList())
        scan.offer("00:00:00:00:00:03", "\u200E\u0007", listOf(SERVICE))
        scan.offer("00:00:00:00:00:04", "Btn-\uD83D\uDCFB\uD800", emptyList()) // a pair kept, a lone half dropped
        assertEquals(
            listOf<Pair<String?, String>>(
                "Btn-1connectedx" to "00:00:00:00:00:01",
                "Btn-" + "w".repeat(MAX_NAME_CHARS - 4) to "00:00:00:00:00:02",
                null to "00:00:00:00:00:03",
                "Btn-\uD83D\uDCFB" to "00:00:00:00:00:04",
            ),
            found,
        )
        scan.start() // the replay reports the plain names too
        assertEquals(found.take(4), found.drop(4))
    }

    @Test
    fun `the log carries the address redacted`() {
        started()
        Log.lines.clear() // the start's line
        scan.offer("12:34:56:78:9A:BC", "Btn-1", listOf(SERVICE))
        assertEquals(listOf("I/ODVoice: PTT device found: 12:XX:XX:XX:XX:BC"), Log.lines)
    }

    @Test
    fun `a scan stops on its own`() {
        started()
        scheduler.advance(SCAN_MS - 1)
        assertEquals(emptyList(), ended)
        scheduler.advance(1)
        assertEquals(begun, ended)
        scan.offer("00:00:00:00:00:01", "Btn-1", emptyList())
        assertEquals(emptyList(), found, "a result after the stop")
    }

    @Test
    fun `a start while scanning keeps the scan, pushes its end back and reports its finds again`() {
        started().offer("00:00:00:00:00:01", "Btn-1", emptyList())
        scan.offer("00:00:00:00:00:02", null, listOf(SERVICE))
        scheduler.advance(SCAN_MS - 1_000)
        scan.start()
        assertEquals(1, begun.size, "a second platform scan")
        assertEquals(
            listOf<Pair<String?, String>>(
                "Btn-1" to "00:00:00:00:00:01",
                null to "00:00:00:00:00:02",
                "Btn-1" to "00:00:00:00:00:01",
                null to "00:00:00:00:00:02",
            ),
            found,
        )
        scheduler.advance(SCAN_MS - 1)
        assertEquals(emptyList(), ended)
        scheduler.advance(1)
        assertEquals(begun, ended)
    }

    @Test
    fun `a scan stops at the cap`() {
        started()
        for (i in 1..PTT_SCAN_MAX_FOUND + 3) scan.offer("00:00:00:00:00:%02X".format(i), "Btn-$i", emptyList())
        assertEquals(PTT_SCAN_MAX_FOUND, found.size)
        assertEquals(begun, ended)
    }

    @Test
    fun `a failure ends the scan, and a late result of it does nothing`() {
        started()
        val failed = begun.single()
        scan.failed(failed, 6)
        scan.failed(failed, 6)
        assertEquals(1, Log.lines.count { it == "W/ODVoice: PTT scan failed: 6" })
        scan.offer("00:00:00:00:00:01", "Btn-1", emptyList())
        scheduler.advance(SCAN_MS)
        assertEquals(emptyList(), ended, "the platform ended it already")
        assertEquals(emptyList(), found)
        scan.start()
        assertEquals(2, begun.size, "the next start begins a new scan")
        scan.result(failed, "00:00:00:00:00:02", "Btn-2", emptyList())
        assertEquals(emptyList(), found, "a result of the failed scan")
    }

    @Test
    fun `a scan that could not begin runs nothing`() {
        refuse = true
        scan.start()
        scan.stop()
        scheduler.advance(SCAN_MS)
        assertEquals(emptyList(), begun)
        assertEquals(emptyList(), ended)
        assertEquals(0, scheduler.queued)
    }
}
