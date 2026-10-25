// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.util.Log
import fi.opendefence.atak.voice.audio.vox.VoxPause
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val SQUATTER_UID = 10_456

/** The AUDIT rate limits of plan §11.6 on a manual clock. */
class AuditTest {
    private var now = 5_000L

    private fun audits() = Log.lines.filter { it.startsWith("E/") && "AUDIT" in it }.map { it.substringAfter(": ") }

    private val dir = createTempDirectory("audit").toFile()
    private val markFile = File(dir, "audit-mark")

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @AfterTest
    fun removeMark() {
        dir.deleteRecursively()
    }

    @Test
    fun `a stream logs its first hit at once, then one line a minute with the count`() {
        val limiter = AuditLimiter { now }
        assertEquals(0, limiter.hit())
        repeat(1_000) { assertNull(limiter.hit()) } // a flood within the minute adds no line
        now += REJECT_LOG_EVERY_MS
        assertEquals(1_001, limiter.hit())
        now += REJECT_LOG_EVERY_MS - 1
        assertNull(limiter.hit())
        now += 1
        assertEquals(2, limiter.hit())
    }

    @Test
    fun `the line names the count only after the first`() {
        audit("foreign_start_ignored", 0)
        audit("foreign_start_ignored", 3)
        assertEquals(listOf("AUDIT foreign_start_ignored", "AUDIT foreign_start_ignored count=3"), audits())
    }

    @Test
    fun `refusals log the first per UID, then one a minute with the count`() {
        now = 0
        val log = RejectionLog { now }
        log.rejected(SQUATTER_UID)
        repeat(5) { log.rejected(SQUATTER_UID) }
        log.rejected(SQUATTER_UID + 1)
        now = REJECT_LOG_EVERY_MS - 1
        log.rejected(SQUATTER_UID)
        now = REJECT_LOG_EVERY_MS
        log.rejected(SQUATTER_UID)
        log.rejected(SQUATTER_UID)
        now = 2 * REJECT_LOG_EVERY_MS
        log.rejected(SQUATTER_UID)
        assertEquals(
            listOf(
                "AUDIT caller_rejected uid=$SQUATTER_UID",
                "AUDIT caller_rejected uid=${SQUATTER_UID + 1}",
                "AUDIT caller_rejected uid=$SQUATTER_UID count=7",
                "AUDIT caller_rejected uid=$SQUATTER_UID count=2",
            ),
            audits(),
        )
    }

    @Test
    fun `a named log writes its own event, per UID, as the callers' one does`() {
        val log = RejectionLog({ now }, null, ::audit, "volume_key_foreign")
        log.rejected(SQUATTER_UID)
        log.rejected(SQUATTER_UID)
        now += REJECT_LOG_EVERY_MS
        log.rejected(SQUATTER_UID)
        assertEquals(listOf("AUDIT volume_key_foreign uid=$SQUATTER_UID", "AUDIT volume_key_foreign uid=$SQUATTER_UID count=2"), audits())
    }

    @Test
    fun `VOX's switch logs each value as a stream of its own, so an off and an on show at once`() {
        now = 0
        val log = VoxSwitchLog({ now }, null, ::audit)
        log.switched(false)
        log.switched(true)
        repeat(3) {
            log.switched(false)
            log.switched(true)
        }
        now = REJECT_LOG_EVERY_MS
        log.switched(true)
        assertEquals(listOf("AUDIT vox_switch off", "AUDIT vox_switch on", "AUDIT vox_switch on count=4"), audits())
    }

    @Test
    fun `VOX's lifts log each reason and lifter as a stream of its own, so no count mixes two`() {
        now = 0
        val log = VoxLiftLog({ now }, null, ::audit)
        log.lifted(VoxPause.USER, byPress = true)
        log.lifted(VoxPause.USER, byPress = false)
        log.lifted(VoxPause.MIC, byPress = false)
        repeat(3) { log.lifted(VoxPause.USER, byPress = true) }
        now = REJECT_LOG_EVERY_MS
        log.lifted(VoxPause.USER, byPress = true)
        val lines = listOf("USER by=press", "USER by=switch", "MIC by=switch", "USER by=press count=4")
        assertEquals(lines.map { "AUDIT vox_pause_lifted reason=$it" }, audits())
    }

