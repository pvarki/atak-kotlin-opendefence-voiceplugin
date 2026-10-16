// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TxControllerSmokeTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The controller stands up and runs one burst end to end on fakes. XV's version only constructed it under
 * Robolectric and checked a shadow AudioManager; nothing here needs Android.
 */
class TxControllerSmokeTest {
    @Test
    fun `the controller stands up clean, idle and silent`() {
        val rig = TxRig()
        rig.scheduler.runUntilIdle()
        assertEquals(TxController.State.IDLE, rig.tx.state)
        assertTrue(rig.ptt.isEmpty(), "nothing is reported before a press")
        assertTrue(rig.captures.isEmpty() && rig.tones.isEmpty() && rig.emitted.isEmpty())
        assertEquals(0, rig.audio.enters)
        assertEquals(0, rig.link.holdersCount())
        assertEquals(0, rig.scheduler.queued, "no timer runs while idle")
        assertEquals(0, rig.encoders.single().calls, "armed, the next burst's encoder stands ready, unused")
    }

    @Test
    fun `one press runs from the permit tone through voice to the terminator`() {
        val rig = TxRig()
        rig.talk()
        val frames = rig.feedMany(10)
        rig.tx.stop()
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING, PTT_IDLE), rig.ptt)
        assertEquals(listOf(TptTone.PERMIT), rig.tones.map { it.tone })
        assertEquals(10, rig.voiceFrames, "every frame: the screen button holds none back")
        assertTrue(rig.delivered.indices.all { rig.delivered[it] === frames[it] }, "in capture order")
        assertEquals(
            listOf(false),
            rig.emitted
                .dropLast(1)
                .map { it.second }
                .distinct(),
        )
        assertTrue(rig.emitted.last().second, "the burst ends with the terminator")
        assertEquals(1, rig.audio.enters)
        assertEquals(1, rig.audio.exits)
        rig.assertIdleAndReleased()
    }

    @Test
    fun `a cold SCO press runs end to end and gives SCO back after the cool-down`() {
        val rig = TxRig(scoNeeded = true)
        rig.tx.start()
        rig.sco.comeUp()
        rig.feed(level = 1_000)
        rig.scheduler.advance(COLD_SCO_HOLD_MS)
        assertEquals(listOf(TptTone.PERMIT), rig.tones.map { it.tone })
        rig.scheduler.advance(TptToneGenerator.durationMs(TptTone.PERMIT))
        rig.toneDone()
        rig.scheduler.advance(rig.gateMs())
        rig.feedMany(8)
        rig.tx.stop()
        assertEquals(8, rig.voiceFrames)
        assertEquals(1, rig.terminators)
        rig.assertIdleAndReleased()
    }
}
