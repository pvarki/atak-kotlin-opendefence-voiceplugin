// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioDeviceInfo
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.route.SCO_ACQUIRE_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TrackSink on a real ScoLink, both on one manual clock that stands for the playback and audio threads. [sco] is
 * root B's wiring as TrackSink's contract asks: acquire, answer at once when the link is already CONNECTED, and
 * forward the link's later CONNECTED, DISCONNECTED and SUSPENDED.
 */
class TrackSinkScoTest {
    private val clock = ManualScheduler()
    private var routed = false
    private var pinWorks = true
    private var pins = 0
    private var answerWarmLink = true
    private val focus = mutableListOf<String>()
    private val pads = mutableListOf<Int>() // each track's, as it opened
    private var queued = 0 // what the mix holds
    private val transmit = Any()

    private val link =
        ScoLink(
            scheduler = clock,
            pin = {
                pins++
                pinWorks
            },
            pinned = { routed },
            unpin = {},
            watch = { {} },
        )

    private val sink: TrackSink =
        TrackSink(
            schedule = clock.delayed(),
            focus = { on ->
                focus += if (on) "focus" else "unfocus"
                if (on) clock.execute { sink.onFocus(true) }
            },
            needsSco = { true },
            sco = { on -> clock.execute { if (on) acquire() else link.release(sink) } },
            prepare = {},
            open = { _, pad ->
                pads += pad
                pads.size
            },
            close = {},
            queued = { queued },
            discard = { queued = 0 },
            routedType = { null },
            retarget = {},
            joined = { true },
            reply = {},
        )

    init {
        link.addStateListener { state ->
            when (state) {
                ScoLink.State.CONNECTED -> clock.execute { sink.onScoUp() }
                ScoLink.State.DISCONNECTED, ScoLink.State.SUSPENDED -> clock.execute { sink.onScoDown() }
                ScoLink.State.CONNECTING -> Unit
            }
        }
    }

    private fun acquire() {
        link.acquire(sink)
        // A link already up for another holder publishes no change: the answer comes from here.
        if (answerWarmLink && link.state == ScoLink.State.CONNECTED) clock.execute { sink.onScoUp() }
    }

    private fun transmitHoldsSco() {
        link.acquire(transmit)
        routed = true
        clock.advance(READINESS_MS)
        assertEquals(ScoLink.State.CONNECTED, link.state)
    }

    private fun frames(n: Int) =
        repeat(n) {
            queued += FRAME_SAMPLES
            sink.demand()
            clock.advance(FRAME_MS.toLong())
        }

    @Test
    fun `a burst that starts while transmit holds SCO plays at once`() {
        transmitHoldsSco()
        frames(5)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(listOf(PREROLL_SAMPLES - FRAME_SAMPLES), pads, "behind silence up to the pre-roll")
        assertEquals(5 * FRAME_SAMPLES, queued, "nothing dropped")
        assertEquals(2, link.holdersCount())
    }

    @Test
    fun `a burst on a link whose route the platform dropped waits until it is routed again`() {
        transmitHoldsSco()
        routed = false // the platform cleared the selection; its report has not come yet
        frames(5)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state, "never played to the earpiece")
        assertEquals(ScoLink.State.CONNECTING, link.state)
        routed = true
        frames(2) // the next readiness check
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        assertEquals(7 * FRAME_SAMPLES, queued, "the mix kept every frame for it")
    }

    @Test
    fun `a dropped route that never comes back drops the burst playing over it, and transmit hears it`() {
        val heard = mutableListOf<ScoLink.State>()
        link.addStateListener { heard += it }
        transmitHoldsSco()
        frames(5)
        assertEquals(TrackSink.State.ACTIVE, sink.state)
        routed = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) // SCO audio lost at range
        repeat((SCO_ACQUIRE_MS / FRAME_MS).toInt()) { frames(1) }
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(0, queued, "the rest of the burst is dropped")
        assertEquals(ScoLink.State.SUSPENDED, heard.last())
        assertEquals(1, link.holdersCount(), "playback let go; transmit acquires again or releases")
    }

    @Test
    fun `a missing answer on a warm link still ends the wait and releases focus and SCO`() {
        assertTrue(SCO_PENDING_MAX_MS > SCO_ACQUIRE_MS, "ScoLink gives up first when it can answer")
        answerWarmLink = false // a wiring that only listens never hears a link that is already up
        transmitHoldsSco()
        frames(5)
        assertEquals(TrackSink.State.PENDING_SCO, sink.state)
        clock.advance(SCO_PENDING_MAX_MS)
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertTrue(pads.isEmpty(), "no track opened")
        assertEquals(listOf("focus", "unfocus"), focus)
        assertEquals(1, link.holdersCount(), "transmit keeps its link")
        assertEquals(ScoLink.State.CONNECTED, link.state)
    }

    @Test
    fun `SCO that cannot be selected costs one attempt per burst`() {
        pinWorks = false
        frames(50)
        assertEquals(1, pins, "one second of frames, one SCO attempt")
        assertEquals(listOf("focus", "unfocus"), focus)
        assertEquals(TrackSink.State.FAILED, sink.state)
        assertEquals(0, link.holdersCount())
    }

    private companion object {
        const val READINESS_MS = 50L
    }
}