    @Test
    fun `the refusal table stays bounded and forgets the oldest UID first`() {
        val log = RejectionLog { now }
        repeat(REJECT_UIDS_MAX + 1) {
            now += REJECT_LOG_EVERY_MS // each in a new window, under the first-line limit
            log.rejected(it)
        }
        Log.lines.clear()
        log.rejected(REJECT_UIDS_MAX) // still counted: no new first line
        log.rejected(0) // forgotten: logged again as a first refusal
        assertEquals(listOf("AUDIT caller_rejected uid=0"), audits())
    }

    @Test
    fun `new UIDs past the first-line limit are counted in one rate-limited line`() {
        val log = RejectionLog { now }
        repeat(REJECT_FIRSTS_MAX + 50) { log.rejected(SQUATTER_UID + it) } // a caller that changes UID
        assertEquals(
            (0 until REJECT_FIRSTS_MAX).map { "AUDIT caller_rejected uid=${SQUATTER_UID + it}" } + "AUDIT caller_rejected uids_over_limit",
            audits(),
        )
        Log.lines.clear()
        now += REJECT_LOG_EVERY_MS
        log.rejected(SQUATTER_UID + 1_000) // a new window: a first line again
        repeat(REJECT_FIRSTS_MAX) { log.rejected(SQUATTER_UID + 2_000 + it) }
        assertEquals(
            (listOf(1_000) + (0 until REJECT_FIRSTS_MAX - 1).map { 2_000 + it }).map { "AUDIT caller_rejected uid=${SQUATTER_UID + it}" } +
                "AUDIT caller_rejected uids_over_limit count=50",
            audits(),
        )
    }

    @Test
    fun `a process started within a minute of the last line writes nothing before the minute is over`() {
        val first = AuditMark(markFile) { now }
        assertNull(first.primedAt)
        RejectionLog({ now }, first.primedAt, first::write).rejected(SQUATTER_UID)
        assertEquals(listOf("AUDIT caller_rejected uid=$SQUATTER_UID"), audits())
        Log.lines.clear()
        val lineAt = now
        now += REJECT_LOG_EVERY_MS - 1 // the process was killed, and a new one starts
        val mark = AuditMark(markFile) { now }
        assertEquals(lineAt, mark.primedAt)
        val log = RejectionLog({ now }, mark.primedAt, mark::write)
        val starts = AuditLimiter({ now }, mark.primedAt)
        log.rejected(SQUATTER_UID)
        repeat(REJECT_FIRSTS_MAX + 1) { log.rejected(SQUATTER_UID + 1 + it) } // fresh UIDs as well
        assertNull(starts.hit())
        assertEquals(emptyList(), audits())
        now = lineAt + REJECT_LOG_EVERY_MS // the minute of the last line is over: counts, as in one process
        assertEquals(2, starts.hit())
        log.rejected(SQUATTER_UID + 1_000)
        assertEquals(listOf("AUDIT caller_rejected uid=${SQUATTER_UID + 1_000}"), audits())
        now += REJECT_LOG_EVERY_MS - 1
        log.rejected(SQUATTER_UID)
        assertEquals("AUDIT caller_rejected uid=$SQUATTER_UID count=1", audits().last())
        assertEquals(now, AuditMark(markFile) { now }.primedAt) // each line moves the mark
    }

    @Test
    fun `a mark outside the minute, ahead of the clock or unreadable primes nothing`() {
        assertNull(AuditMark(markFile) { now }.primedAt) // none yet
        markFile.writeText((now - REJECT_LOG_EVERY_MS).toString())
        assertNull(AuditMark(markFile) { now }.primedAt)
        markFile.writeText((now + 1).toString()) // an earlier boot
        assertNull(AuditMark(markFile) { now }.primedAt)
        markFile.writeText("garbage")
        assertNull(AuditMark(markFile) { now }.primedAt)
    }

    @Test
    fun `a mark that cannot be written leaves the line in place`() {
        val mark = AuditMark(File(dir, "missing/audit-mark")) { now }
        mark.write("foreign_start_ignored", 0)
        assertEquals(listOf("AUDIT foreign_start_ignored"), audits())
        assertNull(AuditMark(File(dir, "missing/audit-mark")) { now }.primedAt)
    }
}
