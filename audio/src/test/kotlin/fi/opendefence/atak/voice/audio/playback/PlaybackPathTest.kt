// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioDeviceInfo
import android.media.AudioManager
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.focus.WARM_WINDOW_MS
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PREPARE_GAP_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.timings
import fi.opendefence.atak.voice.audio.tx.FakeEncoder
import fi.opendefence.atak.voice.audio.tx.TptTone
import fi.opendefence.atak.voice.audio.tx.TptToneGenerator
import fi.opendefence.atak.voice.audio.tx.TxController
import org.junit.Rule
import org.junit.rules.TestRule
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Past a reply burst's end and the warm window, so the next round starts cold. */
private const val REST_MS = 2_000 + TRACK_IDLE_MS + WARM_WINDOW_MS + 500

/**
 * The whole playback path, mix, sink and writer, on a simulated device (PlaybackRig): what is heard, and when the
 * track comes and goes.
 */
class PlaybackPathTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    @Test
    fun `a burst plays whole on a fresh track, behind no pre-roll`() {
        val rig = PlaybackRig()
        rig.burst(50)
        rig.run(3_000 + WARM_WINDOW_MS)
        assertEquals(50 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(listOf(0), rig.pads)
        val wait = OUT_START_FRAMES + CUSHION_START_MS * FRAME_SAMPLES / FRAME_MS // the writer's buffer and the cushion
        assertTrue(rig.track.leadIn <= wait, "${rig.track.leadIn} samples of silence ahead of the voice")
        assertEquals(0, rig.track.allUnderruns)
        assertEquals(listOf("focus", "open", "unfocus", "close"), rig.events)
    }

    @Test
    fun `silence plays between bursts inside the window, on the same track, and a reply asks for nothing it waits on`() {
        val rig = PlaybackRig()
        rig.burst(10)
        rig.burst(10, startMs = 3_000) // past the idle, inside the cool-down
        rig.run(4_000)
        assertEquals(1, rig.track.opens)
        assertEquals(20 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.allUnderruns, "the writer filled the gap with silence")
        assertEquals(listOf("focus", "open", "unfocus", "focus", "unfocus"), rig.events)
        assertEquals(1, rig.audio.requests, "the reply's enterRx only ended the cool-down")
    }

    @Test
    fun `focus goes TRACK_IDLE_MS after the last audible sample, and the track with the controller's give-back`() {
        val rig = PlaybackRig()
        rig.burst(10) // the last packet comes at 180 ms
        rig.run(2_000)
        assertEquals(listOf("focus", "open", "unfocus"), rig.events)
        assertTrue(rig.sink.playing, "warm")
        rig.run(WARM_WINDOW_MS)
        val closed = rig.closedAt.single()
        val idleAt = 180 + TRACK_IDLE_MS
        assertTrue(closed in idleAt + WARM_WINDOW_MS..idleAt + WARM_WINDOW_MS + 100, "closed at $closed ms")
        assertEquals(10 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(0, rig.track.discarded)
        assertFalse(rig.audio.holdsFocus)
        rig.burst(1)
        rig.run(100)
        assertEquals(2, rig.track.opens, "after the window a burst opens a new track")
    }

    @Test
    fun `a key-up nobody follows gives focus and the track back after its train, with no warm window`() {
        val rig = PlaybackRig()
        rig.sink.keyUp()
        rig.run(TRACK_IDLE_MS + PREPARE_GAP_MS - 10)
        assertTrue(rig.audio.holdsFocus && rig.sink.playing, "the track plays ahead of the audio")
        rig.run(20)
        assertEquals(listOf("focus", "open", "close", "drop"), rig.events)
        assertFalse(rig.audio.holdsFocus, "given back at once: nobody spoke")
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        assertEquals(TrackSink.State.IDLE, rig.sink.state)
    }

    @Test
    fun `a focus loss in the window closes the warm track at once`() {
        val rig = PlaybackRig()
        rig.burst(5)
        rig.run(1_000)
        assertTrue(rig.sink.playing)
        val lostAt = rig.clock.now
        rig.controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) // a phone call
        rig.run(10)
        assertEquals(listOf(lostAt), rig.closedAt)
        assertEquals(TrackSink.State.IDLE, rig.sink.state)
    }

    @Test
    fun `a window burst whose audio never plays still gives focus and the track back`() {
        val rig = PlaybackRig()
        rig.burst(5)
        rig.run(1_000)
        assertEquals(TrackSink.State.WARM, rig.sink.state)
        rig.playback.tone(ShortArray(FRAME_SAMPLES) { 1 }) { _, _ -> }() // a permit tone that a quick release cancelled
        rig.run(TRACK_IDLE_MS + 100)
        assertEquals(TrackSink.State.WARM, rig.sink.state, "the writer's next idle report gave focus back")
        rig.run(WARM_WINDOW_MS)
        assertEquals(TrackSink.State.IDLE, rig.sink.state)
        assertFalse(rig.audio.holdsFocus)
    }

    @Test
    fun `a release with a packet in flight takes no focus back`() {
        val rig = PlaybackRig()
        rig.burst(5)
        rig.run(1_000)
        rig.playback.play(1, voice(1), false)
        rig.releaseAudio()
        rig.run(WARM_WINDOW_MS)
        assertEquals(1, rig.audio.requests)
        assertFalse(rig.audio.holdsFocus)
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        assertEquals(TrackSink.State.IDLE, rig.sink.state)
    }

    @Test
    fun `a burst over SCO after the window taught the speaker a small buffer plays whole`() {
        val rig = PlaybackRig()
        rig.burst(5)
        rig.run(WARM_WINDOW_MS + 3_000)
        assertEquals(PULL_SAMPLES, rig.playout.size, "learned in the window's silence")
        rig.hfpOnly = true
        rig.track.period = FRAME_SAMPLES + 2 // a resampling SCO output
        rig.track.periodMs = FRAME_MS.toLong()
        val underran = rig.track.allUnderruns
        rig.burst(100)
        rig.run(3_000)
        assertEquals(underran, rig.track.allUnderruns)
        assertEquals(105 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(PULL_SAMPLES, rig.playout.size, "the speaker's size is kept")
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
    fun `a reply that waits for SCO when the headset goes plays whole on the new route`() {
        val rig = PlaybackRig()
        rig.hfpOnly = true
        rig.scoAnswers = false
        rig.burst(100)
        rig.later(500) {
            rig.hfpOnly = false // the HFP-only headset went
            rig.sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        }
        rig.run(4_000)
        assertEquals(100 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(listOf("focus", "sco", "unsco", "unfocus", "focus", "open", "unfocus"), rig.events)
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
    fun `packets late past their concealment are dropped, and playback re-anchors with no underrun`() {
        val rig = PlaybackRig()
        for (i in 0 until 50) {
            val late = if (i >= 20) 80L else 0L // from the 21st on, 80 ms late: past the cushion
            rig.later(i * FRAME_MS + late) { rig.playback.play(1, voice(1), false) }
        }
        rig.run(3_000)
        val lost = CONCEAL_MAX_SAMPLES / FRAME_SAMPLES // the packets whose concealment played
        assertEquals((50 - lost) * FRAME_SAMPLES - 1, rig.track.voice, "and the resume's fade-in starts from silence")
        assertEquals(0, rig.track.allUnderruns)
    }

    @Test
    fun `after a stall the backlog drains through the talker's pause, with no word lost and no underrun`() {
        val rig = PlaybackRig()
        // 100 packets, of which the network holds the 30th to the 70th back 800 ms and then hands them over at once;
        // the talker paused from the 35th to the 70th.
        val released = 70 * FRAME_MS.toLong()
        for (i in 0 until 100) {
            val level = if (i in 35 until 70) 0 else 1
            rig.later(if (i in 30 until 70) released else i * FRAME_MS.toLong()) { rig.playback.play(1, voice(level), false) }
        }
        rig.later(99 * FRAME_MS.toLong()) { rig.playback.play(1, ByteArray(0), true) }
        rig.run(99 * FRAME_MS + 300L)
        assertEquals(65 * FRAME_SAMPLES, rig.track.voice, "every word, played out 300 ms after the last packet")
        rig.run(1_000)
        assertEquals(65 * FRAME_SAMPLES, rig.track.voice)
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
    fun `a press opens no track, and a burst's end opens one that a reply plays on with no focus wait`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(1_000)
        assertTrue(PTT_TALKING in tx.ptt)
        assertEquals(emptyList(), rig.events, "nothing opens at a press")
        tx.controller.stop()
        rig.run(10)
        assertEquals(listOf("open"), rig.events, "in the cool-down exitTx started, which holds focus: none is asked for")
        rig.burst(10, startMs = 300) // the reply
        rig.run(1_500)
        assertEquals(1, rig.track.opens)
        assertEquals(10 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(listOf("open", "focus", "unfocus"), rig.events)
        assertEquals(1, rig.audio.requests, "transmit's: the reply's enterRx only ended the cool-down")
        rig.run(WARM_WINDOW_MS)
        assertEquals("close", rig.events.last(), "the track went with the give-back")
    }

    @Test
    fun `a press that ends under a key-up nobody follows keeps its cool-down, on the key-up's track`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(500)
        rig.sink.keyUp() // another talker keys up and lets go
        rig.run(300)
        assertEquals(TrackSink.State.ACTIVE, rig.sink.state)
        tx.controller.stop()
        rig.run(TRACK_IDLE_MS + PREPARE_GAP_MS)
        assertEquals(TrackSink.State.WARM, rig.sink.state, "the key-up's track is the warm track")
        assertTrue(rig.audio.holdsFocus, "the press's cool-down")
        assertFalse("drop" in rig.events)
        rig.run(WARM_WINDOW_MS)
        assertFalse(rig.audio.holdsFocus)
        assertEquals(TrackSink.State.IDLE, rig.sink.state)
    }

    @Test
    fun `a key-up's run that began in a cool-down leaves it a warm track at its end`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(1_000)
        tx.controller.stop()
        rig.run(10)
        assertEquals(TrackSink.State.WARM, rig.sink.state)
        rig.sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) // the warm track goes, the press's cool-down stays
        rig.run(10)
        rig.sink.keyUp() // a key-up nobody follows, inside the cool-down
        rig.run(TRACK_IDLE_MS + PREPARE_GAP_MS + 20)
        assertEquals(TrackSink.State.WARM, rig.sink.state, "the cool-down's warm track, opened afresh")
        assertTrue(rig.audio.holdsFocus)
        rig.run(WARM_WINDOW_MS)
        assertFalse(rig.audio.holdsFocus)
        assertEquals(TrackSink.State.IDLE, rig.sink.state)
    }

    @Test
    fun `on the speaker route the track a burst's end opens finds the speaker selected, and a cold burst engages at its end`() {
        val rig = PlaybackRig()
        rig.speakerRoute = true
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(1_000)
        assertFalse(rig.audio.speaker, "transmit selects no speaker")
        tx.controller.stop()
        rig.run(10)
        assertEquals(listOf("open"), rig.events)
        assertEquals(listOf(true), rig.speakerAtOpen, "selected before the open, not by the reply that plays on it")
        rig.burst(10, startMs = 300) // the reply
        rig.run(1_500)
        assertEquals(1, rig.track.opens)
        rig.run(WARM_WINDOW_MS)
        assertEquals("close", rig.events.last())
        assertFalse(rig.audio.speaker, "the give-back took it back with the track")
        rig.burst(5) // a cold burst
        rig.run(100)
        assertEquals(listOf(true, false), rig.speakerAtOpen, "it plays on its track's own route")
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode, "without the mode's switch")
        rig.run(1_000) // its end engages, the speaker first, for a reply press
        assertEquals(listOf(true, false, true), rig.audio.speakerCalls)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, rig.audio.mode)
    }

    @Test
    fun `a cold burst on the speaker enters the mode once its last audio is heard, long before the track idles`() {
        val rig = PlaybackRig()
        rig.speakerRoute = true
        rig.burst(10)
        rig.run(250) // the burst and its start wait
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        rig.run(REPLY_AFTER_MS + 100)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, rig.audio.mode, "ready for a reply press")
        assertEquals(TrackSink.State.ACTIVE, rig.sink.state, "TRACK_IDLE_MS has not passed")
        assertEquals(listOf(true), rig.audio.speakerCalls)
    }

    @Test
    fun `transmit reopens a warm track outside its capture's session in it, so a burst during it plays there whole`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(1_000)
        tx.controller.stop()
        rig.run(100) // the warm track opens; past the refractory
        rig.joined = false // the next capture's session, which the warm track is not in
        tx.press()
        rig.run(200)
        assertEquals(listOf("open", "open"), rig.events, "reopened at TALKING, in silence")
        rig.joined = true
        rig.burst(10, startMs = 100)
        rig.run(1_500)
        assertEquals(2, rig.track.opens)
        assertEquals(10 * FRAME_SAMPLES, rig.track.voice)
    }

    @Test
    fun `the track a burst's end opens goes with its cool-down's give-back, and a re-press in the window keeps it`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(1_000)
        tx.controller.stop()
        rig.run(100) // past the refractory
        tx.press() // it waits for nothing of playback's: on a device the open may still be under way
        rig.run(1_000)
        assertEquals(2, tx.ptt.count { it == PTT_TALKING })
        val stoppedAt = rig.clock.now
        tx.controller.stop()
        rig.run(WARM_WINDOW_MS + 200)
        assertEquals(listOf("open", "close"), rig.events, "one track for both bursts")
        val closed = rig.closedAt.single()
        assertTrue(closed in stoppedAt + WARM_WINDOW_MS..stoppedAt + WARM_WINDOW_MS + 100, "closed at $closed ms")
        assertFalse(rig.audio.holdsFocus)
    }

    @Test
    fun `a burst that a focus loss or a teardown ends opens no track, as focus goes back in the same task`() {
        val rig = PlaybackRig()
        rig.speakerRoute = true
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        rig.onSuspend = { tx.controller.abort(withTone = true) } // as root B wires it
        tx.press()
        rig.run(1_000)
        rig.controller.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) // a phone call
        rig.run(1_000)
        tx.press()
        rig.run(1_000)
        tx.controller.abort(withTone = false) // Plant's teardown: transmit, then releaseAudio
        rig.releaseAudio()
        rig.run(WARM_WINDOW_MS)
        assertEquals(2, tx.ptt.count { it == PTT_TALKING }, "both bursts went on the air")
        assertEquals(TxController.State.IDLE, tx.controller.state)
        assertEquals(emptyList(), rig.events)
        assertEquals(emptyList(), rig.audio.speakerCalls, "nor a speaker selection")
        assertFalse(rig.audio.holdsFocus)
    }

    @Test
    fun `a reply that reaches playback before a burst's end pre-warms gets the one track`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        tx.press()
        rig.run(1_000)
        rig.playback.play(1, voice(1), false) // the reply's first packet, as the burst ends
        tx.controller.stop()
        rig.burst(9, startMs = FRAME_MS.toLong())
        rig.run(1_500)
        assertEquals(1, rig.track.opens)
        assertEquals(10 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(listOf("focus", "open", "unfocus"), rig.events, "the reply's own request opened it")
    }

    /**
     * The SM-A356B reply run, rounds 1 and 2: a 2 s screen press, whose end pre-warms the track on the playback thread;
     * 0.8 s after the release the same speaker's 75 packets, 20 ms apart, and no terminator (the probe sends none); the
     * next press 13.4 s after the one before. In round 2 the reply's first decode put out nothing, so its second
     * packet's audio was once taken for the end of a dry run, with no start (rx.mix) from the writer. Round 1 counts
     * too few frames for the cushion to be learned.
     */
    @Test
    fun `a reply after a burst that lost its terminator starts, though its first packet decodes to nothing`() {
        val (rig, tx) = replyRig()
        round(rig, tx) { rig.burst(75, terminator = false) }
        round(rig, tx) {
            rig.holdNext = true
            rig.burst(75, terminator = false)
        }
        assertEquals(List(2) { "rx.mix warm=1 cushion=$CUSHION_START_MS" }, starts())
        assertEquals(150 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(List(2) { listOf("open", "focus", "unfocus", "close") }.flatten(), rig.events)
    }

    @Test
    fun `a reply after a terminator that came behind a dry run starts, though its first packet decodes to nothing`() {
        val (rig, tx) = replyRig()
        round(rig, tx) {
            rig.burst(75, terminator = false)
            rig.later(75 * FRAME_MS + 200L) { rig.playback.play(1, ByteArray(0), true) } // after its audio played out
        }
        round(rig, tx) {
            rig.holdNext = true
            rig.burst(75, terminator = false)
        }
        assertEquals(List(2) { "rx.mix warm=1 cushion=$CUSHION_START_MS" }, starts())
    }

    @Test
    fun `a reply after a release between bursts starts, though its first packet decodes to nothing`() {
        val (rig, tx) = replyRig()
        round(rig, tx) { rig.burst(75, terminator = false) }
        rig.releaseAudio()
        round(rig, tx) {
            rig.holdNext = true
            rig.burst(75, terminator = false)
        }
        assertEquals(List(2) { "rx.mix warm=1 cushion=$CUSHION_START_MS" }, starts())
    }

    @Test
    fun `two speakers' replies after bursts that lost their terminators each start on their own wait`() {
        val (rig, tx) = replyRig()
        for (holds in listOf(false, true)) {
            round(rig, tx) {
                rig.holdNext = holds // round 2: nothing out for speaker 1's first packet; speaker 2's decoder is its own
                rig.burst(75, terminator = false)
                rig.burst(75, level = 2, session = 2, startMs = 10, terminator = false)
            }
        }
        // Round 1's two bursts count enough steady frames for round 2's to learn the cushion.
        val cushions = listOf(CUSHION_START_MS, CUSHION_START_MS, CUSHION_MIN_MS, CUSHION_MIN_MS)
        assertEquals(cushions.map { "rx.mix warm=1 cushion=$it" }, starts())
        assertEquals(CUSHION_MIN_MS, rig.playback.cushion)
    }

    @Test
    fun `a reply whose first packet comes before the pre-warm's open, or during it, starts on its own wait`() {
        val (rig, tx) = replyRig()
        round(rig, tx) { rig.burst(75, terminator = false) }
        for (ahead in listOf(true, false)) {
            tx.press()
            rig.run(2_000)
            rig.holdNext = true
            if (ahead) rig.playback.play(1, voice(1), false) // taken ahead of the open, decoded to nothing
            tx.controller.stop() // the pre-warm opens the track some tasks on
            // Otherwise the reply comes while the open runs, and the playback thread takes it right after.
            rig.burst(if (ahead) 74 else 75, startMs = if (ahead) FRAME_MS.toLong() else 1, terminator = false)
            rig.run(REST_MS)
        }
        val cushions = listOf(CUSHION_START_MS, CUSHION_START_MS, CUSHION_MIN_MS) // learned once two replies counted
        assertEquals(cushions.map { "rx.mix warm=1 cushion=$it" }, starts())
        assertEquals(CUSHION_MIN_MS, rig.playback.cushion)
        assertEquals(225 * FRAME_SAMPLES, rig.track.voice)
        assertEquals(3, rig.track.opens)
    }

    @Test
    fun `a route change transmit held back reaches playback ahead of the pre-warm, which then keeps its track`() {
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        // A wired headset came mid-burst: the router fans the change out at PTT_IDLE.
        tx.onIdle = { rig.clock.execute { rig.sink.onRoute(AudioDeviceInfo.TYPE_WIRED_HEADSET) } }
        tx.press()
        rig.run(1_000)
        tx.controller.stop()
        rig.run(10)
        assertEquals(listOf("open"), rig.events, "the change found no track to take down")
        assertTrue(rig.sink.playing)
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
        rig.opens = false // no track: the sink drops the tone
        val tx = TxOnPlayback(rig)
        tx.press()
        rig.run(2_000)
        assertTrue(PTT_TALKING !in tx.ptt, "states: ${tx.ptt}")
        assertEquals(TxController.State.IDLE, tx.controller.state)
    }

    /** The speakers' starts logged so far (rx.mix). */
    private fun starts() = timings().filter { it.startsWith("rx.mix") }

    /** A rig with the timing lines on, and transmit on it without tones, as in the reply run. */

    private fun replyRig(): Pair<PlaybackRig, TxOnPlayback> {
        Timing.on = true
        val rig = PlaybackRig()
        val tx = TxOnPlayback(rig)
        tx.controller.tones = false
        return rig to tx
    }

    /** A reply run round: a 2 s press, whose end pre-warms the track, [reply] 0.8 s after the release, then [REST_MS]. */
    private fun round(
        rig: PlaybackRig,
        tx: TxOnPlayback,
        reply: () -> Unit,
    ) {
        tx.press()
        rig.run(2_000)
        tx.controller.stop()
        rig.run(800)
        reply()
        rig.run(REST_MS)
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
     * A TxController with tones on whose tones play through [rig], wired as root B wires it: one audio controller for
     * both directions, and the completion posted to the audio thread (the rig's clock too). A press primes on loud
     * frames. [onIdle] runs at each PTT_IDLE, where root B flushes a route change transmit held back.
     */
    private class TxOnPlayback(
        private val rig: PlaybackRig,
    ) {
        val ptt = mutableListOf<Int>()
        val writtenAtDone = mutableListOf<Int>() // the tone samples written when each completion came
        var onIdle: () -> Unit = {}
        private var burst: Int? = null

        val controller: TxController =
            TxController(
                scoLink = ScoLink(scheduler = rig.clock, pin = { false }, pinned = { false }, unpin = {}, watch = { {} }),
                scheduler = rig.clock,
                audio = rig.controller,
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
                onPtt = {
                    ptt += it
                    if (it == PTT_IDLE) onIdle()
                    if (it == PTT_TALKING) rig.clock.execute { rig.sink.onCapture() }
                },
                keyUp = {},
                ensureForeground = {},
                screenOn = { true },
                prewarm = {
                    rig.controller.routeForWarmTrack()
                    rig.clock.execute { rig.sink.prewarm() }
                },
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
