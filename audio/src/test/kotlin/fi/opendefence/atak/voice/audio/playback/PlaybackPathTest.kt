// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.tx.FakeAudioController
import fi.opendefence.atak.voice.audio.tx.FakeEncoder
import fi.opendefence.atak.voice.audio.tx.TptTone
import fi.opendefence.atak.voice.audio.tx.TptToneGenerator
import fi.opendefence.atak.voice.audio.tx.TxController
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The whole playback path, mix, sink and writer, on a simulated device (PlaybackRig): what is heard, and when the
 * track comes and goes.
 */
class PlaybackPathTest {
    @Test
    fun `a burst plays whole on a fresh track, behind the pre-roll`() {
        val rig = PlaybackRig()
        rig.burst(50)
        rig.run(3_000)
        assertEquals(50 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(listOf(PREROLL_SAMPLES), rig.pads)
        assertTrue(rig.track.leadIn >= PREROLL_SAMPLES, "${rig.track.leadIn} samples of silence ahead of the voice")
        assertEquals(0, rig.track.allUnderruns)
        assertEquals(listOf("focus", "open", "close", "unfocus"), rig.events)
    }

    @Test
    fun `silence plays between bursts inside the idle time, on the same track`() {
        val rig = PlaybackRig()
        rig.burst(10)
        rig.burst(10, startMs = 500)
        rig.run(2_000)
        assertEquals(1, rig.track.opens)
        assertEquals(20 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.allUnderruns, "the writer filled the gap with silence")
    }

    @Test
    fun `the track goes TRACK_IDLE_MS after the last audible sample, which has played`() {
        val rig = PlaybackRig()
        rig.burst(10) // the last packet comes at 180 ms
        rig.run(2_000)
        val closed = rig.closedAt.single()
        assertTrue(closed in 180 + TRACK_IDLE_MS..180 + TRACK_IDLE_MS + 100, "closed at $closed ms")
        assertEquals(10 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.discarded)
    }

    @Test
    fun `a cold SCO burst reaches the track whole, behind no pad`() {
        // One speaker sends 300 packets of 20 ms, one every 20 ms; SCO comes up after 2 s.
        val rig = coldSco(scoUpAt = 2_000L)
        rig.burst(300)
        rig.run(10_000)
        assertEquals(300 * FRAME_SAMPLES, rig.track.voice, "every packet played")
        assertEquals(0, rig.track.discarded)
        assertEquals(listOf(0), rig.pads)
    }

    @Test
    fun `a 1 s burst that ended before a 1_5 s SCO set-up still plays whole`() {
        val rig = coldSco(scoUpAt = 1_500L)
        rig.burst(50)
        rig.run(4_000)
        assertEquals(50 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.discarded)
    }

    @Test
    fun `the tail of a 5 s cold SCO burst is not cut`() {
        val rig = coldSco(scoUpAt = 1_500L)
        rig.burst(250)
        rig.run(8_000)
        assertEquals(250 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.discarded)
    }

    @Test
    fun `a burst on a link transmit holds and a warm SCO reply never underrun, at any mixer phase or SCO rate`() {
        // 962: AudioFlinger's period for a 48 kHz track on a resampling 16 or 8 kHz SCO output.
        for (period in listOf(FRAME_SAMPLES, FRAME_SAMPLES + 2)) {
            for (phase in 0L until FRAME_MS) {
                val clock = ManualScheduler()
                val rig = PlaybackRig(clock, FakeTrack(clock, period, FRAME_MS.toLong(), phase))
                rig.hfpOnly = true
                rig.burst(5)
                rig.run(TRACK_IDLE_MS + 500) // played, idle and closed: SCO_HOT
                assertEquals(TrackSink.State.SCO_HOT, rig.sink.state)
                rig.burst(250)
                rig.run(5_000 + TRACK_IDLE_MS + 500)
                val at = "period $period, phase $phase"
                assertEquals(0, rig.track.allUnderruns, at)
                assertEquals(255 * FRAME_SAMPLES, rig.track.voice, at)
            }
        }
    }

    @Test
    fun `a late packet plays silence, never an underrun`() {
        val rig = PlaybackRig()
        for (i in 0 until 50) {
            val late = if (i >= 20) 80L else 0L // from the 21st on, 80 ms late
            rig.later(i * FRAME_MS + late) { rig.playback.play(1, byteArrayOf(1), false) }
        }
        rig.run(3_000)
        assertEquals(50 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.allUnderruns)
    }

    @Test
    fun `a 150 ms tone on a fresh track plays whole before the track goes`() {
        val rig = PlaybackRig()
        val done = mutableListOf<Boolean>()
        rig.playback.tone(ShortArray(TONE_SAMPLES) { 1 }) { played, _ -> done += played }
        rig.run(SCO_HOLD_MS)
        assertEquals(TONE_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.discarded, "the idle close dropped nothing")
        assertEquals(listOf(true), done)
    }

    @Test
    fun `a permit tone that plays leads to TALKING, its completion after the write of its last sample`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.press()
        rig.run(1_000)
        assertTrue(PTT_TALKING in tx.ptt)
        val permit = TptToneGenerator.generate(TptTone.PERMIT).count { it != 0.toShort() }
        assertEquals(listOf(permit), tx.writtenAtDone, "every sample of the tone was written before it was done")
    }

