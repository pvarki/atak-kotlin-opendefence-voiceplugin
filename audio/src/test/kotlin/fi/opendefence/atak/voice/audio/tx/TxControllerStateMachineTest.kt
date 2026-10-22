// SPDX-License-Identifier: Apache-2.0
// Derived from TAK-XVoice app/src/test/java/com/atakmap/android/xv/audio/TxControllerStateMachineTest.kt at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
package fi.opendefence.atak.voice.audio.tx

import fi.opendefence.atak.voice.audio.capture.IDLE_TAG
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_DENIED
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_IDLE
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_PERMIT
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TALKING
import fi.opendefence.atak.voice.audio.ipc.IVoiceListener.PTT_TIMEOUT_WARNING
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_KEY
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.INPUT_SCREEN
import fi.opendefence.atak.voice.audio.route.SCO_ACQUIRE_MS
import fi.opendefence.atak.voice.audio.route.SCO_COOLDOWN_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.route.ScoRig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The transmit state machine of plan §11.4, row by row, rewritten without MockK or Robolectric: XV drove a mocked
 * controller through a test-only state setter, and these tests drive the real one through its inputs on fakes and a
 * manual clock (TxRig).
 */
class TxControllerStateMachineTest {
    private val rig = TxRig()
    private val tx = rig.tx

    private fun dispatcher() =
        PttDispatcher(
            scheduler = rig.scheduler,
            start = tx::start,
            stop = tx::stop,
            warn = tx::warn,
            cap = { tx.abort(withTone = true) },
        )

    // ---- Burst tagging and the permit tone ----

    @Test
    fun `idle frames are never encoded, while priming or on the air`() {
        assertTrue(tx.start())
        rig.feed(level = 30_000, burst = IDLE_TAG) // VOX's detector reads, loud
        assertEquals(TxController.State.PRIMING, tx.state, "an idle frame never completes the priming")
        tx.stop()
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        rig.talk()
        val before = rig.delivered.size
        repeat(5) { rig.feed(level = 30_000, burst = IDLE_TAG) }
        assertEquals(before, rig.delivered.size, "nothing VOX's detector reads reaches an encoder")
    }

    @Test
    fun `frames from an older burst are dropped after stop`() {
        rig.talk()
        val oldBurst = rig.capturing!!
        rig.feedMany(5)
        tx.stop()
        val before = rig.delivered.size
        rig.scheduler.advance(REFRACTORY_COLD_MS)

        assertTrue(tx.start())
        val newBurst = rig.capturing!!
        assertTrue(newBurst != oldBurst)
        rig.feed(level = 30_000, burst = oldBurst) // loud, but from the stopped burst
        assertEquals(TxController.State.PRIMING, tx.state, "an old frame never completes the new priming")
        rig.feed(level = 1_000)
        rig.scheduler.advance(150)
        rig.toneDone()
        rig.scheduler.advance(rig.gateMs())
        repeat(10) { rig.feed(burst = oldBurst) }
        assertEquals(before, rig.delivered.size, "no frame of the stopped burst is encoded")
        val fresh = rig.feedMany(4)
        assertTrue(rig.delivered.last() === fresh.last(), "the new burst's frames flow")
    }

    @Test
    fun `no frame captured before the permit tone has been heard to its end is delivered`() {
        assertNoToneInDelivery(rig)
    }

    @Test
    fun `over SCO, no frame captured before the permit tone has been heard to its end is delivered`() {
        val sco = TxRig(scoNeeded = true)
        sco.warmLink()
        assertNoToneInDelivery(sco)
    }

    @Test
    fun `behind a standing playback queue, no frame captured before the permit tone has been heard is delivered`() {
        // Full duplex: a received burst whose track replayed an SCO wait's backlog keeps it queued ahead of the tone.
        assertNoToneInDelivery(rig, queuedMs = 1_500)
        val sco = TxRig(scoNeeded = true)
        sco.warmLink()
        assertNoToneInDelivery(sco, queuedMs = 1_500)
    }

    /**
     * The permit tone's completion comes when the mixer wrote its last sample. The track still holds [queuedMs]
     * ahead of it (TrackSink's 100 ms pre-roll on a fresh track), and the output's pipeline lags after that (100 ms
     * on a built-in speaker, 450 ms over an SCO headset: XV's field figures, its 100 ms post-roll and over SCO its
     * 350 ms guard after that): the tone's tail is heard that much later and reaches the microphone no earlier.
     * Every frame is read at the end of its 20 ms window. No delivered frame's window may start before the tail has
     * been heard.
     */
    private fun assertNoToneInDelivery(
        r: TxRig,
        queuedMs: Long = TxRig.FRESH_TRACK_MS,
    ) {
        val outputLag = if (r.link.state == ScoLink.State.CONNECTED) 450L else 100L
        assertTrue(r.tx.start())
        r.feed(level = 1_000)
        val permit = r.tones.single()
        assertEquals(TptTone.PERMIT, permit.tone)
        r.scheduler.advance(TptToneGenerator.durationMs(TptTone.PERMIT))
        r.toneDone(permit, queuedMs)
        val heardToTheEnd = r.scheduler.now + queuedMs + outputLag
        val frames = r.feedMany(150)
        assertTrue(r.delivered.isNotEmpty(), "frames flow after the tone")
        for (f in r.delivered) {
            val windowStart = r.readAt.getValue(f) - FRAME_MS
            assertTrue(windowStart >= heardToTheEnd, "a frame from ${windowStart}ms carries the tone heard until ${heardToTheEnd}ms")
        }
        assertTrue(r.delivered.first() === frames.first { r.readAt.getValue(it) - FRAME_MS >= heardToTheEnd })
    }

