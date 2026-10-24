// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import android.media.AudioManager
import android.util.Log
import fi.opendefence.atak.voice.audio.Timing
import fi.opendefence.atak.voice.audio.TimingReset
import fi.opendefence.atak.voice.audio.codec.FRAME_MS
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.timings
import fi.opendefence.atak.voice.audio.tx.TONE_TAIL_SCO_MS
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.CAR_AUDIO
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.EARBUDS_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.MIC
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.OTHER_EARBUDS_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.OTHER_EARBUDS_OUT
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.SPEAKER
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.USB_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_IN
import fi.opendefence.atak.voice.audio.vox.VoxState.ARMED
import fi.opendefence.atak.voice.audio.vox.VoxState.HELD_BACK
import fi.opendefence.atak.voice.audio.vox.VoxState.NOT_ARMED
import fi.opendefence.atak.voice.audio.vox.VoxState.NO_HEADSET
import fi.opendefence.atak.voice.audio.vox.VoxState.OFF
import fi.opendefence.atak.voice.audio.vox.VoxState.OPEN
import fi.opendefence.atak.voice.audio.vox.VoxState.PAUSED_CAP
import fi.opendefence.atak.voice.audio.vox.VoxState.PAUSED_DUTY
import fi.opendefence.atak.voice.audio.vox.VoxState.PAUSED_HEADSET
import fi.opendefence.atak.voice.audio.vox.VoxState.PAUSED_MIC
import fi.opendefence.atak.voice.audio.vox.VoxState.PAUSED_USER
import fi.opendefence.atak.voice.audio.vox.VoxState.WAITING_NET
import org.junit.Rule
import org.junit.rules.TestRule
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** VOX's arming, pauses and reports (VOICE-ROADMAP §1.3, M6a), and its own bursts (M6c), on VoxRig. */
class VoxTest {
    @get:Rule
    val reset: TestRule = TimingReset()

    private val rig = VoxRig()
    private val rigs = mutableListOf(rig) // and one for each case of a loop

    @AfterTest
    fun removeMarks() {
        rigs.forEach { it.removeDir() }
    }

    @Test
    fun `a wired headset arms once the record's input is its own, and each change is reported once`() {
        rig.plugWired()
        rig.vox.setSwitch(true)
        assertEquals(listOf("arm"), rig.calls, "the record opens with its frames withheld")
        rig.routed(null) // no input yet
        assertEquals(listOf(OFF, OFF), rig.reports, "while it arms, the last report stands, sent again for the switch")
        rig.routed(WIRED_IN)
        assertEquals(listOf("arm", "release 1"), rig.calls)
        rig.vox.evaluate()
        assertEquals(listOf(OFF, OFF, ARMED), rig.reports)
        rig.vox.attached()
        assertEquals(listOf(OFF, OFF, ARMED, ARMED), rig.reports, "a new listener hears it")
    }

    @Test
    fun `what is reported follows the precedence`() {
        rig.mark.write(VoxPause.MIC)
        rig.restart()
        rig.armed = false
        rig.canTalk = false
        rig.locked = true
        rig.vox.evaluate()
        rig.vox.setSwitch(true)
        rig.vox.pressed()
        rig.plugWired()
        rig.armed = true
        rig.vox.evaluate()
        rig.canTalk = true
        rig.vox.evaluate()
        rig.locked = false
        rig.vox.evaluate()
        rig.routed(WIRED_IN)
        assertEquals(listOf(OFF, PAUSED_MIC, NO_HEADSET, NOT_ARMED, WAITING_NET, NO_HEADSET, ARMED), rig.reports)
        assertEquals(1, rig.lockedConnects, "the one refusal: only the lock stood in the way")
    }

    @Test
    fun `a record routed off the headset closes, and the headset stays rejected until the devices change`() {
        rig.plugWired()
        rig.vox.setSwitch(true)
        rig.routed(MIC) // the platform put the record on the built-in microphone
        assertEquals(listOf("arm", "stop"), rig.calls, "its frames never reached the detector")
        assertEquals(NO_HEADSET, rig.reports.last())
        rig.vox.evaluate()
        assertEquals(listOf("arm", "stop"), rig.calls, "no reopen before the devices change")
        rig.plugWired()
        rig.routed(WIRED_IN)
        assertEquals(listOf("arm", "stop", "arm", "release 2"), rig.calls)
        assertEquals(ARMED, rig.reports.last())
    }

    @Test
    fun `a press closes VOX's record and builds its own, and VOX takes the burst's record back at its end`() {
        rig.armWired()
        rig.vox.capture(4)
        rig.vox.onRoute(WIRED_IN, rig.generation) // a report in the burst: no record of VOX's
        rig.vox.capture(null)
        rig.vox.onRoute(MIC, 1) // from before the burst's end: stale
        assertEquals(listOf("arm", "release 1", "stop", "start 4", "arm"), rig.calls, "nothing from before the press")
        rig.routed(WIRED_IN)
        assertEquals(listOf(OFF, OFF, ARMED), rig.reports, "ARMED throughout")
        rig.vox.capture(5)
        rig.vox.setSwitch(false) // what VOX wants waits for the burst's end
        assertEquals("start 5", rig.calls.last())
        rig.vox.capture(null)
        assertEquals("stop", rig.calls.last())
        rig.vox.capture(6)
        rig.vox.setSwitch(true)
        rig.vox.capture(null)
        assertEquals(listOf("start 6", "arm"), rig.calls.takeLast(2), "wanted during a burst: its record, at its end")
        rig.vox.capture(7)
        assertEquals(listOf("stop", "start 7"), rig.calls.takeLast(2), "a record still being checked goes too")
        rig.canTalk = false // an abort clears it ahead of its capture(null)
        rig.vox.capture(null)
        assertEquals("stop", rig.calls.last())
    }

