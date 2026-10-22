// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import android.media.AudioDeviceInfo.TYPE_USB_HEADSET
import fi.opendefence.atak.voice.audio.route.Port
import fi.opendefence.atak.voice.audio.vox.VoxState.NOT_ARMED
import fi.opendefence.atak.voice.audio.vox.VoxState.NO_HEADSET
import fi.opendefence.atak.voice.audio.vox.VoxState.OFF
import fi.opendefence.atak.voice.audio.vox.VoxState.PAUSED_MIC
import fi.opendefence.atak.voice.audio.vox.VoxState.WAITING_NET
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** VOX's arming, pauses and reports (VOICE-ROADMAP §1.3, M6a) on VoxRig. */
class VoxTest {
    private val rig = VoxRig()

    @AfterTest
    fun removeMark() {
        rig.removeDir()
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
        rig.vox.evaluate() // arming: the last report stands
        assertEquals(listOf(OFF, PAUSED_MIC, NO_HEADSET, NOT_ARMED, WAITING_NET, NO_HEADSET), rig.reports)
        assertEquals(1, rig.lockedConnects, "the one refusal: only the lock stood in the way")
    }

    @Test
    fun `each change is reported once, and a new listener hears the state`() {
        rig.vox.setSwitch(true)
        rig.vox.evaluate()
        rig.unplug()
        rig.vox.attached()
        assertEquals(listOf(NO_HEADSET, NO_HEADSET), rig.reports)
    }

    @Test
    fun `a pause outlives a restart, a replayed switch and an attach, until a press or the switch going off`() {
        rig.mark.write(VoxPause.MIC)
        rig.restart()
        rig.plugWired()
        rig.vox.setSwitch(true)
        rig.vox.setSwitch(true)
        rig.vox.attached()
        assertEquals(listOf(OFF, PAUSED_MIC, PAUSED_MIC, PAUSED_MIC), rig.reports)
        rig.vox.pressed()
        assertNull(rig.mark.read())
        rig.mark.write(VoxPause.USER)
        rig.restart()
        rig.vox.setSwitch(false)
        assertNull(rig.mark.read())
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
        assertEquals(1, rig.lockedConnects)
        rig.locked = false
        rig.vox.evaluate() // a press, or ATAK's start
        rig.locked = true
        rig.vox.evaluate()
        assertEquals(1, rig.lockedConnects, "trusted while it stays listed, locked or not")
        rig.unplug()
        rig.plugWired()
        assertEquals(2, rig.lockedConnects, "reconnected while locked")
    }
}
