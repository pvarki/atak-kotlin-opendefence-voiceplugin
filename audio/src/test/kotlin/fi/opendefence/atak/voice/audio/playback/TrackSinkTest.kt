// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioDeviceInfo
import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.PREPARE_GAP_MS
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The playback track's focus, SCO and idle lifecycle against a recording fake of the hardware, the mix and the
 * writer. Like the audio thread, the fake answers each focus request with a task posted back to the playback thread
 * (the manual clock). [queued] stands for what the mix holds; the writer's reports are called as root B posts them.
 */
class TrackSinkTest {
    private val clock = ManualScheduler()
    private val events = mutableListOf<String>()
    private val opened = mutableListOf<String>() // each open's "overSco pad"
    private var hfpOnly = false
    private var scoFails = false
    private var opens = true
    private var grant = true
    private var queued = 0
    private var tracks = 0
    private var routed: Int? = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private var joined = true
    private var fastTrack = false

    private val sink: TrackSink =
        TrackSink(
            schedule = clock.delayed(),
            focus = { on ->
                events += if (on) "focus" else "unfocus"
                val granted = grant
                if (on) clock.execute { sink.onFocus(granted) }
            },
            drop = { events += "drop" },
            needsSco = { hfpOnly },
            sco = { on ->
                events += if (on) "sco" else "unsco"
                if (on && scoFails) clock.execute { sink.onScoDown() }
            },
            prepare = { events += "prepare" },
            open = { overSco, pad ->
                events += "open"
                opened += "$overSco $pad"
                if (opens) ++tracks else 0
            },
            close = { events += "close" },
            queued = { queued },
            discard = {
                events += "discard"
                queued = 0
            },
            routedType = { routed },
            fast = { fastTrack },
            retarget = { events += "retarget" },
            joined = { joined },
            reply = { events += "reply" },
        )

    private fun warnings() = Log.lines.count { it.startsWith("W/") }

    /** New audio in the mix: [samples] more of it. */
    private fun audio(samples: Int = FRAME_SAMPLES) {
        queued += samples
        sink.demand()
    }

    /** The writer played everything and wrote [TRACK_IDLE_MS] of silence. */
    private fun idle() {
        queued = 0
        sink.onIdle(tracks)
    }

