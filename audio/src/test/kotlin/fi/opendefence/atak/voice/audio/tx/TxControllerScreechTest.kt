// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TxControllerScreechTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The 2026-05-19 screech (XV 7fa675a): garbage frames from a not-yet-routed SCO input broke the encoder's state, and
 * every later frame went out as screech. Two defences remain: the level measure priming gates on, and an encoder
 * that throws is replaced, so the next frame encodes on fresh state. XV could only sketch the second one inline;
 * here the real controller runs it.
 */
class TxControllerScreechTest {
    @Test
    fun `rms of an empty frame is 0`() {
        assertEquals(0, TxController.rms(ShortArray(0)))
    }

    @Test
    fun `rms of silence is 0`() {
        assertEquals(0, TxController.rms(ShortArray(FRAME_SAMPLES)))
    }

    @Test
    fun `rms of the stuck -1 fill of an unrouted SCO input is 1`() {
        assertEquals(1, TxController.rms(ShortArray(FRAME_SAMPLES) { -1 }))
    }

    @Test
    fun `rms of speech is well above the priming floors`() {
        val speech = ShortArray(FRAME_SAMPLES) { (10_000.0 * sin(it * 0.2)).toInt().toShort() }
        assertTrue(TxController.rms(speech) > 1_000)
    }

    @Test
    fun `rms of full scale does not overflow`() {
        assertEquals(Short.MAX_VALUE.toInt(), TxController.rms(ShortArray(FRAME_SAMPLES) { Short.MAX_VALUE }))
    }

    @Test
    fun `an encoder that throws is closed and replaced, and the next frame encodes on the fresh one`() {
        val rig = TxRig()
        rig.talk()
        rig.feedMany(4) // the fourth frame pushes the first out
        val broken = rig.encoders.single()
        assertEquals(1, broken.inputs.size)
        broken.throwNext = true
        rig.feed() // the second frame meets the error
        assertTrue(broken.closed, "the broken encoder is closed")
        assertEquals(2, rig.encoders.size, "a fresh encoder comes from the factory")
        assertEquals(1, rig.voiceFrames, "the frame that failed is not sent")
        val next = rig.feed()
        val fresh = rig.encoders.last()
        assertEquals(1, fresh.inputs.size, "the next frame encodes on the fresh encoder")
        assertTrue(fresh.inputs.single() !== next, "frames still leave in order, behind the held tail")
        assertEquals(2, rig.voiceFrames)
        assertEquals(TxController.State.TALKING, rig.tx.state)
    }

    @Test
    fun `an encoder that fails on every frame ends the burst after ENCODE_FAILURES_MAX encoders`() {
        val rig = TxRig()
        rig.encodersThrow = true
        rig.talk()
        rig.feedMany(3 + 10) // the held tail, then ten frames to encode
        assertEquals(ENCODE_FAILURES_MAX, rig.encoders.size, "one encoder per failure, never one per frame")
        assertTrue(rig.encoders.all { it.closed })
        assertEquals(TxController.State.DENYING, rig.tx.state)
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertEquals(0, rig.terminators, "nothing went out, so no terminator")
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    @Test
    fun `an encoder that cannot be replaced ends the burst with the deny tone`() {
        val rig = TxRig()
        rig.talk()
        rig.feedMany(4)
        rig.encoders.single().throwNext = true
        rig.encoderFails = true
        rig.feed()
        assertEquals(TxController.State.DENYING, rig.tx.state)
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertEquals(1, rig.terminators, "the voice that went out is terminated")
        rig.toneDone()
        rig.assertIdleAndReleased()
    }
}
