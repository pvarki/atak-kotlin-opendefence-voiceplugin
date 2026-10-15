// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TxControllerColdScoWarmupTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The cold-SCO start of a burst. After a cold SCO set-up the uplink modem underruns for a while (XV's 2026-07-10
 * field capture), so the permit tone waits COLD_SCO_HOLD_MS more, and priming uses ramp-tolerant gates: a cold
 * chipset delivers noise-floor hiss for 300 ms or more. A warm link (the cool-down, or SCO held by playback) has
 * settled and uses the fast gates: XV's 2026-07-13 regression gave every warm burst the cold gate, and operators
 * released before anything went out. XV's start-of-burst frame drop is not ported: its production count was 0.
 * Values are milliseconds, never frames: XV's frames were 10 ms, ours are 20 ms.
 */
class TxControllerColdScoWarmupTest {
    @Test
    fun `the gates keep their tuned values`() {
        assertEquals(700L, COLD_SCO_HOLD_MS, "XV's field-tuned value")
        assertEquals(500L, PRIME_MS)
        assertEquals(1_500L, PRIME_COLD_MS)
        assertEquals(5, PRIME_RMS_FLOOR)
        assertEquals(200, PRIME_RMS_FLOOR_COLD)
        assertEquals(3, PRIME_ALIVE_FRAMES, "50 ms rounds up to three 20 ms frames")
        assertEquals(15, PRIME_ALIVE_COLD_FRAMES, "300 ms of non-silent 20 ms frames")
    }

    @Test
    fun `a cold SCO burst waits PRIME_COLD_MS for its first frame`() {
        val rig = TxRig(sco = true)
        rig.tx.start()
        rig.scoUp() // priming starts as the link comes up
        rig.scheduler.advance(PRIME_COLD_MS - 1)
        assertEquals(TxController.State.PRIMING, rig.tx.state, "a warm burst would have timed out at PRIME_MS")
        rig.scheduler.advance(1)
        assertEquals(TptTone.DENY, rig.tones.single().tone, "no frame: the microphone is dead")
    }

    @Test
    fun `a cold SCO burst plays the permit tone COLD_SCO_HOLD_MS after the microphone is live`() {
        val rig = TxRig(sco = true)
        rig.tx.start()
        rig.scoUp()
        rig.feed(level = 1_000)
        val live = rig.scheduler.now
        rig.scheduler.advance(COLD_SCO_HOLD_MS - 1)
        assertTrue(rig.tones.isEmpty())
        assertEquals(TxController.State.PERMIT, rig.tx.state, "frames are still discarded in the hold")
        rig.scheduler.advance(1)
        assertEquals(live + COLD_SCO_HOLD_MS, rig.tones.single().at)
        assertEquals(listOf(PTT_PERMIT), rig.ptt)
    }

    @Test
    fun `a cold SCO burst ignores hiss below the cold floor until 300 ms of it have come`() {
        val rig = TxRig(sco = true)
        rig.tx.start()
        rig.scoUp()
        rig.feed(level = 0)
        repeat(PRIME_ALIVE_COLD_FRAMES - 1) { rig.feed(level = 12) }
        assertEquals(TxController.State.PRIMING, rig.tx.state, "zeros do not count, hiss is below the floor")
        rig.feed(level = 12)
        assertEquals(TxController.State.PERMIT, rig.tx.state)
    }

    @Test
    fun `a warm SCO burst primes on the fast gates and plays the permit tone at once`() {
        val rig = TxRig(sco = true)
        rig.link.acquire(this) // playback holds the link up
        rig.scoUp()
        rig.tx.start()
        assertEquals(TxController.State.PRIMING, rig.tx.state)
        repeat(PRIME_ALIVE_FRAMES) { rig.feed(level = 12) }
        assertEquals(TptTone.PERMIT, rig.tones.single().tone, "no hold on a warm link")
    }

    @Test
    fun `a cold burst whose SCO never came up is denied, never primed without the link`() {
        val rig = TxRig(sco = true)
        rig.tx.start()
        rig.scheduler.advance(fi.opendefence.atak.voice.audio.route.SCO_ACQUIRE_MS)
        rig.feed(level = 1_000)
        assertEquals(TptTone.DENY, rig.tones.single().tone)
        assertTrue(rig.captures.isEmpty())
    }
}