    /** A burst over SCO that played and went quiet: the track closed, focus and SCO held. */
    private fun warmSco() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoUp()
        idle()
        assertEquals(TrackSink.State.SCO_HOT, sink.state)
    }

    /** A burst without SCO that played and went quiet: focus given back, the track playing silence. */
    private fun warm() {
        audio()
        clock.runUntilIdle()
        idle()
        assertEquals(TrackSink.State.WARM, sink.state)
        events.clear()
    }

    @Test
    fun `a key-up readies a sink at rest once, and leaves SCO to the audio`() {
        sink.keyUp()
        sink.keyUp()
        assertEquals(listOf("focus", "prepare"), events)
        clock.runUntilIdle()
        assertEquals(listOf("focus", "prepare", "open"), events, "the track plays before any audio")
        audio()
        assertEquals(3, events.size, "the audio plays on it")
        sink.teardown()
        events.clear()
        hfpOnly = true
        sink.keyUp()
        assertEquals(emptyList(), events)
    }

    @Test
    fun `a capture reopens a key-up's track no audio reached yet in its session, never one that plays`() {
        sink.keyUp()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        joined = false // a press started a capture in another session
        events.clear()
        sink.onCapture()
        assertEquals(listOf("open"), events, "reopened in the capture's session")
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        audio()
        events.clear()
        sink.onCapture()
        assertEquals(emptyList(), events, "a track that plays keeps its audio")
        sink.teardown()
        sink.keyUp()
        clock.runUntilIdle()
        opens = false
        events.clear()
        sink.onCapture()
        assertEquals(listOf("open", "drop"), events, "a failed reopen (open released the old track) gives focus back at once")
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `a route that needs SCO by the focus answer ends a key-up's run, never asking for SCO`() {
        sink.keyUp()
        hfpOnly = true // the headset's HFP came up meanwhile
        clock.runUntilIdle()
        assertEquals(listOf("focus", "prepare", "close", "drop"), events)
        assertEquals(TrackSink.State.IDLE, sink.state)
        events.clear()
        audio()
        assertEquals(listOf("focus"), events, "the audio asks for SCO itself")
    }

    @Test
    fun `a key-up's run that failed stays failed while key-ups come, and its first audio begins afresh`() {
        grant = false // a call holds focus
        sink.keyUp()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.FAILED, sink.state)
        repeat(3) {
            clock.advance(PREPARE_GAP_MS + 200L) // the key-ups prepare passes on, a network hold late
            sink.keyUp()
        }
        assertEquals(TrackSink.State.FAILED, sink.state, "the train keeps it failed")
        assertEquals(1, events.count { it == "focus" }, "one attempt for the whole train")
        grant = true
        audio()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state, "the burst plays: it never failed")
        assertEquals(2, events.count { it == "focus" })
    }

    @Test
    fun `a key-up's failure ends after the train, and a key-up then begins anew`() {
        grant = false
        sink.keyUp()
        clock.runUntilIdle()
        clock.advance(TRACK_IDLE_MS + PREPARE_GAP_MS)
        assertEquals(TrackSink.State.IDLE, sink.state)
        grant = true
        sink.keyUp()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
    }

    @Test
    fun `a failed reopen at the first audio starts it afresh, so a permit tone is never stranded`() {
        sink.keyUp()
        clock.runUntilIdle()
        joined = false
        opens = false
        events.clear()
        audio() // the permit tone
        assertEquals(listOf("open", "unfocus", "focus", "prepare"), events)
        assertEquals(TrackSink.State.AWAITING_FOCUS, sink.state)
    }

    @Test
    fun `a key-up's failure that ended leaves no mark on the next run`() {
        grant = false
        sink.keyUp()
        clock.runUntilIdle()
        clock.advance(TRACK_IDLE_MS + PREPARE_GAP_MS) // the failure ended
        grant = true
        sink.prewarm() // a transmit burst's end opens a warm track
        sink.onFocusLost() // a call takes focus: an ordinary failure
        events.clear()
        audio()
        assertEquals(listOf("discard"), events, "the burst goes, as in any failure")
    }

    @Test
    fun `a key-up's run no audio reaches ends after the train and gives focus back at once`() {
        sink.keyUp()
        clock.runUntilIdle()
        idle() // the writer's silence: a run nobody spoke in keeps no warm window
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        repeat(3) {
            clock.advance(PREPARE_GAP_MS.toLong()) // the key-ups prepare passes on
            sink.keyUp()
        }
        clock.advance(TRACK_IDLE_MS + PREPARE_GAP_MS - 1)
        assertEquals(TrackSink.State.ACTIVE, sink.state, "the train keeps it")
        clock.advance(1)
        assertEquals(listOf("focus", "prepare", "open", "close", "drop"), events)
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `audio that reaches a key-up's run makes it an ordinary burst, warm at its end`() {
        sink.keyUp()
        clock.runUntilIdle()
        audio()
        clock.advance(TRACK_IDLE_MS + PREPARE_GAP_MS)
        assertEquals(TrackSink.State.ACTIVE, sink.state, "the burst plays on")
        idle()
        assertEquals(TrackSink.State.WARM, sink.state)
        assertEquals(listOf("focus", "prepare", "open", "unfocus"), events, "the warm window, as after any burst")
    }

    @Test
    fun `a transmit that ends under a key-up's run makes its track the warm track`() {
        sink.keyUp()
        clock.runUntilIdle()
        events.clear()
        sink.prewarm() // this phone's own press ended
        assertEquals(TrackSink.State.WARM, sink.state)
        assertEquals(listOf("unfocus"), events, "the press's cool-down, not a drop")
        clock.advance(TRACK_IDLE_MS + PREPARE_GAP_MS)
        assertEquals(listOf("unfocus"), events, "the run's own end is off")
        audio()
        assertEquals(TrackSink.State.ACTIVE, sink.state, "a reply plays on it at once")
    }

    @Test
    fun `the first audio of a key-up's run rebuilds it over SCO once the route needs it`() {
        sink.keyUp()
        clock.runUntilIdle()
        hfpOnly = true // the headset's HFP came up during the train
        events.clear()
        audio()
        clock.runUntilIdle()
        assertEquals(listOf("close", "unfocus", "focus", "sco"), events)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
    }

    @Test
    fun `a route change ends a key-up's run, giving focus back at once`() {
        sink.keyUp()
        clock.runUntilIdle()
        events.clear()
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // the fast track's route, under a call track
        assertEquals(listOf("close", "drop"), events, "the audio begins on the new route, as a cold burst")
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `audio after a key-up's run ended begins afresh, as a cold burst`() {
        sink.keyUp()
        clock.runUntilIdle()
        clock.advance(TRACK_IDLE_MS + PREPARE_GAP_MS) // a stall held the audio past the run's end
        events.clear()
        audio()
        assertEquals(listOf("focus", "prepare"), events)
        assertEquals(TrackSink.State.AWAITING_FOCUS, sink.state)
    }

    @Test
    fun `the first audio reopens a key-up's track in a capture's session that began under it`() {
        sink.keyUp()
        clock.runUntilIdle()
        joined = false // a press started a capture; its permit tone, or the talker's first audio, comes first
        events.clear()
        audio()
        assertEquals(listOf("open"), events, "reopened in the capture's session")
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        events.clear()
        sink.onCapture() // TALKING
        audio()
        assertEquals(emptyList(), events, "a track that plays keeps its audio")
    }

    @Test
    fun `a burst without Bluetooth gets focus and a track without a pad, the idle gives focus back and the give-back the track`() {
        audio()
        audio()
        assertEquals(listOf("focus", "prepare"), events, "the track is built while focus is asked for")
        assertEquals(TrackSink.State.AWAITING_FOCUS, sink.state)
        assertFalse(sink.playing, "nothing plays before focus is granted")
        clock.runUntilIdle()
        assertEquals(listOf("focus", "prepare", "open"), events)
        assertEquals(listOf("false 0"), opened, "no pre-roll without SCO; the router places the track")
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        clock.advance(TRACK_IDLE_MS * 10)
        assertEquals(TrackSink.State.ACTIVE, sink.state, "only the writer's report ends it")
        idle()
        assertEquals(listOf("focus", "prepare", "open", "unfocus"), events, "the track plays on")
        assertEquals(TrackSink.State.WARM, sink.state)
        assertTrue(sink.playing)
        sink.onIdle(tracks) // the writer's next silence changes nothing
        sink.onFocusReturned() // the controller's cool-down ended
        assertEquals(listOf("focus", "prepare", "open", "unfocus", "close"), events)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertFalse(sink.playing)
        sink.onFocusReturned() // nothing left to close
        assertEquals(5, events.size)
        assertEquals(0, clock.queued)
    }

    @Test
    fun `a burst in the warm window plays at once on the same track, on the route as it is now, and waits for no answer`() {
        warm()
        audio()
        assertEquals(TrackSink.State.ACTIVE, sink.state, "no wait for the answer")
        assertEquals(listOf("retarget", "focus"), events, "no new track, on the router's choice as a new one would be")
        clock.runUntilIdle() // the grant changes nothing
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        idle()
        assertEquals(TrackSink.State.WARM, sink.state)
        assertEquals(listOf("retarget", "focus", "unfocus"), events)
        assertEquals(1, opened.size)
    }

    @Test
    fun `a window burst after the route came to need SCO starts over SCO`() {
        warm()
        hfpOnly = true // an HFP-only headset came during a press, while transmit held the route change back
        audio()
        clock.runUntilIdle()
        assertEquals(listOf("close", "focus", "sco"), events)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
    }

    @Test
    fun `a played-out burst asks for the mode once it is heard, unless more audio came`() {
        audio()
        clock.runUntilIdle()
        events.clear()
        queued = 0
        sink.onEnded(tracks)
        clock.advance(REPLY_AFTER_MS - 1)
        assertEquals(emptyList(), events)
        clock.advance(1)
        assertEquals(listOf("reply"), events)
        sink.onEnded(tracks)
        queued = FRAME_SAMPLES // the next burst came
        clock.advance(REPLY_AFTER_MS)
        assertEquals(listOf("reply"), events, "not on the next burst's audio")
        sink.onEnded(tracks + 1) // a report about another track
        queued = 0
        clock.advance(REPLY_AFTER_MS)
        assertEquals(listOf("reply"), events)
    }

    @Test
    fun `a capture outside the warm track's session reopens it there, in silence, and one inside keeps it`() {
        warm()
        sink.onCapture()
        assertEquals(emptyList(), events, "already in the capture's session")
        joined = false
        sink.onCapture()
        assertEquals(listOf("open"), events)
        assertEquals(TrackSink.State.WARM, sink.state)
        opens = false
        sink.onCapture()
        assertEquals(TrackSink.State.IDLE, sink.state, "no track: nothing plays warm")
    }

    @Test
    fun `a window burst during a capture outside the warm track's session opens a new track`() {
        warm()
        joined = false // a press started a capture in another session
        audio()
        clock.runUntilIdle()
        assertEquals(listOf("close", "focus", "prepare", "open"), events)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
    }

    @Test
    fun `a give-back that came before a window burst's answer reopens the track once that answer grants focus`() {
        warm()
        audio() // the cool-down ended just before this request reached the controller
        sink.onFocusReturned()
        assertEquals(TrackSink.State.AWAITING_FOCUS, sink.state)
        assertFalse(sink.playing)
        assertEquals(listOf("retarget", "focus", "close", "prepare"), events)
        clock.runUntilIdle() // the answer to what is now a new request
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf("retarget", "focus", "close", "prepare", "open"), events)
        assertEquals(FRAME_SAMPLES, queued, "the mix kept the audio for the new track")
    }

    @Test
    fun `a refused answer drops a window burst with its track`() {
        warm()
        grant = false
        audio()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("retarget", "focus", "close", "unfocus", "discard"), events)
        assertEquals(0, queued)
    }

    @Test
    fun `the window ends at a focus loss, a route change, a stopped track or the teardown, with no focus given back twice`() {
        warm()
        sink.onFocusLost()
        assertEquals(listOf("close", "discard"), events)
        clock.advance(TRACK_IDLE_MS)
        warm()
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(listOf("close"), events)
        warm()
        sink.onWriteFailed(tracks + 1) // another track's
        sink.onWriteFailed(tracks)
        assertEquals(TrackSink.State.IDLE, sink.state, "no burst to drop: the next one opens a new track")
        assertEquals(listOf("close"), events)
        warm()
        sink.teardown()
        assertEquals(listOf("close"), events)
        assertEquals(0, clock.queued)
    }

    @Test
    fun `a burst's end pre-warms a track without SCO, which a reply then plays on at once`() {
        sink.prewarm()
        assertEquals(listOf("open"), events, "transmit's cool-down holds focus: none is asked for")
        assertEquals(listOf("false 0"), opened)
        assertEquals(TrackSink.State.WARM, sink.state)
        sink.prewarm() // another burst's end while it plays
        audio()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf("open", "retarget", "focus"), events)
        sink.prewarm() // a burst that ended during the reply
        assertEquals(1, opened.size)
        sink.onFocusReturned() // the reply's answer is due: the cold path takes over
        clock.runUntilIdle()
        assertEquals(2, opened.size)
    }

    @Test
    fun `a burst's end pre-warms nothing over SCO, after a failed burst, or when no track opens`() {
        Log.lines.clear()
        hfpOnly = true
        sink.prewarm()
        hfpOnly = false
        grant = false
        audio()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.FAILED, sink.state)
        sink.prewarm()
        clock.advance(TRACK_IDLE_MS)
        opens = false
        sink.prewarm()
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(listOf("focus", "prepare", "close", "unfocus", "discard", "open"), events)
        assertEquals(0, warnings(), "transmit is not playback's to warn about")
    }

    @Test
    fun `an idle report keeps the track while the mix holds audio, and one about another track does nothing`() {
        audio()
        clock.runUntilIdle()
        sink.onIdle(tracks) // a packet came as the writer reported
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        queued = 0
        sink.onIdle(tracks + 1)
        sink.onIdle(tracks - 1)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        sink.onIdle(tracks)
        assertEquals(TrackSink.State.WARM, sink.state)
    }

    @Test
    fun `an HFP-only headset waits for SCO, then plays behind silence up to the pre-roll`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        assertEquals(listOf("focus", "sco"), events)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        clock.advance(TRACK_IDLE_MS * 3) // SCO set-up may outlast the idle time
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        sink.onScoUp()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf("true ${PREROLL_SAMPLES - FRAME_SAMPLES}"), opened, "the communication device places it")
    }

    @Test
    fun `a cold SCO burst that buffered more than the pre-roll plays with no pad`() {
        hfpOnly = true
        audio(2 * PREROLL_SAMPLES)
        clock.runUntilIdle()
        sink.onScoUp()
        assertEquals(listOf("true 0"), opened)
    }

    @Test
    fun `a route that turned to SCO during the focus wait leaves the built track to the SCO open or the teardown`() {
        audio()
        hfpOnly = true
        clock.runUntilIdle()
        sink.onScoUp()
        assertEquals(listOf("focus", "prepare", "sco", "open"), events, "the open over SCO releases it")
        assertEquals(listOf("true ${PREROLL_SAMPLES - FRAME_SAMPLES}"), opened)
        sink.teardown()
        hfpOnly = false
        audio()
        hfpOnly = true
        clock.runUntilIdle()
        sink.onScoDown()
        assertEquals(listOf("focus", "prepare", "sco", "close", "unsco", "unfocus", "discard"), events.takeLast(7))
    }

    @Test
    fun `SCO that never answers ends the wait after SCO_PENDING_MAX_MS, releasing focus and SCO`() {
        Log.lines.clear()
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        clock.advance(SCO_PENDING_MAX_MS - 1)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        clock.advance(1)
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "unsco", "unfocus", "discard"), events)
        assertEquals(1, warnings())
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state, "the burst ended")
        assertEquals(0, clock.queued)
    }

    @Test
    fun `after a burst over SCO the link stays warm, a reply resumes at once, and the hold ends it`() {
        warmSco()
        assertEquals(listOf("focus", "sco", "open", "close"), events, "focus and SCO kept while warm")
        audio()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals("true ${PREROLL_SAMPLES - FRAME_SAMPLES}", opened.last(), "behind the pre-roll")
        idle()
        assertEquals(TrackSink.State.SCO_HOT, sink.state)
        clock.advance(SCO_HOLD_MS - 1) // the hold counts from the track's close
        assertEquals(TrackSink.State.SCO_HOT, sink.state)
        clock.advance(1)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(listOf("unsco", "unfocus"), events.takeLast(2))
    }

    @Test
    fun `SCO going down while it is awaited drops the burst, holding nothing`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoDown()
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "unsco", "unfocus", "discard"), events)
        sink.onScoUp() // a late CONNECTED changes nothing
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(5, events.size)
    }

    @Test
    fun `SCO going down at every request costs one focus, one SCO request and one warning per burst`() {
        Log.lines.clear()
        hfpOnly = true
        scoFails = true // e.g. the HEADSET profile still lists a headset that just powered off
        repeat(50) {
            audio()
            clock.advance(FRAME_MS.toLong())
        }
        assertEquals(listOf("focus", "sco", "unsco", "unfocus"), events.filter { it != "discard" }, "one second of audio, one attempt")
        assertEquals(1, warnings())
        assertEquals(0, queued, "every packet discarded")
        assertEquals(TrackSink.State.FAILED, sink.state)
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state, "the next burst tries again")
    }

    @Test
    fun `SCO going down mid-burst drops the rest of the burst`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onScoDown()
        assertEquals(TrackSink.State.FAILED, sink.state)
        repeat(10) { audio() }
        assertEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events.filter { it != "discard" })
        assertEquals(0, queued)
    }

    @Test
    fun `SCO ending during the hold tears down quietly`() {
        warmSco()
        Log.lines.clear()
        sink.onScoDown()
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(listOf("unsco", "unfocus"), events.takeLast(2))
        assertEquals(0, warnings(), "the platform ending an idle hold is no fault")
        assertEquals(0, clock.queued)
    }

    @Test
    fun `a track that will not open costs one focus request and one warning per burst`() {
        Log.lines.clear()
        opens = false
        repeat(50) {
            audio()
            clock.advance(FRAME_MS.toLong())
        }
        assertEquals(listOf("focus", "prepare", "open", "unfocus"), events.filter { it != "discard" }, "one second of audio, one attempt")
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: no playback track") })
        assertEquals(TrackSink.State.FAILED, sink.state)
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state, "the burst ended")
        opens = true
        audio()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state, "the next burst tries again")
    }

    @Test
    fun `a track that will not open on warm SCO drops the rest of the burst once`() {
        warmSco()
        opens = false
        repeat(10) { audio() }
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "open", "close", "open", "unsco", "unfocus"), events.filter { it != "discard" })
    }

    @Test
    fun `refused focus opens nothing and drops the burst, holding nothing`() {
        grant = false
        repeat(50) {
            audio()
            clock.advance(FRAME_MS.toLong())
        }
        val held = events.filter { it != "discard" }
        assertEquals(listOf("focus", "prepare", "close", "unfocus"), held, "one request per burst, and no track started")
        assertEquals(0, queued)
        assertEquals(TrackSink.State.FAILED, sink.state)
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertEquals(0, clock.queued)
    }

    @Test
    fun `focus lost while playing closes the track and drops the rest of the burst`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onFocusLost()
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus", "discard"), events)
        audio()
        assertEquals(0, queued, "nothing more plays during the call")
        sink.onFocusLost() // nothing more to drop
        assertEquals(8, events.size)
    }

    @Test
    fun `a stale focus answer is not taken for a newer request`() {
        grant = false
        audio() // asks; the refusal is still due
        sink.teardown() // unbind before the answer
        grant = true
        audio() // asks again
        clock.runUntilIdle() // the refusal arrives first, then the grant
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(FRAME_SAMPLES * 2, queued, "nothing discarded")
    }

    @Test
    fun `a write that did not block drops the rest of the burst once, and a report about another track does nothing`() {
        Log.lines.clear()
        audio()
        clock.runUntilIdle()
        sink.onWriteFailed(tracks + 1)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        sink.onWriteFailed(tracks)
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(listOf("focus", "prepare", "open", "close", "unfocus", "discard"), events)
        assertEquals(1, Log.lines.count { it.startsWith("W/ODVoice: the playback track stopped taking audio") })
        sink.onWriteFailed(tracks)
        assertEquals(1, warnings())
    }

    @Test
    fun `while failed, new audio is discarded until TRACK_IDLE_MS pass without more`() {
        grant = false
        audio()
        clock.runUntilIdle()
        repeat(5) {
            clock.advance(TRACK_IDLE_MS - 1)
            audio()
            assertEquals(0, queued)
            assertEquals(TrackSink.State.FAILED, sink.state)
        }
        clock.advance(TRACK_IDLE_MS)
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `leaving Bluetooth drops a track built for SCO`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoUp()
        queued = 0
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(TrackSink.State.IDLE, sink.state)
        assertContentEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events)
    }

    @Test
    fun `leaving Bluetooth during the wait for SCO starts the burst on the new route`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        hfpOnly = false // the HFP-only headset went
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf("focus", "sco", "unsco", "unfocus", "focus", "prepare", "open"), events)
        assertEquals(listOf("false 0"), opened)
        clock.advance(SCO_PENDING_MAX_MS)
        assertEquals(TrackSink.State.ACTIVE, sink.state, "the SCO deadline went with the wait")
    }

    @Test
    fun `a track over SCO is never retargeted, A2DP included`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoUp()
        sink.onRoute(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) // suspended while SCO runs
        sink.onRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf("focus", "sco", "open"), events)
    }

    @Test
    fun `a flip between speaker and earpiece rebuilds the track for the audio still held, other changes retarget it`() {
        fastTrack = true // the speaker's track (D51)
        audio()
        clock.runUntilIdle()
        sink.onRoute(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        assertEquals("retarget", events.last())
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // already playing there
        assertEquals("retarget", events.last())
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        assertEquals(listOf("close", "unfocus", "focus", "prepare"), events.takeLast(4), "the mix still holds audio")
        clock.runUntilIdle()
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        routed = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        queued = 0
        sink.onRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertEquals(TrackSink.State.IDLE, sink.state, "nothing held: the next audio opens one")
        sink.onRoute(null) // nothing to do while idle
        assertEquals(TrackSink.State.IDLE, sink.state)
    }

    @Test
    fun `a route that changes whether playback is fast rebuilds the playing track as the other kind`() {
        fastTrack = true
        audio()
        clock.runUntilIdle()
        sink.onRoute(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) // the speaker's fast track, now facing a headset
        assertEquals(listOf("close", "unfocus", "focus", "prepare"), events.takeLast(4), "the mix still holds audio")
    }

    @Test
    fun `teardown releases everything once and stops the timers`() {
        hfpOnly = true
        audio()
        clock.runUntilIdle()
        sink.onScoUp()
        sink.teardown()
        sink.teardown()
        assertEquals(listOf("focus", "sco", "open", "close", "unsco", "unfocus"), events)
        clock.advance(SCO_HOLD_MS * 2)
        assertEquals(0, clock.queued)
    }

    @Test
    fun `the audio a track holds is measured across the playback head's 32-bit wrap`() {
        assertEquals(40L, unplayedMs(1_920, 0))
        assertEquals(40L, unplayedMs((1L shl 32) + 1_920, 0), "the head wrapped after about 24.9 h of playing")
        assertEquals(40L, unplayedMs((1L shl 31) + 1_920, Int.MIN_VALUE), "a head past 2^31 reads negative")
        assertEquals(1L, unplayedMs(1, 0), "rounded up")
        assertEquals(0L, unplayedMs(1_000, 1_500))
    }

    @Test
    fun `the fast track plays on the speaker and wired outputs, and the call track elsewhere`() {
        val fast =
            listOf(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
            )
        val call =
            listOf(
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
            )
        assertTrue(fast.all(::isFast))
        assertTrue(call.none(::isFast))
        assertFalse(isFast(null), "no route")
    }
}
