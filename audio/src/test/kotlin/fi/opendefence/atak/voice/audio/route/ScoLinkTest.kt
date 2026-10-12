// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.route

import android.media.AudioDeviceInfo
import android.util.Log
import fi.opendefence.atak.voice.audio.ManualScheduler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ScoLink's reference counting and states on a manual clock, with the platform calls recorded. */
class ScoLinkTest {
    private val scheduler = ManualScheduler()
    private val calls = mutableListOf<String>()
    private val states = mutableListOf<ScoLink.State>()
    private var pinWorks = true
    private var routedToBluetooth = false
    private var watching = false

    private val link =
        ScoLink(
            scheduler = scheduler,
            pin = {
                calls += "pin"
                pinWorks
            },
            pinned = { routedToBluetooth },
            unpin = { calls += "unpin" },
            watch = {
                watching = true
                val stop: () -> Unit = { watching = false }
                stop
            },
        ).also { it.addStateListener { s -> states += s } }

    private val playback = Any()
    private val transmit = Any()

    private fun connect() {
        link.acquire(playback)
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
    }

    @Test
    fun `the link is up while any holder has it and goes with the last release`() {
        link.acquire(playback)
        link.acquire(transmit)
        assertEquals(listOf("pin"), calls, "a second holder never sets SCO up twice")
        assertEquals(listOf(ScoLink.State.CONNECTING), states)
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        assertEquals(2, link.holdersCount())
        link.release(playback)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        link.release(transmit)
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(listOf("pin", "unpin"), calls)
        assertEquals(0, scheduler.queued, "no readiness check or watchdog left behind")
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
        assertEquals(listOf("pin", "unpin"), calls)
        // The holder heard DISCONNECTED and releases; a new acquire tries again.
        link.release(playback)
        link.acquire(transmit)
        assertEquals(ScoLink.State.CONNECTING, link.state)
    }

    @Test
    fun `no Bluetooth device means DISCONNECTED at once and nothing to clear`() {
        pinWorks = false
        link.acquire(playback)
        assertEquals(listOf(ScoLink.State.CONNECTING, ScoLink.State.DISCONNECTED), states)
        assertEquals(listOf("pin"), calls)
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
        assertEquals(listOf("pin", "unpin", "pin"), calls)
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
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) // our own selection
        routedToBluetooth = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) // the track closed, the platform cleared it
        assertEquals(ScoLink.State.CONNECTING, link.state, "selected again, but not routed yet")
        assertEquals(listOf("pin", "pin"), calls, "selected again once")
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        scheduler.advance(REPIN_WINDOW_MS)
        routedToBluetooth = false
        link.onCommunicationDevice(null) // a later drop, past the window: selected again too
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        assertEquals(List(3) { listOf(ScoLink.State.CONNECTING, ScoLink.State.CONNECTED) }.flatten(), states)
        link.release(playback)
        assertEquals(listOf("pin", "pin", "pin", "unpin"), calls)
        link.onCommunicationDevice(null) // after the last release: nothing to do
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(0, scheduler.queued)
    }

    @Test
    fun `a selection made again that the platform never routes suspends the link after SCO_ACQUIRE_MS`() {
        // setCommunicationDevice accepts the request, SCO never comes back (at range, the headset's button), and the
        // platform reports no further change while the device stays on the earpiece.
        connect()
        routedToBluetooth = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        scheduler.advance(SCO_ACQUIRE_MS - 1)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        scheduler.advance(1)
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(ScoLink.State.SUSPENDED, states.last(), "the holders hear it")
        assertEquals(1, link.holdersCount())
        assertEquals(listOf("pin", "pin", "unpin"), calls)
        assertEquals(0, scheduler.queued, "no readiness check, window or watchdog left behind")
    }

    @Test
    fun `a new holder on a link whose route never comes back suspends it after SCO_ACQUIRE_MS`() {
        connect()
        routedToBluetooth = false // dropped, and the platform's report is still on its way
        link.acquire(transmit)
        assertEquals(ScoLink.State.CONNECTING, link.state, "no holder is told CONNECTED for a link off SCO")
        scheduler.advance(SCO_ACQUIRE_MS)
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(2, link.holdersCount())
    }

    @Test
    fun `a selection that cannot be made again suspends the link for its holders`() {
        connect()
        pinWorks = false
        link.onCommunicationDevice(null) // the platform stopped SCO, the headset stays
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(1, link.holdersCount())
        assertEquals(listOf("pin", "pin", "unpin"), calls)
    }

    @Test
    fun `a selection lost again within REPIN_WINDOW_MS suspends the link`() {
        connect()
        routedToBluetooth = false
        link.onCommunicationDevice(null)
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
        assertEquals(ScoLink.State.CONNECTED, link.state)
        scheduler.advance(REPIN_WINDOW_MS - 1 - READINESS_MS)
        routedToBluetooth = false
        link.onCommunicationDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // a call took it
        assertEquals(ScoLink.State.SUSPENDED, link.state)
        assertEquals(listOf("pin", "pin", "unpin"), calls)
        assertEquals(0, scheduler.queued, "no window or watchdog left behind")
    }

    @Test
    fun `a removed SCO device drops every holder`() {
        connect()
        link.acquire(transmit)
        link.onScoDeviceRemoved()
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(0, link.holdersCount())
        link.onScoDeviceRemoved()
        assertEquals(listOf("pin", "unpin"), calls)
    }

    @Test
    fun `a new holder on a warm link re-pins only when the platform dropped the route`() {
        connect()
        link.acquire(transmit)
        assertEquals(listOf("pin"), calls)
        link.release(transmit)
        routedToBluetooth = false
        link.acquire(transmit)
        assertEquals(listOf("pin", "pin"), calls)
        assertEquals(ScoLink.State.CONNECTING, link.state)
        routedToBluetooth = true
        scheduler.advance(READINESS_MS)
        assertEquals(ScoLink.State.CONNECTED, link.state, "routed again")
    }

    @Test
    fun `a late listener hears the current state, except DISCONNECTED`() {
        val heard = mutableListOf<ScoLink.State>()
        link.addStateListener { heard += it }
        assertTrue(heard.isEmpty())
        connect()
        val late = mutableListOf<ScoLink.State>()
        val listener = ScoLink.StateListener { late += it }
        link.addStateListener(listener)
        assertEquals(listOf(ScoLink.State.CONNECTED), late)
        link.removeStateListener(listener)
        link.release(playback)
        assertEquals(listOf(ScoLink.State.CONNECTED), late)
    }

    @Test
    fun `the watchdog reports a long hold and warns past 90 seconds`() {
        connect()
        Log.lines.clear()
        scheduler.advance(80_000)
        assertTrue(Log.lines.all { it.startsWith("I/") } && Log.lines.isNotEmpty())
        scheduler.advance(10_000)
        assertTrue(Log.lines.last().startsWith("W/ODVoice: SCO held for 90000 ms"), Log.lines.last())
    }

    @Test
    fun `forceStop tears down for every holder and stops watching`() {
        assertTrue(watching)
        connect()
        link.acquire(transmit)
        link.forceStop()
        assertEquals(ScoLink.State.DISCONNECTED, link.state)
        assertEquals(0, link.holdersCount())
        assertTrue(!watching)
    }

    private companion object {
        const val READINESS_MS = 50L
    }
}