    @Test
    fun `a silenced record pauses VOX, the first reason latches, and the pause outlives a restart until a press`() {
        rig.armWired()
        rig.vox.onSilenced(true)
        assertEquals("stop", rig.calls.last())
        assertFalse(rig.vox.onFault(), "no record left: a later fault takes today's path")
        rig.vox.setSwitch(true) // a replayed switch never lifts a pause
        rig.vox.attached() // nor does an attach
        assertEquals(VoxPause.MIC, rig.mark.read())
        rig.restart()
        rig.vox.setSwitch(true)
        assertEquals(listOf(OFF, OFF, ARMED, PAUSED_MIC, PAUSED_MIC, PAUSED_MIC, PAUSED_MIC), rig.reports, "a new process starts paused")
        rig.vox.pressed()
        assertEquals("arm", rig.calls.last())
        assertNull(rig.mark.read())
    }

    @Test
    fun `a record silenced from its start pauses VOX before its input checks out`() {
        rig.plugWired()
        rig.vox.setSwitch(true)
        rig.vox.onSilenced(true) // another app records, or the privacy toggle is on
        rig.routed(WIRED_IN) // a report the close overtook
        assertEquals(listOf("arm", "stop"), rig.calls)
        assertEquals(listOf(OFF, OFF, PAUSED_MIC), rig.reports)
    }

    @Test
    fun `a fault on VOX's record pauses it, and one on a burst's own record is the burst's alone`() {
        rig.armWired()
        assertTrue(rig.vox.onFault(), "VOX's record: no burst to end")
        assertEquals(PAUSED_MIC, rig.reports.last())
        rig.vox.pressed()
        rig.routed(WIRED_IN)
        rig.vox.capture(3)
        assertFalse(rig.vox.onFault(), "today's path ends the burst")
        rig.vox.capture(null)
        assertEquals(listOf(OFF, OFF, ARMED, PAUSED_MIC, ARMED), rig.reports, "no pause for the burst's fault")
        assertEquals("arm", rig.calls.last(), "VOX takes the burst's record back, under a fresh check")
    }

    @Test
    fun `a new qualifying headset makes VOX check its record again, and the old headset's input then closes it`() {
        rig.armWired()
        rig.plugUsb()
        assertEquals(listOf("arm", "release 1", "arm"), rig.calls, "a fresh check of the same record")
        rig.routed(WIRED_IN) // the platform kept the record on the first headset
        assertEquals("stop", rig.calls.last())
        assertEquals(listOf(OFF, OFF, ARMED, NO_HEADSET), rig.reports)
    }

    @Test
    fun `a record the platform moved to the new headset checks out`() {
        rig.armWired()
        rig.plugUsb()
        rig.routed(USB_IN)
        assertEquals(listOf("arm", "release 1", "arm", "release 2"), rig.calls)
        assertEquals(listOf(OFF, OFF, ARMED), rig.reports)
    }

    @Test
    fun `switching off lifts a pause, and the notification's Pause acts only while VOX is on`() {
        rig.plugWired()
        rig.vox.setSwitch(true)
        rig.vox.pauseByUser() // still arming
        rig.routed(WIRED_IN)
        rig.vox.pauseByUser()
        assertEquals(VoxPause.USER, rig.mark.read())
        rig.vox.setSwitch(false)
        assertNull(rig.mark.read())
        rig.vox.setSwitch(true)
        rig.routed(WIRED_IN)
        assertEquals(listOf(OFF, OFF, ARMED, PAUSED_USER, OFF, OFF, ARMED), rig.reports)
    }

