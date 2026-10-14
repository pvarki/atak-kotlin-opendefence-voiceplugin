// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Transmit with the tones off, the plugin's default: no tone ever plays, and no audio waits for one. Without SCO the
 * burst's first frame ends priming and goes out (VOICE-ROADMAP M3); with the tones on, priming's gates stay
 * (TxControllerStateMachineTest).
 */
class TxTonesOffTest {
    private val rig = TxRig()
    private val tx = rig.tx.also { it.tones = false }

    /** A press and its first frame. */
    private fun press() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
    }

    @Test
    fun `a press goes on the air with its first frame at any level, never before it, and with no tone`() {
        assertTrue(tx.start())
        assertEquals(TxController.State.PRIMING, tx.state)
        assertTrue(rig.ptt.isEmpty(), "no TALKING before a frame exists")
        val first = rig.feed(level = 0)
        assertEquals(TxController.State.TALKING, tx.state)
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING), rig.ptt)
        assertTrue(rig.delivered.single() === first, "frame 0 goes out")
        rig.feedMany(2)
        assertEquals(3, rig.voiceFrames, "every frame goes out: no tone gate")
        assertTrue(rig.tones.isEmpty())
    }

    @Test
    fun `a microphone that delivers no frame within PRIME_MS is denied`() {
        assertTrue(tx.start())
        rig.scheduler.advance(PRIME_MS - 1)
        assertEquals(TxController.State.PRIMING, tx.state)
        rig.scheduler.advance(1)
        assertEquals(listOf(PTT_DENIED, PTT_IDLE), rig.ptt)
        assertTrue(rig.emitted.isEmpty())
        rig.assertIdleAndReleased()
    }

    @Test
    fun `over SCO the priming gates stay, and the frames they took are dropped`() {
        // A cold link starts with hiss, and an input not yet routed with garbage (TxControllerScreechTest).
        val cold = TxRig(sco = true).also { it.tx.tones = false }
        assertTrue(cold.tx.start())
        cold.scoUp()
        repeat(TxController.primeAliveFrames(cold = true) - 1) { cold.feed(level = 12) }
        assertEquals(TxController.State.PRIMING, cold.tx.state, "hiss below the cold floor")
        cold.feed(level = 12)
        cold.scheduler.advance(COLD_SCO_HOLD_MS)
        assertEquals(TxController.State.TALKING, cold.tx.state)

        val warm = TxRig(sco = true).also { it.tx.tones = false }
        warm.link.acquire(this) // playback holds the link up
        warm.scoUp()
        assertTrue(warm.tx.start())
        warm.feed(level = 0)
        assertEquals(TxController.State.PRIMING, warm.tx.state, "one silent frame is not enough")
        repeat(TxController.primeAliveFrames(cold = false) - 1) { warm.feed(level = 0) }
        assertEquals(TxController.State.TALKING, warm.tx.state)
        for (r in listOf(cold, warm)) assertTrue(r.delivered.isEmpty(), "priming's frames never go out")
    }

    @Test
    fun `a refused press reports DENIED and IDLE at once, with no tone`() {
        tx.canTalk = false
        assertFalse(tx.start())
        assertEquals(listOf(PTT_DENIED, PTT_IDLE), rig.ptt)
        assertTrue(rig.tones.isEmpty())
        rig.assertIdleAndReleased()
    }

    @Test
    fun `an abort mid-burst ends at IDLE at once, with the terminator and no tone`() {
        press()
        rig.feedMany(2)
        tx.abort(withTone = true) // the cap, can-talk lost, a capture fault
        assertEquals(listOf(PTT_DENIED, PTT_IDLE), rig.ptt.takeLast(2))
        assertEquals(1, rig.terminators)
        assertTrue(rig.tones.isEmpty())
        rig.assertIdleAndReleased()
    }

    @Test
    fun `the warning only reports, and voice keeps going out`() {
        press()
        tx.warn()
        assertEquals(TxController.State.WARNING, tx.state)
        assertEquals(PTT_TIMEOUT_WARNING, rig.ptt.last())
        rig.feedMany(2)
        assertEquals(3, rig.voiceFrames, "the first frame, and both under the warning")
        assertTrue(rig.tones.isEmpty())
    }
}
