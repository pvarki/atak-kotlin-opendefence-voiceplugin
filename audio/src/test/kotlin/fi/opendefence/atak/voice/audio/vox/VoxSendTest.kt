// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.route.RouteSnapshot
import fi.opendefence.atak.voice.audio.tx.INPUT_VOX
import fi.opendefence.atak.voice.audio.tx.PttDispatcher
import fi.opendefence.atak.voice.audio.tx.TX_CAP_MS
import fi.opendefence.atak.voice.audio.tx.TptTone
import fi.opendefence.atak.voice.audio.tx.TptToneGenerator
import fi.opendefence.atak.voice.audio.tx.TxController.State
import fi.opendefence.atak.voice.audio.tx.TxRig
import fi.opendefence.atak.voice.audio.tx.WARN_LEAD_MS
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.MIC
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_OUT
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * VOX's bursts through transmit (VOICE-ROADMAP M6c): TxRig's TxController, a real PttDispatcher with the service's cap,
 * and a real Vox on the rig's clock and ScoLink, listening on a wired headset whose record is a recorder ([record]).
 * The test is the capture thread, posting the open, the onset ring, the frames and the close as CaptureLoop does, and
 * Plant: a press goes to the dispatcher, then to VOX, and PTT_IDLE posts VOX's evaluation.
 */
class VoxSendTest {
    private val rig = TxRig()
    private val tx = rig.tx
    private val dir = createTempDirectory("vox").toFile()
    private val record = mutableListOf<String>() // VOX's record: "arm", "start b", "stop", "release g", "untag b"
    private var generation = 0 // the last hold's
    private val reports = mutableListOf<VoxState>()
    private val dispatcher: PttDispatcher =
        PttDispatcher(rig.scheduler, tx::start, tx::stop, tx::warn) {
            vox.capped()
            tx.abort(withTone = true)
        }
    private val vox: Vox =
        Vox(
            audio = rig.scheduler,
            scoLink = rig.link,
            mark = VoxPauseMark(File(dir, "vox-pause")).also { it.erase() },
            devices = { RouteSnapshot(listOf(MIC, WIRED_IN), WIRED_OUT, null, null) },
            armed = { tx.foreground },
            canTalk = { tx.canTalk },
            transmitting = { tx.state != State.IDLE },
            locked = { false },
            arm = {
                record += "arm"
                ++generation
            },
            start = { record += "start $it" },
            stop = { record += "stop" },
            releaseHold = { record += "release $it" },
            holdMode = {},
            report = { reports += it },
            lockedConnect = {},
            lockedUsbOpen = {},
            switched = {},
            lifted = { _, _ -> },
            press = { dispatcher.down(INPUT_VOX, it) },
            release = { dispatcher.up(INPUT_VOX) },
            forget = { dispatcher.forgetVox() },
            untag = { record += "untag $it" },
            tagged = { true }, // the record carries each number the test posts an open for
            routed = { WIRED_IN },
            busy = { false },
            othersBusy = { false },
            onAir = {},
            refusedBusy = {},
            refusedLockedUsb = {},
            now = { rig.scheduler.now },
        ).also {
            rig.onCapture = it::capture
            rig.onPttAlso = { state -> if (state == PTT_IDLE) rig.scheduler.execute { it.evaluate() } }
            it.setSwitch(true)
            listening(it)
        }

    @AfterTest
    fun removeMark() {
        dir.deleteRecursively()
    }

    /** VOX's record reports the headset's input, and the next burst's encoder is built: VOX listens. */
    private fun listening(v: Vox = vox) {
        v.onRoute(WIRED_IN, generation)
        rig.scheduler.runUntilIdle()
        assertEquals(VoxState.ARMED, reports.last())
    }

    /** The capture thread's open of [burst], a frame on: the open, then the onset ring, posted in that order, and run. */
    private fun open(burst: Int): List<ShortArray> {
        rig.scheduler.advance(FRAME_MS.toLong())
        val ring = List(2) { rig.frame() }
        rig.scheduler.execute { vox.onOpen(burst) }
        for (f in ring) rig.scheduler.execute { tx.onPcm(burst, f) }
        rig.scheduler.runUntilIdle()
        return ring
    }