    @Test
    fun `earbuds get the call mode, then SCO, then the record, and SCO leaving pauses VOX with its release posted`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, rig.audio.mode, "the mode ahead of the link")
        assertTrue(rig.calls.isEmpty(), "no record before SCO is up")
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        assertEquals(listOf("arm", "release 1"), rig.calls)
        assertEquals(ARMED, rig.reports.last())
        rig.sco.routed = false
        rig.sco.link.onCommunicationDevice(TYPE_BUILTIN_EARPIECE) // the platform dropped the selection: no re-pin
        assertEquals(listOf("pin", "unpin"), rig.sco.calls)
        assertEquals(PAUSED_HEADSET, rig.reports.last())
        assertEquals("stop", rig.calls.last())
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        assertEquals(1, rig.sco.link.holdersCount(), "the release is posted")
        rig.scheduler.runUntilIdle()
        assertEquals(0, rig.sco.link.holdersCount())
    }

    @Test
    fun `a disarm stops the record before the call mode goes, by the switch or by a pause`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.vox.setSwitch(false)
        assertEquals(listOf("mode on", "stop", "mode off"), rig.order)
        rig.order.clear()
        rig.scheduler.runUntilIdle() // the link's release, posted
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.vox.onSilenced(true)
        assertEquals(PAUSED_MIC, rig.reports.last())
        assertEquals(listOf("mode on", "stop", "mode off"), rig.order)
    }

    @Test
    fun `each headset's class is logged once, one VOX passes over too`() {
        Log.lines.clear()
        rig.connectEarbuds(bluetoothClass = CAR_AUDIO) // Other from the first check: no verdict change
        rig.vox.setSwitch(true)
        rig.connectEarbuds(bluetoothClass = CAR_AUDIO) // the same devices again
        assertEquals(
            listOf("I/ODVoice: VOX headset check: output type 7, Bluetooth class 1056: Other"),
            Log.lines.filter { "headset check" in it },
        )
        assertEquals(NO_HEADSET, rig.reports.last())
    }

    @Test
    fun `SCO that never comes up for VOX pauses it, and a removed headset is no pause`() {
        rig.connectEarbuds()
        rig.sco.pinWorks = false
        rig.vox.setSwitch(true) // the selection fails at once
        assertEquals(PAUSED_HEADSET, rig.reports.last())
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        rig.sco.pinWorks = true
        rig.vox.pressed()
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        assertEquals(ARMED, rig.reports.last())
        rig.inputs = listOf(MIC)
        rig.output = SPEAKER
        rig.scoClass = null
        rig.sco.link.onScoDeviceRemoved() // ahead of the router's device change
        assertEquals(NO_HEADSET, rig.reports.last())
        assertNull(rig.mark.read())
        rig.scheduler.runUntilIdle()
        assertEquals(0, rig.sco.link.holdersCount())
    }

    @Test
    fun `earbuds that connect during a burst on another route get no call mode and no SCO until transmit is idle`() {
        rig.armWired()
        rig.transmitting = true
        rig.vox.capture(4)
        rig.connectEarbuds()
        rig.vox.capture(null) // a deny tone may still play
        rig.vox.evaluate()
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode, "the burst keeps its route")
        assertTrue(rig.sco.calls.isEmpty())
        rig.transmitting = false
        rig.vox.evaluate() // the one PTT_IDLE posts
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, rig.audio.mode)
        assertEquals(listOf("pin"), rig.sco.calls)
    }

    @Test
    fun `a press during a burst on SCO defers VOX's hold, and the platform taking SCO then pauses VOX`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.vox.pauseByUser()
        rig.scheduler.runUntilIdle() // VOX's hold goes
        rig.sco.link.acquire(Any()) // the press's burst holds SCO
        rig.sco.comeUp()
        rig.transmitting = true
        rig.vox.capture(5)
        rig.vox.pressed() // after the dispatcher: lifts the pause mid-burst, and VOX waits for transmit
        assertEquals(1, rig.sco.link.holdersCount(), "the burst's hold alone")
        rig.sco.link.handleSystemSuspend() // a call takes the link
        rig.vox.capture(null)
        rig.transmitting = false
        rig.vox.evaluate()
        assertEquals(PAUSED_HEADSET, rig.reports.last())
        assertEquals(listOf("pin", "unpin", "pin", "unpin"), rig.sco.calls, "no pin after the platform took the link")
    }

    @Test
    fun `a locked swap to another headset under VOX's SCO hold pauses VOX, and the locked connect is still audited`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.locked = true
        rig.inputs = listOf(MIC, OTHER_EARBUDS_IN)
        rig.output = OTHER_EARBUDS_OUT
        rig.sco.link.onScoDeviceRemoved() // ScoLink hears of it ahead of the router
        assertEquals(PAUSED_HEADSET, rig.reports.last())
        rig.vox.devicesChanged()
        assertEquals(1, rig.lockedConnects, "the pause does not hide the locked connect")
    }

    @Test
    fun `a headset rejected after a burst stays rejected through the evaluation the burst's end posts`() {
        rig.armWired()
        rig.vox.capture(4)
        rig.vox.devicesChanged() // a device change mid-burst
        rig.vox.capture(null)
        rig.routed(MIC) // the burst's record, taken back, routed off the headset
        rig.scheduler.runUntilIdle()
        rig.vox.evaluate()
        assertEquals(listOf("stop", "start 4", "arm", "stop"), rig.calls.takeLast(4), "no open until the devices change")
        assertEquals(NO_HEADSET, rig.reports.last())
    }

    @Test
    fun `a cold press that lifts a pause waits for transmit, and a call taking SCO meanwhile pauses VOX`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.vox.pauseByUser()
        rig.scheduler.runUntilIdle() // VOX's hold goes, and SCO with it
        val burst = Any()
        rig.transmitting = true
        rig.sco.link.acquire(burst) // the press's own SCO, still coming up
        rig.vox.pressed()
        rig.sco.comeUp()
        rig.vox.capture(5)
        rig.sco.link.handleSystemSuspend() // a call takes the link mid-burst
        rig.sco.link.release(burst)
        rig.vox.capture(null)
        rig.transmitting = false
        rig.vox.evaluate() // PTT_IDLE's
        assertEquals(PAUSED_HEADSET, rig.reports.last())
        assertEquals(listOf("pin", "unpin", "pin", "unpin"), rig.sco.calls, "no pin after the platform took the link")
    }

    @Test
    fun `a headset that goes while VOX waits for transmit is no pause`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.vox.pauseByUser()
        rig.scheduler.runUntilIdle()
        rig.sco.link.acquire(Any()) // the press's burst holds SCO
        rig.sco.comeUp()
        rig.transmitting = true
        rig.vox.capture(5)
        rig.vox.pressed() // VOX waits for transmit
        rig.inputs = listOf(MIC)
        rig.output = SPEAKER
        rig.scoClass = null
        rig.sco.pinWorks = false
        rig.sco.routed = false
        rig.sco.link.onCommunicationDevice(TYPE_BUILTIN_EARPIECE) // the earbuds died: nothing to select again
        assertNull(rig.mark.read(), "no pause kept")
        rig.vox.devicesChanged()
        assertEquals(NO_HEADSET, rig.reports.last())
    }

    @Test
    fun `SCO that a deny tone or playback holds during transmit gets no call mode and no hold from VOX`() {
        rig.armWired()
        rig.transmitting = true
        rig.vox.capture(4)
        rig.connectEarbuds()
        rig.vox.capture(null) // the deny tone still plays, over SCO now
        rig.sco.link.acquire(Any())
        rig.sco.comeUp()
        rig.vox.pressed() // a press the deny ignores
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        assertEquals(1, rig.sco.link.holdersCount(), "VOX holds nothing until transmit is idle")
    }

    @Test
    fun `a car kit never gets a virtual call`() {
        rig.connectEarbuds(VoxRig.CAR_AUDIO)
        rig.vox.setSwitch(true)
        assertTrue(rig.sco.calls.isEmpty())
        assertEquals(AudioManager.MODE_NORMAL, rig.audio.mode)
        assertEquals(listOf(OFF, NO_HEADSET), rig.reports)
    }

    @Test
    fun `each switch call reports the state again, so a report the binder lost is not lost for good`() {
        rig.vox.setSwitch(false)
        rig.vox.setSwitch(false)
        assertEquals(listOf(OFF, OFF), rig.reports)
    }

    @Test
    fun `each change of the switch goes to its AUDIT line, and a replay of the same value never`() {
        rig.vox.setSwitch(false) // Vox starts off
        rig.vox.setSwitch(true)
        rig.vox.setSwitch(true) // the plugin's replay at each focus
        rig.vox.setSwitch(false)
        rig.vox.setSwitch(false)
        rig.restart()
        rig.vox.setSwitch(true) // a new service's first on
        assertEquals(listOf(true, false, true), rig.switches)
    }

    @Test
    fun `trust follows the whole input port, not its id`() {
        rig.vox.setSwitch(true)
        rig.plugWired() // unlocked: trusted
        rig.locked = true
        rig.inputs = listOf(VoxRig.MIC, Port(TYPE_USB_HEADSET, VoxRig.WIRED_IN.id, "card=1;device=0")) // a new port, an old id
        rig.output = Port(TYPE_USB_HEADSET, 11, "card=1;device=0")
        rig.vox.devicesChanged()
        assertEquals(1, rig.lockedConnects, "a stranger")
    }

    @Test
    fun `a pause does not hide a headset connected while locked`() {
        rig.mark.write(VoxPause.MIC)
        rig.restart()
        rig.locked = true
        rig.plugWired()
        rig.vox.setSwitch(true)
        assertEquals(1, rig.lockedConnects)
        assertEquals(PAUSED_MIC, rig.reports.last())
    }

    @Test
    fun `a headset connected while locked waits for an unlocked moment, and is a stranger again once removed`() {
        rig.vox.setSwitch(true)
        rig.locked = true
        rig.plugWired()
        assertTrue(rig.calls.isEmpty())
        assertEquals(1, rig.lockedConnects)
        rig.locked = false
        rig.vox.evaluate() // a press, or ATAK's start
        rig.routed(WIRED_IN)
        rig.locked = true
        rig.vox.evaluate()
        assertEquals(listOf(NO_HEADSET, ARMED), rig.reports, "locking keeps a trusted headset")
        rig.unplug()
        rig.plugWired()
        assertEquals(listOf(NO_HEADSET, ARMED, NO_HEADSET), rig.reports)
        assertEquals(listOf("arm", "release 1", "stop"), rig.calls, "reconnected while locked: untrusted")
    }

    @Test
    fun `the notification says VOX is on while it listens or sends, paused for any pause, and nothing of VOX otherwise`() {
        assertEquals(
            mapOf(
                VoxNotice.ON to setOf(ARMED, OPEN, HELD_BACK),
                VoxNotice.PAUSED to setOf(PAUSED_HEADSET, PAUSED_MIC, PAUSED_USER, PAUSED_CAP, PAUSED_DUTY),
                VoxNotice.NONE to setOf(OFF, NO_HEADSET, NOT_ARMED, WAITING_NET),
            ),
            VoxState.entries.groupBy { it.notice }.mapValues { it.value.toSet() },
        )
    }

    @Test
    fun `the notification is posted again for a new notice or a repeated report, never for a move within one notice`() {
        for (s in VoxState.entries) assertTrue(s.reposts(s), "$s again: the replay at an attach or a switch call")
        assertFalse(OPEN.reposts(ARMED), "a burst's open")
        assertFalse(ARMED.reposts(OPEN), "and its end")
        assertFalse(HELD_BACK.reposts(ARMED), "other apps' audio holding VOX back")
        assertFalse(ARMED.reposts(HELD_BACK), "and letting go")
        assertFalse(HELD_BACK.reposts(OPEN), "a burst that ends while they play")
        assertFalse(PAUSED_CAP.reposts(PAUSED_USER))
        assertFalse(NOT_ARMED.reposts(OFF))
        assertTrue(PAUSED_CAP.reposts(OPEN))
        assertTrue(ARMED.reposts(NOT_ARMED))
    }

    @Test
    fun `the service's end is no pause`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        rig.vox.shutdown()
        rig.sco.link.forceStop()
        assertNull(rig.mark.read())
        assertEquals(ARMED, rig.reports.last())
    }

    // ---- VOX's own bursts (VOICE-ROADMAP M6c) ----

    /** A rig of its own for one case of a loop. */
    private fun caseRig() = VoxRig().also { rigs += it }

    /** VOX's open of [burst] on [r]'s live record, taken and reported; then the calls and order so far are cleared. */
    private fun opened(
        r: VoxRig = rig,
        burst: Int = VOX,
    ) {
        r.vox.onOpen(burst)
        r.scheduler.runUntilIdle()
        assertEquals(OPEN, r.reports.last())
        r.calls.clear()
        r.order.clear()
    }

    @Test
    fun `an open on the live record presses VOX's id and keeps the record, and OPEN follows the tasks queued`() {
        rig.armWired()
        rig.calls.clear()
        rig.vox.onOpen(VOX)
        assertEquals(listOf("down vox -2"), rig.calls, "no stop, start or arm: the burst runs on VOX's record")
        assertEquals(ARMED, rig.reports.last(), "the onset frames queued behind the open go first")
        rig.scheduler.runUntilIdle()
        rig.vox.evaluate() // nothing changed: the burst runs on
        rig.vox.attached()
        assertEquals(listOf("down vox -2"), rig.calls)
        assertEquals(listOf(OFF, OFF, ARMED, OPEN, OPEN), rig.reports, "a new listener hears it too")
    }

    @Test
    fun `an open is refused at the first check that fails, its tag given back and no OPEN reported`() {
        Timing.on = true

        fun refused(
            why: Int,
            vararg ahead: String,
            report: VoxState? = null,
            setUp: VoxRig.() -> Unit,
        ) {
            val r = caseRig()
            r.armWired()
            r.setUp()
            r.scheduler.runUntilIdle()
            val reports = r.reports.toList()
            r.calls.clear()
            Log.lines.clear()
            r.vox.onOpen(VOX - 1)
            r.scheduler.runUntilIdle()
            assertEquals(ahead.toList() + "untag -3", r.calls, "why=$why")
            assertEquals(reports + listOfNotNull(report), r.reports, "why=$why")
            assertEquals(listOf("vox.take b=-3 why=$why"), timings())
        }
        refused(1) { plugUsb() } // the record held: a new headset's input is checked
        refused(1) { vox.capture(4) } // a press's burst
        refused(1) { vox.onOpen(VOX) } // a burst of VOX's own
        refused(1) { carries = false } // a stopped run's late open, or one whose number an arm's retag dropped
        refused(2) { transmitting = true } // a deny tone, or a burst still ending
        refused(3) { busy = true }
        refused(4) { recordInput = null } // unknown: refused, nothing more
        refused(4, "stop", report = NO_HEADSET) { recordInput = MIC } // a new input, ahead of its routing callback
        refused(4, "stop", report = NO_HEADSET) { recordInput = WIRED_IN.copy(address = "card=9;device=0") } // its address alone
        refused(5, "down vox -3") { takesPress = false } // an input held or locked out, or transmit's quiet refusal
        refused(6) {
            plugUsb()
            routed(USB_IN)
            locked = true // a USB headset, trusted while unlocked (D2, plan P17)
        }
    }

    @Test
    fun `an open is taken on the headset's own input under a new port id, as HeadsetRoute compares ports`() {
        rig.armWired()
        rig.recordInput = WIRED_IN.copy(id = 99) // the same port, a new id (HeadsetRouteTest)
        rig.calls.clear()
        rig.vox.onOpen(VOX)
        assertEquals(listOf("down vox -2"), rig.calls)
    }

    @Test
    fun `while the phone is locked, VOX's opens on a USB headset are refused, and those on wired and Bluetooth taken`() {
        Timing.on = true

        fun lockedOpen(arm: VoxRig.() -> Unit): VoxRig {
            val r = caseRig()
            r.arm()
            r.locked = true // the headset was trusted while unlocked
            r.calls.clear()
            r.vox.onOpen(VOX)
            r.scheduler.runUntilIdle()
            return r
        }
        val usb =
            lockedOpen {
                plugUsb()
                vox.setSwitch(true)
                routed(USB_IN)
            }
        assertEquals(listOf("untag -2"), usb.calls, "no press")
        assertEquals(listOf("refused locked on USB"), usb.sends)
        assertEquals(ARMED, usb.reports.last(), "VOX listens on: only its opens are refused")
        usb.locked = false
        usb.vox.onOpen(VOX - 1)
        usb.scheduler.runUntilIdle()
        assertEquals(OPEN, usb.reports.last(), "unlocked, the next open is taken")
        assertEquals(OPEN, lockedOpen { armWired() }.reports.last(), "a wired headset")
        val earbuds =
            lockedOpen {
                connectEarbuds()
                vox.setSwitch(true)
                sco.comeUp()
                routed(EARBUDS_IN)
            }
        assertEquals(OPEN, earbuds.reports.last(), "a Bluetooth headset")
        assertEquals(
            listOf("b=-2 why=6", "b=-3 why=0", "b=-2 why=0", "b=-2 why=0").map { "vox.take $it" },
            timings().filter { it.startsWith("vox.take") },
        )
    }

    @Test
    fun `the first open refused as locked on USB after each lock goes to its AUDIT line, and each refusal to the summary`() {
        rig.plugUsb()
        rig.vox.setSwitch(true)
        rig.routed(USB_IN) // trusted while unlocked
        rig.locked = true
        rig.vox.onOpen(VOX)
        rig.vox.onOpen(VOX - 1)
        rig.vox.evaluate() // a locked read ends no lock
        rig.vox.onOpen(VOX - 2)
        assertEquals(1, rig.lockedUsbOpens, "one lock, one line")
        rig.locked = false
        rig.vox.evaluate() // an unlocked read: ATAK's focus, a press, the devices
        rig.locked = true
        rig.vox.onOpen(VOX - 3)
        assertEquals(2, rig.lockedUsbOpens, "a new lock")
        rig.locked = false
        opened(burst = VOX - 4) // an open on USB reads the lock too
        rig.vox.onClose(VOX - 4)
        rig.scheduler.runUntilIdle()
        rig.locked = true
        rig.vox.onOpen(VOX - 5)
        assertEquals(3, rig.lockedUsbOpens)
        assertEquals(5, rig.sends.count { it == "refused locked on USB" })
    }

    @Test
    fun `the gate's close releases VOX's id once, and the burst's end forgets it and frees the record with no arm`() {
        Timing.on = true
        rig.armWired()
        Log.lines.clear()
        opened()
        rig.vox.onClose(VOX)
        assertEquals(listOf("up vox", "forget vox", "untag -2"), rig.calls, "the record runs on, with no hold")
        assertEquals(OPEN, rig.reports.last(), "until the task that ended the burst is done")
        rig.scheduler.runUntilIdle()
        assertEquals(ARMED, rig.reports.last())
        rig.vox.onClose(VOX)
        assertEquals(listOf("up vox", "forget vox", "untag -2"), rig.calls, "a second close finds no burst")
        assertEquals(listOf("vox.take b=-2 why=0", "vox.end b=-2 by=0"), timings())
        assertEquals(emptyList(), Log.lines.filter { "TIMING" !in it }, "no line per open or end in release builds")
        opened(burst = VOX - 1)
    }

    @Test
    fun `transmit's end of VOX's burst forgets the id with no up, and frees the record`() {
        Timing.on = true
        rig.armWired()
        opened()
        rig.vox.capture(null) // an abort, or the dispatcher's stop for a press, inside transmit
        rig.vox.onClose(VOX) // the capture thread's close, on its way meanwhile
        rig.scheduler.runUntilIdle()
        assertEquals(listOf("forget vox", "untag -2"), rig.calls, "the record stays VOX's, live")
        assertEquals(ARMED, rig.reports.last())
        assertEquals("vox.end b=-2 by=2", timings().last())
    }

    @Test
    fun `VOX's own ends release its id before the record stops or is checked again`() {
        Timing.on = true

        fun ends(
            state: VoxState,
            then: String = "stop",
            end: VoxRig.() -> Unit,
        ) {
            val r = caseRig()
            r.armWired()
            opened(r)
            r.end()
            assertEquals(listOf("up vox", "forget vox", "untag -2", then), r.calls, "$state")
            r.scheduler.runUntilIdle()
            assertEquals(state, r.reports.last())
            assertEquals("vox.end b=-2 by=1", timings().last())
        }
        ends(PAUSED_USER) { vox.pauseByUser() }
        ends(OFF) { vox.setSwitch(false) }
        ends(NO_HEADSET) { unplug() }
        ends(PAUSED_MIC) { vox.onSilenced(true) }
        ends(PAUSED_MIC) { assertTrue(vox.onFault()) }
        ends(ARMED, then = "arm") { plugUsb() } // a re-check: never OPEN once its burst ended
    }

    @Test
    fun `SCO lost during VOX's burst ends it before the record stops and the call mode goes`() {
        rig.connectEarbuds()
        rig.vox.setSwitch(true)
        rig.sco.comeUp()
        rig.routed(EARBUDS_IN)
        opened()
        rig.sco.routed = false
        rig.sco.link.onCommunicationDevice(TYPE_BUILTIN_EARPIECE) // the platform dropped the selection: no re-pin
        assertEquals(PAUSED_HEADSET, rig.reports.last())
        assertEquals(listOf("up vox", "stop", "mode off"), rig.order)
    }

    @Test
    fun `a route report during VOX's burst ends the burst before the input is checked`() {
        rig.armWired()
        opened()
        rig.routed(WIRED_IN) // after a reopen, still on the headset
        assertEquals(listOf("up vox", "forget vox", "untag -2", "release 1"), rig.calls)
        opened(burst = VOX - 1)
        rig.routed(MIC)
        assertEquals(listOf("up vox", "forget vox", "untag -3", "stop"), rig.calls, "one off the headset closes the record")
        assertEquals(NO_HEADSET, rig.reports.last())
    }

    @Test
    fun `OPEN ranks below every reason VOX cannot listen, and the Pause acts on it`() {
        rig.armWired()
        rig.vox.onOpen(VOX)
        rig.armed = false // VOX hears of it after the open's report
        rig.scheduler.runUntilIdle()
        rig.armed = true
        rig.vox.evaluate()
        rig.vox.pauseByUser()
        assertEquals(listOf(ARMED, NOT_ARMED, OPEN, PAUSED_USER), rig.reports.drop(2))
    }

    @Test
    fun `the cap pauses VOX only for a burst of its own, the pause outlives a restart, and a press lifts it`() {
        rig.armWired()
        rig.vox.capture(4)
        rig.vox.capped() // a press's own cap
        rig.vox.capture(null)
        rig.routed(WIRED_IN)
        assertNull(rig.mark.read())
        opened()
        rig.vox.capped()
        // The rig's up ends the capture, which the cap's lock-out keeps from doing: VoxSendTest pins the order.
        assertEquals(listOf("forget vox", "stop", "untag -2", "up vox"), rig.calls.sorted())
        assertEquals(PAUSED_CAP, rig.reports.last())
        rig.restart()
        rig.vox.setSwitch(true)
        assertEquals(PAUSED_CAP, rig.reports.last())
        rig.vox.pressed()
        assertNull(rig.mark.read())
        assertEquals("arm", rig.calls.last())
    }

    /** VOX's own burst [burst], on air for [ms] from its open to its gate's close. */
    private fun onAir(
        burst: Int,
        ms: Long,
    ) {
        rig.vox.onOpen(burst)
        rig.scheduler.advance(ms)
        rig.vox.onClose(burst)
    }

    @Test
    fun `more than 60 s on air within 2 minutes pauses VOX mid-burst, within a frame of the crossing`() {
        rig.armWired()
        onAir(VOX, 29_000)
        rig.scheduler.advance(1_000)
        onAir(VOX - 1, 29_000)
        rig.scheduler.advance(1_000)
        rig.vox.onOpen(VOX - 2)
        rig.scheduler.advance(2_000 + FRAME_MS - 1L) // 60 s on air, then a frame less 1 ms
        assertEquals(OPEN, rig.reports.last())
        rig.calls.clear()
        rig.scheduler.advance(1)
        assertEquals(PAUSED_DUTY, rig.reports.last())
        assertEquals(listOf("up vox", "forget vox", "untag -4", "stop"), rig.calls, "an orderly end")
    }

    @Test
    fun `a burst that ends past 60 s on air inside its check's frame pauses VOX at its end`() {
        rig.armWired()
        onAir(VOX, 29_000)
        rig.scheduler.advance(1_000)
        onAir(VOX - 1, 29_000)
        rig.scheduler.advance(1_000)
        onAir(VOX - 2, 2_010) // 60.01 s on air, ended 10 ms ahead of its check
        assertEquals(OPEN, rig.reports.last(), "until the task that ended the burst is done")
        rig.calls.clear()
        rig.scheduler.runUntilIdle()
        assertEquals(PAUSED_DUTY, rig.reports.last())
        assertEquals(VoxPause.DUTY, rig.mark.read())
        assertEquals(listOf("stop"), rig.calls)
        rig.vox.onOpen(VOX - 3)
        assertEquals(listOf("stop", "untag -5"), rig.calls, "the next onset is refused")
    }

    @Test
    fun `exactly 60 s on air does not pause VOX, while older time slides out under a running burst as fast as it adds up`() {
        rig.armWired()
        onAir(VOX, 60_000)
        rig.scheduler.advance(60_000)
        rig.vox.onOpen(VOX - 1)
        rig.scheduler.advance(60_000) // 60 s on air in the window throughout, checked again a frame at a time
        assertEquals(OPEN, rig.reports.last())
        rig.scheduler.advance(FRAME_MS.toLong())
        assertEquals(PAUSED_DUTY, rig.reports.last())
    }

    @Test
    fun `a press with no pause in force keeps the time on air, so D3 counts across presses`() {
        rig.armWired()
        onAir(VOX, 29_000)
        rig.scheduler.advance(1_000)
        rig.vox.onOpen(VOX - 1)
        rig.scheduler.advance(29_000)
        rig.vox.capture(null) // a press: the dispatcher ends VOX's burst within transmit, 58 s on air in all,
        rig.vox.capture(4) // and begins the press's own,
        rig.vox.pressed() // with no pause in force: nothing to lift
        rig.vox.capture(null)
        rig.routed(WIRED_IN)
        rig.scheduler.advance(1_000)
        assertEquals(ARMED, rig.reports.last())
        rig.vox.onOpen(VOX - 2)
        rig.scheduler.advance(2_000 + FRAME_MS.toLong()) // 60 s on air in the window, and a frame
        assertEquals(PAUSED_DUTY, rig.reports.last())
    }

    @Test
    fun `time on air slides out of the window, and a press that lifts a pause clears it`() {
        rig.armWired()
        onAir(VOX, 50_000)
        rig.scheduler.advance(75_000)
        onAir(VOX - 1, 50_000) // at most 50 s on air in any 2 minutes
        assertFalse(PAUSED_DUTY in rig.reports)
        rig.vox.onOpen(VOX - 2)
        rig.scheduler.advance(10_000 + FRAME_MS.toLong()) // the second burst's 50 s, and 10 s more
        assertEquals(PAUSED_DUTY, rig.reports.last())
        rig.vox.pressed()
        rig.routed(WIRED_IN)
        onAir(VOX - 3, 20_000)
        rig.scheduler.advance(DUTY_WINDOW_MS)
        assertEquals(listOf(PAUSED_DUTY, ARMED, OPEN, ARMED), rig.reports.takeLast(4), "no second pause")
    }

    @Test
    fun `VOX tells its run's summary of each burst's span on air, by whatever end, and each open refused as busy`() {
        rig.armWired()
        opened()
        rig.vox.onClose(VOX) // the gate's close
        rig.scheduler.runUntilIdle()
        opened(burst = VOX - 1)
        rig.vox.capture(null) // transmit's own end
        rig.scheduler.runUntilIdle()
        rig.busy = true
        rig.vox.onOpen(VOX - 2)
        rig.busy = false
        rig.transmitting = true
        rig.vox.onOpen(VOX - 3) // refused for transmit, not as busy
        assertEquals(listOf("on air", "off air", "on air", "off air", "refused busy"), rig.sends)
    }

    @Test
    fun `a pause logs its reason, and each lift goes to its AUDIT line with the reason and what lifted it`() {
        rig.armWired()
        Log.lines.clear()
        rig.vox.pressed() // no pause in force: no lift
        rig.vox.pauseByUser()
        rig.vox.pressed()
        rig.routed(WIRED_IN)
        rig.vox.onSilenced(true)
        rig.vox.setSwitch(false)
        rig.vox.setSwitch(false) // nothing left to lift
        assertEquals(listOf("I/ODVoice: VOX paused: USER", "I/ODVoice: VOX paused: MIC"), Log.lines)
        assertEquals(listOf("USER by press", "MIC by switch"), rig.lifts)
    }

    // ---- Other apps' audio holding VOX back (owner decision 7) ----

    @Test
    fun `HELD_BACK ranks below every reason VOX cannot listen, and our own playback alone never shows it`() {
        rig.armWired()
        rig.voxBusy.heard(60_000, overSco = false) // the net's voice and our tones
        rig.vox.othersChanged()
        assertEquals(listOf(OFF, OFF, ARMED), rig.reports, "ordinary turn-taking")
        rig.others(1)
        rig.scheduler.runUntilIdle()
        rig.vox.pauseByUser() // the Pause acts on it
        rig.vox.othersChanged()
        rig.vox.pressed()
        rig.routed(WIRED_IN)
        rig.unplug()
        rig.plugWired()
        rig.routed(WIRED_IN)
        rig.armed = false
        rig.vox.evaluate()
        rig.armed = true
        rig.vox.evaluate()
        rig.routed(WIRED_IN)
        rig.canTalk = false
        rig.vox.evaluate()
        rig.canTalk = true
        rig.vox.evaluate()
        rig.routed(WIRED_IN)
        assertEquals(
            listOf(HELD_BACK, PAUSED_USER, HELD_BACK, NO_HEADSET, HELD_BACK, NOT_ARMED, HELD_BACK, WAITING_NET, HELD_BACK),
            rig.reports.drop(3),
        )
    }

    @Test
    fun `VOX shows itself held back exactly as long as other apps' audio holds it back, their tail included`() {
        rig.armWired()
        rig.voxBusy.heard(60_000, overSco = false) // ours plays on throughout
        opened()
        rig.others(2)
        rig.scheduler.runUntilIdle()
        assertEquals(OPEN, rig.reports.last(), "a burst already open goes on")
        rig.vox.onClose(VOX)
        rig.scheduler.runUntilIdle()
        assertEquals(HELD_BACK, rig.reports.last())
        rig.others(1)
        rig.others(0)
        rig.scheduler.advance(TONE_TAIL_SCO_MS + FRAME_MS - 1)
        assertEquals(HELD_BACK, rig.reports.last(), "a frame read now may still hold their tail")
        rig.scheduler.advance(1) // the re-check after the tail
        assertEquals(listOf(OPEN, HELD_BACK, ARMED), rig.reports.drop(3))
    }

    @Test
    fun `HELD_BACK stands through a press's burst only while others hold VOX back, and a re-check after shutdown does nothing`() {
        rig.armWired()
        rig.others(1)
        rig.scheduler.runUntilIdle()
        rig.vox.capture(4) // a press's burst: the last report stands
        rig.others(2)
        rig.scheduler.runUntilIdle()
        assertEquals(HELD_BACK, rig.reports.last())
        rig.others(0)
        rig.scheduler.advance(TONE_TAIL_SCO_MS + FRAME_MS)
        assertEquals(ARMED, rig.reports.last(), "the burst still runs")
        rig.vox.capture(null)
        rig.routed(WIRED_IN)
        rig.others(1)
        rig.scheduler.runUntilIdle()
        rig.vox.shutdown()
        rig.others(0)
        rig.scheduler.advance(TONE_TAIL_SCO_MS + FRAME_MS)
        assertEquals(listOf(ARMED, HELD_BACK, ARMED, HELD_BACK), rig.reports.drop(2))
    }

    private companion object {
        /** VOX's first number, as the capture thread draws it. */
        const val VOX = -2
    }
}
