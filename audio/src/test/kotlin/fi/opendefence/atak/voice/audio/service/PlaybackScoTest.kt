// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.media.AudioDeviceInfo
import fi.opendefence.atak.voice.audio.ManualScheduler
import fi.opendefence.atak.voice.audio.route.SCO_ACQUIRE_MS
import fi.opendefence.atak.voice.audio.route.ScoLink
import fi.opendefence.atak.voice.audio.route.ScoRig
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every playback sco(true) is answered (TrackSink's contract with root B): at once on a link that is up, otherwise
 * by the link's next CONNECTED, DISCONNECTED or SUSPENDED. A real ScoLink on a recording platform and a manual clock.
 */
class PlaybackScoTest {
    private val scheduler = ManualScheduler()
    private val sco = ScoRig(scheduler)
    private val link = sco.link
    private val answers = mutableListOf<Boolean>()
    private val playback = PlaybackSco(link) { answers += it }
    private val transmit = Any()

    @Test
    fun `a link transmit already holds up is answered at once`() {
        link.acquire(transmit)
        sco.comeUp()
        playback.request(true)
        assertEquals(listOf(true), answers)
        assertEquals(2, link.holdersCount())
    }

    @Test
    fun `a cold link is answered when it comes up, and CONNECTING is no answer`() {
        playback.request(true)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        assertEquals(emptyList(), answers)
        sco.comeUp()
        assertEquals(listOf(true), answers)
    }

    @Test
    fun `a selection that fails at once is answered down`() {
        sco.pinWorks = false
        playback.request(true)
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `a link that never comes up is answered down after SCO_ACQUIRE_MS`() {
        playback.request(true)
        scheduler.advance(SCO_ACQUIRE_MS)
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `a suspend under playback reaches the sink, and a re-selection only once it is routed`() {
        playback.request(true)
        sco.comeUp()
        link.handleSystemSuspend()
        assertEquals(listOf(true, false), answers)

        playback.request(true) // the sink asks afresh after its failure
        sco.comeUp()
        assertEquals(listOf(true, false, true), answers)
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) // the platform dropped the selection
        assertEquals(ScoLink.State.CONNECTING, link.state)
        assertEquals(3, answers.size, "a re-selection is not routed yet")
        scheduler.advance(ScoRig.READINESS_MS)
        assertEquals(listOf(true, false, true, true), answers)
    }

    @Test
    fun `a removed device is answered down`() {
        playback.request(true)
        sco.comeUp()
        link.onScoDeviceRemoved()
        assertEquals(listOf(true, false), answers)
    }

    @Test
    fun `a release lets the link go and hears nothing more`() {
        playback.request(true)
        sco.comeUp()
        playback.request(false)
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        playback.request(false) // twice is harmless
        link.acquire(transmit)
        sco.comeUp()
        link.release(transmit)
        assertEquals(listOf(true), answers)
    }

    @Test
    fun `without a request transmit's link changes are not playback's`() {
        link.acquire(transmit)
        sco.comeUp()
        link.release(transmit)
        assertEquals(emptyList(), answers)
    }

    @Test
    fun `asking again after a failed link selects it again`() {
        sco.pinWorks = false
        playback.request(true)
        sco.pinWorks = true
        playback.request(true)
        assertEquals(2, sco.pins)
        sco.comeUp()
        assertEquals(listOf(false, true), answers)
        assertEquals(1, link.holdersCount())
    }
}