    @Test
    fun `release during the permit tone, then a press after the refractory delivers only after the second tone`() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
        val first = rig.tones.single()
        rig.feedMany(3)
        tx.stop()
        assertTrue(first.cancelled, "the permit tone is cancelled at the release")
        assertEquals(TxController.State.IDLE, tx.state)
        assertTrue(rig.emitted.isEmpty(), "nothing was sent")

        rig.scheduler.advance(REFRACTORY_COLD_MS)
        assertTrue(tx.start())
        rig.toneDone(first) // the first tone's late completion
        assertEquals(TxController.State.PRIMING, tx.state, "an old tone never advances a new press")
        rig.feed(level = 1_000)
        val second = rig.tones.last()
        assertTrue(second !== first && second.tone == TptTone.PERMIT)
        rig.toneDone(first) // late again, while the second tone plays
        assertEquals(TxController.State.PERMIT, tx.state)
        rig.feedMany(20)
        assertTrue(rig.delivered.isEmpty(), "capture delivers nothing before the second tone ends")
        rig.toneDone(second)
        rig.scheduler.advance(rig.gateMs())
        rig.feed()
        assertEquals(1, rig.delivered.size, "frames flow once the second tone ended")
    }

    @Test
    fun `a permit completion that comes after the deny tone was requested never ends the deny tone`() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
        val permit = rig.tones.single()
        rig.scheduler.advance(150)
        // Can-talk drops while the permit tone's completion is already on its way to the audio thread.
        rig.scheduler.execute { tx.canTalk = false }
        rig.scheduler.execute { tx.onToneDone(permit.id, TxRig.FRESH_TRACK_MS, played = true) }
        rig.scheduler.runUntilIdle()
        val deny = rig.tones.last()
        assertEquals(TptTone.DENY, deny.tone)
        assertEquals(TxController.State.DENYING, tx.state, "the deny tone still plays")
        assertTrue(rig.audio.txOn, "focus is kept while the deny tone plays")
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        tx.canTalk = true
        assertFalse(tx.start(), "no press starts a burst under the deny tone")
        rig.toneDone(deny)
        rig.assertIdleAndReleased()
        assertEquals(listOf(TptTone.PERMIT, TptTone.DENY), rig.tones.map { it.tone })
    }

    // ---- Lost tone completions ----

    @Test
    fun `a deny tone whose completion never comes still returns to IDLE`() {
        rig.talk()
        rig.feedMany(5)
        tx.canTalk = false
        rig.scheduler.advance(TxRig.toneLostMs(TptTone.DENY) - 1)
        assertEquals(TxController.State.DENYING, tx.state)
        assertTrue(rig.audio.txOn)
        rig.scheduler.advance(1)
        rig.assertIdleAndReleased()
        tx.canTalk = true
        assertTrue(tx.start(), "PTT works again")
    }

    @Test
    fun `a permit tone whose completion never comes ends the burst with the deny tone`() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
        rig.scheduler.advance(TxRig.toneLostMs(TptTone.PERMIT) - 1)
        assertEquals(TxController.State.PERMIT, tx.state)
        rig.scheduler.advance(1)
        assertEquals(TxController.State.DENYING, tx.state)
        assertEquals(listOf(TptTone.PERMIT, TptTone.DENY), rig.tones.map { it.tone })
        assertTrue(rig.emitted.isEmpty(), "never on the air")
        assertEquals(listOf(PTT_PERMIT, PTT_DENIED), rig.ptt)
    }

    @Test
    fun `a permit tone that reached no playing track ends the burst with the deny tone`() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
        rig.scheduler.advance(TptToneGenerator.durationMs(TptTone.PERMIT))
        rig.toneDone(played = false) // the sink failed: playback focus refused, or SCO down under playback
        assertEquals(TxController.State.DENYING, tx.state)
        assertEquals(listOf(TptTone.PERMIT, TptTone.DENY), rig.tones.map { it.tone })
        assertEquals(listOf(PTT_PERMIT, PTT_DENIED), rig.ptt, "never TALKING")
        rig.feedMany(5)
        assertTrue(rig.emitted.isEmpty(), "never on the air")
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    @Test
    fun `a warning or deny tone that reached no playing track still ends as if heard`() {
        rig.talk()
        tx.warn()
        rig.toneDone(played = false)
        rig.scheduler.advance(rig.gateMs())
        val before = rig.delivered.size
        rig.feedMany(5)
        assertEquals(TxController.State.WARNING, tx.state)
        assertTrue(rig.delivered.size > before, "frames flow again")
        tx.canTalk = false
        rig.toneDone(played = false)
        rig.assertIdleAndReleased()
    }

    @Test
    fun `a warning tone whose completion never comes reopens the gate`() {
        rig.talk()
        tx.warn()
        rig.scheduler.advance(TxRig.toneLostMs(TptTone.WARNING))
        val before = rig.delivered.size
        rig.scheduler.advance(rig.gateMs(queuedMs = 0))
        rig.feedMany(5)
        assertEquals(TxController.State.WARNING, tx.state)
        assertTrue(rig.delivered.size > before, "frames flow again")
    }

    // ---- Refusals and the deny tone ----

    @Test
    fun `the priming timeout counts from the capture's start, however long the start took`() {
        rig.captureStartMs = PRIME_MS // a cold record with the platform's voice effects
        assertTrue(tx.start())
        rig.feed(level = 1_000) // the first frame, a frame period after the record started
        assertEquals(TxController.State.PERMIT, tx.state, "denied as a dead microphone")
    }

    @Test
    fun `a press asks playback for no track, and a burst's end asks once its task is done, in the cool-down`() {
        assertTrue(tx.start())
        rig.scheduler.runUntilIdle()
        assertEquals(emptyList(), rig.prewarms, "nothing at the press")
        tx.stop()
        assertEquals(emptyList(), rig.prewarms, "not within the task that ended the burst")
        rig.scheduler.runUntilIdle()
        assertEquals(listOf(true), rig.prewarms, "once, while the cool-down exitTx started holds focus")
        val sco = TxRig(scoNeeded = true)
        assertTrue(sco.tx.start())
        sco.tx.stop()
        sco.scheduler.runUntilIdle()
        assertEquals(listOf(true), sco.prewarms, "a burst over SCO too: playback decides")
    }

    @Test
    fun `a burst whose focus a loss or a teardown gave back asks for no track, nor does a refused press`() {
        tx.tones = false // so the abort reaches IDLE, and exitTx, at once
        assertTrue(tx.start())
        tx.abort(withTone = true) // a focus loss: AudioController's onSuspend, then its give-back, in one task
        rig.audio.returnToIdle()
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        assertTrue(tx.start())
        tx.abort(withTone = false) // Plant's teardown: transmit, then releaseAudio, in one task
        rig.audio.returnToIdle()
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        rig.audio.grantFocus = false
        assertFalse(tx.start())
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        tx.canTalk = false
        assertFalse(tx.start())
        rig.scheduler.runUntilIdle()
        assertEquals(emptyList(), rig.prewarms)
    }

    @Test
    fun `transmit is denied when can-talk is false`() {
        tx.canTalk = false
        assertFalse(tx.start())
        assertEquals(listOf(PTT_DENIED), rig.ptt)
        assertEquals(listOf(TptTone.DENY), rig.tones.map { it.tone })
        assertEquals(0, rig.audio.enters, "no focus is asked for a refused press")
        assertEquals(0, rig.keyUps)
        assertTrue(rig.captures.isEmpty(), "capture never starts")
        assertEquals(TxController.State.DENYING, tx.state)
        rig.toneDone()
        assertEquals(listOf(PTT_DENIED, PTT_IDLE), rig.ptt)
        rig.assertIdleAndReleased()
    }

    @Test
    fun `a press while not foreground asks for the foreground first, and is denied while it stays refused`() {
        tx.foreground = false
        assertFalse(tx.start())
        assertEquals(1, rig.ensureForegroundCalls)
        assertEquals(listOf(PTT_DENIED), rig.ptt)
        rig.toneDone()

        rig.scheduler.advance(REFRACTORY_COLD_MS)
        rig.onEnsureForeground = { tx.foreground = true }
        assertTrue(tx.start(), "once the service is in the foreground the press transmits")
        assertEquals(2, rig.ensureForegroundCalls)
        assertEquals(TxController.State.PRIMING, tx.state)
    }

    @Test
    fun `a press that got focus keys up at once, ahead of SCO and its first frame`() {
        rig.scoNeeded = true
        assertTrue(tx.start())
        assertEquals(TxController.State.ACQUIRING_SCO, tx.state)
        assertEquals(1, rig.keyUps)
        assertTrue(rig.emitted.isEmpty())
    }

    @Test
    fun `a press whose audio focus is refused is denied`() {
        rig.audio.grantFocus = false
        assertFalse(tx.start())
        assertEquals(listOf(PTT_DENIED), rig.ptt)
        assertEquals(0, rig.keyUps, "no key-up")
        assertTrue(rig.captures.isEmpty())
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    @Test
    fun `setCanTalk(false) mid-TX gives one deny tone that releaseAll cannot cancel`() {
        val ptt = dispatcher()
        ptt.down("screen")
        rig.feed(level = 1_000)
        rig.scheduler.advance(150)
        rig.toneDone()
        rig.scheduler.advance(rig.gateMs())
        rig.feedMany(6)
        assertTrue(rig.voiceFrames > 0)

        tx.canTalk = false
        assertEquals(1, rig.terminators, "the burst that went out is terminated")
        assertEquals(PTT_DENIED, rig.ptt.last())
        assertEquals(null, rig.capturing)
        val deny = rig.tones.last()
        assertEquals(TptTone.DENY, deny.tone)
        ptt.releaseAll() // the plugin's teardown, or the release that follows
        tx.canTalk = false
        tx.foreground = false
        tx.abort(withTone = true)
        assertFalse(deny.cancelled, "nothing cancels the deny tone")
        assertEquals(1, rig.tones.count { it.tone == TptTone.DENY }, "one deny tone")
        assertEquals(1, rig.terminators)
        assertTrue(rig.audio.txOn, "focus is kept while the deny tone plays")
        rig.toneDone(deny)
        rig.assertIdleAndReleased()
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING, PTT_DENIED, PTT_IDLE), rig.ptt)
    }

    @Test
    fun `a press while the deny tone plays is ignored, and later presses get the deny tone`() {
        rig.talk()
        tx.canTalk = false
        assertFalse(tx.start())
        assertEquals(1, rig.tones.count { it.tone == TptTone.DENY })
        rig.toneDone()
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        assertFalse(tx.start())
        assertEquals(2, rig.tones.count { it.tone == TptTone.DENY })
    }

    @Test
    fun `losing the foreground mid-TX ends the burst like can-talk`() {
        rig.talk()
        rig.feedMany(5)
        tx.foreground = false
        assertEquals(1, rig.terminators)
        assertEquals(PTT_DENIED, rig.ptt.last())
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    @Test
    fun `a microphone that delivers nothing gets the deny tone, never the permit tone`() {
        assertTrue(tx.start())
        rig.scheduler.advance(PRIME_MS)
        assertEquals(listOf(TptTone.DENY), rig.tones.map { it.tone })
        assertEquals(listOf(PTT_DENIED), rig.ptt)
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    @Test
    fun `a microphone that delivers only silence gets the permit tone at the priming timeout`() {
        assertTrue(tx.start())
        rig.feed(level = 0)
        assertEquals(TxController.State.PRIMING, tx.state)
        rig.scheduler.advance(PRIME_MS)
        assertEquals(TxController.State.PERMIT, tx.state)
        assertEquals(listOf(TptTone.PERMIT), rig.tones.map { it.tone })
    }

    @Test
    fun `a capture the platform silences while priming gets the deny tone, never the permit tone`() {
        assertTrue(tx.start())
        repeat(2) { rig.feed(level = 0) } // the silenced client's zeros, below the warm count
        tx.onCaptureSilenced(rig.capturing!!, silenced = true)
        assertEquals(TxController.State.DENYING, tx.state)
        assertEquals(listOf(TptTone.DENY), rig.tones.map { it.tone })
        assertEquals(listOf(PTT_DENIED), rig.ptt)
        rig.toneDone()
        rig.assertIdleAndReleased()
        assertTrue(rig.emitted.isEmpty())
    }

    @Test
    fun `a capture the platform silences during the permit tone ends the burst before it goes on the air`() {
        assertTrue(tx.start())
        rig.feed(level = 1_000)
        val permit = rig.tones.single()
        tx.onCaptureSilenced(rig.capturing!!, silenced = true)
        assertTrue(permit.cancelled, "the permit tone is cut")
        assertEquals(TptTone.DENY, rig.tones.last().tone)
        rig.toneDone(permit) // its completion still arrives: it acts on nothing
        assertEquals(TxController.State.DENYING, tx.state)
        rig.toneDone()
        rig.assertIdleAndReleased()
        assertTrue(rig.emitted.isEmpty())
    }

    @Test
    fun `a capture the platform silences mid-burst ends it with the terminator and the deny tone`() {
        rig.talk()
        rig.feedMany(6)
        val burst = rig.capturing!!
        tx.onCaptureSilenced(burst, silenced = false)
        tx.onCaptureSilenced(burst - 1, silenced = true) // an older burst's report
        assertEquals(TxController.State.TALKING, tx.state)
        tx.onCaptureSilenced(burst, silenced = true)
        assertEquals(1, rig.terminators)
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING, PTT_DENIED), rig.ptt)
        tx.onCaptureSilenced(burst, silenced = true) // a repeat under the deny tone
        assertEquals(listOf(TptTone.PERMIT, TptTone.DENY), rig.tones.map { it.tone })
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    // ---- The timeout warning and the cap ----

    @Test
    fun `the warning, then the cap`() {
        val ptt = dispatcher()
        ptt.down("screen")
        rig.feed(level = 1_000)
        rig.scheduler.advance(150)
        rig.toneDone()
        while (rig.scheduler.now < TX_CAP_MS - WARN_LEAD_MS - FRAME_MS) rig.feed()
        assertEquals(PTT_TALKING, rig.ptt.last())
        val beforeWarning = rig.delivered.size
        rig.feed()
        assertEquals(PTT_TIMEOUT_WARNING, rig.ptt.last())
        assertEquals(TptTone.WARNING, rig.tones.last().tone)
        rig.feedMany(5)
        val underTone = rig.delivered.size
        rig.scheduler.advance(TptToneGenerator.durationMs(TptTone.WARNING) - 5 * FRAME_MS)
        rig.toneDone()
        repeat(5) { rig.feed() }
        assertEquals(underTone, rig.delivered.size, "frames under the warning tone and its tail are dropped")
        assertTrue(underTone - beforeWarning <= 1, "only a frame read before the tone may still go out")
        rig.scheduler.advance(rig.gateMs())
        rig.feedMany(5)
        assertTrue(rig.delivered.size > underTone, "frames flow again after the warning")

        while (rig.scheduler.now < TX_CAP_MS - FRAME_MS) rig.feed()
        rig.feed()
        assertEquals(PTT_DENIED, rig.ptt.last(), "the cap ends the burst with the deny tone")
        assertEquals(TptTone.DENY, rig.tones.last().tone)
        assertEquals(1, rig.terminators)
        rig.toneDone()
        rig.assertIdleAndReleased()
    }

    @Test
    fun `held past the cap, repeating down of the same id gives no second permit tone until up`() {
        val ptt = dispatcher()
        ptt.down("gatt")
        rig.feed(level = 1_000)
        rig.scheduler.advance(150)
        rig.toneDone()
        rig.scheduler.advance(TX_CAP_MS)
        rig.toneDone() // the deny tone ends
        assertEquals(TxController.State.IDLE, tx.state)
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        repeat(3) { ptt.down("gatt") }
        assertEquals(1, rig.tones.count { it.tone == TptTone.PERMIT }, "no second permit tone while held")
        assertEquals(TxController.State.IDLE, tx.state)
        ptt.up("gatt")
        ptt.down("gatt")
        rig.feed(level = 1_000)
        assertEquals(2, rig.tones.count { it.tone == TptTone.PERMIT }, "a fresh press after the up transmits")
    }

    @Test
    fun `the OR-gate keeps one burst across inputs`() {
        val ptt = dispatcher()
        ptt.down("screen")
        rig.feed(level = 1_000)
        ptt.down("key")
        ptt.up("screen")
        assertEquals(TxController.State.PERMIT, tx.state, "releasing one input keeps the burst")
        assertEquals(1, rig.tones.size)
        ptt.up("key")
        assertEquals(TxController.State.IDLE, tx.state)
    }

    // ---- Every path to IDLE ----

    @Test
    fun `every path to IDLE leaves the fake AudioController idle`() {
        val paths: List<Pair<String, (TxRig) -> Unit>> =
            listOf(
                "release in PRIMING" to { r ->
                    r.tx.start()
                    r.tx.stop()
                },
                "release in PERMIT" to { r ->
                    r.tx.start()
                    r.feed(level = 1_000)
                    r.tx.stop()
                },
                "release in TALKING" to { r ->
                    r.talk()
                    r.feedMany(6)
                    r.tx.stop()
                },
                "release in WARNING" to { r ->
                    r.talk()
                    r.tx.warn()
                    r.tx.stop()
                },
                "the cap" to { r ->
                    r.talk()
                    r.tx.warn()
                    r.tx.abort(withTone = true)
                    r.toneDone()
                },
                "can-talk lost" to { r ->
                    r.talk()
                    r.tx.canTalk = false
                    r.toneDone()
                },
                "a dead microphone" to { r ->
                    r.tx.start()
                    r.scheduler.advance(PRIME_MS)
                    r.toneDone()
                },
                "a refused press" to { r ->
                    r.tx.canTalk = false
                    r.tx.start()
                    r.toneDone()
                },
                "unbind in TALKING" to { r ->
                    r.talk()
                    r.tx.abort(withTone = false)
                },
                "unbind in PERMIT" to { r ->
                    r.tx.start()
                    r.feed(level = 1_000)
                    r.tx.abort(withTone = false)
                },
                "unbind while the deny tone plays" to { r ->
                    r.talk()
                    r.tx.canTalk = false
                    r.tx.abort(withTone = false)
                },
                "no encoder" to { r ->
                    r.encoderFails = true
                    r.tx.start()
                    r.feed(level = 1_000)
                    r.toneDone()
                    r.toneDone()
                },
                "a lost deny completion" to { r ->
                    r.talk()
                    r.tx.canTalk = false
                    r.scheduler.advance(TxRig.toneLostMs(TptTone.DENY))
                },
                "a lost deny completion after refused focus" to { r ->
                    r.audio.grantFocus = false
                    r.tx.start()
                    r.scheduler.advance(TxRig.toneLostMs(TptTone.DENY))
                },
            )
        for ((name, path) in paths) {
            val r = TxRig()
            path(r)
            try {
                r.assertIdleAndReleased()
            } catch (e: AssertionError) {
                throw AssertionError("$name: ${e.message}", e)
            }
        }
    }

    @Test
    fun `every SCO path to IDLE leaves focus, capture and SCO released`() {
        val paths: List<Pair<String, (TxRig) -> Unit>> =
            listOf(
                "release in ACQUIRING_SCO" to { r ->
                    r.tx.start()
                    r.tx.stop()
                },
                "SCO never comes up" to { r ->
                    r.tx.start()
                    r.scheduler.advance(SCO_ACQUIRE_MS)
                    r.tx.stop()
                    r.toneDone()
                },
                "SCO suspended in ACQUIRING_SCO" to { r ->
                    r.tx.start()
                    r.link.handleSystemSuspend()
                    r.toneDone()
                },
                "a lost deny completion" to { r ->
                    r.tx.start()
                    r.sco.comeUp()
                    r.feed(level = 1_000)
                    r.scheduler.advance(COLD_SCO_HOLD_MS + 150)
                    r.toneDone()
                    r.tx.canTalk = false
                    r.scheduler.advance(TxRig.toneLostMs(TptTone.DENY))
                },
                "SCO suspended in TALKING" to { r ->
                    r.tx.start()
                    r.sco.comeUp()
                    r.feed(level = 1_000)
                    r.scheduler.advance(COLD_SCO_HOLD_MS + 150)
                    r.toneDone()
                    r.link.handleSystemSuspend()
                    r.toneDone()
                },
                "unbind in ACQUIRING_SCO" to { r ->
                    r.tx.start()
                    r.tx.abort(withTone = false)
                },
                "a cold refused press" to { r ->
                    r.tx.canTalk = false
                    r.tx.start()
                    r.sco.comeUp()
                    r.toneDone()
                },
            )
        for ((name, path) in paths) {
            val r = TxRig(scoNeeded = true)
            path(r)
            try {
                r.assertIdleAndReleased()
            } catch (e: AssertionError) {
                throw AssertionError("$name: ${e.message}", e)
            }
        }
    }

    // ---- SCO ----

    @Test
    fun `a cold SCO press waits in ACQUIRING_SCO and primes once SCO is up`() {
        val r = TxRig(scoNeeded = true)
        assertTrue(r.tx.start())
        assertEquals(TxController.State.ACQUIRING_SCO, r.tx.state)
        assertTrue(r.audio.txOn, "focus comes at the press")
        assertTrue(r.captures.isEmpty(), "no capture before SCO is up")
        r.feed(level = 1_000)
        assertTrue(r.tones.isEmpty(), "frames before priming are ignored")
        r.sco.comeUp()
        assertEquals(TxController.State.PRIMING, r.tx.state)
        assertEquals(1, r.captures.size)
    }

    @Test
    fun `SCO that never comes up denies the press after SCO_ACQUIRE_MS, and capture never starts`() {
        val r = TxRig(scoNeeded = true)
        r.tx.start()
        r.scheduler.advance(SCO_ACQUIRE_MS - 1)
        assertEquals(TxController.State.ACQUIRING_SCO, r.tx.state)
        r.scheduler.advance(1)
        assertEquals(TxController.State.DENYING, r.tx.state)
        assertEquals(listOf(TptTone.DENY), r.tones.map { it.tone })
        assertEquals(listOf(PTT_DENIED), r.ptt)
        assertTrue(r.captures.isEmpty(), "the headset's SCO input carries nothing without the link")
        assertEquals(0, r.link.holdersCount())
    }

    @Test
    fun `an SCO selection that fails at once denies the press`() {
        val r = TxRig(scoNeeded = true)
        r.sco.pinWorks = false
        assertFalse(r.tx.start())
        assertEquals(TxController.State.DENYING, r.tx.state)
        assertEquals(listOf(TptTone.DENY), r.tones.map { it.tone })
        assertTrue(r.captures.isEmpty())
        assertEquals(0, r.link.holdersCount(), "a failed link is not held")
        r.toneDone()
        r.assertIdleAndReleased()
    }

    @Test
    fun `SCO suspended while it comes up denies the press`() {
        val r = TxRig(scoNeeded = true)
        assertTrue(r.tx.start())
        r.link.handleSystemSuspend()
        assertEquals(TxController.State.DENYING, r.tx.state)
        assertEquals(listOf(TptTone.DENY), r.tones.map { it.tone })
        assertTrue(r.captures.isEmpty())
    }

    @Test
    fun `a link that reads CONNECTED but is re-selected at the press gets the cold gates and the hold`() {
        val r = TxRig(scoNeeded = true)
        r.warmLink()
        r.sco.routed = false // the platform dropped the selection; its report is still on the way
        assertTrue(r.tx.start())
        assertEquals(TxController.State.ACQUIRING_SCO, r.tx.state, "the acquire re-selects: a fresh bring-up")
        r.scheduler.advance(1_200)
        r.sco.comeUp()
        assertEquals(TxController.State.PRIMING, r.tx.state)
        repeat(3) { r.feed(level = 40) } // warm-up hiss
        assertEquals(TxController.State.PRIMING, r.tx.state, "hiss below the cold floor")
        r.feed(level = 1_000)
        assertEquals(TxController.State.PERMIT, r.tx.state)
        assertTrue(r.tones.isEmpty(), "the cold hold comes first")
        r.scheduler.advance(COLD_SCO_HOLD_MS)
        assertEquals(listOf(TptTone.PERMIT), r.tones.map { it.tone })
    }

    @Test
    fun `a cold burst whose link is re-selected while it primes still waits COLD_SCO_HOLD_MS for the permit tone`() {
        val r = TxRig(scoNeeded = true)
        assertTrue(r.tx.start())
        r.sco.comeUp()
        assertEquals(TxController.State.PRIMING, r.tx.state)
        r.sco.routed = false
        r.link.onCommunicationDevice(null) // the platform dropped the selection: CONNECTING again
        assertEquals(ScoLink.State.CONNECTING, r.link.state)
        r.feed(level = 1_000)
        assertEquals(TxController.State.PERMIT, r.tx.state)
        assertTrue(r.tones.isEmpty(), "the cold hold comes first, routed or not")
        r.sco.comeUp()
        r.scheduler.advance(COLD_SCO_HOLD_MS - ScoRig.READINESS_MS - 1)
        assertTrue(r.tones.isEmpty())
        r.scheduler.advance(1)
        assertEquals(listOf(TptTone.PERMIT), r.tones.map { it.tone })
    }

    @Test
    fun `a repeated CONNECTED or a re-selection under a burst changes nothing`() {
        val r = TxRig(scoNeeded = true)
        r.warmLink()
        r.talk()
        r.feedMany(5)
        r.sco.routed = false
        r.link.onCommunicationDevice(null) // the platform dropped the idle selection: CONNECTING again
        assertEquals(ScoLink.State.CONNECTING, r.link.state)
        r.sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, r.link.state)
        assertEquals(TxController.State.TALKING, r.tx.state)
        r.feedMany(5)
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING), r.ptt)
        assertEquals(0, r.terminators)
    }

    @Test
    fun `an SCO burst whose link is re-selected when the permit tone completes still waits the SCO tail`() {
        val r = TxRig(scoNeeded = true)
        r.warmLink()
        assertTrue(r.tx.start())
        r.feed(level = 1_000)
        val permit = r.tones.single()
        r.scheduler.advance(TptToneGenerator.durationMs(TptTone.PERMIT))
        assertNoScoToneInDeliveryAcrossReselection(r, permit)
        assertEquals(TxController.State.TALKING, r.tx.state)
    }

    @Test
    fun `an SCO burst whose link is re-selected when the warning tone completes still waits the SCO tail`() {
        val r = TxRig(scoNeeded = true)
        r.warmLink()
        r.talk()
        r.feedMany(5)
        r.tx.warn()
        val warning = r.tones.last()
        assertEquals(TptTone.WARNING, warning.tone)
        r.scheduler.advance(TptToneGenerator.durationMs(TptTone.WARNING))
        assertNoScoToneInDeliveryAcrossReselection(r, warning)
        assertEquals(TxController.State.WARNING, r.tx.state)
    }

    /**
     * The platform drops the SCO selection just before [tone] completes, so the link reads CONNECTING then; the
     * track over SCO stays and the tone's tail is still in the headset. No frame from inside the SCO tail after the
     * completion is delivered, and frames flow once the link is routed again.
     */
    private fun assertNoScoToneInDeliveryAcrossReselection(
        r: TxRig,
        tone: ToneCall,
    ) {
        r.sco.routed = false
        r.link.onCommunicationDevice(null)
        assertEquals(ScoLink.State.CONNECTING, r.link.state)
        val before = r.delivered.size
        r.toneDone(tone)
        val heardToTheEnd = r.scheduler.now + TxRig.FRESH_TRACK_MS + TONE_TAIL_SCO_MS
        r.sco.routed = true // the re-selection completes
        r.feedMany(40)
        assertEquals(ScoLink.State.CONNECTED, r.link.state)
        // Frames held back from before the tone was requested may still go out.
        val fresh = r.delivered.drop(before).filter { r.readAt.getValue(it) > tone.at }
        assertTrue(fresh.isNotEmpty(), "frames flow after the tone")
        for (f in fresh) {
            val windowStart = r.readAt.getValue(f) - FRAME_MS
            assertTrue(windowStart >= heardToTheEnd, "a frame from ${windowStart}ms carries the tone heard until ${heardToTheEnd}ms")
        }
    }

    @Test
    fun `SCO lost under a burst ends it with the terminator and the deny tone`() {
        val r = TxRig(scoNeeded = true)
        r.warmLink()
        r.talk()
        r.feedMany(6)
        r.link.handleSystemSuspend()
        assertEquals(1, r.terminators)
        assertEquals(PTT_DENIED, r.ptt.last())
        assertEquals(TptTone.DENY, r.tones.last().tone, "played at once, with no wait for SCO")
        assertEquals(1, r.link.holdersCount(), "transmit gave its hold back; playback still holds")
    }

    @Test
    fun `a refused press on a cold SCO route plays the deny tone once SCO is up`() {
        val r = TxRig(scoNeeded = true)
        r.tx.canTalk = false
        assertFalse(r.tx.start())
        assertEquals(listOf(PTT_DENIED), r.ptt)
        assertTrue(r.tones.isEmpty(), "the headset could not hear it yet")
        r.sco.comeUp()
        assertEquals(listOf(TptTone.DENY), r.tones.map { it.tone })
    }

    @Test
    fun `a refused press whose SCO never comes up still plays the deny tone`() {
        val r = TxRig(scoNeeded = true)
        r.tx.canTalk = false
        r.tx.start()
        r.scheduler.advance(SCO_ACQUIRE_MS)
        assertEquals(listOf(TptTone.DENY), r.tones.map { it.tone })
    }

    @Test
    fun `SCO stays for the cool-down after a burst, and a press within it finds it warm`() {
        val r = TxRig(scoNeeded = true)
        r.tx.start()
        r.sco.comeUp()
        r.tx.stop()
        assertEquals(1, r.link.holdersCount())
        r.scheduler.advance(SCO_COOLDOWN_MS - 1)
        assertTrue(r.tx.start())
        assertEquals(TxController.State.PRIMING, r.tx.state, "warm: no wait for SCO")
        r.tx.stop()
        r.scheduler.advance(2)
        assertEquals(1, r.link.holdersCount(), "the press moved the release to a cool-down after its own stop")
        r.scheduler.advance(SCO_COOLDOWN_MS - 3)
        assertEquals(1, r.link.holdersCount())
        r.scheduler.advance(1)
        assertEquals(0, r.link.holdersCount())
        assertEquals(ScoLink.State.DISCONNECTED, r.link.state)
    }

    @Test
    fun `a press that does not use SCO gives back the cool-down's hold, and SCO loss leaves its burst alone`() {
        val r = TxRig(scoNeeded = true)
        r.warmLink()
        r.talk()
        r.tx.stop()
        assertEquals(2, r.link.holdersCount(), "transmit keeps SCO for the cool-down")
        r.scheduler.advance(REFRACTORY_COLD_MS)
        r.scoNeeded = false // the route left the HFP-only headset
        r.talk()
        assertEquals(1, r.link.holdersCount(), "the press gave transmit's hold back")
        r.feedMany(5)
        r.link.handleSystemSuspend()
        r.link.onScoDeviceRemoved()
        assertEquals(ScoLink.State.DISCONNECTED, r.link.state)
        r.feedMany(5)
        assertEquals(TxController.State.TALKING, r.tx.state)
        assertEquals(1, r.terminators, "only the first burst's release")
        assertEquals(listOf(TptTone.PERMIT, TptTone.PERMIT), r.tones.map { it.tone })
        assertEquals(PTT_TALKING, r.ptt.last())
        r.tx.stop()
        r.assertIdleAndReleased()
    }

    @Test
    fun `unbind releases SCO at once`() {
        val r = TxRig(scoNeeded = true)
        r.tx.start()
        r.sco.comeUp()
        r.tx.stop()
        r.tx.abort(withTone = false)
        assertEquals(0, r.link.holdersCount())
        assertEquals(listOf(PTT_IDLE), r.ptt, "an abort while idle reports nothing new")
    }

    // ---- Refractory ----

    @Test
    fun `a press within REFRACTORY_WARM_MS of the last stop is ignored`() {
        val r = TxRig(scoNeeded = true) // a route that needs SCO, with the link up: only the warm refractory applies
        r.warmLink()
        r.tx.start()
        r.tx.stop()
        r.scheduler.advance(REFRACTORY_WARM_MS - 1)
        assertEquals(ScoLink.State.CONNECTED, r.link.state)
        assertFalse(r.tx.start())
        r.scheduler.advance(1)
        assertTrue(r.tx.start(), "a warm press after REFRACTORY_WARM_MS is taken")
    }

    @Test
    fun `a press within REFRACTORY_COLD_MS of the last stop is ignored only when it needs SCO that is down`() {
        tx.start()
        tx.stop()
        rig.scheduler.advance(REFRACTORY_WARM_MS - 1)
        assertFalse(tx.start(), "every route keeps REFRACTORY_WARM_MS")
        rig.scheduler.advance(100 - (REFRACTORY_WARM_MS - 1)) // 100 ms after the stop
        assertTrue(tx.start(), "100 ms after the stop, a route without SCO starts a burst")

        val sco = TxRig(scoNeeded = true)
        sco.tx.start()
        sco.tx.stop() // SCO never came up
        sco.scheduler.advance(100)
        assertFalse(sco.tx.start(), "a cold SCO route does not")
        assertEquals(TxController.State.IDLE, sco.tx.state)
        sco.scheduler.advance(REFRACTORY_COLD_MS - 100 - 1)
        assertFalse(sco.tx.start())
        sco.scheduler.advance(1)
        assertTrue(sco.tx.start())

        val failed = TxRig(scoNeeded = true).also { it.tx.tones = false }
        failed.tx.start()
        failed.scheduler.advance(SCO_ACQUIRE_MS) // never up: denied, and the link let go at once
        failed.scheduler.advance(100)
        assertFalse(failed.tx.start(), "nor after a press whose SCO failed")
    }

    // ---- Frames per state (XV's onPcmFrame cases) ----

    @Test
    fun `frames in IDLE, ACQUIRING_SCO and PERMIT are dropped, never encoded`() {
        rig.feed(level = 30_000, burst = 0)
        val r = TxRig(scoNeeded = true)
        r.tx.start()
        r.feed(level = 30_000, burst = 1)
        assertEquals(TxController.State.ACQUIRING_SCO, r.tx.state)
        assertTrue(r.encoders.all { it.calls == 0 })

        assertTrue(tx.start())
        rig.feed(level = 1_000)
        rig.feedMany(10)
        assertEquals(TxController.State.PERMIT, tx.state)
        assertTrue(rig.encoders.all { it.calls == 0 }, "no encoder is used before TALKING")
        assertTrue(rig.emitted.isEmpty())
    }

    @Test
    fun `a speech-level frame completes priming`() {
        tx.start()
        rig.feed(level = PRIME_RMS_FLOOR)
        assertEquals(TxController.State.PERMIT, tx.state, "exactly the floor completes it")
        assertEquals(listOf(PTT_PERMIT), rig.ptt)
    }

    @Test
    fun `silent frames complete priming after PRIME_ALIVE_MS, a single one does not`() {
        tx.start()
        rig.feed(level = 0)
        assertEquals(TxController.State.PRIMING, tx.state)
        repeat(PRIME_ALIVE_FRAMES - 2) { rig.feed(level = 0) }
        assertEquals(TxController.State.PRIMING, tx.state)
        rig.feed(level = 0)
        assertEquals(TxController.State.PERMIT, tx.state)
    }

    @Test
    fun `a burst the screen or the key began sends each frame as it is captured, and the release drops none`() {
        for (input in listOf(INPUT_SCREEN, INPUT_KEY)) {
            val r = TxRig()
            r.talk(input)
            repeat(5) {
                val f = r.feed()
                assertEquals(it + 1, r.voiceFrames, "$input: a frame goes out as it is captured")
                assertTrue(r.delivered.last() === f, input)
            }
            r.tx.stop()
            assertEquals(5, r.voiceFrames, "$input: nothing was held back")
            assertEquals(1, r.terminators)
        }
    }

    @Test
    fun `a burst the BLE button began holds back TAIL_MS, and the release drops it before the terminator`() {
        rig.talk(INPUT_GATT)
        val frames = rig.feedMany(3)
        assertTrue(rig.emitted.isEmpty(), "TAIL_MS (three frames) is held back")
        rig.feed()
        assertEquals(1, rig.voiceFrames)
        assertTrue(rig.delivered.single() === frames.first())
        rig.feedMany(2)
        tx.stop()
        assertEquals(3, rig.voiceFrames, "the three newest frames, the release click among them, are dropped")
        assertEquals(1, rig.terminators)
        assertTrue(
            rig.emitted
                .last()
                .first
                .isEmpty() && rig.emitted.last().second,
            "deliver(empty, last = true)",
        )
        assertEquals(listOf(PTT_PERMIT, PTT_TALKING, PTT_IDLE), rig.ptt)
    }

    @Test
    fun `the release tail is the burst's own, so a screen burst after a BLE burst holds nothing back`() {
        rig.talk(INPUT_GATT)
        rig.feedMany(4)
        tx.stop()
        rig.scheduler.advance(REFRACTORY_COLD_MS)
        rig.talk(INPUT_SCREEN)
        val f = rig.feed()
        assertTrue(rig.delivered.last() === f, "the screen burst's frame goes out as it is captured")
    }

    @Test
    fun `presses and releases at the wrong time are ignored`() {
        assertTrue(rig.ptt.isEmpty())
        tx.stop()
        tx.warn()
        tx.abort(withTone = true)
        tx.onToneDone(0, 0, played = true)
        assertTrue(rig.ptt.isEmpty())
        assertTrue(tx.start())
        assertFalse(tx.start(), "a second start while a burst runs")
        assertEquals(1, rig.captures.size)
    }
}
