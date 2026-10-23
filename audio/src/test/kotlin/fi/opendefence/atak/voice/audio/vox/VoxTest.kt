// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import android.media.AudioManager
import android.util.Log
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.CAR_AUDIO
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.EARBUDS_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.MIC
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.OTHER_EARBUDS_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.OTHER_EARBUDS_OUT
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.SPEAKER
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.USB_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_IN
import fi.opendefence.atak.voice.audio.vox.VoxState.ARMED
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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** VOX's arming, pauses and reports (VOICE-ROADMAP §1.3, M6a) on VoxRig. */
class VoxTest {
    private val rig = VoxRig()

    @AfterTest
    fun removeMark() {
        rig.removeDir()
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
                VoxNotice.ON to setOf(ARMED, OPEN),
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
}
