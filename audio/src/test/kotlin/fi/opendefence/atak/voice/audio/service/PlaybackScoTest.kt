// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.media.AudioDeviceInfo
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.route.SCO_ACQUIRE_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import kotlin.test.Test
import kotlin.test.assertEquals

/** Longer than ScoLink's readiness poll. */
private const val READINESS_MS = 50L

/**
 * Every playback sco(true) is answered (TrackSink's contract with root B): at once on a link that is up, otherwise
 * by the link's next CONNECTED, DISCONNECTED or SUSPENDED. A real ScoLink on a recording platform and a manual clock.
 */
class PlaybackScoTest {
    private val scheduler = ManualScheduler()
    private var pinWorks = true
    private var routed = false
    private var pins = 0
    private val link =
        ScoLink(
            scheduler = scheduler,
            pin = {
                pins++
                pinWorks
            },
            pinned = { routed },
            unpin = { routed = false },
            watch = {
                val stop: () -> Unit = {}
                stop
            },
        )
    private val answers = mutableListOf<Boolean>()
    private val sco = PlaybackSco(link) { answers += it }
    private val transmit = Any()

    private fun comeUp() {
        routed = true
        scheduler.advance(READINESS_MS)
    }

    @Test
    fun `a link transmit already holds up is answered at once`() {
        link.acquire(transmit)
        comeUp()
        sco.request(true)
        assertEquals(listOf(true), answers)
        assertEquals(2, link.holdersCount())
    }

    @Test
    fun `a cold link is answered when it comes up, and CONNECTING is no answer`() {
        sco.request(true)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        assertEquals(emptyList(), answers)
        comeUp()
        assertEquals(listOf(true), answers)
    }

    @Test
    fun `a selection that fails at once is answered down`() {
        pinWorks = false
        sco.request(true)
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `a link that never comes up is answered down after SCO_ACQUIRE_MS`() {
        sco.request(true)
        scheduler.advance(SCO_ACQUIRE_MS)
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `a suspend under playback reaches the sink, and a re-selection only once it is routed`() {
        sco.request(true)
        comeUp()
        link.handleSystemSuspend()
        assertEquals(listOf(true, false), answers)

        sco.request(true) // the sink asks afresh after its failure
        comeUp()
        assertEquals(listOf(true, false, true), answers)
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) // the platform dropped the selection
        assertEquals(ScoLink.State.CONNECTING, link.state)
        assertEquals(3, answers.size, "a re-selection is not routed yet")
        scheduler.advance(READINESS_MS)
        assertEquals(listOf(true, false, true, true), answers)
    }

    @Test
    fun `a removed device is answered down`() {
        sco.request(true)
        comeUp()
        link.onScoDeviceRemoved()
        assertEquals(listOf(true, false), answers)
    }

    @Test
    fun `a release lets the link go and hears nothing more`() {
        sco.request(true)
        comeUp()
        sco.request(false)
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        sco.request(false) // twice is harmless
        link.acquire(transmit)
        comeUp()
        link.release(transmit)
        assertEquals(listOf(true), answers)
    }

    @Test
    fun `without a request transmit's link changes are not playback's`() {
        link.acquire(transmit)
        comeUp()
        link.release(transmit)
        assertEquals(emptyList(), answers)
    }

    @Test
    fun `asking again after a failed link selects it again`() {
        pinWorks = false
        sco.request(true)
        pinWorks = true
        sco.request(true)
        assertEquals(2, pins)
        comeUp()
        assertEquals(listOf(false, true), answers)
        assertEquals(1, link.holdersCount())
    }
}