    @Test
    fun `a permit tone whose track stops taking audio under it never leads to TALKING`() {
        val rig = PlaybackRig()
        rig.track.during = { if (rig.track.writes > 2) rig.track.stopped = true } // two writes, then it refuses
        val tx = TxOnPlayback(rig)
        tx.press()
        rig.run(2_000)
        assertTrue(PTT_TALKING !in tx.ptt, "states: ${tx.ptt}")
        assertEquals(TxController.State.IDLE, tx.controller.state)
    }

    @Test
    fun `a permit tone the sink cannot play never leads to TALKING`() {
        val rig = PlaybackRig()
        rig.grant = false // playback focus refused: the sink drops the tone
        val tx = TxOnPlayback(rig)
        tx.press()
        rig.run(2_000)
        assertTrue(PTT_TALKING !in tx.ptt, "states: ${tx.ptt}")
        assertEquals(0, rig.track.opens)
    }

    /** A rig over HFP-only Bluetooth whose SCO comes up at [scoUpAt]. */
    private fun coldSco(scoUpAt: Long): PlaybackRig {
        val rig = PlaybackRig()
        rig.hfpOnly = true
        rig.scoAnswers = false
        rig.clock.schedule(Runnable { rig.sink.onScoUp() }, scoUpAt, TimeUnit.MILLISECONDS)
        return rig
    }

    /**
     * A TxController with tones on whose tones play through [rig], wired as root B wires it: the completion is posted
     * to the audio thread (the rig's clock too). A press primes on loud frames.
     */
    private class TxOnPlayback(
        private val rig: PlaybackRig,
    ) {
        val ptt = mutableListOf<Int>()
        val writtenAtDone = mutableListOf<Int>() // the tone samples written when each completion came
        private var burst: Int? = null

        val controller: TxController =
            TxController(
                scoLink = ScoLink(scheduler = rig.clock, pin = { false }, pinned = { false }, unpin = {}, watch = { {} }),
                scheduler = rig.clock,
                audio = FakeAudioController(),
                needsSco = { false },
                capture = { burst = it },
                tone = { tone, id ->
                    val pcm = TptToneGenerator.generate(tone)
                    rig.playback.tone(pcm) { played, queuedMs ->
                        if (played) writtenAtDone += rig.track.voiceWritten
                        rig.clock.execute { controller.onToneDone(id, queuedMs, played) }
                    }
                },
                newEncoder = { FakeEncoder() },
                emit = { _, _ -> },
                onPtt = { ptt += it },
                ensureForeground = {},
                screenOn = { true },
            ).also {
                it.canTalk = true
                it.foreground = true
                it.tones = true
            }

        fun press() {
            controller.start(INPUT_SCREEN)
            repeat(3) { i ->
                rig.later(i * FRAME_MS.toLong()) { burst?.let { b -> controller.onPcm(b, ShortArray(FRAME_SAMPLES) { 1_000 }) } }
            }
        }
    }

    private companion object {
        const val TONE_SAMPLES = SAMPLE_RATE_HZ * 150 / 1000
    }
}
