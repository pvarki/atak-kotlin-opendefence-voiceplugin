// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Frames held back as the release tail before any goes out. */
private val TAIL_FRAMES = (TAIL_MS / FRAME_MS).toInt()

/** Transmit with the tones off, the plugin's default: no tone ever plays, and no audio waits for one. */
class TxTonesOffTest {
    private val rig = TxRig()
    private val tx = rig.tx.also { it.tones = false }

    /** A press through priming on a speech-level frame. */
    private fun press() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
    }

    @Test
    fun `a press goes on the air once the microphone is live, with no tone`() {
        press()
        assertEquals(TxController.State.TALKING, tx.state)
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING), rig.ptt)
        rig.feedMany(TAIL_FRAMES + 2)
        assertEquals(2, rig.voiceFrames, "every frame past the release tail goes out: no tone gate")
        assertTrue(rig.tones.isEmpty())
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
        rig.feedMany(TAIL_FRAMES + 2)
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
        rig.feedMany(TAIL_FRAMES + 2)
        assertEquals(2, rig.voiceFrames)
        assertTrue(rig.tones.isEmpty())
    }
}
