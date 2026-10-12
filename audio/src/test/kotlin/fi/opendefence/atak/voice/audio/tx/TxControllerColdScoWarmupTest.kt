// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TxControllerColdScoWarmupTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.codec.FRAME_MS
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
    fun `a cold SCO burst holds COLD_SCO_HOLD_MS before the permit tone`() {
        assertEquals(COLD_SCO_HOLD_MS, TxController.primeHoldMs(coldSco = true))
        assertEquals(700L, COLD_SCO_HOLD_MS, "XV's field-tuned value")
    }

    @Test
    fun `a warm or non-SCO burst has no hold`() {
        assertEquals(0L, TxController.primeHoldMs(coldSco = false))
    }

    @Test
    fun `a cold burst uses the ramp-tolerant gates`() {
        assertEquals(PRIME_COLD_MS, TxController.primeTimeoutMs(cold = true))
        assertEquals(1_500L, PRIME_COLD_MS)
        assertEquals(200, TxController.primeRmsFloor(cold = true))
        assertEquals(15, TxController.primeAliveFrames(cold = true), "300 ms of non-silent 20 ms frames")
    }

    @Test
    fun `a warm burst uses the fast gates`() {
        assertEquals(PRIME_MS, TxController.primeTimeoutMs(cold = false))
        assertEquals(500L, PRIME_MS)
        assertEquals(5, TxController.primeRmsFloor(cold = false))
        assertEquals(3, TxController.primeAliveFrames(cold = false), "50 ms rounds up to three 20 ms frames")
    }

    @Test
    fun `warm gates are strictly faster to confirm than cold gates`() {
        assertTrue(TxController.primeAliveFrames(cold = false) < TxController.primeAliveFrames(cold = true))
        assertTrue(TxController.primeTimeoutMs(cold = false) < TxController.primeTimeoutMs(cold = true))
        assertTrue(TxController.primeRmsFloor(cold = false) < TxController.primeRmsFloor(cold = true))
    }

    @Test
    fun `the alive count covers at least PRIME_ALIVE_MS of audio`() {
        assertTrue(TxController.primeAliveFrames(cold = false) * FRAME_MS >= PRIME_ALIVE_MS)
        assertTrue(TxController.primeAliveFrames(cold = true) * FRAME_MS >= PRIME_ALIVE_COLD_MS)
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
        repeat(TxController.primeAliveFrames(cold = true) - 1) { rig.feed(level = 12) }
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
        repeat(TxController.primeAliveFrames(cold = false)) { rig.feed(level = 12) }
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