    @Test
    fun `from VOX's open to its close the onset goes first and one terminator last, and a press then starts at once`() {
        val ring = open(VOX)
        assertEquals(VoxState.OPEN, reports.last())
        val own = rig.feedMany(3)
        rig.scheduler.execute { vox.onClose(VOX) } // the capture thread's, at the frame the gate closed on
        rig.scheduler.runUntilIdle()
        assertEquals(ring + own, rig.delivered, "the onset first, then the burst's own frames, by identity")
        assertEquals(1, rig.terminators)
        assertTrue(rig.emitted.last().let { it.first.isEmpty() && it.second }, "the terminator comes last")
        assertEquals(VoxState.ARMED, reports.last())
        assertEquals(listOf("arm", "release 1", "untag -2"), record, "VOX's record ran on throughout, with no hold")
        assertTrue(dispatcher.down(INPUT_SCREEN), "nothing held or locked out, and no refractory")
        assertEquals(State.PRIMING, tx.state)
    }

    @Test
    fun `a press during VOX's burst ends it with one terminator, and runs on a record of its own`() {
        tx.tones = false // the press goes out from its first frame
        open(VOX)
        rig.feedMany(2)
        record.clear()
        assertTrue(dispatcher.down(INPUT_SCREEN))
        vox.pressed()
        assertEquals(1, rig.terminators, "VOX's")
        assertEquals(listOf("untag -2", "stop", "start 1"), record, "VOX's record stops, and the press builds its own")
        val sent = rig.emitted.size
        assertEquals(rig.feedMany(2), rig.delivered.takeLast(2))
        assertEquals(2, rig.emitted.drop(sent).count { it.first.isNotEmpty() }, "the press's packets follow")
    }

    @Test
    fun `can-talk lost mid-burst sends one terminator and forgets VOX's id, and an open once it returns begins`() {
        open(VOX)
        rig.feedMany(2)
        tx.canTalk = false // transmit's abort, then VOX hears of it
        vox.evaluate()
        assertEquals(1, rig.terminators)
        assertEquals(VoxState.WAITING_NET, reports.last())
        rig.toneDone() // the deny tone
        tx.canTalk = true
        vox.evaluate()
        listening()
        open(VOX - 1)
        assertEquals(State.TALKING, tx.state, "VOX's id stayed neither held nor locked out")
    }

    @Test
    fun `the cap of VOX's burst sends DENIED and one terminator, pauses VOX, holds nothing, and a press lifts it`() {
        open(VOX)
        val warnAt = rig.scheduler.now + TX_CAP_MS - WARN_LEAD_MS
        val capAt = rig.scheduler.now + TX_CAP_MS
        while (rig.scheduler.now < warnAt) rig.feed()
        assertEquals(PTT_TIMEOUT_WARNING, rig.ptt.last())
        rig.scheduler.advance(TptToneGenerator.durationMs(TptTone.WARNING))
        rig.toneDone()
        while (rig.scheduler.now < capAt) rig.feed()
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertEquals(1, rig.terminators)
        assertEquals(VoxState.PAUSED_CAP, reports.last())
        assertEquals(listOf("arm", "release 1", "stop", "untag -2"), record, "the pause stops the record, the abort ends the burst")
        rig.toneDone() // the deny tone
        assertTrue(dispatcher.down(INPUT_SCREEN), "nothing held or locked out")
        vox.pressed()
        dispatcher.up(INPUT_SCREEN)
        listening() // the pause lifted: VOX takes the press's record back
    }

    @Test
    fun `an open while a capped key is still held is refused`() {
        tx.tones = false
        assertTrue(dispatcher.down(INPUT_KEY))
        vox.pressed()
        rig.feed() // TALKING
        rig.scheduler.advance(TX_CAP_MS) // the key, still held, is locked out
        listening() // the burst's record is VOX's again
        val sent = rig.emitted.size
        open(VOX)
        assertEquals(State.IDLE, tx.state)
        assertEquals(sent, rig.emitted.size, "nothing of the refused open goes out")
        assertEquals("untag -2", record.last())
        dispatcher.up(INPUT_KEY) // its release ends the lock-out
        open(VOX - 1)
        assertEquals(State.TALKING, tx.state)
    }

    private companion object {
        /** VOX's first number, as the capture thread draws it. */
        const val VOX = -2
    }
}
