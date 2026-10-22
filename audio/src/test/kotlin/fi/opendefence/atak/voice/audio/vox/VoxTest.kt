// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.MIC
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.USB_IN
import fi.opendefence.atak.voice.audio.vox.VoxRig.Companion.WIRED_IN
import fi.opendefence.atak.voice.audio.vox.VoxState.ARMED
import fi.opendefence.atak.voice.audio.vox.VoxState.NOT_ARMED
import fi.opendefence.atak.voice.audio.vox.VoxState.NO_HEADSET
import fi.opendefence.atak.voice.audio.vox.VoxState.OFF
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
    fun `switching off lifts a pause, and the notification's Pause acts only while ARMED`() {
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
}
