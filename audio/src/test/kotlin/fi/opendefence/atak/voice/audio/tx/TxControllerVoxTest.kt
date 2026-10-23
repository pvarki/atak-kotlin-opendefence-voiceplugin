// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.tx

import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.capture.IDLE_TAG
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.timings
import org.junit.Rule
import org.junit.rules.TestRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * VOX's opens in transmit (VOICE-ROADMAP M6c): IDLE to TALKING within the call on VOX's live record and the encoder
 * built ahead, with no priming, permit tone, refractory or SCO hold of transmit's own, and refused quietly. The rig
 * plays tones, so each case also shows that none plays for VOX; its first run builds the encoder for the next burst.
 */
class TxControllerVoxTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    private val rig = TxRig().also { it.scheduler.runUntilIdle() }
    private val tx = rig.tx
    private val voxHold = Any() // VOX's hold on the link: Vox's own refuses a re-pin

    /** A press on [r] through to TALKING, tones on or off. */
    private fun pressOnAir(r: TxRig) {
        if (r.tx.tones) {
            r.talk()
        } else {
            assertTrue(r.tx.start())
            r.feed(level = 1_000)
        }
        assertEquals(TxController.State.TALKING, r.tx.state)
    }

    /** The link up on [r] under VOX's hold alone, as Vox holds it for its record. */
    private fun voxLink(r: TxRig) {
        r.link.acquire(voxHold, refusesRepin = true)
        r.sco.comeUp()
    }

    @Test
    fun `a VOX open goes straight to TALKING on the ready encoder, and its first frames are the onset's`() {
        val early = rig.feed(burst = VOX) // read under VOX's number before transmit took the open
        val built = rig.encoders.size
        assertTrue(tx.start(INPUT_VOX, VOX))
        assertEquals(TxController.State.TALKING, tx.state, "TALKING within the call")
        assertEquals(built, rig.encoders.size, "no codec is set up on the open's path")
        assertEquals(listOf(PTT_TALKING), rig.ptt, "TALKING alone, with no PERMIT")
        assertEquals(1, rig.keyUps)
        assertEquals(listOf<Int?>(VOX), rig.captures, "VOX's record goes on under its number")
        val first = rig.feed()
        assertEquals(1, rig.voiceFrames, "the onset's first frame goes out as it comes")
        val second = rig.feed()
        assertEquals(2, rig.voiceFrames, "and so does its second")
        assertSame(first, rig.delivered[0])
        assertSame(second, rig.delivered[1])
        assertTrue(rig.delivered.none { it === early }, "a frame read before the open never goes out")
        assertTrue(rig.tones.isEmpty())
    }

    @Test
    fun `a VOX open never primes or plays the permit tone, and no refractory stands between it and a press`() {
        for (tones in listOf(true, false)) {
            val afterPress = TxRig().also { it.tx.tones = tones }
            pressOnAir(afterPress)
            afterPress.tx.stop()
            afterPress.scheduler.advance(1) // the next burst's encoder is built too
            val reports = afterPress.ptt.size
            val played = afterPress.tones.size
            assertTrue(afterPress.tx.start(INPUT_VOX, VOX), "tones=$tones: 1 ms after a press's stop")
            assertEquals(TxController.State.TALKING, afterPress.tx.state, "tones=$tones: no PRIMING or PERMIT on the way")
            assertEquals(listOf(PTT_TALKING), afterPress.ptt.drop(reports), "tones=$tones")
            val onset = afterPress.feedMany(2)
            assertEquals(onset, afterPress.delivered.takeLast(2), "tones=$tones: both go out, with no tone to wait for")
            assertEquals(played, afterPress.tones.size, "tones=$tones: no tone")
            afterPress.tx.stop()
            assertFalse(afterPress.tx.start(), "tones=$tones: VOX's end leaves the press's own refractory running")
            afterPress.scheduler.advance(REFRACTORY_COLD_MS)
            assertTrue(afterPress.tx.start(), "tones=$tones: which ends as it would have")

            val afterVox = TxRig().also { it.tx.tones = tones }
            afterVox.scheduler.runUntilIdle()
            assertTrue(afterVox.tx.start(INPUT_VOX, VOX))
            afterVox.feedMany(2)
            afterVox.tx.stop()
            afterVox.scheduler.advance(1)
            assertTrue(afterVox.tx.start(), "tones=$tones: a press 1 ms after a VOX burst's stop")
            assertEquals(TxController.State.PRIMING, afterVox.tx.state, "tones=$tones")
        }
    }

    @Test
    fun `a VOX open transmit cannot take is refused quietly, and its frames are dropped`() {
        val denying: (TxRig) -> Unit = { r ->
            r.tx.canTalk = false
            assertFalse(r.tx.start()) // a press denied: its deny tone plays
            r.tx.canTalk = true
        }
        val cases: List<Triple<String, Int, (TxRig) -> Unit>> =
            listOf(
                Triple("can-talk off", VOX, { r -> r.tx.canTalk = false }),
                Triple("out of the foreground", VOX, { r -> r.tx.foreground = false }),
                Triple(NO_CODEC, VOX, { r -> r.encoderFails = true }),
                Triple(NO_FOCUS, VOX, { r -> r.audio.grantFocus = false }),
                Triple("a deny tone playing", VOX, denying),
                Triple("the idle tag", IDLE_TAG, {}),
                Triple("no number", 0, {}),
                Triple("a press's number", 1, {}),
            )
        for ((case, burst, setUp) in cases) {
            for (timing in listOf(false, true)) { // a release build, then a debug one with its TIMING lines
                val what = "$case, timing $timing"
                Timing.on = timing
                val r = TxRig()
                setUp(r)
                r.scheduler.runUntilIdle()
                val state = r.tx.state
                val reports = r.ptt.size
                val played = r.tones.size
                val enters = r.audio.enters
                Log.lines.clear()
                assertFalse(r.tx.start(INPUT_VOX, burst), what)
                assertEquals(state, r.tx.state, what)
                assertEquals(reports, r.ptt.size, "$what: no DENIED")
                assertEquals(played, r.tones.size, "$what: no tone")
                assertEquals(0, r.keyUps, "$what: no key-up")
                assertEquals(emptyList(), r.captures, "$what: no capture")
                assertEquals(0, r.ensureForegroundCalls, "$what: nobody pressed")
                assertEquals(0, Log.lines.count { "TIMING" !in it }, "$what: no log line")
                val started = if (timing && case == NO_FOCUS) listOf("tx.start b=$burst warm=0") else emptyList()
                assertEquals(started, timings(), "$what: only focus is asked for after the TIMING line")
                val asked = if (case == NO_FOCUS) 1 else 0
                assertEquals(enters + asked, r.audio.enters, "$what: focus is asked for only once all else holds")
                repeat(3) { r.feed(burst = burst) }
                assertTrue(r.delivered.isEmpty() && r.emitted.isEmpty(), "$what: its frames are dropped")
            }
        }
    }

    @Test
    fun `a VOX open that overtook the encoder build its last burst's close queued builds its own, and starts`() {
        assertTrue(tx.start(INPUT_VOX, VOX))
        rig.feedMany(2)
        tx.stop() // the gate's close: its encoder closes, and the next burst's build is queued behind the task
        val built = rig.encoders.size
        assertTrue(tx.start(INPUT_VOX, VOX - 1), "the reopen, posted by the capture thread ahead of that build")
        assertEquals(TxController.State.TALKING, tx.state)
        assertEquals(built + 1, rig.encoders.size, "it built its own")
        val onset = rig.feedMany(2) // the queued build runs ahead of them
        assertEquals(onset, rig.encoders[built].inputs, "the onset goes out on the encoder the open built")
        assertEquals(built + 2, rig.encoders.size, "and the queued build readies the next burst's")
        tx.stop()
        assertEquals(2, rig.terminators)
        rig.assertIdleAndReleased()
    }

    @Test
    fun `presses number their bursts from 1, apart from VOX's numbers`() {
        for (b in VOX downTo -9) {
            assertTrue(tx.start(INPUT_VOX, b))
            tx.stop()
            rig.scheduler.runUntilIdle() // the next burst's encoder
        }
        repeat(3) {
            assertTrue(tx.start())
            tx.stop()
            rig.scheduler.advance(REFRACTORY_COLD_MS)
        }
        assertEquals((VOX downTo -9).toList() + listOf(1, 2, 3), rig.captures.filterNotNull())
    }

    @Test
    fun `only the VOX burst's own frames reach its encoder, and none after its stop`() {
        assertTrue(tx.start(INPUT_VOX, VOX))
        for (other in listOf(VOX - 1, 1, IDLE_TAG)) rig.feed(burst = other)
        assertTrue(rig.delivered.isEmpty(), "another VOX burst's, a press's and idle frames are dropped")
        val own = rig.feedMany(3)
        tx.stop()
        repeat(3) { rig.feed(burst = VOX) }
        assertEquals(own, rig.delivered, "its own frames alone, by identity")
        assertEquals(1, rig.terminators)
        assertTrue(rig.emitted.last().let { it.first.isEmpty() && it.second }, "the terminator comes last")
    }

    @Test
    fun `a VOX burst's packets are its encoder's, in order, after focus and the key-up`() {
        rig.feed(burst = VOX)
        assertEquals(0, rig.audio.enters)
        assertTrue(rig.emitted.isEmpty(), "nothing goes out before focus")
        assertTrue(tx.start(INPUT_VOX, VOX))
        assertEquals(1, rig.audio.enters)
        assertEquals(1, rig.keyUps)
        assertTrue(rig.emitted.isEmpty(), "the key-up comes before the first packet")
        val fed = rig.feedMany(5)
        tx.stop()
        assertEquals(fed, rig.encoders.single { it.calls > 0 }.inputs, "one encoder took the burst's frames, in order")
        val packets = (1..5).map { listOf(it.toByte()) } + listOf(emptyList<Byte>())
        assertEquals(packets, rig.emitted.map { it.first.toList() }, "each frame's packet in turn, then the terminator")
    }

    @Test
    fun `a codec late for its first frame still sends both onset packets before the third frame`() {
        val r =
            TxRig().also {
                it.encodersHoldFirst = true
                it.scheduler.runUntilIdle()
            }
        assertTrue(r.tx.start(INPUT_VOX, VOX))
        r.feed()
        assertEquals(0, r.voiceFrames, "the codec still holds the first frame's packet")
        r.feed()
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), r.emitted.map { it.first.toList() }, "both, in order")
        r.feed()
        assertEquals(3, r.voiceFrames)
    }

    @Test
    fun `a VOX burst holds no SCO of transmit's own, so a selection the platform drops is left to VOX`() {
        val r = TxRig(scoNeeded = true)
        voxLink(r)
        assertTrue(r.tx.start(INPUT_VOX, VOX))
        assertEquals(TxController.State.TALKING, r.tx.state, "no wait for SCO")
        assertEquals(1, r.link.holdersCount(), "transmit took no hold")
        r.feedMany(3)
        val pins = r.sco.pins
        r.link.onCommunicationDevice(null) // the platform drops the selection
        assertEquals(ScoLink.State.SUSPENDED, r.link.state, "VOX's hold refuses the re-pin")
        assertEquals(pins, r.sco.pins, "nothing selects SCO again under the burst")
        assertEquals(TxController.State.TALKING, r.tx.state, "VOX ends its burst, not transmit")
        assertEquals(listOf(PTT_TALKING), r.ptt)
        assertEquals(0, r.terminators)
    }

    @Test
    fun `a VOX open gives back a press's cool-down hold on SCO`() {
        val r = TxRig(scoNeeded = true)
        voxLink(r)
        r.talk()
        r.tx.stop()
        assertEquals(2, r.link.holdersCount(), "transmit keeps SCO for the cool-down")
        r.scheduler.runUntilIdle()
        assertTrue(r.tx.start(INPUT_VOX, VOX))
        assertEquals(1, r.link.holdersCount(), "the open gave transmit's hold back")
        assertEquals(ScoLink.State.CONNECTED, r.link.state, "VOX's own hold keeps the link")
    }

    @Test
    fun `a VOX burst is capped as a press's is, through the dispatcher on the rig's clock`() {
        val reported = mutableListOf<Pair<Int, Long>>()
        rig.onPttAlso = { reported += it to rig.scheduler.now }
        val ptt = PttDispatcher(rig.scheduler, tx::start, tx::stop, tx::warn) { tx.abort(withTone = true) }
        assertTrue(ptt.down(INPUT_VOX, VOX))
        val warnAt = TX_CAP_MS - WARN_LEAD_MS
        while (rig.scheduler.now < warnAt) rig.feed()
        rig.scheduler.advance(TptToneGenerator.durationMs(TptTone.WARNING))
        rig.toneDone()
        while (rig.scheduler.now < TX_CAP_MS) rig.feed()
        assertEquals(listOf(PTT_TALKING to 0L, PTT_TIMEOUT_WARNING to warnAt, PTT_DENIED to TX_CAP_MS), reported)
        assertEquals(listOf(TptTone.WARNING to warnAt, TptTone.DENY to TX_CAP_MS), rig.tones.map { it.tone to it.at })
        assertEquals(1, rig.terminators)
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    private companion object {
        /** VOX's first number, as the capture thread draws it. */
        const val VOX = -2

        /** The open's own build fails: as quiet as any refusal, as the arm's build logged the codec's fault. */
        const val NO_CODEC = "no encoder to be had"

        /** The one refusal after the TIMING line: focus is asked for last. */
        const val NO_FOCUS = "focus refused"
    }
}
