// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo
import fi.opendefence.atak.voice.audio.ManualScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ScoLink's reference counting and states on a manual clock, with the platform calls recorded. */
class ScoLinkTest {
    private val scheduler = ManualScheduler()
    private val sco = ScoRig(scheduler)
    private val states = mutableListOf<ScoLink.State>()
    private val link = sco.link.also { it.addStateListener { s -> states += s } }
    private val playback = Any()
    private val transmit = Any()
    private val vox = Any()

    private fun connect() {
        link.acquire(playback)
        sco.comeUp()
    }

    @Test
    fun `the link is up while any holder has it and goes with the last release`() {
        link.acquire(playback)
        link.acquire(transmit)
        assertEquals(listOf("pin"), sco.calls, "a second holder never sets SCO up twice")
        assertEquals(listOf(ScoLink.State.CONNECTING), states)
        sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, link.state)
        assertEquals(2, link.holdersCount())
        link.release(playback)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        link.release(transmit)
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(listOf("pin", "unpin"), sco.calls)
        assertEquals(0, scheduler.queued, "no readiness check left behind")
    }

    @Test
    fun `a holder counts once and a stranger's release changes nothing`() {
        connect()
        link.acquire(playback)
        assertEquals(1, link.holdersCount())
        link.release(transmit)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        link.release(playback)
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
    }

    @Test
    fun `SCO that never comes up is dropped after SCO_ACQUIRE_MS`() {
        link.acquire(playback)
        scheduler.advance(SCO_ACQUIRE_MS - 1)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        scheduler.advance(1)
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(listOf("pin", "unpin"), sco.calls)
        // The holder heard DISCONNECTED and releases; a new acquire tries again.
        link.release(playback)
        link.acquire(transmit)
        assertEquals(ScoLink.State.CONNECTING, link.state)
    }

    @Test
    fun `no Bluetooth device means DISCONNECTED at once and nothing to clear`() {
        sco.pinWorks = false
        link.acquire(playback)
        assertEquals(listOf(ScoLink.State.CONNECTING, ScoLink.State.DISCONNECTED), states)
        assertEquals(listOf("pin"), sco.calls)
    }

    @Test
    fun `a system suspend keeps the holders, and acquiring again reconnects`() {
        connect()
        link.acquire(transmit)
        link.handleSystemSuspend()
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(2, link.holdersCount())
        link.release(transmit)
        link.acquire(transmit)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        assertEquals(listOf("pin", "unpin", "pin"), sco.calls)
        link.handleSystemSuspend()
        link.release(playback)
        link.release(transmit)
        link.handleSystemSuspend() // already down: nothing happens
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
    }

    @Test
    fun `a selection the platform drops between bursts is selected again, and the link is up again once routed`() {
        link.acquire(playback)
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // still connecting: not a drop
        assertEquals(ScoLink.State.CONNECTING, link.state)
        sco.comeUp()
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) // our own selection
        sco.routed = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) // the track closed, the platform cleared it
        assertEquals(ScoLink.State.CONNECTING, link.state, "selected again, but not routed yet")
        assertEquals(listOf("pin", "pin"), sco.calls, "selected again once")
        sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, link.state)
        scheduler.advance(REPIN_WINDOW_MS)
        sco.routed = false
        link.onCommunicationDevice(null) // a later drop, past the window: selected again too
        sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, link.state)
        assertEquals(List(3) { listOf(ScoLink.State.CONNECTING, ScoLink.State.CONNECTED) }.flatten(), states)
        link.release(playback)
        assertEquals(listOf("pin", "pin", "pin", "unpin"), sco.calls)
        link.onCommunicationDevice(null) // after the last release: nothing to do
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(0, scheduler.queued)
    }

    @Test
    fun `a selection made again that the platform never routes suspends the link after SCO_ACQUIRE_MS`() {
        // setCommunicationDevice accepts the request, SCO never comes back (at range, the headset's button), and the
        // platform reports no further change while the device stays on the earpiece.
        connect()
        sco.routed = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        scheduler.advance(SCO_ACQUIRE_MS - 1)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        scheduler.advance(1)
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(ScoLink.State.SUSPENDED, states.last(), "the holders hear it")
        assertEquals(1, link.holdersCount())
        assertEquals(listOf("pin", "pin", "unpin"), sco.calls)
        assertEquals(0, scheduler.queued, "no readiness check or window left behind")
    }

    @Test
    fun `a new holder on a link whose route never comes back suspends it after SCO_ACQUIRE_MS`() {
        connect()
        sco.routed = false // dropped, and the platform's report is still on its way
        link.acquire(transmit)
        assertEquals(ScoLink.State.CONNECTING, link.state, "no holder is told CONNECTED for a link off SCO")
        scheduler.advance(SCO_ACQUIRE_MS)
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(2, link.holdersCount())
    }

    @Test
    fun `a selection that cannot be made again suspends the link for its holders`() {
        connect()
        sco.pinWorks = false
        link.onCommunicationDevice(null) // the platform stopped SCO, the headset stays
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(1, link.holdersCount())
        assertEquals(listOf("pin", "pin", "unpin"), sco.calls)
    }

    @Test
    fun `a selection lost again within REPIN_WINDOW_MS suspends the link`() {
        connect()
        sco.routed = false
        link.onCommunicationDevice(null)
        sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, link.state)
        scheduler.advance(REPIN_WINDOW_MS - 1 - ScoRig.READINESS_MS)
        sco.routed = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // a call took it
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(listOf("pin", "pin", "unpin"), sco.calls)
        assertEquals(0, scheduler.queued, "no window left behind")
    }

    @Test
    fun `a selection dropped under holders that all refuse a re-pin suspends the link, with no pin`() {
        link.acquire(vox, refusesRepin = true)
        sco.comeUp()
        sco.routed = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(listOf("pin", "unpin"), sco.calls, "selected once, for the acquire")
        assertEquals(1, link.holdersCount(), "the holder stays, to acquire again or release")
    }

    @Test
    fun `beside any other holder a dropped selection is selected again, as without one that refuses`() {
        link.acquire(vox, refusesRepin = true)
        sco.comeUp()
        link.acquire(transmit)
        sco.routed = false
        link.onCommunicationDevice(null)
        sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, link.state)
        assertEquals(listOf("pin", "pin"), sco.calls)
        link.release(transmit)
        scheduler.advance(REPIN_WINDOW_MS)
        sco.routed = false
        link.onCommunicationDevice(null) // the refusing holder is left alone
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(listOf("pin", "pin", "unpin"), sco.calls)
    }

    @Test
    fun `a removed SCO device drops every holder`() {
        connect()
        link.acquire(transmit)
        link.onScoDeviceRemoved()
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(0, link.holdersCount())
        link.onScoDeviceRemoved()
        assertEquals(listOf("pin", "unpin"), sco.calls)
    }

    @Test
    fun `a new holder on a warm link re-pins only when the platform dropped the route`() {
        connect()
        link.acquire(transmit)
        assertEquals(listOf("pin"), sco.calls)
        link.release(transmit)
        sco.routed = false
        link.acquire(transmit)
        assertEquals(listOf("pin", "pin"), sco.calls)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        sco.comeUp()
        assertEquals(ScoLink.State.CONNECTED, link.state, "routed again")
    }

    @Test
    fun `forceStop tears down for every holder and stops watching`() {
        assertTrue(sco.watching)
        connect()
        link.acquire(transmit)
        link.forceStop()
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(0, link.holdersCount())
        assertTrue(!sco.watching)
    }
}
